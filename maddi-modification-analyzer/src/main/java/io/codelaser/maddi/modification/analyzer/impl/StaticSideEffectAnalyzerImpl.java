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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.element.Element;
import io.codelaser.maddi.cst.api.expression.Assignment;
import io.codelaser.maddi.cst.api.expression.ConstructorCall;
import io.codelaser.maddi.cst.api.expression.Expression;
import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.expression.MethodReference;
import io.codelaser.maddi.cst.api.expression.VariableExpression;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.statement.ExplicitConstructorInvocation;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.common.util.Culprits;
import io.codelaser.maddi.modification.common.util.OwnStaticState;
import io.codelaser.maddi.modification.common.util.TolerantWrite;

/**
 * Computes {@link PropertyImpl#STATIC_STATE_MODIFIED_METHOD}, the types whose static state a method modifies, and
 * from it {@link PropertyImpl#STATIC_SIDE_EFFECTS_METHOD}: a method has a static side effect when that set holds a
 * type <em>other</em> than its own primary type and its parent types (road-to-immutability §050, "Static side
 * effects"). A method adds to its set the owner of each static field it assigns or makes a modifying call on
 * ({@code Other.COUNTER.incrementAndGet()}; not {@code System.out.println(...)}: {@code System.out} is
 * {@code @IgnoreModifications}, nor a logger's {@code LOG.info(...)}, an {@code @IgnoreModifications} method), and the sets of the methods and
 * constructors it calls or references ({@code Counter::next}, as a lambda calling it), static or instance. A
 * constructor's set includes what the instance fields' initializers modify: they run as part of it. So {@code Counter.next()} incrementing its own static counter has no
 * static side effect, while {@code Client.twice()} calling it has one: Counter's state is not Client's
 * (CodeLaser/maddi-mod#65). A callee contracted {@code @StaticSideEffects} on the library's safe surface (an AAPI
 * declaration such as {@code System.setOut}, whose effect is not visible from source; see
 * {@code maddi-aapi-archive .../jdk/JavaLang.java}) adds {@code java.lang.Object}: global state the contract does not
 * name, never a caller's own.
 * <p>
 * It is informational — it does not cap immutability (which inspects only the type's own fields) — and it is the
 * <b>global-escape arm</b> of the {@code @IgnoreModifications} confinement guard: a modification reached through
 * the ignored stratum that is a static side effect has left it.
 * <p>
 * Additive: it writes only its own properties and changes no existing verdict. On by default; a run can switch it
 * off ({@code ModificationOptions.staticSideEffects}).
 */
public class StaticSideEffectAnalyzerImpl {
    // non-final: a run's ModificationOptions can switch it off
    public static boolean ENABLED = true;

    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(StaticSideEffectAnalyzerImpl.class);
    // SSETRACE=<substring>[,<substring>...] (diagnostic): log each decision of a method whose name holds one, with
    // what it waited for or dropped under cycle breaking
    private static final String[] TRACE = System.getenv("SSETRACE") == null ? null
            : System.getenv("SSETRACE").split(",");

    private static boolean traced(MethodInfo mi) {
        if (TRACE == null) return false;
        String fqn = mi.fullyQualifiedName();
        for (String t : TRACE) if (!t.isBlank() && fqn.contains(t)) return true;
        return false;
    }

    /*
     Under cycle breaking, a callee of another type still undecided contributed nothing: the caller's set missed what
     the callee modifies, and a cold run settled below a seeded run, where the callee was decided (fernflower's
     Statement.collapseNodesToStatement dropped SwitchStatement.sortEdgesAndNodes, decided a moment later as modifying
     DecompilerContext through a new BasicBlockStatement and Statement's cancellationManager initializer). Instead,
     the fixpoint group takes the undecided callees' closure across types; only the type's own methods are written.
     NOCBSTATICCLOSURE restores the old behaviour.
     */
    private static final boolean CB_CLOSURE = System.getenv("NOCBSTATICCLOSURE") == null;
    /*
     #195, gate SSEREVISIT: a decided method is decided again in every pass before cycle breaking. A modifying call
     on a static field reads the callee's NON_MODIFYING_METHOD as it stands, and that can still change: Guava's
     WildcardTypeImpl.<init> took {JavaVersion} from 'JavaVersion.CURRENT.usedInGenericType(...)' while that was
     provisionally modifying, kept it when it became non-modifying, and made Types.subtypeOf and five other factories
     modifying in some pass orders and not in others.
     */
    // default since 12-19; gate NOSSEREVISIT: decided once, as before
    private static final boolean REVISIT = System.getenv("NOSSEREVISIT") == null;
    // how far a culprit is followed into the callees
    private static final int CULPRIT_DEPTH = 6;

    private final AtomicInteger propertyChanges;
    private final TypeInfo global;

    /**
     * @param global {@code java.lang.Object}: what a contracted {@code @StaticSideEffects} callee adds to its
     *               caller's set
     */
    public StaticSideEffectAnalyzerImpl(AtomicInteger propertyChanges, TypeInfo global) {
        this.propertyChanges = propertyChanges;
        this.global = global;
    }

    /*
     The methods of one type are decided together, to a fixpoint: a method calling another of the same type (or
     itself) takes that one's set as it grows, instead of waiting for it. A method whose set depends on a decision
     still out elsewhere (a callee of another type, a modifying call whose NON_MODIFYING_METHOD is not in) waits, as
     does every method of the type that calls it; under cycle breaking it decides with what is known.
     */
    public void go(TypeInfo typeInfo, boolean activateCycleBreaking) {
        if (!ENABLED) return;
        List<MethodInfo> own = typeInfo.constructorAndMethodStream()
                .filter(mi -> (REVISIT && !activateCycleBreaking || !decided(mi)) && computable(mi)).toList();
        if (own.isEmpty()) return;
        List<MethodInfo> group = activateCycleBreaking && CB_CLOSURE ? undecidedClosure(own) : own;
        Map<MethodInfo, Set<TypeInfo>> sets = new LinkedHashMap<>();
        Set<MethodInfo> waiting = new HashSet<>();
        group.forEach(mi -> sets.put(mi, new HashSet<>()));
        boolean changed = true;
        while (changed) {
            changed = false;
            for (MethodInfo mi : group) {
                Set<MethodInfo> inGroup = new HashSet<>();
                // any growth counts, also what collect adds itself (a static write, a decided callee's set): counting
                // only the in-group copies ended the loop while a member earlier in the order had not yet taken a
                // later member's new set (fernflower: SwitchStatement.sortEdgesAndNodes stayed empty while its
                // callee replaceNullStatementsWithBasicBlocks held DecompilerContext)
                int before = sets.get(mi).size();
                boolean waits = collect(mi, sets, inGroup, activateCycleBreaking);
                if (!waits && inGroup.stream().anyMatch(waiting::contains)) waits = true;
                if (waits && waiting.add(mi)) changed = true;
                for (MethodInfo callee : inGroup) {
                    sets.get(mi).addAll(sets.get(callee));
                }
                if (sets.get(mi).size() != before) changed = true;
            }
        }
        if (TRACE != null && own.stream().anyMatch(StaticSideEffectAnalyzerImpl::traced)) {
            for (MethodInfo g : group) {
                LOGGER.info("SSETRACE   group of {}: {} = {}{}{}", typeInfo, g, sets.get(g),
                        waiting.contains(g) ? " WAITING" : "", own.contains(g) ? " (own)" : "");
            }
        }
        for (MethodInfo mi : own) {
            if (waiting.contains(mi)) continue;
            Set<TypeInfo> set = sets.get(mi);
            boolean sse = set.stream().anyMatch(owner -> escapes(mi, owner));
            if (traced(mi)) {
                LOGGER.info("SSETRACE decide {} = {} sse={} cycleBreaking={} group={}", mi, set, sse,
                        activateCycleBreaking, group.size());
            }
            if (REVISIT && !activateCycleBreaking) {
                // the set is a function of the callees' verdicts as they stand, which can still move towards
                // non-modifying: it is replaced, not only grown (TolerantWrite refuses a smaller set)
                if (replace(mi, PropertyImpl.STATIC_STATE_MODIFIED_METHOD, new ValueImpl.SetOfTypeInfoImpl(Set.copyOf(set)))) {
                    propertyChanges.incrementAndGet();
                }
                if (replace(mi, PropertyImpl.STATIC_SIDE_EFFECTS_METHOD, ValueImpl.BoolImpl.from(sse))) {
                    propertyChanges.incrementAndGet();
                }
            } else {
                if (TolerantWrite.setAllowControlledOverwrite(mi.analysis(), PropertyImpl.STATIC_STATE_MODIFIED_METHOD,
                        new ValueImpl.SetOfTypeInfoImpl(Set.copyOf(set)), mi)) {
                    propertyChanges.incrementAndGet();
                }
                if (TolerantWrite.setAllowControlledOverwrite(mi.analysis(), PropertyImpl.STATIC_SIDE_EFFECTS_METHOD,
                        ValueImpl.BoolImpl.from(sse), mi)) {
                    propertyChanges.incrementAndGet();
                }
            }
            if (sse && Culprits.ENABLED && !mi.analysis().haveAnalyzedValueFor(PropertyImpl.STATIC_SIDE_EFFECTS_CULPRIT_METHOD)) {
                List<Value.Culprit.Step> steps = culprit(mi, owner -> escapes(mi, owner), sets, 0, new HashSet<>());
                // display data: not a verdict, so not counted as a property change
                if (!steps.isEmpty()) {
                    mi.analysis().set(PropertyImpl.STATIC_SIDE_EFFECTS_CULPRIT_METHOD, new ValueImpl.CulpritImpl(steps));
                }
            }
        }
    }

    /*
     The first statement of mi's body (in visiting order) that modifies the static state of a type 'wanted' accepts:
     an assignment to, or a modifying call on, such a static field, or a call of a method or constructor whose set
     holds one. A call is followed into the callee for the type it contributes, so the chain ends at the
     assignment or modifying call itself, or at a callee without a body (a contract); a call whose callee yields no
     chain is passed over. Empty when nothing is found.
     */
    private List<Value.Culprit.Step> culprit(MethodInfo mi, Predicate<TypeInfo> wanted,
                                            Map<MethodInfo, Set<TypeInfo>> group, int depth, Set<MethodInfo> visited) {
        if (!visited.add(mi) || depth > CULPRIT_DEPTH) return List.of();
        List<Value.Culprit.Step> found = new ArrayList<>();
        Predicate<Element> visitor = e -> {
            if (!found.isEmpty()) return false;
            FieldReference direct = directStaticModification(e);
            if (direct != null && wanted.test(direct.fieldInfo().owner())) {
                String what = e instanceof Assignment ? "assigns " : "modifies ";
                found.add(Culprits.step(mi, e, what + name(direct)));
                return false;
            }
            MethodInfo callee = callee(e);
            if (callee != null) {
                Set<TypeInfo> set = group.containsKey(callee) ? group.get(callee) : modified(callee);
                TypeInfo owner = set.stream().filter(wanted).findFirst().orElse(null);
                if (owner != null) {
                    if (!computable(callee)) {
                        found.add(Culprits.step(mi, e, Culprits.describeCall(e, callee) + ", contracted @StaticSideEffects"));
                        return false;
                    }
                    // a call whose callee yields no chain is no culprit: a recursive call (the callee is already
                    // being walked, LambdaProcessor.processClass(child) first in its own body), or one past the
                    // depth. The walk goes on to the next statement.
                    List<Value.Culprit.Step> inCallee = culprit(callee, owner::equals, group, depth + 1, visited);
                    if (!inCallee.isEmpty()) {
                        found.add(Culprits.step(mi, e, Culprits.describeCall(e, callee)));
                        found.addAll(inCallee);
                        return false;
                    }
                }
            }
            return true;
        };
        mi.methodBody().visit(visitor);
        if (found.isEmpty() && mi.isConstructor()) instanceInitializers(mi.typeInfo()).forEach(i -> i.visit(visitor));
        return found;
    }

    private static String name(FieldReference fr) {
        return fr.fieldInfo().owner().simpleName() + "." + fr.fieldInfo().name();
    }

    /*
     The static field (or the static root of a field chain) that e assigns, or makes a modifying call on; null for
     anything else, an @IgnoreModifications field or method included. A call whose NON_MODIFYING_METHOD is not in
     counts, as it does in collect under cycle breaking, the only time one is still out at a decision.
     */
    private static FieldReference directStaticModification(Element e) {
        if (e instanceof Assignment a && OwnStaticState.staticRoot(a.variableTarget()) instanceof FieldReference fr) {
            return fr;
        }
        if (e instanceof MethodCall mc && mc.object() instanceof VariableExpression ve
            && OwnStaticState.staticRoot(ve.variable()) instanceof FieldReference fr && !mc.methodInfo().isIgnoreModification()) {
            Value.Bool nonModifying = mc.methodInfo().analysis()
                    .getOrNull(PropertyImpl.NON_MODIFYING_METHOD, ValueImpl.BoolImpl.class);
            if (nonModifying == null || nonModifying.isFalse()) return fr;
        }
        return null;
    }

    private static MethodInfo callee(Element e) {
        return switch (e) {
            case MethodCall mc -> mc.methodInfo();
            // 'new X(a) { }' runs the superclass constructor X(a) (maddi#214)
            case ConstructorCall cc -> cc.constructor();
            case ExplicitConstructorInvocation eci -> eci.methodInfo();
            case MethodReference mr -> mr.methodInfo();
            default -> null;
        };
    }

    /*
     An object with no state to modify: of a final type without an instance field, its own or a superclass's. A Kotlin
     companion or `object` usually is one, and `Outer.Companion.f()` -- every @JvmStatic facade's body -- then
     modifies no static state, whatever f's verdict: what f does to static state is its own set, taken as a callee's.
     Under cycle breaking a call whose NON_MODIFYING_METHOD was not in yet counted as modifying: fernflower's
     IfHelper.mergeAllIfs, whose companion calls an abandoned reorderIf (maddi-mod#145).
     */
    private static boolean stateless(Variable variable) {
        TypeInfo type = variable.parameterizedType().typeInfo();
        if (type == null || !type.isFinal() || variable.parameterizedType().arrays() > 0) return false;
        for (TypeInfo t = type; t != null && !t.isJavaLangObject(); t = t.parentClass() == null ? null : t.parentClass().typeInfo()) {
            if (t.fields().stream().anyMatch(f -> !f.isStatic())) return false;
        }
        return true;
    }

    /*
     Adds to sets.get(mi) what mi's body modifies itself and what its decided callees modify; collects the callees
     of the group in inGroup. Returns true when the set depends on a decision still out.
     */
    private boolean collect(MethodInfo mi, Map<MethodInfo, Set<TypeInfo>> sets, Set<MethodInfo> inGroup,
                            boolean activateCycleBreaking) {
        Set<TypeInfo> set = sets.get(mi);
        boolean[] waits = {false};
        Predicate<Element> visitor = e -> {
            // assignment to a static field or a field of one: 'Other.STATIC = ...', 'count++', 'Other.STATIC.count
            // = 5'; not to an @IgnoreModifications one
            if (e instanceof Assignment a && OwnStaticState.staticRoot(a.variableTarget()) instanceof FieldReference fr) {
                set.add(fr.fieldInfo().owner());
            }
            // modifying call on a static field or a field of one: 'Other.STATIC.add(...)', 'Other.STATIC.list.add(..)'.
            // Not on an @IgnoreModifications field ('System.out.println(...)', road §050), nor of an
            // @IgnoreModifications method ('LOG.info(...)')
            if (e instanceof MethodCall mc && mc.object() instanceof VariableExpression ve
                && OwnStaticState.staticRoot(ve.variable()) instanceof FieldReference fr && !mc.methodInfo().isIgnoreModification()
                && !stateless(ve.variable())) {
                Value.Bool nonModifying = mc.methodInfo().analysis()
                        .getOrNull(PropertyImpl.NON_MODIFYING_METHOD, ValueImpl.BoolImpl.class);
                if (nonModifying == null && !activateCycleBreaking) waits[0] = true;
                else if (nonModifying == null || nonModifying.isFalse()) set.add(fr.fieldInfo().owner());
            }
            // what the callee modifies, static or instance method, constructor, this(...) or super(...); a method
            // or constructor reference as a lambda calling it, whose body counts as if it ran here
            MethodInfo callee = callee(e);
            if (callee != null) {
                if (sets.containsKey(callee)) inGroup.add(callee);
                else if (decided(callee)) set.addAll(modified(callee));
                else if (computable(callee) && !activateCycleBreaking) waits[0] = true;
                else if (computable(callee) && traced(mi)) {
                    LOGGER.info("SSETRACE {} drops undecided callee {} under cycle breaking", mi, callee);
                }
            }
            return true;
        };
        mi.methodBody().visit(visitor);
        // an instance field's initializer runs in every constructor, as if written there ('int id = next++;')
        if (mi.isConstructor()) instanceInitializers(mi.typeInfo()).forEach(i -> i.visit(visitor));
        return waits[0];
    }

    private static boolean replace(MethodInfo mi, io.codelaser.maddi.cst.api.analysis.Property property,
                                   io.codelaser.maddi.cst.api.analysis.Value value) {
        io.codelaser.maddi.cst.api.analysis.Value current = mi.analysis().getOrNull(property,
                (Class<io.codelaser.maddi.cst.api.analysis.Value>) (Class<?>) value.getClass());
        if (value.equals(current)) return false;
        mi.analysis().overwrite(property, value);
        return true;
    }

    // own, followed by every undecided, computable method they reach through calls, across types
    private static List<MethodInfo> undecidedClosure(List<MethodInfo> own) {
        Set<MethodInfo> seen = new LinkedHashSet<>(own);
        Deque<MethodInfo> todo = new ArrayDeque<>(own);
        while (!todo.isEmpty()) {
            MethodInfo mi = todo.removeFirst();
            Predicate<Element> visitor = e -> {
                MethodInfo callee = callee(e);
                if (callee != null && !decided(callee) && computable(callee) && seen.add(callee)) {
                    todo.addLast(callee);
                }
                return true;
            };
            mi.methodBody().visit(visitor);
            if (mi.isConstructor()) instanceInitializers(mi.typeInfo()).forEach(i -> i.visit(visitor));
        }
        return List.copyOf(seen);
    }

    // the initializers of the type's instance fields; a static field's is the construction of the static state
    private static List<Expression> instanceInitializers(TypeInfo typeInfo) {
        return typeInfo.fields().stream()
                .filter(fi -> !fi.isStatic() && fi.initializer() != null && !fi.initializer().isEmpty())
                .map(FieldInfo::initializer).toList();
    }

    // decided: computed here, or contracted (SourceContractMaterializer, an AAPI declaration)
    private static boolean decided(MethodInfo mi) {
        return mi.analysis().haveAnalyzedValueFor(PropertyImpl.STATIC_SIDE_EFFECTS_METHOD);
    }

    // a body this analyzer will decide; a shallow or abstract method is a static side effect only by contract
    private static boolean computable(MethodInfo mi) {
        return !mi.isAbstract() && (!mi.methodBody().isEmpty()
                                    || mi.isConstructor() && !instanceInitializers(mi.typeInfo()).isEmpty());
    }

    private Set<TypeInfo> modified(MethodInfo callee) {
        Set<TypeInfo> set = callee.analysis().getOrDefault(PropertyImpl.STATIC_STATE_MODIFIED_METHOD,
                ValueImpl.SetOfTypeInfoImpl.EMPTY).typeInfoSet();
        boolean contracted = callee.analysis().getOrDefault(PropertyImpl.STATIC_SIDE_EFFECTS_METHOD,
                ValueImpl.BoolImpl.FALSE).isTrue();
        if (!contracted || !set.isEmpty()) return set;
        return Set.of(global); // a contract: global state it does not name
    }

    /**
     * Does a modification of the static state of {@code owner} escape {@code methodInfo}'s own? The static state of
     * its primary type (or a nested type of it) is the type's own, a modification of the method, not a side effect;
     * so is a parent type's (road §050, {@link OwnStaticState}).
     */
    private static boolean escapes(MethodInfo methodInfo, TypeInfo owner) {
        return !OwnStaticState.owns(methodInfo, owner);
    }
}
