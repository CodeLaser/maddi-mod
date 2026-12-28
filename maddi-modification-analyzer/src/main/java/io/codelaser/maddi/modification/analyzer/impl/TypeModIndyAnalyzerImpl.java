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
import static io.codelaser.maddi.cst.impl.analysis.ValueImpl.BoolImpl.FALSE;
import static io.codelaser.maddi.cst.impl.analysis.ValueImpl.BoolImpl.TRUE;
import static io.codelaser.maddi.cst.impl.analysis.ValueImpl.IndependentImpl.*;
import static io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.METHOD_LINKS;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import io.codelaser.maddi.cst.api.analysis.Message;
import io.codelaser.maddi.cst.api.analysis.Property;
import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.element.Element;
import io.codelaser.maddi.cst.api.expression.Assignment;
import io.codelaser.maddi.cst.api.expression.Cast;
import io.codelaser.maddi.cst.api.expression.ConstructorCall;
import io.codelaser.maddi.cst.api.expression.EnclosedExpression;
import io.codelaser.maddi.cst.api.expression.Expression;
import io.codelaser.maddi.cst.api.expression.InlineConditional;
import io.codelaser.maddi.cst.api.expression.Lambda;
import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.expression.VariableExpression;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.InfoOrder;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.statement.LocalVariableCreation;
import io.codelaser.maddi.cst.api.statement.ReturnStatement;
import io.codelaser.maddi.cst.api.statement.Statement;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.LocalVariable;
import io.codelaser.maddi.cst.api.variable.This;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.IteratingAnalyzer;
import io.codelaser.maddi.modification.analyzer.TypeModIndyAnalyzer;
import io.codelaser.maddi.modification.common.AnalysisHelper;
import io.codelaser.maddi.modification.common.util.Culprits;
import io.codelaser.maddi.modification.common.util.TolerantWrite;
import io.codelaser.maddi.modification.link.impl.LinkNatureImpl;
import io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.variable.AppliedFunction;
import io.codelaser.maddi.modification.prepwork.variable.Link;
import io.codelaser.maddi.modification.prepwork.variable.LinkNature;
import io.codelaser.maddi.modification.prepwork.variable.Links;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;
import io.codelaser.maddi.modification.prepwork.variable.VariableData;
import io.codelaser.maddi.modification.prepwork.variable.VariableInfoContainer;
import io.codelaser.maddi.modification.prepwork.variable.impl.LinksImpl;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;
import java.util.Objects;

/*
Phase 3.

Does modification and independence of parameters, and independence, fluent, identity of methods.
Also breaks internal cycles.

Modification of methods and linking of variables is done in Phase 1.
Linking, modification and independence of fields is done in Phase 2.
Immutable, independence of types is done in Phase 4.1.

Strategy:
method independence, parameter independence can directly be read from linked variables computed in field analyzer.
parameter modification is computed as the combination of links to fields and local modifications.

 */
public class TypeModIndyAnalyzerImpl extends CommonAnalyzerImpl implements TypeModIndyAnalyzer {
    // see worstLinkToFields
    private static final boolean CB_METHOD_PESSIMISM = System.getenv("NOCBMETHODPESSIMISM") == null;

    private final AnalysisHelper analysisHelper = new AnalysisHelper();
    private io.codelaser.maddi.modification.analyzer.ownership.OwnershipFeed ownershipFeed;

    void setOwnershipFeed(io.codelaser.maddi.modification.analyzer.ownership.OwnershipFeed ownershipFeed) {
        this.ownershipFeed = ownershipFeed;
    }

    private final ContractResolution contractResolution;

    public TypeModIndyAnalyzerImpl(IteratingAnalyzer.Configuration configuration, AtomicInteger propertiesChanged,
                                   List<Message> analyzerMessages, ContractResolution contractResolution) {
        super(configuration, propertiesChanged, analyzerMessages);
        this.contractResolution = contractResolution;
    }

    @Override
    public void go(TypeInfo typeInfo, boolean cycleBreakingActive) {
        typeInfo.constructorAndMethodStream().filter(mi -> !mi.isAbstract())
                .forEach(mi -> go(cycleBreakingActive, mi));
        fromNonFinalFieldToParameter(typeInfo);
    }

    private void go(boolean cycleBreakingActive, MethodInfo methodInfo) {
        FieldValue fieldValue = methodInfo.analysis().getOrDefault(GET_SET_FIELD, ValueImpl.GetSetValueImpl.EMPTY);
        if (fieldValue.field() != null) {
            handleGetterSetter(methodInfo, fieldValue);
            // only a setter ending in 'return this' returns a value (GetSetHelper.checkSetMethodEnsureFluent)
            accessorOrEmptyFluent(methodInfo, fieldValue.setter() && methodInfo.hasReturnValue());
        } else if (methodInfo.explicitlyEmptyMethod()) {
            handleExplicitlyEmptyMethod(methodInfo);
            accessorOrEmptyFluent(methodInfo, false);
        } else if (!NO_ENUM_SYNTHETIC_INDEPENDENCE && methodInfo.isSynthetic()
                   && methodInfo.typeInfo().typeNature().isEnum() && methodInfo.methodBody().isEmpty()) {
            enumSyntheticIndependence(methodInfo);
            accessorOrEmptyFluent(methodInfo, false);
        } else if (!methodInfo.methodBody().isEmpty()) {
            handleNormalMethod(cycleBreakingActive, methodInfo);
        } else {
            accessorOrEmptyFluent(methodInfo, false);
        }
    }

    /*
     Prep (GetSetHelper) decides @Fluent of an accessor and of an empty method, and doFluentAnalysis only sees the
     others. A seeded analysis clears the derived tier before it re-analyses an element (ClearDerived), fluentMethod
     included, and prep does not run again on it: the value was gone, the element's summary differed from the
     previous generation's, and the early cutoff fell back to the cold analysis (fernflower,
     BytecodeSourceMapper.addTotalOffset, on a comment-only edit). Write the same value prep writes; on a cold run
     it is already there and nothing changes.
     */
    private void accessorOrEmptyFluent(MethodInfo methodInfo, boolean fluent) {
        if (methodInfo.isConstructor()) return;
        if (TolerantWrite.setAllowControlledOverwrite(methodInfo.analysis(), FLUENT_METHOD,
                ValueImpl.BoolImpl.from(fluent), methodInfo)) {
            DECIDE.debug("MI: Decide @Fluent of accessor or empty method {} = {}", methodInfo, fluent);
            propertyChanges.incrementAndGet();
        }
    }

    private void handleNormalMethod(boolean cycleBreakingActive, MethodInfo methodInfo) {
        Statement lastStatement = methodInfo.methodBody().lastStatement();
        assert lastStatement != null;
        MethodLinkedVariables mlv = methodInfo.analysis().getOrNull(METHOD_LINKS, MethodLinkedVariablesImpl.class);
        if (mlv != null) {
            doIdentityAnalysis(methodInfo, mlv);
            doUnmodifiableView(cycleBreakingActive, methodInfo);
            doFluentAnalysis(methodInfo, mlv);
            doIndependent(cycleBreakingActive, methodInfo, mlv);

            for (ParameterInfo pi : methodInfo.parameters()) {
                handleParameter(cycleBreakingActive, pi, mlv);
            }
        } else {
            UNDECIDED.debug("MI: method {} delayed, no MLV", methodInfo);
        }
    }

    // gate NOALLVALUESFLUENT: fluent when any return link reaches this (the old rule, A/B)
    // gate NOVIEWOFTYPEPARAMETER: a call whose formal result is a type parameter is a view by the callee's verdict
    private static final boolean NO_VIEW_OF_TYPE_PARAMETER = System.getenv("NOVIEWOFTYPEPARAMETER") != null;
    private static final boolean ALL_VALUES_FLUENT_OFF = System.getenv("NOALLVALUESFLUENT") != null;
    private static final boolean NO_FLUENT_RETURNS = System.getenv("NOFLUENTRETURNS") != null;

    private static boolean isThis(MethodInfo methodInfo, Variable v) {
        return v instanceof This thisVar
               && (thisVar.typeInfo() == methodInfo.typeInfo()
                   || thisVar.typeInfo().typeHierarchyExcludingJLOStream().anyMatch(h -> h.equals(methodInfo.typeInfo()))
                   // 'super' / 'I.super': the same object, seen as a supertype (maddi-mod#31)
                   || thisVar.writeSuper() && methodInfo.typeInfo().typeHierarchyExcludingJLOStream()
                           .anyMatch(h -> h.equals(thisVar.typeInfo())));
    }

    private void doFluentAnalysis(MethodInfo methodInfo, MethodLinkedVariables mlv) {
        boolean identityFluent;
        // a primitive cannot be the receiver (maddi-mod#31: javaparser's 'boolean Node.remove(Node)' came out @Fluent)
        if (methodInfo.hasReturnValue() && !methodInfo.returnType().isPrimitiveExcludingVoid()
            && !mlv.ofReturnValue().isEmpty()) {
            if (ALL_VALUES_FLUENT_OFF) {
                identityFluent = mlv.ofReturnValue().stream().anyMatch(v -> isThis(methodInfo, v.to()));
            } else {
                // fluent: every value the method returns is 'this'. Not 'c ? this : next' ('←this.next,←this'),
                // nor a field of this ('getWrapper ≺ this'), nor a face of the result ('either.next ← this.next')
                Variable rv = mlv.ofReturnValue().primary();
                List<Variable> values = mlv.ofReturnValue().stream()
                        .filter(v -> v.from().equals(rv)
                                     && (v.linkNature().isIdenticalTo() || v.linkNature().isAssignedFrom()))
                        .map(Link::to).toList();
                identityFluent = !values.isEmpty() && values.stream().allMatch(v -> isThis(methodInfo, v))
                                 // the links do not see a return of something unlinked (a new object): every
                                 // return must yield this (maddi-mod#31); gate NOFLUENTRETURNS
                                 && (NO_FLUENT_RETURNS || everyReturnYields(methodInfo, v -> isThis(methodInfo, v)));
            }
        } else {
            identityFluent = false;
        }
        ownFluent.put(methodInfo, identityFluent);
        identityFluent = dispatchUnion(methodInfo, FLUENT_METHOD, identityFluent);
        if (TolerantWrite.setAllowControlledOverwrite(methodInfo.analysis(), FLUENT_METHOD, ValueImpl.BoolImpl.from(identityFluent), methodInfo)) {
            DECIDE.debug("MI: Decide @Fluent of {} = {}", methodInfo, identityFluent);
            propertyChanges.incrementAndGet();
        }
    }

    /**
     * UNMODIFIABLE_VIEW_METHOD (CodeLaser/maddi-mod#52), computed from the values the body returns: every one is an
     * unmodifiable view (a call of a method with the property), an instance of an UNMODIFIABLE_TYPE, at least
     * immutable-HC (its type, or a call whose result is, as DynamicImmutabilityInference reads it), a field that
     * provably holds one, or null. Null is neutral, not sufficient: a body that returns only null is FALSE, or every
     * {@code return null;} default an override replaces would claim a view (fernflower's
     * {@code Exprent.checkExprTypeBounds}). A source callee not yet decided delays the verdict; under cycle breaking
     * it is FALSE, the safe side. Mirrors nothing about the container aspect, and never writes IMMUTABLE_METHOD.
     */
    private void doUnmodifiableView(boolean cycleBreakingActive, MethodInfo methodInfo) {
        if (methodInfo.isConstructor() || !methodInfo.hasReturnValue() || methodInfo.returnType().isPrimitiveExcludingVoid()
            || methodInfo.returnType().arrays() > 0 || methodInfo.returnType().typeParameter() != null) {
            return;
        }
        List<Expression> returned = new ArrayList<>();
        methodInfo.methodBody().visit((Element e) -> {
            if (e instanceof Lambda) return false; // its returns are its own
            if (e instanceof ReturnStatement rs && rs.expression() != null
                && !rs.expression().isEmpty()) {
                returned.add(rs.expression());
            }
            return true;
        });
        Boolean result = returned.stream().allMatch(TypeModIndyAnalyzerImpl::onlyNull) ? Boolean.FALSE : Boolean.TRUE;
        for (int i = 0; !Boolean.FALSE.equals(result) && i < returned.size(); i++) {
            Boolean one = unmodifiableValue(returned.get(i), 0);
            if (one == null) result = null;
            else if (!one) result = false;
        }
        if (result == null && cycleBreakingActive) result = false;
        if (result == null) {
            UNDECIDED.debug("MI: unmodifiable view of {} delayed", methodInfo);
            return;
        }
        if (TolerantWrite.setAllowControlledOverwrite(methodInfo.analysis(), UNMODIFIABLE_VIEW_METHOD,
                ValueImpl.BoolImpl.from(result), methodInfo)) {
            DECIDE.debug("MI: Decide @UnmodifiableView of {} = {}", methodInfo, result);
            propertyChanges.incrementAndGet();
        }
    }

    /** Whether every value the expression can take is the null constant (true for an empty stream of returns). */
    private static boolean onlyNull(Expression value) {
        return switch (value) {
            case EnclosedExpression ee -> onlyNull(ee.inner());
            case Cast cast -> onlyNull(cast.expression());
            case InlineConditional ic -> onlyNull(ic.ifTrue()) && onlyNull(ic.ifFalse());
            default -> value.isNullConstant();
        };
    }

    /** TRUE, FALSE, or null when a source callee has not been decided yet. */
    private Boolean unmodifiableValue(Expression value, int depth) {
        if (value.isNullConstant()) return true;
        if (depth > 3) return false;
        switch (value) {
            case EnclosedExpression ee -> { return unmodifiableValue(ee.inner(), depth + 1); }
            case Cast cast -> { return unmodifiableValue(cast.expression(), depth + 1); }
            case InlineConditional ic -> {
                Boolean t = unmodifiableValue(ic.ifTrue(), depth + 1);
                if (t != null && !t) return false;
                Boolean f = unmodifiableValue(ic.ifFalse(), depth + 1);
                if (f != null && !f) return false;
                return t == null || f == null ? null : Boolean.TRUE;
            }
            default -> { }
        }
        ParameterizedType type = value.parameterizedType();
        if (type != null) {
            Value.Immutable ofType = analysisHelper.typeImmutable(type);
            if (ofType != null && ofType.isAtLeastImmutableHC()) return true;
            if (type.arrays() == 0 && type.typeInfo() != null) {
                Value.Bool unmodifiableType = type.typeInfo().analysis().getOrNull(UNMODIFIABLE_TYPE, ValueImpl.BoolImpl.class);
                if (unmodifiableType != null && unmodifiableType.isTrue()) return true;
                if (unmodifiableType == null && !(value instanceof MethodCall)
                    && type.typeInfo().compilationUnit() != null && type.typeInfo().compilationUnit().sourceSet() != null
                    && !type.typeInfo().compilationUnit().sourceSet().externalLibrary()) {
                    return null; // a source type: its verdict arrives with the type analyzers
                }
            }
        }
        if (value instanceof MethodCall mc && mc.methodInfo() != null) {
            MethodInfo callee = mc.methodInfo();
            // a callee whose result is a type parameter ('map.get(k)', 'list.get(i)'): its own verdict is about the
            // hidden content, immutable-HC as far as it knows; what the result is here is the concrete type's
            // business, decided above when at least immutable-HC. A mutable element is no view (fernflower's
            // StructContext.getClass, 'classes.get(name)', whose StructClass getPool() loads lazily)
            if (!NO_VIEW_OF_TYPE_PARAMETER && callee.returnType().isTypeParameter() && type != null
                && !type.isTypeParameter()) {
                Value.Immutable ofType = analysisHelper.typeImmutable(type);
                return ofType == null ? null : Boolean.FALSE;
            }
            Boolean ofOverrides = unmodifiableOverrides(callee);
            if (Boolean.FALSE.equals(ofOverrides)) return false;
            Boolean ofCallee = unmodifiableCallee(callee);
            return ofCallee == null || !ofCallee ? ofCallee : ofOverrides;
        }
        if (value instanceof VariableExpression ve
            && ve.variable() instanceof FieldReference fr) {
            Value.Immutable ofField = fr.fieldInfo().analysis().getOrNull(IMMUTABLE_FIELD, ValueImpl.ImmutableImpl.class);
            return ofField != null && ofField.isAtLeastImmutableHC();
        }
        return false;
    }

    /** The callee's own verdict, as a call result: TRUE, FALSE, or null while a source callee is undecided. */
    private static Boolean unmodifiableCallee(MethodInfo callee) {
        Value.Bool view = callee.analysis().getOrNull(UNMODIFIABLE_VIEW_METHOD, ValueImpl.BoolImpl.class);
        if (view != null) return view.isTrue();
        Value.Bool identity = callee.analysis().getOrNull(IDENTITY_METHOD, ValueImpl.BoolImpl.class);
        boolean isIdentity = identity != null && identity.isTrue();
        Value.Immutable ofMethod = callee.analysis().getOrNull(IMMUTABLE_METHOD, ValueImpl.ImmutableImpl.class);
        if (!isIdentity && ofMethod != null && ofMethod.isAtLeastImmutableHC()) return true;
        // a source method with a body gets the property from this very pass: wait for it
        boolean sourceWithBody = callee.methodBody() != null && !callee.methodBody().isEmpty()
                                 && callee.typeInfo().compilationUnit() != null
                                 && callee.typeInfo().compilationUnit().sourceSet() != null
                                 && !callee.typeInfo().compilationUnit().sourceSet().externalLibrary();
        return sourceWithBody ? null : Boolean.FALSE;
    }

    /**
     * The overrides a call through a concrete method may dispatch to (CodeLaser/maddi-mod#84): the callee's verdict
     * is its own body's, so the result is a view only when each source override's is one too. TRUE when none
     * says otherwise, FALSE when one does not, null while one is undecided. An abstract method or a placeholder
     * already holds the fold over its implementations (AbstractMethodAnalyzerImpl.methodUnmodifiableView).
     */
    private static Boolean unmodifiableOverrides(MethodInfo callee) {
        if (Util.unionOverImplementations(callee)) return Boolean.TRUE;
        Boolean result = Boolean.TRUE;
        for (MethodInfo override : callee.analysis().getOrDefault(IMPLEMENTATIONS,
                ValueImpl.SetOfMethodInfoImpl.EMPTY).methodInfoSet()) {
            Value.Bool view = override.analysis().getOrNull(UNMODIFIABLE_VIEW_METHOD, ValueImpl.BoolImpl.class);
            if (view == null) result = null;
            else if (view.isFalse()) return Boolean.FALSE;
        }
        return result;
    }

    // gate NOIDENTITYVALUELINKS: every link of the return value must point to the parameter (the old rule, A/B)
    private static final boolean NO_IDENTITY_VALUE_LINKS = System.getenv("NOIDENTITYVALUELINKS") != null;

    /*
     Only a value link (≡, ←) says which object the method returns; a second one to something else is a second value
     ('c ? p : other'). Any other link of the return value (∩, ∈, ≺, ...) describes that object, which is the parameter
     when the method returns it: 'may share content with this.f' is then a fact about the parameter and does not
     contradict @Identity. As doFluentAnalysis does for 'this'. A return of something unlinked is everyReturnYields's
     to reject. TestIdentityThroughTryData (Tom Tourwe, maddi-mod#211): jfocus's TryData gave the return value
     'rv ∩ this.mapEnrichmentContext' beside 'rv ← 0:solverModel'.
     */
    private static boolean isValueLink(Link link) {
        return NO_IDENTITY_VALUE_LINKS || link.linkNature().isIdenticalTo() || link.linkNature().isAssignedFrom();
    }

    private void doIdentityAnalysis(MethodInfo methodInfo, MethodLinkedVariables mlv) {
        boolean identity;
        if (methodInfo.hasReturnValue()
            && !methodInfo.parameters().isEmpty()
            && !mlv.ofReturnValue().isEmpty()) {
            Variable primaryFrom = mlv.ofReturnValue().primary();
            Variable p0 = methodInfo.parameters().getFirst();
            // POSITIVE evidence required: a direct rv ≡/← p0 link. The allMatch alone was vacuously true on
            // faces-only summaries (rv.field ← ..., no direct rv link at all) — the shape of every fresh-fill
            // factory 'T q = new T(); q.x = p.y; return q' — certifying methods that return a different type
            // than p0 as @Identity. Consumers alias the call away (jfocus-standardize replaced the result
            // variable by the argument, TestIdentity.test7 / closed-core getConditionItem).
            identity = mlv.ofReturnValue().stream().anyMatch(link -> link.from().equals(primaryFrom)
                                                                     && link.linkNature().isIdenticalToOrAssignedFromTo()
                                                                     && link.to().equals(p0))
                       && mlv.ofReturnValue().stream().allMatch(link -> !link.from().equals(primaryFrom)
                                                                        || !isValueLink(link)
                                                                        || link.to().equals(p0))
                       && everyReturnYields(methodInfo, v -> v.equals(p0));
        } else {
            identity = false;
        }
        ownIdentity.put(methodInfo, identity);
        identity = dispatchUnion(methodInfo, IDENTITY_METHOD, identity);
        if (TolerantWrite.setAllowControlledOverwrite(methodInfo.analysis(), IDENTITY_METHOD, ValueImpl.BoolImpl.from(identity), methodInfo)) {
            DECIDE.debug("MI: Decide @Identity of {} = {}", methodInfo, identity);
            propertyChanges.incrementAndGet();
        }
    }

    /*
    The links cannot see a branch that returns something unlinked: in 'return l == null ? List.of() : l', List.of()
    links to nothing, so only 'rv ← 0:l' remains and the link test passes. A consumer that aliases an @Identity call
    away then drops the null guard (refactor-base rewrote 'nonNull(steps).size() == 0' to 'steps.isEmpty()'). So
    every return must yield the parameter itself: the parameter, through casts, parentheses and both branches of a
    conditional; a local variable every assignment of which does; or the first argument of an @Identity call that
    does. Anything else (a constant, null, a new object, another call) is not the parameter. A method without a body
    (shallow, hinted) keeps the link verdict.
    The same holds for @Fluent with 'this' as the target (CodeLaser/maddi-mod#31): 'return isX() ? extendsBound(t)
    : this' links only to this. A call of a @Fluent method on something that yields the target yields it too
    ('return setComment(null)', 'return super.solve(c)').
     */
    private boolean everyReturnYields(MethodInfo methodInfo, Predicate<Variable> target) {
        if (methodInfo.methodBody() == null || methodInfo.methodBody().isEmpty()) return true;
        List<Expression> returned = new ArrayList<>();
        Map<LocalVariable, List<Expression>> assigned = new java.util.HashMap<>();
        methodInfo.methodBody().visit((Element e) -> {
            if (e instanceof Lambda) return false; // its returns are its own
            if (e instanceof ConstructorCall cc && cc.anonymousClass() != null) return false; // so are its methods'
            if (e instanceof ReturnStatement rs && rs.expression() != null && !rs.expression().isEmpty()) {
                returned.add(rs.expression());
            } else if (e instanceof LocalVariableCreation lvc) {
                List<LocalVariable> lvs = new ArrayList<>();
                lvs.add(lvc.localVariable());
                lvs.addAll(lvc.otherLocalVariables());
                for (LocalVariable lv : lvs) {
                    if (lv.assignmentExpression() != null && !lv.assignmentExpression().isEmpty()) {
                        assigned.computeIfAbsent(lv, _ -> new ArrayList<>()).add(lv.assignmentExpression());
                    }
                }
            } else if (e instanceof Assignment a && a.variableTarget() instanceof LocalVariable lv) {
                assigned.computeIfAbsent(lv, _ -> new ArrayList<>()).add(a.value());
            }
            return true;
        });
        if (returned.isEmpty()) return false;
        return returned.stream().allMatch(r -> yields(r, target, assigned, new HashSet<>()));
    }

    private boolean yields(Expression expression, Predicate<Variable> target,
                                  Map<LocalVariable, List<Expression>> assigned,
                                  Set<LocalVariable> seen) {
        if (expression instanceof Cast cast) return yields(cast.expression(), target, assigned, seen);
        if (expression instanceof EnclosedExpression enclosed) {
            return yields(enclosed.inner(), target, assigned, seen);
        }
        if (expression instanceof InlineConditional ic) {
            return yields(ic.ifTrue(), target, assigned, seen) && yields(ic.ifFalse(), target, assigned, seen);
        }
        if (expression instanceof VariableExpression ve) {
            if (target.test(ve.variable())) return true;
            if (ve.variable() instanceof LocalVariable lv) {
                if (!seen.add(lv)) return true; // a cycle adds no other value
                List<Expression> values = assigned.get(lv);
                return values != null && !values.isEmpty()
                       && values.stream().allMatch(v -> yields(v, target, assigned, seen));
            }
            return false;
        }
        if (expression instanceof MethodCall mc && mc.methodInfo() != null) {
            if (isIdentity(mc) && !mc.parameterExpressions().isEmpty()
                && yields(mc.parameterExpressions().getFirst(), target, assigned, seen)) {
                return true;
            }
            return isFluent(mc) && mc.object() != null && !mc.object().isEmpty()
                   && yields(mc.object(), target, assigned, seen);
        }
        return false;
    }

    private void handleParameter(boolean cycleBreakingActive, ParameterInfo pi, MethodLinkedVariables mlv) {
        Value.Immutable imm = analysisHelper.typeImmutable(pi.parameterizedType());
        Bool unmodifiedInMethod;
        if (imm.isImmutable()) {
            unmodifiedInMethod = TRUE;
        } else {
            // a parameter handed to one of our functional parameters is recorded, not marked (PassedFunction): it is
            // still modified -- for SOME function -- only its callers may know better
            boolean throughPassedFunction = !pi.analysis().getOrDefault(PropertyImpl.MODIFIED_THROUGH_PASSED_FUNCTION,
                    ValueImpl.SetOfStringsImpl.EMPTY_SET).set().isEmpty();
            unmodifiedInMethod = ValueImpl.BoolImpl.from(!mlv.modified().contains(pi) && !throughPassedFunction);
            Links links = mlv.ofParameters().get(pi.index());
            if (!links.isEmpty() && unmodifiedInMethod.isTrue()) {
                for (Link link : links) {
                    FieldReference fr;
                    if ((fr = relevantLinkForModification(pi, link)) != null) {
                        FieldReference holder = NO_STORED_HOLDER ? null : storedHolder(fr, pi.methodInfo().typeInfo());
                        if (holder != null) {
                            Bool unmodifiedHolder = holder.fieldInfo().analysis().getOrNull(UNMODIFIED_FIELD,
                                    ValueImpl.BoolImpl.class);
                            if (unmodifiedHolder == null) {
                                unmodifiedInMethod = null;
                                break;
                            }
                            if (unmodifiedHolder.isTrue()) continue;
                        }
                        Bool unmodifiedField = fr.fieldInfo().analysis().getOrNull(UNMODIFIED_FIELD,
                                ValueImpl.BoolImpl.class);
                        if (unmodifiedField == null && !RESPELLED_FIELD_OFF) {
                            FieldInfo declared = declaredField(fr.fieldInfo());
                            if (declared == null) continue;
                            unmodifiedField = declared.analysis().getOrNull(UNMODIFIED_FIELD, ValueImpl.BoolImpl.class);
                        }
                        if (unmodifiedField == null) {
                            unmodifiedInMethod = null;
                            break;
                        } else if (unmodifiedField.isFalse()) {
                            unmodifiedInMethod = FALSE;
                            break;
                        }
                    }
                }
            }
        }
        if (unmodifiedInMethod != null) {
            if (TolerantWrite.setAllowControlledOverwrite(pi.analysis(), UNMODIFIED_PARAMETER, unmodifiedInMethod, pi)) {
                DECIDE.debug("MI: unmodified of parameter {} = {}", pi, unmodifiedInMethod);
                propertyChanges.incrementAndGet();
            }
        } else if (cycleBreakingActive) {
            UNDECIDED.info("MI: Unmodified of parameter {} undecided", pi);
        } else {
            UNDECIDED.debug("MI: Unmodified of parameter {} undecided", pi);
        }
    }

    /*
     #241: a parameter stored in a field of another object that our own field holds ('this.box = new Box(a)', the link
     'a.§m ≡ this.box.lines.§m'). The field the link names is Box.lines, modified by Box's own methods; but its content
     can only change through our field 'box', and when nothing modifies that field's content, nothing modifies the
     parameter through it, as a holder in a local is judged at its call (MethodModification's constructor rule, #218).
     The outermost field of a chain rooted in our own 'this', when it is not the field the link names; null otherwise.
     Gate NOSTOREDHOLDER: the field the link names only, as before.
     */
    private static final boolean NO_STORED_HOLDER = Gate.isSet("NOSTOREDHOLDER");

    private static FieldReference storedHolder(FieldReference fr, TypeInfo owner) {
        FieldReference outer = fr;
        while (outer.scopeVariable() instanceof FieldReference scope) outer = scope;
        if (outer == fr || !(outer.scopeVariable() instanceof This thisVar)) return null;
        TypeInfo thisType = thisVar.typeInfo();
        if (thisType == null || !(thisType.equals(owner) || owner.superTypesExcludingJavaLangObject().contains(thisType))) {
            return null;
        }
        return outer;
    }

    // gate OWNPARTISSTORED: a parameter linked to a part of itself counts as stored in that field (the old rule, A/B)
    private static final boolean OWN_PART_IS_STORED = System.getenv("OWNPARTISSTORED") != null;
    // gate NORESPELLEDFIELD: a field declared nowhere keeps the parameter undecided (the old rule, A/B)
    private static final boolean RESPELLED_FIELD_OFF = System.getenv("NORESPELLEDFIELD") != null;

    /*
    The link engine respells a real field onto the type of the scope it is read through: a Singleton's 'element' read
    through 'EMPTY', an IList, becomes 'IList.element', a fresh field that IList does not declare, and whose
    modification is therefore never decided. Use the field the owner's hierarchy declares under that name; when there
    is none, the field belongs to a subtype, and its modification reaches the parameter through the call that stored
    the parameter in it (guava's ImmutableList.construct, CodeLaser/maddi-mod#72 4a). Null: no such field.
     */
    private static FieldInfo declaredField(FieldInfo fieldInfo) {
        if (Util.virtual(fieldInfo)) return fieldInfo;
        for (TypeInfo t = fieldInfo.owner(); t != null; ) {
            FieldInfo f = t.getFieldByName(fieldInfo.name(), false);
            if (f != null) return f;
            ParameterizedType parent = t.parentClass();
            t = parent == null ? null : parent.typeInfo();
        }
        return null;
    }

    /**
     * The field that holds (part of) the parameter {@code pi} according to {@code link}, one of the parameter's links:
     * when that field is modified, so is the parameter. Shared with the reachability pass (ShadowModificationPass, E3).
     * A link to a part of the parameter itself ('0:n.left.§m ≡ 0:n.right.§m', CodeLaser/maddi-mod#297) says that two
     * parts of the argument share an object, not that the argument is stored in a field: another object's 'right' being
     * modified says nothing about this one.
     */
    public static FieldReference relevantLinkForModification(ParameterInfo pi, Link link) {
        if (!OWN_PART_IS_STORED && pi.equals(Util.parameterPrimaryOrNull(link.to()))) return null;
        if (link.linkNature().isIdenticalTo()
            && Util.isVirtualModification(link.from())
            && Util.isVirtualModification(link.to())
            && Util.firstRealVariable(link.to()) instanceof FieldReference fr) return fr;
        if (LinkNatureImpl.IS_ASSIGNED_TO.equals(link.linkNature())
            && !Util.virtual(link.from())
            && !Util.virtual(link.to()) && link.to() instanceof FieldReference fr) return fr;
        return null;
    }

    private void handleExplicitlyEmptyMethod(MethodInfo methodInfo) {
        // DISPATCHUNION=1: an empty body overridden by modifying methods is no evidence for a call through it
        boolean union = Util.dispatchUnion(methodInfo);
        Bool nonModifying = union && Util.implementationModifies(methodInfo, false) ? FALSE : TRUE;
        if (TolerantWrite.setAllowControlledOverwrite(methodInfo.analysis(), PropertyImpl.NON_MODIFYING_METHOD, nonModifying, methodInfo)) {
            DECIDE.debug("MI: Decide non-modifying of method {} = {}", methodInfo, nonModifying);
            propertyChanges.incrementAndGet();
        }
        if (TolerantWrite.setAllowControlledOverwrite(methodInfo.analysis(), PropertyImpl.INDEPENDENT_METHOD, dispatchUnion(methodInfo, INDEPENDENT), methodInfo)) {
            DECIDE.debug("MI: Decide independent of method {} = independent", methodInfo);
            propertyChanges.incrementAndGet();
        }
        for (ParameterInfo pi : methodInfo.parameters()) {
            Bool unmodified = union && Util.implementationModifiesParameter(methodInfo, pi.index(), false) ? FALSE : TRUE;
            if (TolerantWrite.setAllowControlledOverwrite(pi.analysis(), PropertyImpl.UNMODIFIED_PARAMETER, unmodified, pi)) {
                DECIDE.debug("MI: Decide unmodified of parameter {} = {}", pi, unmodified);
                propertyChanges.incrementAndGet();
            }
            if (TolerantWrite.setAllowControlledOverwrite(pi.analysis(), PropertyImpl.INDEPENDENT_PARAMETER, dispatchUnion(pi, INDEPENDENT), pi)) {
                DECIDE.debug("MI: Decide independent of parameter {} = independent", pi);
                propertyChanges.incrementAndGet();
            }
        }
    }

    private void handleGetterSetter(MethodInfo methodInfo, FieldValue fieldValue) {
        assert !methodInfo.isConstructor();
        // getter, setter
        // DISPATCHUNION=1: a getter overridden by modifying methods is modifying through a call to it
        Bool nonModifying = ValueImpl.BoolImpl.from(!fieldValue.setter()
                && !(Util.dispatchUnion(methodInfo) && Util.implementationModifies(methodInfo, false)));
        if (TolerantWrite.setAllowControlledOverwrite(methodInfo.analysis(), NON_MODIFYING_METHOD, nonModifying, methodInfo)) {
            propertyChanges.incrementAndGet();
        }
        if (fieldValue.setter()
            && TolerantWrite.setAllowControlledOverwrite(methodInfo.analysis(), INDEPENDENT_METHOD, dispatchUnion(methodInfo, INDEPENDENT), methodInfo)) {
            // a setter returns nothing or this (fluent): independent by definition, whatever the field holds, as
            // doIndependentMethod has it for every method. Setters never reached that, and had no verdict at all
            DECIDE.debug("MI: Decide independent of setter {} = independent", methodInfo);
            propertyChanges.incrementAndGet();
        }
        if (fieldValue.setter() && !NO_SETTER_PARAMETER_INDEPENDENCE) setterParameterIndependence(methodInfo);
        ParameterizedType type;
        boolean wholeField;
        ParameterizedType listElement;
        if (fieldValue.hasIndex() && !fieldValue.list()) {
            type = fieldValue.field().type().copyWithOneFewerArrays();
            wholeField = false; // an indexed getter hands out an ELEMENT, not the container
        } else if (fieldValue.hasIndex() && (listElement = listElementType(fieldValue.field().type())) != null) {
            // CodeLaser/maddi-mod#156: so does list.get(i), graded by the list's element type, as the array's
            type = listElement;
            wholeField = false;
        } else {
            type = fieldValue.field().type();
            wholeField = true;
        }
        Independent independentFromType = analysisHelper.typeIndependentFromImmutableOrNull(type);
        if (wholeField) {
            // the getter returns what the field holds, so its dynamic immutability decides as much as the
            // declared type does; see DynamicImmutability
            independentFromType = DynamicImmutability.improve(independentFromType, fieldValue.field());
        }
        if (independentFromType == null) {
            UNDECIDED.debug("MI: Independent of method {} undecided", methodInfo);
        } else if (fieldValue.setter()) {
            handleSetter(methodInfo, fieldValue, independentFromType);
        } else {
            handleGetter(methodInfo, independentFromType);
            if (Culprits.ENABLED && independentFromType.isDependent()) {
                DependentCulprit.writeForGetter(methodInfo, fieldValue.field());
            }
        }
    }

    /*
     #156: E in the field's type seen as a java.util.List<E> (ArrayList<String> gives String, a class extending
     ArrayList<T> its own mapping); null when it cannot be resolved, and the getter is graded by the whole field
     */
    private static ParameterizedType listElementType(ParameterizedType fieldType) {
        TypeInfo typeInfo = fieldType.typeInfo();
        if (typeInfo == null || fieldType.arrays() > 0) return null;
        TypeInfo list = typeInfo.meAndMyRecursiveSuperTypeStream()
                .filter(t -> "java.util.List".equals(t.fullyQualifiedName()))
                .findFirst().orElse(null);
        if (list == null) return null;
        ParameterizedType asList = typeInfo == list ? fieldType : fieldType.concreteSuperType(list.asParameterizedType());
        if (asList == null || asList.parameters().size() != 1) return null;
        return asList.parameters().getFirst();
    }

    private void handleGetter(MethodInfo methodInfo, Independent independentFromType) {
        if (TolerantWrite.setAllowControlledOverwrite(methodInfo.analysis(), INDEPENDENT_METHOD, dispatchUnion(methodInfo, independentFromType), methodInfo)) {
            DECIDE.debug("MI: Decide independent of method {} = {}}", methodInfo, independentFromType);
            propertyChanges.incrementAndGet();
        }
        for (ParameterInfo pi : methodInfo.parameters()) {
            if (TolerantWrite.setAllowControlledOverwrite(pi.analysis(), PropertyImpl.UNMODIFIED_PARAMETER, TRUE, pi)) {
                DECIDE.debug("MI: Decide unmodified of getter parameter: {} = true", pi);
                propertyChanges.incrementAndGet();
            }
            if (TolerantWrite.setAllowControlledOverwrite(pi.analysis(), INDEPENDENT_PARAMETER, dispatchUnion(pi, INDEPENDENT), pi)) {
                DECIDE.debug("MI: Decide @Independent of getter parameter: {} = true", pi);
                propertyChanges.incrementAndGet();
            }
        }
    }

    /*
     A setter stores its value in a field, so it hands the object whatever its argument's type lets through: nothing
     for an int or a String, the hidden content for a type parameter, everything for a List. An index is an int.
     Each parameter is graded by its own type. Setters never reached doIndependent, and no other writer decided their
     parameters: the value stayed undecided in every configuration (the tier ratchet's direction check found it, as
     the pessimistic finish's @Dependent against production's nothing). Gate NOSETTERPARAMINDEPENDENCE.
     */
    private static final boolean NO_SETTER_PARAMETER_INDEPENDENCE = System.getenv("NOSETTERPARAMINDEPENDENCE") != null;

    /*
     An enum's compiler-made methods (maddi's EnumSynthetics: values(), valueOf(String), name()) have no body to
     analyse, and nothing decided their independence, in any configuration (the tier ratchet's direction check). Each
     call of values() makes a new array, so it hands out no more than the constants it holds: graded by the element
     type; valueOf and name() by what they return; a parameter by its own type. Gate NOENUMSYNTHETICINDEPENDENCE.
     */
    private static final boolean NO_ENUM_SYNTHETIC_INDEPENDENCE = System.getenv("NOENUMSYNTHETICINDEPENDENCE") != null;

    private void enumSyntheticIndependence(MethodInfo methodInfo) {
        if (methodInfo.hasReturnValue()) {
            ParameterizedType returned = methodInfo.returnType();
            if (returned.arrays() > 0) returned = returned.copyWithOneFewerArrays();
            Independent independent = analysisHelper.typeIndependentFromImmutableOrNull(returned);
            if (independent == null) {
                UNDECIDED.debug("MI: Independent of enum method {} undecided", methodInfo);
            } else if (TolerantWrite.setAllowControlledOverwrite(methodInfo.analysis(), INDEPENDENT_METHOD,
                    independent, methodInfo)) {
                DECIDE.debug("MI: Decide independent of enum method {} = {}", methodInfo, independent);
                propertyChanges.incrementAndGet();
            }
        }
        setterParameterIndependence(methodInfo);
    }

    private void setterParameterIndependence(MethodInfo methodInfo) {
        for (ParameterInfo pi : methodInfo.parameters()) {
            Independent independent = analysisHelper.typeIndependentFromImmutableOrNull(pi.parameterizedType());
            if (independent == null) {
                UNDECIDED.debug("MI: Independent of setter parameter {} undecided", pi);
            } else if (TolerantWrite.setAllowControlledOverwrite(pi.analysis(), INDEPENDENT_PARAMETER,
                    dispatchUnion(pi, independent), pi)) {
                DECIDE.debug("MI: Decide independent of setter parameter {} = {}", pi, independent);
                propertyChanges.incrementAndGet();
            }
        }
    }

    private void handleSetter(MethodInfo methodInfo, FieldValue fieldValue, Independent independentFromType) {
        if (independentFromType.isIndependent()) {
            // must be unmodified, otherwise, we'll have to wait for a value to come from the field
            for (ParameterInfo pi : methodInfo.parameters()) {
                if (TolerantWrite.setAllowControlledOverwrite(pi.analysis(), PropertyImpl.UNMODIFIED_PARAMETER, TRUE, pi)) {
                    DECIDE.debug("MI: Decide unmodified of parameter because independent: {} = true", pi);
                    propertyChanges.incrementAndGet();
                }
            }
        } else {
            Bool unmodifiedField = fieldValue.field().analysis().getOrNull(UNMODIFIED_FIELD,
                    ValueImpl.BoolImpl.class);
            if (unmodifiedField == null) {
                UNDECIDED.debug("MI: Unmodified of setter parameter of {}", methodInfo);

            } else {
                for (ParameterInfo pi : methodInfo.parameters()) {
                    if (pi.index() == fieldValue.parameterIndexOfIndex()) {
                        if (TolerantWrite.setAllowControlledOverwrite(pi.analysis(), PropertyImpl.UNMODIFIED_PARAMETER, TRUE, pi)) {
                            DECIDE.debug("MI: Decide unmodified of setter index parameter: {} = true", pi);
                            propertyChanges.incrementAndGet();
                        }
                    } else {
                        if (TolerantWrite.setAllowControlledOverwrite(pi.analysis(), PropertyImpl.UNMODIFIED_PARAMETER, unmodifiedField, pi)) {
                            DECIDE.debug("MI: Decide unmodified of setter parameter: {} = {}", pi, unmodifiedField);
                            propertyChanges.incrementAndGet();
                        }
                    }
                }
            }
        }
    }

    /*
constructors: independent
void methods: independent
fluent methods: because we return the same object that the caller already has, no more opportunity to make
    changes is leaked than what as already there. Independent!
accessors: independent directly related to the immutability of the field being returned
normal methods: does a modification to the return value imply any modification in the method's object?
    independent directly related to the immutability of the fields to which the return value links.
 */
    private void doIndependent(boolean cycleBreakingActive, MethodInfo methodInfo, MethodLinkedVariables mlv) {

        Independent independentMethod = doIndependentMethod(methodInfo, mlv, cycleBreakingActive);
        if (independentMethod != null) {
            if (TolerantWrite.setAllowControlledOverwrite(methodInfo.analysis(), PropertyImpl.INDEPENDENT_METHOD, dispatchUnion(methodInfo, independentMethod), methodInfo)) {
                DECIDE.debug("MI: Decide independent of method {} = {}", methodInfo, independentMethod);
                propertyChanges.incrementAndGet();
            }
            if (Culprits.ENABLED && independentMethod.isDependent()) {
                DependentCulprit.writeForMethod(methodInfo, mlv, analysisHelper);
            }
        } else if (cycleBreakingActive) {
            // only break a cycle for a value that never decided: an undecided RE-derivation (a link to a field
            // whose immutability was cleared and not yet re-decided) must not erase a stored honest verdict
            if (methodInfo.analysis().getOrNull(PropertyImpl.INDEPENDENT_METHOD, ValueImpl.IndependentImpl.class) == null
                && TolerantWrite.setAllowControlledOverwrite(methodInfo.analysis(), PropertyImpl.INDEPENDENT_METHOD, dispatchUnion(methodInfo, INDEPENDENT), methodInfo)) {
                propertyChanges.incrementAndGet();
                DECIDE.info("MI: Decide independent of method {} = INDEPENDENT by {}", methodInfo, CYCLE_BREAKING);
            }
        } else {
            UNDECIDED.debug("MI: Independent of method undecided: {}", methodInfo);
        }
        for (ParameterInfo pi : methodInfo.parameters()) {
            Independent independent = withReturned(pi, mlv, doIndependentParameter(pi, mlv, cycleBreakingActive));
            if (independent != null) {
                if (TolerantWrite.setAllowControlledOverwrite(pi.analysis(), PropertyImpl.INDEPENDENT_PARAMETER, dispatchUnion(pi, independent), pi)) {
                    DECIDE.debug("MI: Decide independent of parameter {} = {}", pi, independent);
                    propertyChanges.incrementAndGet();
                }
                if (Culprits.ENABLED && independent.isDependent()) DependentCulprit.writeForParameter(pi, mlv, analysisHelper);
            } else if (cycleBreakingActive) {
                // same rule as the method above: cycle breaking decides the never-decided, it does not overwrite
                if (pi.analysis().getOrNull(PropertyImpl.INDEPENDENT_PARAMETER, ValueImpl.IndependentImpl.class) == null
                    && TolerantWrite.setAllowControlledOverwrite(pi.analysis(), PropertyImpl.INDEPENDENT_PARAMETER, dispatchUnion(pi, INDEPENDENT), pi)) {
                    DECIDE.info("MI: Decide independent of parameter {} = INDEPENDENT by {}", pi, CYCLE_BREAKING);
                    propertyChanges.incrementAndGet();
                }
            } else {
                UNDECIDED.debug("MI: Independent of parameter {} undecided", pi);
            }
        }
    }

    /*
     CodeLaser/maddi-mod#167, #116's counterpart: under the dispatch union (Util.dispatchUnion) a call through a concrete,
     overridable method may reach any of its source overrides, so its independence, and that of each parameter, is its
     own body's AND theirs. An undecided override counts as dependent, as an undecided one counts as modifying in the
     modification union: the first write is the weakest, a later iteration lifts it (TolerantWrite refuses the other
     direction). fernflower's 'Exprent.checkExprTypeBounds() { return null; }'. Gate NODISPATCHINDEPENDENCE.
     */
    private static final boolean NO_DISPATCH_INDEPENDENCE = Gate.isSet("NODISPATCHINDEPENDENCE");

    /*
     A throw-only placeholder (Util.isThrowOnlyPlaceholder) with implementations: every call that completes reaches an
     override, so its independence is theirs, as its modification already is (AbstractMethodAnalyzerImpl). Its own body
     returns nothing and said independent: fernflower's 'Exprent.copy() { throw ... }', whose overrides share a
     list or a MethodDescriptor with the receiver, and 'AssignmentExprent.copy' calling it on 'left' and 'right'
     came out independent too (2c). Gate NOPLACEHOLDERINDEPENDENCE.
     */
    private static final boolean NO_PLACEHOLDER_INDEPENDENCE = Gate.isSet("NOPLACEHOLDERINDEPENDENCE");

    private static boolean foldsIndependence(MethodInfo methodInfo) {
        return Util.dispatchUnion(methodInfo)
               || !NO_PLACEHOLDER_INDEPENDENCE && Util.isThrowOnlyPlaceholder(methodInfo)
                  && Util.unionOverImplementations(methodInfo);
    }

    // An immutable declared type is independent whatever the overrides do (doIndependentMethod/-Parameter's own
    // shortcut); an override without a value (a setter's parameter is never written) falls back to that judgement of
    // its own declared type (independent, or hc), and counts as dependent only when that says so or says nothing.
    private Independent dispatchUnion(MethodInfo methodInfo, Independent own) {
        if (NO_DISPATCH_INDEPENDENCE || own == null || own.isDependent() || !foldsIndependence(methodInfo)
            || methodInfo.noReturnValue() || immutable(methodInfo.returnType())) return own;
        Independent result = own;
        for (MethodInfo implementation : methodInfo.analysis().getOrDefault(PropertyImpl.IMPLEMENTATIONS,
                ValueImpl.SetOfMethodInfoImpl.EMPTY).methodInfoSet()) {
            Independent v = implementation.analysis().getOrNull(PropertyImpl.INDEPENDENT_METHOD,
                    ValueImpl.IndependentImpl.class);
            result = result.min(v != null ? v : fromType(implementation.returnType()));
        }
        return result;
    }

    private Independent dispatchUnion(ParameterInfo pi, Independent own) {
        MethodInfo methodInfo = pi.methodInfo();
        if (NO_DISPATCH_INDEPENDENCE || own == null || own.isDependent() || !foldsIndependence(methodInfo)
            || immutable(pi.parameterizedType())) return own;
        Independent result = own;
        for (MethodInfo implementation : methodInfo.analysis().getOrDefault(PropertyImpl.IMPLEMENTATIONS,
                ValueImpl.SetOfMethodInfoImpl.EMPTY).methodInfoSet()) {
            if (pi.index() >= implementation.parameters().size()) continue;
            ParameterInfo ip = implementation.parameters().get(pi.index());
            Independent v = ip.analysis().getOrNull(PropertyImpl.INDEPENDENT_PARAMETER, ValueImpl.IndependentImpl.class);
            result = result.min(v != null ? v : fromType(ip.parameterizedType()));
        }
        return result;
    }

    // what the declared type alone says (immutable: independent, immutable with hidden content: independent hc), the
    // judgement of a getter or setter; dependent when it says nothing
    private Independent fromType(ParameterizedType type) {
        Independent v = type == null ? null : analysisHelper.typeIndependentFromImmutableOrNull(type);
        return Objects.requireNonNullElse(v, DEPENDENT);
    }

    /*
     CodeLaser/maddi-mod#31, as #116 and #167: under the dispatch union a call through a concrete, overridable method may
     reach any of its source overrides, so it is @Fluent (@Identity) only when its own body and every override's are.
     A call site aliases the result to the receiver (the argument): 'interface RT { default RT solve(C c) { return
     this; } }' overridden by one that sometimes returns another object is not fluent. An undecided override counts
     as not, the weakest; a later iteration lifts it (Bool goes from false to true only). Gate NODISPATCHFLUENT.
     A fluent setter keeps the value prep (GetSetHelper) wrote.
     */
    private static final boolean NO_DISPATCH_FLUENT = Gate.isSet("NODISPATCHFLUENT");

    /*
     The own body's value before the fold. A non-virtual call ('super.m(..)', 'I.super.m(..)') reaches only that body;
     reading the union there closes a cycle that stays false: javaparser's 'MethodDeclaration.setName' is
     'return super.setName(name)', an override of 'CallableDeclaration.setName', which returns this. A method not seen
     yet in this analysis (a seeded run) falls back to the stored value, the union: never more optimistic.
     */
    private final Map<MethodInfo, Boolean> ownFluent = new ConcurrentHashMap<>();
    private final Map<MethodInfo, Boolean> ownIdentity = new ConcurrentHashMap<>();

    private boolean isFluent(MethodCall mc) {
        Boolean own = nonVirtual(mc) ? ownFluent.get(mc.methodInfo()) : null;
        return own != null ? own : mc.methodInfo().isFluent();
    }

    private boolean isIdentity(MethodCall mc) {
        Boolean own = nonVirtual(mc) ? ownIdentity.get(mc.methodInfo()) : null;
        return own != null ? own : mc.methodInfo().isIdentity();
    }

    private static boolean nonVirtual(MethodCall mc) {
        return mc.object() instanceof VariableExpression ve && ve.variable() instanceof This t && t.writeSuper();
    }

    private static boolean dispatchUnion(MethodInfo methodInfo, Property property, boolean own) {
        if (NO_DISPATCH_FLUENT || !own || !Util.dispatchUnion(methodInfo)) return own;
        for (MethodInfo implementation : methodInfo.analysis().getOrDefault(PropertyImpl.IMPLEMENTATIONS,
                ValueImpl.SetOfMethodInfoImpl.EMPTY).methodInfoSet()) {
            if (!implementation.analysis().getOrDefault(property, ValueImpl.BoolImpl.FALSE).isTrue()) return false;
        }
        return true;
    }

    private boolean immutable(ParameterizedType type) {
        return type != null && analysisHelper.typeImmutable(type).isImmutable();
    }

    private static final boolean NO_SOURCE_RETURNED_PARAMETER = Gate.isSet("NOSOURCERETURNEDPARAMETER");

    /*
     #237: a method that may return its parameter ('list = defaultValue; .. return list') says so in its links
     ('getList ← 1:defaultValue'), and a caller in the same run reads them; the hint composed from this analysis did
     not, because the independence of the parameter is computed against the fields only. The parameter's value now
     carries the entry the hint's '@Independent(dependentReturnValue = true)' stands for (-1 → 0). Its level is kept:
     what the parameter shares with the object does not change. Gate NOSOURCERETURNEDPARAMETER.
     */
    private Independent withReturned(ParameterInfo pi, MethodLinkedVariables mlv, Independent independent) {
        if (independent == null || NO_SOURCE_RETURNED_PARAMETER || mlv.ofReturnValue() == null
            || !pi.methodInfo().hasReturnValue() || independent.linkToParametersReturnValue().containsKey(-1)
            // a primitive or a String cannot be modified through the result (#306)
            || RETURNED_PART && pi.parameterizedType().isPrimitiveStringClass()
            // a DEPENDENT value whose only entry is the return value reads, as a hint does, "dependent ONLY on the
            // return value" (ShallowMethodLinkComputer: no link into this). A parameter dependent on the fields as
            // well keeps its plain DEPENDENT: an abstract filler whose overrides add the receiver's parts to the
            // returned list lost 'l.§m ≡ this.§m' (TestAbstractFillerIndependence)
            || independent.isDependent()) {
            return independent;
        }
        boolean returned = false;
        for (Link link : mlv.ofReturnValue()) {
            LinkNature nature = link.linkNature();
            if ((pi.equals(link.to()) || RETURNED_PART && isMutablePartOf(pi, link.to()))
                && link.from().equals(mlv.ofReturnValue().primary())
                && (nature == LinkNatureImpl.IS_ASSIGNED_FROM || nature == LinkNatureImpl.MAY_BE_SAME
                    || nature.isIdenticalTo())) {
                returned = true;
                break;
            }
        }
        if (!returned) return independent;
        Map<Integer, Integer> map = new HashMap<>(independent.linkToParametersReturnValue());
        map.put(-1, 0);
        return new ValueImpl.IndependentImpl(levelOf(independent), Map.copyOf(map), independent.dependentMethods());
    }

    /*
     #306, on by default, opt-out NORETURNEDPART: 'return f.next' returns a part of f, and what modifies the result modifies f, as
     with 'return f'. Not a virtual field (content, which the level describes), nor a part that cannot be modified.
     */
    static final boolean RETURNED_PART = !Gate.isSet("NORETURNEDPART");

    private boolean isMutablePartOf(ParameterInfo pi, Variable part) {
        return !pi.equals(part) && pi.equals(Util.primary(part)) && !Util.virtual(part)
               && !analysisHelper.typeImmutable(part.parameterizedType()).isAtLeastImmutableHC();
    }

    private static int levelOf(Independent independent) {
        return independent.isIndependent() ? 2 : independent.isDependent() ? 0 : 1;
    }

    private Independent doIndependentParameter(ParameterInfo pi, MethodLinkedVariables mlv,
                                               boolean cycleBreakingActive) {
        boolean typeIsImmutable = analysisHelper.typeImmutable(pi.parameterizedType()).isImmutable();
        if (typeIsImmutable) return INDEPENDENT;
        if (pi.methodInfo().isAbstract() || pi.methodInfo().methodBody().isEmpty()) return DEPENDENT;
        assert pi.index() < mlv.ofParameters().size();
        Links links = mlv.ofParameters().get(pi.index());
        if (ownershipFeed != null && ownershipFeed.fieldOf(pi) != null) {
            // handed over into an owned field (the ownership round's feed): the link to that field, or to its
            // modification face, keeps the caller's object, which the caller no longer holds; content links count
            List<Link> rest = new ArrayList<>();
            for (Link link : links) {
                if (!ownershipFeed.isItsField(pi, link.to())) rest.add(link);
            }
            if (rest.size() < links.size()) {
                // what the object contains, the caller may still hold: the elements' independence in the link's place
                Independent content = io.codelaser.maddi.modification.analyzer.ownership.OwnershipFeed
                        .contentIndependence(ownershipFeed.fieldOf(pi), analysisHelper);
                if (content == null) content = cycleBreakingActive && CB_METHOD_PESSIMISM ? DEPENDENT : null;
                if (content == null) return null;
                Independent worst = worstLinkToFields(rest, pi.methodInfo(), cycleBreakingActive);
                return worst == null ? null : worst.min(content);
            }
        }
        Independent worst = worstLinkToFields(links, pi.methodInfo(), cycleBreakingActive);
        return FUNCTION_ARGUMENT_INDEPENDENCE ? handedToFunction(pi, links, worst, cycleBreakingActive) : worst;
    }

    /*
     CodeLaser/maddi-mod#328, gate NOFUNCTIONARGUMENTINDEPENDENCE, the book's §080: a function that the method applies to
     a part of the object sees that part, as the caller of a getter does. 'void visit(Consumer<T> c) { c.accept(this.t); }'
     exposes hidden content to c, which is @Independent(hc=true); 'c.accept(this.list)' makes c @Dependent. The link
     'c ↗ $_afi' leads to the application, which knows its arguments.
     */
    private static final boolean FUNCTION_ARGUMENT_INDEPENDENCE = !Gate.isSet("NOFUNCTIONARGUMENTINDEPENDENCE");

    private Independent handedToFunction(ParameterInfo pi, Links links, Independent own, boolean cycleBreakingActive) {
        Independent result = own;
        boolean undecided = own == null;
        for (Link link : links) {
            if (!(link.to() instanceof AppliedFunction applied)
                || !pi.equals(applied.sourceOfFunctionalInterface())) continue;
            for (Links ofArgument : applied.linksOfArguments()) {
                if (immutable(ofArgument.primary().parameterizedType())) continue;
                List<Link> all = new ArrayList<>();
                ofArgument.forEach(all::add);
                if (ofArgument.primary() instanceof LocalVariable) {
                    // 'for (T t : this.list) c.accept(t);': the loop's variable data knows where t comes from
                    linksInBody(pi.methodInfo(), ofArgument.primary(), all);
                } else {
                    // the argument itself, 'c.accept(this.t)', has no link to itself
                    all.add(new LinksImpl.LinkImpl(ofArgument.primary(), LinkNatureImpl.IS_ASSIGNED_FROM,
                            ofArgument.primary(), false, false));
                }
                Independent ofThis = worstLinkToFields(all, pi.methodInfo(), cycleBreakingActive);
                if (ofThis == null) {
                    undecided = true;
                } else {
                    result = result == null ? ofThis : result.min(ofThis);
                }
            }
        }
        // dependent, whatever is still undecided
        return undecided && (result == null || !result.isDependent()) ? null : result;
    }

    private static void linksInBody(MethodInfo methodInfo, Variable local, List<Link> links) {
        for (Statement statement : FieldAnalyzerImpl.endsOfAllBlocks(methodInfo)) {
            VariableData vd = VariableDataImpl.of(statement);
            VariableInfoContainer vic = vd == null ? null : vd.variableInfoContainerOrNull(local.fullyQualifiedName());
            Links ofLocal = vic == null ? null : vic.best().linkedVariables();
            if (ofLocal != null) ofLocal.forEach(links::add);
        }
    }

    private Independent doIndependentMethod(MethodInfo methodInfo, MethodLinkedVariables mlv,
                                            boolean cycleBreakingActive) {
        if (methodInfo.isConstructor() || methodInfo.noReturnValue()) return INDEPENDENT;
        assert !methodInfo.isAbstract() : "Code only called when there is a method body";
        boolean fluent = methodInfo.analysis().getOrDefault(FLUENT_METHOD, FALSE).isTrue();
        if (fluent) return INDEPENDENT;
        boolean typeIsImmutable = analysisHelper.typeImmutable(methodInfo.returnType()).isImmutable();
        if (typeIsImmutable) return INDEPENDENT;
        Independent worst = worstLinkToFields(mlv.ofReturnValue(), methodInfo, cycleBreakingActive);
        if (worst != null && worst.isDependent()) return worst;
        for (ParameterizedType type : returnedCapturedLocals(methodInfo)) {
            Immutable immutable = analysisHelper.typeImmutableNullIfUndecided(type);
            if (immutable == null) {
                if (cycleBreakingActive && CB_METHOD_PESSIMISM) return DEPENDENT;
                worst = null;
            } else if (immutable.isMutable()) {
                return DEPENDENT;
            } else if (immutable.isImmutableHC() && worst != null) {
                worst = worst.min(INDEPENDENT_HC);
            }
        }
        if (worst == null) return null;
        return withDependentExceptions(methodInfo, mlv.ofReturnValue(), worst);
    }

    private static final boolean NO_CAPTURED_LOCAL = Gate.isSet("NOCAPTUREDLOCAL");

    /*
     The types of the enclosing method's local variables that a method of an anonymous or local class, or a lambda,
     returns as they are: 'ExecutorService delegate = ..; new ForwardingExecutorService() { delegate() { return delegate; } }'
     (guava). The captured variable is the object's state, as a captured parameter is (LinkToField.isCaptured,
     CodeLaser/maddi-mod#39), but the links stop at it: the result came out independent, and through the abstract
     delegate(), shutdown() non-modifying (seen with CodeLaser/maddi-mod#313). Not covered: a part of the captured
     object ('return local.items()'). Gate NOCAPTUREDLOCAL.
     */
    private static List<ParameterizedType> returnedCapturedLocals(MethodInfo methodInfo) {
        if (NO_CAPTURED_LOCAL) return List.of();
        MethodInfo enclosing = methodInfo.typeInfo().nearestEnclosingMethod();
        if (enclosing == null) return List.of();
        List<LocalVariable> returned = new ArrayList<>();
        methodInfo.methodBody().visit(e -> {
            if (e instanceof Lambda || e instanceof ConstructorCall cc && cc.anonymousClass() != null) return false;
            if (e instanceof ReturnStatement rs) collectLocals(rs.expression(), returned);
            return true;
        });
        if (returned.isEmpty()) return List.of();
        Set<Object> own = declaredLocals(methodInfo);
        Set<Object> outer = new HashSet<>();
        for (MethodInfo m = enclosing; m != null; m = m.typeInfo().nearestEnclosingMethod()) outer.addAll(declaredLocals(m));
        return returned.stream().filter(lv -> outer.contains(lv.declarationId()) && !own.contains(lv.declarationId()))
                .map(LocalVariable::parameterizedType).toList();
    }

    private static void collectLocals(Expression expression, List<LocalVariable> locals) {
        switch (expression) {
            case EnclosedExpression ee -> collectLocals(ee.inner(), locals);
            case Cast cast -> collectLocals(cast.expression(), locals);
            case InlineConditional ic -> {
                collectLocals(ic.ifTrue(), locals);
                collectLocals(ic.ifFalse(), locals);
            }
            case VariableExpression ve when ve.variable() instanceof LocalVariable lv -> locals.add(lv);
            case null, default -> {
            }
        }
    }

    private static Set<Object> declaredLocals(MethodInfo methodInfo) {
        Set<Object> declared = new HashSet<>();
        if (methodInfo.methodBody() != null) {
            methodInfo.methodBody().visit(e -> {
                if (e instanceof LocalVariableCreation lvc) lvc.localVariableStream().forEach(lv -> declared.add(lv.declarationId()));
                return true;
            });
        }
        return declared;
    }

    /*
    'return new Iter()' of an inner class whose remove() modifies the outer instance carries
    'method.§m ☷{remove} this.§m' (ExpressionVisitor.linkInnerClassToOuterInstance): the returned object is independent
    of this object except through those methods -- the computed form of @Independent(hc = true, except = "remove").
     */
    private static Independent withDependentExceptions(MethodInfo methodInfo, Links ofReturnValue, Independent worst) {
        Set<MethodInfo> exceptions = new HashSet<>();
        for (Link link : ofReturnValue) {
            if (!link.linkNature().pass().isEmpty()
                && Util.isVirtualModification(link.from()) && Util.isVirtualModification(link.to())
                && Util.firstRealVariable(link.to()) instanceof This thisVar
                && thisVar.typeInfo() == methodInfo.typeInfo()) {
                exceptions.addAll(link.linkNature().pass());
            }
        }
        if (exceptions.isEmpty()) return worst;
        // state them on the DECLARED return type, as @Independent(except = "remove") does (the pass set also holds
        // the inner class's own overriding methods, which a caller of the declared type never names)
        TypeInfo returnType = methodInfo.returnType().bestTypeInfo();
        if (returnType != null) {
            Set<MethodInfo> onReturnType = new HashSet<>();
            for (MethodInfo m : exceptions) {
                if (m.typeInfo() == returnType || returnType.superTypesExcludingJavaLangObject().contains(m.typeInfo())) {
                    onReturnType.add(m);
                }
            }
            if (!onReturnType.isEmpty()) exceptions = onReturnType;
        }
        List<MethodInfo> sorted = exceptions.stream()
                .sorted(InfoOrder.INSTANCE).toList();
        return new ValueImpl.IndependentImpl(worst.isIndependent() ? 2 : 1, Map.of(), sorted);
    }

    /**
     * {@code null} = undecided: some link reaches a field of the instance whose immutability is not yet known.
     * Deciding on such a sample froze whichever transient the iteration order happened to serve (empty links →
     * INDEPENDENT, cleared-not-yet-rederived field type → MUTABLE default → DEPENDENT): the composed-dogfood
     * hc↔FF fork of the statement family. A decided MUTABLE still concludes DEPENDENT immediately — the bottom
     * dominates whatever the undecided links might become.
     * <p>
     * Under cycle breaking, an undecided field counts as MUTABLE: the result is DEPENDENT where a link reaches one,
     * and unchanged where none does. Undecided, the method's (parameter's) value was written INDEPENDENT outright,
     * and a cold run settled above what a seeded run, with the fields decided, computes (fernflower's
     * Statement.findObject, VarVersionsProcessor.getVarType, setVarType's parameter); the early cutoff fell back.
     * NOCBMETHODPESSIMISM restores the old behaviour.
     */
    private Independent worstLinkToFields(Iterable<Link> links, MethodInfo methodInfo, boolean cycleBreakingActive) {
        boolean immutableHc = false;
        boolean undecided = false;
        for (Link link : links) {
            Immutable fieldImmutable = LinkToField.immutableOfLinkedField(link, methodInfo, analysisHelper);
            if (SelfSharing.ENABLED && (fieldImmutable == null || fieldImmutable.isMutable())) {
                ParameterizedType reached = LinkToField.reachedFieldType(link, methodInfo);
                if (reached != null
                    && SelfSharing.immutableButForItself(reached, methodInfo.typeInfo(), analysisHelper,
                        contractResolution)) {
                    immutableHc = true;
                    continue;
                }
            }
            if (fieldImmutable == null) {
                if (LinkToField.reachesJudgeableField(link, methodInfo)) undecided = true;
            } else {
                if (fieldImmutable.isMutable()) return DEPENDENT;
                if (fieldImmutable.isImmutableHC()) immutableHc = true;
            }
        }
        if (undecided) return cycleBreakingActive && CB_METHOD_PESSIMISM ? DEPENDENT : null;
        return immutableHc ? INDEPENDENT_HC : INDEPENDENT;
    }


    private void fromNonFinalFieldToParameter(TypeInfo typeInfo) {
       /*   FIXME   Map<ParameterInfo, StaticValues> svMapParameters = collectReverseFromNonFinalFieldsToParameters(typeInfo);
            svMapParameters.forEach((pi, sv) -> {
                if (!pi.analysis().haveAnalyzedValueFor(STATIC_VALUES_PARAMETER)) {
                    TolerantWrite.setOnce(pi.analysis(), STATIC_VALUES_PARAMETER, sv, pi);
                }
                if (sv.expression() instanceof VariableExpression ve && ve.variable() instanceof FieldReference fr && fr.scopeIsThis()) {
                    if (!pi.analysis().haveAnalyzedValueFor(PARAMETER_ASSIGNED_TO_FIELD)) {
                        TolerantWrite.setOnce(pi.analysis(), PARAMETER_ASSIGNED_TO_FIELD, new ValueImpl.AssignedToFieldImpl(Set.of(fr.fieldInfo())), pi);
                    }
                }
            });
        }

        private Map<ParameterInfo, StaticValues> collectReverseFromNonFinalFieldsToParameters(TypeInfo typeInfo) {
            Map<ParameterInfo, StaticValues> svMapParameters = new HashMap<>();
            typeInfo.fields()
                    .stream()
                    .filter(f -> !f.isPropertyFinal())
                    .forEach(fieldInfo -> {
                        StaticValues sv = fieldInfo.analysis().getOrNull(STATIC_VALUES_FIELD, StaticValuesImpl.class);
                        if (sv != null
                            && sv.expression() instanceof VariableExpression ve
                            && ve.variable() instanceof ParameterInfo pi) {
                            VariableExpression reverseVe = runtime.newVariableExpressionBuilder()
                                    .setVariable(runtime.newFieldReference(fieldInfo))
                                    .setSource(pi.source())
                                    .build();
                            StaticValues reverse = StaticValuesImpl.of(reverseVe);
                            StaticValues prev = svMapParameters.put(pi, reverse);
                            if (prev != null && !prev.equals(sv)) throw new UnsupportedOperationException("TODO");
                        } else {
                            // FIXME waitFor
                        }
                    });
            return svMapParameters;*/
    }
}

