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
import java.util.Set;
import java.util.function.Predicate;

import io.codelaser.maddi.cst.api.element.Element;
import io.codelaser.maddi.cst.api.expression.Assignment;
import io.codelaser.maddi.cst.api.expression.EmptyExpression;
import io.codelaser.maddi.cst.api.expression.Expression;
import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.expression.VariableExpression;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.statement.ReturnStatement;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.DependentVariable;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.LocalVariable;
import io.codelaser.maddi.cst.api.variable.This;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.common.AnalysisHelper;
import io.codelaser.maddi.modification.common.util.CulpritKind;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl;
import io.codelaser.maddi.modification.prepwork.variable.Link;
import io.codelaser.maddi.modification.prepwork.variable.Links;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;
import io.codelaser.maddi.modification.prepwork.variable.ObjectCreationVariable;
import io.codelaser.maddi.modification.prepwork.variable.ReturnVariable;
import io.codelaser.maddi.modification.prepwork.variable.impl.LinksImpl;

/**
 * {@code OWNED_FIELD} and {@code SHARED_IMMUTABLE_FIELD} (docs/roadmap/ownership.md stage 3): the object a field holds
 * can only be reached through the object that holds the field. Decided after freshness and borrowing, whose verdicts
 * it reads.
 * <ol>
 *   <li><b>Private</b>, or, in a closed world (stage 5's {@code OWNERSHIP_WORLD=closed}), mentioned by no body outside
 *   its primary type. Otherwise anyone may read the field and keep its object.</li>
 *   <li><b>No degraded referrer.</b> No method of the primary type is degraded (its summary is the shallow one).</li>
 *   <li><b>Arrives fresh.</b> The initializer, and every value assigned to the field anywhere in the primary type,
 *   is created for it: freshness's per-path evidence (a construction, null, a call to a fresh method, a local assigned
 *   only such values), and a local assigned to the field must not be handed elsewhere where no link shows.</li>
 *   <li><b>Never leaves</b>, in its links ({@code LinksImpl.LINKS}, which unlike a method summary record where the
 *   field's object goes): no link from the field itself to anything but a creation or {@code null} marker
 *   ({@code this.exposed → getExposed}, {@code this.f ∈ X.CACHE.§$s}, {@code this.f ← 0:p}); and its modification
 *   face not shared with anything outside ({@code this.viewed.§m ≡ view.§m}: a view handed out holds the object, and
 *   that face is all the links show of it).</li>
 *   <li><b>Never leaves</b>, where no link shows (stage 2's rules for a body): not captured through a local alias or
 *   {@code f::m}, not the receiver of a method that may leak {@code this}, not passed to a method that may keep it. A
 *   lambda reading the field captures the owner, not the field's object.</li>
 * </ol>
 * Views ({@link #throughView}): in rule 3, an unmodifiable view's argument arrives in the field's place
 * ({@code this.l = Collections.unmodifiableList(l)}): the view holds that object and nothing else, so the field owns
 * both when the argument is created for it or handed over.
 * <p>
 * Lending ({@link Lending}): in rule 4, a link to the result of a method whose every caller only uses that result
 * (a getter, {@code &self.f} in Rust) keeps the field owned.
 * <p>
 * Stage 5 (transfer, {@link Transfers}): in rules 3 and 4, a parameter of the assigning method whose every caller
 * hands over its argument counts as created, provided the method keeps it in this field only. In rules 4 and 5, a
 * {@code @Finalizer} of the field's object that moves the field out (hands it over, or returns it) keeps nothing:
 * the owner is dead after the call.
 * <p>
 * A field that fails only rules 3 to 5 or 1, and whose type is immutable (at least with hidden content), is
 * shared-immutable rather than not owned: several holders, nobody modifies, no cycle (Rust's {@code Rc}). Static and
 * primitive fields are not about ownership and get no verdict. A collection field's elements are not judged.
 */
final class OwnedFields {

    private final Map<FieldInfo, OwnershipPass.Owned> verdicts = new LinkedHashMap<>();
    private final Map<FieldInfo, OwnershipPass.Reason> reasons = new LinkedHashMap<>();

    private final Map<FieldInfo, List<OwnershipPass.Reason>> allReasons = new LinkedHashMap<>();

    /*
     The reasons of one field: the first that stops the search, or, with every reason asked for, all of them, in the
     order of the rules, each once.
     */
    private static final class Found {
        private final boolean all;
        private final List<OwnershipPass.Reason> list = new ArrayList<>();

        Found(boolean all) {
            this.all = all;
        }

        // true: stop looking
        boolean add(OwnershipPass.Reason reason) {
            if (!list.contains(reason)) list.add(reason);
            return !all;
        }

        OwnershipPass.Reason first() {
            return list.isEmpty() ? null : list.getFirst();
        }

        /*
         With every reason: a link whose other side is a parameter already reported as assigned to the field is the
         same obstacle seen in the links ('list ← 0:l', 'this.list.§m ≡ l.§m' after 'list = l'), not another one.
         */
        boolean sameAsAssignment(Variable other) {
            return all && root(other) instanceof ParameterInfo pi && list.stream().anyMatch(r ->
                    r.kind() == CulpritKind.ASSIGNED_FROM_PARAMETER && r.elements().contains(pi));
        }
    }

    OwnedFields(List<Info> analysisOrder, Set<MethodInfo> analysedResults, Set<MethodInfo> fresh,
                ThisEscape thisEscape, BorrowedParameters borrowedParameters, Transfers transfers,
                Set<MethodInfo> closedWorld, Lending lending) {
        this(analysisOrder, analysedResults, fresh, thisEscape, borrowedParameters, transfers, closedWorld, lending,
                false);
    }

    /** @param all every reason a field is not owned, not only the first (CodeLaser/maddi-mod#203); same verdicts */
    OwnedFields(List<Info> analysisOrder, Set<MethodInfo> analysedResults, Set<MethodInfo> fresh,
                ThisEscape thisEscape, BorrowedParameters borrowedParameters, Transfers transfers,
                Set<MethodInfo> closedWorld, Lending lending, boolean all) {
        AnalysisHelper analysisHelper = new AnalysisHelper();
        Set<FieldInfo> mentionedOutside = closedWorld == null ? Set.of() : mentionedOutsideTheirType(closedWorld);
        for (FieldInfo fieldInfo : fields(analysisOrder)) {
            Found hardFound = new Found(all);
            hard(fieldInfo, closedWorld != null, mentionedOutside, hardFound);
            OwnershipPass.Reason hard = hardFound.first();
            Found sharingFound = new Found(all);
            if (hard == null || all) {
                sharing(fieldInfo, analysedResults, fresh, thisEscape, borrowedParameters, transfers, lending,
                        sharingFound);
            }
            // the verdict as ever: the hard rules first, the sharing rules only when they hold
            OwnershipPass.Reason sharing = hard != null ? null : sharingFound.first();
            if (all && (hard != null || sharing != null)) {
                List<OwnershipPass.Reason> list = new ArrayList<>(hardFound.list);
                list.addAll(sharingFound.list);
                allReasons.put(fieldInfo, List.copyOf(list));
            }
            OwnershipPass.Owned verdict;
            if (hard == null && sharing == null) {
                verdict = OwnershipPass.Owned.OWNED;
            } else {
                boolean immutable = analysisHelper.typeImmutable(fieldInfo.type()).isAtLeastImmutableHC();
                verdict = immutable && (sharing != null || hard.kind() == CulpritKind.NOT_PRIVATE)
                        ? OwnershipPass.Owned.SHARED_IMMUTABLE : OwnershipPass.Owned.NOT_OWNED;
                reasons.put(fieldInfo, hard != null ? hard : sharing);
            }
            verdicts.put(fieldInfo, verdict);
        }
    }

    Map<FieldInfo, OwnershipPass.Owned> verdicts() {
        return verdicts;
    }

    Map<FieldInfo, OwnershipPass.Reason> reasons() {
        return reasons;
    }

    /** Every reason of a field that is not owned, when asked for; empty otherwise. */
    Map<FieldInfo, List<OwnershipPass.Reason>> allReasons() {
        return allReasons;
    }

    /**
     * The parameters handed over into an owned field ({@link OwnershipFeed}): assigned to it, directly or through a
     * view, every caller handing its argument over, the method keeping it only there. Rule 3's {@code handedOver}.
     */
    Map<ParameterInfo, FieldInfo> handedOver(Transfers transfers, BorrowedParameters borrowedParameters) {
        Map<ParameterInfo, FieldInfo> map = new LinkedHashMap<>();
        Set<ParameterInfo> twice = new HashSet<>();
        verdicts.forEach((fieldInfo, verdict) -> {
            if (verdict != OwnershipPass.Owned.OWNED) return;
            for (MethodInfo methodInfo : bodies(fieldInfo)) {
                if (methodInfo.methodBody() == null) continue;
                methodInfo.methodBody().visit((Element e) -> {
                    if (e instanceof Assignment a && isThisField(a.target().variable(), fieldInfo)
                        && Transfers.unwrap(throughView(a.value())) instanceof VariableExpression ve
                        && ve.variable() instanceof ParameterInfo pi && pi.methodInfo().equals(methodInfo)
                        && transfers.isTransferred(pi) && Transfers.keptOnlyIn(pi, fieldInfo, borrowedParameters)) {
                        FieldInfo previous = map.put(pi, fieldInfo);
                        if (previous != null && !previous.equals(fieldInfo)) twice.add(pi);
                    }
                    return true;
                });
            }
        });
        twice.forEach(map::remove); // kept in two fields: keptOnlyIn says no, but be explicit
        return map;
    }

    private static Set<FieldInfo> fields(List<Info> analysisOrder) {
        Set<FieldInfo> set = new LinkedHashSet<>();
        for (Info info : analysisOrder) {
            if (info instanceof FieldInfo fieldInfo) set.add(fieldInfo);
            else if (info instanceof TypeInfo typeInfo) set.addAll(typeInfo.fields());
        }
        set.removeIf(f -> f.isStatic() || f.type().isPrimitiveExcludingVoid());
        return set;
    }

    // rules 1 and 2
    private static void hard(FieldInfo fieldInfo, boolean closedWorld, Set<FieldInfo> mentionedOutside, Found found) {
        MethodInfo degraded = bodies(fieldInfo).stream().filter(m -> m.analysis().getOrDefault(
                PropertyImpl.DEGRADED_ANALYSIS_METHOD, ValueImpl.BoolImpl.FALSE).isTrue()).findFirst().orElse(null);
        if (degraded != null && found.add(new OwnershipPass.Reason(CulpritKind.DEGRADED, "a method of "
                + fieldInfo.owner().primaryType().simpleName() + " is degraded", fieldInfo, degraded))) {
            return;
        }
        // a closed world: every access is in the analysed sources, so a field that no body outside its primary type
        // mentions is private in effect; the other rules already read exactly those bodies
        if (!fieldInfo.access().isPrivate() && (!closedWorld || mentionedOutside.contains(fieldInfo))) {
            found.add(new OwnershipPass.Reason(CulpritKind.NOT_PRIVATE, "not private", fieldInfo));
        }
    }

    // the fields that some body outside their primary type mentions (any scope: 'other.f', 'this.f' in a subclass)
    private static Set<FieldInfo> mentionedOutsideTheirType(Set<MethodInfo> all) {
        Set<FieldInfo> set = new HashSet<>();
        for (MethodInfo m : all) {
            if (m.methodBody() == null) continue;
            TypeInfo primary = m.typeInfo().primaryType();
            m.methodBody().visit((Element e) -> {
                if (e instanceof VariableExpression ve && ve.variable() instanceof FieldReference fr
                    && !fr.fieldInfo().owner().primaryType().equals(primary)) {
                    set.add(fr.fieldInfo());
                }
                return true;
            });
        }
        // a field initializer of another type mentioning the field: 'int n = Other.list.size();'
        for (MethodInfo m : all) {
            for (FieldInfo f : m.typeInfo().fields()) {
                if (f.initializer() == null || f.initializer().isEmpty()) continue;
                TypeInfo primary = f.owner().primaryType();
                f.initializer().visit((Element e) -> {
                    if (e instanceof VariableExpression ve && ve.variable() instanceof FieldReference fr
                        && !fr.fieldInfo().owner().primaryType().equals(primary)) {
                        set.add(fr.fieldInfo());
                    }
                    return true;
                });
            }
        }
        return set;
    }

    // every body that may refer to a private field: the primary type's, nested and local types included
    private static List<MethodInfo> bodies(FieldInfo fieldInfo) {
        List<MethodInfo> list = new ArrayList<>();
        fieldInfo.owner().primaryType().recursiveSubTypeStreamIncludingLocal()
                .flatMap(TypeInfo::constructorAndMethodStream).forEach(list::add);
        return list;
    }

    // rules 3, 4, 5
    private static void sharing(FieldInfo fieldInfo, Set<MethodInfo> analysedResults, Set<MethodInfo> fresh,
                                ThisEscape thisEscape, BorrowedParameters borrowedParameters, Transfers transfers,
                                Lending lending, Found found) {
        Predicate<Variable> isField = v -> v instanceof FieldReference fr && fr.fieldInfo().equals(fieldInfo);
        // rule 3
        Set<MethodInfo> deps = new LinkedHashSet<>();
        Expression initializer = fieldInfo.initializer();
        if (initializer != null && !(initializer instanceof EmptyExpression)) {
            OwnershipPass.Body body = new OwnershipPass.Body(Set.of(), List.of(), analysedResults, deps, thisEscape,
                    new HashSet<>());
            String r = body.created(throughView(initializer));
            if (r != null && found.add(new OwnershipPass.Reason(CulpritKind.INITIALIZER_NOT_CREATED,
                    "initializer " + r, fieldInfo))) {
                return;
            }
        }
        for (MethodInfo methodInfo : bodies(fieldInfo)) {
            if (methodInfo.methodBody() == null) continue;
            List<Assignment> assignments = new ArrayList<>();
            methodInfo.methodBody().visit((Element e) -> {
                if (e instanceof Assignment a && isField.test(a.target().variable())) assignments.add(a);
                return true;
            });
            if (assignments.isEmpty()) continue;
            OwnershipPass.Body body = OwnershipPass.Body.of(methodInfo, analysedResults, deps, thisEscape);
            String in = "assigned in " + methodInfo.name();
            // one reason per assignment: with every reason asked for, the next assignment after the first that fails
            for (Assignment a : assignments) {
                Expression value = throughView(a.value());
                if (handedOver(value, methodInfo, fieldInfo, transfers, borrowedParameters)) continue;
                if (Transfers.unwrap(value) instanceof VariableExpression ve
                    && ve.variable() instanceof ParameterInfo pi && pi.methodInfo().equals(methodInfo)) {
                    String why = transfers.isTransferred(pi) ? "kept elsewhere too" : transfers.reason(pi);
                    if (found.add(new OwnershipPass.Reason(CulpritKind.ASSIGNED_FROM_PARAMETER, in
                            + " from parameter " + pi.name() + ": " + why, fieldInfo, methodInfo, pi))) {
                        return;
                    }
                    continue;
                }
                String r = body.created(value);
                if (r != null) {
                    if (found.add(new OwnershipPass.Reason(CulpritKind.ASSIGNED_NOT_CREATED, in + ": " + r,
                            fieldInfo, methodInfo))) {
                        return;
                    }
                    continue;
                }
                if (value != a.value() && value instanceof VariableExpression ve
                    && ve.variable() instanceof LocalVariable lv) {
                    // behind a view, the links show only the local's content and modification face, never where the
                    // object itself went: it must be handed over to the view as to a transferring call
                    String handed = Transfers.local(methodInfo, viewCall(a.value()), lv, analysedResults, fresh,
                            thisEscape, true);
                    if (handed != null) {
                        if (found.add(new OwnershipPass.Reason(CulpritKind.ASSIGNED_VIEW, in + " a view of "
                                                                                         + handed, fieldInfo,
                                methodInfo))) {
                            return;
                        }
                        continue;
                    }
                }
                if (value instanceof VariableExpression ve && ve.variable() instanceof LocalVariable) {
                    String kept = OwnershipPass.localHandedToBodyThatMayKeepIt(methodInfo, thisEscape,
                            borrowedParameters);
                    if (kept != null && found.add(new OwnershipPass.Reason(CulpritKind.ASSIGNED_KEPT_LOCAL,
                            in + " from a " + kept, fieldInfo, methodInfo))) {
                        return;
                    }
                }
            }
        }
        for (MethodInfo dep : deps) {
            if (!fresh.contains(dep) && found.add(new OwnershipPass.Reason(CulpritKind.ASSIGNED_RESULT_NOT_FRESH,
                    "assigned the result of " + dep.fullyQualifiedName() + ", not fresh", fieldInfo, dep))) {
                return;
            }
        }
        // rule 4
        AnalysisHelper analysisHelper = new AnalysisHelper();
        Links links = fieldInfo.analysis().getOrDefault(LinksImpl.LINKS, LinksImpl.EMPTY);
        Predicate<Variable> accepted = other -> {
            Variable toRoot = root(other);
            return toRoot instanceof ObjectCreationVariable
                   || toRoot instanceof ParameterInfo pi && transfers.isTransferred(pi)
                      && (Transfers.keptOnlyIn(pi, fieldInfo, borrowedParameters)
                          || transfers.receivesMoved(pi, fieldInfo))
                   || toRoot instanceof ReturnVariable rv && movesOut(rv.methodInfo(), fieldInfo, transfers)
                   // a getter whose every caller only uses the object it returns (Lending)
                   || toRoot instanceof ReturnVariable lender && lending.isLent(lender.methodInfo());
        };
        for (Link link : links) {
            if (link.linkNature().isDecoration() || found.sameAsAssignment(link.to())) continue;
            boolean toCreated = accepted.test(link.to());
            if (isThisField(link.from(), fieldInfo)) {
                if (!toCreated && !OwnershipPass.isNullConstant(link.to())
                    && !immutableOther(link.to(), analysisHelper)) {
                    String text = "link: " + fieldInfo.name() + " " + link.linkNature() + " " + link.to();
                    // a link to a method's result: the method returns the field's object
                    if (found.add(link.to() instanceof ReturnVariable rv
                            ? new OwnershipPass.Reason(CulpritKind.RETURNED, text, fieldInfo, rv.methodInfo())
                            : new OwnershipPass.Reason(CulpritKind.LINKED, text, fieldInfo))) {
                        return;
                    }
                }
            } else if (link.from() instanceof FieldReference face && "§m".equals(face.fieldInfo().name())
                       && isThisField(face.scopeVariable(), fieldInfo) && !toCreated
                       && found.add(new OwnershipPass.Reason(CulpritKind.CONTENT_SHARED, "its object is shared: "
                            + link.from() + " " + link.linkNature() + " " + link.to(), fieldInfo))) {
                return;
            }
        }
        // rule 4 through another instance: the field's own links are those of 'this.f'; 'current.f' or 'other.f' shows
        // in the links of the field or method it is reached from ('Ctx.current.counter→getCounter' is on 'current')
        if (linkThroughOtherInstance(fieldInfo, accepted, analysisHelper, fresh, found)) return;
        // rule 5
        for (MethodInfo methodInfo : bodies(fieldInfo)) {
            if (movesOut(methodInfo, fieldInfo, transfers)) continue;
            String kept = borrowedParameters.keptInBody(methodInfo, isField, fieldInfo.name(), thisEscape);
            if (kept != null && found.add(new OwnershipPass.Reason(CulpritKind.KEPT_IN_BODY, "in "
                    + methodInfo.name() + ": " + kept, fieldInfo, methodInfo))) {
                return;
            }
        }
    }

    /**
     * The object an unmodifiable view wraps, in the view's place: {@code Collections.unmodifiableList(x)} is a new
     * object holding {@code x} and nothing else (or {@code x} itself, when it is such a view already), so it arrives
     * fresh exactly when {@code x} does. The views are the static {@code @UnmodifiableView} methods of one parameter,
     * the {@code Collections.unmodifiable*} family; nested views are looked through too. Gate {@code NOOWNEDVIEW}
     * switches this off.
     */
    static final boolean NO_OWNED_VIEW = Gate.isSet("NOOWNEDVIEW");

    static Expression throughView(Expression expression) {
        Expression e = expression;
        if (NO_OWNED_VIEW) return e;
        while (Transfers.unwrap(e) instanceof MethodCall mc && mc.methodInfo() != null && mc.methodInfo().isStatic()
               && mc.parameterExpressions().size() == 1
               && mc.methodInfo().analysis().getOrDefault(PropertyImpl.UNMODIFIABLE_VIEW_METHOD,
                ValueImpl.BoolImpl.FALSE).isTrue()) {
            e = mc.parameterExpressions().getFirst();
        }
        return e;
    }

    // the innermost view call of throughView's chain: the call the wrapped object is handed to
    private static Element viewCall(Expression expression) {
        Expression e = expression;
        Element call = null;
        while (Transfers.unwrap(e) instanceof MethodCall mc && throughView(mc) != mc) {
            call = mc;
            e = mc.parameterExpressions().getFirst();
        }
        return call;
    }

    /*
     The other side is deeply immutable ('this.f ~ 0:s' after 'x.add(s)' through a local alias, s a String): an
     immutable object cannot hold the field's mutable object, whatever the link's nature. Not a reading of the natures
     themselves: '~' also stands for "reachable through the result's fields" ('list ~ build' when build returns a
     new T(list)).
     */
    private static boolean immutableOther(Variable to, AnalysisHelper analysisHelper) {
        ParameterizedType type = to.parameterizedType();
        return type != null && !type.isTypeParameter() && type.typeInfo() != null
               && analysisHelper.typeImmutable(type).isImmutable();
    }

    // stage 5: a parameter of the assigning method that every caller hands over, kept by it only in this field
    private static boolean handedOver(Expression value, MethodInfo methodInfo, FieldInfo fieldInfo,
                                      Transfers transfers, BorrowedParameters borrowedParameters) {
        return Transfers.unwrap(value) instanceof VariableExpression ve
               && ve.variable() instanceof ParameterInfo pi && pi.methodInfo().equals(methodInfo)
               && transfers.isTransferred(pi) && Transfers.keptOnlyIn(pi, fieldInfo, borrowedParameters);
    }

    /**
     * Stage 5: a finalizer of the field's object moves the field out, handing it over to a parameter that transfers
     * or returning it ({@code fn into_data(self) -> Vec}); the owner is dead after the call, so it keeps nothing.
     */
    static boolean movesOut(MethodInfo methodInfo, FieldInfo fieldInfo, Transfers transfers) {
        if (!transfers.isFinalizer(methodInfo) || methodInfo.methodBody() == null) return false;
        if (transfers.movesOut(methodInfo, fieldInfo)) return true;
        Element[] returned = new Element[1];
        methodInfo.methodBody().visit((Element e) -> {
            if (e instanceof ReturnStatement rs && rs.expression() != null
                && Transfers.unwrap(rs.expression()) instanceof VariableExpression ve
                && isThisField(ve.variable(), fieldInfo)) {
                returned[0] = rs;
            }
            return returned[0] == null;
        });
        return returned[0] != null && Transfers.moveOut(methodInfo, fieldInfo, returned[0], true) == null;
    }

    // true when the search stops: a reason found, and only the first is asked for
    private static boolean linkThroughOtherInstance(FieldInfo fieldInfo, Predicate<Variable> accepted,
                                                   AnalysisHelper analysisHelper, Set<MethodInfo> fresh,
                                                    Found found) {
        List<Links> all = new ArrayList<>();
        fieldInfo.owner().primaryType().recursiveSubTypeStreamIncludingLocal()
                .flatMap(t -> t.fields().stream())
                .forEach(f -> all.add(f.analysis().getOrDefault(LinksImpl.LINKS, LinksImpl.EMPTY)));
        for (MethodInfo m : bodies(fieldInfo)) {
            MethodLinkedVariables mlv = m.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                    MethodLinkedVariablesImpl.class);
            if (mlv == null) continue;
            all.add(mlv.ofReturnValue());
            all.addAll(mlv.ofParameters());
        }
        for (Links links : all) {
            for (Link link : links) {
                if (link.linkNature().isDecoration()) continue;
                Variable mine = viaOther(link.from(), fieldInfo) ? link.from()
                        : viaOther(link.to(), fieldInfo) ? link.to() : null;
                // 'this.list → return build.l', in either direction: the field of an object the method creates and
                // returns receives something, which rule 3 judges
                if (mine == null || ofNewObject(mine, fresh) || fluentSelf(mine, fieldInfo)) continue;
                Variable other = mine == link.from() ? link.to() : link.from();
                if (accepted.test(other) || OwnershipPass.isNullConstant(other) || immutableOther(other, analysisHelper)
                    || isThisField(root2(other), fieldInfo)) {
                    continue; // 'child.parent.children ≻ this.children.§$s': the field's own content
                }
                if (found.add(new OwnershipPass.Reason(CulpritKind.LINKED_THROUGH_OTHER_INSTANCE,
                        "link through another instance: " + link.from() + " " + link.linkNature() + " " + link.to(),
                        fieldInfo))) {
                    return true;
                }
            }
        }
        return false;
    }

    // 'return registerTypeAdapter.factories' in a fluent method of the field's type: the result is the receiver itself
    private static boolean fluentSelf(Variable v, FieldInfo fieldInfo) {
        return v instanceof FieldReference fr && fr.scopeVariable() instanceof ReturnVariable rv
               && rv.methodInfo().isFluent()
               && rv.methodInfo().typeInfo().primaryType().equals(fieldInfo.owner().primaryType());
    }

    // the field of an object created, or returned by a fresh method: 'return build.l'; not 'current().counter', the
    // field of an existing object a call returns
    private static boolean ofNewObject(Variable v, Set<MethodInfo> fresh) {
        Variable root = root(v);
        return root instanceof ObjectCreationVariable
               || root instanceof ReturnVariable rv && fresh.contains(rv.methodInfo());
    }

    // the field reference under any content or modification faces: 'this.children.§$s' -> 'this.children'
    private static Variable root2(Variable v) {
        Variable w = v;
        while (w instanceof FieldReference fr && fr.fieldInfo().name().startsWith("§") && fr.scopeVariable() != null) {
            w = fr.scopeVariable();
        }
        return w;
    }

    // the field itself (or its modification face) reached through a scope other than 'this'
    private static boolean viaOther(Variable v, FieldInfo fieldInfo) {
        Variable w = v instanceof FieldReference face && "§m".equals(face.fieldInfo().name()) ? face.scopeVariable() : v;
        // any explicit scope but 'this': a variable ('current.f', 'other.f') or an expression ('current().f')
        return w instanceof FieldReference fr && fr.fieldInfo().equals(fieldInfo) && fr.scope() != null
               && !(fr.scopeVariable() instanceof This);
    }

    private static boolean isThisField(Variable variable, FieldInfo fieldInfo) {
        return variable instanceof FieldReference fr && fr.fieldInfo().equals(fieldInfo)
               && (fr.scope() == null || fr.scopeVariable() instanceof This);
    }

    private static Variable root(Variable variable) {
        Variable v = variable;
        while (true) {
            if (v instanceof FieldReference fr && fr.scopeVariable() != null) v = fr.scopeVariable();
            else if (v instanceof DependentVariable dv) v = dv.arrayVariable();
            else return v;
        }
    }
}
