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

package io.codelaser.maddi.modification.analyzer.impl;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.common.AnalysisHelper;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl;
import io.codelaser.maddi.modification.prepwork.variable.Link;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;

/**
 * Is a type immutable, but for the objects of its own family that it hands out? Guava's {@code Cut.canonical()} may
 * return {@code Cut.AboveAll.INSTANCE}, an object of a subtype, held in a static field that Cut owns. That makes the
 * method dependent unless AboveAll is immutable, AboveAll is only when Cut is, and Cut is not with a dependent method:
 * the three waited for each other, and were decided pessimistically (CodeLaser/maddi-mod#319).
 * <p>
 * Here the types of such a circle are assumed immutable together, and everything else is checked of each: final
 * fields; no modifying method; a field of another type is private and unmodified, or of an immutable type; and what
 * its methods share with it is immutable, or of a type in the circle, which is then checked too. Only types of one
 * primary type are assumed. Anything undecided is a "no": the verdicts then remain as they were.
 * On by default; NOSELFSHARING switches it off.
 */
final class SelfSharing {
    static final boolean ENABLED = !Gate.isSet("NOSELFSHARING");
    private static final int MAX_TYPES = 40;
    // SELFSHARINGDEBUG=<part of a type's name>: which check says no
    private static final String DEBUG = Gate.get("SELFSHARINGDEBUG");
    private String start;

    private boolean no(String why) {
        if (DEBUG != null && start.contains(DEBUG)) System.out.println("SELFSHARING " + start + ": " + why);
        return false;
    }

    private final AnalysisHelper analysisHelper;
    private final ContractResolution contractResolution;
    private final TypeInfo primaryType;
    private final Set<TypeInfo> assumed = new HashSet<>();
    private final Deque<TypeInfo> todo = new ArrayDeque<>();

    private SelfSharing(AnalysisHelper analysisHelper, ContractResolution contractResolution, TypeInfo primaryType) {
        this.analysisHelper = analysisHelper;
        this.contractResolution = contractResolution;
        this.primaryType = primaryType;
    }

    /** @param type of the object that a method of {@code inType} shares with its fields */
    static boolean immutableButForItself(ParameterizedType type, TypeInfo inType, AnalysisHelper analysisHelper,
                                         ContractResolution contractResolution) {
        SelfSharing s = new SelfSharing(analysisHelper, contractResolution, inType.primaryType());
        s.start = type.detailedString();
        if (!s.immutableOrAssumed(type)) return false;
        while (!s.todo.isEmpty()) {
            if (!s.check(s.todo.poll())) return false;
        }
        return true;
    }

    private boolean immutableOrAssumed(ParameterizedType type) {
        Value.Immutable immutable = analysisHelper.typeImmutableNullIfUndecided(type);
        if (immutable != null && immutable.isAtLeastImmutableHC()) return true;
        return type.arrays() == 0 && !type.isTypeParameter() && assume(type.typeInfo());
    }

    // the type by itself: 'Cut<C> implements Comparable<Cut<C>>', with its argument Comparable waits for Cut
    private boolean immutableSuper(TypeInfo type) {
        Value.Immutable immutable = type.analysis().getOrNull(PropertyImpl.IMMUTABLE_TYPE, ValueImpl.ImmutableImpl.class);
        return immutable != null && immutable.isAtLeastImmutableHC() || assume(type);
    }

    // as TypeImmutableAnalyzerImpl: a source interface's own verdict folds over all its implementations, so guava's
    // Range would answer for every other Predicate that modifies; only what runs on a 'type' object counts
    private boolean supertypesAllow(TypeInfo type) {
        Set<TypeInfo> walked = new LinkedHashSet<>();
        List<TypeInfo> byVerdict = new ArrayList<>();
        for (ParameterizedType superType : type.parentAndInterfacesImplemented()) {
            TypeInfo st = superType.typeInfo();
            if (TypeImmutableAnalyzerImpl.INTERFACE_WALK && TypeImmutableAnalyzerImpl.isWalkedInterface(st)) {
                TypeImmutableAnalyzerImpl.collectWalkedInterfaces(st, walked, byVerdict);
            } else if (!superType.isJavaLangObject()) {
                byVerdict.add(st);
            }
        }
        for (TypeInfo st : byVerdict) if (!immutableSuper(st)) return no("supertype " + st);
        Boolean inherited = TypeImmutableAnalyzerImpl.inheritedAbstractMethodsNonModifying(type, walked,
                contractResolution);
        return inherited != null && inherited || no("interfaces " + walked + " " + inherited);
    }

    private boolean assume(TypeInfo type) {
        if (type == null || type.primaryType() != primaryType) return false;
        if (assumed.add(type)) todo.add(type);
        return assumed.size() <= MAX_TYPES;
    }

    private boolean check(TypeInfo type) {
        if (type.inlineArrayLength() > 0) return false;
        for (FieldInfo field : type.fields()) if (!field.isPropertyFinal()) return no("not final: " + field);
        for (MethodInfo method : type.methods()) {
            Value.Bool nonModifying = method.analysis().getOrNull(PropertyImpl.NON_MODIFYING_METHOD,
                    ValueImpl.BoolImpl.class);
            if (nonModifying == null || nonModifying.isFalse()) return no("modifying=" + nonModifying + " " + method);
        }
        if (!supertypesAllow(type)) return false;
        for (FieldInfo field : type.fields()) {
            if (field.isIgnoreModifications() || immutableOrAssumed(field.type())) continue;
            Value.Bool unmodified = field.analysis().getOrNull(PropertyImpl.UNMODIFIED_FIELD, ValueImpl.BoolImpl.class);
            Value.Independent independent = field.analysis().getOrNull(PropertyImpl.INDEPENDENT_FIELD,
                    ValueImpl.IndependentImpl.class);
            if (!field.access().isPrivate() || unmodified == null || unmodified.isFalse()
                || independent == null || independent.isDependent()) {
                return no("field " + field + " unmodified=" + unmodified + " " + independent);
            }
        }
        for (MethodInfo method : type.constructorsAndMethods()) {
            if (!sharesOnlyImmutable(method, new HashSet<>())) return no("shares: " + method);
        }
        return true;
    }

    // the result and the parameters of the method: independent, or what they share is immutable or assumed so
    private boolean sharesOnlyImmutable(MethodInfo method, Set<MethodInfo> seen) {
        if (!seen.add(method)) return true;
        if (decidedIndependent(method)) return true;
        if (method.isAbstract()) {
            Set<MethodInfo> implementations = new HashSet<>();
            method.analysis().getOrDefault(PropertyImpl.IMPLEMENTATIONS, ValueImpl.SetOfMethodInfoImpl.EMPTY)
                    .methodInfoSet().forEach(implementations::add);
            // no implementation: a contract, or the default, made it dependent
            return !implementations.isEmpty() && implementations.stream().allMatch(m -> sharesOnlyImmutable(m, seen));
        }
        MethodLinkedVariables mlv = method.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                MethodLinkedVariablesImpl.class);
        if (mlv == null) return false;
        for (Iterable<Link> links : linksOf(mlv)) {
            for (Link link : links) {
                ParameterizedType reached = LinkToField.reachedFieldType(link, method);
                if (reached != null && !immutableOrAssumed(reached)) return no(method + " link " + link + " type " + reached);
            }
        }
        return true;
    }

    private static List<Iterable<Link>> linksOf(MethodLinkedVariables mlv) {
        List<Iterable<Link>> all = new ArrayList<>(mlv.ofParameters());
        if (mlv.ofReturnValue() != null) all.add(mlv.ofReturnValue());
        return all;
    }

    private static boolean decidedIndependent(MethodInfo method) {
        if (!method.isConstructor() && !method.noReturnValue()) {
            Value.Independent independent = method.analysis().getOrNull(PropertyImpl.INDEPENDENT_METHOD,
                    ValueImpl.IndependentImpl.class);
            if (independent == null || independent.isDependent()) return false;
        }
        for (ParameterInfo pi : method.parameters()) {
            Value.Independent independent = pi.analysis().getOrNull(PropertyImpl.INDEPENDENT_PARAMETER,
                    ValueImpl.IndependentImpl.class);
            if (independent == null || independent.isDependent()) return false;
        }
        return true;
    }
}
