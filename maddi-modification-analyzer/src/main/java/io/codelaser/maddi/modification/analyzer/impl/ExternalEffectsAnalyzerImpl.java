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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import io.codelaser.maddi.cst.api.element.Element;
import io.codelaser.maddi.cst.api.expression.ConstructorCall;
import io.codelaser.maddi.cst.api.expression.Expression;
import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.expression.MethodReference;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.statement.ExplicitConstructorInvocation;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;

/**
 * Computes {@link PropertyImpl#EXTERNAL_EFFECTS_METHOD} for source methods: the kinds of effect outside the heap
 * (file system, process, network, class initialization) a method has through the methods and constructors it calls
 * or references. The kinds start at the library methods contracted {@code @ExternalEffects} in the annotated APIs
 * ({@code File.delete()}, {@code Files.write}, {@code new FileOutputStream(f)}, {@code Class.forName}); a method
 * takes the union of its callees' kinds. A lambda's body counts as part of the method it is written in (the method
 * body's visit enters it), and so do the bodies of the methods of an anonymous class created there. A call of an
 * abstract method takes the union of its analysed implementations' kinds. A constructor includes what the instance
 * fields' initializers call.
 * <p>
 * Modification is about the heap, so this property is what tells a non-modifying call that may be dropped from one
 * that may not (CodeLaser/deduplication#13): {@code boolean ok = f.delete();} with {@code ok} unused.
 * <p>
 * The sets only grow from contracts and callees; no verdict of the modification analysis enters. So the methods
 * of one type are decided together, to a fixpoint, and a method whose callee of another type is still undecided
 * waits; under cycle breaking the undecided callees' closure across types is taken as one group, and only the type's
 * own methods are written. Additive: it writes only its own property. Gate NOEXTERNALEFFECTS switches it off.
 */
public class ExternalEffectsAnalyzerImpl {
    // non-final: a test or a run can switch it off
    public static boolean ENABLED = System.getenv("NOEXTERNALEFFECTS") == null;

    private final AtomicInteger propertyChanges;

    public ExternalEffectsAnalyzerImpl(AtomicInteger propertyChanges) {
        this.propertyChanges = propertyChanges;
    }

    public void go(TypeInfo typeInfo, boolean activateCycleBreaking) {
        if (!ENABLED) return;
        List<MethodInfo> own = typeInfo.constructorAndMethodStream()
                .filter(mi -> !decided(mi) && (computable(mi) || mi.isAbstract())).toList();
        if (own.isEmpty()) return;
        List<MethodInfo> group = activateCycleBreaking ? undecidedClosure(own) : own;
        Map<MethodInfo, Set<String>> sets = new LinkedHashMap<>();
        Set<MethodInfo> waiting = new HashSet<>();
        group.forEach(mi -> sets.put(mi, new TreeSet<>()));
        boolean changed = true;
        while (changed) {
            changed = false;
            for (MethodInfo mi : group) {
                Set<MethodInfo> inGroup = new HashSet<>();
                int before = sets.get(mi).size();
                boolean waits = collect(mi, sets, inGroup, activateCycleBreaking);
                if (!waits && inGroup.stream().anyMatch(waiting::contains)) waits = true;
                if (waits && waiting.add(mi)) changed = true;
                for (MethodInfo callee : inGroup) sets.get(mi).addAll(sets.get(callee));
                if (sets.get(mi).size() != before) changed = true;
            }
        }
        for (MethodInfo mi : own) {
            if (waiting.contains(mi)) continue;
            mi.analysis().set(PropertyImpl.EXTERNAL_EFFECTS_METHOD,
                    new ValueImpl.SetOfStringsImpl(Set.copyOf(sets.get(mi))));
            propertyChanges.incrementAndGet();
        }
    }

    /*
     Adds to sets.get(mi) the kinds of mi's decided callees; collects the callees of the group in inGroup. Returns true
     when the set depends on a callee still undecided.
     */
    private static boolean collect(MethodInfo mi, Map<MethodInfo, Set<String>> sets, Set<MethodInfo> inGroup,
                                   boolean activateCycleBreaking) {
        Set<String> set = sets.get(mi);
        boolean[] waits = {false};
        if (mi.isAbstract()) {
            // the analysed implementations: a call of the abstract method runs one of them
            for (MethodInfo implementation : implementations(mi)) {
                if (contribute(implementation, set, sets, inGroup, activateCycleBreaking)) waits[0] = true;
            }
            return waits[0];
        }
        visitBody(mi, e -> {
            for (MethodInfo callee : callees(e)) {
                if (contribute(callee, set, sets, inGroup, activateCycleBreaking)) waits[0] = true;
            }
            return true;
        });
        return waits[0];
    }

    // true when the callee is undecided and must be waited for
    private static boolean contribute(MethodInfo callee, Set<String> set, Map<MethodInfo, Set<String>> sets,
                                      Set<MethodInfo> inGroup, boolean activateCycleBreaking) {
        if (sets.containsKey(callee)) {
            inGroup.add(callee);
            return false;
        }
        if (decided(callee)) {
            set.addAll(kinds(callee));
            return false;
        }
        return (computable(callee) || callee.isAbstract() && !implementations(callee).isEmpty())
               && !activateCycleBreaking;
    }

    // the methods and constructors e calls or references
    private static List<MethodInfo> callees(Element e) {
        MethodInfo callee = switch (e) {
            case MethodCall mc -> mc.methodInfo();
            case ConstructorCall cc -> cc.constructor();
            case ExplicitConstructorInvocation eci -> eci.methodInfo();
            case MethodReference mr -> mr.methodInfo();
            default -> null;
        };
        return callee == null ? List.of() : List.of(callee);
    }

    /*
     The body of mi, with the instance initializers of a constructor, and the bodies of the methods of the anonymous
     classes created in it ('new Runnable() { public void run() { f.delete(); } }'), which the visit does not enter:
     they count as part of mi, as a lambda's body does.
     */
    private static void visitBody(MethodInfo mi, Predicate<Element> visitor) {
        Predicate<Element> withAnonymous = e -> {
            if (e instanceof ConstructorCall cc && cc.anonymousClass() != null) {
                cc.anonymousClass().constructorAndMethodStream()
                        .filter(m -> !m.methodBody().isEmpty())
                        .forEach(m -> visitBody(m, visitor));
            }
            return visitor.test(e);
        };
        mi.methodBody().visit(withAnonymous);
        if (mi.isConstructor()) instanceInitializers(mi.typeInfo()).forEach(i -> i.visit(withAnonymous));
    }

    private static Set<String> kinds(MethodInfo mi) {
        return mi.analysis().getOrDefault(PropertyImpl.EXTERNAL_EFFECTS_METHOD, ValueImpl.SetOfStringsImpl.EMPTY_SET)
                .set();
    }

    private static List<MethodInfo> implementations(MethodInfo mi) {
        List<MethodInfo> list = new ArrayList<>();
        mi.analysis().getOrDefault(PropertyImpl.IMPLEMENTATIONS, ValueImpl.SetOfMethodInfoImpl.EMPTY)
                .methodInfoSet().forEach(list::add);
        return list;
    }

    // own, followed by every undecided method they reach through calls and implementations, across types
    private static List<MethodInfo> undecidedClosure(List<MethodInfo> own) {
        Set<MethodInfo> seen = new LinkedHashSet<>(own);
        Deque<MethodInfo> todo = new ArrayDeque<>(own);
        while (!todo.isEmpty()) {
            MethodInfo mi = todo.removeFirst();
            List<MethodInfo> reached = new ArrayList<>();
            if (mi.isAbstract()) {
                reached.addAll(implementations(mi));
            } else {
                visitBody(mi, e -> {
                    reached.addAll(callees(e));
                    return true;
                });
            }
            for (MethodInfo callee : reached) {
                if (!decided(callee) && (computable(callee) || callee.isAbstract()) && seen.add(callee)) {
                    todo.addLast(callee);
                }
            }
        }
        return List.copyOf(seen);
    }

    private static List<Expression> instanceInitializers(TypeInfo typeInfo) {
        return typeInfo.fields().stream()
                .filter(fi -> !fi.isStatic() && fi.initializer() != null && !fi.initializer().isEmpty())
                .map(FieldInfo::initializer).toList();
    }

    // decided: computed here, or contracted (an AAPI declaration)
    private static boolean decided(MethodInfo mi) {
        return mi.analysis().haveAnalyzedValueFor(PropertyImpl.EXTERNAL_EFFECTS_METHOD);
    }

    // a body this analyzer will decide; a library method has kinds only by contract
    private static boolean computable(MethodInfo mi) {
        return !mi.isAbstract() && !mi.typeInfo().compilationUnit().externalLibrary()
               && (!mi.methodBody().isEmpty()
                   || mi.isConstructor() && !instanceInitializers(mi.typeInfo()).isEmpty());
    }
}
