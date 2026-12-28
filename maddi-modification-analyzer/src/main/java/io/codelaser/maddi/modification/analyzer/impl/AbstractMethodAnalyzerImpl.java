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

import io.codelaser.maddi.modification.prepwork.MethodReferenceImplementation;
import io.codelaser.maddi.modification.prepwork.Util;
import static io.codelaser.maddi.cst.impl.analysis.PropertyImpl.*;
import static io.codelaser.maddi.cst.impl.analysis.ValueImpl.BoolImpl.FALSE;
import static io.codelaser.maddi.cst.impl.analysis.ValueImpl.BoolImpl.TRUE;
import static io.codelaser.maddi.cst.impl.analysis.ValueImpl.IndependentImpl.DEPENDENT;
import static io.codelaser.maddi.cst.impl.analysis.ValueImpl.IndependentImpl.INDEPENDENT;

import java.util.*;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import io.codelaser.maddi.cst.api.analysis.Message;
import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.modification.common.AnalysisHelper;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.LinkComputerImpl;
import io.codelaser.maddi.modification.link.impl.PassedFunction;
import io.codelaser.maddi.cst.api.expression.BinaryOperator;
import io.codelaser.maddi.cst.api.expression.Expression;
import io.codelaser.maddi.cst.api.expression.InlineConditional;
import io.codelaser.maddi.cst.api.expression.Lambda;
import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.expression.VariableExpression;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.statement.ReturnStatement;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.This;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.AbstractMethodAnalyzer;
import io.codelaser.maddi.modification.analyzer.IteratingAnalyzer;
import io.codelaser.maddi.modification.common.defaults.ShallowMethodAnalyzer;
import io.codelaser.maddi.modification.common.util.TolerantWrite;

public class AbstractMethodAnalyzerImpl extends CommonAnalyzerImpl implements AbstractMethodAnalyzer {

    private final EventualCluster eventualCluster;
    private final ContractResolution contractResolution;
    // maddi-mod#272: re-derives a source abstract method's type-derived values every pass; null in unit tests
    private final ShallowMethodAnalyzer shallowMethodAnalyzer;

    public AbstractMethodAnalyzerImpl(IteratingAnalyzer.Configuration configuration, AtomicInteger propertiesChanged,
                                      List<Message> analyzerMessages, EventualCluster eventualCluster,
                                      ContractResolution contractResolution) {
        this(configuration, propertiesChanged, analyzerMessages, eventualCluster, contractResolution, null);
    }

    public AbstractMethodAnalyzerImpl(IteratingAnalyzer.Configuration configuration, AtomicInteger propertiesChanged,
                                      List<Message> analyzerMessages, EventualCluster eventualCluster,
                                      ContractResolution contractResolution,
                                      ShallowMethodAnalyzer shallowMethodAnalyzer) {
        super(configuration, propertiesChanged, analyzerMessages);
        this.eventualCluster = eventualCluster;
        this.contractResolution = contractResolution;
        this.shallowMethodAnalyzer = shallowMethodAnalyzer;
    }

    private static final boolean IMPLLESS_FIRST_PASS_ONLY = System.getenv("NOIMPLLESSEVERYPASS") != null;

    @Override
    public void go(boolean firstIteration, List<MethodInfo> abstractMethods) {
        for (MethodInfo methodInfo : abstractMethods) {
            io.codelaser.maddi.cst.impl.analysis.AnalysisAccessRecorder.Recording unit = DerivedScopeMeasure.begin();
            boolean done = false;
            try {
                goMethod(firstIteration, methodInfo);
                done = true;
            } finally {
                DerivedScopeMeasure.end(unit, 'A', methodInfo, done);
            }
        }
    }

    private void goMethod(boolean firstIteration, MethodInfo methodInfo) {
        {
            Value.SetOfMethodInfo implementations = methodInfo.analysis().getOrDefault(IMPLEMENTATIONS,
                    ValueImpl.SetOfMethodInfoImpl.EMPTY);
            boolean queryByContract = isObjectQueryRedeclaration(methodInfo);
            if (shallowMethodAnalyzer != null) {
                // maddi-mod#272: before the defaults below, which write only what is absent
                int n = shallowMethodAnalyzer.rederiveTypeDerived(methodInfo, implementations.isEmpty());
                if (n > 0) propertyChanges.addAndGet(n);
            }
            if (queryByContract) {
                // maddi-mod#124: no fold over the implementations; the empty fold is TRUE
                for (ParameterInfo pi : methodInfo.parameters()) {
                    unmodified(List.of(), pi);
                    structurallyUnmodified(List.of(), pi);
                }
                methodNonModifying(List.of(), methodInfo);
                methodStructurallyNonModifying(List.of(), methodInfo);
            }
            boolean methodReferences = methodInfo.isAbstract() && MethodReferenceImplementation.any(methodInfo);
            if (implementations.isEmpty() && methodReferences) {
                // CodeLaser/maddi-mod#282: implemented by method references only. Modification and independence fold
                // over them (mapped onto the targets' parameters); the rest is as without implementations
                for (ParameterInfo pi : methodInfo.parameters()) {
                    if (!queryByContract) {
                        unmodified(List.of(), pi);
                        structurallyUnmodified(List.of(), pi);
                    }
                    independent(List.of(), pi);
                }
                if (!queryByContract) {
                    methodNonModifying(List.of(), methodInfo);
                    methodStructurallyNonModifying(List.of(), methodInfo);
                }
                methodIndependent(List.of(), methodInfo);
                if (!methodInfo.analysis().haveAnalyzedValueFor(IMMUTABLE_METHOD)) {
                    TolerantWrite.setOnce(methodInfo.analysis(), IMMUTABLE_METHOD, ValueImpl.ImmutableImpl.IMMUTABLE,
                            methodInfo);
                    propertyChanges.incrementAndGet();
                }
            } else if (implementations.isEmpty()) {
                // every pass, not only the first: it writes only what is absent, and the reachability pass's
                // re-derivation (IteratingAnalyzerImpl.clearDerivedFamily) clears the independence family after the
                // first pass; written once, an abstract method without implementations, and its interface, stayed
                // undecided in production (the tier ratchet's direction check). Gate NOIMPLLESSEVERYPASS.
                if (firstIteration || !IMPLLESS_FIRST_PASS_ONLY) doMethodWithoutImplementation(methodInfo);
            } else if (!methodInfo.isAbstract()) {
                // a throw-only placeholder (Util.isThrowOnlyPlaceholder): MODIFICATION is the union here; its
                // independence is folded where its body's is written (TypeModIndyAnalyzerImpl.foldsIndependence);
                // its body keeps deciding downcasts and the eventual properties
                Iterable<MethodInfo> concreteImplementations = implementations.methodInfoSet();
                if (!queryByContract) {
                    for (ParameterInfo pi : methodInfo.parameters()) {
                        boolean byFunction = passedFunctionEntries(concreteImplementations, pi);
                        unmodified(concreteImplementations, pi, byFunction);
                        structurallyUnmodified(concreteImplementations, pi);
                    }
                    methodNonModifying(concreteImplementations, methodInfo);
                    methodStructurallyNonModifying(concreteImplementations, methodInfo);
                }
                methodUnmodifiableView(concreteImplementations, methodInfo);
            } else {
                Iterable<MethodInfo> concreteImplementations = implementations.methodInfoSet();
                for (ParameterInfo pi : methodInfo.parameters()) {
                    if (!queryByContract) {
                        boolean byFunction = passedFunctionEntries(concreteImplementations, pi);
                        unmodified(concreteImplementations, pi, byFunction);
                        structurallyUnmodified(concreteImplementations, pi);
                    }
                    independent(concreteImplementations, pi);
                    collectDowncast(concreteImplementations, pi);
                    if (EventualCluster.ENABLED) parameterEventuallyUnmodified(concreteImplementations, pi);
                }
                if (!queryByContract) {
                    methodNonModifying(concreteImplementations, methodInfo);
                    methodStructurallyNonModifying(concreteImplementations, methodInfo);
                }
                methodUnmodifiableView(concreteImplementations, methodInfo);
                methodIndependent(concreteImplementations, methodInfo);
                methodFluent(concreteImplementations, methodInfo);
                methodEventual(concreteImplementations, methodInfo);
                methodEventuallyNonModifying(concreteImplementations, methodInfo);
            }
        }
    }

    /**
     * maddi-mod#124, CodeLaser/maddi#208: a bodiless re-declaration of {@code equals(Object)}, {@code hashCode()},
     * {@code toString()} or {@code compareTo(T)} takes the contract of the method it re-declares: a query that leaves
     * its receiver and its argument unmodified. Folding over the implementations instead made guava's
     * {@code Function.equals} modifying, and #116's dispatch union carried that into every equals family that calls
     * it. An implementation whose body does modify keeps that verdict on itself; the memo idiom that was the usual
     * reason ({@code if (hash == 0) hash = ...}) is no modification any more (prepwork's {@code LazyCacheField}).
     */
    public static boolean isObjectQueryRedeclaration(MethodInfo methodInfo) {
        if (!methodInfo.isAbstract() || methodInfo.isStatic()) return false;
        int n = methodInfo.parameters().size();
        return switch (methodInfo.name()) {
            case "equals" -> n == 1 && methodInfo.parameters().getFirst().parameterizedType().isJavaLangObject()
                             && methodInfo.returnType().isBooleanOrBoxedBoolean();
            case "hashCode" -> n == 0 && methodInfo.returnType().isInt();
            case "toString" -> n == 0 && methodInfo.returnType().isJavaLangString();
            case "compareTo" -> n == 1 && methodInfo.returnType().isInt();
            default -> false;
        };
    }

    /*
     CodeLaser/maddi-mod#326, gate NOIMPLLESSBYTYPE: what a method without implementations hands out may be the object's, as an
     implementation to come may modify the object (#168). The return type says how much, as ShallowMethodAnalyzer has it
     for a library method: 'T get()' hands out hidden content, 'List<String> list()' accessible content. As
     @Independent, 'v.get().add("x")' was not a modification of v.
     Null: the return type's immutability is still undecided
     */
    private static final boolean IMPLLESS_BY_TYPE = !Gate.isSet("NOIMPLLESSBYTYPE");
    private final AnalysisHelper analysisHelper = new AnalysisHelper();

    private Value.Independent independentByReturnType(MethodInfo methodInfo) {
        if (methodInfo.isVoid() || methodInfo.typeInfo().isAnnotation()) return INDEPENDENT;
        Value.Immutable immutable = analysisHelper.typeImmutableNullIfUndecided(methodInfo.returnType());
        if (immutable != null && (immutable.isAtLeastImmutableHC() || !sourceInterface(methodInfo.returnType()))) {
            return immutable.toCorrespondingIndependent();
        }
        Boolean circle = immutableInCircle(methodInfo.returnType(), new HashSet<>());
        return circle == null ? null : circle ? ValueImpl.IndependentImpl.INDEPENDENT_HC : DEPENDENT;
    }

    /*
     'interface Node { Node next(); }': Node is immutable if next() is independent, which it is if Node is immutable. As
     with an implementation, nothing in the circle says otherwise: immutable, unless one of its interfaces has a method
     that is modifying, is a setter (@GetSet: the type is @Mutable, whatever the method's own verdict), or hands out
     something mutable. A verdict below @Immutable(hc=true) does not settle it: the first
     pass gives one to a type whose methods are undecided, which goes up later.
     Null: something outside the circle is undecided
     */
    private static boolean sourceInterface(ParameterizedType type) {
        TypeInfo typeInfo = type.bestTypeInfo();
        return type.arrays() == 0 && type.pointers() == 0 && typeInfo != null && typeInfo.isInterface()
               && !typeInfo.compilationUnit().externalLibrary();
    }

    private Boolean immutableInCircle(ParameterizedType type, Set<TypeInfo> circle) {
        Value.Immutable decided = analysisHelper.typeImmutableNullIfUndecided(type);
        if (decided != null && decided.isAtLeastImmutableHC()) return true;
        if (!sourceInterface(type)) return decided == null ? null : Boolean.FALSE;
        TypeInfo typeInfo = type.bestTypeInfo();
        Boolean result = true;
        for (ParameterizedType argument : type.parameters()) {
            result = and(result, immutableInCircle(argument, circle));
        }
        if (!circle.add(typeInfo)) return result;
        for (ParameterizedType superInterface : typeInfo.interfacesImplemented()) {
            result = and(result, immutableInCircle(superInterface, circle));
        }
        for (MethodInfo methodInfo : typeInfo.methods()) {
            if (methodInfo.isStatic()) continue;
            if (methodInfo.getSetField() != null && methodInfo.getSetField().setter()) return false;
            Value.Bool nonModifying = methodInfo.analysis().getOrNull(NON_MODIFYING_METHOD, ValueImpl.BoolImpl.class);
            result = and(result, nonModifying == null ? null : nonModifying.isTrue());
            if (methodInfo.isVoid()) continue;
            Value.Independent independent = methodInfo.analysis().getOrNull(INDEPENDENT_METHOD,
                    ValueImpl.IndependentImpl.class);
            boolean withoutImplementation = methodInfo.isAbstract() && !MethodReferenceImplementation.any(methodInfo)
                    && methodInfo.analysis().getOrDefault(IMPLEMENTATIONS, ValueImpl.SetOfMethodInfoImpl.EMPTY).isEmpty();
            result = and(result, withoutImplementation ? handsOutNothingMutable(methodInfo, circle)
                    : independent == null ? null : Boolean.valueOf(!independent.isDependent()));
        }
        return result;
    }

    private Boolean handsOutNothingMutable(MethodInfo methodInfo, Set<TypeInfo> circle) {
        if (contractResolution.resolve(methodInfo, INDEPENDENT_METHOD).decided()) {
            return !methodInfo.analysis().getOrDefault(INDEPENDENT_METHOD, DEPENDENT).isDependent();
        }
        return immutableInCircle(methodInfo.returnType(), circle);
    }

    // false decides, whatever is undecided
    private static Boolean and(Boolean a, Boolean b) {
        if (Boolean.FALSE.equals(a) || Boolean.FALSE.equals(b)) return false;
        return a == null || b == null ? null : Boolean.TRUE;
    }

    // no implementation means we can completely ignore it
    private void doMethodWithoutImplementation(MethodInfo methodInfo) {
        if (methodInfo.typeInfo().isAnnotation()) {
            // an annotation interface's members are attribute accessors: they modify nothing. Left undecided, the
            // reachability pass took them as undecided abstract callees, so modifying, and with them every method
            // that reads an annotation attribute (TestAnnotationMembers)
            for (var property : List.of(NON_MODIFYING_METHOD, STRUCTURALLY_NON_MODIFYING_METHOD)) {
                if (!methodInfo.analysis().haveAnalyzedValueFor(property)) {
                    TolerantWrite.setOnce(methodInfo.analysis(), property, TRUE, methodInfo);
                    DECIDE.debug("AMA: Decide non-modifying annotation member {}", methodInfo);
                    propertyChanges.incrementAndGet();
                }
            }
        }
        if (IMPLLESS_BY_TYPE) {
            if (!contractResolution.resolve(methodInfo, INDEPENDENT_METHOD).decided()) {
                // every pass: the return type's verdict may still go up
                Value.Independent independent = independentByReturnType(methodInfo);
                if (independent == null) {
                    UNDECIDED.debug("AMA: Undecided independent method without implementations {}", methodInfo);
                } else if (TolerantWrite.setAllowControlledOverwrite(methodInfo.analysis(), INDEPENDENT_METHOD,
                        independent, methodInfo)) {
                    DECIDE.debug("AMA: Decide independent method without implementations {} = {}", methodInfo,
                            independent);
                    propertyChanges.incrementAndGet();
                }
            }
        } else if (!methodInfo.analysis().haveAnalyzedValueFor(INDEPENDENT_METHOD)) {
            TolerantWrite.setOnce(methodInfo.analysis(), INDEPENDENT_METHOD, INDEPENDENT, methodInfo);
            DECIDE.debug("AMA: Decide independent method without implementations {}", methodInfo);
            propertyChanges.incrementAndGet();
        }
        if (!methodInfo.analysis().haveAnalyzedValueFor(IMMUTABLE_METHOD)) {
            TolerantWrite.setOnce(methodInfo.analysis(), IMMUTABLE_METHOD, ValueImpl.ImmutableImpl.IMMUTABLE, methodInfo);
            DECIDE.debug("AMA: Decide immutable method without implementations {}", methodInfo);
            propertyChanges.incrementAndGet();
        }
        for (ParameterInfo pi : methodInfo.parameters()) {
            if (!pi.analysis().haveAnalyzedValueFor(INDEPENDENT_PARAMETER)) {
                TolerantWrite.setOnce(pi.analysis(), INDEPENDENT_PARAMETER, INDEPENDENT, pi);
                DECIDE.debug("AMA: Decide independent parameter of method without implementations {}", pi);
                propertyChanges.incrementAndGet();
            }
            if (!pi.analysis().haveAnalyzedValueFor(UNMODIFIED_PARAMETER)) {
                TolerantWrite.setOnce(pi.analysis(), UNMODIFIED_PARAMETER, TRUE, pi);
                DECIDE.debug("AMA: Decide unmodified parameter of method without implementations {}", pi);
                propertyChanges.incrementAndGet();
            }
        }
    }

    private void collectDowncast(Iterable<MethodInfo> concreteImplementations, ParameterInfo pi) {
        Value.VariableToTypeInfoSet downcastsValue = pi.analysis().getOrNull(DOWNCAST_PARAMETER,
                ValueImpl.VariableToTypeInfoSetImpl.class);
        if (downcastsValue == null) {
            Map<Variable, Set<TypeInfo>> downcasts = new HashMap<>();
            for (MethodInfo implementation : concreteImplementations) {
                ParameterInfo pii = implementation.parameters().get(pi.index());
                Value.VariableToTypeInfoSet downcastsImplValue = pii.analysis().getOrNull(DOWNCAST_PARAMETER,
                        ValueImpl.VariableToTypeInfoSetImpl.class);
                if (downcastsImplValue == null) {
                    UNDECIDED.debug("AMA: Undecided downcast parameter {}", pi);
                    return;
                }
                downcastsImplValue.variableToTypeInfoSet().forEach((v, set) ->
                        downcasts.merge(v, set,
                                (s0, s1) -> Stream.concat(s0.stream(), s1.stream()).collect(Collectors.toUnmodifiableSet())));
            }
            ValueImpl.VariableToTypeInfoSetImpl value = new ValueImpl.VariableToTypeInfoSetImpl(Map.copyOf(downcasts));
            if (TolerantWrite.setAllowControlledOverwrite(pi.analysis(), DOWNCAST_PARAMETER, value, pi)) {
                DECIDE.debug("AMA: Decide downcast parameter {}: {}", pi, value.nice());
                propertyChanges.incrementAndGet();
            }
        }
    }

    private void independent(Iterable<MethodInfo> concreteImplementations, ParameterInfo pi) {
        Value.Independent independent = pi.analysis().getOrDefault(INDEPENDENT_PARAMETER, DEPENDENT);
        if (independent.isIndependent()) {
            return;
        }
        Value.Independent fromImplementations = INDEPENDENT;
        boolean anyCounted = false;
        boolean returned = false; // #306: an implementation returns the parameter, or a part of it
        boolean undecided = false; // see methodIndependent
        for (MethodInfo implementation : concreteImplementations) {
            if (handsOnWithinFamily(implementation, pi)) continue;
            anyCounted = true;
            ParameterInfo pii = implementation.parameters().get(pi.index());
            Value.Independent independentImpl = pii.analysis().getOrNull(INDEPENDENT_PARAMETER,
                    ValueImpl.IndependentImpl.class);
            if (independentImpl == null) {
                // an undecided implementation is not DEPENDENT: defaulting it wrote a union whose value depended
                // on WHEN this batch ran relative to the implementations' own decisions, and the write froze
                // (the composed-dogfood hc↔FF fork). Wait; cycle breaking decides the implementations if needed.
                UNDECIDED.debug("AMA: Undecided independent of param {}, implementation {}", pi, implementation);
                undecided = true;
                continue;
            }
            returned |= independentImpl.linkToParametersReturnValue().getOrDefault(-1, -1) == 0;
            fromImplementations = fromImplementations.min(independentImpl);
            if (fromImplementations.isDependent()) break; // no need to try others
        }
        // #282: a bound method reference keeps its receiver; parameter i is its target's parameter i
        for (MethodInfo target : MethodReferenceImplementation.of(pi.methodInfo())) {
            if (fromImplementations.isDependent()) break;
            anyCounted = true;
            if (MethodReferenceImplementation.kind(pi.methodInfo(), target) != MethodReferenceImplementation.Kind.BOUND) {
                continue;
            }
            Value.Independent one = target.parameters().get(pi.index()).analysis().getOrNull(INDEPENDENT_PARAMETER,
                    ValueImpl.IndependentImpl.class);
            if (one == null) undecided = true;
            else fromImplementations = fromImplementations.min(one);
        }
        if (undecided && !fromImplementations.isDependent()) return;
        // every implementation only hands the parameter on into the union: nothing ever keeps it
        if (!anyCounted) fromImplementations = INDEPENDENT;
        if (returned && TypeModIndyAnalyzerImpl.RETURNED_PART && !fromImplementations.isDependent()
            && !fromImplementations.linkToParametersReturnValue().containsKey(-1)) {
            // 'min' keeps one side's entries only. A dependent value stays plain: see TypeModIndyAnalyzerImpl.withReturned
            Map<Integer, Integer> map = new HashMap<>(fromImplementations.linkToParametersReturnValue());
            map.put(-1, 0);
            fromImplementations = new ValueImpl.IndependentImpl(fromImplementations.isIndependent() ? 2 : 1,
                    Map.copyOf(map), fromImplementations.dependentMethods());
        }
        if (TolerantWrite.setAllowControlledOverwrite(pi.analysis(), INDEPENDENT_PARAMETER, fromImplementations, pi)) {
            DECIDE.debug("AMA: Decide independent of param {} = {}", pi, fromImplementations);
        }
    }

    private void methodNonModifying(Iterable<MethodInfo> concreteImplementations, MethodInfo methodInfo) {
        // as methodIndependent: a contracted bodiless method is decided. This fold is the more destructive of
        // the two -- it defaults an UNDECIDED implementation to modifying and breaks immediately -- so without
        // the skip a single unresolved implementation erases the declaration outright.
        if (contractResolution.resolve(methodInfo, NON_MODIFYING_METHOD).decided()) return;
        Value.Bool nonModifying = methodInfo.analysis().getOrDefault(NON_MODIFYING_METHOD, FALSE);
        if (nonModifying.isTrue()) {
            return;
        }
        Value.Bool fromImplementations = TRUE;
        for (MethodInfo implementation : concreteImplementations) {
            Value.Bool nonModImpl = implementation.analysis().getOrDefault(NON_MODIFYING_METHOD, FALSE);
            if (nonModImpl.isFalse()) {
                // a decorator: all of its modification comes from calls into this union, its verdict is the
                // union's own (LinkComputerImpl.MODIFICATION_CAUSES)
                if (modifiesOnlyThroughUnion(implementation, methodInfo, new HashSet<>())) continue;
                fromImplementations = FALSE;
                break;
            }
        }
        if (fromImplementations.isTrue()) fromImplementations = methodReferencesNonModifying(methodInfo, false);
        if (TolerantWrite.setAllowControlledOverwrite(methodInfo.analysis(), NON_MODIFYING_METHOD, fromImplementations, methodInfo)) {
            DECIDE.debug("AM: Decide non-modifying of method {} = {}", methodInfo, fromImplementations);
        }
    }

    /**
     * The structural twin of {@link #methodNonModifying} (CodeLaser/maddi-mod#25): the fold over the implementations'
     * structural verdicts, each falling back to its deep one. A contract on the deep property decides both: the twin
     * is never contracted, and falls back to the deep value when absent.
     */
    private void methodStructurallyNonModifying(Iterable<MethodInfo> concreteImplementations, MethodInfo methodInfo) {
        if (contractResolution.resolve(methodInfo, NON_MODIFYING_METHOD).decided()) return;
        if (methodInfo.analysis().getOrDefault(STRUCTURALLY_NON_MODIFYING_METHOD, FALSE).isTrue()) return;
        Value.Bool fromImplementations = TRUE;
        for (MethodInfo implementation : concreteImplementations) {
            if (!implementation.isStructurallyNonModifying()) {
                fromImplementations = FALSE;
                break;
            }
        }
        if (fromImplementations.isTrue()) fromImplementations = methodReferencesNonModifying(methodInfo, true);
        if (TolerantWrite.setAllowControlledOverwrite(methodInfo.analysis(), STRUCTURALLY_NON_MODIFYING_METHOD,
                fromImplementations, methodInfo)) {
            DECIDE.debug("AM: Decide structurally non-modifying of method {} = {}", methodInfo, fromImplementations);
        }
    }

    /**
     * UNMODIFIABLE_VIEW_METHOD (CodeLaser/maddi-mod#52) of a bodiless declaration: a contract where one is written
     * (materialized before this runs), else the fold over the implementations: TRUE when each has it, FALSE when one
     * does not, nothing while one is undecided.
     */
    private void methodUnmodifiableView(Iterable<MethodInfo> concreteImplementations, MethodInfo methodInfo) {
        if (methodInfo.analysis().getOrDefault(UNMODIFIABLE_VIEW_METHOD, FALSE).isTrue()) return;
        Value.Bool fromImplementations = TRUE;
        boolean undecided = false;
        for (MethodInfo implementation : concreteImplementations) {
            Value.Bool one = implementation.analysis().getOrNull(UNMODIFIABLE_VIEW_METHOD, ValueImpl.BoolImpl.class);
            if (one == null) {
                undecided = true; // see methodIndependent
                continue;
            }
            if (one.isFalse()) {
                fromImplementations = FALSE;
                break;
            }
        }
        if (undecided && fromImplementations.isTrue()) return;
        if (TolerantWrite.setAllowControlledOverwrite(methodInfo.analysis(), UNMODIFIABLE_VIEW_METHOD,
                fromImplementations, methodInfo)) {
            DECIDE.debug("AM: Decide unmodifiable view of method {} = {}", methodInfo, fromImplementations);
        }
    }

    /** The structural twin of {@link #unmodified}, see {@link #methodStructurallyNonModifying}. */
    private void structurallyUnmodified(Iterable<MethodInfo> concreteImplementations, ParameterInfo pi) {
        if (contractResolution.resolve(pi, UNMODIFIED_PARAMETER).decided()) return;
        if (pi.analysis().getOrDefault(STRUCTURALLY_UNMODIFIED_PARAMETER, FALSE).isTrue()) return;
        Value.Bool fromImplementations = TRUE;
        for (MethodInfo implementation : concreteImplementations) {
            if (!implementation.parameters().get(pi.index()).isStructurallyUnmodified()) {
                fromImplementations = FALSE;
                break;
            }
        }
        if (fromImplementations.isTrue()) fromImplementations = methodReferencesUnmodified(pi, true);
        if (TolerantWrite.setAllowControlledOverwrite(pi.analysis(), STRUCTURALLY_UNMODIFIED_PARAMETER,
                fromImplementations, pi)) {
            DECIDE.debug("AM: Decide structurally unmodified of param {} = {}", pi, fromImplementations);
        }
    }

    /**
     * Eventual immutability travels from implementation to abstract method (road to immutability §060). An
     * interface such as {@code TypeInfo} declares {@code commit}; the fact that it marks a state transition is
     * only visible in {@code TypeInfoImpl}, which holds the eventually immutable field. Without this step the
     * interface stays plain mutable, and -- by the hierarchy rule -- so does every implementation of it.
     * <p>
     * All implementations must agree, on the side of the transition <em>and</em> on the mark label. Labels are
     * field names, and two implementations are free to name their state differently; that is a disagreement we
     * cannot merge, so we conclude nothing.
     */
    private void methodEventual(Iterable<MethodInfo> concreteImplementations, MethodInfo methodInfo) {
        if (methodInfo.analysis().haveAnalyzedValueFor(EVENTUAL_METHOD)) return;
        Value.Eventual fromImplementations = null;
        for (MethodInfo implementation : concreteImplementations) {
            Value.Eventual eventual = implementation.analysis().getOrDefault(EVENTUAL_METHOD,
                    ValueImpl.EventualImpl.NOT_EVENTUAL);
            if (!eventual.isEventual()) {
                // EVENTUALCLUSTER: an implementation that never modifies at all (CompilationUnitStub's
                // throwing setFingerPrint) cannot contradict the transition the real implementations declare
                if (EventualCluster.ENABLED && implementation.analysis()
                        .getOrDefault(NON_MODIFYING_METHOD, FALSE).isTrue()) {
                    continue;
                }
                return; // one implementation without a mark: no promise to make
            }
            // the implementation's classification may lean on the cluster seed (labelsOfReceiver through a
            // candidate-typed field); the abstract owner inherits those assumption edges (no-op off the gate)
            eventualCluster.noteLabelInheritance(methodInfo.typeInfo(), implementation.typeInfo());
            if (fromImplementations == null) {
                fromImplementations = eventual;
            } else if (!fromImplementations.equals(eventual)) {
                return;
            }
        }
        if (fromImplementations != null) {
            if (EventualCluster.SITE_DEBUG && EventualCluster.siteDebugMatches(methodInfo.fullyQualifiedName())) {
                EventualCluster.sitePrint("WRITE abstract eventual " + methodInfo.fullyQualifiedName()
                                          + " = " + fromImplementations);
            }
            EventualWrite.setOnce(methodInfo.analysis(), EVENTUAL_METHOD, fromImplementations, methodInfo);
            DECIDE.debug("AM: Decide eventual of abstract method {} = {}", methodInfo, fromImplementations);
            propertyChanges.incrementAndGet();
        }
    }

    /**
     * Carry {@code @NotModified(after=)} up to the abstract method, the same way {@link #methodEventual} carries
     * {@code @Mark}/{@code @Only}. This is what makes {@code Info.access()} (and the rest of the read-through
     * accessors) non-modifying after the mark, so the interface can reach an eventual verdict at all.
     * <p>
     * Every implementation must be compatible: either eventually-non-modifying after the same label set, or
     * unconditionally non-modifying (which holds after any mark). One implementation that modifies with no
     * after-label -- or whose modification is still undecided -- is a promise we cannot make.
     */
    private void methodEventuallyNonModifying(Iterable<MethodInfo> concreteImplementations, MethodInfo methodInfo) {
        if (methodInfo.analysis().haveAnalyzedValueFor(EVENTUALLY_NON_MODIFYING_METHOD)) return;
        // log-only, side-effect free: the loop below bails at the FIRST incompatible implementation, so a
        // debug session sees one veto per attempt and has to iterate runs to enumerate them. This pre-pass
        // prints them all at once (site filter on the ABSTRACT method's FQN).
        if (EventualCluster.SITE_DEBUG && EventualCluster.siteDebugMatches(methodInfo.fullyQualifiedName())) {
            List<String> blockers = new ArrayList<>();
            for (MethodInfo implementation : concreteImplementations) {
                Value.SetOfStrings s = implementation.analysis()
                        .getOrDefault(EVENTUALLY_NON_MODIFYING_METHOD, ValueImpl.SetOfStringsImpl.EMPTY_SET);
                if (s.set().isEmpty()) {
                    Value.Bool nm = implementation.analysis().getOrNull(NON_MODIFYING_METHOD, ValueImpl.BoolImpl.class);
                    if (nm == null || nm.isFalse()) {
                        blockers.add(implementation.fullyQualifiedName() + "(nonMod=" + nm + ")");
                    }
                }
            }
            if (!blockers.isEmpty()) {
                EventualCluster.sitePrint("enm batch " + methodInfo.fullyQualifiedName()
                                          + " ALL blockers (" + blockers.size() + "): " + blockers);
            }
        }
        Set<String> agreed = null;
        for (MethodInfo implementation : concreteImplementations) {
            Value.SetOfStrings evNonMod = implementation.analysis()
                    .getOrDefault(EVENTUALLY_NON_MODIFYING_METHOD, ValueImpl.SetOfStringsImpl.EMPTY_SET);
            if (!evNonMod.set().isEmpty()) {
                // the label rests on whatever the implementation's excusals assumed (commitLabels leans on the
                // cluster seed): carry the provenance so the contraction can cascade a broken assumption here
                eventualCluster.noteLabelInheritance(methodInfo.typeInfo(), implementation.typeInfo());
                if (agreed == null) agreed = evNonMod.set();
                else if (!agreed.equals(evNonMod.set())) {
                    // EVENTUALCLUSTER: unlike a @Mark, whose label names THE transition, "non-modifying after L"
                    // weakens monotonically -- once the union has passed, each implementation's own subset
                    // certainly has. The union is the weakest common guarantee (ParameterInfoImpl says
                    // 'methodInfo' where MethodInfoImpl says 'inspection' for the same abstract accessor).
                    if (!EventualCluster.ENABLED) return; // implementations name different transitions
                    Set<String> union = new HashSet<>(agreed);
                    union.addAll(evNonMod.set());
                    agreed = union;
                }
            } else {
                Value.Bool nonMod = implementation.analysis().getOrNull(NON_MODIFYING_METHOD, ValueImpl.BoolImpl.class);
                if (nonMod == null || nonMod.isFalse()) {
                    if (EventualCluster.SITE_DEBUG
                        && EventualCluster.siteDebugMatches(methodInfo.fullyQualifiedName())) {
                        EventualCluster.sitePrint("enm batch " + methodInfo.fullyQualifiedName()
                                                  + " blocked by " + implementation.fullyQualifiedName()
                                                  + " (nonMod=" + nonMod + ")");
                    }
                    return; // modifies with no after-label, or undecided
                }
            }
        }
        if (agreed != null) {
            EventualWrite.setOnce(methodInfo.analysis(), EVENTUALLY_NON_MODIFYING_METHOD,
                    new ValueImpl.SetOfStringsImpl(Set.copyOf(agreed)), methodInfo);
            DECIDE.debug("AM: Decide eventually-non-modifying of abstract method {} after {}", methodInfo, agreed);
            propertyChanges.incrementAndGet();
        }
    }

    /*
     FLUENT_METHOD of a bodiless declaration: TRUE when each implementation returns this, FALSE when one does not,
     nothing while one is undecided. Its summary then links the result to the receiver (ShallowMethodLinkComputer), as
     an implementation's does. Without it the result of 'si.getSession()' was unrelated to 'si' when the only
     implementation is 'return this': the independence fold counts that implementation independent (it hands out the
     object, not its state), and a modification of the result did not reach the receiver (jetty
     AbstractSessionManager.access(HttpSession, boolean); TestModifiedThroughSelfReturningGetter). The concrete twin is
     TypeModIndyAnalyzerImpl.dispatchUnion. Gate NOABSTRACTFLUENT.
     */
    public static final boolean NO_ABSTRACT_FLUENT = System.getenv("NOABSTRACTFLUENT") != null;

    private void methodFluent(Iterable<MethodInfo> concreteImplementations, MethodInfo methodInfo) {
        if (NO_ABSTRACT_FLUENT || !methodInfo.hasReturnValue() || methodInfo.returnType().isPrimitiveExcludingVoid()) {
            return;
        }
        if (contractResolution.resolve(methodInfo, FLUENT_METHOD).decided()) return;
        Value.Bool fromImplementations = TRUE;
        boolean any = false;
        boolean undecided = false;
        for (MethodInfo implementation : concreteImplementations) {
            any = true;
            Value.Bool one = implementation.analysis().getOrNull(FLUENT_METHOD, ValueImpl.BoolImpl.class);
            if (one == null) {
                undecided = true; // see methodIndependent
                continue;
            }
            if (one.isFalse()) {
                fromImplementations = FALSE;
                break;
            }
        }
        if (!any || undecided && fromImplementations.isTrue()) return;
        if (TolerantWrite.setAllowControlledOverwrite(methodInfo.analysis(), FLUENT_METHOD, fromImplementations,
                methodInfo)) {
            DECIDE.debug("AM: Decide fluent of method {} = {}", methodInfo, fromImplementations);
            propertyChanges.incrementAndGet();
        }
    }

    private void methodIndependent(Iterable<MethodInfo> concreteImplementations, MethodInfo methodInfo) {
        // decided by contract: SourceContractMaterializer seeded it at the top of this pass, and folding over
        // implementations would only second-guess a declaration. Skipping also keeps the fold from writing a
        // value that overwriteAllowed refuses every pass -- a refused downgrade is invisible to the verification
        // passes (TolerantWrite's certification blind spot), so protecting the seed is not enough on its own.
        if (contractResolution.resolve(methodInfo, INDEPENDENT_METHOD).decided()) return;
        Value.Independent independent = methodInfo.analysis().getOrDefault(INDEPENDENT_METHOD, DEPENDENT);
        if (independent.isIndependent()) {
            return;
        }
        Value.Independent fromImplementations = INDEPENDENT;
        boolean anyCounted = false;
        // one dependent implementation decides, whatever the others become; only without one does an undecided
        // implementation make this wait. Returning at the first undecided one left guava's SortedIterable.iterator()
        // undecided until cycle breaking in some runs, which then wrote @Independent on SortedIterable for good
        boolean undecided = false;
        for (MethodInfo implementation : concreteImplementations) {
            if (delegatesWithinFamily(implementation, methodInfo)) continue;
            anyCounted = true;
            Value.Independent independentImpl = implementation.analysis().getOrNull(INDEPENDENT_METHOD,
                    ValueImpl.IndependentImpl.class);
            if (independentImpl == null) {
                // same discipline as the parameter union: undecided is not DEPENDENT — wait
                UNDECIDED.debug("AMA: Undecided independent of method {}, implementation {}", methodInfo,
                        implementation);
                undecided = true;
                continue;
            }
            fromImplementations = fromImplementations.min(independentImpl);
            if (fromImplementations.isDependent()) break;
        }
        // #282: what a bound method reference returns may be its receiver's state; the other kinds hold nothing
        for (MethodInfo target : MethodReferenceImplementation.of(methodInfo)) {
            if (fromImplementations.isDependent()) break;
            anyCounted = true;
            if (MethodReferenceImplementation.kind(methodInfo, target) != MethodReferenceImplementation.Kind.BOUND) {
                continue;
            }
            Value.Independent one = target.analysis().getOrNull(INDEPENDENT_METHOD, ValueImpl.IndependentImpl.class);
            if (one == null) undecided = true;
            else fromImplementations = fromImplementations.min(one);
        }
        if (undecided && !fromImplementations.isDependent()) return;
        // every implementation only delegates back into the family: nothing ever hands out this object's own
        // state through this method -- independent, but its content (hidden content) may still flow
        if (!anyCounted) fromImplementations = ValueImpl.IndependentImpl.INDEPENDENT_HC;
        if (TolerantWrite.setAllowControlledOverwrite(methodInfo.analysis(), INDEPENDENT_METHOD, fromImplementations, methodInfo)) {
            DECIDE.debug("AMA: Decide independent of method {} = {}", methodInfo, fromImplementations);
        }
    }

    /*
    Cycle breaking for a self-supporting union (option C, 2026-09-26). Element.variables(d) is implemented as
    'return expression.variables(d)', 'return inner.variables(d)', ...: each such implementation's independence is
    EXACTLY the union's own (it returns what another element's same method returns), so folding it into the union
    only feeds the union its own provisional value. Starting from the DEPENDENT default links of the undecided
    abstract method, the family then confirmed @Dependent for good (30 dogfood methods), with nothing in the cycle
    ever returning a field. Leaving the delegating implementations out, the union is the minimum over the others
    -- the greatest fixpoint, the same choice CYCLE_BREAKING makes for an undecided independence. Sound for the
    delegating ones: their value equals the union's by construction, and they re-derive from the decided union.
    Delegating: at least one return statement returns a call into the method's family (any receiver, arguments free
    of 'this'), and every other one an expression free of 'this' altogether ('Stream.of()').
     */
    private static boolean delegatesWithinFamily(MethodInfo implementation, MethodInfo abstractMethod) {
        if (implementation.isAbstract() || implementation.methodBody() == null
            || implementation.methodBody().isEmpty()) {
            return false;
        }
        Set<MethodInfo> family = new HashSet<>(abstractMethod.overrides());
        family.add(abstractMethod);
        boolean[] delegating = {true};
        boolean[] anyFamilyCall = {false};
        implementation.methodBody().visit(e -> {
            if (!delegating[0]) return false;
            if (e instanceof TypeInfo || e instanceof Lambda) return false;
            if (e instanceof ReturnStatement rs) {
                int kind = x(rs.expression(), family);
                if (kind == FAMILY) anyFamilyCall[0] = true;
                else if (kind == OTHER) delegating[0] = false;
                return false;
            }
            return true;
        });
        // at least one return must delegate: an implementation whose returns are all free of 'this' ('return new
        // Iter()') has a value of its own and is counted
        return delegating[0] && anyFamilyCall[0];
    }

    /*
     Option C for a parameter (jenkins ProcessTree.Remote.killAll, 2026-12-04): an implementation whose parameter
     occurs only as the argument at its own position of calls into the union ('proxy.killAll(model)': of the
     abstract method, or of one overriding it) modifies it, and keeps it, exactly as the union does: its value for
     the parameter is the union's own. Folded
     in, it fed the union the DEPENDENT default of the undecided abstract method, the union confirmed it, and the
     abstract summary tied the parameter to the receiver. Left out, the union is the minimum over the others.
     Gate NOPARAMFAMILY: fold every implementation, as before.
     */
    private static final boolean NO_PARAM_FAMILY = System.getenv("NOPARAMFAMILY") != null;

    /*
     The same through a method that is not in the union, and next to an identity comparison (#224's
     TestAbstractMethodLoopThroughCopy, joda-time's LimitChronology.withZone): 'if (z == getZone()) return this; ...
     m.setZone(z); ... getBase().withZone(z)', with 'void setZone(Zone z) { chrono = chrono.withZone(z); }'. A
     parameter handed to a method that cannot be overridden, at a position where that method only hands it on into
     the union, is tied to an object exactly as the union ties its parameter to its receiver, and a comparison with
     '==' or '!=' keeps nothing. Counted in the fold, such an implementation carried the DEPENDENT default of the
     undecided abstract method back into it. At least one occurrence must reach the union. Gate NOPARAMFAMILYDEEP:
     the direct call only.
     */
    private static final boolean NO_PARAM_FAMILY_DEEP = System.getenv("NOPARAMFAMILYDEEP") != null;

    private static boolean handsOnWithinFamily(MethodInfo implementation, ParameterInfo abstractParameter) {
        if (NO_PARAM_FAMILY || implementation.isAbstract() || implementation.methodBody() == null
            || implementation.methodBody().isEmpty()) {
            return false;
        }
        int index = abstractParameter.index();
        if (index >= implementation.parameters().size()) return false;
        return handsOn(implementation, index, abstractParameter, new HashSet<>()) == REACHES_UNION;
    }

    private static final int KEPT = 0, HANDED_ON = 1, REACHES_UNION = 2;

    /*
     KEPT: some occurrence of the parameter is not handed on. REACHES_UNION: every occurrence is, and one of them
     is an argument of a call into the union. HANDED_ON: every occurrence is, none reaches the union (comparisons
     only, or a method seen before on the way: a cycle of such methods).
     */
    private static int handsOn(MethodInfo method, int index, ParameterInfo abstractParameter, Set<ParameterInfo> seen) {
        ParameterInfo own = method.parameters().get(index);
        if (own.isVarArgs()) return KEPT;
        if (!seen.add(own)) return HANDED_ON;
        MethodInfo abstractMethod = abstractParameter.methodInfo();
        // the occurrences handed on, by identity; then every occurrence must be one of them
        Set<Expression> handedOn = Collections.newSetFromMap(new IdentityHashMap<>());
        boolean[] reachesUnion = {false};
        method.methodBody().visit(e -> {
            if (e instanceof MethodCall mc) {
                List<Expression> arguments = mc.parameterExpressions();
                if (withinUnion(mc.methodInfo(), abstractMethod)) {
                    if (abstractParameter.index() < arguments.size()
                        && arguments.get(abstractParameter.index()) instanceof VariableExpression ve
                        && ve.variable() == own) {
                        handedOn.add(ve);
                        reachesUnion[0] = true;
                    }
                } else if (!NO_PARAM_FAMILY_DEEP && notOverridableWithBody(mc.methodInfo())) {
                    for (int i = 0; i < arguments.size() && i < mc.methodInfo().parameters().size(); i++) {
                        if (arguments.get(i) instanceof VariableExpression ve && ve.variable() == own) {
                            int there = handsOn(mc.methodInfo(), i, abstractParameter, seen);
                            if (there == KEPT) continue;
                            handedOn.add(ve);
                            if (there == REACHES_UNION) reachesUnion[0] = true;
                        }
                    }
                }
            } else if (!NO_PARAM_FAMILY_DEEP && e instanceof BinaryOperator bo && bo.operator() != null
                       && ("==".equals(bo.operator().name()) || "!=".equals(bo.operator().name()))) {
                if (bo.lhs() instanceof VariableExpression ve && ve.variable() == own) handedOn.add(ve);
                if (bo.rhs() instanceof VariableExpression ve && ve.variable() == own) handedOn.add(ve);
            }
            return true;
        });
        if (handedOn.isEmpty()) return KEPT;
        boolean[] onlyHandedOn = {true};
        method.methodBody().visit(e -> {
            if (!onlyHandedOn[0]) return false;
            if (e instanceof VariableExpression ve && ve.variable() == own && !handedOn.contains(ve)) {
                onlyHandedOn[0] = false;
            }
            return true;
        });
        if (!onlyHandedOn[0]) return KEPT;
        return reachesUnion[0] ? REACHES_UNION : HANDED_ON;
    }

    // a method of the source whose body is the one that runs: static, private, final, or of a final type
    private static boolean notOverridableWithBody(MethodInfo method) {
        if (method.isAbstract() || method.isConstructor() || method.methodBody() == null
            || method.methodBody().isEmpty() || method.typeInfo().compilationUnit().externalLibrary()) {
            return false;
        }
        return method.isStatic() || method.isFinal() || method.access().isPrivate() || method.typeInfo().isFinal();
    }

    /*
     A call whose every target is among the union's implementations: the abstract method itself, or a method that
     overrides it. Not a method it overrides: a call to a supertype's method ('input.readFully(b)' on a DataInput in
     an implementation of Guava's ByteArrayDataInput.readFully) dispatches to implementations outside the union.
     */
    /*
     Every modification of 'method' is caused by a call into the union of 'abstractMethod', directly or through
     a modifying method of which the same holds. A method seen again on the way is a cycle of such methods: nothing
     else in it modifies. No causes recorded (a modification without one, or none) is not.
     */
    static boolean modifiesOnlyThroughUnion(MethodInfo method, MethodInfo abstractMethod, Set<MethodInfo> seen) {
        if (LinkComputerImpl.NO_UNION_CAUSES) return false;
        if (!seen.add(method)) return true;
        Value.SetOfMethodInfo causes = method.analysis().getOrDefault(LinkComputerImpl.MODIFICATION_CAUSES,
                ValueImpl.SetOfMethodInfoImpl.EMPTY);
        if (causes.isEmpty()) return false;
        for (MethodInfo cause : causes.methodInfoSet()) {
            // the method itself: a modification its own body makes (MethodModification.Modified.notByVerdict)
            if (cause == method) return false;
            if (withinUnion(cause, abstractMethod)) continue;
            if (cause.isAbstract() || cause.methodBody() == null || cause.methodBody().isEmpty()) return false;
            if (!modifiesOnlyThroughUnion(cause, abstractMethod, seen)) return false;
        }
        return true;
    }

    private static boolean withinUnion(MethodInfo callee, MethodInfo abstractMethod) {
        return callee == abstractMethod || callee.overrides().contains(abstractMethod);
    }

    private static final int OTHER = 0, THIS_FREE = 1, FAMILY = 2;

    // a returned expression: a call into the family, free of 'this', a conditional over those ('c ? Stream.of() :
    // x.names()', SwitchEntryImpl.variableStreamDoNotDescend), or anything else
    private static int x(Expression x, Set<MethodInfo> family) {
        if (x == null || x.isEmpty()) return OTHER;
        if (x instanceof MethodCall mc && inFamily(mc.methodInfo(), family)
            && mc.parameterExpressions().stream().allMatch(AbstractMethodAnalyzerImpl::thisFree)) {
            return FAMILY;
        }
        if (x instanceof InlineConditional ic) {
            int t = x(ic.ifTrue(), family), f = x(ic.ifFalse(), family);
            if (t == OTHER || f == OTHER) return OTHER;
            return t == FAMILY || f == FAMILY ? FAMILY : THIS_FREE;
        }
        return thisFree(x) ? THIS_FREE : OTHER;
    }

    private static boolean inFamily(MethodInfo callee, Set<MethodInfo> family) {
        return family.contains(callee) || callee.overrides().stream().anyMatch(family::contains);
    }

    private static boolean thisFree(Expression expression) {
        return expression.variableStreamDescend().noneMatch(v ->
                v instanceof This
                || v instanceof FieldReference fr && fr.scopeIsRecursivelyThis());
    }

    /**
     * Carry {@code EVENTUALLY_UNMODIFIED_PARAMETER} up to the abstract method's parameter, mirroring
     * {@link #methodEventuallyNonModifying} (EVENTUALCLUSTER only -- checked by the caller). Every
     * implementation's parameter must be compatible: eventually-unmodified after some label set (the union is
     * the weakest common guarantee), or unconditionally unmodified (which holds after any mark). One
     * implementation that modifies its parameter with no after-labels -- or is still undecided -- is a promise
     * we cannot make.
     */
    private void parameterEventuallyUnmodified(Iterable<MethodInfo> concreteImplementations, ParameterInfo pi) {
        if (pi.analysis().haveAnalyzedValueFor(EVENTUALLY_UNMODIFIED_PARAMETER)) return;
        Set<String> agreed = null;
        for (MethodInfo implementation : concreteImplementations) {
            ParameterInfo pii = implementation.parameters().get(pi.index());
            Value.SetOfStrings evUnmod = pii.analysis()
                    .getOrDefault(EVENTUALLY_UNMODIFIED_PARAMETER, ValueImpl.SetOfStringsImpl.EMPTY_SET);
            if (!evUnmod.set().isEmpty()) {
                // the labels rest on whatever the implementation's excusals assumed: carry the provenance so
                // the contraction can cascade a broken assumption here
                eventualCluster.noteLabelInheritance(pi.methodInfo().typeInfo(), implementation.typeInfo());
                if (agreed == null) agreed = new HashSet<>(evUnmod.set());
                else agreed.addAll(evUnmod.set());
            } else {
                Value.Bool unmod = pii.analysis().getOrNull(UNMODIFIED_PARAMETER, ValueImpl.BoolImpl.class);
                if (unmod == null || unmod.isFalse()) return; // modifies with no after-labels, or undecided
            }
        }
        if (agreed != null) {
            EventualWrite.setOnce(pi.analysis(), EVENTUALLY_UNMODIFIED_PARAMETER,
                    new ValueImpl.SetOfStringsImpl(Set.copyOf(agreed)), pi);
            DECIDE.debug("AM: Decide eventually-unmodified of abstract method parameter {} after {}", pi, agreed);
            propertyChanges.incrementAndGet();
        }
    }

    /*
     CodeLaser/maddi-mod#261: the implementations' 'unmodified' for a parameter they hand to one of their functional
     parameters comes with an entry, which a call site resolves with the function it passes. The union takes the entries
     with the verdict; without them, 'st.exec((x, y) -> x.inc(), c)' on an abstract exec left c unmodified. None when an
     implementation modifies the parameter whatever the function does, or is undecided: the verdict is then 'modified',
     and entries would let a call site excuse it. Written before the verdict, which only moves towards 'unmodified'.

     An implementation that only hands the parameter on into the union is left out of the verdict
     (handsOnWithinFamily). The functions it hands along decide what that call does: its own functional parameters
     give entries again, a function that may modify makes the parameter modified.

     Returns true when such an implementation modifies the parameter through a function of its own.
     */
    private boolean passedFunctionEntries(Iterable<MethodInfo> concreteImplementations, ParameterInfo pi) {
        if (contractResolution.resolve(pi, UNMODIFIED_PARAMETER).decided()) return false;
        UnionEntries union = unionEntries(concreteImplementations, pi);
        // a verdict that is there already stays (it only moves towards 'unmodified'): the entries still tell the callers
        boolean decidedUnmodified = pi.analysis().getOrDefault(UNMODIFIED_PARAMETER, FALSE).isTrue();
        Set<String> entries = union.modifiedByHandingOn && !decidedUnmodified ? Set.of() : union.entries;
        if (!entries.equals(Util.passedFunctionEntries(pi))) {
            pi.analysis().overwrite(MODIFIED_THROUGH_PASSED_FUNCTION, new ValueImpl.SetOfStringsImpl(entries));
            TolerantWrite.markChanged(MODIFIED_THROUGH_PASSED_FUNCTION, pi);
            propertyChanges.incrementAndGet();
            DECIDE.debug("AMA: entries of param {} = {}", pi, entries);
        }
        return union.modifiedByHandingOn;
    }

    private record UnionEntries(Set<String> entries, boolean modifiedByHandingOn) {
    }

    private static UnionEntries unionEntries(Iterable<MethodInfo> concreteImplementations, ParameterInfo pi) {
        if (methodReferencesUnmodified(pi, false).isFalse()) return new UnionEntries(Set.of(), false);
        Set<String> direct = new HashSet<>();
        List<MethodInfo> handingOn = new ArrayList<>();
        for (MethodInfo implementation : concreteImplementations) {
            if (handsOnWithinFamily(implementation, pi)) {
                handingOn.add(implementation);
                continue;
            }
            ParameterInfo pii = implementation.parameters().get(pi.index());
            if (pii.analysis().getOrDefault(UNMODIFIED_PARAMETER, FALSE).isFalse()) {
                return new UnionEntries(Set.of(), false);
            }
            direct.addAll(Util.passedFunctionEntries(pii));
        }
        if (direct.isEmpty()) return new UnionEntries(Set.of(), false);
        Set<String> entries = new HashSet<>(direct);
        boolean modifiedByHandingOn = false;
        for (MethodInfo implementation : handingOn) {
            List<String> forwarded = entriesHandedOn(implementation, pi, direct);
            if (forwarded == null) modifiedByHandingOn = true;
            else entries.addAll(forwarded);
        }
        return new UnionEntries(Set.copyOf(entries), modifiedByHandingOn);
    }

    /**
     * An implementation of the abstract method hands this parameter on into the union with a function of its own that
     * may modify it. No edge of the reachability pass shows it (a cycle without a seed), so the pass seeds it.
     */
    public static boolean modifiedByHandingOn(ParameterInfo pi) {
        MethodInfo methodInfo = pi.methodInfo();
        return methodInfo.isAbstract() && !isObjectQueryRedeclaration(methodInfo)
               && unionEntries(methodInfo.analysis().getOrDefault(IMPLEMENTATIONS,
                ValueImpl.SetOfMethodInfoImpl.EMPTY).methodInfoSet(), pi).modifiedByHandingOn;
    }

    /*
     What becomes of the union's entries in an implementation that hands the parameter on into the union: the entries
     in terms of its own functional parameters; null when a function it passes may modify, or when it reaches the
     union through another method only and is not decided unmodified.
     */
    private static List<String> entriesHandedOn(MethodInfo implementation, ParameterInfo abstractParameter,
                                                Set<String> entries) {
        int index = abstractParameter.index();
        ParameterInfo own = implementation.parameters().get(index);
        List<String> result = new ArrayList<>();
        boolean[] direct = {false};
        boolean[] modifies = {false};
        implementation.methodBody().visit(e -> {
            if (e instanceof MethodCall mc && withinUnion(mc.methodInfo(), abstractParameter.methodInfo())
                && index < mc.parameterExpressions().size()
                && mc.parameterExpressions().get(index) instanceof VariableExpression ve && ve.variable() == own) {
                direct[0] = true;
                List<String> forwarded = PassedFunction.forwardedEntries(entries, mc.parameterExpressions(),
                        implementation);
                if (forwarded == null) modifies[0] = true;
                else result.addAll(forwarded);
            }
            return true;
        });
        if (modifies[0]) return null;
        if (direct[0]) return result;
        return own.analysis().getOrDefault(UNMODIFIED_PARAMETER, FALSE).isTrue()
                ? List.copyOf(Util.passedFunctionEntries(own)) : null;
    }

    private void unmodified(Iterable<MethodInfo> concreteImplementations, ParameterInfo pi) {
        unmodified(concreteImplementations, pi, false);
    }

    // modifiedByFunction: an implementation hands the parameter on into the union with a function that may modify it
    private void unmodified(Iterable<MethodInfo> concreteImplementations, ParameterInfo pi,
                            boolean modifiedByFunction) {
        // decided by contract, exactly as in methodNonModifying: a bodiless method's parameter has nothing to
        // compute from, and folding over the implementations only reconstructs the declaration. The fold's FALSE
        // is already refused by the lattice (upgrade-only), but a refused downgrade is TolerantWrite's
        // certification blind spot -- counted forever, and certifiedWithoutFrozenValues requires it to be zero,
        // so leaving the fold to be refused every pass is not harmless.
        if (contractResolution.resolve(pi, UNMODIFIED_PARAMETER).decided()) return;
        Value.Bool unmodified = pi.analysis().getOrDefault(UNMODIFIED_PARAMETER, FALSE);
        if (unmodified.isTrue()) {
            return;
        }
        Set<MethodInfo> waitFor = new HashSet<>();
        Value.Bool fromImplementations = modifiedByFunction ? FALSE : TRUE;
        for (MethodInfo implementation : concreteImplementations) {
            if (handsOnWithinFamily(implementation, pi)) continue;
            ParameterInfo pii = implementation.parameters().get(pi.index());
            Value.Bool unmodifiedImpl = pii.analysis().getOrDefault(UNMODIFIED_PARAMETER, FALSE);
            if (unmodifiedImpl.isFalse()) {
                fromImplementations = FALSE;
                break;
            }
        }
        if (fromImplementations.isTrue()) fromImplementations = methodReferencesUnmodified(pi, false);
        if (TolerantWrite.setAllowControlledOverwrite(pi.analysis(), UNMODIFIED_PARAMETER, fromImplementations, pi)) {
            DECIDE.debug("Decide unmodified of param {} = {}", pi, fromImplementations);
        }
    }

    /*
     CodeLaser/maddi-mod#282: the method references implementing a source single abstract method, mapped onto their
     targets (MethodReferenceImplementation). Only a bound reference holds something, its receiver: its target modifying
     that receiver modifies the functional object. Parameter i is the target's parameter i, or for an unbound reference
     T::m, parameter 0 is the target's receiver and parameter i the target's i - 1. An undecided target counts as
     modifying, as an undecided implementation does in the folds above.
     */
    private static Value.Bool methodReferencesNonModifying(MethodInfo methodInfo, boolean structural) {
        for (MethodInfo target : MethodReferenceImplementation.of(methodInfo)) {
            if (MethodReferenceImplementation.kind(methodInfo, target) != MethodReferenceImplementation.Kind.BOUND) {
                continue;
            }
            if (!nonModifying(target, structural)) return FALSE;
        }
        return TRUE;
    }

    private static Value.Bool methodReferencesUnmodified(ParameterInfo pi, boolean structural) {
        MethodInfo methodInfo = pi.methodInfo();
        for (MethodInfo target : MethodReferenceImplementation.of(methodInfo)) {
            MethodReferenceImplementation.Kind kind = MethodReferenceImplementation.kind(methodInfo, target);
            if (kind == null) continue;
            int index = MethodReferenceImplementation.targetIndex(kind, pi.index());
            boolean unmodified;
            if (index == MethodReferenceImplementation.RECEIVER) {
                unmodified = nonModifying(target, structural);
            } else {
                ParameterInfo tp = target.parameters().get(index);
                unmodified = structural ? tp.isStructurallyUnmodified()
                        : tp.analysis().getOrDefault(UNMODIFIED_PARAMETER, FALSE).isTrue();
            }
            if (!unmodified) return FALSE;
        }
        return TRUE;
    }

    private static boolean nonModifying(MethodInfo target, boolean structural) {
        return structural ? target.isStructurallyNonModifying()
                : target.analysis().getOrDefault(NON_MODIFYING_METHOD, FALSE).isTrue();
    }
}
