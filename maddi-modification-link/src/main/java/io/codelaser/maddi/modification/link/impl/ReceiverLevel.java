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

import java.util.List;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;

/**
 * The receiver of a call decides, next to the callee, whether the call modifies it. Two rules, both sound,
 * neither waiting on an undecided value.
 * <p>
 * <b>Level rule</b>, gate {@code RECEIVERLEVEL} (environment, presence), off by default: on dogfood it costs some
 * 20 passes and two eventual survivors (docs/design/dispatch-narrowing.md §6). A call cannot modify a receiver
 * (or an argument) whose object is immutable with hidden content or better: its own fields cannot change through
 * any of its methods, whatever the callee's verdict says. The level is the receiver's <em>effective</em> one: the
 * static type's own verdict (the base type, not the deep immutability of the parameterized type, which folds the
 * type arguments in and says nothing about the container), improved by what the variable is known to HOLD --
 * {@code IMMUTABLE_FIELD} / {@code IMMUTABLE_PARAMETER}, the dynamic immutability of {@code DynamicImmutability}
 * in the analyzer. An undecided level is no evidence: the call is judged as before.
 * <p>
 * <b>Cone rule</b>, on by default, gate {@code NODISPATCHCONE}: an abstract callee's verdict is the union over
 * ALL its implementations, and only those that dispatch selects for the classes below the receiver's static type
 * can run ({@link DispatchCone}, one cone for this rule, the reachability pass and the eventual layer). The shape
 * that capped vavr's persistent collections ({@code VAVR.md} G1: {@code Value.isEmpty()} is modifying because
 * {@code Iterator} implements it by consuming; a {@code Cons} calling {@code tail.isEmpty()} on a {@code List}-typed
 * field reaches only {@code Cons}/{@code Nil}), and the one that shares the collection interfaces between mutable
 * and immutable implementations in Eclipse Collections and Guava. An undecided implementation counts as modifying,
 * as in {@code AbstractMethodAnalyzerImpl.methodNonModifying}, and the caller's verdict is upgradeable when it
 * decides.
 * <p>
 * Neither rule touches the type-immutability rule: a type's own abstract methods are still folded over the
 * implementations by the interface walk of {@code TypeImmutableAnalyzerImpl}; what changes is what a call on a
 * receiver of that type charges to the receiver, and so which fields and parameters come out modified.
 * {@code ShadowModificationPass} mirrors both: a face of a receiver at hc-level contributes no node, and a call
 * site with a cone is wired to the cone's implementations instead of to the callee.
 */
public final class ReceiverLevel {
    private static final Logger LOGGER = LoggerFactory.getLogger(ReceiverLevel.class);
    private static final String GATE = "RECEIVERLEVEL";

    private static volatile boolean enabled = Gate.isSet(GATE);

    static {
        if (enabled) LOGGER.info("Gate {} set: the receiver level rule active", GATE);
    }

    private ReceiverLevel() {
        // utility
    }

    /** The level rule's gate; the cone rule's is {@link DispatchCone#enabled()}. */
    public static boolean enabled() {
        return enabled;
    }

    /** Tests only: the gate is an environment variable, read once. */
    public static void setEnabled(boolean value) {
        enabled = value;
    }

    /**
     * The static type's own verdict improved by the variable's dynamic immutability; {@code null} when neither
     * says anything at hc-level or better (an undecided source type, a mutable or final-fields type, a variable
     * without a contract or inference on what it holds).
     */
    public static Value.Immutable effectiveLevel(Variable primary, ParameterizedType staticType) {
        Value.Immutable level = null;
        ParameterizedType pt = staticType != null ? staticType : primary == null ? null : primary.parameterizedType();
        if (pt != null && pt.arrays() == 0) {
            TypeInfo bestType = pt.bestTypeInfo();
            if (bestType != null) {
                Value.Immutable ofType = bestType.analysis().getOrNull(PropertyImpl.IMMUTABLE_TYPE,
                        ValueImpl.ImmutableImpl.class);
                if (ofType != null && ofType.isAtLeastImmutableHC()) level = ofType;
            }
        }
        Value.Immutable dynamic = dynamicLevel(primary);
        if (dynamic != null) level = level == null ? dynamic : level.max(dynamic);
        return level;
    }

    /** What the variable holds, by contract or inference: {@code IMMUTABLE_FIELD} / {@code IMMUTABLE_PARAMETER}. */
    private static Value.Immutable dynamicLevel(Variable primary) {
        Value.Immutable dynamic = switch (primary) {
            case FieldReference fr -> fr.fieldInfo().analysis().getOrNull(PropertyImpl.IMMUTABLE_FIELD,
                    ValueImpl.ImmutableImpl.class);
            case ParameterInfo pi -> pi.analysis().getOrNull(PropertyImpl.IMMUTABLE_PARAMETER,
                    ValueImpl.ImmutableImpl.class);
            case null, default -> null;
        };
        return dynamic != null && dynamic.isAtLeastImmutableHC() ? dynamic : null;
    }

    /** The level rule: the object the variable holds cannot be modified by any call. */
    public static boolean immutableObject(Variable primary, ParameterizedType staticType) {
        long start = DispatchProbe.start();
        boolean result = effectiveLevel(primary, staticType) != null;
        if (DispatchProbe.ON) DispatchProbe.record("receiverLevel.levelRule", start, result ? 1 : -1, 1);
        return result;
    }

    /**
     * The level rule on a declared type alone, for the shadow pass: the base type at hc-level or better. The
     * deep immutability of the parameterized type is what the pass used before this gate; it stays as the
     * second arm, so a fully immutable {@code String} parameter still counts when the gate is off.
     */
    public static boolean immutableBaseType(ParameterizedType pt) {
        if (pt == null || pt.arrays() > 0) return false;
        TypeInfo bestType = pt.bestTypeInfo();
        if (bestType == null) return false;
        Value.Immutable ofType = bestType.analysis().getOrNull(PropertyImpl.IMMUTABLE_TYPE, ValueImpl.ImmutableImpl.class);
        return ofType != null && ofType.isAtLeastImmutableHC();
    }

    /**
     * The cone rule for the receiver: {@code TRUE} when every implementation of the abstract callee in the cone
     * of the receiver's static type is non-modifying, {@code FALSE} when one is modifying or undecided,
     * {@code null} when the rule does not apply (concrete or contracted callee, jar type, no implementation in
     * the cone, the callee's own type). Every implementation read is reported to {@code dependsOn}: the caller's
     * verdict now rests on it, and the worklist must re-link the caller when it decides (the callee's own
     * summary, which the worklist already tracks, does not change when a cone member does).
     */
    public static Value.Bool coneNonModifying(MethodInfo callee, ParameterizedType receiverType,
                                              Consumer<MethodInfo> dependsOn) {
        List<MethodInfo> cone = coneImplementations(callee, receiverType);
        if (cone == null) return null;
        for (MethodInfo implementation : cone) {
            dependsOn.accept(implementation);
            Value.Bool nonModifying = implementation.analysis().getOrDefault(PropertyImpl.NON_MODIFYING_METHOD,
                    ValueImpl.BoolImpl.FALSE);
            if (nonModifying.isFalse()) return ValueImpl.BoolImpl.FALSE;
        }
        // the cone excuses a call the union charges
        if (DispatchProbe.ON && callee.isModifying()) DispatchProbe.count("receiverLevel.method.excused");
        return ValueImpl.BoolImpl.TRUE;
    }

    /** The cone rule for a parameter of the abstract callee, over the implementations' parameter at the same index. */
    public static Value.Bool coneUnmodifiedParameter(ParameterInfo pi, ParameterizedType receiverType,
                                                     Consumer<MethodInfo> dependsOn) {
        List<MethodInfo> cone = coneImplementationsForParameter(pi, receiverType);
        if (cone == null) return null;
        for (MethodInfo implementation : cone) {
            dependsOn.accept(implementation);
            Value.Bool unmodified = implementation.parameters().get(pi.index()).analysis()
                    .getOrDefault(PropertyImpl.UNMODIFIED_PARAMETER, ValueImpl.BoolImpl.FALSE);
            if (unmodified.isFalse()) return ValueImpl.BoolImpl.FALSE;
        }
        if (DispatchProbe.ON && pi.isModified()) DispatchProbe.count("receiverLevel.parameter.excused");
        return ValueImpl.BoolImpl.TRUE;
    }

    /**
     * The implementations of the callee that a receiver of the given static type can dispatch to, or {@code null}
     * when the cone rule does not apply to this call: {@link DispatchCone}, gated by it. The shadow pass wires a call
     * site's receiver nodes to exactly these, instead of to the callee.
     */
    public static List<MethodInfo> coneImplementations(MethodInfo callee, ParameterizedType receiverType) {
        return DispatchCone.cone(callee, receiverType);
    }

    /** As {@link #coneImplementations}, for the callee's parameter: its own contract counts, and the arity must agree. */
    public static List<MethodInfo> coneImplementationsForParameter(ParameterInfo pi, ParameterizedType receiverType) {
        if (DispatchCone.contracted(pi)) return null;
        List<MethodInfo> cone = DispatchCone.cone(pi.methodInfo(), receiverType);
        if (cone == null) return null;
        for (MethodInfo implementation : cone) {
            if (pi.index() >= implementation.parameters().size()) return null; // arity differs: no evidence
        }
        return cone;
    }
}
