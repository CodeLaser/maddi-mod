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
import java.util.Comparator;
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

import io.codelaser.maddi.cst.api.analysis.Value;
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
import io.codelaser.maddi.modification.common.util.CulpritKind;
import io.codelaser.maddi.modification.common.util.Culprits;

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
 * own methods are written. Additive: it writes only its own property, and when a run asks for culprits, why
 * ({@link PropertyImpl#EXTERNAL_EFFECTS_CULPRIT_METHOD}). Gate NOEXTERNALEFFECTS switches it off.
 */
public class ExternalEffectsAnalyzerImpl {
    // non-final: a test or a run can switch it off
    public static boolean ENABLED = System.getenv("NOEXTERNALEFFECTS") == null;

    // a culprit is followed this far into the callees; the last step then names the kind, as a contract's does. More than
    // for a static side effect: the contracted library method can be many calls away
    private static final int CULPRIT_DEPTH = 30;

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
            if (Culprits.ENABLED && !sets.get(mi).isEmpty()) {
                List<Value.Culprit.Step> steps = culprits(mi, sets);
                // display data: not a verdict, so not counted as a property change
                if (!steps.isEmpty()) {
                    mi.analysis().set(PropertyImpl.EXTERNAL_EFFECTS_CULPRIT_METHOD, new ValueImpl.CulpritImpl(steps));
                }
            }
        }
    }

    /*
     Why mi has its effects (#287): the chain of the first statement that brings one in. With Culprits.ALL_REASONS, one
     chain per kind of effect, each opened by a step with a CulpritKind.
     */
    private static List<Value.Culprit.Step> culprits(MethodInfo mi, Map<MethodInfo, Set<String>> sets) {
        if (!Culprits.ALL_REASONS) return culprit(mi, sets.get(mi), sets, 0, new HashSet<>());
        List<Value.Culprit.Step> all = new ArrayList<>();
        for (String kind : sets.get(mi)) all.addAll(culprit(mi, Set.of(kind), sets, 0, new HashSet<>()));
        return all;
    }

    /*
     The first call in mi's body (in visiting order), or for an abstract method the first implementation, that has one of
     the wanted kinds, followed into the callee down to a contracted method. A callee without a chain of its own, already
     being walked in a recursion, is passed over. Empty when nothing is found.
     */
    private static List<Value.Culprit.Step> culprit(MethodInfo mi, Set<String> wanted, Map<MethodInfo, Set<String>> sets,
                                                    int depth, Set<MethodInfo> visited) {
        if (!visited.add(mi)) return List.of();
        List<Value.Culprit.Step> found = new ArrayList<>();
        if (mi.isAbstract()) {
            // in a fixed order: the implementations are a set
            for (MethodInfo implementation : implementations(mi).stream()
                    .sorted(Comparator.comparing(MethodInfo::fullyQualifiedName)).toList()) {
                String text = "implemented by " + implementation.typeInfo().simpleName() + "." + implementation.name()
                              + "(..)";
                if (follow(mi, implementation, implementation, implementation, text, wanted, sets, depth, visited, found)) {
                    break;
                }
            }
            return found;
        }
        visitBody(mi, e -> {
            if (!found.isEmpty()) return false;
            for (MethodInfo callee : callees(e)) {
                if (follow(mi, mi, callee, e, Culprits.describeCall(e, callee), wanted, sets, depth, visited, found)) {
                    return false;
                }
            }
            return true;
        });
        return found;
    }

    // adds the step at e, in the file of 'in', and what follows it in the callee; false when the callee explains nothing
    private static boolean follow(MethodInfo mi, MethodInfo in, MethodInfo callee, Element e, String text,
                                  Set<String> wanted, Map<MethodInfo, Set<String>> sets, int depth,
                                  Set<MethodInfo> visited, List<Value.Culprit.Step> found) {
        // sorted: the same kind in every run
        String kind = new TreeSet<>(sets.containsKey(callee) ? sets.get(callee) : kinds(callee)).stream()
                .filter(wanted::contains).findFirst().orElse(null);
        if (kind == null) return false;
        List<Value.Culprit.Step> inCallee = List.of();
        String end = "";
        if (!computable(callee) && (!callee.isAbstract() || implementations(callee).isEmpty())) {
            end = ", contracted @ExternalEffects(\"" + kind + "\")";
        } else if (depth >= CULPRIT_DEPTH) {
            end = ", with @ExternalEffects(\"" + kind + "\")";
        } else {
            // from here on one kind: the chain explains that one, to its end
            inCallee = culprit(callee, Set.of(kind), sets, depth + 1, visited);
            if (inCallee.isEmpty()) return false;
        }
        found.add(depth == 0 ? Culprits.step(in, e, text + end, CulpritKind.EXTERNAL_EFFECT, mi, callee)
                : Culprits.step(in, e, text + end));
        found.addAll(inCallee);
        return true;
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
