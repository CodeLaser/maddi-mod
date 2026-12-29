/*
 * maddi: a modification analyzer for duplication detection and immutability.
 * Copyright 2020-2026, CodeLaser BV, https://github.com/CodeLaser/maddi
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.codelaser.maddi.modification.link.impl;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import io.codelaser.maddi.cst.api.expression.AnnotationExpression;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.modification.prepwork.Util;

/**
 * The implementations a call can dispatch to (docs/design/dispatch-narrowing.md): one cone for the link engine's
 * receiver and parameter rules ({@link ReceiverLevel}), the reachability pass, and the eventual layer.
 * <p>
 * For a call of {@code m}, whose verdict is a union over its implementations, on a receiver whose declared type
 * {@code R} is a program type strictly below {@code m}'s declaring type: for every concrete class of the program at
 * or below {@code R} (anonymous and local classes included), the method dispatch selects, the first non-abstract
 * {@code m} or override of {@code m} up the class's superclass chain. Closed world over the program's classes, the
 * assumption {@code IMPLEMENTATIONS} makes: a library class cannot extend a program type.
 * <p>
 * No cone (null: the union applies) when {@code R} is the declaring type, no program type, an array or a type
 * parameter; when a functional interface sits at or below {@code R} (a lambda or method reference implements it
 * without a class); when a class's chain selects no class method (a default method); when {@code m} is
 * contracted ({@code @Modified} / {@code @NotModified} on the declaration); when the cone is empty.
 * <p>
 * The program is set once per analysis ({@link #beginAnalysis}) and dropped at its end ({@link #endAnalysis}): the
 * index holds elements of the model. Gate {@code NODISPATCHCONE} (presence) restores the union everywhere.
 */
public final class DispatchCone {
    private static volatile boolean enabled = !Gate.isSet("NODISPATCHCONE");
    private static volatile Program program;

    private DispatchCone() {
    }

    public static boolean enabled() {
        return enabled;
    }

    /** Tests only. */
    public static void setEnabled(boolean value) {
        enabled = value;
    }

    private record Program(Set<TypeInfo> types,
                           Map<TypeInfo, List<TypeInfo>> concreteClassesBelow,
                           Set<TypeInfo> functionalAtOrAbove,
                           Map<MethodInfo, Map<TypeInfo, Optional<List<MethodInfo>>>> cones) {
    }

    /** The program's types, from the analysis order; before the first link computation of an analysis. */
    public static void beginAnalysis(List<? extends Info> analysisOrder) {
        Set<TypeInfo> primaries = new LinkedHashSet<>();
        for (Info info : analysisOrder) {
            if (info instanceof TypeInfo t) primaries.add(t.primaryType());
        }
        Set<TypeInfo> types = new HashSet<>();
        for (TypeInfo primary : primaries) {
            primary.recursiveSubTypeStreamIncludingLocal().forEach(types::add);
        }
        Map<TypeInfo, List<TypeInfo>> below = new HashMap<>();
        Set<TypeInfo> functionalAtOrAbove = new HashSet<>();
        for (TypeInfo t : types) {
            if (t.isInterface()) {
                // a lambda may implement t, and so be an instance of every supertype of t
                if (t.isFunctionalInterface()) {
                    functionalAtOrAbove.add(t);
                    functionalAtOrAbove.addAll(t.superTypesExcludingJavaLangObject());
                }
            } else if (!t.isAbstract()) {
                below.computeIfAbsent(t, k -> new ArrayList<>()).add(t);
                for (TypeInfo s : t.superTypesExcludingJavaLangObject()) {
                    below.computeIfAbsent(s, k -> new ArrayList<>()).add(t);
                }
            }
        }
        program = new Program(Set.copyOf(types), below, functionalAtOrAbove, new ConcurrentHashMap<>());
    }

    public static void endAnalysis() {
        program = null;
    }

    /** The implementations a call of {@code callee} on a receiver of type {@code receiverType} can run, or null. */
    public static List<MethodInfo> cone(MethodInfo callee, ParameterizedType receiverType) {
        long start = DispatchProbe.start();
        List<MethodInfo> cone = coneUnrecorded(callee, receiverType);
        if (DispatchProbe.ON) DispatchProbe.record("dispatchCone", start, cone == null ? -1 : cone.size(), 0);
        return cone;
    }

    private static List<MethodInfo> coneUnrecorded(MethodInfo callee, ParameterizedType receiverType) {
        Program p = program;
        if (!enabled || p == null || callee == null || receiverType == null) return null;
        if (receiverType.arrays() > 0 || receiverType.typeParameter() != null) return null;
        TypeInfo r = receiverType.typeInfo();
        if (r == null || r.equals(callee.typeInfo()) || !p.types.contains(r)) return null;
        if (!Util.unionOverImplementations(callee) || contracted(callee)) return null;
        if (!r.superTypesExcludingJavaLangObject().contains(callee.typeInfo())) return null;
        return p.cones.computeIfAbsent(callee, k -> new ConcurrentHashMap<>())
                .computeIfAbsent(r, k -> Optional.ofNullable(compute(p, callee, r))).orElse(null);
    }

    private static List<MethodInfo> compute(Program p, MethodInfo m, TypeInfo r) {
        if (p.functionalAtOrAbove.contains(r)) return null;
        List<TypeInfo> classes = p.concreteClassesBelow.get(r);
        if (classes == null || classes.isEmpty()) return null;
        Set<MethodInfo> cone = new LinkedHashSet<>();
        for (TypeInfo c : classes) {
            MethodInfo target = dispatchTarget(c, m);
            if (target == null) return null;
            cone.add(target);
        }
        return List.copyOf(cone);
    }

    /** The method a call of {@code m} on an instance of class {@code c} runs; null when no class implements it. */
    private static MethodInfo dispatchTarget(TypeInfo c, MethodInfo m) {
        TypeInfo t = c;
        while (t != null && !t.isJavaLangObject()) {
            for (MethodInfo mi : t.methods()) {
                if (!mi.isAbstract() && (mi == m || mi.overrides().contains(m))) return mi;
            }
            ParameterizedType parent = t.parentClass();
            t = parent == null ? null : parent.typeInfo();
        }
        return null;
    }

    private static final Set<String> CONTRACT_ANNOTATIONS = Set.of("Modified", "NotModified");

    /** An authored {@code @Modified} / {@code @NotModified}: a contract the cone does not override. */
    static boolean contracted(Info info) {
        for (AnnotationExpression ae : info.annotations()) {
            TypeInfo at = ae.typeInfo();
            if (at != null && CONTRACT_ANNOTATIONS.contains(at.simpleName())) return true;
        }
        return false;
    }
}
