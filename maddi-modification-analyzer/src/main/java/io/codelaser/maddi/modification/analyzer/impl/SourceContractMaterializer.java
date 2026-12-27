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

import static io.codelaser.maddi.cst.impl.analysis.PropertyImpl.IGNORE_MODIFICATIONS_FIELD;
import static io.codelaser.maddi.cst.impl.analysis.PropertyImpl.IMMUTABLE_FIELD;
import static io.codelaser.maddi.cst.impl.analysis.PropertyImpl.IMMUTABLE_METHOD;
import static io.codelaser.maddi.cst.impl.analysis.PropertyImpl.INDEPENDENT_METHOD;
import static io.codelaser.maddi.cst.impl.analysis.PropertyImpl.NON_MODIFYING_METHOD;
import static io.codelaser.maddi.cst.impl.analysis.PropertyImpl.STATIC_SIDE_EFFECTS_METHOD;

import java.util.concurrent.atomic.AtomicInteger;

import io.codelaser.maddi.modification.common.FunctionTypes;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.cst.api.analysis.Property;
import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.expression.AnnotationExpression;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.common.defaults.ContractReader;
import io.codelaser.maddi.modification.common.util.TolerantWrite;

/**
 * Writes a user's <em>dynamic type</em> contract on a SOURCE field or method into {@code analysis()}.
 * <p>
 * {@code AnnotationToProperty} turns annotations into property values, but it is only reached through
 * {@code ShallowTypeAnalyzer} / {@code ShallowMethodAnalyzer}, which handle elements the analyzer does not
 * see the source of. For a source element nothing puts the contract anywhere, so an {@code @Immutable} written
 * on a field or an accessor is read back by the {@link ContractReader} and by nothing else. Everything
 * downstream — the codec, the guard, the IDE daemon, and any future consumer of dynamic immutability — looks
 * in {@code analysis()}. This is the same gap the eventual analyzer closed for {@code EVENTUAL_METHOD}, and
 * it is closed the same way.
 *
 * <h2>Why only these two properties</h2>
 * Materializing a contract means the analyzer <b>trusts</b> the user rather than computing. That is defensible
 * exactly when the analyzer has no way of deriving the value for itself:
 * <ul>
 *   <li>{@link io.codelaser.maddi.cst.impl.analysis.PropertyImpl#IMMUTABLE_FIELD} and
 *       {@link io.codelaser.maddi.cst.impl.analysis.PropertyImpl#IMMUTABLE_METHOD} are <em>dynamic</em> type
 *       information: the declared type is {@code List<X>} while the object actually held or returned is
 *       immutable. Nothing in the declared type says so, and no source-level inference computes it today, so
 *       the contract is the only possible source. (Inferring it is a separate, inter-procedural problem — see
 *       {@code docs/design/dynamic-immutability-feasibility.md}.)</li>
 *   <li>Everything the analyzer <em>does</em> compute — the {@code INDEPENDENT_*} and {@code CONTAINER_*}
 *       family, {@code FINAL_FIELD}, … — is deliberately NOT materialized <b>on a method with a body</b>.
 *       Trusting a wrong contract there would silently replace a derived verdict with an assertion, and
 *       comparing the two is precisely what guard mode exists for.</li>
 *   <li><b>Exception, and it is not one: a BODILESS method.</b> {@code INDEPENDENT_METHOD} and
 *       {@code NON_MODIFYING_METHOD} contracted on an abstract method ARE materialized, because there is no
 *       body to compute from — the "computed" value is a fold over implementations, i.e. a reconstruction of
 *       the declaration the author already wrote. {@link ContractResolution} carries the full argument,
 *       including why a contract that conflicts with ANOTHER CONTRACT decides nothing.</li>
 * </ul>
 * Materializing cannot blunt any contract check that exists: the guard re-derives contracts from the CST
 * through the {@link ContractReader}, never from {@code analysis()}, and compares them against each
 * implementation's own computed value.
 *
 * <h2>Idempotent, and re-run every pass on purpose</h2>
 * For the computed-property arm a computed value always wins: we write only when nothing has been decided yet.
 * The BODILESS arm is the deliberate exception — there the contract must beat a value the analyzer already
 * wrote, or it lands only when it agrees, which is exactly when it changes nothing; it goes through
 * {@code TolerantWrite}, so the lattice still refuses a downgrade. And the write is repeated
 * each pass rather than done once on the first iteration, because {@code IteratingAnalyzerImpl}'s
 * clear-before-recompute ({@code clearDerivedFamily}) removes both properties along with the rest of the
 * derived family; a first-iteration-only materialization would be silently dropped on that path.
 */
public class SourceContractMaterializer {
    private static final String IGNORE_MODIFICATIONS_FQN = "io.codelaser.maddi.annotation.rare.IgnoreModifications";

    private final ContractReader contractReader;
    private final ContractResolution contractResolution;
    private final AtomicInteger propertyChanges;

    public SourceContractMaterializer(Runtime runtime, AtomicInteger propertyChanges,
                                      ContractResolution contractResolution) {
        this.contractReader = new ContractReader(runtime);
        this.contractResolution = contractResolution;
        this.propertyChanges = propertyChanges;
    }

    /*
     opt-in, CodeLaser/maddi-mod#160, the book's §080: a parameter of function type is implicitly @IgnoreModifications, on
     every method, with or without a body, unless it is annotated @Modified. ShallowMethodAnalyzer applies the same
     convention to library methods. What the function does to its argument is not ignored: that is for the call that
     supplies the function
     */
    private static final boolean FUNCTION_PARAMETER_IGNORED = Gate.isSet("FUNCTIONPARAMETERIGNORED");
    private static final String MODIFIED_FQN = "io.codelaser.maddi.annotation.Modified";

    private void ignoreFunctionParameter(ParameterInfo pi) {
        if (pi.analysis().haveAnalyzedValueFor(PropertyImpl.IGNORE_MODIFICATIONS_PARAMETER)
            || !FunctionTypes.isLibraryFunctionType(pi.parameterizedType())
            || pi.annotations().stream().anyMatch(ae -> MODIFIED_FQN.equals(ae.typeInfo().fullyQualifiedName()))) {
            return;
        }
        pi.analysis().set(PropertyImpl.IGNORE_MODIFICATIONS_PARAMETER, ValueImpl.BoolImpl.TRUE);
        CommonAnalyzerImpl.DECIDE.debug("SCM: @IgnoreModifications on {}, of function type", pi);
        propertyChanges.incrementAndGet();
    }

    public void materialize(MethodInfo methodInfo) {
        materialize(methodInfo, IMMUTABLE_METHOD);
        // A BODILESS method's contract is decided, not merely expected: there is no body to compute from, so
        // the value the analyzer would derive is a fold over implementations — a reconstruction of the very
        // declaration the author wrote. See ContractResolution for why deciding (seed + skip the fold) rather
        // than protecting (seed only) is the right shape, and for the contract-vs-contract exception.
        // ⚠ The scope is deliberately "no body", not "any source method": a method WITH a body can be computed,
        // and there the annotation stays an expectation the guard checks unless the author opts in explicitly
        // with contract=true. That arm is not implemented yet.
        if (methodInfo.isAbstract()) {
            materializeContracted(methodInfo, INDEPENDENT_METHOD);
            materializeContracted(methodInfo, NON_MODIFYING_METHOD);
            // @Modified(hc=true) (#25): the structural twin is a pure contract on a bodiless declaration -- the
            // deep arm above reads the @Modified, this writes the "hidden content only" refinement beside it, on
            // the method and on each parameter. Absent, readers fall back to the deep value.
            materializeTrueBool(methodInfo, PropertyImpl.STRUCTURALLY_NON_MODIFYING_METHOD);
            // @UnmodifiableView (#52): a pure contract on a bodiless declaration; a method with a body is computed
            materializeTrueBool(methodInfo, PropertyImpl.UNMODIFIABLE_VIEW_METHOD);
            for (ParameterInfo pi : methodInfo.parameters()) {
                materializeTrueBool(pi, PropertyImpl.STRUCTURALLY_UNMODIFIED_PARAMETER);
            }
        }
        // @StaticSideEffects is the global-escape twin of @IgnoreModifications: a pure contract on the safe
        // surface (e.g. System.setOut in an AAPI declaration) whose global effect the analyzer cannot see. On a
        // SOURCE method it is normally computed, but a source author may also assert it directly; materialize it
        // so it is read from analysis() like every other consumer expects. It caps nothing (SSE is informational,
        // feeding only the @IgnoreModifications containment guard), so trusting it here is safe.
        materializeTrueBool(methodInfo, STATIC_SIDE_EFFECTS_METHOD);
        // @Finalizer is a pure contract too: nothing computes it, and without materialization a SOURCE method's
        // annotation is read by nothing (MethodInfo.isFinalizer() reads analysis()). The Rust printer turns it into
        // a method taking self by value (CodeLaser/maddi#167).
        materializeTrueBool(methodInfo, PropertyImpl.FINALIZER_METHOD);
        // @IgnoreModifications on a SOURCE method (a log method writing a buffer): the same pure contract as on a
        // parameter or field below. Its callers do not count a call to it as a modification (the reachability
        // pass, ShallowMethodLinkComputer); the method's own NON_MODIFYING_METHOD stays computed.
        materializeTrueBool(methodInfo, PropertyImpl.IGNORE_MODIFICATION_METHOD);
        // @IgnoreModifications on a SOURCE parameter is the same pure-contract gap as the field arm below:
        // the author disclaims what the argument object does (typically a functional parameter applied to
        // this — Element.visit(@IgnoreModifications Predicate)); it cannot be computed, and without
        // materialization the annotation is read by nothing on source (AnnotationToProperty only runs for
        // shallow/AAPI elements). ParameterInfoImpl.isIgnoreModifications() and MethodModification's
        // disclaimer filters consume it. A contract on a declaration binds every override: the annotation
        // is written once, on the interface (the shallow analyzer gives jar methods the same inheritance),
        // so an implementation's parameter inherits the disclaimer from any overridden declaration.
        for (ParameterInfo pi : methodInfo.parameters()) {
            materializeTrueBool(pi, PropertyImpl.IGNORE_MODIFICATIONS_PARAMETER);
            if (!pi.analysis().haveAnalyzedValueFor(
                    PropertyImpl.IGNORE_MODIFICATIONS_PARAMETER)) {
                for (MethodInfo overridden : methodInfo.overrides()) {
                    if (pi.index() >= overridden.parameters().size()) continue;
                    ParameterInfo opi = overridden.parameters().get(pi.index());
                    if (opi.annotations().isEmpty()) continue;
                    if (contractReader.contracts(opi).get(
                            PropertyImpl.IGNORE_MODIFICATIONS_PARAMETER)
                                instanceof Value.Bool bool && bool.isTrue()) {
                        pi.analysis().set(
                                PropertyImpl.IGNORE_MODIFICATIONS_PARAMETER, bool);
                        CommonAnalyzerImpl.DECIDE.debug("SCM: Inherited @IgnoreModifications on {} from {}", pi, opi);
                        propertyChanges.incrementAndGet();
                        break;
                    }
                }
            }
            if (FUNCTION_PARAMETER_IGNORED) ignoreFunctionParameter(pi);
            if (methodInfo.isAbstract() && !pi.isIgnoreModifications()) {
                // CodeLaser/maddi-mod#259: the parameter's contract, from itself, its type's @Container or an
                // overridden declaration. The fold and the reachability pass leave a decided parameter alone, and the
                // shallow method analyzer, which runs once, may have come before the overridden declaration had it.
                materializeContractedUnmodified(pi);
            }
        }
    }

    public void materialize(FieldInfo fieldInfo) {
        materialize(fieldInfo, IMMUTABLE_FIELD);
        // @IgnoreModifications is a pure contract -- it cannot be computed (it declares that the author does not
        // care about this field's modifications), so on a SOURCE field the annotation would otherwise be read by
        // nothing. Materializing it lets @IgnoreModifications-as-hidden-content (road-to-immutability section 050)
        // work on source exactly as it does on shallow/AAPI types. It cannot blunt any derived verdict, since
        // nothing computes IGNORE_MODIFICATIONS_FIELD.
        materializeTrueBool(fieldInfo, IGNORE_MODIFICATIONS_FIELD);
        materializeIgnoreModificationsFromFieldType(fieldInfo);
    }

    /**
     * A field whose <em>type</em> carries a class-level {@code @IgnoreModifications} inherits the disclaimer,
     * so the memo idiom is declared once on the class whose whole purpose it is ({@code io.codelaser.maddi.support.Memo},
     * {@code IntMemo}) instead of being repeated on every field. Writing it into {@code analysis()} — rather
     * than special-casing it at each of the dozen read sites — is what makes every consumer agree.
     * <p>
     * This is not the rejected "skip type X by name" hack: that keyed on a type its author never marked, and
     * would have disclaimed fields whose authors intended nothing of the kind. Here the disclaimer is written,
     * deliberately, on the type. Note the deliberate asymmetry with {@link #materializeTrueBool}: that one bails
     * when the element carries no annotation of its own, which is exactly the case this method exists for.
     */
    private void materializeIgnoreModificationsFromFieldType(FieldInfo fieldInfo) {
        if (fieldInfo.analysis().haveAnalyzedValueFor(IGNORE_MODIFICATIONS_FIELD)) return;
        TypeInfo fieldType = fieldInfo.type().typeInfo();
        // hasBeenInspected() FIRST, and it is not an optimization: TypeInfo.annotations() goes through
        // EventuallyFinalOnDemand.get(), which RUNS the lazy byte-code loader. Asking every field's type for
        // its annotations therefore inspects types the analyzer would never have looked at, and that changes
        // verdicts -- measured on fernflower, where this rule should have been inert (no e2immu annotations in
        // that corpus at all) and instead moved ConstantPool.pool from @Independent to @Dependent. Source types
        // are final by the time analysis runs; a jar type is consulted once something else has inspected it,
        // and this runs every pass, so nothing is permanently missed.
        if (fieldType == null || !fieldType.hasBeenInspected() || fieldType.annotations().isEmpty()) return;
        for (AnnotationExpression ae : fieldType.annotations()) {
            if (IGNORE_MODIFICATIONS_FQN.equals(ae.typeInfo().fullyQualifiedName())) {
                fieldInfo.analysis().set(IGNORE_MODIFICATIONS_FIELD, ValueImpl.BoolImpl.TRUE);
                CommonAnalyzerImpl.DECIDE.debug("SCM: Contracted {} of {} = true, from the class-level"
                                                + " disclaimer on {}", IGNORE_MODIFICATIONS_FIELD, fieldInfo,
                        fieldType);
                propertyChanges.incrementAndGet();
                return;
            }
        }
    }

    /**
     * Seed an adjudicated contract on a bodiless method. Writes only a value that is not the silent default
     * (DEPENDENT / modifying): those are indistinguishable from an absent annotation, and writing them would
     * turn "nobody said anything" into a decision. A conflict decides nothing — {@code ContractResolution}
     * returns no value, and {@code GuardAnalyzerImpl} reports it.
     */
    private void materializeContracted(MethodInfo methodInfo, Property property) {
        Value value = contractResolution.resolve(methodInfo, property).value();
        if (value == null) return;
        boolean worthWriting = value instanceof Value.Independent independent && independent.isAtLeastIndependentHc()
                               || value instanceof Value.Bool bool && bool.isTrue();
        if (!worthWriting) return;
        // ⛔ NOT "write only when nothing has been decided yet", which is the rule for the computed-property arm
        // above. A contract on a bodiless method must beat a value the analyzer already wrote, or it lands only
        // when it agrees — which is exactly when it changes nothing. Measured on vavr 2026-09-22: of ten
        // @NotModified contracts on io.vavr.Value, the three with no modifying implementation "worked" and the
        // seven that mattered did not, because pass 1 had already written FALSE for them.
        // ⚠ The asymmetry that hid this: clearDerivedFamily clears INDEPENDENT_METHOD but NOT
        // NON_MODIFYING_METHOD, so the @Independent arm was re-seeded every pass into a cleared slot and looked
        // like it worked, while the @NotModified arm only ever saw an occupied one.
        // setAllowControlledOverwrite, not set(): the lattice still refuses a DOWNGRADE, so a contract cannot
        // silently weaken a stronger value that is already there -- that case is a contract-vs-computed
        // disagreement, and the guard reports it.
        if (TolerantWrite.setAllowControlledOverwrite(methodInfo.analysis(), property, value, methodInfo)) {
            CommonAnalyzerImpl.DECIDE.debug("SCM: Contracted {} of bodiless {} = {}", property, methodInfo, value);
            propertyChanges.incrementAndGet();
        }
    }

    // as materializeContracted, for a parameter: only TRUE is written
    private void materializeContractedUnmodified(ParameterInfo pi) {
        if (contractResolution.resolve(pi, PropertyImpl.UNMODIFIED_PARAMETER).value() instanceof Value.Bool bool
            && bool.isTrue()
            && TolerantWrite.setAllowControlledOverwrite(pi.analysis(), PropertyImpl.UNMODIFIED_PARAMETER, bool)) {
            CommonAnalyzerImpl.DECIDE.debug("SCM: Contracted {} of {} = true", PropertyImpl.UNMODIFIED_PARAMETER, pi);
            propertyChanges.incrementAndGet();
        }
    }

    private void materialize(Info info, Property property) {
        if (info.analysis().haveAnalyzedValueFor(property)) return; // computed, or already materialized
        // the reader re-derives from the CST on every call; most elements carry no annotation at all, and of
        // those that do, @Override is by far the most common. Skip before paying for the walk.
        if (info.annotations().isEmpty()) return;
        if (contractReader.contracts(info).get(property) instanceof Value.Immutable immutable
            && !immutable.isDefault()) {
            // MUTABLE is the default: writing it would record an "annotation" indistinguishable from silence
            info.analysis().set(property, immutable);
            CommonAnalyzerImpl.DECIDE.debug("SCM: Contracted {} of {} = {}", property, info, immutable);
            propertyChanges.incrementAndGet();
        }
    }

    // as materialize(Info, Property) but for a boolean contract; only TRUE is written (FALSE is the silent
    // default, indistinguishable from an absent annotation)
    private void materializeTrueBool(Info info, Property property) {
        if (info.analysis().haveAnalyzedValueFor(property)) return;
        if (info.annotations().isEmpty()) return;
        if (contractReader.contracts(info).get(property) instanceof Value.Bool bool && bool.isTrue()) {
            info.analysis().set(property, bool);
            CommonAnalyzerImpl.DECIDE.debug("SCM: Contracted {} of {} = {}", property, info, bool);
            propertyChanges.incrementAndGet();
        }
    }
}
