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

package io.codelaser.maddi.modification.common.defaults;

import static io.codelaser.maddi.cst.impl.analysis.ValueImpl.BoolImpl.FALSE;
import static io.codelaser.maddi.cst.impl.analysis.ValueImpl.BoolImpl.TRUE;
import static io.codelaser.maddi.modification.common.defaults.ShallowAnalyzer.AnnotationOrigin.*;

import java.util.*;
import java.util.function.Function;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.codelaser.maddi.annotation.*;
import io.codelaser.maddi.annotation.eventual.Mark;
import io.codelaser.maddi.annotation.eventual.Only;
import io.codelaser.maddi.annotation.eventual.TestMark;
import io.codelaser.maddi.annotation.method.GetSet;
import io.codelaser.maddi.annotation.rare.AllowsInterrupt;
import io.codelaser.maddi.annotation.rare.Finalizer;
import io.codelaser.maddi.annotation.rare.IgnoreModifications;
import io.codelaser.maddi.annotation.rare.ExternalEffects;
import io.codelaser.maddi.annotation.rare.StaticSideEffects;
import io.codelaser.maddi.annotation.type.ExtensionClass;
import io.codelaser.maddi.annotation.type.Singleton;
import io.codelaser.maddi.annotation.type.UtilityClass;
import io.codelaser.maddi.cst.api.analysis.Property;
import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.expression.AnnotationExpression;
import io.codelaser.maddi.cst.api.expression.ArrayInitializer;
import io.codelaser.maddi.cst.api.expression.Expression;
import io.codelaser.maddi.cst.api.expression.IntConstant;
import io.codelaser.maddi.cst.api.info.*;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.inspection.api.util.CreateSyntheticFieldsForGetSet;
import io.codelaser.maddi.modification.common.getset.GetSetHelper;
import io.codelaser.maddi.util.GetSetNames;

class AnnotationToProperty {
    private static final Logger LOGGER = LoggerFactory.getLogger(AnnotationToProperty.class);

    /** The kinds {@link ExternalEffects} knows; another value is dropped with a warning. */
    public static final Set<String> EXTERNAL_EFFECT_KINDS = Set.of(ExternalEffects.FILE_SYSTEM,
            ExternalEffects.PROCESS, ExternalEffects.NETWORK, ExternalEffects.CLASS_INIT);

    private static Value.SetOfStrings externalEffects(AnnotationExpression ae, Info info) {
        String[] values = ae.extractStringArray("value");
        Set<String> kinds = new java.util.TreeSet<>();
        if (values != null) {
            for (String v : values) {
                if (EXTERNAL_EFFECT_KINDS.contains(v)) kinds.add(v);
                else LOGGER.warn("@ExternalEffects: unknown kind {} on {}", v, info);
            }
        }
        return kinds.isEmpty() ? null : new ValueImpl.SetOfStringsImpl(Set.copyOf(kinds));
    }

    protected record ValueOrigin(Value value, ShallowAnalyzer.AnnotationOrigin origin) {
        public Value.Bool valueAsBool() {
            return (Value.Bool) value;
        }
    }

    protected static final ValueOrigin DEFAULT_FALSE = new ValueOrigin(FALSE, DEFAULT);
    protected static final ValueOrigin FROM_TYPE_NO_VALUE = new ValueOrigin(ValueImpl.BoolImpl.NO_VALUE, FROM_TYPE);
    protected static final ValueOrigin FROM_OWNER_TRUE = new ValueOrigin(TRUE, FROM_OWNER);
    protected static final ValueOrigin FROM_FIELD_TRUE = new ValueOrigin(TRUE, FROM_FIELD);
    protected static final ValueOrigin FROM_METHOD_TRUE = new ValueOrigin(TRUE, FROM_METHOD);
    protected static final ValueOrigin FROM_OVERRIDE_TRUE = new ValueOrigin(TRUE, FROM_OVERRIDE);
    protected static final ValueOrigin FROM_TYPE_TRUE = new ValueOrigin(TRUE, FROM_TYPE);
    protected static final ValueOrigin UNSPECIFIED_DEFAULT = new ValueOrigin(ValueImpl.NullabilityImpl.UNSPECIFIED,
            DEFAULT);

    protected final AnnotationProvider annotationProvider;

    AnnotationToProperty(Runtime runtime, AnnotationProvider annotationProvider) {
        this.annotationProvider = annotationProvider;
    }

    @SuppressWarnings("unchecked")
    protected <T extends Value> T leastOfHierarchy(TypeInfo typeInfo, Property property, T defaultValue, T bestValue) {
        return typeInfo.recursiveSuperTypeStream()
                .filter(TypeInfo::isPublic)
                .map(ti -> ti.analysis().getOrDefault(property, defaultValue))
                .reduce(bestValue, (t1, t2) -> (T) t1.min(t2));
    }

    private static ParameterizedType declaredType(Info info) {
        return switch (info) {
            case MethodInfo mi -> mi.returnType();
            case FieldInfo fi -> fi.type();
            case ParameterInfo pi -> pi.parameterizedType();
            default -> null;
        };
    }

    /*
     @NotNull/@Nullable(nullableArguments = {..}): those type arguments, or for an array its elements (position 0), may
     hold null; the others stay UNSPECIFIED, as their declaration says. One level deep (see the annotation).
     */
    private static Value.Nullability withNullableArguments(ValueImpl.NullabilityImpl top, AnnotationExpression ae,
                                                          Info info) {
        ParameterizedType declared = declaredType(info);
        List<Integer> positions = nullableArguments(ae);
        if (positions.isEmpty() || declared == null) return top;
        int n = declared.arrays() > 0 ? 1 : declared.parameters().size();
        List<ValueImpl.NullabilityImpl> arguments = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            arguments.add(positions.contains(i) ? ValueImpl.NullabilityImpl.NULLABLE
                    : ValueImpl.NullabilityImpl.UNSPECIFIED);
        }
        if (positions.stream().anyMatch(i -> i < 0 || i >= n)) {
            LOGGER.warn("nullableArguments {} out of range for {} of {}", positions, declared, info);
        }
        return new ValueImpl.NullabilityImpl(top.state(), arguments);
    }

    private static List<Integer> nullableArguments(AnnotationExpression ae) {
        return ints(ae, "nullableArguments");
    }

    private static List<Integer> ints(AnnotationExpression ae, String key) {
        List<Integer> positions = new ArrayList<>();
        for (AnnotationExpression.KV kv : ae.keyValuePairs()) {
            if (!key.equals(kv.key())) continue;
            collectInts(kv.value(), positions);
        }
        return positions;
    }

    private static void collectInts(Expression e, List<Integer> out) {
        if (e instanceof IntConstant ic) {
            out.add(ic.constant());
        } else if (e instanceof ArrayInitializer ai) {
            ai.expressions().forEach(x -> collectInts(x, out));
        }
    }

    protected Map<Property, Value> annotationsToMap(Info info, List<AnnotationExpression> annotations) {
        Value.Immutable immutable = null;
        Value.Independent independent = null;
        Value.Nullability nullability = null;
        // @Nullable(onlyIfNull = ..) on a method (maddi-mod#48 A1)
        Value onlyIfNull = null;
        Value.Bool container = null;
        Value.Bool fluent = null;
        Value.Bool fresh = null;
        Value.Bool borrowed = null;
        Value.Bool owned = null;
        Value.Bool ownedElements = null;
        Value.Bool identity = null;
        Value.Bool unmodified = null;
        Value.Bool structurallyUnmodified = null; // @Modified(hc=true): modified in the hidden content only (#25)
        Value.Bool ignoreModifications = null;
        Value.Bool staticSideEffects = null;
        Value.SetOfStrings externalEffects = null; // CodeLaser/deduplication#13
        Value.Bool isFinal = null;
        Value.Bool finalizer = null;
        Value.FieldValue getSetField = null;
        Value.Bool allowInterrupt = null;
        Value.GetSetEquivalent getSetEquivalent = null;
        Value.CommutableData commutableData = null;
        Value.Bool utilityClass = null;
        Value.Bool singleton = null; // CodeLaser/maddi-mod#78
        Value.SetOfTypeInfo extensionClass = null;
        Value.Bool unmodifiableView = null; // CodeLaser/maddi-mod#52
        // eventual immutability (road to immutability §060): the mark label of @Immutable(after=) etc. on a type,
        // of @Final(after=)/@NotModified(after=) on a field, and the @Mark/@Only/@TestMark family on a method
        String immutableAfter = null;
        String finalAfter = null;
        String notModifiedAfter = null;
        Value.Eventual eventual = null;

        for (AnnotationExpression ae : annotations) {
            boolean isAbsent = ae.extractBoolean("absent");
            Value.Bool valueForTrue = ValueImpl.BoolImpl.from(!isAbsent);

            String fqn = ae.typeInfo().fullyQualifiedName();
            if (Immutable.class.getCanonicalName().equals(fqn)) {
                if (isAbsent) {
                    immutable = ValueImpl.ImmutableImpl.MUTABLE;
                } else {
                    boolean hc = ae.extractBoolean("hc");
                    immutable = hc ? ValueImpl.ImmutableImpl.IMMUTABLE_HC : ValueImpl.ImmutableImpl.IMMUTABLE;
                    immutableAfter = ae.extractString("after", "");
                }
            } else if (ImmutableContainer.class.getCanonicalName().equals(fqn)) {
                if (isAbsent) {
                    immutable = ValueImpl.ImmutableImpl.MUTABLE;
                    container = ValueImpl.BoolImpl.FALSE;
                } else {
                    boolean hc = ae.extractBoolean("hc");
                    immutable = hc ? ValueImpl.ImmutableImpl.IMMUTABLE_HC : ValueImpl.ImmutableImpl.IMMUTABLE;
                    container = ValueImpl.BoolImpl.TRUE;
                    immutableAfter = ae.extractString("after", "");
                }
            } else if (FinalFields.class.getCanonicalName().equals(fqn)) {
                if (isAbsent) {
                    immutable = ValueImpl.ImmutableImpl.MUTABLE;
                } else {
                    immutable = ValueImpl.ImmutableImpl.FINAL_FIELDS;
                    immutableAfter = ae.extractString("after", "");
                }
            } else if (Mark.class.getCanonicalName().equals(fqn)) {
                if (!isAbsent) {
                    eventual = makeEventual(info, ae.extractString("value", ""),
                            label -> ValueImpl.EventualImpl.mark(label), "@Mark");
                }
            } else if (Only.class.getCanonicalName().equals(fqn)) {
                if (!isAbsent) {
                    String onlyAfter = ae.extractString("after", "");
                    // @Only carries exactly one of before= and after=; after= wins if both are (wrongly) present
                    boolean isAfter = !onlyAfter.isBlank();
                    String label = isAfter ? onlyAfter : ae.extractString("before", "");
                    eventual = makeEventual(info, label, l -> ValueImpl.EventualImpl.only(l, isAfter), "@Only");
                }
            } else if (TestMark.class.getCanonicalName().equals(fqn)) {
                if (!isAbsent) {
                    // before=true means the method returns true in the 'before' state, i.e. the inverted sense
                    boolean trueWhenAfter = !ae.extractBoolean("before");
                    eventual = makeEventual(info, ae.extractString("value", ""),
                            label -> ValueImpl.EventualImpl.testMark(label, trueWhenAfter), "@TestMark");
                }
            } else if (Container.class.getCanonicalName().equals(fqn)) {
                container = valueForTrue;
            } else if (Independent.class.getCanonicalName().equals(fqn)) {
                if (isAbsent) {
                    independent = ValueImpl.IndependentImpl.DEPENDENT;
                } else {
                    boolean hc = ae.extractBoolean("hc");
                    int[] dependentParameters = ae.extractIntArray("dependentParameters");
                    int[] hcParameters = ae.extractIntArray("hcParameters");
                    Boolean dependentReturnValue = ae.extractBoolean("dependentReturnValue");
                    Boolean hcReturnValue = ae.extractBoolean("hcReturnValue");
                    String[] dependentMethods = ae.extractStringArray("except");
                    Map<Integer, Integer> map = ValueImpl.IndependentImpl.makeMap(dependentParameters, hcParameters,
                            dependentReturnValue, hcReturnValue);
                    List<MethodInfo> dependentExceptions = ValueImpl.IndependentImpl
                            .makeDependentExceptions(dependentMethods, info);
                    if (map.isEmpty()) {
                        if (dependentExceptions.isEmpty()) {
                            independent = hc ? ValueImpl.IndependentImpl.INDEPENDENT_HC : ValueImpl.IndependentImpl.INDEPENDENT;
                        } else {
                            independent = new ValueImpl.IndependentImpl(hc ? 1 : 2, map, dependentExceptions);
                        }
                    } else {
                        boolean hcFromMap = map.values().stream().anyMatch(v -> v == 1);
                        independent = new ValueImpl.IndependentImpl(hcFromMap ? 1 : 0, map, dependentExceptions);
                    }
                }
            } else if (NotModified.class.getCanonicalName().equals(fqn)) {
                String after = isAbsent ? "" : ae.extractString("after", "");
                if (!after.isBlank() && (info instanceof MethodInfo || info instanceof ParameterInfo)) {
                    // eventual non-modification: the method modifies (the receiver resp. the argument) BEFORE
                    // the mark, and no longer after it. Record the honest unconditional floor (it does modify)
                    // plus the after-label; do NOT claim @NotModified.
                    unmodified = FALSE;
                    notModifiedAfter = after;
                } else {
                    unmodified = valueForTrue;
                    // on a FIELD, @NotModified(after=) still writes EVENTUALLY_FINAL_FIELD (existing, optimistic)
                    if (!after.isBlank()) finalAfter = after;
                }
            } else if (Modified.class.getCanonicalName().equals(fqn)) {
                unmodified = ValueImpl.BoolImpl.from(isAbsent);
                if (!isAbsent && ae.extractBoolean("hc")) structurallyUnmodified = TRUE;
                String value = ae.extractString("value", "");
                if (!value.isBlank()) {
                    FieldInfo fieldInfo = info.typeInfo().getFieldByName(value, false);
                    if (fieldInfo == null) {
                        LOGGER.warn("@Modified: Cannot find field {} in {}", value, info.typeInfo());
                    } else {
                        // FIXME
                        LOGGER.warn("Ignoring field list in @Modified");
                    }
                }
            } else if (Identity.class.getCanonicalName().equals(fqn)) {
                identity = valueForTrue;
            } else if (UnmodifiableView.class.getCanonicalName().equals(fqn)) {
                unmodifiableView = valueForTrue;
            } else if (Fluent.class.getCanonicalName().equals(fqn)) {
                fluent = valueForTrue;
            } else if (Fresh.class.getCanonicalName().equals(fqn)) {
                fresh = valueForTrue;
            } else if (Borrowed.class.getCanonicalName().equals(fqn)) {
                borrowed = valueForTrue;
            } else if (Owned.class.getCanonicalName().equals(fqn)) {
                // a field's verdict is computed; this value serves the round trip of the decorated output, and the
                // ownership pass's guard (OwnershipPass.contractViolations) checks a hand-written @Owned
                owned = valueForTrue;
                if (!isAbsent) ownedElements = ValueImpl.BoolImpl.from(ae.extractBoolean("elements"));
            } else if (NotNull.class.getCanonicalName().equals(fqn)) {
                // absent: explicitly not claimed, which also stops a default (an inherited non-null) from applying
                if (isAbsent) {
                    nullability = ValueImpl.NullabilityImpl.UNSPECIFIED;
                } else if (ae.extractBoolean("content") && declaredType(info) != null) {
                    nullability = ValueImpl.NullabilityImpl.contentNonNull(declaredType(info));
                } else {
                    nullability = withNullableArguments(ValueImpl.NullabilityImpl.NONNULL, ae, info);
                }
            } else if (Nullable.class.getCanonicalName().equals(fqn)) {
                nullability = isAbsent ? ValueImpl.NullabilityImpl.UNSPECIFIED
                        : withNullableArguments(ValueImpl.NullabilityImpl.NULLABLE, ae, info);
                List<Integer> positions = isAbsent ? List.of() : ints(ae, "onlyIfNull");
                if (!positions.isEmpty() && info instanceof MethodInfo mi) {
                    if (positions.stream().anyMatch(i -> i < 0 || i >= mi.parameters().size())) {
                        LOGGER.warn("onlyIfNull {} out of range for {}", positions, mi);
                    } else {
                        onlyIfNull = new ValueImpl.SetOfStringsImpl(positions.stream().map(String::valueOf)
                                .collect(java.util.stream.Collectors.toUnmodifiableSet()));
                    }
                }
            } else if (Final.class.getCanonicalName().equals(fqn)) {
                isFinal = valueForTrue;
                if (!isAbsent) finalAfter = ae.extractString("after", "");
            } else if (IgnoreModifications.class.getCanonicalName().equals(fqn)) {
                ignoreModifications = valueForTrue;
            } else if (StaticSideEffects.class.getCanonicalName().equals(fqn)) {
                staticSideEffects = valueForTrue;
            } else if (ExternalEffects.class.getCanonicalName().equals(fqn)) {
                externalEffects = externalEffects(ae, info);
            } else if (GetSet.class.getCanonicalName().equals(fqn)) {
                if (info instanceof MethodInfo methodInfo) {
                    boolean equivalent = ae.extractBoolean("equivalent");
                    if (methodInfo.isConstructor() || methodInfo.isFactoryMethod() || equivalent) {
                        /*
                         @GetSet on a constructor or factory method has a well-defined meaning.
                         We search for the smallest constructor or factory method with the same name which
                         is compatible with a subset of the parameters. Those not in the smallest, get marked as @GetSet
                         replacements.
                        */
                        Stream<MethodInfo> candidateStream;
                        if (methodInfo.isConstructor()) {
                            candidateStream = methodInfo.typeInfo().constructors().stream();
                        } else {
                            candidateStream = methodInfo.typeInfo().methodStream()
                                    .filter(m -> m.name().equals(methodInfo.name()));
                        }
                        getSetEquivalent = findBestCompatibleMethod(candidateStream, methodInfo);
                    } else {
                        String name = ae.extractString("value", GetSetNames.fieldName(methodInfo.name()));
                        FieldInfo field = methodInfo.typeInfo().getFieldByName(name, false);
                        if (field == null) {
                            LOGGER.warn("@GetSet: Cannot find field {} in {}", name, methodInfo.typeInfo());
                        } else {
                            boolean setter = GetSetHelper.isSetter(methodInfo);
                            int parameterIndexOfIndex = GetSetHelper.parameterIndexOfIndex(methodInfo, setter);
                            boolean list = CreateSyntheticFieldsForGetSet.isList(methodInfo);
                            getSetField = new ValueImpl.GetSetValueImpl(field, setter, parameterIndexOfIndex, list);
                        }
                    }
                }
            } else if (Commutable.class.getCanonicalName().equalsIgnoreCase(fqn)) {
                if (info instanceof MethodInfo) {
                    String seq = ae.extractString("seq", "");
                    String par = ae.extractString("par", "");
                    String multi = ae.extractString("multi", "");
                    commutableData = new ValueImpl.CommutableDataImpl(seq, par, multi);
                }
            } else if (UtilityClass.class.getCanonicalName().equals(fqn)) {
                immutable = ValueImpl.ImmutableImpl.IMMUTABLE;
                independent = ValueImpl.IndependentImpl.INDEPENDENT;
                utilityClass = valueForTrue;
            } else if (ExtensionClass.class.getCanonicalName().equals(fqn)) {
                // an extension class is a utility class (road to immutability §120)
                immutable = ValueImpl.ImmutableImpl.IMMUTABLE;
                independent = ValueImpl.IndependentImpl.INDEPENDENT;
                utilityClass = valueForTrue;
                TypeInfo of = isAbsent ? null : ae.extractTypeInfo("of");
                extensionClass = of == null ? ValueImpl.SetOfTypeInfoImpl.EMPTY
                        : new ValueImpl.SetOfTypeInfoImpl(Set.of(of));
            } else if (Singleton.class.getCanonicalName().equals(fqn)) {
                singleton = valueForTrue;
            } else if (AllowsInterrupt.class.getCanonicalName().equals(fqn)) {
                allowInterrupt = valueForTrue;
            } else if (Finalizer.class.getCanonicalName().equals(fqn)) {
                finalizer = valueForTrue;
            }
        }

        if (eventual != null && eventual.isTestMark() && unmodified == null) {
            // a @TestMark method reports which side of the transition the object is on; observing the state is
            // not changing it (road to immutability §060: "these methods can be called any time"). Without this,
            // an unannotated state test on a support class defaults to modifying, and every method forwarding it
            // -- TypeInfoImpl.hasBeenInspected and friends -- is dragged along with it.
            unmodified = TRUE;
        }
        if (independent == null && info instanceof TypeInfo typeInfo) {
            independent = simpleComputeIndependent(typeInfo, immutable);
        }
        Map<Property, Value> map = new HashMap<>();

        if (info instanceof TypeInfo) {
            if (immutable != null) map.put(PropertyImpl.IMMUTABLE_TYPE, immutable);
            if (immutableAfter != null && !immutableAfter.isBlank()) {
                map.put(PropertyImpl.EVENTUALLY_IMMUTABLE_TYPE,
                        new ValueImpl.EventuallyImmutableImpl(immutableAfter, immutable));
            }
            if (independent != null) {
                assert independent.linkToParametersReturnValue().isEmpty();
                map.put(PropertyImpl.INDEPENDENT_TYPE, independent);
            }
            if (container != null) map.put(PropertyImpl.CONTAINER_TYPE, container);
            if (utilityClass != null) map.put(PropertyImpl.UTILITY_CLASS, utilityClass);
            if (singleton != null) map.put(PropertyImpl.SINGLETON, singleton);
            if (extensionClass != null) map.put(PropertyImpl.EXTENSION_CLASS, extensionClass);
            return map;
        }
        if (info instanceof MethodInfo) {
            if (fluent != null) map.put(PropertyImpl.FLUENT_METHOD, fluent);
            if (fresh != null) map.put(PropertyImpl.FRESH_METHOD, fresh);
            if (identity != null) map.put(PropertyImpl.IDENTITY_METHOD, identity);
            if (unmodifiableView != null) map.put(PropertyImpl.UNMODIFIABLE_VIEW_METHOD, unmodifiableView);
            if (getSetField != null) map.put(PropertyImpl.GET_SET_FIELD, getSetField);
            if (immutable != null) map.put(PropertyImpl.IMMUTABLE_METHOD, immutable);
            if (independent != null) {
                //assert independent.linkToParametersReturnValue().isEmpty(); is now possible (20251216)
                map.put(PropertyImpl.INDEPENDENT_METHOD, independent);
            }
            if (container != null) map.put(PropertyImpl.CONTAINER_METHOD, container);
            if (nullability != null) map.put(PropertyImpl.NULLABILITY_METHOD, nullability);
            if (onlyIfNull != null) map.put(PropertyImpl.NULLABLE_ONLY_IF_NULL, onlyIfNull);
            if (unmodified != null) map.put(PropertyImpl.NON_MODIFYING_METHOD, unmodified);
            if (structurallyUnmodified != null) map.put(PropertyImpl.STRUCTURALLY_NON_MODIFYING_METHOD, structurallyUnmodified);
            if (allowInterrupt != null) map.put(PropertyImpl.METHOD_ALLOWS_INTERRUPTS, allowInterrupt);
            if (ignoreModifications != null) map.put(PropertyImpl.IGNORE_MODIFICATION_METHOD, ignoreModifications);
            if (staticSideEffects != null) map.put(PropertyImpl.STATIC_SIDE_EFFECTS_METHOD, staticSideEffects);
            if (externalEffects != null) map.put(PropertyImpl.EXTERNAL_EFFECTS_METHOD, externalEffects);
            if (getSetEquivalent != null) map.put(PropertyImpl.GET_SET_EQUIVALENT, getSetEquivalent);
            if (commutableData != null) map.put(PropertyImpl.COMMUTABLE_METHODS, commutableData);
            if (finalizer != null) map.put(PropertyImpl.FINALIZER_METHOD, finalizer);
            if (eventual != null) map.put(PropertyImpl.EVENTUAL_METHOD, eventual);
            if (notModifiedAfter != null && !notModifiedAfter.isBlank()) {
                map.put(PropertyImpl.EVENTUALLY_NON_MODIFYING_METHOD,
                        new ValueImpl.SetOfStringsImpl(ValueImpl.EventualImpl.labelToFields(notModifiedAfter)));
            }
            return map;
        }
        if (info instanceof FieldInfo) {
            if (immutable != null) map.put(PropertyImpl.IMMUTABLE_FIELD, immutable);
            if (independent != null) {
                assert independent.linkToParametersReturnValue().isEmpty();
                map.put(PropertyImpl.INDEPENDENT_FIELD, independent);
            }
            if (container != null) map.put(PropertyImpl.CONTAINER_FIELD, container);
            if (nullability != null) map.put(PropertyImpl.NULLABILITY_FIELD, nullability);
            if (unmodified != null) map.put(PropertyImpl.UNMODIFIED_FIELD, unmodified);
            if (structurallyUnmodified != null) map.put(PropertyImpl.STRUCTURALLY_UNMODIFIED_FIELD, structurallyUnmodified);
            if (isFinal != null) map.put(PropertyImpl.FINAL_FIELD, isFinal);
            if (ignoreModifications != null) map.put(PropertyImpl.IGNORE_MODIFICATIONS_FIELD, ignoreModifications);
            if (owned != null) map.put(PropertyImpl.OWNED_FIELD, owned);
            if (ownedElements != null) map.put(PropertyImpl.OWNED_ELEMENTS_FIELD, ownedElements);
            if (finalAfter != null && !finalAfter.isBlank()) {
                map.put(PropertyImpl.EVENTUALLY_FINAL_FIELD,
                        new ValueImpl.SetOfStringsImpl(ValueImpl.EventualImpl.labelToFields(finalAfter)));
            }
            return map;
        }
        if (info instanceof ParameterInfo) {
            if (immutable != null) map.put(PropertyImpl.IMMUTABLE_PARAMETER, immutable);
            if (independent != null) map.put(PropertyImpl.INDEPENDENT_PARAMETER, independent);
            if (container != null) map.put(PropertyImpl.CONTAINER_PARAMETER, container);
            if (nullability != null) map.put(PropertyImpl.NULLABILITY_PARAMETER, nullability);
            if (unmodified != null) map.put(PropertyImpl.UNMODIFIED_PARAMETER, unmodified);
            if (borrowed != null) map.put(PropertyImpl.BORROWED_PARAMETER, borrowed);
            if (structurallyUnmodified != null) map.put(PropertyImpl.STRUCTURALLY_UNMODIFIED_PARAMETER, structurallyUnmodified);
            if (ignoreModifications != null) map.put(PropertyImpl.IGNORE_MODIFICATIONS_PARAMETER, ignoreModifications);
            if (eventual != null) map.put(PropertyImpl.EVENTUAL_PARAMETER, eventual);
            if (notModifiedAfter != null && !notModifiedAfter.isBlank()) {
                map.put(PropertyImpl.EVENTUALLY_UNMODIFIED_PARAMETER,
                        new ValueImpl.SetOfStringsImpl(ValueImpl.EventualImpl.labelToFields(notModifiedAfter)));
            }
            return map;
        }
        throw new UnsupportedOperationException();
    }

    /**
     * Build the {@link Value.Eventual} for one of {@code @Mark}, {@code @Only}, {@code @TestMark}. The label names
     * the field(s) carrying the state transition; an annotation without one is meaningless, and we warn rather
     * than record a value that no later stage can act on.
     */
    private Value.Eventual makeEventual(Info info, String label,
                                        Function<String, Value.Eventual> maker,
                                        String annotation) {
        if (label.isBlank()) {
            LOGGER.warn("{} without a mark label on {}", annotation, info);
            return null;
        }
        return maker.apply(label);
    }

    private Value.GetSetEquivalent findBestCompatibleMethod(Stream<MethodInfo> candidateStream, MethodInfo target) {
        return candidateStream
                .map(mi -> createGetSetEquivalent(mi, target))
                .filter(Objects::nonNull)
                .max(Comparator.comparingInt(gse -> gse.convertToGetSet().size()))
                .orElse(null);
    }

    /*
    return null when not compatible.
     */
    private Value.GetSetEquivalent createGetSetEquivalent(MethodInfo candidate, MethodInfo target) {
        if (candidate.parameters().size() >= target.parameters().size()) return null;
        Set<ParameterInfo> params = new HashSet<>(target.parameters());
        for (ParameterInfo pi : candidate.parameters()) {
            ParameterInfo inSet = params.stream()
                    .filter(p -> p.name().equals(pi.name()) && p.parameterizedType().equals(pi.parameterizedType()))
                    .findFirst().orElse(null);
            if (inSet == null) return null;
            params.remove(inSet);
        }
        return new ValueImpl.GetSetEquivalentImpl(params, candidate);
    }

    private Value.Independent simpleComputeIndependent(TypeInfo typeInfo, Value.Immutable immutable) {
        if (immutable != null) {
            if (immutable.isImmutable()) return ValueImpl.IndependentImpl.INDEPENDENT;
            if (immutable.isAtLeastImmutableHC()) return ValueImpl.IndependentImpl.INDEPENDENT_HC;
        }
        Stream<MethodInfo> stream = typeInfo.constructorAndMethodStream().filter(mi -> !mi.access().isPrivate());
        boolean allMethodsOnlyPrimitives = stream.allMatch(m ->
                (m.isConstructor() || m.isVoid() || m.returnType().isPrimitiveStringClass())
                && m.parameters().stream().allMatch(p -> p.parameterizedType().isPrimitiveStringClass()));
        if (allMethodsOnlyPrimitives) {
            return leastOfHierarchy(typeInfo, PropertyImpl.INDEPENDENT_TYPE, ValueImpl.IndependentImpl.DEPENDENT,
                    ValueImpl.IndependentImpl.INDEPENDENT);
        }
        return ValueImpl.IndependentImpl.DEPENDENT;
    }
}
