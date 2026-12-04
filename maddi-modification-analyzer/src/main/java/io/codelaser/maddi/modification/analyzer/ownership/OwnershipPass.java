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

package io.codelaser.maddi.modification.analyzer.ownership;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.codelaser.maddi.cst.api.analysis.Message;
import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.element.Element;
import io.codelaser.maddi.cst.api.expression.Assignment;
import io.codelaser.maddi.cst.api.expression.Cast;
import io.codelaser.maddi.cst.api.expression.ConstructorCall;
import io.codelaser.maddi.cst.api.expression.EmptyExpression;
import io.codelaser.maddi.cst.api.expression.EnclosedExpression;
import io.codelaser.maddi.cst.api.expression.Expression;
import io.codelaser.maddi.cst.api.expression.ExpressionWrapper;
import io.codelaser.maddi.cst.api.expression.InlineConditional;
import io.codelaser.maddi.cst.api.expression.Lambda;
import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.expression.NullConstant;
import io.codelaser.maddi.cst.api.expression.VariableExpression;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.statement.Block;
import io.codelaser.maddi.cst.api.statement.LocalVariableCreation;
import io.codelaser.maddi.cst.api.statement.ReturnStatement;
import io.codelaser.maddi.cst.api.statement.Statement;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.LocalVariable;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.cst.impl.analysis.MessageImpl;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.common.util.CulpritKind;
import io.codelaser.maddi.modification.common.util.Culprits;
import io.codelaser.maddi.modification.link.impl.LinkNatureImpl;
import io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl;
import io.codelaser.maddi.modification.prepwork.variable.Link;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;
import io.codelaser.maddi.modification.prepwork.variable.ObjectCreationVariable;
import io.codelaser.maddi.modification.prepwork.variable.ReturnVariable;

/**
 * The ownership pass (docs/roadmap/ownership.md): one-shot, after the analysis has converged, over the link
 * summaries it left and the method bodies. It adds properties and never changes one the iteration wrote; nothing in
 * the iteration reads what it writes.
 *
 * <h2>{@code FRESH_METHOD}</h2>
 * A method is fresh when every object it returns was created during the call, or is {@code null}, and nothing
 * outside the call holds it afterwards. Every part of that needs <b>positive</b> evidence; the absence of links is
 * never evidence. A library call without a summary has no links at all: {@code Collections.emptyList()} returns a
 * singleton, {@code List.copyOf(l)} may return its argument.
 * <ol>
 *   <li><b>Created, on every path.</b> Every returned expression, read from the body, is a construction, {@code null},
 *   a call to a fresh method, or a local declared in the body and assigned only such values; through casts,
 *   parentheses and both branches of a conditional. Read per path because the link summary cannot tell paths
 *   apart: in {@code b ? new ArrayList<>() : Collections.emptyList()} the creation marker of one branch says
 *   nothing about the other, which has no link.</li>
 *   <li><b>Held nowhere else.</b> Every link from the return variable itself (not from a field of it:
 *   {@code copy.§$s ⊆ 0:l.§$s} says what the new object holds) is an assignment from, or identity with, a creation
 *   marker {@code oc:N} or the {@code null} marker {@code $_ce}. A link to a field, a parameter or a static, or from
 *   the result into one ({@code ret → this.stored}, {@code ret ∈ 0:sink.§$s}), means the object is, or is also,
 *   held elsewhere.</li>
 *   <li><b>Dispatch.</b> A call through a method may run an override, so a method is fresh only when all its
 *   implementations ({@code IMPLEMENTATIONS}, source overrides included since CodeLaser/maddi-mod#84) are; the
 *   fresh callees of rule 1 are fresh on the same terms.</li>
 *   <li><b>Summaries that are not the body that runs.</b> The links of rule 2 come from the callees' summaries, and
 *   a summary is the declared callee's. A local handed to a source abstract method, a library abstract method with
 *   source implementations, or a concrete method that sources override, may be kept by the body that runs: such a
 *   call, with a local as receiver or argument, refuses the method. (An abstract method's summary relates the
 *   argument's contents to the receiver, {@code 0:l.§m ≡ this.§m}, never the argument itself, even when the fold
 *   over its implementations knows it is {@code @Dependent}.) Stage 2's borrowed parameters can relax this.</li>
 *   <li>A degraded method (its summary is the shallow one) is not fresh.</li>
 * </ol>
 * A method of the analysed sources is decided by these rules; a {@code @Fresh} contract decides a bodiless method
 * (a library method through its hints, a source abstract method through its annotation). Rules 1 and 3 are decided
 * as a greatest fixpoint: every candidate starts fresh, and one whose dependency is not fresh is removed until
 * nothing changes. Recursion keeps its freshness, which is sound because every member's results are, path by path,
 * constructions, nulls or results of members.
 * <p>
 * Rule 2 needs the links of {@code trackObjectCreations} (the creation markers); the configuration turns it on.
 */
public final class OwnershipPass {
    private static final Logger LOGGER = LoggerFactory.getLogger(OwnershipPass.class);
    private static final String FRESH_ANNOTATION = "io.codelaser.maddi.annotation.Fresh";

    /** Stage 3's verdict on a field: OWNED_FIELD, SHARED_IMMUTABLE_FIELD, or neither. */
    public enum Owned {OWNED, SHARED_IMMUTABLE, NOT_OWNED}

    /**
     * A reason a verdict is negative: which rule ({@link CulpritKind}, stable), the sentence for a person (its wording
     * may change), and the elements it names, in the order the kind documents (CodeLaser/maddi-mod#202).
     */
    public record Reason(CulpritKind kind, String text, List<Info> elements) {
        public Reason {
            Objects.requireNonNull(kind);
            Objects.requireNonNull(text);
            elements = elements == null ? List.of() : elements.stream().filter(Objects::nonNull).toList();
        }

        public Reason(CulpritKind kind, String text, Info... elements) {
            this(kind, text, java.util.Arrays.asList(elements));
        }

        @Override
        public String toString() {
            return text;
        }
    }

    /**
     * The verdicts, and for one that is negative, the first reason found (the census's worklist). For a field, the
     * reason is also in {@code notOwnedWhy}, with its kind and the elements it names; {@code notOwnedReason} is its
     * text. {@code notOwnedAll} has every reason of such a field, the first one first, when the pass was asked for
     * them ({@link #OwnershipPass(boolean, boolean)}); it is empty otherwise.
     */
    public record Report(Map<MethodInfo, Boolean> fresh, Map<MethodInfo, String> notFreshReason,
                         Map<ParameterInfo, Boolean> borrowed, Map<ParameterInfo, String> notBorrowedReason,
                         Map<FieldInfo, Owned> owned, Map<FieldInfo, String> notOwnedReason,
                         Map<MethodInfo, Boolean> finalizer, Map<MethodInfo, String> notFinalizerReason,
                         List<Message> finalizerViolations, List<String[]> finalizerViolationRows,
                         Map<FieldInfo, Boolean> ownedElements, Map<FieldInfo, String> notOwnedElementsReason,
                         Map<ParameterInfo, FieldInfo> handedOver, Map<FieldInfo, Reason> notOwnedWhy,
                         Map<FieldInfo, List<Reason>> notOwnedAll) {
    }

    private final boolean closedWorld;
    private final boolean allReasons;

    public OwnershipPass() {
        this(false);
    }

    /** @param closedWorld stage 5: every public callee's call sites are in the analysed sources */
    public OwnershipPass(boolean closedWorld) {
        this(closedWorld, false);
    }

    /**
     * @param closedWorld stage 5: every public callee's call sites are in the analysed sources
     * @param allReasons  also every reason a field is not owned, not only the first: {@link Report#notOwnedAll()}
     *                    (CodeLaser/maddi-mod#203). The verdicts do not change; the search for reasons takes longer
     */
    public OwnershipPass(boolean closedWorld, boolean allReasons) {
        this.closedWorld = closedWorld;
        this.allReasons = allReasons;
    }

    public Report go(List<Info> analysisOrder) {
        Set<MethodInfo> methods = methods(analysisOrder);
        Set<MethodInfo> all = allMethodsAndConstructors(analysisOrder);
        ThisEscape thisEscape = new ThisEscape(all);
        BorrowedParameters borrowedParameters = new BorrowedParameters(all, thisEscape);
        Map<MethodInfo, String> reason = new LinkedHashMap<>();
        Map<MethodInfo, Set<MethodInfo>> dependencies = new LinkedHashMap<>();
        Set<MethodInfo> fresh = new LinkedHashSet<>();
        for (MethodInfo methodInfo : methods) {
            Set<MethodInfo> deps = new LinkedHashSet<>();
            String r = candidate(methodInfo, methods, deps, thisEscape, borrowedParameters);
            if (r == null) {
                fresh.add(methodInfo);
                dependencies.put(methodInfo, deps);
            } else {
                reason.put(methodInfo, r);
            }
        }
        boolean changed = true;
        while (changed) {
            changed = false;
            for (MethodInfo methodInfo : List.copyOf(fresh)) {
                for (MethodInfo dependency : dependencies.get(methodInfo)) {
                    if (!fresh.contains(dependency)) {
                        fresh.remove(methodInfo);
                        reason.put(methodInfo, (implementations(methodInfo).contains(dependency) ? "implementation "
                                : "callee ") + dependency.fullyQualifiedName() + " is not fresh");
                        changed = true;
                        break;
                    }
                }
            }
        }
        Map<MethodInfo, Boolean> verdicts = new LinkedHashMap<>();
        for (MethodInfo methodInfo : methods) verdicts.put(methodInfo, fresh.contains(methodInfo));
        Lending lending = new Lending(all, thisEscape, borrowedParameters, closedWorld);
        Finalizers finalizers = new Finalizers(all, methods, fresh, thisEscape, closedWorld);
        Transfers transfers = new Transfers(all, methods, fresh, thisEscape, closedWorld, finalizers::isFinalizer);
        OwnedFields ownedFields = new OwnedFields(analysisOrder, methods, fresh, thisEscape, borrowedParameters,
                transfers, closedWorld ? all : null, lending, allReasons);
        // a move out of a finalizer needs the moved field owned, and that field is owned because it moves; a computed
        // finalizer needs a moved field owned (stage 6): greatest fixpoint
        while (true) {
            OwnedFields current = ownedFields;
            Predicate<FieldInfo> owned = f -> current.verdicts().get(f) == Owned.OWNED;
            boolean dropped = finalizers.retain(owned, transfers);
            dropped |= transfers.retainMoves(owned);
            if (!dropped) break;
            ownedFields = new OwnedFields(analysisOrder, methods, fresh, thisEscape, borrowedParameters, transfers,
                    closedWorld ? all : null, lending, allReasons);
        }
        finalizers.check();
        OwnedElements ownedElements = new OwnedElements(ownedFields.verdicts(), thisEscape, borrowedParameters,
                transfers, lending);
        long nBorrowed = borrowedParameters.verdicts().values().stream().filter(b -> b).count();
        Map<Owned, Long> byOwned = new java.util.EnumMap<>(Owned.class);
        ownedFields.verdicts().values().forEach(o -> byOwned.merge(o, 1L, Long::sum));
        LOGGER.info("Ownership pass: {} method(s) with a reference result, {} fresh; {} parameter(s), {} borrowed; "
                    + "{} field(s): {}; {} method(s) lend their result; elements owned in {} of {} collection field(s); "
                    + "{} finalizer(s) computed of {} candidate(s), {} finalizer violation(s)",
                methods.size(), fresh.size(), borrowedParameters.verdicts().size(), nBorrowed,
                ownedFields.verdicts().size(), byOwned, lending.lent().size(),
                ownedElements.verdicts().values().stream().filter(b -> b).count(), ownedElements.verdicts().size(),
                finalizers.computed().size(), finalizers.verdicts().size(),
                finalizers.violations().size());
        return new Report(verdicts, reason, borrowedParameters.verdicts(), borrowedParameters.reasons(),
                ownedFields.verdicts(), texts(ownedFields.reasons()), finalizers.verdicts(), finalizers.reasons(),
                finalizers.violations(), finalizers.violationRows(), ownedElements.verdicts(), ownedElements.reasons(),
                ownedFields.handedOver(transfers, borrowedParameters), ownedFields.reasons(), ownedFields.allReasons());
    }

    private static <K> Map<K, String> texts(Map<K, Reason> reasons) {
        Map<K, String> map = new LinkedHashMap<>();
        reasons.forEach((k, r) -> map.put(k, r.text()));
        return map;
    }

    /**
     * The census (docs/roadmap/ownership.md stage 4): one line per verdict, {@code kind, element, verdict, reason};
     * the reason is the first rule that failed, the worklist of a negative verdict.
     */
    public static void writeTsv(Report report, java.nio.file.Path path) {
        try (java.io.PrintWriter pw = new java.io.PrintWriter(java.nio.file.Files.newBufferedWriter(path))) {
            pw.println("kind\telement\tverdict\treason");
            report.fresh().forEach((m, b) -> pw.println("fresh\t" + m.fullyQualifiedName() + "\t" + b + "\t"
                                                        + report.notFreshReason().getOrDefault(m, "")));
            report.borrowed().forEach((p, b) -> pw.println("borrowed\t" + p.methodInfo().fullyQualifiedName() + ":"
                                                           + p.index() + ":" + p.name() + "\t" + b + "\t"
                                                           + report.notBorrowedReason().getOrDefault(p, "")));
            report.owned().forEach((f, o) -> pw.println("owned\t" + f.fullyQualifiedName() + "\t" + o + "\t"
                                                        + report.notOwnedReason().getOrDefault(f, "")));
            report.ownedElements().forEach((f, b) -> pw.println("ownedElements\t" + f.fullyQualifiedName() + "\t" + b
                                                                + "\t" + report.notOwnedElementsReason().getOrDefault(f, "")));
            report.finalizer().forEach((m, b) -> pw.println("finalizer\t" + m.fullyQualifiedName() + "\t" + b + "\t"
                                                            + report.notFinalizerReason().getOrDefault(m, "")));
            // the caller as the element, the contracted finalizer as the verdict column
            report.finalizerViolationRows().forEach(r -> pw.println("finalizerViolation\t" + r[0] + "\t" + r[1]
                                                                    + "\t" + r[2]));
        } catch (java.io.IOException e) {
            LOGGER.error("Ownership census: cannot write {}", path, e);
        }
    }

    public static void write(Report report) {
        report.fresh().forEach((methodInfo, fresh) -> {
            // a contract was written by the shallow analyzer and is not second-guessed
            if (!isContracted(methodInfo)) {
                methodInfo.analysis().setAllowControlledOverwrite(PropertyImpl.FRESH_METHOD,
                        ValueImpl.BoolImpl.from(fresh));
            }
        });
        report.owned().forEach((fi, owned) -> {
            fi.analysis().setAllowControlledOverwrite(PropertyImpl.OWNED_FIELD,
                    ValueImpl.BoolImpl.from(owned == Owned.OWNED));
            fi.analysis().setAllowControlledOverwrite(PropertyImpl.SHARED_IMMUTABLE_FIELD,
                    ValueImpl.BoolImpl.from(owned == Owned.SHARED_IMMUTABLE));
        });
        // a computed finalizer (stage 6); a contract is not touched, and a method that is not one gets no value, as
        // FINALIZER_METHOD has always been absent-means-false
        report.finalizer().forEach((methodInfo, finalizer) -> {
            if (finalizer && !methodInfo.isFinalizer()) {
                methodInfo.analysis().setAllowControlledOverwrite(PropertyImpl.FINALIZER_METHOD, ValueImpl.BoolImpl.TRUE);
            }
        });
        report.ownedElements().forEach((fi, owned) -> fi.analysis().setAllowControlledOverwrite(
                PropertyImpl.OWNED_ELEMENTS_FIELD, ValueImpl.BoolImpl.from(owned)));
        report.borrowed().forEach((pi, borrowed) -> {
            if (!BorrowedParameters.isContracted(pi)) {
                pi.analysis().setAllowControlledOverwrite(PropertyImpl.BORROWED_PARAMETER,
                        ValueImpl.BoolImpl.from(borrowed));
            }
        });
    }

    private static final String BORROWED_ANNOTATION = "io.codelaser.maddi.annotation.Borrowed";
    private static final String OWNED_ANNOTATION = "io.codelaser.maddi.annotation.Owned";

    /**
     * The guard on hand-written ownership annotations: a {@code @Fresh}, {@code @Borrowed} or {@code @Owned} (with
     * {@code elements = true}) the user wrote on an element the pass computes, whose computed verdict is negative, is
     * a contract violation, with the pass's reason as its cause. A contract on a bodiless element decides it and is
     * not checked; an element the pass has no verdict for (a void method, a primitive parameter) is not either.
     */
    public static List<Message> contractViolations(Report report) {
        List<Message> messages = new ArrayList<>();
        report.fresh().forEach((m, fresh) -> {
            if (!fresh && !isContracted(m) && claims(m, FRESH_ANNOTATION, null)) {
                messages.add(violation(m, "method " + m.fullyQualifiedName() + " is not @Fresh",
                        report.notFreshReason().get(m)));
            }
        });
        report.borrowed().forEach((p, borrowed) -> {
            if (!borrowed && !BorrowedParameters.isContracted(p) && claims(p, BORROWED_ANNOTATION, null)) {
                messages.add(violation(p, "parameter '" + p.name() + "' of " + p.methodInfo().fullyQualifiedName()
                                          + " is not @Borrowed", report.notBorrowedReason().get(p)));
            }
        });
        report.owned().forEach((f, owned) -> {
            if (owned != Owned.OWNED && claims(f, OWNED_ANNOTATION, null)) {
                messages.add(violation(f, "field " + f.fullyQualifiedName() + " is not @Owned",
                        report.notOwnedReason().get(f)));
            } else if (owned == Owned.OWNED && Boolean.FALSE.equals(report.ownedElements().get(f))
                       && claims(f, OWNED_ANNOTATION, "elements")) {
                messages.add(violation(f, "field " + f.fullyQualifiedName() + " is @Owned, but its elements are not",
                        report.notOwnedElementsReason().get(f)));
            }
        });
        return messages;
    }

    // the annotation is written on the element, not as absent; with 'parameter', that boolean parameter is true too
    private static boolean claims(Info info, String annotation, String parameter) {
        return info.annotations().stream()
                .filter(ae -> annotation.equals(ae.typeInfo().fullyQualifiedName()))
                .anyMatch(ae -> !ae.extractBoolean("absent") && (parameter == null || ae.extractBoolean(parameter)));
    }

    private static Message violation(Info info, String what, String reason) {
        String text = what + ", violating its contract" + (reason == null || reason.isBlank() ? "" : ": " + reason);
        return MessageImpl.error(info, CONTRACT_VIOLATION, text,
                MessageImpl.cause(info, "the hand-written ownership annotation on " + info.simpleName()));
    }

    /** As {@code GuardAnalyzerImpl.CONTRACT_VIOLATION}, which this package does not depend on. */
    static final String CONTRACT_VIOLATION = "contract-violation";

    /**
     * Why a verdict is negative, for the IDE's "not @Fresh: ..." (OWNERSHIP_CULPRIT): one step at the element, the
     * report's reason. A positive verdict clears what an earlier run of the same analysis wrote. Only when a run asks
     * for culprits ({@link Culprits#ENABLED}).
     */
    public static void writeCulprits(Report report) {
        report.fresh().forEach((m, fresh) -> culprit(m, fresh ? null : report.notFreshReason().get(m)));
        report.borrowed().forEach((p, borrowed) -> culprit(p, borrowed ? null : report.notBorrowedReason().get(p)));
        report.owned().forEach((f, owned) -> {
            Reason why = owned != Owned.NOT_OWNED ? null : report.notOwnedWhy().get(f);
            set(f, why == null ? ValueImpl.CulpritImpl.EMPTY : new ValueImpl.CulpritImpl(List.of(
                    Culprits.step(f, f, why.text(), why.kind(), why.elements().toArray(Info[]::new)))));
        });
    }

    private static void culprit(Info info, String reason) {
        set(info, reason == null || reason.isBlank() ? ValueImpl.CulpritImpl.EMPTY
                : new ValueImpl.CulpritImpl(List.of(Culprits.step(info, info, reason))));
    }

    private static void set(Info info, Value.Culprit value) {
        if (info.analysis().haveAnalyzedValueFor(PropertyImpl.OWNERSHIP_CULPRIT)) {
            info.analysis().overwrite(PropertyImpl.OWNERSHIP_CULPRIT, value);
        } else if (!value.isDefault()) {
            info.analysis().set(PropertyImpl.OWNERSHIP_CULPRIT, value);
        }
    }

    // the methods the property is about: a result that is an object
    private static Set<MethodInfo> methods(List<Info> analysisOrder) {
        Set<MethodInfo> methods = new LinkedHashSet<>();
        for (Info info : analysisOrder) {
            if (info instanceof MethodInfo methodInfo) {
                if (applies(methodInfo)) methods.add(methodInfo);
            } else if (info instanceof TypeInfo typeInfo) {
                // an order may list types only (tests); their methods are what the property is about
                typeInfo.methodStream().filter(OwnershipPass::applies).forEach(methods::add);
            }
        }
        return methods;
    }

    private static Set<MethodInfo> allMethodsAndConstructors(List<Info> analysisOrder) {
        Set<MethodInfo> set = new LinkedHashSet<>();
        for (Info info : analysisOrder) {
            if (info instanceof MethodInfo methodInfo) set.add(methodInfo);
            else if (info instanceof TypeInfo typeInfo) typeInfo.constructorAndMethodStream().forEach(set::add);
        }
        return set;
    }

    private static boolean applies(MethodInfo methodInfo) {
        return !methodInfo.isConstructor() && !methodInfo.isVoid()
               && !methodInfo.returnType().isPrimitiveExcludingVoid();
    }

    // a contract decides a bodiless method; in the analysed sources, that is an abstract one
    private static boolean isContracted(MethodInfo methodInfo) {
        return methodInfo.isAbstract() && methodInfo.annotations().stream()
                .anyMatch(ae -> FRESH_ANNOTATION.equals(ae.typeInfo().fullyQualifiedName()));
    }

    /*
     Null when the method is a candidate; then its dependencies are in 'deps'.
     */
    private static String candidate(MethodInfo methodInfo, Set<MethodInfo> analysed, Set<MethodInfo> deps,
                                    ThisEscape thisEscape, BorrowedParameters borrowedParameters) {
        if (isContracted(methodInfo)) {
            return methodInfo.analysis().getOrDefault(PropertyImpl.FRESH_METHOD, ValueImpl.BoolImpl.FALSE).isTrue()
                    ? null : "contract";
        }
        if (methodInfo.analysis().getOrDefault(PropertyImpl.DEGRADED_ANALYSIS_METHOD, ValueImpl.BoolImpl.FALSE)
                .isTrue()) {
            return "degraded";
        }
        deps.addAll(implementations(methodInfo)); // rule 3
        if (methodInfo.isAbstract()) {
            return deps.isEmpty() ? "abstract, no implementation" : null;
        }
        // rule 1
        String created = createdOnEveryPath(methodInfo, analysed, deps, thisEscape);
        if (created != null) return created;
        // rule 2
        MethodLinkedVariables mlv = methodInfo.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                MethodLinkedVariablesImpl.class);
        if (mlv == null) return "no summary";
        for (Link link : mlv.ofReturnValue()) {
            if (link.linkNature().isDecoration() || !(link.from() instanceof ReturnVariable)) continue;
            boolean assignedFrom = link.linkNature() == LinkNatureImpl.IS_ASSIGNED_FROM
                                   || link.linkNature().isIdenticalTo();
            if (!assignedFrom || !(link.to() instanceof ObjectCreationVariable || isNullConstant(link.to()))) {
                return "result " + link.linkNature() + " " + link.to();
            }
        }
        // rule 4
        return localHandedToBodyThatMayKeepIt(methodInfo, thisEscape, borrowedParameters);
    }

    // ---- rule 1

    private static String createdOnEveryPath(MethodInfo methodInfo, Set<MethodInfo> analysed, Set<MethodInfo> deps,
                                             ThisEscape thisEscape) {
        if (methodInfo.methodBody() == null) return "no body";
        List<Expression> returned = new ArrayList<>();
        methodInfo.methodBody().visit((Element e) -> {
            if (e instanceof Lambda) return false; // its returns are its own
            if (e instanceof ReturnStatement rs && rs.expression() != null) returned.add(rs.expression());
            return true;
        });
        if (returned.isEmpty()) return "no return"; // throws on every path: nothing to say
        Body body = Body.of(methodInfo, analysed, deps, thisEscape);
        for (Expression expression : returned) {
            String r = body.created(expression);
            if (r != null) return r;
        }
        return null;
    }

    /*
     Rule 1's evidence for one expression of one body: null when it is created (or null) on every path, else why not.
     The analysed callees it rests on go to 'deps'. Also used for the values assigned to a field (stage 3).
     */
    record Body(Set<LocalVariable> plainLocals, List<Assignment> assignments, Set<MethodInfo> analysed,
                Set<MethodInfo> deps, ThisEscape thisEscape, Set<LocalVariable> visiting) {

        static Body of(MethodInfo methodInfo, Set<MethodInfo> analysed, Set<MethodInfo> deps, ThisEscape thisEscape) {
            Set<LocalVariable> plainLocals = new HashSet<>();
            List<Assignment> assignments = new ArrayList<>();
            if (methodInfo.methodBody() != null) {
                methodInfo.methodBody().visit((Element e) -> {
                    if (e instanceof Lambda) return false; // its locals are its own
                    if (e instanceof Block block) {
                        // a local declared by a statement of a block; not a for-each, catch or resource variable,
                        // whose value is assigned by the statement that declares it
                        for (Statement s : block.statements()) {
                            if (s instanceof LocalVariableCreation lvc) lvc.localVariableStream().forEach(plainLocals::add);
                        }
                    }
                    if (e instanceof Assignment a) assignments.add(a);
                    return true;
                });
            }
            return new Body(plainLocals, assignments, analysed, deps, thisEscape, new HashSet<>());
        }

        String created(Expression expression) {
            Expression e = unwrap(expression);
            if (e instanceof NullConstant) return null;
            if (e instanceof ConstructorCall cc) {
                // a constructor that leaves 'this' held elsewhere (a captured lambda registered on a bus): no link
                // says so when the capture is indirect
                if (cc.callsConstructorOfCreatedType() && thisEscape.mayLeak(cc.constructor())) {
                    return "constructor " + cc.constructor().fullyQualifiedName() + " may leak this: "
                           + thisEscape.why(cc.constructor());
                }
                return null;
            }
            if (e instanceof InlineConditional ic) {
                String r = created(ic.ifTrue());
                return r != null ? r : created(ic.ifFalse());
            }
            if (e instanceof MethodCall mc) {
                MethodInfo callee = mc.methodInfo();
                if (callee == null) return "returns an unresolved call";
                // a fluent call returns its receiver: 'new B().add(x)' is the new B (stage 6's chains), unless the
                // call may leave 'this' held elsewhere, or dispatch to an override that is not fluent
                if (callee.isFluent() && !callee.isStatic() && mc.object() != null) {
                    if (thisEscape.mayLeak(callee)) {
                        return "fluent " + callee.fullyQualifiedName() + " may leak this: " + thisEscape.why(callee);
                    }
                    if (mayDispatchElsewhere(callee)) return "fluent " + callee.fullyQualifiedName() + " may dispatch";
                    return created(mc.object());
                }
                // 'ensureNotNull(x, "x")', 'Objects.requireNonNull(x)': the argument itself
                int through = passThrough(callee);
                if (through >= 0 && through < mc.parameterExpressions().size()) {
                    return created(mc.parameterExpressions().get(through));
                }
                if (analysed.contains(callee)) {
                    deps.add(callee);
                    return null;
                }
                // outside the analysed sources: a contract (the hints), or a value from an earlier run
                return freshOutsideSources(callee)
                        ? null : "returns " + callee.fullyQualifiedName() + ", not known to be fresh";
            }
            if (e instanceof VariableExpression ve && ve.variable() instanceof LocalVariable lv) {
                if (!plainLocals.contains(lv)) return "returns " + lv.simpleName() + ", assigned where it is declared";
                if (!visiting.add(lv)) return null; // a cycle of local assignments: its other values decide
                Expression init = lv.assignmentExpression();
                if (init != null && !(init instanceof EmptyExpression)) {
                    String r = created(init);
                    if (r != null) return r;
                }
                for (Assignment a : assignments) {
                    if (a.target().variable().equals(lv)) {
                        String r = created(a.value());
                        if (r != null) return r;
                    }
                }
                return null;
            }
            return "returns " + e.getClass().getSimpleName().replace("Impl", "") + " " + e;
        }

        /*
         A contract binds every override: List.toArray() is fresh because Collection.toArray() is. An explicit
         @Fresh(absent = true) on the callee itself wins.
         */
        private static boolean freshOutsideSources(MethodInfo callee) {
            if (callee.analysis().haveAnalyzedValueFor(PropertyImpl.FRESH_METHOD)) {
                return callee.analysis().getOrDefault(PropertyImpl.FRESH_METHOD, ValueImpl.BoolImpl.FALSE).isTrue();
            }
            return callee.overrides().stream().anyMatch(o ->
                    o.analysis().getOrDefault(PropertyImpl.FRESH_METHOD, ValueImpl.BoolImpl.FALSE).isTrue());
        }

        private static Expression unwrap(Expression expression) {
            Expression e = expression;
            while (true) {
                if (e instanceof Cast c) e = c.expression();
                else if (e instanceof EnclosedExpression ee) e = ee.inner();
                else if (e instanceof ExpressionWrapper w) e = w.expression();
                else if (e instanceof Assignment a) e = a.value();
                else return e;
            }
        }
    }

    /**
     * The index of the parameter that the method returns as it is, and keeps nowhere: the call is its argument
     * ({@code ensureNotNull(x, "x")}, {@code Objects.requireNonNull(x)}); -1 for any other method. Without a body: the
     * {@code @Identity} contract (the hints), first parameter. With a body: every return is {@code return p}, and
     * {@code p} is mentioned elsewhere only as an operand ({@code p == null}): nothing can keep it.
     */
    static int passThrough(MethodInfo callee) {
        if (callee.parameters().isEmpty()) return -1;
        if (callee.methodBody() == null || callee.methodBody().isEmpty()) {
            return callee.analysis().getOrDefault(PropertyImpl.IDENTITY_METHOD, ValueImpl.BoolImpl.FALSE).isTrue()
                   && !callee.parameters().getFirst().isVarArgs() ? 0 : -1;
        }
        if (mayDispatchElsewhere(callee)) return -1; // an override may keep it
        ParameterInfo[] returned = {null};
        boolean[] other = {false};
        callee.methodBody().visit((Element e) -> {
            if (other[0]) return false;
            if (e instanceof Lambda) return false;
            if (e instanceof ReturnStatement rs) {
                if (rs.expression() instanceof VariableExpression ve && ve.variable() instanceof ParameterInfo pi
                    && pi.methodInfo().equals(callee) && (returned[0] == null || returned[0] == pi)) {
                    returned[0] = pi;
                } else {
                    other[0] = true;
                }
            }
            return true;
        });
        ParameterInfo pi = returned[0];
        if (other[0] || pi == null || pi.isVarArgs()) return -1;
        // every mention: the returns, and operands
        int[] mentions = {0};
        int[] allowed = {0};
        callee.methodBody().visit((Element e) -> {
            if (e instanceof VariableExpression ve && pi.equals(ve.variable())) mentions[0]++;
            if (e instanceof ReturnStatement rs && rs.expression() instanceof VariableExpression ve
                && pi.equals(ve.variable())) {
                allowed[0]++;
            }
            if (e instanceof io.codelaser.maddi.cst.api.expression.BinaryOperator bo) {
                if (bo.lhs() instanceof VariableExpression ve && pi.equals(ve.variable())) allowed[0]++;
                if (bo.rhs() instanceof VariableExpression ve && pi.equals(ve.variable())) allowed[0]++;
            }
            return true;
        });
        return mentions[0] == allowed[0] ? pi.index() : -1;
    }

    // ---- rule 2

    // a constant marker ('$_ceN', the link module's MarkerVariable, seen through the API) holding the null constant;
    // as the nullability pass's MethodWalker.isNullMarker
    static boolean isNullConstant(Variable variable) {
        return variable instanceof LocalVariable lv && lv.simpleName().startsWith("$_ce")
               && lv.assignmentExpression() instanceof NullConstant;
    }

    // ---- rule 4

    /*
     A local handed to a body that may keep it where no link shows: as an argument to a method or constructor whose
     parameter is not borrowed (a callee may capture it; stage 2 decides), or as the receiver of a method that may
     leave 'this' held elsewhere (the summaries have no links for 'this'), or of one that may dispatch to another body.
     */
    static String localHandedToBodyThatMayKeepIt(MethodInfo methodInfo, ThisEscape thisEscape,
                                                         BorrowedParameters borrowedParameters) {
        String[] found = new String[1];
        methodInfo.methodBody().visit((Element e) -> {
            if (found[0] != null || e instanceof Lambda) return false;
            MethodInfo callee = e instanceof MethodCall mc ? mc.methodInfo()
                    : e instanceof ConstructorCall cc && cc.anonymousClass() == null ? cc.constructor() : null;
            if (callee != null) {
                List<Expression> arguments = e instanceof MethodCall mc ? mc.parameterExpressions()
                        : ((ConstructorCall) e).parameterExpressions();
                if (e instanceof MethodCall mc && isLocal(mc.object())
                    && (thisEscape.mayLeak(callee) || mayDispatchElsewhere(callee))) {
                    found[0] = "local is the receiver of " + callee.fullyQualifiedName() + ", which may keep it";
                    return false;
                }
                for (int i = 0; i < arguments.size(); i++) {
                    if (isLocal(arguments.get(i))) {
                        String kept = borrowedParameters.keptByCallee(callee, i);
                        if (kept != null) {
                            found[0] = "local " + kept;
                            return false;
                        }
                    }
                }
            }
            return true;
        });
        return found[0];
    }

    /*
     A source abstract method: any implementation, seen or not. A library abstract method: its source implementations
     (a library method without them is described by its hints). A concrete method: its source overrides.
     */
    /**
     * The arms of a switch expression ({@code case X -> expr;}) are expression statements whose value is the switch's,
     * not discarded: added to {@code yielded}, so that a visitor collecting discarded results skips them. Call it on
     * the switch expression, which a visit reaches before its arms.
     */
    static void yieldedArms(Element e, Set<Element> yielded) {
        if (e instanceof io.codelaser.maddi.cst.api.expression.SwitchExpression se) {
            for (io.codelaser.maddi.cst.api.statement.SwitchEntry entry : se.entries()) {
                if (entry.statement() instanceof io.codelaser.maddi.cst.api.statement.ExpressionAsStatement eas) {
                    yielded.add(eas);
                }
            }
        }
    }

    static boolean mayDispatchElsewhere(MethodInfo callee) {
        if (callee.isAbstract()) {
            if (!callee.typeInfo().compilationUnit().externalLibrary()) return true;
            return !callee.analysis().getOrDefault(PropertyImpl.EXTERNAL_IMPLEMENTATIONS,
                    ValueImpl.SetOfMethodInfoImpl.EMPTY).isEmpty();
        }
        return !implementations(callee).isEmpty();
    }

    private static boolean isLocal(Expression expression) {
        if (!(expression instanceof VariableExpression ve)) return false;
        Variable v = ve.variable();
        while (v instanceof FieldReference fr && fr.scopeVariable() != null) v = fr.scopeVariable();
        return v instanceof LocalVariable;
    }

    private static List<MethodInfo> implementations(MethodInfo methodInfo) {
        return List.copyOf(implementationsOf(methodInfo));
    }

    static Set<MethodInfo> implementationsOf(MethodInfo methodInfo) {
        Set<MethodInfo> set = new LinkedHashSet<>();
        methodInfo.analysis().getOrDefault(PropertyImpl.IMPLEMENTATIONS, ValueImpl.SetOfMethodInfoImpl.EMPTY)
                .methodInfoSet().forEach(set::add);
        return set;
    }

    static Set<MethodInfo> externalImplementationsOf(MethodInfo methodInfo) {
        Set<MethodInfo> set = new LinkedHashSet<>();
        methodInfo.analysis().getOrDefault(PropertyImpl.EXTERNAL_IMPLEMENTATIONS, ValueImpl.SetOfMethodInfoImpl.EMPTY)
                .methodInfoSet().forEach(set::add);
        return set;
    }
}
