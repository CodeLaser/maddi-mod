package io.codelaser.maddi.modification.analyzer.impl;

import static io.codelaser.maddi.cst.impl.analysis.ValueImpl.BoolImpl.FALSE;
import static io.codelaser.maddi.cst.impl.analysis.ValueImpl.BoolImpl.TRUE;
import static io.codelaser.maddi.cst.impl.analysis.ValueImpl.IndependentImpl.INDEPENDENT;
import static io.codelaser.maddi.modification.prepwork.callgraph.ComputePartOfConstructionFinalField.writesAreNoModification;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.codelaser.maddi.cst.api.analysis.Message;
import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.expression.MethodReference;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.statement.Block;
import io.codelaser.maddi.cst.api.statement.Statement;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.DependentVariable;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.This;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.FieldAnalyzer;
import io.codelaser.maddi.modification.analyzer.IteratingAnalyzer;
import io.codelaser.maddi.modification.common.AnalysisHelper;
import io.codelaser.maddi.modification.common.util.TolerantWrite;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.LinkNatureImpl;
import io.codelaser.maddi.modification.link.impl.LinkVariable;
import io.codelaser.maddi.modification.link.impl.translate.VariableTranslationMap;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.variable.*;
import io.codelaser.maddi.modification.prepwork.variable.impl.LinksImpl;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableInfoImpl;

public class FieldAnalyzerImpl extends CommonAnalyzerImpl implements FieldAnalyzer {

    private static final Logger LOGGER = LoggerFactory.getLogger(FieldAnalyzerImpl.class);
    // see computeIndependent
    private static final boolean CB_FIELD_PESSIMISM = System.getenv("NOCBFIELDPESSIMISM") == null;
    // CodeLaser/maddi-mod#103: a link whose transported type is undecided waits, as the field's own content type does
    private static final boolean WAIT_TRANSPORTED = System.getenv("NOWAITTRANSPORTED") == null;

    private final Runtime runtime;
    private final AnalysisHelper analysisHelper = new AnalysisHelper();
    private io.codelaser.maddi.modification.analyzer.ownership.OwnershipFeed ownershipFeed;

    void setOwnershipFeed(io.codelaser.maddi.modification.analyzer.ownership.OwnershipFeed ownershipFeed) {
        this.ownershipFeed = ownershipFeed;
    }

    public FieldAnalyzerImpl(Runtime runtime, IteratingAnalyzer.Configuration configuration,
                             AtomicInteger propertyChanges, List<Message> analyzerMessages) {
        super(configuration, propertyChanges, analyzerMessages);
        this.runtime = runtime;
    }

    @Override
    public void go(FieldInfo fieldInfo, boolean cycleBreakingActive) {
        go(fieldInfo, cycleBreakingActive, false);
    }

    @Override
    public boolean go(FieldInfo fieldInfo, boolean cycleBreakingActive, boolean waitForContentType) {
        InternalFieldAnalyzer analyzer = new InternalFieldAnalyzer();
        return analyzer.go(fieldInfo, cycleBreakingActive, waitForContentType);
    }

    // also for the independence of a parameter: where a local of a nested block comes from (#328)
    static List<Statement> endsOfAllBlocks(MethodInfo methodInfo) {
        return InternalFieldAnalyzer.endsOfBlocks(methodInfo);
    }

    /*
     CodeLaser/maddi-mod#329, gate NOWHOLEFIELDINCONTENT: a type that puts the object of a field into a collection of the
     caller, or takes it from one, shares that object, as with a getter or setter.
     */
    private static final boolean WHOLE_FIELD_IN_CONTENT = !Gate.isSet("NOWHOLEFIELDINCONTENT");

    private class InternalFieldAnalyzer {
        private boolean go(FieldInfo fieldInfo, boolean cycleBreakingActive, boolean waitForContentType) {
            LOGGER.debug("Do field {}", fieldInfo);
            Value.Bool unmodifiedDone = fieldInfo.analysis().getOrDefault(PropertyImpl.UNMODIFIED_FIELD, FALSE);
            Value.Independent currentIndependent = fieldInfo.analysis().getOrDefault(PropertyImpl.INDEPENDENT_FIELD,
                    ValueImpl.IndependentImpl.DEPENDENT);

            List<MethodInfo> methodsReferringToField = fieldInfo.owner().primaryType()
                    .recursiveSubTypeStream()
                    .flatMap(TypeInfo::constructorAndMethodStream)
                    .filter(mi -> notEmptyOrSyntheticAccessorAndReferringTo(mi, fieldInfo))
                    .toList();

            if (unmodifiedDone.isFalse()) {
                Value.Bool unmodified = computeUnmodified(fieldInfo, methodsReferringToField, false);
                if (unmodified != null) {
                    if (TolerantWrite.setAllowControlledOverwrite(fieldInfo.analysis(), PropertyImpl.UNMODIFIED_FIELD, unmodified, fieldInfo)) {
                        DECIDE.debug("FI: Decide unmodified of field {} = {}", fieldInfo, unmodified);
                        propertyChanges.incrementAndGet();
                    }
                } else if (cycleBreakingActive) {
                    // not asserted: under the MODREACH freeze (P2.3b re-derivation) this write is
                    // refused by design — the reachability pass is the single writer
                    boolean write = TolerantWrite.setAllowControlledOverwrite(fieldInfo.analysis(), PropertyImpl.UNMODIFIED_FIELD, TRUE, fieldInfo);
                    if (write) {
                        DECIDE.info("FI: Decide unmodified of field {} = true by {}", fieldInfo, highlight("cycleBreaking"));
                        propertyChanges.incrementAndGet();
                    }
                } else {
                    UNDECIDED.debug("FI: Unmodified of field {} undecided", fieldInfo);
                }
            }
            // #25: the structural twin, the same computation over the structural statement-level verdicts
            Value.Bool structurallyDone = fieldInfo.analysis().getOrDefault(PropertyImpl.STRUCTURALLY_UNMODIFIED_FIELD, FALSE);
            if (structurallyDone.isFalse()) {
                Value.Bool structural = computeUnmodified(fieldInfo, methodsReferringToField, true);
                if (structural != null) {
                    if (TolerantWrite.setAllowControlledOverwrite(fieldInfo.analysis(),
                            PropertyImpl.STRUCTURALLY_UNMODIFIED_FIELD, structural, fieldInfo)) {
                        DECIDE.debug("FI: Decide structurally unmodified of field {} = {}", fieldInfo, structural);
                        propertyChanges.incrementAndGet();
                    }
                } else if (cycleBreakingActive) {
                    if (TolerantWrite.setAllowControlledOverwrite(fieldInfo.analysis(),
                            PropertyImpl.STRUCTURALLY_UNMODIFIED_FIELD, TRUE, fieldInfo)) {
                        propertyChanges.incrementAndGet();
                    }
                }
            }

            Links linkedVariables = computeLinkedVariables(fieldInfo, methodsReferringToField);
            if (linkedVariables == null) {
                if (cycleBreakingActive) {
                    // idempotent: on re-runs of the breaking pass the value may already stand (write=false);
                    // the former 'assert write' + unconditional fall-through-with-null crashed 200+ elements
                    // when cycle breaking first activated at corpus scale
                    if (TolerantWrite.setAllowControlledOverwrite(fieldInfo.analysis(), LinksImpl.LINKS,
                            LinksImpl.EMPTY, fieldInfo)) {
                        DECIDE.info("FI: Decide linked variables of field {} = empty by {}", fieldInfo, CYCLE_BREAKING);
                        propertyChanges.incrementAndGet();
                    }
                    linkedVariables = fieldInfo.analysis().getOrDefault(LinksImpl.LINKS, LinksImpl.EMPTY);
                } else {
                    UNDECIDED.debug("FI: Linked variables of field {} undecided", fieldInfo);
                    return false;
                }
            }
            // latest wins (maddi-mod#128): the links are a function of the methods' current variable data. The first
            // iteration's value carries the pessimism of callees not yet decided as extra links; "richer wins"
            // kept it for good in a cold run, where a seeded run, starting from decided callees, never computes it
            if (TolerantWrite.setLatestWins(fieldInfo.analysis(), LinksImpl.LINKS, linkedVariables, fieldInfo)) {
                DECIDE.debug("FI: Decide linked variables of field {} = {}", fieldInfo, linkedVariables);
                propertyChanges.incrementAndGet();
            }
            if (!currentIndependent.isIndependent()) {
                Value.Independent independent = computeIndependent(fieldInfo, linkedVariables,
                        methodsReferringToField.stream().anyMatch(InternalFieldAnalyzer::isDegraded),
                        cycleBreakingActive, new HashSet<>());
                if (independent != null) {
                    if (TolerantWrite.setAllowControlledOverwrite(fieldInfo.analysis(), PropertyImpl.INDEPENDENT_FIELD, independent, fieldInfo)) {
                        DECIDE.debug("FI: Decide independent of field {} = {}", fieldInfo, independent);
                        propertyChanges.incrementAndGet();
                    }
                } else if (cycleBreakingActive && waitForContentType) {
                    // computeIndependent only returns null while the content type's immutability is undecided
                    UNDECIDED.debug("FI: Independent of field {} waits for its content type", fieldInfo);
                    return true;
                } else if (cycleBreakingActive) {
                    boolean write = TolerantWrite.setAllowControlledOverwrite(fieldInfo.analysis(), PropertyImpl.INDEPENDENT_FIELD, INDEPENDENT, fieldInfo);
                    assert write;
                    DECIDE.info("FI: Decide independent of field {} = INDEPENDENT by {}", fieldInfo, CYCLE_BREAKING);
                    propertyChanges.incrementAndGet();
                } else {
                    UNDECIDED.debug("FI: Independent of field {} undecided", fieldInfo);
                }
            }
            return false;
        }

        /**
         * Independence contributed by what the field actually HOLDS, which is not always what its declared type
         * says — see {@link DynamicImmutability}, which owns the rule and the reasoning. The whole field object is
         * reached here (this grades the field itself), so the dynamic value legitimately applies.
         */
        private Value.Independent independentOfFieldContent(TypeInfo owner, FieldInfo fieldInfo) {
            Value.Independent fromDeclaredType = analysisHelper.typeIndependentFromImmutableOrNull(owner,
                    fieldInfo.type());
            return DynamicImmutability.improve(fromDeclaredType, fieldInfo);
        }

        private boolean notEmptyOrSyntheticAccessorAndReferringTo(MethodInfo mi, FieldInfo fieldInfo) {
            if (!mi.methodBody().isEmpty()) {
                // the end of every block, not only the method's: a field reached through a block's local is gone
                // from the statement holding the block (#186)
                return endsOfBlocks(mi).stream().anyMatch(statement -> {
                    VariableData vd = VariableDataImpl.of(statement);
                    // null when the statement carries no variable data, e.g. a constructor whose only
                    // statement is the synthetic super() (openjdk keeps it; it has no variable data): no field refs
                    return vd != null && vd.variableInfoStream().anyMatch(vi ->
                            vi.variable() instanceof FieldReference fr && fr.fieldInfo() == fieldInfo);
                });
            }
            Value.FieldValue fieldValue = mi.analysis().getOrDefault(PropertyImpl.GET_SET_FIELD,
                    ValueImpl.GetSetValueImpl.EMPTY);
            return fieldValue.field() == fieldInfo;
        }

        private static boolean isDegraded(MethodInfo methodInfo) {
            Value.Bool degraded = methodInfo.analysis().getOrNull(PropertyImpl.DEGRADED_ANALYSIS_METHOD,
                    ValueImpl.BoolImpl.class);
            return degraded != null && degraded.isTrue();
        }

        // SharedVariable itself is out of reach here (it extends maddi-cst-impl's LocalVariableImpl): a LinkVariable
        // with the rep's prefix
        private static boolean containsRep(Variable variable) {
            return variable.variableStreamDescend().anyMatch(v -> v instanceof LinkVariable
                                                                  && v.fullyQualifiedName().startsWith(SHARED_PREFIX));
        }

        private static final String SHARED_PREFIX = "$__sv_";

        private Links computeLinkedVariables(FieldInfo fieldInfo, List<MethodInfo> methodsReferringToField) {
            FieldReference primary = runtime.newFieldReference(fieldInfo);
            Links.Builder builder = new LinksImpl.Builder(primary);
            boolean undecided = false;
            for (MethodInfo methodInfo : methodsReferringToField) {
                // a degraded method's variable data holds no links past the point where linking gave up: it
                // decides nothing here (and computeIndependent goes pessimistic for it); waiting for it kept the
                // field undecided until cycle breaking wrote its links EMPTY -- an optimistic @Independent
                if (!methodInfo.methodBody().isEmpty() && !isDegraded(methodInfo)) {
                    VariableData vd = VariableDataImpl.of(methodInfo.methodBody().lastStatement());
                    for (VariableInfo vi : vd.variableInfoIterable()) {
                        if (vi.variable() instanceof FieldReference fr && fr.fieldInfo() == fieldInfo) {
                            Links lv = vi.linkedVariables();
                            if (FieldLinkTrace.traced(fieldInfo)) FieldLinkTrace.fieldReads(fieldInfo, methodInfo, lv);
                            if (lv == null) {
                                // no linked variables yet
                                undecided = true;
                            } else if (!lv.isEmpty()) {
                                // we're only interested in parameters, other fields, return values
                                for (Link l : lv) {
                                    // a link graph's group representative left in the field side ('this.f[$__sv_i]'),
                                    // by a path the extraction's expansion does not cover: dropped, as a rep is
                                    // everywhere else (SharedVariable.acceptForLinkedVariables). It cannot be stored,
                                    // and the expanded members' links are there beside it (hibernate-core: three
                                    // fields' '~' links)
                                    if (containsRep(l.from())) continue;
                                    if (LinkVariable.acceptForLinkedVariables(l.to())
                                        && primary.equals(Util.primary(l.from()))
                                        // avoid duplicate links
                                        && !builder.contains(l.from(), l.linkNature(), l.to())) {
                                        builder.add(l.from(), l.linkNature(), l.to());
                                    } else if (!LinkVariable.acceptForLinkedVariables(l.to())
                                               && primary.equals(Util.primary(l.from()))
                                               && !l.linkNature().isDecoration()) {
                                        // task #43: ONE-HOP LOCAL ELIMINATION. A field linked to a
                                        // LOCAL whose provenance is a parameter's/field's hidden
                                        // content lost the link entirely (the transform-bridge
                                        // unsoundness): field ~ local ∘ local.§$ ← p.§$ must
                                        // compose to field ~ p.§$ — the weakest content-tier
                                        // claim; a ∈ b ⊆ c ⇒ a ∈ c (README nature algebra).
                                        // computeIndependent grades it by transported content.
                                        composeThroughLocal(vd, builder, l);
                                    }
                                }
                            }
                        }
                    }
                }
            }
            Links result = undecided ? null : builder.build();
            if (FieldLinkTrace.traced(fieldInfo)) FieldLinkTrace.fieldResult(fieldInfo, result);
            return result;
        }


        /**
         * Task #43: compose {@code field REL local} with the local's own summary-visible provenance
         * links into {@code field ~ target}. Only content-carrying provenance is followed (the
         * local's whole-object or §-face links to accepted targets); the composed nature is the
         * conservative "shares elements" {@code ~} — enough for computeIndependent's
         * transported-content grading, never stronger than the evidence.
         */
        private void composeThroughLocal(VariableData vd, Links.Builder builder, Link fieldToLocal) {
            // plain-face algebra only: §-faced from-sides (this.parts[i].§m ...) must not pair with
            // plain targets (engine invariant), and the composed claim is emitted at the PRIMARY of
            // the provenance target — 'field ~ p' (shares elements with the parameter's object
            // graph), the weakest whole-face content claim
            if (Util.virtual(fieldToLocal.from())) return;
            Variable local = Util.primary(fieldToLocal.to());
            if (local == null) return;
            VariableInfoContainer vic = vd.variableInfoContainerOrNull(local.fullyQualifiedName());
            if (vic == null) return;
            Links localLinks = vic.best().linkedVariables();
            if (localLinks == null) return;
            Variable fieldPrimary = Util.primary(fieldToLocal.from());
            if (fieldPrimary instanceof FieldReference tfr && FieldLinkTrace.traced(tfr.fieldInfo())) {
                FieldLinkTrace.throughLocal(tfr.fieldInfo(), vd, fieldToLocal, localLinks);
            }
            for (Link ll : localLinks) {
                if (ll.linkNature().isDecoration()) continue;
                Variable target = Util.primary(ll.to());
                if (target == null || !LinkVariable.acceptForLinkedVariables(target)
                    || target.equals(local) || target.equals(fieldPrimary) || Util.virtual(target)) continue;
                if (!builder.contains(fieldToLocal.from(), LinkNatureImpl.SHARES_ELEMENTS, target)) {
                    builder.add(fieldToLocal.from(), LinkNatureImpl.SHARES_ELEMENTS, target);
                }
            }
        }

        /** @param structural the structural twin (#25): the statement-level structural verdict, falling back to the deep one */
        private Value.Bool computeUnmodified(FieldInfo fieldInfo, List<MethodInfo> methodsReferringToField,
                                             boolean structural) {
            // hidden content: the field is never modified, whatever is done to the object in it
            if (Util.isHiddenContentFieldDeclaration(fieldInfo)) return TRUE;
            boolean undecided = false;
            for (MethodInfo methodInfo : methodsReferringToField) {
                Value.FieldValue fieldValue = methodInfo.analysis().getOrDefault(PropertyImpl.GET_SET_FIELD,
                        ValueImpl.GetSetValueImpl.EMPTY);
                if (fieldInfo == fieldValue.field()) {
                    LOGGER.debug("Getters/setters cannot modify the field {}", fieldInfo);
                } else if (!writesAreNoModification(fieldInfo.owner(), methodInfo)) { // construction, or never called (#83)
                    // a degraded method may have modified the field: its variable data cannot tell
                    if (isDegraded(methodInfo)) {
                        if (FieldLinkTrace.traced(fieldInfo)) {
                            System.out.println("FIELDLINKTRACE modified " + fieldInfo.fullyQualifiedName() + " by degraded "
                                               + methodInfo.fullyQualifiedName());
                        }
                        return FALSE;
                    }
                    for (Statement statement : endsOfBlocks(methodInfo)) {
                        VariableData vd = VariableDataImpl.of(statement);
                        if (vd == null) continue; // a nested statement's data may have been flattened away
                        for (VariableInfo vi : vd.variableInfoIterable()) {
                            if (vi.variable() instanceof FieldReference fr && fr.fieldInfo() == fieldInfo) {
                                Value.Bool v = unmodifiedVariable(vi, structural);
                                if (v == null) {
                                    undecided = true;
                                } else if (v.isFalse()) {
                                    if (FieldLinkTrace.traced(fieldInfo)) {
                                        System.out.println("FIELDLINKTRACE modified " + fieldInfo.fullyQualifiedName()
                                                           + " structural=" + structural + " by " + methodInfo.fullyQualifiedName()
                                                           + " at " + statement.source().index() + " variable " + vi.variable()
                                                           + " links " + vi.linkedVariables());
                                    }
                                    return FALSE;
                                }
                            }
                        }
                    }
                }
            }
            Value.Bool viaInheritedDefault = modifiableThroughInheritedDefaultMethod(fieldInfo);
            if (viaInheritedDefault == null) undecided = true;
            else if (viaInheritedDefault.isFalse()) {
                if (FieldLinkTrace.traced(fieldInfo)) {
                    System.out.println("FIELDLINKTRACE modified " + fieldInfo.fullyQualifiedName() + " via inherited default");
                }
                return FALSE;
            }
            return undecided ? null : TRUE;
        }

        /*
         The method's last statement, and the last statement of every nested block. A field reached through a local
         declared in a block, 'H item = blocks[i]; item.container.end();' in a loop body, is known up to the end of that
         block only: the statement holding the block keeps neither the local nor the field references scoped on it, so
         the method's last statement does not see the modification (CodeLaser/maddi-mod#186). A block's last statement
         does, its variable data cumulative over the block.
         */
        private static List<Statement> endsOfBlocks(MethodInfo methodInfo) {
            List<Statement> ends = new ArrayList<>();
            Statement last = methodInfo.methodBody().lastStatement();
            assert last != null;
            ends.add(last);
            nestedEnds(methodInfo.methodBody(), ends);
            return ends;
        }

        private static void nestedEnds(Block block, List<Statement> ends) {
            for (Statement statement : block.statements()) {
                if (statement instanceof Block nested) {
                    addEnd(nested, ends);
                } else {
                    statement.subBlockStream().forEach(sub -> addEnd(sub, ends));
                }
            }
        }

        private static void addEnd(Block block, List<Statement> ends) {
            if (block.isEmpty()) return;
            ends.add(block.lastStatement());
            nestedEnds(block, ends);
        }

        private static Value.Bool unmodifiedVariable(VariableInfo vi, boolean structural) {
            Value.Bool deep = vi.analysis().getOrNull(VariableInfoImpl.UNMODIFIED_VARIABLE, ValueImpl.BoolImpl.class);
            if (!structural) return deep;
            Value.Bool s = vi.analysis().getOrNull(VariableInfoImpl.STRUCTURALLY_UNMODIFIED_VARIABLE,
                    ValueImpl.BoolImpl.class);
            return s != null ? s : deep;
        }

        /*
        A modifying 'default' method inherited (not overridden) from an interface can reach this field through an
        abstract accessor that the owner overrides to return it: interface Buffer { List<String> items();
        default void add(String s) { items().add(s); } } — the default method is analyzed once, in the interface's
        context, where the accessor backs no field, so its summary records only 'modifies this'; the field-level
        detail is not recoverable there. Sound over-approximation on the owner's side: when the owner inherits a
        modifying default method it does not override, every field backed by an accessor overriding an interface
        accessor is modifiable through it. (notes/default-method-modification-not-propagated-to-impl-field.md)

        Returns FALSE = modifiable through such a method, TRUE = no such method, null = a candidate default
        method's modification status is not yet decided.
         */
        private Value.Bool modifiableThroughInheritedDefaultMethod(FieldInfo fieldInfo) {
            TypeInfo owner = fieldInfo.owner();
            boolean accessorOverridesInterface = owner.methodStream().anyMatch(accessor -> {
                Value.FieldValue afv = accessor.analysis().getOrDefault(PropertyImpl.GET_SET_FIELD,
                        ValueImpl.GetSetValueImpl.EMPTY);
                return afv.field() == fieldInfo && !afv.setter()
                       && accessor.overrides().stream().anyMatch(o -> o.isAbstract() && o.typeInfo().isInterface());
            });
            if (!accessorOverridesInterface) return TRUE;
            boolean undecided = false;
            for (TypeInfo superType : owner.superTypesExcludingJavaLangObject()) {
                if (!superType.isInterface()) continue;
                for (MethodInfo d : superType.methods()) {
                    if (d.isAbstract() || d.isStatic() || d.access().isPrivate()) continue;
                    boolean overriddenByOwner = owner.methodStream().anyMatch(m -> m.overrides().contains(d));
                    if (overriddenByOwner) continue; // the owner's own version is analyzed with the field visible
                    Value.Bool nonModifying = d.analysis().getOrNull(PropertyImpl.NON_MODIFYING_METHOD,
                            ValueImpl.BoolImpl.class);
                    if (nonModifying == null) undecided = true;
                    else if (nonModifying.isFalse()) return FALSE;
                }
            }
            return undecided ? null : TRUE;
        }

        /*
         Cycle breaking: the field's content type is still undecided (it waits on this field's own type, or a cycle
         through it). The content's independence matters only where the field is exposed: non-private, a degraded
         referrer, or linked to a non-private parameter or return value. So assume it @Dependent and grade the
         exposure: an unexposed field is still @Independent, an exposed one is @Dependent. Writing @Independent
         outright (NOCBFIELDPESSIMISM) let a cold run settle above what a seeded run, with the content type decided,
         computes (fernflower's Statement.endpoints, VarVersionsProcessor.typeProcessor), and the early cutoff fell back.
         */
        private Value.Independent computeIndependent(FieldInfo fieldInfo, Links links, boolean degradedReferrer,
                                                     boolean cycleBreakingActive, Set<FieldInfo> visited) {
            visited.add(fieldInfo);
            TypeInfo owner = fieldInfo.owner();
            Value.Independent independentOfType = independentOfFieldContent(owner, fieldInfo);
            if (independentOfType == null) {
                if (!cycleBreakingActive || !CB_FIELD_PESSIMISM) return null; // wait
                independentOfType = ValueImpl.IndependentImpl.DEPENDENT;
            }
            if (independentOfType.isIndependent()) return INDEPENDENT;
            // a non-private field is reached directly: an external modification (road 080, "on a field, directly
            // accessed from the object") needs no method to hand it out. Its content's own independence, and no
            // better, as rule 2 judges such a field on the immutability side. A public List that no method touched
            // had no links, and left its type @Independent (maddi-java-demo's AddNewClass, 2026-10-31).
            // Static fields too: a public static List is modified from outside just the same. Not a self-referencing
            // field, which the type's own verdict publishes (an enum's constants waited on the enum, and stuck at
            // dependent)
            if (!fieldInfo.access().isPrivate() && !owner.equals(fieldInfo.type().bestTypeInfo())) {
                return independentOfType;
            }
            // a method referring to the field degraded (work ceiling, crash): whatever it did with the field is
            // unknown, so grade as if it linked the field directly to a parameter or return value: the content's
            // own independence, and no better
            if (degradedReferrer) return independentOfType;
            Value.Independent independent = gradeLinks(fieldInfo, links, independentOfType, cycleBreakingActive, false,
                    visited);
            if (independent == null) return null; // wait
            // what the callers of a private constructor or method pass (#288)
            if (!PrivateCallers.OFF && independent.isIndependent() && !fieldInfo.isStatic()
                && !handedOverByAll(fieldInfo, links)) {
                List<MethodInfo> callers = privateCallers.computeIfAbsent(fieldInfo, PrivateCallers::ofField);
                if (callers.stream().anyMatch(InternalFieldAnalyzer::isDegraded)) return independentOfType;
                Links passed = callers.isEmpty() ? LinksImpl.EMPTY : linksOfCreatedObjects(fieldInfo, callers);
                independent = passed == null ? null
                        : gradeLinks(fieldInfo, passed, independentOfType, cycleBreakingActive, true, visited);
                if (independent == null) {
                    if (!cycleBreakingActive) return null; // wait
                    independent = independentOfType;
                }
            }
            return independentOfType.max(independent);
        }

        /*
         #288: every private parameter that the field holds is handed over by all callers (the ownership round's feed): a
         builder's 'build()' that is a finalizer passes its own list, and is gone (road §055, "Handing over what you
         own"). What the object contains is graded with the field's own links.
         */
        private boolean handedOverByAll(FieldInfo fieldInfo, Links links) {
            if (ownershipFeed == null || ownershipFeed.isEmpty()) return false;
            List<ParameterInfo> parameters = links.stream().map(l -> Util.primary(l.to()))
                    .filter(v -> v instanceof ParameterInfo pi && pi.methodInfo().access().isPrivate())
                    .map(v -> (ParameterInfo) v).distinct().toList();
            return !parameters.isEmpty() && parameters.stream().allMatch(pi -> ownershipFeed.handedOverInto(pi, fieldInfo));
        }

        /*
         #288: the links of the field in the objects that its type's private constructors and methods filled, as their
         callers see them: 'of.ref ← 0:r' in 'static A of(R r) { return new A(r); }', written as links of 'this.ref'.
         The link engine has composed them already, whether the object is returned, stored, or held in a local; an
         object without a variable shows on the other side only, '0:r → oc:10-59.ref', and only when object creations are
         tracked (Configuration.trackObjectCreations, on with the reachability pass). Null while undecided.
         */
        private Links linksOfCreatedObjects(FieldInfo fieldInfo, List<MethodInfo> callers) {
            FieldReference primary = runtime.newFieldReference(fieldInfo);
            Links.Builder builder = new LinksImpl.Builder(primary);
            for (MethodInfo caller : callers) {
                for (Statement statement : endsOfBlocks(caller)) {
                    VariableData vd = VariableDataImpl.of(statement);
                    if (vd == null) continue; // a nested statement's data may have been flattened away
                    // not linked yet: none of its variables has links. Some variables never get any
                    if (vd.variableInfoStream().findAny().isPresent()
                        && vd.variableInfoStream().allMatch(vi -> vi.linkedVariables() == null)) return null;
                    for (VariableInfo vi : vd.variableInfoIterable()) {
                        Links lv = vi.linkedVariables();
                        if (lv == null) continue;
                        for (Link l : lv) {
                            FieldReference from = fieldOfOther(l.from(), fieldInfo);
                            FieldReference to = fieldOfOther(l.to(), fieldInfo);
                            // two objects of the type sharing the field's object: not shared with anything else
                            if ((from == null) == (to == null) || containsRep(l.from()) || containsRep(l.to())) continue;
                            FieldReference field = from != null ? from : to;
                            Variable inField = from != null ? l.from() : l.to();
                            Variable other = from != null ? l.to() : l.from();
                            LinkNature nature = from != null ? l.linkNature() : l.linkNature().reverse();
                            Variable otherPrimary = Util.primary(other);
                            if (otherPrimary instanceof FieldReference || otherPrimary instanceof This) {
                                // the same field of this object; or an object that was there already, given to the
                                // caller or in the type's own structure ('this.obverse.table ∋ this.node')
                                Variable root = scopeRoot(field);
                                if (otherPrimary instanceof FieldReference fr && fr.fieldInfo() == fieldInfo
                                    || root instanceof ParameterInfo || root instanceof This) continue;
                            }
                            Variable translated = new VariableTranslationMap(runtime).put(field, primary)
                                    .translateVariableRecursively(inField);
                            if (FieldLinkTrace.traced(fieldInfo)) FieldLinkTrace.passed(fieldInfo, caller, l);
                            // a part that cannot be named from 'this.f' counts as the whole
                            if (!Util.isPartOf(primary, translated)) {
                                builder.add(primary, LinkNatureImpl.IS_ASSIGNED_FROM, otherPrimary == null ? other : otherPrimary);
                            } else if (!builder.contains(translated, nature, other)) {
                                builder.add(translated, nature, other);
                            }
                        }
                    }
                }
            }
            return builder.build();
        }

        // 'x.f' in 'x.f', 'x.f.§m', 'x.f[i]': the field in an object other than a 'this', the enclosing 'A.this' of an
        // inner class included
        private static FieldReference fieldOfOther(Variable variable, FieldInfo fieldInfo) {
            Variable v = variable;
            while (true) {
                if (v instanceof FieldReference fr) {
                    if (fr.fieldInfo() == fieldInfo) {
                        return fr.scopeVariable() instanceof This ? null : fr;
                    }
                    v = fr.scopeVariable();
                } else if (v instanceof DependentVariable dv) {
                    v = dv.arrayVariable();
                } else {
                    return null;
                }
            }
        }

        private static boolean contains(Link link) {
            LinkNature nature = link.linkNature();
            return !Util.virtual(link.to())
                   && (LinkNatureImpl.OBJECT_GRAPH_CONTAINS.equals(nature) || LinkNatureImpl.CONTAINS_AS_FIELD.equals(nature)
                       || LinkNatureImpl.CONTAINS_AS_MEMBER.equals(nature)
                       || LinkNatureImpl.COULD_CONTAIN_AS_MEMBER.equals(nature));
        }

        // 'EMPTY → of.ref', and 'EMPTY ≺ of': part of the object whose field asks
        private static boolean throughOther(Link link, FieldInfo fieldInfo, Set<FieldInfo> fields) {
            if ((LinkNatureImpl.IS_FIELD_OF.equals(link.linkNature())
                 || LinkNatureImpl.IS_IN_OBJECT_GRAPH.equals(link.linkNature()))
                && link.to().parameterizedType().arrays() == 0
                && fields.stream().anyMatch(f -> f != fieldInfo && !f.isStatic()
                                                 && f.owner() == link.to().parameterizedType().typeInfo())) {
                return true;
            }
            return link.to().variableStreamDescend().anyMatch(v -> v instanceof FieldReference fr
                                                                   && fr.fieldInfo() != fieldInfo
                                                                   && fields.contains(fr.fieldInfo()));
        }

        private static Variable scopeRoot(FieldReference fieldReference) {
            Variable v = fieldReference;
            while (v instanceof FieldReference fr && fr.scopeVariable() != null) v = fr.scopeVariable();
            return v;
        }

        /*
         #288: how far the object of another field is shared, seen from a field holding it too: not at all when that
         field is private, never modified, and itself holds nothing shared ('new A(EMPTY)'). Fields handing their
         objects to each other ('inverse() { return new A(values, keys); }') are taken together: a field already being
         graded adds nothing. Null while undecided.
         */
        private Value.Independent sharedWithField(FieldInfo other, boolean cycleBreakingActive, Set<FieldInfo> visited) {
            if (visited.contains(other)) return INDEPENDENT;
            // the engine's own: a variable captured by a function ('Λrunner.task'); what it holds has links of its own
            if (other.access() == null) return INDEPENDENT;
            // (part of) an immutable object, 'RegularImmutableMap.EMPTY': nobody changes it
            Value.Immutable immutable = analysisHelper.typeImmutableNullIfUndecided(other.type());
            if (immutable == null) return null;
            if (immutable.isAtLeastImmutableHC()) return INDEPENDENT;
            if (!other.access().isPrivate()) return ValueImpl.IndependentImpl.DEPENDENT;
            Value.Bool unmodified = other.analysis().getOrNull(PropertyImpl.UNMODIFIED_FIELD, ValueImpl.BoolImpl.class);
            if (unmodified == null) return null;
            if (unmodified.isFalse()) return ValueImpl.IndependentImpl.DEPENDENT;
            Links links = other.analysis().getOrNull(LinksImpl.LINKS, LinksImpl.class);
            if (links == null) return null;
            boolean degraded = other.owner().primaryType().recursiveSubTypeStream()
                    .flatMap(TypeInfo::constructorAndMethodStream)
                    .anyMatch(mi -> isDegraded(mi) && notEmptyOrSyntheticAccessorAndReferringTo(mi, other));
            return computeIndependent(other, links, degraded, cycleBreakingActive, visited);
        }

        // from the side of the callers ('passed'), 'x.list ≤ this.map' says no more than that x is in the map: only an
        // element counts (fernflower's JADNameProvider.Holder.names)
        private static boolean isMemberOrPart(LinkNature nature, boolean passed) {
            return LinkNatureImpl.IS_ELEMENT_OF.equals(nature)
                   || !passed && (LinkNatureImpl.IS_FIELD_OF.equals(nature) || LinkNatureImpl.IS_IN_OBJECT_GRAPH.equals(nature));
        }

        /*
         The least independence over the links that expose the field. 'passed': the links are those of created objects
         (linksOfCreatedObjects). Null: wait.
         */
        private Value.Independent gradeLinks(FieldInfo fieldInfo, Links links, Value.Independent independentOfType,
                                             boolean cycleBreakingActive, boolean passed, Set<FieldInfo> visited) {
            TypeInfo owner = fieldInfo.owner();
            Value.Independent independent = INDEPENDENT;
            for (Link link : links) {
                // graded for another field (sharedWithField): 'EMPTY → of.ref' leads to the field that asks
                if (visited.size() > 1 && throughOther(link, fieldInfo, visited)) continue;
                // a real field of a parameter or return value counts as the variable itself: the field holding
                // 'holder.list' (this.element ← 0:holder.list) shares the caller's object as much as one holding
                // 'holder' (activemq's SchedulerBroker.systemUsage = brokerService.getSystemUsage())
                // a shared modification marker (this.items.§m ≡ get.§m) reaches the variable that holds it, past
                // the virtual field realFieldPathRoot stops at
                boolean sharesModification = LinkToField.sharesModification(link);
                Variable toPrimary = sharesModification ? Util.primary(link.to()) : realFieldPathRoot(link.to());
                /*
                 #159, the holder's view: the field's content linked to a parameter's or return value's content
                 ('this.list.§$s ⊆ 0:in.§$s', a copy constructor). The elements are hidden content of the list, but
                 to the type that wrote 'List<C> list' they are C objects, shared with the caller: graded by the type
                 arguments the holder wrote (holderContentIndependence). Before, such a link did not count, and a copy
                 of the caller's mutable elements left the field, and the type, independent.
                 */
                boolean contentLink = false;
                if (toPrimary == null && !link.linkNature().isDecoration()) {
                    Variable primaryTo = Util.primary(link.to());
                    if (primaryTo instanceof ParameterInfo || primaryTo instanceof ReturnVariable
                        || passed && primaryTo instanceof FieldReference) {
                        toPrimary = primaryTo;
                        contentLink = true;
                    }
                }
                // a parameter every caller hands over, kept only in this owned field (the ownership round's feed): the
                // field holds the caller's object, or a view of it, which the caller no longer holds. Its content
                // still counts below.
                if (ownershipFeed != null && toPrimary instanceof ParameterInfo handed
                    && ownershipFeed.handedOverInto(handed, fieldInfo)
                    && (sharesModification || link.from().equals(links.primary())
                                              && link.linkNature().isIdenticalToOrAssignedFromTo())) {
                    Value.Independent content = io.codelaser.maddi.modification.analyzer.ownership.OwnershipFeed
                            .contentIndependence(fieldInfo, analysisHelper);
                    if (content == null) {
                        if (!cycleBreakingActive || !CB_FIELD_PESSIMISM) return null; // wait
                        content = ValueImpl.IndependentImpl.DEPENDENT;
                    }
                    independent = independent.min(content);
                    continue;
                }
                boolean exposed;
                if (passed && toPrimary instanceof FieldReference fr) {
                    Value.Independent shared = sharedWithField(fr.fieldInfo(), cycleBreakingActive, visited);
                    if (shared == null) return null; // wait
                    exposed = !shared.isIndependent();
                } else if (passed) {
                    // a private caller's parameter is what its own callers pass: they are in the links too
                    exposed = toPrimary instanceof ParameterInfo pi
                              && (!pi.methodInfo().access().isPrivate() || escapesAsFunctionalInterface(pi.methodInfo()))
                              // 'new A(this)': whoever holds the creator can change it
                              || toPrimary instanceof This;
                } else {
                    exposed = toPrimary instanceof ParameterInfo pi
                    && (!pi.methodInfo().access().isPrivate() || escapesAsFunctionalInterface(pi.methodInfo()))
                    && owner.inHierarchyOf(pi.typeInfo())
                    || toPrimary instanceof ReturnVariable rv && !rv.methodInfo().access().isPrivate()
                       && owner.inHierarchyOf(rv.methodInfo().typeInfo());
                }
                if (exposed) {
                    Value.Independent toIndependent;
                    if (link.from().equals(links.primary())
                        && (link.linkNature().isIdenticalToOrAssignedFromTo()
                            // an element of a shared container, 'of.ref ∈ A.MAP.§$$s[-2]', is the shared object itself
                            || passed && LinkNatureImpl.IS_ELEMENT_OF.equals(link.linkNature()))) {
                        // direct link
                        toIndependent = independentOfType;//already computed
                    } else if (sharesModification) {
                        // this.items.§m ≡ get.§m: a view of the field (subList, unmodifiableList's backing) is
                        // modified with it, so it hands out the whole field, as the method side judges it
                        // (LinkToField.linkedType, CodeLaser/maddi-mod#60). Read as transported content, the §m
                        // marker's own type decided instead, and a getter returning items.subList(..) left the
                        // field, and the type, @Independent
                        toIndependent = independentOfType;
                    } else if (contentLink && WHOLE_FIELD_IN_CONTENT && link.from().equals(links.primary())
                               && isMemberOrPart(link.linkNature(), passed)) {
                        // 'all.add(this.list)', 'this.list ∈ 0:all.§ess': the list itself, not its elements (#329)
                        toIndependent = independentOfType;
                    } else if (contentLink) {
                        toIndependent = holderContentIndependence(fieldInfo.type(), 0);
                        if (toIndependent == null) {
                            if (!cycleBreakingActive || !CB_FIELD_PESSIMISM) return null; // wait
                            toIndependent = ValueImpl.IndependentImpl.DEPENDENT;
                        }
                    } else if (!link.linkNature().isDecoration()) {
                        // a part of the field is linked to a parameter or return value. The
                        // TRANSPORTED CONTENT decides dependence, not the container: a content-tier
                        // link over IMMUTABLE elements (defensive copy `this.coords[i] = c[i]` of an
                        // int[]) copies values — nothing is shared, no aliasing, no dependence.
                        // Adjudicated in immutability-transform-divergence.md: this imprecision
                        // capped Point at @FinalFields while its loop-desugared twin (whose bridge
                        // drops the spurious link) correctly reached @Immutable(hc=true).
                        // A slice (this.items.§kvs[-1], a map's keys) is typed as the array of its component
                        // (SliceFactory): what one link transports is the component. Read as the array, every
                        // link into a map's keys or values was mutable content, and a Map<String, Item> of
                        // immutable records made its field, and its type, @Dependent (2026-10-31)
                        ParameterizedType transported =
                                // 'x.table ≥ 0:key': the key is in there, whatever holds it
                                passed && contains(link) ? link.to().parameterizedType()
                                        : link.from() instanceof DependentVariable dv
                                        ? Util.isSlice(dv) && dv.parameterizedType().arrays() > 0
                                          ? dv.parameterizedType().copyWithOneFewerArrays()
                                          : dv.parameterizedType()
                                        : fieldInfo.type().arrays() > 0
                                        ? fieldInfo.type().copyWithOneFewerArrays()
                                        : sharesElementsWithArray(link)
                                        ? link.to().parameterizedType().copyWithOneFewerArrays()
                                        : link.to().parameterizedType();
                        Value.Immutable transportedImm = analysisHelper.typeImmutable(transported);
                        if (transportedImm != null && transportedImm.isImmutable()) {
                            toIndependent = null; // immutable content transmits no dependence
                        } else if (transportedImm != null) {
                            // known non-immutable transported content: grade by what is
                            // TRANSPORTED, not by the carrier — a mutable element aliased
                            // through an @ImmutableHC-typed carrier still creates dependence
                            // (the #43 bridge shape: StringBuilder[] elements via a LoopData).
                            toIndependent = analysisHelper.typeIndependentFromImmutableOrNull(transported);
                        } else {
                            toIndependent = analysisHelper.typeIndependentFromImmutableOrNull(link.to().parameterizedType());
                        }
                        /*
                         A null here is an undecided type, not immutable content: typeImmutable reads an undecided
                         type as @Mutable, typeIndependentFromImmutableOrNull gives null for it. Skipping the link
                         wrote an optimistic @Independent, which is never recomputed: fernflower's ConstantPool.pool,
                         linked to getLinkConstant, was @Independent when the field came before LinkConstant's
                         immutability, @Dependent when after (CodeLaser/maddi-mod#103, a shuffled submission order).
                         */
                        if (toIndependent == null && WAIT_TRANSPORTED
                            && !(transportedImm != null && transportedImm.isImmutable())) {
                            if (!cycleBreakingActive || !CB_FIELD_PESSIMISM) return null; // wait
                            toIndependent = ValueImpl.IndependentImpl.DEPENDENT;
                        }
                    } else {
                        toIndependent = null;
                    }
                    if (passed && toIndependent != null && !toIndependent.isIndependent()
                        && FieldLinkTrace.traced(fieldInfo)) {
                        FieldLinkTrace.exposedBy(fieldInfo, link, toIndependent);
                    }
                    if (toIndependent != null) {
                        independent = independent.min(toIndependent);
                    }
                }
            }
            return independent;
        }

        /*
         'this.unmappedLines.§es ~ 0:tracer.lineNumberTable.myLineInfo': the field's content shares elements with a real
         array (Graph.invalidEdge admits '~' between an array and a hidden content, #188). What it transports is the
         array's elements, ints here, not the int[] itself: read as the array, fernflower's
         BytecodeSourceMapper.unmappedLines, a private Set<Integer>, became @Dependent. Gate NOARRAYSHAREFIELD.
         */
        private static boolean sharesElementsWithArray(Link link) {
            return !NO_ARRAY_SHARE_FIELD && link.linkNature().equals(LinkNatureImpl.SHARES_ELEMENTS)
                   && !Util.virtual(link.to()) && link.to().parameterizedType().arrays() > 0;
        }

        private static final boolean NO_ARRAY_SHARE_FIELD = Gate.isSet("NOARRAYSHAREFIELD");

        private static final int MAX_CONTENT_DEPTH = 4;

        /*
         #159: what the content of a field of declared type 'type' shares, to the type that declared it: the
         component of an array, the type arguments of a generic type. A type parameter or Object is hidden content of
         the holder as well (@Independent(hc=true)); an immutable-HC argument shares its own arguments in turn. A type
         without arguments names nothing the holder wrote: its content is its own hidden content, and the link counts
         as before #159, not at all (langchain4j's 'Method isVirtualMethod', fernflower's 'LimitContainer
         limitsContainer'). Null while an argument's immutability is undecided.
         */
        private Value.Independent holderContentIndependence(ParameterizedType type, int depth) {
            List<ParameterizedType> contents = type.arrays() > 0 ? List.of(type.copyWithOneFewerArrays())
                    : type.parameters();
            if (contents.isEmpty()) return INDEPENDENT;
            Value.Independent result = INDEPENDENT;
            for (ParameterizedType content : contents) {
                if (content.isTypeParameter() || content.bestTypeInfo() == null
                    || content.arrays() == 0 && AnalysisHelper.isPlainObjectBestType(content)) {
                    result = result.min(ValueImpl.IndependentImpl.INDEPENDENT_HC);
                    continue;
                }
                Value.Immutable immutable = analysisHelper.typeImmutableNullIfUndecided(content);
                if (immutable == null) return null;
                if (immutable.isImmutable()) continue;
                if (!immutable.isAtLeastImmutableHC() || content.arrays() > 0) {
                    return ValueImpl.IndependentImpl.DEPENDENT;
                }
                Value.Independent inner = depth >= MAX_CONTENT_DEPTH || content.parameters().isEmpty()
                        ? ValueImpl.IndependentImpl.INDEPENDENT_HC
                        : holderContentIndependence(content, depth + 1);
                if (inner == null) return null;
                result = result.min(inner.isIndependent() ? ValueImpl.IndependentImpl.INDEPENDENT_HC : inner);
            }
            return result;
        }

        /*
         The variable a chain of REAL fields hangs from ('0:holder.list.x' -> '0:holder'), or null when the chain
         passes a virtual field ('0:input.§$s', the content of a copied collection: the transported-content rules of
         computeIndependent judge those) or an array element.
         */
        private static Variable realFieldPathRoot(Variable variable) {
            Variable current = variable;
            while (current instanceof FieldReference fr && fr.scopeVariable() != null
                   && !(fr.scopeVariable() instanceof This)) {
                if (Util.virtual(fr.fieldInfo())) return null;
                current = fr.scopeVariable();
            }
            return current instanceof DependentVariable ? null : current;
        }

        /**
         * Task #43, the consumer hop (route A implemented at the consumer): a PRIVATE method's
         * parameter is an exposure surface when the method escapes as a functional-interface
         * capture ({@code this::body} stored in a carrier and applied by machinery whose
         * arguments the analyzer cannot trace back to this parameter). Over-approximation in the
         * conservative direction for independence; a stored-and-never-applied capture is the
         * accepted imprecision. Lambdas that merely CALL the private method are covered by the
         * normal call-site links, not by this check.
         */
        private boolean escapesAsFunctionalInterface(MethodInfo privateMethod) {
            return fiEscapeCache.computeIfAbsent(privateMethod, pm ->
                    pm.typeInfo().primaryType().recursiveSubTypeStream()
                            .flatMap(TypeInfo::constructorAndMethodStream)
                            .anyMatch(mi -> {
                                if (mi.methodBody().isEmpty()) return false;
                                AtomicBoolean found = new AtomicBoolean();
                                mi.methodBody().visit(e -> {
                                    if (e instanceof MethodReference mr && mr.methodInfo() == pm) {
                                        found.set(true);
                                    }
                                    return !found.get();
                                });
                                return found.get();
                            }));
        }
    }

    // as below
    private final ConcurrentHashMap<FieldInfo, List<MethodInfo>> privateCallers = new ConcurrentHashMap<>();

    // CST is stable for the analyzer run; safe to cache across iterations and fields
    private final ConcurrentHashMap<MethodInfo, Boolean> fiEscapeCache =
            new ConcurrentHashMap<>();
}
