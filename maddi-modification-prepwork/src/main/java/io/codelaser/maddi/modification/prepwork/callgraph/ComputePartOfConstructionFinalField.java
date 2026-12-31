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

package io.codelaser.maddi.modification.prepwork.callgraph;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.codelaser.maddi.callgraph.ComputeCallGraph;
import io.codelaser.maddi.cst.api.analysis.Property;
import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.PropertyInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.statement.Statement;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.graph.G;
import io.codelaser.maddi.graph.V;
import io.codelaser.maddi.graph.util.TimedLogger;
import io.codelaser.maddi.modification.prepwork.variable.VariableData;
import io.codelaser.maddi.modification.prepwork.variable.VariableInfoContainer;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;

public class ComputePartOfConstructionFinalField {
    private static final Logger LOGGER = LoggerFactory.getLogger(ComputePartOfConstructionFinalField.class);
    private static final TimedLogger TIMED_LOGGER = new TimedLogger(LOGGER, 1000);

    public static final Value.SetOfInfo EMPTY_PART_OF_CONSTRUCTION = new ValueImpl.SetOfInfoImpl(Set.of());
    // INTRINSIC: re-derived here from the type's own constructors/methods on every prepwork run.
    public static final Property PART_OF_CONSTRUCTION = new PropertyImpl("partOfConstructionType",
            EMPTY_PART_OF_CONSTRUCTION, Property.AnalysisTier.INTRINSIC);

    /**
     * CodeLaser/maddi-mod#83: the private methods of a type that nothing can call. Their writes are no modifications:
     * a field written only there, and in construction, stays effectively final, and what they do to a field's object
     * does not modify the field. A private method is unreachable when neither the constructors nor the non-private
     * methods of its primary type reach it (the call graph has the edges of method references, lambdas and anonymous
     * bodies too, and none of javadoc links). It stays reachable when a framework may call it:
     * <ul>
     *     <li>it carries an annotation from outside {@code java.lang} ({@code @Subscribe}, {@code @JsonSetter},
     *     {@code @PostLoad}, ...), or a method that does reaches it;</li>
     *     <li>it is a static initializer, run by the JVM; its writes count, as they did before this lane;</li>
     *     <li>it is a serialization hook run on a live object: {@code writeObject}, {@code writeReplace},
     *     {@code readResolve}. ({@code readObject} and {@code readObjectNoData} rebuild the object: they count as
     *     construction.)</li>
     * </ul>
     * Only methods declared directly in the type: a lambda's or a local type's method is never in this set, so its
     * writes count, as they do in construction. INTRINSIC, like {@link #PART_OF_CONSTRUCTION}.
     */
    public static final Property UNREACHABLE = new PropertyImpl("unreachableMethodsType",
            EMPTY_PART_OF_CONSTRUCTION, Property.AnalysisTier.INTRINSIC);

    /**
     * Writes to a field of {@code owner} in {@code methodInfo} are no modifications of the field: a constructor, part
     * of construction, or never called (#83).
     */
    public static boolean writesAreNoModification(TypeInfo owner, MethodInfo methodInfo) {
        if (methodInfo.isConstructor()) return true;
        Value.SetOfInfo poc = owner.analysis().getOrDefault(PART_OF_CONSTRUCTION, EMPTY_PART_OF_CONSTRUCTION);
        return poc.infoSet().contains(methodInfo) || neverCalled(owner, methodInfo);
    }

    /** Is {@code methodInfo} a private method of {@code owner} that nothing can call (#83)? */
    public static boolean neverCalled(TypeInfo owner, MethodInfo methodInfo) {
        Value.SetOfInfo unreachable = owner.analysis().getOrDefault(UNREACHABLE, EMPTY_PART_OF_CONSTRUCTION);
        return unreachable.infoSet().contains(methodInfo);
    }

    private final boolean parallel;
    private final AtomicInteger count = new AtomicInteger();

    public ComputePartOfConstructionFinalField(boolean parallel) {
        this.parallel = parallel;
    }

    /*
    We must have all constructors and methods, also those in anonymous types. Extracting them from the call graph
    is cheaper than visiting
     */
    /**
     * @param bodiesAnalyzed a primary type for which this returns false is LEFT UNDECIDED — neither
     *                       {@code PART_OF_CONSTRUCTION} nor {@code FINAL_FIELD} is written for it or its subtypes.
     *                       <p>
     *                       Both values are derived from method BODIES: {@link #isAssigned} reads the
     *                       {@code VariableData} of a method's last statement, and returns {@code false} when there
     *                       is none. That makes "no body analyzed" indistinguishable from "no assignment found", so
     *                       computing over a type whose bodies we do not have silently manufactures evidence of
     *                       absence — and since a private field starts at "effectively final" and is only knocked
     *                       down by such evidence, the error runs in the UNSOUND direction, which
     *                       {@code DynamicImmutabilityInference} gates on. Two populations reach the call graph
     *                       without bodies: source types merely REACHED through it (the caller prepped one primary
     *                       type at a time) — the case this was found through — and BINARY types whose methods
     *                       {@code handleMethodCall} kept because {@code externalsToAccept} admitted them, which
     *                       have no body at all. Measured, the second population is small: the whole
     *                       jfocus-refactor-service suite leaves at most one binary type (a {@code java.util}
     *                       collection class) undecided per run, and maddi's own runs none at all, since both
     *                       {@code RunAnalyzer}s pass {@code externalsToAccept = _ -> false}.
     *                       <p>
     *                       Leaving them undecided is safe because absence degrades conservatively at every
     *                       consumer: an absent {@code FINAL_FIELD} reads as "not final" through
     *                       {@code FieldInfoImpl.isPropertyFinal}'s {@code getOrDefault}, and an absent
     *                       {@code PART_OF_CONSTRUCTION} reads as the empty set, so every assignment counts. It
     *                       costs precision on library-typed fields, never soundness. (Compare
     *                       {@code GuardAnalyzerImpl}: "a default is not a decision".)
     *                       <p>
     *                       NOTE: the predicate is per primary type, but the evidence gap can be per method — under
     *                       {@code doNotRecurseIntoAnonymous} a prepped type still holds lambda/anonymous methods
     *                       without {@code VariableData}, and {@link #isAssigned} stays silent about those.
     */
    public void go(G<Info> cg, Predicate<TypeInfo> bodiesAnalyzed) {
        lazyInitWrittenElsewhere = lazyInitWrittenElsewhere(cg);
        if (parallel) {
            cg.vertices().parallelStream()
                    .filter(v -> v.t() instanceof MethodInfo)
                    .map(v -> (MethodInfo) v.t())
                    .collect(Collectors.groupingByConcurrent(MethodInfo::primaryType, Collectors.toList()))
                    .entrySet().parallelStream().forEach(e -> { // a primary type's values are written by its own go only
                        if (bodiesAnalyzed.test(e.getKey())) internalGo(e.getKey(), e.getValue(), cg);
                    });
        } else {
            cg.vertices().stream()
                    .filter(v -> v.t() instanceof MethodInfo)
                    .map(v -> (MethodInfo) v.t())
                    .collect(Collectors.groupingBy(MethodInfo::primaryType, Collectors.toList()))
                    .forEach((primaryType, methodsAndConstructors) -> {
                        if (bodiesAnalyzed.test(primaryType)) internalGo(primaryType, methodsAndConstructors, cg);
                    });
        }
    }

    private void internalGo(TypeInfo typeInfo, List<MethodInfo> constructorsAndMethodsOfPrimaryType, G<Info> callGraph) {
        TIMED_LOGGER.info("Done {}", count);
        count.incrementAndGet();

        typeInfo.subTypes().forEach(st -> internalGo(st, constructorsAndMethodsOfPrimaryType, callGraph));

        Value.SetOfInfo setOfInfo = typeInfo.analysis().getOrNull(PART_OF_CONSTRUCTION, ValueImpl.SetOfInfoImpl.class);
        if (setOfInfo != null) {
            return; // we're going to assume that all FINAL_FIELDS are set as well
        }

        Lanes lanes = computePartOfConstruction(typeInfo, constructorsAndMethodsOfPrimaryType, callGraph);
        Set<MethodInfo> partOfConstruction = lanes.partOfConstruction;
        typeInfo.analysis().set(PART_OF_CONSTRUCTION, new ValueImpl.SetOfInfoImpl(partOfConstruction));
        if (!lanes.unreachable.isEmpty()) {
            typeInfo.analysis().set(UNREACHABLE, new ValueImpl.SetOfInfoImpl(lanes.unreachable));
        }
        Map<FieldInfo, Set<MethodInfo>> assigningMethods = new HashMap<>();
        Map<FieldInfo, Boolean> effectivelyFinalFieldMap = computeEffectivelyFinalFields(typeInfo, callGraph,
                partOfConstruction, lanes.unreachable, constructorsAndMethodsOfPrimaryType, assigningMethods);
        for (Map.Entry<FieldInfo, Boolean> entry : effectivelyFinalFieldMap.entrySet()) {
            FieldInfo fieldInfo = entry.getKey();
            boolean isEffectivelyFinal = entry.getValue();
            if (!fieldInfo.analysis().haveAnalyzedValueFor(PropertyImpl.FINAL_FIELD)) {
                fieldInfo.analysis().set(PropertyImpl.FINAL_FIELD, ValueImpl.BoolImpl.from(isEffectivelyFinal));
            }
            // maddi#208: a non-final field whose only writes are a memo is disclaimed like @IgnoreModifications
            if (!isEffectivelyFinal && !fieldInfo.isPropertyFinal()
                && LazyCacheField.isLazyCache(fieldInfo, assigningMethods.getOrDefault(fieldInfo, Set.of()),
                    f -> f.isFinal() || effectivelyFinalFieldMap.getOrDefault(f, false),
                    lazyInitWrittenElsewhere.contains(fieldInfo))) {
                LazyCacheField.mark(fieldInfo);
            }
        }
    }

    private Map<FieldInfo, Boolean> computeEffectivelyFinalFields(TypeInfo typeInfo, G<Info> callGraph,
                                                                  Set<MethodInfo> partOfConstruction,
                                                                  Set<MethodInfo> unreachable,
                                                                  List<MethodInfo> constructorsAndMethodsOfPrimaryType,
                                                                  Map<FieldInfo, Set<MethodInfo>> assigningMethods) {
        Map<FieldInfo, Boolean> effectivelyFinalFieldMap = new HashMap<>();
        for (FieldInfo fieldInfo : typeInfo.fields()) {
            assert fieldInfo.access() != null : "Field " + fieldInfo + " has null access.";
            boolean isFinal = fieldInfo.isPropertyFinal() || fieldInfo.access().isPrivate();
            Boolean prev = effectivelyFinalFieldMap.put(fieldInfo, isFinal);
            assert prev == null;

            // edges from field to method: these exist for methods declared directly in the field's owner
            // (see ComputeCallGraph.handleFieldAccess)
            V<Info> v = callGraph.vertex(fieldInfo);
            if (v != null) {
                Map<V<Info>, Long> edges = callGraph.edges(v);
                if (edges != null) {
                    for (Map.Entry<V<Info>, Long> entry : edges.entrySet()) {
                        if (entry.getKey().t() instanceof MethodInfo methodInfo
                            && !unreachable.contains(methodInfo)
                            && notInConstructionOfSameStaticType(methodInfo, fieldInfo, partOfConstruction)) {
                            // so methodInfo references toField... check whether that is an assignment, or simply a read
                            if (isAssigned(methodInfo, fieldInfo)) {
                                effectivelyFinalFieldMap.put(fieldInfo, false);
                                assigningMethods.computeIfAbsent(fieldInfo, _ -> new HashSet<>()).add(methodInfo);
                            }
                        }
                    }
                }
            }

            // a field can also be assigned from a method declared in ANY other type of the same primary type:
            // a lambda / anonymous / local type enclosed by the owner, but equally the ENCLOSING type of a nested
            // owner or a sibling nested type -- Java grants the whole compilation unit access to a nested type's
            // private fields (fernflower's ClassesProcessor reassigns ClassesProcessor.Inner's fields). Such methods
            // have no field->method edge (their typeInfo is not the owner), so we check them directly. isAssigned
            // returns false when the method does not assign the field.
            // (also for a field already known to be non-final: a memo field must have no writer elsewhere, and a
            // writer in another type disqualifies it in LazyCacheField.isLazyCache)
            boolean finalSoFar = effectivelyFinalFieldMap.get(fieldInfo);
            if (finalSoFar || assigningMethods.containsKey(fieldInfo)) {
                for (MethodInfo methodInfo : constructorsAndMethodsOfPrimaryType) {
                    TypeInfo methodType = methodInfo.typeInfo();
                    if (methodType != fieldInfo.owner()
                        && notInConstructionOfSameStaticType(methodInfo, fieldInfo, partOfConstruction)
                        && isAssigned(methodInfo, fieldInfo)) {
                        effectivelyFinalFieldMap.put(fieldInfo, false);
                        assigningMethods.computeIfAbsent(fieldInfo, _ -> new HashSet<>()).add(methodInfo);
                        if (finalSoFar) break;
                    }
                }
            }
        }
        return effectivelyFinalFieldMap;
    }

    /*
    only in the part of construction of the same static type, we can ignore assignments.
     */
    private boolean notInConstructionOfSameStaticType(MethodInfo methodInfo, FieldInfo toField, Set<MethodInfo> partOfConstruction) {
        if (!partOfConstruction.contains(methodInfo)) return true;
        TypeInfo firstStaticOfMethod = firstStatic(methodInfo.typeInfo());
        TypeInfo firstStaticOfField = firstStatic(toField.owner());
        return firstStaticOfField != firstStaticOfMethod;
    }

    private static TypeInfo firstStatic(TypeInfo typeInfo) {
        if (typeInfo.isPrimaryType() || typeInfo.isStatic()) return typeInfo;
        if (typeInfo.enclosingMethod() != null) return firstStatic(typeInfo.enclosingMethod().typeInfo());
        return firstStatic(typeInfo.compilationUnitOrEnclosingType().getRight());
    }

    // see lazyInitWrittenElsewhere(G)
    private Set<FieldInfo> lazyInitWrittenElsewhere = Set.of();

    /*
     The package-private @LazyInit fields that a method of another primary type writes: not a cache of their owner
     (CodeLaser/maddi-mod#314). The writers in the owner's own primary type are found with its other fields'.
     */
    private Set<FieldInfo> lazyInitWrittenElsewhere(G<Info> cg) {
        Set<FieldInfo> candidates = cg.vertices().stream().map(V::t).filter(i -> i instanceof FieldInfo)
                .map(i -> (FieldInfo) i).filter(LazyCacheField::isPackagePrivateLazyInit).collect(Collectors.toSet());
        if (candidates.isEmpty()) return Set.of();
        Set<FieldInfo> written = java.util.concurrent.ConcurrentHashMap.newKeySet();
        var vertices = parallel ? cg.vertices().parallelStream() : cg.vertices().stream();
        vertices.filter(v -> v.t() instanceof MethodInfo).map(v -> (MethodInfo) v.t()).forEach(mi -> {
            Statement last = mi.methodBody() == null ? null : mi.methodBody().lastStatement();
            VariableData vd = last == null || last.isSynthetic() ? null : VariableDataImpl.of(last);
            if (vd == null) return;
            vd.variableInfoContainerStream().forEach(vic -> {
                if (vic.variable() instanceof FieldReference fr && candidates.contains(fr.fieldInfo())
                    && fr.fieldInfo().owner().primaryType() != mi.primaryType()
                    && !vic.best().assignments().isEmpty()) {
                    written.add(fr.fieldInfo());
                }
            });
        });
        return written;
    }

    private boolean isAssigned(MethodInfo methodInfo, FieldInfo fieldInfo) {
        Statement lastStatement = methodInfo.methodBody().lastStatement();
        if (lastStatement == null || lastStatement.isSynthetic()) return false;
        VariableData vd = VariableDataImpl.of(lastStatement);
        if (vd == null) return false; // body not analyzed (e.g. doNotRecurseIntoAnonymous): nothing to inspect
        return vd.variableInfoContainerStream()
                .filter(vic -> vic.variable() instanceof FieldReference fr && fr.fieldInfo() == fieldInfo)
                .map(VariableInfoContainer::best)
                .anyMatch(vi -> !vi.assignments().isEmpty());
    }

    private record Lanes(Set<MethodInfo> partOfConstruction, Set<MethodInfo> unreachable) {
    }

    private Lanes computePartOfConstruction(TypeInfo typeInfo,
                                            List<MethodInfo> constructorsAndMethodsOfPrimaryType,
                                            G<Info> callGraph) {
        Set<MethodInfo> calledFromConstruction = new HashSet<>();
        Set<MethodInfo> calledFromOutside = new HashSet<>();
        // #83: the private methods a framework may call, and what they reach: neither construction nor unreachable
        Set<MethodInfo> calledByFramework = new HashSet<>();

        boolean changes = true;
        while (changes) {
            changes = false;
            for (MethodInfo methodInfo : constructorsAndMethodsOfPrimaryType) {
                if (methodInfo.isConstructor() || isDeserializationHook(methodInfo) || isInitAccessor(methodInfo)) {
                    changes |= calledFromConstruction.add(methodInfo);
                } else if (calledByFramework(methodInfo)) {
                    changes |= calledByFramework.add(methodInfo);
                } else if (methodInfo.access() == null || !methodInfo.access().isPrivate()) {
                    // a null access is only possible for a method left partially built by a dropped (fault-
                    // isolated) compilation unit; treat it conservatively as non-private (called from outside)
                    changes |= calledFromOutside.add(methodInfo);
                }
                boolean isCalledFromConstruction = calledFromConstruction.contains(methodInfo);
                boolean isCalledFromOutside = calledFromOutside.contains(methodInfo);
                boolean isCalledByFramework = calledByFramework.contains(methodInfo);
                V<Info> v = callGraph.vertex(methodInfo);
                Map<V<Info>, Long> edges = callGraph.edges(v);
                if (edges != null) {
                    for (Map.Entry<V<Info>, Long> entry : edges.entrySet()) {
                        // ⛔ DOCUMENTING A METHOD IS NOT CALLING IT. This walked every method->method edge without
                        // asking what kind it was, and a constructor's `{@link #helper()}` is one (weight `d`, a
                        // doc reference). A private method named only in the constructor's comment was therefore
                        // reported as part of construction, so its field writes counted as construction rather
                        // than as modification.
                        // isAtLeastReference, NOT isReference: every STRUCTURAL method->method edge (an override,
                        // an implicit super()) goes on propagating exactly as before. Only the doc lane is dropped.
                        // TestPartOfConstructionAndJavadoc.
                        if (!ComputeCallGraph.isAtLeastReference(entry.getValue())) continue;
                        if (entry.getKey().t() instanceof MethodInfo toMethod) {
                            if (isCalledFromConstruction) {
                                changes |= calledFromConstruction.add(toMethod);
                            }
                            if (isCalledFromOutside && !toMethod.isConstructor()) {
                                changes |= calledFromOutside.add(toMethod);
                            }
                            if (isCalledByFramework && !toMethod.isConstructor()) {
                                changes |= calledByFramework.add(toMethod);
                            }
                        }
                    }
                }
            }
        }
        Set<MethodInfo> candidates = typeInfo.constructorAndMethodStream()
                .filter(this::canBePartOfConstruction).collect(Collectors.toCollection(HashSet::new));
        Set<MethodInfo> unreachable = typeInfo.constructorAndMethodStream()
                .filter(mi -> !mi.isConstructor() && mi.access() != null && mi.access().isPrivate()
                              && mi.typeInfo().enclosingMethod() == null
                              && !calledFromConstruction.contains(mi)
                              && !calledFromOutside.contains(mi)
                              && !calledByFramework.contains(mi))
                .collect(Collectors.toUnmodifiableSet());
        candidates.removeAll(calledFromOutside);
        candidates.removeAll(calledByFramework);
        candidates.retainAll(calledFromConstruction);
        return new Lanes(Set.copyOf(candidates), unreachable);
    }

    // #83: readObject and readObjectNoData rebuild a deserialized object: construction
    private static boolean isDeserializationHook(MethodInfo mi) {
        if (mi.isStatic() || mi.access() == null || !mi.access().isPrivate()) return false;
        return "readObject".equals(mi.name()) && hasOneParameterOf(mi, "java.io.ObjectInputStream")
               || "readObjectNoData".equals(mi.name()) && mi.parameters().isEmpty();
    }

    // #83: a private method a framework may call at any time: annotated, or a serialization hook on a live object; and
    // a static initializer, which the JVM runs and nothing in the code calls (fernflower's ConstExprent fills its
    // static PI_DOUBLES map in one: read as unreachable, the map came out unmodified and the C# printer made it an
    // IReadOnlyDictionary)
    private static boolean calledByFramework(MethodInfo mi) {
        if (mi.isStaticInitializer()) return true;
        if (mi.isConstructor() || mi.access() == null || !mi.access().isPrivate()) return false;
        if (mi.annotations().stream().anyMatch(ae -> ae.typeInfo() == null
                                                     || !"java.lang".equals(ae.typeInfo().packageName()))) {
            return true;
        }
        if (mi.isStatic()) return false;
        return "writeObject".equals(mi.name()) && hasOneParameterOf(mi, "java.io.ObjectOutputStream")
               || ("writeReplace".equals(mi.name()) || "readResolve".equals(mi.name())) && mi.parameters().isEmpty();
    }

    private static boolean hasOneParameterOf(MethodInfo mi, String fqn) {
        if (mi.parameters().size() != 1) return false;
        TypeInfo t = mi.parameters().getFirst().parameterizedType().typeInfo();
        return t != null && fqn.equals(t.fullyQualifiedName());
    }

    /*
     An init accessor (PropertyInfo.Role.INIT): a property accessor that only the construction of an object may call,
     on the object being built, from a constructor of the type or of a subtype, or from an object initializer that a
     front end lowers to a constructor. It is construction, as a constructor is, whatever its access: its write leaves
     the field effectively final (#240).
     */
    private static boolean isInitAccessor(MethodInfo mi) {
        if (mi.isConstructor() || mi.isStatic()) return false;
        PropertyInfo property = mi.typeInfo().propertyOf(mi);
        return property != null && property.roleOf(mi) == PropertyInfo.Role.INIT;
    }

    private boolean canBePartOfConstruction(MethodInfo mi) {
        // a null access (only from a method left partially built by a dropped compilation unit) is treated as
        // non-private, i.e. not part of construction
        return mi.isConstructor() || isInitAccessor(mi)
               || mi.access() != null && mi.access().isPrivate() && mi.typeInfo().enclosingMethod() == null
               || mi.typeInfo().enclosingMethod() != null && canBePartOfConstruction(mi.typeInfo().enclosingMethod());
    }
}
