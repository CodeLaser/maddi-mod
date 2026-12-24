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

import static io.codelaser.maddi.cst.api.analysis.Value.Independent;
import static io.codelaser.maddi.cst.impl.analysis.PropertyImpl.*;
import static io.codelaser.maddi.cst.impl.analysis.ValueImpl.IndependentImpl.DEPENDENT;
import static io.codelaser.maddi.cst.impl.analysis.ValueImpl.IndependentImpl.INDEPENDENT;
import static io.codelaser.maddi.modification.analyzer.CycleBreakingStrategy.NO_INFORMATION_IS_NON_MODIFYING;
import static io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.METHOD_LINKS;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import io.codelaser.maddi.cst.api.analysis.Message;
import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.expression.Assignment;
import io.codelaser.maddi.cst.api.expression.Cast;
import io.codelaser.maddi.cst.api.expression.EnclosedExpression;
import io.codelaser.maddi.cst.api.expression.Expression;
import io.codelaser.maddi.cst.api.expression.InlineConditional;
import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.expression.NullConstant;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.IteratingAnalyzer;
import io.codelaser.maddi.modification.analyzer.TypeImmutableAnalyzer;
import io.codelaser.maddi.modification.analyzer.TypeIndependentAnalyzer;
import io.codelaser.maddi.modification.common.AnalysisHelper;
import io.codelaser.maddi.modification.common.defaults.ContractReader;
import io.codelaser.maddi.modification.common.util.TolerantWrite;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.variable.Link;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;

/*
Phase 4.1 Primary type independent

 */
public class TypeIndependentAnalyzerImpl extends CommonAnalyzerImpl implements TypeIndependentAnalyzer {
    private final ContractReader contractReader;
    // as in TypeEventualAnalyzerImpl: the support classes are consulted from every consumer, and a compiled type
    // is shallow-analyzed lazily, so the contract fallback is hit constantly. Concurrent: types may run in parallel.
    private final Map<TypeInfo, Value.EventuallyImmutable> eventuallyImmutableCache = new ConcurrentHashMap<>();

    private final EventualCluster eventualCluster;

    // log-only diagnostic gate, shared name with TypeEventualAnalyzerImpl / TypeImmutableAnalyzerImpl
    private static final String EC_TYPE_DEBUG = System.getenv("EC_TYPE_DEBUG");
    // #82: NOSUPERWAIT restores the concrete-methods shortcut for an undecided abstract SOURCE supertype
    private static final boolean NO_SUPER_WAIT = Gate.isSet("NOSUPERWAIT");
    // #133: a return value that is disclaimed content (an @IgnoreModifications store) shares nothing that counts
    private static final boolean NO_DISCLAIMED_RETURN = Gate.isSet("NODISCLAIMEDRETURN");
    // INDEPENDENCEWALK=0 restores the min over supertype verdicts (A/B switch, as INTERFACEWALK on the immutability side)
    private static final boolean INDEPENDENCE_WALK = !"0".equals(System.getenv("INDEPENDENCEWALK"));

    private static boolean ecTypeDebug(TypeInfo typeInfo) {
        if (EC_TYPE_DEBUG == null) return false;
        return Arrays.stream(EC_TYPE_DEBUG.split(","))
                .anyMatch(part -> !part.isBlank() && typeInfo.fullyQualifiedName().contains(part));
    }

    public TypeIndependentAnalyzerImpl(Runtime runtime, IteratingAnalyzer.Configuration configuration,
                                       AtomicInteger propertyChanges, List<Message> analyzerMessages,
                                       EventualCluster eventualCluster) {
        super(configuration, propertyChanges, analyzerMessages);
        this.contractReader = new ContractReader(runtime);
        this.eventualCluster = eventualCluster;
    }

    @Override
    public void go(TypeInfo typeInfo, boolean activateCycleBreaking) {

        Independent typeIndependent = typeInfo.analysis().getOrDefault(INDEPENDENT_TYPE, DEPENDENT);
        if (typeIndependent.isIndependent()) return; // nothing to be gained
        Independent independent = computeIndependentType(typeInfo, activateCycleBreaking,
                TypeImmutableAnalyzer.AfterMark.NONE, false);
        if (ecTypeDebug(typeInfo)) {
            // (#82) per pass: what the type computed, from which supertype verdicts, on which thread
            StringBuilder supers = new StringBuilder();
            for (ParameterizedType superType : typeInfo.parentAndInterfacesImplemented()) {
                TypeInfo st = superType.typeInfo();
                if (st == null) continue;
                supers.append(' ').append(st.simpleName()).append('=')
                        .append(st.analysis().getOrNull(INDEPENDENT_TYPE, ValueImpl.IndependentImpl.class));
            }
            System.out.println("ECINDY it=" + EventualCluster.ITERATION + " cb=" + activateCycleBreaking
                               + " " + Thread.currentThread().getName() + " " + typeInfo.fullyQualifiedName()
                               + " was=" + typeInfo.analysis().getOrNull(INDEPENDENT_TYPE, ValueImpl.IndependentImpl.class)
                               + " computed=" + independent + " supers:" + supers);
        }
        if (independent != null) {
            if (TolerantWrite.setAllowControlledOverwrite(typeInfo.analysis(), INDEPENDENT_TYPE, independent, typeInfo)) {
                DECIDE.debug("Ti: Decide independent of type {} = {}", typeInfo, independent);
                propertyChanges.incrementAndGet();
            }
        } else if (activateCycleBreaking) {
            boolean write = TolerantWrite.setAllowControlledOverwrite(typeInfo.analysis(), INDEPENDENT_TYPE, INDEPENDENT, typeInfo);
            assert write;
            propertyChanges.incrementAndGet();
            DECIDE.info("Ti: Decide independent of type {} = INDEPENDENT by {}", typeInfo, CYCLE_BREAKING);
        } else {
            UNDECIDED.debug("Ti: Independent of type {} undecided", typeInfo);
        }
    }

    @Override
    public Independent independentAfterMark(TypeInfo typeInfo, TypeImmutableAnalyzer.AfterMark afterMark,
                                            boolean activateCycleBreaking) {
        return computeIndependentType(typeInfo, activateCycleBreaking, afterMark, false);
    }

    @Override
    public Independent independentIgnoringSelfFields(TypeInfo typeInfo, boolean activateCycleBreaking) {
        return computeIndependentType(typeInfo, activateCycleBreaking, TypeImmutableAnalyzer.AfterMark.NONE, true);
    }

    private Independent computeIndependentType(TypeInfo typeInfo, boolean activateCycleBreaking,
                                               TypeImmutableAnalyzer.AfterMark afterMark, boolean skipSelfFields) {
        Independent indyFromHierarchy = INDEPENDENT;

        // hierarchy: interfaces are WALKED rather than read as a verdict (see inheritedAbstractMethodsIndependent);
        // classes, and jar interfaces whose methods carry no verdicts, are read as a verdict. After-mark mode keeps
        // the plain verdict rule, as in TypeImmutableAnalyzerImpl.

        boolean walk = INDEPENDENCE_WALK && afterMark.isNone();
        Set<TypeInfo> walked = new LinkedHashSet<>();
        List<TypeInfo> byVerdict = new ArrayList<>();
        for (ParameterizedType superType : typeInfo.parentAndInterfacesImplemented()) {
            TypeInfo st = superType.typeInfo();
            if (walk && walkable(st)) {
                collectWalkable(st, walked, byVerdict);
            } else if (st != null && !byVerdict.contains(st)) {
                byVerdict.add(st);
            }
        }

        boolean stopExternal = false;
        for (TypeInfo superTypeInfo : byVerdict) {
            Independent independentSuper = independentSuper(typeInfo, superTypeInfo, afterMark);
            Independent independentSuperBroken;
            if (independentSuper == null) {
                if (activateCycleBreaking) {
                    if (configuration.cycleBreakingStrategy() == NO_INFORMATION_IS_NON_MODIFYING) {
                        independentSuperBroken = INDEPENDENT;
                    } else {
                        return DEPENDENT;
                    }
                } else {
                    independentSuperBroken = INDEPENDENT; // not relevant
                }
                stopExternal = true;
            } else {
                independentSuperBroken = independentSuper;
            }
            indyFromHierarchy = independentSuperBroken.min(indyFromHierarchy);
            if (indyFromHierarchy.isDependent()) {
                if (!afterMark.isNone() && ecTypeDebug(typeInfo)) {
                    System.out.println("ECTYPE " + typeInfo.fullyQualifiedName()
                                       + " DEPENDENT: super " + superTypeInfo.fullyQualifiedName());
                }
                return DEPENDENT;
            }
        }
        if (stopExternal) {
            return null;
        }
        if (!walked.isEmpty()) {
            Independent inherited = inheritedAbstractMethodsIndependent(typeInfo, walked);
            if (ecTypeDebug(typeInfo)) {
                System.out.println("ECTYPE " + typeInfo.fullyQualifiedName() + " independence walked="
                                   + walked.stream().map(TypeInfo::simpleName).toList() + " -> " + inherited);
            }
            if (inherited == null) return null;
            if (inherited.isDependent()) return DEPENDENT;
            indyFromHierarchy = inherited.min(indyFromHierarchy);
        }
        assert indyFromHierarchy.isAtLeastIndependentHc();

        Independent fromFieldsAndAbstractMethods = loopOverFieldsAndAbstractMethods(typeInfo, afterMark,
                skipSelfFields);
        if (fromFieldsAndAbstractMethods == null) {
            // Undecided: wait for the next iteration. min(null) is the left operand, so this used to read as
            // INDEPENDENT -- and it is not revised: go() never revisits an @Independent type, and the eventual
            // verdict is written once. Guava's Multimap was written @Independent while its abstract methods had no
            // verdict yet; its own computation settles on @Dependent (TestIndependenceNotWrittenWhileUndecided).
            // Cycle breaking still decides a type that never settles (go()).
            return null;
        }
        return indyFromHierarchy.min(fromFieldsAndAbstractMethods);
    }

    /**
     * The independence twin of {@code TypeImmutableAnalyzerImpl.inheritedAbstractMethodsNonModifying}. An interface's
     * independence is the min over its abstract methods; passing that verdict down as a cap hands every
     * implementation the exposure of methods it may well have overridden: vavr's {@code Option.None} overrides
     * {@code get()}, the one hc method of {@code Option}/{@code Value}, and still came out {@code @Independent(hc =
     * true)}, which kept the hc label on its immutability although it has no content at all
     * ({@code TestIndependenceThroughHierarchy}).
     * <p>
     * What {@code typeInfo} inherits from a walked interface are the abstract methods nothing on its own path
     * overrides or re-declares; each is judged by its own verdict, with the excuses the type's own abstract methods
     * get. An overriding implementation counts the way every concrete method does, through the fields it exposes;
     * a re-declaration is judged in the interface re-declaring it.
     *
     * @return the min over those methods, DEPENDENT as soon as one is dependent, null while one is undecided
     */
    private Independent inheritedAbstractMethodsIndependent(TypeInfo typeInfo, Set<TypeInfo> walked) {
        Independent result = INDEPENDENT;
        boolean undecided = false;
        for (TypeInfo anInterface : walked) {
            for (MethodInfo abstractMethod : anInterface.methods()) {
                if (!abstractMethod.isAbstract() || abstractMethod.isStatic()) continue;
                if (TypeImmutableAnalyzerImpl.coveredOnPath(typeInfo, anInterface, abstractMethod)) continue;
                Independent methodIndependent = abstractMethod.analysis().getOrNull(INDEPENDENT_METHOD,
                        ValueImpl.IndependentImpl.class);
                if (ecTypeDebug(typeInfo) && (methodIndependent == null || !methodIndependent.isIndependent())) {
                    System.out.println("ECTYPE " + typeInfo.fullyQualifiedName() + " inherits "
                                       + abstractMethod.fullyQualifiedName() + " -> " + methodIndependent);
                }
                if (methodIndependent == null) {
                    undecided = true;
                } else if (methodIndependent.isDependent()) {
                    if (!ignoreModificationsAccessor(abstractMethod) && !contractedIndependentHc(abstractMethod)) {
                        return DEPENDENT;
                    }
                } else {
                    result = result.min(forType(methodIndependent));
                }
                for (ParameterInfo pi : abstractMethod.parameters()) {
                    Independent paramIndependent = pi.analysis().getOrNull(INDEPENDENT_PARAMETER,
                            ValueImpl.IndependentImpl.class);
                    if (ecTypeDebug(typeInfo) && (paramIndependent == null || !paramIndependent.isIndependent())) {
                        System.out.println("ECTYPE " + typeInfo.fullyQualifiedName() + " inherits "
                                           + pi.fullyQualifiedName() + " -> " + paramIndependent);
                    }
                    if (paramIndependent == null) {
                        undecided = true;
                    } else if (paramIndependent.isDependent()) {
                        if (!contractedIndependentHcParam(pi)) return DEPENDENT;
                    } else {
                        result = result.min(forType(paramIndependent));
                    }
                }
            }
        }
        return undecided ? null : result;
    }

    /*
     What a type takes over from a method or a parameter: the level, and the methods it is dependent through. Not what the
     value says about other parameters and the return value: 'T apply(T t)' that keeps t and returns it has
     @Independent(hc=true, dependentReturnValue=true) on t, which says nothing about the type.
     */
    static Independent forType(Independent independent) {
        if (independent.linkToParametersReturnValue().isEmpty()) return independent;
        return new ValueImpl.IndependentImpl(independent.isIndependent() ? 2 : independent.isDependent() ? 0 : 1,
                Map.of(), independent.dependentMethods());
    }

    /** A source interface is always walked; a jar interface only when its abstract methods carry verdicts to walk
     *  by -- otherwise its type-level contract is all there is, and it is read as a verdict. */
    private static boolean walkable(TypeInfo typeInfo) {
        if (typeInfo == null || !typeInfo.isInterface()) return false;
        if (!typeInfo.compilationUnit().externalLibrary()) return true;
        for (MethodInfo methodInfo : typeInfo.methods()) {
            if (!methodInfo.isAbstract() || methodInfo.isStatic()) continue;
            if (methodInfo.analysis().getOrNull(INDEPENDENT_METHOD, ValueImpl.IndependentImpl.class) == null) {
                return false;
            }
            for (ParameterInfo pi : methodInfo.parameters()) {
                if (pi.analysis().getOrNull(INDEPENDENT_PARAMETER, ValueImpl.IndependentImpl.class) == null) {
                    return false;
                }
            }
        }
        return true;
    }

    private static void collectWalkable(TypeInfo start, Set<TypeInfo> walked, List<TypeInfo> byVerdict) {
        if (!walked.add(start)) return;
        for (ParameterizedType pt : start.interfacesImplemented()) {
            TypeInfo st = pt.typeInfo();
            if (walkable(st)) {
                collectWalkable(st, walked, byVerdict);
            } else if (st != null && !byVerdict.contains(st)) {
                byVerdict.add(st);
            }
        }
    }

    private static final boolean NO_LIB_SUPER_DEPENDENT = System.getenv("NOLIBSUPERDEPENDENT") != null;
    private static final Set<String> IMPLICIT_ROOTS = Set.of("java.lang.Object", "java.lang.Record", "java.lang.Enum");

    private Independent independentSuper(TypeInfo member, TypeInfo superTypeInfo,
                                         TypeImmutableAnalyzer.AfterMark afterMark) {
        if (!afterMark.isNone()) {
            // mirrors immutableSuper: after OUR mark the supertype has been marked too -- the transition belongs
            // to the object, not to one type -- so it is independent to the degree its after-mark immutability
            // implies. Never worse than what was computed unconditionally, hence the max.
            Value.EventuallyImmutable ev = superTypeInfo.analysis()
                    .getOrDefault(EVENTUALLY_IMMUTABLE_TYPE, ValueImpl.EventuallyImmutableImpl.NOT_EVENTUAL);
            if (ev.isEventual()) {
                Independent fromMark = ev.immutableAfterMark().toCorrespondingIndependent();
                Independent plain = superTypeInfo.analysis().getOrNull(INDEPENDENT_TYPE,
                        ValueImpl.IndependentImpl.class);
                return plain == null ? fromMark : fromMark.max(plain);
            }
            // EVENTUALCLUSTER: the supertype's own verdict is still circular (SumImpl waiting on
            // BinaryOperatorImpl, which forms-and-retracts on the wider ledger) -- the immutableSuper seed,
            // independence side: contribute independent-hc optimistically, witnessed for the contraction.
            // Without this the sub-impls' after-mark independence fell to the super's honest unconditional
            // @Dependent through the hierarchy min, and the dependence cap froze them at MUTABLE.
            if (eventualCluster.treatAsEventuallyImmutable(member, superTypeInfo, ev)) {
                Independent plain = superTypeInfo.analysis().getOrNull(INDEPENDENT_TYPE,
                        ValueImpl.IndependentImpl.class);
                Independent optimistic = ValueImpl.IndependentImpl.INDEPENDENT_HC;
                return plain == null ? optimistic : optimistic.max(plain);
            }
        }
        Independent ofType = superTypeInfo.analysis().getOrNull(INDEPENDENT_TYPE, ValueImpl.IndependentImpl.class);
        if (ofType != null) return ofType;
        /*
         A library supertype without a verdict will not get one in this run: neither the hints nor this analysis give
         it. Waiting for it left the subtype undecided in every configuration (a class extending ArrayList or
         AbstractList; the tier ratchet's direction check). Read it as @Dependent, as nothing is known about what it
         shares (Bart, 2026-12-14). Gate NOLIBSUPERDEPENDENT.
         */
        // java.lang.Object, Record and Enum are the implicit roots: no state of their own to share, so no reason for
        // @Dependent. Without hints loaded (a test with its own inspector) they have no verdict, and reading them as
        // @Dependent made every type dependent (TestSweepFieldWaitsForContentType); they keep waiting, as before.
        boolean library = superTypeInfo.compilationUnit().externalLibrary() && !IMPLICIT_ROOTS.contains(
                superTypeInfo.fullyQualifiedName());
        if (!superTypeInfo.isAbstract()) return library && !NO_LIB_SUPER_DEPENDENT ? DEPENDENT : null;
        // a source supertype gets a verdict of its own in this run: wait for it. The shortcut below sees only the
        // concrete methods, not the fields, abstract methods or supertypes, so it can say @Independent where the
        // type's own verdict says @Dependent; and type independence is never revisited once @Independent. Which
        // of the two a subtype read depended on thread timing in the pass after a MODREACH reset (guava's
        // FluentFuture.TrustedFuture, and below it TimeoutFuture and four more futures; #82).
        if (!NO_SUPER_WAIT && !superTypeInfo.compilationUnit().externalLibrary()) return null;
        Independent ofMethods = INDEPENDENT;
        for (MethodInfo methodInfo : superTypeInfo.constructorsAndMethods()) {
            if (!methodInfo.isAbstract()) {
                Independent ofMethod = methodInfo.analysis().getOrNull(INDEPENDENT_METHOD,
                        ValueImpl.IndependentImpl.class);
                if (ofMethod == null) return library && !NO_LIB_SUPER_DEPENDENT ? DEPENDENT : null;
                if (ofMethod.isDependent()) return DEPENDENT;
                ofMethods = ofMethods.min(ofMethod);
            }
        }
        return ofMethods;
    }

    private Independent loopOverFieldsAndAbstractMethods(TypeInfo typeInfo,
                                                         TypeImmutableAnalyzer.AfterMark afterMark,
                                                         boolean skipSelfFields) {
        boolean afterMarkMode = !afterMark.isNone();
        Independent independent = INDEPENDENT;
        for (FieldInfo fieldInfo : typeInfo.fields()) {
            if (skipSelfFields && typeInfo.equals(fieldInfo.type().bestTypeInfo())) continue;
            // AfterMark.fields() originally held only fields whose own TYPE is eventually immutable -- what
            // such a field exposes has itself become immutable at the mark. Since the container ride-along,
            // it also holds RAW container fields (a final List of committable content): committed content,
            // but a wrapper frozen by no mark -- if that wrapper ESCAPES through a dependent accessor, the
            // caller mutates our state post-mark. So the skip re-checks the original premise; a ride-along
            // container falls through to the dependent-exposure checks below (TestEventualPropagation.test7,
            // surfaced the day the cluster ran default-on).
            if (afterMark.fields().contains(fieldInfo)) {
                TypeInfo fieldType = fieldInfo.type().bestTypeInfo();
                boolean typeCommits = fieldType != null
                        && (eventuallyImmutable(fieldType).isEventual()
                            || immutableOf(fieldType).isAtLeastImmutableHC()
                            || eventualCluster.treatAsEventuallyImmutable(typeInfo, fieldType,
                                eventuallyImmutable(fieldType)));
                // a ride-along container is skippable when its wrapper is PROVABLY an immutable copy
                // (every write a copyOf/of-family call -- the cst-impl constructor discipline): no escape
                // can mutate such a wrapper, contract or no contract. The verification arm of
                // docs/design/eventual-design-improvements.md §4, syntactic and cheap.
                if (typeCommits || fieldWrapperProvablyImmutable(fieldInfo)) continue;
            }
            // an @IgnoreModifications field is manual hidden content (road §050): what is reachable through
            // it is disclaimed, so its independence verdict does not bear on the type's -- the twin of the
            // ungated skip in TypeImmutableAnalyzerImpl.loopOverFieldsAndMethods, and a no-op wherever no
            // field carries the annotation (the StatementImpl.propertyValueMap store held the entire
            // statement family at FinalFields-after-mark through this loop)
            if (fieldInfo.isIgnoreModifications()) continue;
            Independent fieldIndependent = fieldInfo.analysis().getOrNull(INDEPENDENT_FIELD,
                    ValueImpl.IndependentImpl.class);
            if (fieldIndependent == null) {
                independent = null;
            } else if (fieldIndependent.isDependent()) {
                if (!excused(typeInfo, afterMarkMode, false, fieldInfo.type())) {
                    if (afterMarkMode && ecTypeDebug(typeInfo)) {
                        System.out.println("ECTYPE " + typeInfo.fullyQualifiedName()
                                           + " DEPENDENT: field " + fieldInfo.name());
                    }
                    return DEPENDENT;
                }
            } else if (independent != null) {
                independent = independent.min(fieldIndependent);
            }
        }
        for (MethodInfo methodInfo : typeInfo.methods()) {
            if (methodInfo.isAbstract()) {
                boolean beforeMarkOnly = afterMark.methods().contains(methodInfo);
                Independent methodIndependent = methodInfo.analysis().getOrNull(INDEPENDENT_METHOD,
                        ValueImpl.IndependentImpl.class);
                if (methodIndependent == null) {
                    independent = null;
                } else if (methodIndependent.isDependent()) {
                    if (!ignoreModificationsAccessor(methodInfo)
                        && !contractedIndependentHc(methodInfo)
                        && !excused(typeInfo, afterMarkMode, beforeMarkOnly, methodInfo.returnType())
                        && !(afterMarkMode && EventualCluster.ENABLED && sharedContentCommits(typeInfo, methodInfo))) {
                        if (afterMarkMode && ecTypeDebug(typeInfo)) {
                            System.out.println("ECTYPE " + typeInfo.fullyQualifiedName()
                                               + " DEPENDENT: method " + methodInfo.name()
                                               + " returns " + methodInfo.returnType());
                        }
                        return DEPENDENT;
                    }
                } else if (independent != null) {
                    independent = independent.min(forType(methodIndependent));
                }
                for (ParameterInfo pi : methodInfo.parameters()) {
                    Independent paramIndependent = pi.analysis().getOrNull(INDEPENDENT_PARAMETER,
                            ValueImpl.IndependentImpl.class);
                    if (paramIndependent == null) {
                        independent = null;
                    } else if (paramIndependent.isDependent()) {
                        if (!contractedIndependentHcParam(pi)
                            && !excused(typeInfo, afterMarkMode, beforeMarkOnly, pi.parameterizedType())
                            && !(afterMarkMode && EventualCluster.ENABLED && sharedContentCommits(typeInfo, pi))) {
                            if (afterMarkMode && ecTypeDebug(typeInfo)) {
                                System.out.println("ECTYPE " + typeInfo.fullyQualifiedName()
                                                   + " DEPENDENT: parameter " + pi.fullyQualifiedName());
                            }
                            return DEPENDENT;
                        }
                    } else if (independent != null) {
                        independent = independent.min(forType(paramIndependent));
                    }
                }
            }
        }
        return independent;
    }

    /**
     * Whether one dependent exposure may be discounted after the mark. BOTH conditions must hold, and the second
     * is the whole point of the exercise:
     * <ol>
     * <li>the method can only run before the mark ({@code @Mark} or {@code @Only(before=)}, i.e. it is in
     * {@code AfterMark.methods()}), so it cannot be called to leak anything once the mark has been passed;</li>
     * <li>the type it exposes is <em>itself</em> eventually immutable.</li>
     * </ol>
     * The second condition is not belt-and-braces. A reference handed out <em>before</em> the mark survives it --
     * the caller keeps it -- so "cannot be called afterwards" alone would be unsound: the content would have
     * escaped while it was still mutable, and stay mutable. It is sound only when the escaped object is itself
     * frozen by a mark of its own, which is exactly the {@code TypeInfo.builder() -> TypeInspection.Builder}
     * shape: committing the builder makes further mutation throw. A method failing this keeps the type dependent,
     * after the mark as much as before.
     * <p>
     * EVENTUALCLUSTER, the wider after-mark form: under the cluster's joint transition, condition 2 is the
     * load-bearing one for ANY exposure, not just a before-mark-only method's. A dependent accessor callable
     * after the mark ({@code ConstantExpression.rewire()} exposing {@code Expression}) shares accessible
     * content that is committed once the exposed type's own marks have passed — a pre-mark leak survives the
     * mark as a reference to a now-frozen object, exactly the argument of clause 2. The exposed type may
     * itself still be circular, so the check accepts a cluster candidate through the witnessed seed, as
     * {@code immutableSuper} does; the contraction retracts if the candidate never proves. This was the last
     * cap of the constant-expression ring: their after-mark independence stayed {@code @Dependent}, which
     * the dependence cap turned into FINAL_FIELDS-after-mark, which {@code isMutable(@FinalFields)} then
     * spread to every sub-interface. Off the gate, only the original two-condition rule runs.
     */
    private boolean excused(TypeInfo member, boolean afterMarkMode, boolean beforeMarkOnly,
                            ParameterizedType exposed) {
        // a PURE type-parameter exposure (ConstantExpression.constant() returning T) is hidden content by
        // definition -- exactly what an immutable-hc verdict permits to be shared -- whatever the
        // over-conservative dependent verdict upstream says
        if (afterMarkMode && EventualCluster.ENABLED && exposed.arrays() == 0 && exposed.typeParameter() != null) {
            return true;
        }
        TypeInfo bestType = exposed.bestTypeInfo();
        if (bestType == null) return false;
        Value.EventuallyImmutable ev = eventuallyImmutable(bestType);
        if (beforeMarkOnly && ev.isEventual()) return true; // the original, ungated rule
        if (afterMarkMode && EventualCluster.ENABLED) {
            if (ev.isEventual()) return true;
            // a fortiori (the discharge rule of isEventuallyImmutableFieldType, mirrored on the exposure
            // side): an UNCONDITIONALLY immutable-hc wrapper (Either, from the support aapi) has no
            // accessible mutable layer, so handing it out shares hidden content only -- whatever the
            // over-conservative dependent verdict upstream says. No lean is witnessed: the verdict is
            // unconditional.
            if (immutableOf(bestType).isAtLeastImmutableHC()) return true;
            return eventualCluster.treatAsEventuallyImmutable(member, bestType, ev);
            // NB a "container of committable content" clause stood here briefly (2026-08-01) and was
            // removed the same day: it promoted a type leaking a raw mutable ArrayList (the wrapper
            // itself is frozen by no mark) -- TestEventualPropagation.test7 caught it the moment the
            // cluster ran default-on. The Set.copyOf-backed exposures it was written for are the
            // TRUSTED-LEAF case instead: see contractedIndependentHc.
        }
        return false;
    }

    /** {@code IMMUTABLE_TYPE} with the {@link ContractReader} fallback for a jar type whose contract was
     *  never materialised into {@code analysis()} -- as in {@code TypeEventualAnalyzerImpl.immutableOf}. */
    private final Map<TypeInfo, Value.Immutable> immutableCache = new ConcurrentHashMap<>();

    private Value.Immutable immutableOf(TypeInfo typeInfo) {
        Value.Immutable fromAnalysis = typeInfo.analysis().getOrNull(IMMUTABLE_TYPE, ValueImpl.ImmutableImpl.class);
        if (fromAnalysis != null) return fromAnalysis;
        return immutableCache.computeIfAbsent(typeInfo, ti ->
                contractReader.contracts(ti).get(IMMUTABLE_TYPE) instanceof Value.Immutable i
                        ? i : ValueImpl.ImmutableImpl.MUTABLE);
    }

    /**
     * A getter handing out an {@code @IgnoreModifications} store ({@code FieldInspection.analysisOfInitializer()}
     * returning the {@code PropertyValueMap} overlay): the value is manual hidden content (road §050), so
     * exposing it is hidden-content sharing, not dependence — the independence twin of the eventual walk's
     * {@code isIgnoreModificationsAccessor} and the field loops' skips. An abstract accessor carries no getset
     * mark of its own, so the IMPLEMENTATIONS are consulted, as in {@code EventualCluster.hasSetters}.
     * Annotation-driven: a no-op wherever no field carries the annotation.
     */
    private boolean ignoreModificationsAccessor(MethodInfo methodInfo) {
        if (isIgnoreModAccessor(methodInfo)) return true;
        if (!Util.unionOverImplementations(methodInfo)) return false;
        for (MethodInfo im : methodInfo.analysis()
                .getOrDefault(IMPLEMENTATIONS, ValueImpl.SetOfMethodInfoImpl.EMPTY).methodInfoSet()) {
            if (isIgnoreModAccessor(im)) return true;
        }
        return false;
    }

    /**
     * A hand-written {@code @Independent(hc=true)} on the accessor — the TRUSTED-LEAF compromise
     * (docs/design/eventual-design-improvements.md §4): the runtime immutability of a {@code Set.copyOf}-backed
     * exposure ({@code FieldInspection.fieldModifiers()}) is not computable from the declared type, so the
     * contract states it, and contracts win — read through the {@link ContractReader}, as everywhere.
     */
    private final Map<MethodInfo, Independent> contractedIndependentCache = new ConcurrentHashMap<>();

    private boolean contractedIndependentHc(MethodInfo methodInfo) {
        return contractedIndependentCache.computeIfAbsent(methodInfo, mi ->
                        contractReader.contracts(mi).get(INDEPENDENT_METHOD) instanceof Independent i ? i : DEPENDENT)
                .isAtLeastIndependentHc();
    }

    private final AnalysisHelper analysisHelper = new AnalysisHelper();

    /**
     * EVENTUALCLUSTER, the parameter's side of {@link #excused}. A parameter is {@code @Dependent} when the argument
     * ends up sharing a field of the instance whose type is not at least immutable-hc ({@code worstLinkToFields}).
     * {@link #excused} asks whether the PARAMETER'S type commits at the mark, which is the right question for a
     * returned object but the wrong one here: {@code Element.print(Qualification)} hands this element's
     * {@code TypeInfo}/{@code MethodInfo} to a qualification that is a mutable collector and never commits, while
     * what it SHARES -- the Info objects -- is eventually immutable. After the mark, such an argument holds committed
     * content only. So: every implementation's parameter is independent, or each link from it into the instance
     * reaches a field whose type commits (eventual, unconditionally immutable-hc, or the witnessed cluster seed).
     * An undecided implementation or link waits (false).
     */
    private static final int MAX_DISCLAIMED_DEPTH = 3;

    /**
     * Does {@code methodInfo} return an {@code @IgnoreModifications} store, or nothing at all? A getter of such a
     * field; a body that only throws (a builder's placeholder); a body {@code return callee(...)} forwarding to such
     * a method; or an abstract method all of whose implementations are such methods.
     */
    private static boolean handsOutDisclaimedContent(MethodInfo methodInfo, int depth) {
        if (depth > MAX_DISCLAIMED_DEPTH) return false;
        Value.FieldValue fieldValue = methodInfo.getSetField();
        if (fieldValue != null && fieldValue.field() != null && !fieldValue.setter()) {
            return fieldValue.field().analysis()
                    .getOrDefault(io.codelaser.maddi.cst.impl.analysis.PropertyImpl.IGNORE_MODIFICATIONS_FIELD, ValueImpl.BoolImpl.FALSE).isTrue();
        }
        if (methodInfo.isAbstract()) {
            Value.SetOfMethodInfo implementations = methodInfo.analysis()
                    .getOrDefault(IMPLEMENTATIONS, ValueImpl.SetOfMethodInfoImpl.EMPTY);
            if (implementations.isEmpty()) return false;
            for (MethodInfo implementation : implementations.methodInfoSet()) {
                if (!handsOutDisclaimedContent(implementation, depth + 1)) return false;
            }
            return true;
        }
        if (Util.isThrowOnlyPlaceholder(methodInfo)) return true;
        var statements = methodInfo.methodBody().statements();
        if (statements.size() == 1
            && statements.getFirst() instanceof io.codelaser.maddi.cst.api.statement.ReturnStatement rs
            && rs.expression() instanceof MethodCall mc) {
            return handsOutDisclaimedContent(mc.methodInfo(), depth + 1);
        }
        return false;
    }

    private boolean sharedContentCommits(TypeInfo member, ParameterInfo abstractParameter) {
        return sharedContentCommits(member, abstractParameter.methodInfo(), abstractParameter.index(),
                abstractParameter.fullyQualifiedName());
    }

    /** The same rule for an abstract method's RETURN VALUE ({@code Element.typesReferenced}: a fresh
     *  {@code Stream<TypeReference>} over the element's TypeInfo fields -- {@code Stream} never commits, the shared
     *  TypeInfos do). */
    private boolean sharedContentCommits(TypeInfo member, MethodInfo abstractMethod) {
        return sharedContentCommits(member, abstractMethod, -1, abstractMethod.fullyQualifiedName());
    }

    private static final boolean NO_DISCLAIMED_ARGUMENT = Gate.isSet("NODISCLAIMEDARGUMENT");

    private static boolean linksToDisclaimedField(Link link) {
        return Util.firstRealVariable(link.to()) instanceof FieldReference fr && fr.scopeIsRecursivelyThis()
               && fr.isIgnoreModifications();
    }

    // gate: a field holding an immutable copy is judged by its declared type here
    private static final boolean NO_COPY_COMMITS = Gate.isSet("NOCOPYCOMMITS");

    /*
     The link reaches a field of the instance as a whole, and the object in it is immutable whatever the declared type
     says ('this.alternatives = List.copyOf(alternatives)', DynamicImmutabilityInference): only its elements are
     shared, and those commit. ParameterizedTypeImpl.applyTranslation(.., translate), 'translate.§<$$>s ≥
     this.alternatives', made ParameterizedType dependent after its mark. DynamicImmutability.ofField does not cover
     it: it asks for elements that are immutable already, not after the mark.
     */
    private boolean copyOfCommittingContent(TypeInfo member, Link link) {
        if (NO_COPY_COMMITS) return false;
        FieldInfo field = LinkToField.wholeFieldOfThis(link);
        return field != null && DynamicImmutability.ofFieldObject(field) != null
               && argumentsCommit(member, field.type());
    }

    private boolean argumentsCommit(TypeInfo member, ParameterizedType type) {
        for (ParameterizedType arg : type.parameters()) {
            if (arg.arrays() == 0 && arg.bestTypeInfo() == null) continue; // hidden content
            if (!commits(member, arg)) return false;
        }
        return true;
    }

    // immutable already, or after the mark, its type arguments too
    private boolean commits(TypeInfo member, ParameterizedType type) {
        if (type == null || type.arrays() > 0 || type.bestTypeInfo() == null) return false;
        TypeInfo best = type.bestTypeInfo();
        Value.EventuallyImmutable ev = eventuallyImmutable(best);
        return (ev.isEventual() || immutableOf(best).isAtLeastImmutableHC()
                || eventualCluster.treatAsEventuallyImmutable(member, best, ev)) && argumentsCommit(member, type);
    }

    /** @param parameterIndex -1 for the return value */
    private boolean sharedContentCommits(TypeInfo member, MethodInfo abstractMethod, int parameterIndex,
                                         String what) {
        if (!Util.unionOverImplementations(abstractMethod)) return false;
        Value.SetOfMethodInfo implementations = abstractMethod.analysis()
                .getOrDefault(IMPLEMENTATIONS, ValueImpl.SetOfMethodInfoImpl.EMPTY);
        if (implementations.isEmpty()) return false;
        for (MethodInfo implementation : implementations.methodInfoSet()) {
            Independent independent;
            if (parameterIndex < 0) {
                independent = implementation.analysis().getOrNull(INDEPENDENT_METHOD, ValueImpl.IndependentImpl.class);
            } else {
                if (parameterIndex >= implementation.parameters().size()) return false;
                independent = implementation.parameters().get(parameterIndex).analysis()
                        .getOrNull(INDEPENDENT_PARAMETER, ValueImpl.IndependentImpl.class);
            }
            if (independent == null) return false;
            if (!independent.isDependent()) continue;
            // FieldInfoImpl.analysisOfInitializer(): 'return inspection.get().analysisOfInitializer()', the
            // inspection's @IgnoreModifications analysis map. Disclaimed content (road §050), as for analysis()
            // itself: whatever a caller does through it does not count against the type (#133). Gate NODISCLAIMEDRETURN.
            if (parameterIndex < 0 && !NO_DISCLAIMED_RETURN && handsOutDisclaimedContent(implementation, 0)) continue;
            MethodLinkedVariables mlv = implementation.analysis().getOrNull(METHOD_LINKS,
                    MethodLinkedVariablesImpl.class);
            if (mlv == null || parameterIndex >= mlv.ofParameters().size()) return false;
            for (Link link : parameterIndex < 0 ? mlv.ofReturnValue() : mlv.ofParameters().get(parameterIndex)) {
                Value.Immutable reached = LinkToField.immutableOfLinkedField(link, implementation, analysisHelper);
                if (reached == null) {
                    if (LinkToField.reachesJudgeableField(link, implementation)) return false;
                    continue;
                }
                if (!reached.isMutable()) continue;
                // MethodInfoImpl.rewirePhase3(infoMap), 'infoMap.§m ≡ this.propertyValueMap.§m': disclaimed content, as
                // for a return value above
                if (parameterIndex >= 0 && !NO_DISCLAIMED_ARGUMENT && linksToDisclaimedField(link)) continue;
                ParameterizedType reachedType = LinkToField.reachedFieldType(link, implementation);
                TypeInfo reachedTypeInfo = reachedType == null ? null : reachedType.bestTypeInfo();
                if (reachedTypeInfo == null) return false;
                Value.EventuallyImmutable ev = eventuallyImmutable(reachedTypeInfo);
                if (!ev.isEventual() && !immutableOf(reachedTypeInfo).isAtLeastImmutableHC()
                    && !eventualCluster.treatAsEventuallyImmutable(member, reachedTypeInfo, ev)
                    && !copyOfCommittingContent(member, link)
                    && !commits(member, LinkToField.contentOnInstanceSide(link))) {
                    if (ecTypeDebug(member)) {
                        System.out.println("ECTYPE " + member.fullyQualifiedName() + " " + what
                                           + " shares non-committing "
                                           + reachedTypeInfo.fullyQualifiedName() + " in " + implementation);
                    }
                    return false;
                }
            }
        }
        return true;
    }

    // the parameter twin (Expression.translate's translationMap, the quest E cap): an inline
    // @Independent(hc = true) on an abstract method's parameter states the argument sees at most
    // hidden content of the receiver -- a lookup key, not linked mutable state
    private final Map<ParameterInfo, Independent> contractedParamIndependentCache = new ConcurrentHashMap<>();

    private boolean contractedIndependentHcParam(ParameterInfo parameterInfo) {
        return contractedParamIndependentCache.computeIfAbsent(parameterInfo, pi ->
                        contractReader.contracts(pi).get(INDEPENDENT_PARAMETER) instanceof Independent i ? i : DEPENDENT)
                .isAtLeastIndependentHc();
    }

    // the verification arm: every write to the field (initializer + constructor assignments) is an
    // immutable-copy expression, so the wrapper the accessors hand out cannot be mutated by any caller
    private final Map<FieldInfo, Boolean> wrapperImmutableCache = new ConcurrentHashMap<>();

    private boolean fieldWrapperProvablyImmutable(FieldInfo fieldInfo) {
        return wrapperImmutableCache.computeIfAbsent(fieldInfo, f -> {
            List<Expression> writes = new ArrayList<>();
            Expression init = f.initializer();
            if (init != null && !init.isEmpty()) writes.add(init);
            for (MethodInfo ctor : f.owner().constructors()) {
                if (ctor.methodBody().isEmpty()) continue;
                ctor.methodBody().visit(e -> {
                    if (e instanceof Assignment a
                        && a.variableTarget() instanceof FieldReference fr
                        && fr.scopeIsThis() && f.equals(fr.fieldInfo())) {
                        writes.add(a.value());
                    }
                    return true;
                });
            }
            return !writes.isEmpty() && writes.stream()
                    .allMatch(TypeIndependentAnalyzerImpl::immutableCopyExpression);
        });
    }

    // Kotlin's copies are copies, not immutable ones: toList/toSet/toMap return a fresh ArrayList, LinkedHashSet,
    // LinkedHashMap; listOf(a, b) is Arrays.asList, setOf/mapOf a LinkedHashSet/Map. A getter hands out a mutable
    // wrapper. Only the empty singletons cannot be mutated.
    private static final Set<String> KOTLIN_COPIES = Set.of("emptyList", "emptySet", "emptyMap");

    private static boolean immutableCopyExpression(Expression expr) {
        if (expr instanceof NullConstant) {
            return true; // a null wrapper cannot be mutated; the null-tolerant copyOf ternary shape
        }
        if (expr instanceof Cast c) {
            return immutableCopyExpression(c.expression());
        }
        if (expr instanceof EnclosedExpression ee) {
            return immutableCopyExpression(ee.inner());
        }
        if (expr instanceof InlineConditional ic) {
            return immutableCopyExpression(ic.ifTrue()) && immutableCopyExpression(ic.ifFalse());
        }
        if (expr instanceof MethodCall mc) {
            MethodInfo mi = mc.methodInfo();
            String name = mi.name();
            if (("copyOf".equals(name) || "of".equals(name)) && mi.isStatic()) {
                String owner = mi.typeInfo().fullyQualifiedName();
                return "java.util.List".equals(owner) || "java.util.Set".equals(owner)
                       || "java.util.Map".equals(owner);
            }
            // the Kotlin spellings that are immutable (CodeLaser/maddi#87): the empty collections, static members of
            // the kotlin.collections facades
            if (mi.isStatic() && KOTLIN_COPIES.contains(name)
                && mi.typeInfo().fullyQualifiedName().startsWith("kotlin.collections.")) {
                return true;
            }
            if ("requireNonNull".equals(name) && !mc.parameterExpressions().isEmpty()) {
                return immutableCopyExpression(mc.parameterExpressions().getFirst());
            }
        }
        return false;
    }

    private static boolean isIgnoreModAccessor(MethodInfo methodInfo) {
        Value.FieldValue fieldValue = methodInfo.getSetField();
        return fieldValue != null && fieldValue.field() != null && !fieldValue.setter()
               && fieldValue.field().analysis()
                       .getOrDefault(IGNORE_MODIFICATIONS_FIELD, ValueImpl.BoolImpl.FALSE).isTrue();
    }

    /** As {@code TypeEventualAnalyzerImpl.eventuallyImmutable}: analysis first, hand-written contract as fallback. */
    private Value.EventuallyImmutable eventuallyImmutable(TypeInfo typeInfo) {
        Value.EventuallyImmutable fromAnalysis = typeInfo.analysis()
                .getOrDefault(EVENTUALLY_IMMUTABLE_TYPE, ValueImpl.EventuallyImmutableImpl.NOT_EVENTUAL);
        if (fromAnalysis.isEventual()) return fromAnalysis;
        return eventuallyImmutableCache.computeIfAbsent(typeInfo, ti ->
                contractReader.contracts(ti).get(EVENTUALLY_IMMUTABLE_TYPE) instanceof Value.EventuallyImmutable e
                        ? e : ValueImpl.EventuallyImmutableImpl.NOT_EVENTUAL);
    }
}

