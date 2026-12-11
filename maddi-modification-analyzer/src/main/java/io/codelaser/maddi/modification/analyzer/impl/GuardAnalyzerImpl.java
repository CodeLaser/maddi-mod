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

import static io.codelaser.maddi.cst.impl.analysis.PropertyImpl.*;
import static io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.METHOD_LINKS;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.codelaser.maddi.annotation.Independent;
import io.codelaser.maddi.cst.api.analysis.Message;
import io.codelaser.maddi.cst.api.analysis.Property;
import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.element.Source;
import io.codelaser.maddi.cst.api.expression.Assignment;
import io.codelaser.maddi.cst.api.expression.ConstructorCall;
import io.codelaser.maddi.cst.api.expression.Expression;
import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.expression.VariableExpression;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.statement.ReturnStatement;
import io.codelaser.maddi.cst.api.variable.DependentVariable;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.cst.impl.analysis.MessageImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.GuardAnalyzer;
import io.codelaser.maddi.modification.analyzer.IteratingAnalyzer;
import io.codelaser.maddi.modification.common.AnalysisHelper;
import io.codelaser.maddi.modification.common.defaults.ContractReader;
import io.codelaser.maddi.modification.common.util.Culprits;
import io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.variable.Link;
import io.codelaser.maddi.modification.prepwork.variable.Links;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;
import io.codelaser.maddi.modification.prepwork.variable.ReturnVariable;
import io.codelaser.maddi.modification.prepwork.variable.impl.LinksImpl;

/**
 * Verifies user-written contracts against the analyzer's computed values.
 * <ul>
 *   <li>{@code @Container} on a type: no non-private method of the type, nor any implementation of its
 *       abstract methods, may modify a parameter. The contract binds implementations only through the
 *       methods they inherit from the contracted type (a subtype may add modifying methods of its own).</li>
 *   <li>{@code @Immutable} on a type: the four rules of immutability, checked one by one per field, so that a
 *       violation names the rule and the member that breaks it.</li>
 *   <li>{@code @NotModified} / {@code @Independent} on an abstract method: no implementation may be modifying,
 *       resp. dependent.</li>
 *   <li>{@code @NotModified} / {@code @Independent} on a concrete method: no override may weaken it.</li>
 * </ul>
 * A violation is only reported on a decided value — an undecided one (cycle, external code, delayed) stays silent,
 * so the guard never reports on incomplete information. Where a contracted property is trusted rather than computed
 * (the analyzers early-return on a good-enough value), the guard reads the computed values one level down: the
 * implementations of an abstract method, the parameters and fields of a contracted type.
 */
public class GuardAnalyzerImpl extends CommonAnalyzerImpl implements GuardAnalyzer {
    public static final String CONTRACT_VIOLATION = "contract-violation";
    /** two AUTHORED statements disagree; the analyzer cannot rank them, so nothing is decided and nothing propagates */
    public static final String CONTRACT_CONFLICT = "contract-conflict";
    /** a contract the guard can see but cannot check locally; see {@link #guardDynamicImmutableFields} */
    public static final String CONTRACT_UNVERIFIABLE = "contract-unverifiable";
    public static final String NEAR_MISS_CONTAINER = "near-miss-container";
    public static final String NEAR_MISS_NOT_MODIFIED = "near-miss-not-modified";
    public static final String NEAR_MISS_INDEPENDENT = "near-miss-independent";
    public static final String NEAR_MISS_IMMUTABLE = "near-miss-immutable";
    /** an @IgnoreModifications field shares content with accessible content, so its disclaimer is not confined
     * to the ignored stratum; see {@link #guardIgnoreModificationsSeparation} and road-to-immutability 050 */
    public static final String IGNORE_MODIFICATIONS_NOT_CONFINED = "ignore-modifications-not-confined";
    /**
     * An override modifies where the method it overrides is COMPUTED (not contracted) {@code @NotModified}: a call
     * through the parent is judged non-modifying and may reach this override. The engine deliberately keeps a
     * default/concrete method's own body verdict (no dispatch union; a throw-only placeholder is the one exception,
     * see prepwork's Util.isThrowOnlyPlaceholder), so this is reported, not corrected: it measures the exposure
     * (engine work list O2, option D). A warning: the code is not wrong, the verdict at such call sites is optimistic.
     */
    public static final String OVERRIDE_WEAKENS_COMPUTED = "override-weakens-computed";

    private final ContractReader contractReader;
    private final ContractResolution contractResolution;
    private final AnalysisHelper analysisHelper = new AnalysisHelper();

    public GuardAnalyzerImpl(Runtime runtime, IteratingAnalyzer.Configuration configuration, List<Message> messages) {
        super(configuration, null, messages);
        this.contractReader = new ContractReader(runtime);
        this.contractResolution = new ContractResolution(runtime);
    }

    private static final Logger LOGGER = LoggerFactory.getLogger(GuardAnalyzerImpl.class);
    private int overridesWeakeningComputed;

    @Override
    public void go(List<Info> analysisOrder) {
        if (configuration.guardContracts()) {
            for (Info info : analysisOrder) {
                if (info instanceof TypeInfo typeInfo) {
                    guardType(typeInfo);
                } else if (info instanceof MethodInfo methodInfo) {
                    guardMethod(methodInfo);
                    guardOverride(methodInfo);
                }
            }
            LOGGER.info("Guard: {} override(s) modify where the overridden method is computed @NotModified ({})",
                    overridesWeakeningComputed, OVERRIDE_WEAKENS_COMPUTED);
        }
        if (configuration.warnNearMisses()) {
            nearMissPass(analysisOrder);
        }
        if (Culprits.ENABLED) {
            // values are final now: why each type stops below @Immutable, from the evidence the guard blames with
            TypeCulprit typeCulprit = new TypeCulprit(this, analysisHelper);
            for (Info info : analysisOrder) {
                if (info instanceof TypeInfo typeInfo) typeCulprit.write(typeInfo);
            }
        }
    }

    // ---- near-miss warnings: the mirror image of the guard (no contract written, one culprit short) ----

    /** A single parameter of a non-private constructor/method — the unit the container rule quantifies over. */
    private record Slot(MethodInfo method, ParameterInfo parameter, int index) {
    }

    /** A finding plus the keys it is ranked by, so the most compelling suggestions survive a capped display. */
    private record RankedFinding(Message message, int blocking, int totalSlots) {
    }

    /**
     * Container near-misses over the whole analysis order, ranked most-compelling first (fewest blocking slots,
     * then largest surface) before they join the shared message list.
     */
    private void nearMissPass(List<Info> analysisOrder) {
        IteratingAnalyzer.NearMissPolicy policy = configuration.nearMissPolicy();
        List<RankedFinding> findings = new ArrayList<>();
        for (Info info : analysisOrder) {
            if (info instanceof TypeInfo typeInfo) {
                RankedFinding container = containerNearMiss(typeInfo, policy);
                if (container != null) findings.add(container);
                typeImmutabilityNearMisses(typeInfo, policy, findings);
            } else if (info instanceof MethodInfo methodInfo) {
                methodNearMisses(methodInfo, policy, findings);
            }
        }
        findings.sort(Comparator.comparingInt(RankedFinding::blocking)
                .thenComparing(Comparator.comparingInt(RankedFinding::totalSlots).reversed()));
        for (RankedFinding f : findings) analyzerMessages.add(f.message());
    }

    /**
     * Is {@code typeInfo} one culprit short of {@code @Container}? Only when it wrote no {@code @Container}, its
     * computed {@code CONTAINER_TYPE} is decided FALSE, every parameter slot is decided (else we could not claim
     * "all the others are fine"), and the blocking slots — at most {@code maxBlockingSlots}, on a surface of at
     * least {@code minParameterSlots} — each pass their gate (a slot on an abstract method must be attributable to
     * a single implementation out of many). Mirrors {@link TypeContainerAnalyzerImpl}'s parameter enumeration.
     *
     * @return the ranked finding, or {@code null} when it is not a near-miss.
     */
    private RankedFinding containerNearMiss(TypeInfo typeInfo, IteratingAnalyzer.NearMissPolicy policy) {
        // the user contracted @Container (the guard polices it), or it already is one: nothing to suggest.
        if (contractReader.contracts(typeInfo).get(CONTAINER_TYPE) instanceof Value.Bool contracted
            && contracted.isTrue()) {
            return null;
        }
        Value.Bool computed = typeInfo.analysis().getOrNull(CONTAINER_TYPE, ValueImpl.BoolImpl.class);
        if (computed == null || computed.isTrue()) return null; // undecided, or already a container

        List<MethodInfo> methods = typeInfo.constructorAndMethodStream()
                .filter(mi -> !mi.access().isPrivate()).toList();
        List<Slot> blocking = new ArrayList<>();
        int totalSlots = 0;
        for (MethodInfo mi : methods) {
            List<ParameterInfo> parameters = mi.parameters();
            for (int i = 0; i < parameters.size(); i++) {
                ParameterInfo pi = parameters.get(i);
                Value.Bool unmodified = pi.analysis().getOrNull(UNMODIFIED_PARAMETER, ValueImpl.BoolImpl.class);
                if (unmodified == null) return null; // undecided discipline: cannot claim the near-miss
                totalSlots++;
                if (unmodified.isFalse()) blocking.add(new Slot(mi, pi, i));
            }
        }
        if (totalSlots < policy.minParameterSlots()) return null;
        if (blocking.isEmpty() || blocking.size() > policy.maxBlockingSlots()) return null;

        List<Message> causes = new ArrayList<>();
        for (Slot slot : blocking) {
            Message cause = slot.method().isAbstract() ? abstractSlotCause(slot, policy) : concreteSlotCause(slot);
            if (cause == null) return null; // a blocking slot that does not pass its gate: not a near-miss
            causes.add(cause);
        }
        String slotList = blocking.stream()
                .map(s -> "parameter '" + s.parameter().simpleName() + "' of " + s.method().fullyQualifiedName())
                .collect(Collectors.joining(", "));
        String message = typeInfo.fullyQualifiedName() + " would satisfy @Container but for " + blocking.size()
                         + " of its " + totalSlots + " parameter slots (" + slotList + " modified); consider @Container";
        Message warning = MessageImpl.warn(typeInfo, NEAR_MISS_CONTAINER, message, causes.toArray(new Message[0]));
        return new RankedFinding(warning, blocking.size(), totalSlots);
    }

    /** A concrete method modifying its own parameter: the direct-site blame walk is the cause (or a plain note). */
    private Message concreteSlotCause(Slot slot) {
        Message blame = blameParameterModified(slot.method(), slot.parameter());
        return blame != null ? blame : MessageImpl.cause(slot.parameter(), "parameter '"
                + slot.parameter().simpleName() + "' of " + slot.method().fullyQualifiedName() + " is modified");
    }

    /**
     * An abstract method whose parameter aggregate is modified: the "1 of N" gate. Attribute the modification to
     * the implementations that cause it; a near-miss only when at least {@code minImplementations} exist and at
     * most {@code maxBlockingImplementations} of them modify. Returns {@code null} (suppressing the whole finding)
     * when the modification is widespread, when there are too few implementations, or when any implementation's
     * value is undecided (then the count cannot be trusted).
     */
    private Message abstractSlotCause(Slot slot, IteratingAnalyzer.NearMissPolicy policy) {
        int total = 0;
        List<MethodInfo> modifying = new ArrayList<>();
        for (MethodInfo impl : implementationsOf(slot.method())) {
            total++;
            if (slot.index() >= impl.parameters().size()) return null; // defensive: signature shape mismatch
            ParameterInfo implPi = impl.parameters().get(slot.index());
            Value.Bool unmodified = implPi.analysis().getOrNull(UNMODIFIED_PARAMETER, ValueImpl.BoolImpl.class);
            if (unmodified == null) return null; // an undecided implementation: cannot attribute "1 of N"
            if (unmodified.isFalse()) modifying.add(impl);
        }
        if (total < policy.minImplementations()) return null;
        if (modifying.isEmpty() || modifying.size() > policy.maxBlockingImplementations()) return null;

        MethodInfo culprit = modifying.getFirst();
        Message blame = blameParameterModified(culprit, culprit.parameters().get(slot.index()));
        String attribution = culprit.fullyQualifiedName() + " modifies parameter '" + slot.parameter().simpleName()
                             + "' — the only " + modifying.size() + " of " + total + " implementations of "
                             + slot.method().fullyQualifiedName() + " that does";
        return blame != null ? MessageImpl.cause(culprit, attribution, blame)
                : MessageImpl.cause(culprit, attribution);
    }

    /**
     * Method-level near-misses: an abstract method one implementation short of being contractable
     * {@code @NotModified} (no implementation modifies its receiver) or {@code @Independent} (no implementation
     * exposes state). Skipped when the user already contracted that property — the guard polices those. A method
     * can yield both a {@code @NotModified} and an {@code @Independent} near-miss.
     */
    private void methodNearMisses(MethodInfo methodInfo, IteratingAnalyzer.NearMissPolicy policy,
                                  List<RankedFinding> findings) {
        if (!methodInfo.isAbstract()) return;
        Map<Property, Value> contracts = contractReader.contracts(methodInfo);
        if (!(contracts.get(NON_MODIFYING_METHOD) instanceof Value.Bool nm && nm.isTrue())) {
            RankedFinding f = notModifiedNearMiss(methodInfo, policy);
            if (f != null) findings.add(f);
        }
        if (!(contracts.get(INDEPENDENT_METHOD) instanceof Value.Independent ind && ind.isAtLeastIndependentHc())) {
            RankedFinding f = independentNearMiss(methodInfo, policy);
            if (f != null) findings.add(f);
        }
    }

    /**
     * {@code @NotModified} near-miss: exactly one modifying implementation (out of at least
     * {@code minImplementations}). The implementations carry genuinely computed values, so the count is trusted;
     * an undecided implementation suppresses the finding.
     */
    private RankedFinding notModifiedNearMiss(MethodInfo abstractMethod, IteratingAnalyzer.NearMissPolicy policy) {
        int total = 0;
        List<MethodInfo> modifying = new ArrayList<>();
        for (MethodInfo impl : implementationsOf(abstractMethod)) {
            total++;
            Value.Bool nonModifying = impl.analysis().getOrNull(NON_MODIFYING_METHOD, ValueImpl.BoolImpl.class);
            if (nonModifying == null) return null; // undecided implementation: cannot attribute "1 of N"
            if (nonModifying.isFalse()) modifying.add(impl);
        }
        if (total < policy.minImplementations()) return null;
        if (modifying.isEmpty() || modifying.size() > policy.maxBlockingImplementations()) return null;

        MethodInfo culprit = modifying.getFirst();
        Message blame = blameMethodModifying(culprit);
        String attribution = culprit.fullyQualifiedName() + " is modifying — the only " + modifying.size() + " of "
                             + total + " implementations of " + abstractMethod.fullyQualifiedName() + " that is";
        Message cause = blame != null ? MessageImpl.cause(culprit, attribution, blame)
                : MessageImpl.cause(culprit, attribution);
        String message = abstractMethod.fullyQualifiedName() + " would satisfy @NotModified but for " + modifying.size()
                         + " of its " + total + " implementations (" + culprit.fullyQualifiedName()
                         + "); consider @NotModified";
        return new RankedFinding(MessageImpl.warn(abstractMethod, NEAR_MISS_NOT_MODIFIED, message, cause),
                modifying.size(), total);
    }

    /**
     * {@code @Independent} near-miss: exactly one decided-DEPENDENT implementation (out of at least
     * {@code minImplementations}). Reads the implementations, never the abstract method's own value — that one may
     * be a {@code ShallowMethodAnalyzer} default rather than a computation (see {@code guardIndependentType}).
     */
    private RankedFinding independentNearMiss(MethodInfo abstractMethod, IteratingAnalyzer.NearMissPolicy policy) {
        int total = 0;
        List<MethodInfo> dependent = new ArrayList<>();
        for (MethodInfo impl : implementationsOf(abstractMethod)) {
            total++;
            Value.Independent ind = impl.analysis().getOrNull(INDEPENDENT_METHOD, ValueImpl.IndependentImpl.class);
            if (ind == null) return null; // undecided implementation: cannot attribute "1 of N"
            if (ind.isDependent()) dependent.add(impl);
        }
        if (total < policy.minImplementations()) return null;
        if (dependent.isEmpty() || dependent.size() > policy.maxBlockingImplementations()) return null;

        MethodInfo culprit = dependent.getFirst();
        Message blame = blameMethodDependent(culprit);
        String attribution = culprit.fullyQualifiedName() + " is dependent — the only " + dependent.size() + " of "
                             + total + " implementations of " + abstractMethod.fullyQualifiedName() + " that is";
        Message cause = blame != null ? MessageImpl.cause(culprit, attribution, blame)
                : MessageImpl.cause(culprit, attribution);
        String message = abstractMethod.fullyQualifiedName() + " would satisfy @Independent but for " + dependent.size()
                         + " of its " + total + " implementations (" + culprit.fullyQualifiedName()
                         + "); consider @Independent";
        return new RankedFinding(MessageImpl.warn(abstractMethod, NEAR_MISS_INDEPENDENT, message, cause),
                dependent.size(), total);
    }

    /**
     * Type-level immutability near-misses. {@code @Immutable} subsumes {@code @Independent} (its rule 3), so an
     * immutable near-miss suppresses the independence one for the same type — reporting both would name the same
     * dependent field twice, exactly the noise {@code guardIndependentType} avoids on the contract side.
     */
    private void typeImmutabilityNearMisses(TypeInfo typeInfo, IteratingAnalyzer.NearMissPolicy policy,
                                            List<RankedFinding> findings) {
        RankedFinding immutable = immutableNearMiss(typeInfo, policy);
        if (immutable != null) {
            findings.add(immutable);
            return;
        }
        RankedFinding independent = independentTypeNearMiss(typeInfo, policy);
        if (independent != null) findings.add(independent);
    }

    /**
     * {@code @Immutable} near-miss: a type one field short of immutability. Skipped when the user contracted
     * {@code @Immutable} (the guard polices it), when the type is eventually immutable, or when its computed
     * {@code IMMUTABLE_TYPE} is undecided or already at-least-immutable-HC. Counts fields failing an immutability
     * rule via the same {@link #immutableFieldFailingRule} the guard uses; a type whose non-immutability comes from
     * something other than a field (e.g. a modifying abstract method) has no blocking field and stays silent.
     */
    private RankedFinding immutableNearMiss(TypeInfo typeInfo, IteratingAnalyzer.NearMissPolicy policy) {
        if (contractReader.contracts(typeInfo).get(IMMUTABLE_TYPE) instanceof Value.Immutable contracted
            && contracted.isAtLeastImmutableHC()) {
            return null;
        }
        if (isEventual(typeInfo)) return null;
        Value.Immutable computed = typeInfo.analysis().getOrNull(IMMUTABLE_TYPE, ValueImpl.ImmutableImpl.class);
        if (computed == null || computed.isAtLeastImmutableHC()) return null; // undecided, or already immutable

        List<FieldInfo> fields = typeInfo.fields();
        if (fields.size() < policy.minFields()) return null;
        List<Message> causes = new ArrayList<>();
        int blocking = 0;
        for (FieldInfo fieldInfo : fields) {
            int rule = immutableFieldFailingRule(fieldInfo);
            if (rule < 0) continue;
            if (++blocking > policy.maxBlockingSlots()) return null;
            Message blame = rule == 3 ? blameFieldDependent(fieldInfo) : null;
            String description = "field '" + fieldInfo.name() + "' " + immutableRuleFragment(rule, fieldInfo);
            causes.add(blame != null ? MessageImpl.cause(fieldInfo, description, blame)
                    : MessageImpl.cause(fieldInfo, description));
        }
        if (blocking == 0) return null;
        String message = typeInfo.fullyQualifiedName() + " would satisfy @Immutable but for " + blocking + " of its "
                         + fields.size() + " fields; consider @Immutable";
        return new RankedFinding(MessageImpl.warn(typeInfo, NEAR_MISS_IMMUTABLE, message, causes.toArray(new Message[0])),
                blocking, fields.size());
    }

    /** A short human fragment naming the immutability rule a field fails, for near-miss causes. */
    private static String immutableRuleFragment(int rule, FieldInfo fieldInfo) {
        return switch (rule) {
            case 0 -> "is assignable after construction (rule 0: all fields effectively final)";
            case 1 -> "is modified (rule 1: all fields @NotModified)";
            case 2 -> "is not private, and its type " + fieldInfo.type().detailedString()
                      + " is not immutable (rule 2)";
            default -> "is dependent: exposed to, or shared with, the outside world (rule 3)";
        };
    }

    /**
     * {@code @Independent} near-miss on a type: one field short of independence. Skipped when the user wrote
     * {@code @Independent} (the guard polices it) or the type is contracted/near {@code @Immutable} (that subsumes
     * independence — handled by {@code typeImmutabilityNearMisses}), and when the computed {@code INDEPENDENT_TYPE}
     * is undecided or already at-least-independent-HC. Fields only, exactly as {@code guardIndependentType}: an
     * abstract method's independence may be a {@code ShallowMethodAnalyzer} default rather than a computation.
     */
    private RankedFinding independentTypeNearMiss(TypeInfo typeInfo, IteratingAnalyzer.NearMissPolicy policy) {
        if (hasExplicitIndependentAnnotation(typeInfo)) return null;
        if (contractReader.contracts(typeInfo).get(IMMUTABLE_TYPE) instanceof Value.Immutable contracted
            && contracted.isAtLeastImmutableHC()) {
            return null;
        }
        Value.Independent computed = typeInfo.analysis().getOrNull(INDEPENDENT_TYPE, ValueImpl.IndependentImpl.class);
        if (computed == null || computed.isAtLeastIndependentHc()) return null; // undecided, or already independent

        List<FieldInfo> fields = typeInfo.fields();
        if (fields.size() < policy.minFields()) return null;
        List<Message> causes = new ArrayList<>();
        int blocking = 0;
        for (FieldInfo fieldInfo : fields) {
            Value.Independent independent = fieldInfo.analysis().getOrNull(INDEPENDENT_FIELD,
                    ValueImpl.IndependentImpl.class);
            if (independent == null || !independent.isDependent()) continue;
            if (++blocking > policy.maxBlockingSlots()) return null;
            Message blame = blameFieldDependent(fieldInfo);
            String description = "field '" + fieldInfo.name() + "' is dependent: external modifications can reach the"
                                 + " accessible content of the type";
            causes.add(blame != null ? MessageImpl.cause(fieldInfo, description, blame)
                    : MessageImpl.cause(fieldInfo, description));
        }
        if (blocking == 0) return null;
        String message = typeInfo.fullyQualifiedName() + " would satisfy @Independent but for " + blocking + " of its "
                         + fields.size() + " fields; consider @Independent";
        return new RankedFinding(MessageImpl.warn(typeInfo, NEAR_MISS_INDEPENDENT, message, causes.toArray(new Message[0])),
                blocking, fields.size());
    }

    private void guardType(TypeInfo typeInfo) {
        guardDynamicImmutableFields(typeInfo);
        guardIgnoreModificationsSeparation(typeInfo);
        guardIgnoreModificationsContainment(typeInfo);
        Map<Property, Value> contracts = contractReader.contracts(typeInfo);
        if (contracts.get(CONTAINER_TYPE) instanceof Value.Bool container && container.isTrue()) {
            guardContainer(typeInfo);
        }
        Value.Immutable immutable = contracts.get(IMMUTABLE_TYPE) instanceof Value.Immutable i ? i : null;
        if (immutable != null && immutable.isAtLeastImmutableHC()) {
            if (!isEventual(typeInfo)) guardImmutable(typeInfo);
            // no separate @Independent check: the @Immutable contract covers independence as its rule 3, and
            // reporting the same field twice is noise
            return;
        }
        if (immutable != null && immutable.isFinalFields() && !isEventual(typeInfo)) {
            guardFinalFields(typeInfo);
        }
        if (hasExplicitIndependentAnnotation(typeInfo)
            && contracts.get(INDEPENDENT_TYPE) instanceof Value.Independent ind
            && ind.isAtLeastIndependentHc()) {
            guardIndependentType(typeInfo);
        }
    }

    /**
     * Did the user actually write {@code @Independent} on this type? The contract map cannot answer that:
     * {@code AnnotationToProperty} synthesizes {@code INDEPENDENT_TYPE} for <em>every</em> type that has no
     * {@code @Independent} annotation (via {@code simpleComputeIndependent}), and that fallback returns INDEPENDENT
     * for an unannotated type whose non-private methods only speak primitives. Keying the guard off the map would
     * therefore report violations against a contract nobody wrote. {@code IMMUTABLE_TYPE} and {@code CONTAINER_TYPE}
     * need no such check: only a real annotation ever sets them.
     */
    private boolean hasExplicitIndependentAnnotation(TypeInfo typeInfo) {
        return typeInfo.annotations().stream()
                .anyMatch(ae -> Independent.class.getCanonicalName().equals(ae.typeInfo().fullyQualifiedName()));
    }

    /**
     * {@code @Independent} on a type (§080): external modifications must not be able to impact the accessible content.
     * A field whose computed independence is decided DEPENDENT is exactly that accessible content escaping, so it is
     * reported and named.
     * <p>
     * Fields only, deliberately. The abstract methods of the type, and their parameters, also carry independence
     * values, but for an abstract method those may come from {@code ShallowMethodAnalyzer}'s <em>defaults</em>
     * (`DEPENDENT_DEFAULT` when the return type is mutable and the type is not immutable) rather than from a
     * computation — the same "a default is not a decision" trap as {@code isPropertyFinal()}. Blaming on those would
     * report on incomplete information.
     */
    private void guardIndependentType(TypeInfo contractHolder) {
        Message contractLocation = MessageImpl.cause(contractHolder,
                "@Independent contracted on " + contractHolder.simpleName());
        for (FieldInfo fieldInfo : contractHolder.fields()) {
            Value.Independent independent = fieldInfo.analysis().getOrNull(INDEPENDENT_FIELD,
                    ValueImpl.IndependentImpl.class);
            if (independent != null && independent.isDependent()) {
                String suffix = ", violating the @Independent contract on " + contractHolder.fullyQualifiedName();
                List<Culprit> culprits = culpritsExposing(fieldInfo);
                if (!culprits.isEmpty()) {
                    reportAtCulprits(culprits, MessageImpl.cause(fieldInfo, "field '" + fieldInfo.name() + "' of "
                            + contractHolder.fullyQualifiedName() + " is dependent"), contractLocation, suffix);
                } else {
                    reportViolation(fieldInfo, null, contractLocation,
                            "field '" + fieldInfo.name() + "' of " + contractHolder.fullyQualifiedName()
                            + " is dependent: external modifications can reach the accessible content of the type"
                            + suffix);
                }
            }
        }
    }

    /**
     * Eventual immutability ({@code after="..."}) is read as a contract, but not yet computed by the analyzer (road
     * to immutability, §060): the fields carrying the state transition are assignable, and the methods that effect
     * it are modifying, by design. The immutability rules only hold after the mark, which the analyzer cannot see,
     * so guarding such a type would report its own design as a violation. Once eventuality is computed, this is
     * where the guard starts checking those types instead of skipping them.
     */
    boolean isEventual(TypeInfo typeInfo) {
        return contractReader.contracts(typeInfo)
                .get(EVENTUALLY_IMMUTABLE_TYPE) instanceof Value.EventuallyImmutable ev
               && ev.isEventual();
    }

    /**
     * {@code @FinalFields} on a type (§020): no field is assigned after construction. That is rule 0 of
     * {@code @Immutable} on its own, read from the same decided {@code FINAL_FIELD} values; the higher rules do not
     * apply. Without this, a {@code @FinalFields} contract went unchecked: the guard only looked at types contracted
     * {@code @Immutable(hc=true)} or higher.
     */
    private void guardFinalFields(TypeInfo contractHolder) {
        Message contractLocation = MessageImpl.cause(contractHolder,
                "@FinalFields contracted on " + contractHolder.simpleName());
        for (FieldInfo fieldInfo : contractHolder.fields()) {
            if (fieldInfo.isFinal()) continue;
            Value.Bool finalField = fieldInfo.analysis().getOrNull(FINAL_FIELD, ValueImpl.BoolImpl.class);
            if (finalField != null && finalField.isFalse()) {
                reportViolation(fieldInfo, null, contractLocation, "field '" + fieldInfo.name() + "' of "
                        + contractHolder.fullyQualifiedName() + " is assignable after construction, violating the"
                        + " @FinalFields contract on " + contractHolder.fullyQualifiedName());
            }
        }
    }

    /**
     * {@code @Immutable} (or {@code @ImmutableContainer}) on a type: verify the rules of immutability one by one, so
     * the finding can name the rule and the member that breaks it. Mirrors {@code TypeImmutableAnalyzerImpl}, but
     * reads the <em>per-member</em> computed values rather than the type's own {@code IMMUTABLE_TYPE}: a contracted
     * type carries the trusted contract there (the analyzer early-returns rather than computing), exactly as
     * {@code guardContainer} reads parameters rather than {@code CONTAINER_TYPE}.
     * <p>
     * At most one finding per field: the rules are ordered, and a field that fails rule 0 usually fails others too.
     */
    private void guardImmutable(TypeInfo contractHolder) {
        Message contractLocation = MessageImpl.cause(contractHolder,
                "@Immutable contracted on " + contractHolder.simpleName());
        for (FieldInfo fieldInfo : contractHolder.fields()) {
            guardImmutableField(contractHolder, fieldInfo, contractLocation);
        }
        // rule 1 for abstract methods: they have no body, so no field of theirs can betray them (variant of rule 1,
        // §050). Concrete modifying methods need no separate check: to modify, they must assign or modify a field,
        // which rule 0 or rule 1 catches on that field.
        for (MethodInfo methodInfo : contractHolder.methods()) {
            if (methodInfo.isAbstract()) {
                Value.Bool nonModifying = methodInfo.analysis().getOrNull(NON_MODIFYING_METHOD,
                        ValueImpl.BoolImpl.class);
                if (nonModifying != null && nonModifying.isFalse()) {
                    guardAbstractMethodModifying(contractHolder, methodInfo, contractLocation);
                }
            }
        }
    }

    /**
     * An abstract method of an {@code @Immutable} type is modifying. ⛔ This used to be reported at the abstract
     * method itself, citing "rule 1 (all fields @NotModified)": a finding on a line without a body, naming a rule about
     * fields the interface does not have, while the cause sat in an implementation ({@code ++cntCalls} on a static
     * counter in {@code Circle.area()}) that the message never mentioned. An abstract method is modifying because an
     * implementation is, so the error goes to each modifying implementation, at its first self-modification, as rule 1's
     * field culprits do; the abstract method becomes a cause. Only when no implementation modifies (the abstract method
     * is modifying by default, or through one outside the analysed sources) does it carry the error itself.
     */
    private void guardAbstractMethodModifying(TypeInfo contractHolder, MethodInfo abstractMethod,
                                              Message contractLocation) {
        String suffix = ", violating rule 1 for abstract methods (they must be @NotModified) of the @Immutable"
                        + " contract on " + contractHolder.fullyQualifiedName();
        Message abstractCause = MessageImpl.cause(abstractMethod, "abstract method "
                + abstractMethod.fullyQualifiedName() + " is modifying, because an implementation of it is");
        boolean reported = false;
        for (MethodInfo impl : implementationsOf(abstractMethod)) {
            Value.Bool implNonModifying = impl.analysis().getOrNull(NON_MODIFYING_METHOD, ValueImpl.BoolImpl.class);
            if (implNonModifying == null || !implNonModifying.isFalse()) continue;
            Message blame = blameMethodModifying(impl);
            String what = impl.fullyQualifiedName() + (blame == null ? " is modifying" : " " + blame.message())
                          + ", which makes " + abstractMethod.fullyQualifiedName() + ", which it implements, modifying";
            analyzerMessages.add(new MessageImpl(blame == null ? impl.source() : blame.source(), impl,
                    Message.Severity.ERROR, what + suffix, CONTRACT_VIOLATION, List.of(abstractCause, contractLocation)));
            reported = true;
        }
        if (!reported) {
            reportViolation(abstractMethod, null, contractLocation,
                    "abstract method " + abstractMethod.fullyQualifiedName() + " is modifying" + suffix);
        }
    }

    private void guardImmutableField(TypeInfo contractHolder, FieldInfo fieldInfo, Message contractLocation) {
        int rule = immutableFieldFailingRule(fieldInfo);
        if (rule < 0) return;
        String prefix = "field '" + fieldInfo.name() + "' of " + contractHolder.fullyQualifiedName();
        String suffix = " of the @Immutable contract on " + contractHolder.fullyQualifiedName();
        // Rules 1 and 3 are broken elsewhere than at the field: by the statement that modifies it, by the method that
        // hands it out. The error goes THERE, one per culprit, because that is where one reads and fixes it; the field
        // becomes a cause. Only when no culprit is found does the field carry the error itself.
        List<Culprit> culprits = rule == 1 ? culpritsModifying(contractHolder, fieldInfo)
                : rule == 3 ? culpritsExposing(fieldInfo) : List.of();
        if (!culprits.isEmpty()) {
            String ruleText = rule == 1 ? "rule 1 (all fields @NotModified)"
                    : "rule 3 (no parameter or return value dependent on the fields)";
            reportAtCulprits(culprits, MessageImpl.cause(fieldInfo, prefix + (rule == 1 ? " is modified"
                    : " is dependent")), contractLocation, ", violating " + ruleText + suffix);
            return;
        }
        String core = switch (rule) {
            case 0 -> " is assignable after construction, violating rule 0 (all fields effectively final)";
            case 1 -> " is modified, violating rule 1 (all fields @NotModified)";
            case 2 -> " is not private, and its type " + fieldInfo.type().detailedString()
                      + " is not immutable, violating rule 2 (fields private, or of immutable type)";
            default -> " is dependent: it is exposed to, or shared with, the outside world, violating rule 3"
                       + " (no parameter or return value dependent on the fields)";
        };
        reportViolation(fieldInfo, null, contractLocation, prefix + core + suffix);
    }

    /** Where a contract is broken: the method, the statement in it (or the method itself), and what it does. */
    record Culprit(MethodInfo method, Source source, String what) {
    }

    /** One error per culprit, located at it; the field and the contract are its causes. */
    private void reportAtCulprits(List<Culprit> culprits, Message fieldCause, Message contractLocation,
                                  String suffix) {
        for (Culprit culprit : culprits) {
            analyzerMessages.add(new MessageImpl(culprit.source(), culprit.method(), Message.Severity.ERROR,
                    culprit.what() + suffix, CONTRACT_VIOLATION, List.of(fieldCause, contractLocation)));
        }
    }

    /**
     * The first immutability rule a field <em>decidedly</em> fails, or {@code -1} if it passes every decided rule.
     * Shared by {@code guardImmutableField} (contract violation) and {@code immutableNearMiss} (advisory). Reads
     * only decided values (never {@code isPropertyFinal()}, whose {@code getOrDefault} would read an undecided
     * field as "not final"), so an undecided rule counts as "passes here" — the guard's decided-only discipline.
     * <ul>
     *   <li>rule 0 — all fields effectively final;</li>
     *   <li>rule 1 — all fields {@code @NotModified};</li>
     *   <li>rule 2 — fields private, or of immutable type;</li>
     *   <li>rule 3 — nothing dependent on the accessible part of the fields.</li>
     * </ul>
     */
    int immutableFieldFailingRule(FieldInfo fieldInfo) {
        if (!fieldInfo.isFinal()) {
            Value.Bool finalField = fieldInfo.analysis().getOrNull(FINAL_FIELD, ValueImpl.BoolImpl.class);
            if (finalField != null && finalField.isFalse()) return 0;
        }
        Value.Bool unmodified = fieldInfo.analysis().getOrNull(UNMODIFIED_FIELD, ValueImpl.BoolImpl.class);
        if (unmodified != null && unmodified.isFalse()) return 1;
        if (!fieldInfo.access().isPrivate() && isNotSelf(fieldInfo)) {
            Value.Immutable fieldTypeImmutable = analysisHelper.typeImmutableNullIfUndecided(fieldInfo.type());
            if (fieldTypeImmutable != null && !fieldTypeImmutable.isAtLeastImmutableHC()) return 2;
        }
        Value.Independent independent = fieldInfo.analysis().getOrNull(INDEPENDENT_FIELD,
                ValueImpl.IndependentImpl.class);
        if (independent != null && independent.isDependent()) return 3;
        return -1;
    }

    /** A field of the type it is declared in does not have to be immutable for rule 2 (cf. TypeImmutableAnalyzerImpl). */
    private static boolean isNotSelf(FieldInfo fieldInfo) {
        TypeInfo bestType = fieldInfo.type().bestTypeInfo();
        return bestType == null || !bestType.equals(fieldInfo.owner());
    }

    private void guardContainer(TypeInfo contractHolder) {
        contractHolder.constructorAndMethodStream()
                .filter(mi -> !mi.access().isPrivate())
                .forEach(mi -> {
                    if (mi.isAbstract()) {
                        Value.SetOfMethodInfo implementations = mi.analysis().getOrDefault(IMPLEMENTATIONS,
                                ValueImpl.SetOfMethodInfoImpl.EMPTY);
                        for (MethodInfo implementation : implementations.methodInfoSet()) {
                            checkParametersUnmodified(contractHolder, mi, implementation);
                        }
                    } else {
                        // the contracted type's own concrete (default, static) methods and constructors
                        checkParametersUnmodified(contractHolder, mi, mi);
                    }
                });
    }

    private void checkParametersUnmodified(TypeInfo contractHolder, MethodInfo declaration, MethodInfo target) {
        for (ParameterInfo pi : target.parameters()) {
            Value.Bool unmodified = pi.analysis().getOrNull(UNMODIFIED_PARAMETER, ValueImpl.BoolImpl.class);
            if (unmodified != null && unmodified.isFalse()) {
                Message contractLocation = MessageImpl.cause(contractHolder,
                        "@Container contracted on " + contractHolder.simpleName());
                Message via = target == declaration ? contractLocation
                        : MessageImpl.cause(declaration, target.simpleName() + " implements "
                                                         + declaration.fullyQualifiedName()
                                                         + ", declared in the @Container type", contractLocation);
                // Phase 3 — the "why" chain: point at the statement that actually modifies the parameter.
                Message blame = blameParameterModified(target, pi);
                Message[] causes = blame == null ? new Message[]{via} : new Message[]{blame, via};
                analyzerMessages.add(MessageImpl.error(pi, CONTRACT_VIOLATION,
                        "parameter '" + pi.simpleName() + "' of " + target.fullyQualifiedName()
                        + " is modified, violating the @Container contract on "
                        + contractHolder.fullyQualifiedName(), causes));
            }
        }
    }

    /**
     * {@code @Immutable} on a FIELD is a promise about what the field <em>holds</em>, not about its declared type:
     * a {@code List<String>} field said to hold an immutable list. Since {@code DynamicImmutability} that promise
     * is load-bearing — it lifts the field, the accessor and often the whole type out of {@code @Dependent} — so
     * it needs checking, or a wrong annotation silently manufactures a verdict.
     * <p>
     * The check is <b>local</b>: every assignment to the field that this type itself makes (field initializer,
     * constructors, methods). That is enough to catch the flat lie — storing a caller's collection and calling it
     * immutable — and it is all that can be done without the inter-procedural walk that is part 2.
     *
     * <h2>The parameter case, and why it warns rather than accuses or stays silent</h2>
     * {@code this.items = items} with a parameter on the right is the shape that matters, and a local check cannot
     * settle it: {@code TypeInspectionImpl}'s contract is true (every caller passes {@code List.copyOf(...)} from
     * {@code Builder.commit()}) while {@code TestGuardDynamicImmutable}'s is false (the caller keeps its list), and
     * the two are syntactically identical. Reporting a violation would accuse correct code; staying silent would
     * let a now-load-bearing promise pass unremarked. So it is reported at lower severity, in its own category:
     * the user is told exactly which promise is being trusted rather than verified, and that the obligation has
     * moved to the callers. When part 2 lands and can follow the argument to the call site, this warning becomes
     * a real verdict.
     *
     * <h2>What counts as proof</h2>
     * The AAPI's own judgement ({@code IMMUTABLE_METHOD}), never a hand-written list of factory names. That keeps
     * one definition of "produces an immutable object" instead of two that can drift, and it is more accurate than
     * a name list would be: {@code List.copyOf} is annotated and genuinely copies, while
     * {@code Collections.unmodifiableList} is deliberately not — it returns a <em>view</em>, so a caller holding
     * the original can still change what the field sees, and treating it as proof would bless a false contract.
     */
    private void guardDynamicImmutableFields(TypeInfo typeInfo) {
        for (FieldInfo fieldInfo : typeInfo.fields()) {
            if (!(contractReader.contracts(fieldInfo).get(IMMUTABLE_FIELD) instanceof Value.Immutable contracted)
                || !contracted.isAtLeastImmutableHC()) {
                continue; // no dynamic-immutability promise on this field: nothing to check
            }
            Message contractLocation = MessageImpl.cause(fieldInfo,
                    "@Immutable contracted on field '" + fieldInfo.name() + "'");
            for (Assigned assigned : assignmentsTo(typeInfo, fieldInfo)) {
                switch (classify(assigned.value())) {
                    case MUTABLE -> analyzerMessages.add(MessageImpl.error(fieldInfo, CONTRACT_VIOLATION,
                            "field '" + fieldInfo.name() + "' is assigned a mutable object in "
                            + assigned.where() + ", violating its @Immutable contract",
                            assigned.cause(), contractLocation));
                    case UNKNOWN -> analyzerMessages.add(MessageImpl.warn(fieldInfo, CONTRACT_UNVERIFIABLE,
                            "the @Immutable contract on field '" + fieldInfo.name() + "' cannot be verified here:"
                            + " " + assigned.where() + " assigns a value whose immutability is not visible locally"
                            + " (every caller must pass an immutable object)",
                            assigned.cause(), contractLocation));
                    case IMMUTABLE -> {
                        // proven at this assignment; nothing to report
                    }
                }
            }
        }
    }

    /*
    Confinement guard, field-granularity separation (road-to-immutability 050): @IgnoreModifications is sound
    manual hidden content only when the ignored field is independent of the type's accessible content -- a
    modification reached through the ignored stratum must not touch accessible state. A non-decoration link
    between the ignored field and an accessible (non-ignore-mod) field of the same primary type IS shared
    content: mutating the ignored field could mutate the accessible one, so the disclaimer is not confined.
    We WARN, never cap: the escape does not by itself make the type mutable, it invalidates the confinement the
    annotation asserts, and (per the book) the designer decides. Conservative -- referencing accessible content
    from the stratum without sharing (the analysis overlay's normal use: it stores immutable Value objects) is a
    decoration/absent link and stays silent. The global-escape/containment arm (a @StaticSideEffects call
    reached through the ignored field) is guardIgnoreModificationsContainment.
     */
    private void guardIgnoreModificationsSeparation(TypeInfo typeInfo) {
        for (FieldInfo fieldInfo : typeInfo.fields()) {
            if (!isContractedIgnoreModifications(fieldInfo)) continue;
            Links links = fieldInfo.analysis().getOrNull(LinksImpl.LINKS, LinksImpl.class);
            if (links == null) continue;
            for (Link link : links) {
                if (link.linkNature().isDecoration()) continue; // metadata link: no shared content
                Variable to = Util.primary(link.to());
                if (to instanceof FieldReference fr
                    && fr.fieldInfo() != fieldInfo
                    && fr.fieldInfo().owner().primaryType() == typeInfo.primaryType()
                    && !isContractedIgnoreModifications(fr.fieldInfo())) {
                    analyzerMessages.add(MessageImpl.warn(fieldInfo, IGNORE_MODIFICATIONS_NOT_CONFINED,
                            "@IgnoreModifications field '" + fieldInfo.name() + "' shares content with accessible"
                            + " field '" + fr.fieldInfo().name() + "': a modification reached through the ignored"
                            + " stratum could touch accessible state, so the disclaimer is not confined"
                            + " (road-to-immutability 050)",
                            MessageImpl.cause(fieldInfo, "@IgnoreModifications here")));
                }
            }
        }
    }

    private boolean isContractedIgnoreModifications(FieldInfo fieldInfo) {
        return contractReader.contracts(fieldInfo).get(IGNORE_MODIFICATIONS_FIELD) instanceof Value.Bool b
               && b.isTrue();
    }

    /*
    Confinement guard, method-granularity containment / global-escape arm (road-to-immutability §050): a modifying
    call on an @IgnoreModifications field must confine its effect to the ignored stratum. The disclaimer excuses
    the mutation of the ignored OBJECT, but not a STATIC SIDE EFFECT reached through it -- a call whose callee is
    @StaticSideEffects (it modifies another type's static/global state) leaves the stratum. We WARN, never cap.
    Requires STATIC_SIDE_EFFECTS_METHOD, which is computed only when the SSE pass is enabled; off that gate this
    is silently a no-op. Conservative: only a direct call on the named ignored field is examined.
     */
    private void guardIgnoreModificationsContainment(TypeInfo typeInfo) {
        List<FieldInfo> ignored = typeInfo.fields().stream()
                .filter(this::isContractedIgnoreModifications).toList();
        if (ignored.isEmpty()) return;
        typeInfo.constructorAndMethodStream().forEach(mi -> {
            if (mi.methodBody().isEmpty()) return;
            mi.methodBody().visit(e -> {
                if (e instanceof MethodCall mc && mc.object() instanceof VariableExpression ve
                    && ve.variable() instanceof FieldReference fr
                    && ignored.stream().anyMatch(f -> f == fr.fieldInfo())) {
                    Value.Bool sse = mc.methodInfo().analysis()
                            .getOrNull(STATIC_SIDE_EFFECTS_METHOD, ValueImpl.BoolImpl.class);
                    if (sse != null && sse.isTrue()) {
                        analyzerMessages.add(MessageImpl.warn(fr.fieldInfo(), IGNORE_MODIFICATIONS_NOT_CONFINED,
                                "call to '" + mc.methodInfo().name() + "' on @IgnoreModifications field '"
                                + fr.fieldInfo().name() + "' has a static side effect: the modification reaches"
                                + " global state, so it is not confined to the ignored stratum"
                                + " (road-to-immutability 050)",
                                MessageImpl.cause(fr.fieldInfo(), "@IgnoreModifications here")));
                    }
                }
                return true;
            });
        });
    }

    /** One assignment to the guarded field, with where it was found, for the message's located cause. */
    private record Assigned(Expression value, String where, Message cause) {
    }

    private enum Proof {IMMUTABLE, MUTABLE, UNKNOWN}

    private List<Assigned> assignmentsTo(TypeInfo typeInfo, FieldInfo fieldInfo) {
        List<Assigned> result = new ArrayList<>();
        if (fieldInfo.initializer() != null && !fieldInfo.initializer().isEmpty()) {
            result.add(new Assigned(fieldInfo.initializer(), "its initializer",
                    MessageImpl.cause(fieldInfo, "assigned here")));
        }
        typeInfo.constructorAndMethodStream().forEach(mi -> {
            if (mi.methodBody().isEmpty()) return;
            mi.methodBody().visit(e -> {
                if (e instanceof Assignment asg && asg.variableTarget() instanceof FieldReference fr
                    && fr.scopeIsRecursivelyThis() && fr.fieldInfo() == fieldInfo) {
                    result.add(new Assigned(asg.value(), "'" + mi.name() + "'",
                            MessageImpl.cause(e.source(), mi, "assigned here")));
                }
                return true;
            });
        });
        return result;
    }

    /**
     * Can this right-hand side be shown, from here, to produce an immutable object? See
     * {@link #guardDynamicImmutableFields} for why {@code IMMUTABLE_METHOD} is the only accepted proof of a
     * factory call.
     */
    private Proof classify(Expression value) {
        if (value.isNullConstant()) return Proof.IMMUTABLE; // holds nothing, shares nothing
        Value.Immutable ofDeclaredType = analysisHelper.typeImmutable(value.parameterizedType());
        if (ofDeclaredType != null && ofDeclaredType.isAtLeastImmutableHC()) return Proof.IMMUTABLE;
        if (value instanceof MethodCall mc) {
            Value.Immutable dynamic = mc.methodInfo().analysis().getOrNull(IMMUTABLE_METHOD,
                    ValueImpl.ImmutableImpl.class);
            return dynamic != null && dynamic.isAtLeastImmutableHC() ? Proof.IMMUTABLE : Proof.UNKNOWN;
        }
        if (value instanceof ConstructorCall) {
            // `new ArrayList<>(x)` -- the declared type was already consulted above and is not immutable, and a
            // freshly constructed object of a mutable type is mutable. This is the one shape we can refute.
            return Proof.MUTABLE;
        }
        if (value instanceof VariableExpression ve && ve.variable() instanceof FieldReference fr
            && DynamicImmutability.ofFieldObject(fr.fieldInfo()) != null) {
            return Proof.IMMUTABLE; // another field carrying the same promise
        }
        // The parameter case, which used to be unverifiable by definition: since part 2,
        // DynamicImmutabilityInference can follow the argument to every call site whenever the enclosing method
        // is private, so ask it before falling back to a warning. Sharing that judgement is what keeps the guard
        // from reporting "cannot be verified here" about exactly the promises the inference is happy to prove.
        if (DynamicImmutabilityInference.provenImmutability(value) != null) return Proof.IMMUTABLE;
        return Proof.UNKNOWN;
    }

    private void guardMethod(MethodInfo methodInfo) {
        // contract vs contract is independent of a body: an authored @Modified on an override of a method contracted
        // @NotModified is a conflict whether or not there is a body to compute from
        guardContractConflict(methodInfo);
        guardLibraryContract(methodInfo);
        if (!methodInfo.isAbstract()) return;
        Map<Property, Value> contracts = contractReader.contracts(methodInfo);
        // @NotModified: no implementation may modify its receiver.
        if (contracts.get(NON_MODIFYING_METHOD) instanceof Value.Bool nonModifying && nonModifying.isTrue()) {
            for (MethodInfo impl : implementationsOf(methodInfo)) {
                Value.Bool implNonModifying = impl.analysis().getOrNull(NON_MODIFYING_METHOD, ValueImpl.BoolImpl.class);
                if (implNonModifying != null && implNonModifying.isFalse()) {
                    reportViolation(impl, blameMethodModifying(impl),
                            MessageImpl.cause(methodInfo, "@NotModified contracted here"),
                            impl.fullyQualifiedName() + " is modifying, violating the @NotModified contract on "
                            + methodInfo.fullyQualifiedName());
                }
            }
        }
        // @Independent: no implementation may be dependent (expose or share mutable state).
        if (contracts.get(INDEPENDENT_METHOD) instanceof Value.Independent contractInd
            && contractInd.isAtLeastIndependentHc()) {
            for (MethodInfo impl : implementationsOf(methodInfo)) {
                Value.Independent implInd = impl.analysis().getOrNull(INDEPENDENT_METHOD, ValueImpl.IndependentImpl.class);
                if (implInd != null && implInd.isDependent()) {
                    reportViolation(impl, blameMethodDependent(impl),
                            MessageImpl.cause(methodInfo, "@Independent contracted here"),
                            impl.fullyQualifiedName() + " is dependent (it exposes or shares mutable state), "
                            + "violating the @Independent contract on " + methodInfo.fullyQualifiedName());
                }
            }
        }
    }

    /**
     * Hierarchy monotonicity: a concrete method may not weaken a contract its overridden method carries. Covers
     * the case the {@code IMPLEMENTATIONS} path (abstract → implementations) misses — a <em>concrete</em> parent
     * method contracted {@code @NotModified}/{@code @Independent}, overridden by a subclass method that modifies or
     * becomes dependent. The override's own value is genuinely computed (only the contracted parent is trusted).
     */
    private void guardOverride(MethodInfo methodInfo) {
        if (methodInfo.isAbstract()) return; // an override has a body
        for (MethodInfo parent : methodInfo.overrides()) {
            if (parent.isAbstract()) continue; // abstract parent → covered by guardMethod via IMPLEMENTATIONS
            if (parent.typeInfo().compilationUnit().externalLibrary()) continue; // don't police library contracts
            Map<Property, Value> contracts = contractReader.contracts(parent);
            if (!contracts.containsKey(NON_MODIFYING_METHOD)
                && !Util.unionOverImplementations(parent)
                && parent.isNonModifying() && methodInfo.isModifying()) {
                overridesWeakeningComputed++;
                analyzerMessages.add(MessageImpl.warn(methodInfo, OVERRIDE_WEAKENS_COMPUTED,
                        methodInfo.fullyQualifiedName() + " modifies, but it overrides "
                        + parent.fullyQualifiedName() + ", computed @NotModified: a call through the latter is judged "
                        + "non-modifying", MessageImpl.cause(parent, "computed @NotModified here")));
            }
            if (contracts.get(NON_MODIFYING_METHOD) instanceof Value.Bool nm && nm.isTrue()
                && methodInfo.isModifying()) {
                reportViolation(methodInfo, blameMethodModifying(methodInfo),
                        MessageImpl.cause(parent, "@NotModified contracted here"),
                        methodInfo.fullyQualifiedName() + " overrides " + parent.fullyQualifiedName()
                        + " but is modifying, violating its @NotModified contract");
            }
            // #125: the parameter arm. The contracted parent parameter is trusted (it transmits no modification to
            // its callers' arguments); an override that modifies the argument breaks the promise, and is reported
            int n = Math.min(parent.parameters().size(), methodInfo.parameters().size());
            for (int i = 0; i < n; i++) {
                ParameterInfo parentPi = parent.parameters().get(i);
                ParameterInfo pi = methodInfo.parameters().get(i);
                Value.Bool unmodified = pi.analysis().getOrNull(UNMODIFIED_PARAMETER, ValueImpl.BoolImpl.class);
                if (unmodified != null && unmodified.isFalse()
                    && io.codelaser.maddi.modification.prepwork.Util.explicitNotModifiedContractOnBody(parentPi)) {
                    reportViolation(pi, blameParameterModified(methodInfo, pi),
                            MessageImpl.cause(parentPi, "@NotModified(contract = true) here"),
                            "parameter '" + pi.simpleName() + "' of " + methodInfo.fullyQualifiedName()
                            + " is modified, violating the @NotModified contract on parameter '"
                            + parentPi.simpleName() + "' of " + parent.fullyQualifiedName());
                }
            }
            if (contracts.get(INDEPENDENT_METHOD) instanceof Value.Independent ind && ind.isAtLeastIndependentHc()) {
                Value.Independent miInd = methodInfo.analysis().getOrNull(INDEPENDENT_METHOD,
                        ValueImpl.IndependentImpl.class);
                if (miInd != null && miInd.isDependent()) {
                    reportViolation(methodInfo, blameMethodDependent(methodInfo),
                            MessageImpl.cause(parent, "@Independent contracted here"),
                            methodInfo.fullyQualifiedName() + " overrides " + parent.fullyQualifiedName()
                            + " but is dependent, violating its @Independent contract");
                }
            }
        }
    }

    /**
     * The contracts of the annotated APIs bind source code as those written in source do (road-to-immutability 050
     * §Inheritance: no implementation of {@code Collection.size()}, no {@code equals()} or {@code toString()} in any
     * class, may be modifying). A library method's {@code @NotModified} is read from {@code analysis()}, where the
     * hints put it; a TRUE there is always stated (by annotation, by its type, or inherited), only a FALSE can be an
     * assumed default. Two shapes, at most one report per method: an authored {@code @Modified} on the override
     * (contract vs contract), else an override with a body that is computed modifying (contract vs computed).
     * <p>
     * Kept out of {@link ContractResolution} on purpose: there an inherited contract DECIDES a bodiless method, and
     * letting library contracts decide source declarations is a change of verdicts, not of reporting.
     */
    private void guardLibraryContract(MethodInfo methodInfo) {
        if (methodInfo.overrides().isEmpty()) return;
        guardLibraryParameterContract(methodInfo);
        MethodInfo contracted = null;
        for (MethodInfo parent : methodInfo.overrides()) {
            if (!parent.typeInfo().compilationUnit().externalLibrary()) continue;
            Value.Bool nm = parent.analysis().getOrNull(NON_MODIFYING_METHOD, ValueImpl.BoolImpl.class);
            if (nm != null && nm.isTrue()) {
                contracted = parent;
                break;
            }
        }
        if (contracted == null) return;
        boolean ownModified = !methodInfo.annotations().isEmpty()
                              && contractReader.contracts(methodInfo).get(NON_MODIFYING_METHOD) instanceof Value.Bool own
                              && own.isFalse();
        if (ownModified) {
            analyzerMessages.add(MessageImpl.error(methodInfo, CONTRACT_CONFLICT,
                    methodInfo.fullyQualifiedName() + " contracts " + NON_MODIFYING_METHOD.key()
                    + " more weakly than the contract it inherits from " + contracted.fullyQualifiedName()
                    + "; an override may strengthen a contract, never weaken it.",
                    new Message[]{MessageImpl.cause(contracted, "@NotModified in the annotated API")}));
            return;
        }
        if (methodInfo.isAbstract()) return; // nothing computed; its implementations override the library method too
        Value.Bool computed = methodInfo.analysis().getOrNull(NON_MODIFYING_METHOD, ValueImpl.BoolImpl.class);
        if (computed != null && computed.isFalse()) {
            // A WARNING, not an error: the computed verdict rests on the annotated APIs' defaults, which assume
            // the parameters of mutable type modified where nobody wrote otherwise (Arrays.deepHashCode(Object[])),
            // and on @NotModified contracts that stateful iterators and lazy lists legitimately break. As an error
            // it failed the timefold corpus with 92 of them (gate 2026-11-24). An authored @Modified, above,
            // stays an error.
            Message blame = blameMethodModifying(methodInfo);
            Message location = MessageImpl.cause(contracted, "@NotModified in the annotated API");
            analyzerMessages.add(MessageImpl.warn(methodInfo, CONTRACT_VIOLATION,
                    methodInfo.fullyQualifiedName() + " overrides " + contracted.fullyQualifiedName()
                    + " but is modifying, violating its @NotModified contract",
                    blame == null ? new Message[]{location} : new Message[]{blame, location}));
        }
    }

    /*
     The parameter arm of guardLibraryContract (CodeLaser/maddi-mod#219). A call through the library type takes the
     library's verdict: 'os.write(b)' leaves b unmodified because the JDK hints say OutputStream.write(byte[]) does not
     modify its argument, also when 'os' is a source override that does ('b[0] = 1'). The contract is kept, and the
     override that breaks it is reported (Bart, 2026-12-11: a contradiction, not the override's modification counted
     through the library type). A warning, as the receiver arm, for the same reason: the annotated APIs' parameter
     verdicts are partly defaults. Gate NOLIBRARYPARAMCONTRACT.
     */
    private static final boolean NO_LIBRARY_PARAM_CONTRACT = System.getenv("NOLIBRARYPARAMCONTRACT") != null;

    private void guardLibraryParameterContract(MethodInfo methodInfo) {
        if (NO_LIBRARY_PARAM_CONTRACT || methodInfo.isAbstract()) return;
        for (ParameterInfo pi : methodInfo.parameters()) {
            Value.Bool computed = pi.analysis().getOrNull(UNMODIFIED_PARAMETER, ValueImpl.BoolImpl.class);
            if (computed == null || computed.isTrue()) continue;
            for (MethodInfo parent : methodInfo.overrides()) {
                if (!parent.typeInfo().compilationUnit().externalLibrary()
                    || pi.index() >= parent.parameters().size()) continue;
                ParameterInfo parentPi = parent.parameters().get(pi.index());
                Value.Bool contract = parentPi.analysis().getOrNull(UNMODIFIED_PARAMETER, ValueImpl.BoolImpl.class);
                if (contract == null || !contract.isTrue()) continue;
                Message blame = blameParameterModified(methodInfo, pi);
                Message location = MessageImpl.cause(parentPi, "@NotModified in the annotated API");
                analyzerMessages.add(MessageImpl.warn(pi, CONTRACT_VIOLATION,
                        "parameter '" + pi.simpleName() + "' of " + methodInfo.fullyQualifiedName()
                        + " is modified, violating the @NotModified contract on parameter '" + parentPi.simpleName()
                        + "' of " + parent.fullyQualifiedName() + "; a call through the latter is judged not to"
                        + " modify its argument",
                        blame == null ? new Message[]{location} : new Message[]{blame, location}));
                break;
            }
        }
    }

    /**
     * Contract vs CONTRACT, which is a different thing from contract vs computed evidence. A contract that
     * disagrees with what the analyzer infers is trusted and reported ({@link #CONTRACT_VIOLATION}); a contract
     * that disagrees with ANOTHER CONTRACT cannot be adjudicated at all — both are authored, and nothing here
     * can rank them. {@code ContractResolution} decides nothing in that case, so an unadjudicable statement
     * never propagates; this reports it instead. The shape that counts is an own contract WEAKER than one it
     * inherits: an override may strengthen a promise, never weaken it.
     */
    private void guardContractConflict(MethodInfo methodInfo) {
        for (Property property : List.of(INDEPENDENT_METHOD, NON_MODIFYING_METHOD)) {
            reportConflict(methodInfo, methodInfo.fullyQualifiedName(), property,
                    contractResolution.resolve(methodInfo, property));
        }
        // the parameter arm: ContractResolution adjudicates a parameter's contract against the one on the
        // overridden method's parameter at the same index, and an unadjudicable pair decides nothing. Without
        // this, that silent drop would be invisible -- the property would simply fall back to computation with
        // no explanation anywhere.
        for (ParameterInfo pi : methodInfo.parameters()) {
            reportConflict(pi, pi.toString(), UNMODIFIED_PARAMETER,
                    contractResolution.resolve(pi, UNMODIFIED_PARAMETER));
        }
    }

    private void reportConflict(Info info, String name, Property property,
                                ContractResolution.Outcome outcome) {
        if (!outcome.conflict()) return;
        analyzerMessages.add(MessageImpl.error(info, CONTRACT_CONFLICT,
                name + " contracts " + property.key()
                + " more weakly than the contract it inherits from "
                + outcome.weakerThan().fullyQualifiedName()
                + "; an override may strengthen a contract, never weaken it. Neither is applied: the"
                + " property is left to computation.",
                new Message[]{MessageImpl.cause(outcome.weakerThan(), "the stronger contract is here")}));
    }

    private Iterable<MethodInfo> implementationsOf(MethodInfo abstractMethod) {
        return abstractMethod.analysis()
                .getOrDefault(IMPLEMENTATIONS, ValueImpl.SetOfMethodInfoImpl.EMPTY).methodInfoSet();
    }

    /** Emit a contract violation: {@code [ blame?, contract-provenance ]} as the why-chain. */
    private void reportViolation(Info blamed, Message blame, Message contractLocation, String message) {
        Message[] causes = blame == null ? new Message[]{contractLocation} : new Message[]{blame, contractLocation};
        analyzerMessages.add(MessageImpl.error(blamed, CONTRACT_VIOLATION, message, causes));
    }

    /**
     * Blame walk for a modified parameter: scan {@code target}'s body for the first statement that modifies
     * {@code pi}, and return it as a located cause ("... modifies 'message'"). Re-derives the evidence from the
     * CST reading only already-computed callee properties ({@code NON_MODIFYING_METHOD},
     * {@code UNMODIFIED_PARAMETER}) — the per-call link data that knew this directly is discarded after linking.
     * Returns {@code null} when no direct site is found (e.g. modification is indirect, through a field link or a
     * cycle); the violation is still reported, just without the deepest "where".
     */
    private Message blameParameterModified(MethodInfo target, ParameterInfo pi) {
        if (target.methodBody().isEmpty()) return null;
        AtomicReference<Message> found = new AtomicReference<>();
        target.methodBody().visit(e -> {
            if (found.get() != null) return false;
            if (e instanceof MethodCall mc) {
                // (1) receiver: pi.m(...) where m modifies its own object
                if (isVariable(mc.object(), pi) && isModifyingMethod(mc.methodInfo())) {
                    found.set(MessageImpl.cause(e.source(), target, "'" + pi.simpleName() + "."
                            + mc.methodInfo().name() + "(...)' modifies '" + pi.simpleName() + "'"));
                    return false;
                }
                // (2) argument: pi passed into a parameter slot that the callee modifies
                List<Expression> args = mc.parameterExpressions();
                List<ParameterInfo> params = mc.methodInfo().parameters();
                for (int k = 0; k < args.size() && k < params.size(); k++) {
                    if (isVariable(args.get(k), pi) && isModifiedParameter(params.get(k))) {
                        found.set(MessageImpl.cause(e.source(), target, "'" + pi.simpleName()
                                + "' is passed to '" + mc.methodInfo().name() + "', which modifies its parameter '"
                                + params.get(k).simpleName() + "'"));
                        return false;
                    }
                }
            } else if (e instanceof Assignment asg && pi.equals(rootOf(asg.variableTarget()))) {
                // (3) pi.field = ... or pi[i] = ...
                found.set(MessageImpl.cause(e.source(), target,
                        "a field or element of '" + pi.simpleName() + "' is assigned"));
                return false;
            }
            return true;
        });
        return found.get();
    }

    /**
     * Blame walk for a dependent field: <em>why</em> can the outside world reach this field's object graph? The
     * answer is already computed — it is the field's {@code LINKS} (written by {@code FieldAnalyzerImpl}, phase 2),
     * from which that same analyzer derives {@code INDEPENDENT_FIELD}. This mirrors its {@code computeIndependent}
     * loop and reports the link that drags the field down to DEPENDENT: a link to a parameter of a non-private
     * method (the caller kept a reference to what it passed in), or to a return value of one (the field is handed
     * out).
     * <p>
     * Reading the links rather than scanning the CST for {@code this.f = p} is what makes this correct: linking
     * computes <em>exact</em> assignments, so it sees through {@code this.x = Objects.requireNonNull(x)}, through a
     * local variable, through {@code list.subList(..)} — every shape a syntactic match would miss or misread.
     * <p>
     * {@code null} when the links are undecided, or when no single link explains it.
     */
    private Message blameFieldDependent(FieldInfo fieldInfo) {
        List<Culprit> culprits = culpritsExposing(fieldInfo);
        if (culprits.isEmpty()) return null;
        Culprit first = culprits.getFirst();
        return MessageImpl.cause(first.source(), first.method(), first.what());
    }

    /**
     * Every non-private method that makes the field dependent, with the statement that does it: a {@code return}
     * handing the field (or a view of it, or an object linked to it) to the caller, or the assignment storing a
     * parameter the caller keeps. One per method, the first link that explains it; read from the field's links as
     * {@link #blameFieldDependent} describes.
     */
    List<Culprit> culpritsExposing(FieldInfo fieldInfo) {
        Links links = fieldInfo.analysis().getOrNull(LinksImpl.LINKS, LinksImpl.class);
        if (links == null) return List.of();
        TypeInfo owner = fieldInfo.owner();
        Value.Independent independentOfType = analysisHelper.typeIndependentFromImmutableOrNull(owner,
                fieldInfo.type());
        if (independentOfType == null) return List.of();
        String field = "field '" + fieldInfo.name() + "'";
        Map<MethodInfo, Culprit> culprits = new LinkedHashMap<>();
        for (Link link : links) {
            Value.Independent toIndependent = independenceOfLink(link, links, independentOfType);
            if (toIndependent == null || !toIndependent.isDependent()) continue;
            // this.items.§m ≡ get.§m: the view's holder, as computeIndependent reaches it
            boolean view = LinkToField.sharesModification(link);
            Variable to = view ? Util.primary(link.to()) : link.to();
            if (to instanceof ParameterInfo pi && !pi.methodInfo().access().isPrivate()
                && owner.inHierarchyOf(pi.typeInfo())) {
                MethodInfo mi = pi.methodInfo();
                Source where = firstAssignmentTo(mi, fieldInfo);
                culprits.putIfAbsent(mi, new Culprit(mi, where != null ? where : pi.source(),
                        capitalize(describe(mi)) + " stores parameter '" + pi.simpleName() + "' in " + field
                        + ": the caller keeps a reference to it"));
            } else if (to instanceof ReturnVariable rv && !rv.methodInfo().access().isPrivate()
                       && owner.inHierarchyOf(rv.methodInfo().typeInfo())) {
                MethodInfo mi = rv.methodInfo();
                Source where = firstReturnOf(mi, fieldInfo);
                String what = view ? "a view of " + field
                        : link.from().equals(links.primary()) ? field : "an object linked to " + field;
                culprits.putIfAbsent(mi, new Culprit(mi, where != null ? where : mi.source(),
                        capitalize(describe(mi)) + " returns " + what + ": the caller can modify it"));
            }
        }
        return List.copyOf(culprits.values());
    }

    /**
     * Rule 1's culprits: per method other than a constructor, the first statement that modifies the field — a
     * modifying call on it, the field passed to a parameter the callee modifies, or an assignment into it
     * ({@code items[i] = x}, {@code this.box.value = x}). The evidence {@link #blameParameterModified} uses.
     */
    List<Culprit> culpritsModifying(TypeInfo owner, FieldInfo fieldInfo) {
        List<Culprit> culprits = new ArrayList<>();
        String field = "field '" + fieldInfo.name() + "'";
        owner.methods().stream().filter(mi -> !mi.methodBody().isEmpty()).forEach(mi -> {
            AtomicReference<Culprit> found = new AtomicReference<>();
            mi.methodBody().visit(e -> {
                if (found.get() != null) return false;
                if (e instanceof MethodCall mc) {
                    if (isField(mc.object(), fieldInfo) && isModifyingMethod(mc.methodInfo())) {
                        found.set(new Culprit(mi, e.source(), capitalize(describe(mi)) + " modifies " + field
                                + " ('" + fieldInfo.name() + "." + mc.methodInfo().name() + "(...)')"));
                        return false;
                    }
                    List<Expression> args = mc.parameterExpressions();
                    List<ParameterInfo> params = mc.methodInfo().parameters();
                    for (int k = 0; k < args.size() && k < params.size(); k++) {
                        if (isField(args.get(k), fieldInfo) && isModifiedParameter(params.get(k))) {
                            found.set(new Culprit(mi, e.source(), capitalize(describe(mi)) + " passes " + field
                                    + " to '" + mc.methodInfo().name() + "', which modifies it"));
                            return false;
                        }
                    }
                } else if (e instanceof Assignment asg && rootedInField(asg.variableTarget(), fieldInfo)) {
                    found.set(new Culprit(mi, e.source(), capitalize(describe(mi)) + " assigns into " + field));
                    return false;
                }
                return true;
            });
            if (found.get() != null) culprits.add(found.get());
        });
        return culprits;
    }

    /** The first {@code return} in {@code mi} whose value mentions the field; {@code null} when there is none. */
    private static Source firstReturnOf(MethodInfo mi, FieldInfo fieldInfo) {
        if (mi.methodBody().isEmpty()) return null;
        AtomicReference<Source> found = new AtomicReference<>();
        mi.methodBody().visit(e -> {
            if (found.get() != null) return false;
            if (e instanceof ReturnStatement rs && rs.expression() != null && mentions(rs.expression(), fieldInfo)) {
                found.set(rs.source());
                return false;
            }
            return true;
        });
        return found.get();
    }

    /** The first assignment to the field itself in {@code mi}; {@code null} when there is none. */
    private static Source firstAssignmentTo(MethodInfo mi, FieldInfo fieldInfo) {
        if (mi.methodBody().isEmpty()) return null;
        AtomicReference<Source> found = new AtomicReference<>();
        mi.methodBody().visit(e -> {
            if (found.get() != null) return false;
            if (e instanceof Assignment asg && asg.variableTarget() instanceof FieldReference fr
                && fr.fieldInfo() == fieldInfo) {
                found.set(e.source());
                return false;
            }
            return true;
        });
        return found.get();
    }

    private static boolean mentions(Expression expression, FieldInfo fieldInfo) {
        AtomicReference<Boolean> found = new AtomicReference<>(false);
        expression.visit(e -> {
            if (found.get()) return false;
            if (e instanceof Expression ex && isField(ex, fieldInfo)) {
                found.set(true);
                return false;
            }
            return true;
        });
        return found.get();
    }

    private static boolean isField(Expression e, FieldInfo fieldInfo) {
        return e instanceof VariableExpression ve && ve.variable() instanceof FieldReference fr
               && fr.fieldInfo() == fieldInfo && fr.scopeIsRecursivelyThis();
    }

    /** {@code this.items[i]}, {@code this.box.value}: a target strictly inside the field. */
    private static boolean rootedInField(Variable target, FieldInfo fieldInfo) {
        Variable current = target;
        Variable root = rootOf(current);
        while (root != current) {
            if (root instanceof FieldReference fr && fr.fieldInfo() == fieldInfo && fr.scopeIsRecursivelyThis()) {
                return true;
            }
            current = root;
            root = rootOf(current);
        }
        return false;
    }

    private static String capitalize(String s) {
        return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    /** A constructor's {@code name()} is {@code <init>}; name it after its type instead. */
    private static String describe(MethodInfo methodInfo) {
        return methodInfo.isConstructor()
                ? "the constructor of '" + methodInfo.typeInfo().simpleName() + "'"
                : "method '" + methodInfo.name() + "'";
    }

    /** The independence a single link contributes, exactly as {@code FieldAnalyzerImpl.computeIndependent} folds it. */
    private Value.Independent independenceOfLink(Link link, Links links, Value.Independent independentOfType) {
        if (link.from().equals(links.primary()) && link.linkNature().isIdenticalToOrAssignedFromTo()) {
            return independentOfType;
        }
        if (LinkToField.sharesModification(link)) {
            return independentOfType; // a view of the field: the whole field is handed out
        }
        if (!link.linkNature().isDecoration()) {
            return analysisHelper.typeIndependentFromImmutableOrNull(link.to().parameterizedType());
        }
        return null;
    }

    /**
     * Blame walk for a dependent method: which field does the return value expose? Read from the method's computed
     * {@code METHOD_LINKS} — {@code TypeModIndyAnalyzerImpl.doIndependentMethod} decides independence as
     * {@code worstLinkToFields(mlv.ofReturnValue())}, so the link that makes that fold return DEPENDENT is, exactly,
     * the reason. {@code LinkToField} holds the shared definition of "reaches a mutable field of the instance".
     * <p>
     * Reading the links rather than scanning for {@code return <field>} matters for the same reason it does on
     * fields: linking follows the object, not the syntax, so {@code return wrap(data)}, a return through a local, or
     * a field handed out via a builder are all named — none of which a syntactic match would see.
     * <p>
     * {@code null} when the links are undecided or nothing in them points at a mutable field of this.
     */
    private Message blameMethodDependent(MethodInfo impl) {
        MethodLinkedVariables mlv = impl.analysis().getOrNull(METHOD_LINKS, MethodLinkedVariablesImpl.class);
        if (mlv == null) return null;
        Variable reached = LinkToField.firstDependentLinkToField(mlv.ofReturnValue(), impl, analysisHelper);
        if (reached == null) return null;
        String what = reached instanceof FieldReference fr ? "the field '" + fr.fieldInfo().name() + "'"
                : "the captured variable '" + reached.simpleName() + "'";
        return MessageImpl.cause(impl, "its return value is linked to " + what
                                       + ", which is mutable: the caller can reach the type's own state through it");
    }

    /**
     * Blame walk for a modifying method: the first self-modification in {@code impl}'s body — a write to a field
     * of the instance ({@code count++}) or to a static field (§050 does not exempt those), or a modifying call on
     * {@code this}, one of its fields, or a static field. Located cause; {@code null} when nothing direct is found.
     */
    private Message blameMethodModifying(MethodInfo impl) {
        if (impl.methodBody().isEmpty()) return null;
        AtomicReference<Message> found = new AtomicReference<>();
        impl.methodBody().visit(e -> {
            if (found.get() != null) return false;
            if (e instanceof Assignment asg && asg.variableTarget() instanceof FieldReference fr) {
                if (fr.fieldInfo().isStatic()) {
                    found.set(MessageImpl.cause(e.source(), impl, "assigns static field '"
                            + fr.fieldInfo().owner().simpleName() + "." + fr.fieldInfo().name() + "'"));
                    return false;
                }
                if (fr.scopeIsRecursivelyThis()) {
                    found.set(MessageImpl.cause(e.source(), impl, "assigns field '" + fr.fieldInfo().name() + "'"));
                    return false;
                }
            }
            if (e instanceof MethodCall mc && isModifyingMethod(mc.methodInfo())
                && mc.object() instanceof VariableExpression ve && ve.variable() instanceof FieldReference frv
                && frv.fieldInfo().isStatic()) {
                found.set(MessageImpl.cause(e.source(), impl, "calls modifying method '" + mc.methodInfo().name()
                        + "' on static field '" + frv.fieldInfo().owner().simpleName() + "." + frv.fieldInfo().name()
                        + "'"));
                return false;
            }
            if (e instanceof MethodCall mc && isModifyingMethod(mc.methodInfo())
                && (mc.object() == null || mc.object() instanceof VariableExpression ve
                    && ve.variable() instanceof FieldReference frv && frv.scopeIsRecursivelyThis())) {
                found.set(MessageImpl.cause(e.source(), impl,
                        "calls modifying method '" + mc.methodInfo().name() + "' on the instance"));
                return false;
            }
            return true;
        });
        return found.get();
    }

    private static boolean isVariable(Expression e, Variable v) {
        return e instanceof VariableExpression ve && v.equals(ve.variable());
    }

    // the analyzer's own accessors — the same signal that decided the parameter modified — so the blame points at
    // exactly the call the analyzer "saw" modifying it, for shallow (JDK) callees as well as source ones.
    private boolean isModifyingMethod(MethodInfo mi) {
        return mi.isModifying();
    }

    private boolean isModifiedParameter(ParameterInfo p) {
        return p.isModified();
    }

    /** The variable a target is rooted at: {@code pi.f} / {@code pi[i]} (possibly nested) → {@code pi}. */
    private static Variable rootOf(Variable v) {
        if (v instanceof FieldReference fr) return fr.fieldReferenceBase();
        if (v instanceof DependentVariable dv) return dv.arrayVariableBase();
        return v;
    }
}
