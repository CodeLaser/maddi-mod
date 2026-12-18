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

package io.codelaser.maddi.modification.common;

import static io.codelaser.maddi.cst.impl.analysis.ValueImpl.BoolImpl.FALSE;
import static io.codelaser.maddi.cst.impl.analysis.ValueImpl.BoolImpl.TRUE;
import static io.codelaser.maddi.cst.impl.analysis.ValueImpl.IndependentImpl.*;

import java.util.AbstractMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.element.SourceSet;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;

public class AnalysisHelper {

    /*
     maddi#258: a declared union A | B or intersection A & B is as weak as its weakest part, for immutability,
     independence and container alike. A union holds an object of one of its alternatives, not known which. An
     intersection's object is all of its parts at once: what one part hides as hidden content (an @Immutable(hc=true)
     interface allows a mutable implementation) another part may expose through its methods. Without this, a union
     read as its common supertype, often java.lang.Object, which is pure hidden content; an intersection has no type of
     its own and read as an unbound type parameter. Arrays and pointers of either are decided before, by their cells.
     Gate NOCOMPOUNDTYPES: the old reading.
     */
    private static final boolean NO_COMPOUND_TYPES = System.getenv("NOCOMPOUNDTYPES") != null;

    /** The alternatives of a union, the parts of an intersection; null for every other type, and for arrays. */
    public static List<ParameterizedType> compoundParts(ParameterizedType pt) {
        if (NO_COMPOUND_TYPES || pt.arrays() > 0 || pt.pointers() > 0) return null;
        if (pt.isUnionType()) return pt.alternatives();
        if (pt.isIntersectionType()) return pt.parameters();
        return null;
    }

    /*
     maddi#258: the declared type is java.lang.Object itself, and not a union, whose typeInfo() is its common supertype,
     often Object. The rulings that say "an Object has no modification surface" ask this: an object of a union type
     has the surface of its alternative. Arrays are left to the caller.
     */
    public static boolean isPlainObject(ParameterizedType pt) {
        return pt.isJavaLangObject() && (NO_COMPOUND_TYPES || !pt.isUnionType());
    }

    /** As {@link #isPlainObject(ParameterizedType)}, for code that asks {@code bestTypeInfo()}. */
    public static boolean isPlainObjectBestType(ParameterizedType pt) {
        TypeInfo best = pt.bestTypeInfo();
        return best != null && best.isJavaLangObject() && (NO_COMPOUND_TYPES || !pt.isUnionType());
    }

    public Value.Immutable typeImmutableNullIfUndecided(ParameterizedType parameterizedType) {
        return typeImmutable(parameterizedType, Map.of(), true);
    }

    public Value.Immutable typeImmutable(ParameterizedType parameterizedType) {
        return typeImmutable(parameterizedType, Map.of(), false);
    }

    /*
     Why dynamic value? See MethodCall.dynamicImmutable().
     If the dynamic value is IMMUTABLE_HC and the computed value is MUTABLE, we still need to go through the
     immutableDeterminedByTypeParameters() code... therefore a simple remote 'max()' operation does not work.
     */
    public Value.Immutable typeImmutable(ParameterizedType parameterizedType,
                                         Map<ParameterizedType, Value.Immutable> dynamicValues) {
        return typeImmutable(parameterizedType, dynamicValues, false);
    }

    /*
     The class of an immutability value, as the link computation asks it: mutable (@Mutable and @FinalFields, and an
     absent value, read as @Mutable), @Immutable(hc=true), @Immutable; NO_VALUE stays itself. min() of two values
     falls in the min of their classes, so typeImmutable's result has a class determined by the classes it reads.
     Through PropertyValueMap.getOrNullAs, a link cache recording keeps only the class: a type decided
     @FinalFields after a method read it undecided is no change for that method (optimization, 2026-12-18; gate
     NOIMMUTABLECLASS reads the full value).
     */
    public static final boolean NO_IMMUTABLE_CLASS = System.getenv("NOIMMUTABLECLASS") != null;

    public static Value.Immutable immutableClass(Value.Immutable v) {
        if (v == null || v.isMutable()) return ValueImpl.ImmutableImpl.MUTABLE;
        if (v.isImmutableHC()) return ValueImpl.ImmutableImpl.IMMUTABLE_HC;
        if (v.isImmutable()) return ValueImpl.ImmutableImpl.IMMUTABLE;
        return v;
    }

    public static final java.util.function.Function<Object, Object> IMMUTABLE_CLASS_VIEW =
            v -> immutableClass((Value.Immutable) v);

    /**
     * typeImmutable for a caller that only asks isMutable(), isAtLeastImmutableHC(), isImmutableHC(), isImmutable()
     * or compares with NO_VALUE: the result is the class representative (@FinalFields comes back as @Mutable).
     */
    public Value.Immutable typeImmutableClass(ParameterizedType parameterizedType) {
        if (NO_IMMUTABLE_CLASS) return typeImmutable(parameterizedType);
        Value.Immutable v = typeImmutable(parameterizedType, Map.of(), false, true);
        return v == null ? null : immutableClass(v);
    }

    private Value.Immutable typeImmutable(ParameterizedType parameterizedType,
                                          Map<ParameterizedType, Value.Immutable> dynamicValues,
                                          boolean nullIfUndecided) {
        return typeImmutable(parameterizedType, dynamicValues, nullIfUndecided, false);
    }

    private Value.Immutable typeImmutable(ParameterizedType parameterizedType,
                                          Map<ParameterizedType, Value.Immutable> dynamicValues,
                                          boolean nullIfUndecided, boolean byClass) {
        // a C# pointer (maddi#239) as an array: its cells can be written, whatever it points at
        if (parameterizedType.arrays() > 0 || parameterizedType.pointers() > 0) {
            return ValueImpl.ImmutableImpl.FINAL_FIELDS;
        }
        if (parameterizedType.isTypeOfNullConstant() || parameterizedType.isVoid()) {
            return ValueImpl.ImmutableImpl.NO_VALUE;
        }
        List<ParameterizedType> parts = compoundParts(parameterizedType);
        if (parts != null) {
            Value.Immutable result = ValueImpl.ImmutableImpl.IMMUTABLE;
            for (ParameterizedType part : parts) {
                Value.Immutable immutable = typeImmutable(part, dynamicValues, nullIfUndecided);
                if (immutable == null) return null;
                result = result.min(immutable);
            }
            return result;
        }
        TypeInfo bestType = parameterizedType.bestTypeInfo();
        if (bestType == null) {
            return ValueImpl.ImmutableImpl.IMMUTABLE_HC;
        }
        if (bestType.isPrimitiveExcludingVoid()) {
            return ValueImpl.ImmutableImpl.IMMUTABLE;
        }

        Value.Immutable dynamicBaseValue;
        Value.Immutable immutableOfCurrent = dynamicValues.get(parameterizedType);
        if (immutableOfCurrent != null) {
            dynamicBaseValue = immutableOfCurrent;
        } else {
            // by class: only where an absent value reads as @Mutable (not Object, not a § container)
            boolean viewed = byClass && !nullIfUndecided && !bestType.isJavaLangObject()
                             && !(bestType.isSynthetic() && bestType.simpleName().startsWith("§"));
            Value.Immutable inMap = viewed
                    ? immutableClassOrNull(bestType.analysis().getOrNullAs(PropertyImpl.IMMUTABLE_TYPE,
                    ValueImpl.ImmutableImpl.class, IMMUTABLE_CLASS_VIEW))
                    : bestType.analysis().getOrNull(PropertyImpl.IMMUTABLE_TYPE, ValueImpl.ImmutableImpl.class);
            if (inMap == null) {
                if (bestType.isSynthetic() && bestType.simpleName().startsWith("§")) {
                    // the virtual-field container of a multi-parameter type (Map's key/value pair §KV, §$$): final
                    // fields, nothing else, so as immutable as its components. Without analysis it defaulted to
                    // MUTABLE, and new HashMap<>(field) over String/Integer was dependent (CodeLaser/maddi-mod#64)
                    return containerTypeImmutable(bestType, dynamicValues, nullIfUndecided, byClass);
                }
                if (nullIfUndecided && isPartOfSourceCode(bestType)) return null;
                // java.lang.Object is pure hidden content, like an unbound type parameter: the shallow analyzer
                // (ShallowMethodAnalyzer.computeMethodIndependentReturnValue) already says so for a bodiless
                // method returning Object, whatever hints are loaded. Without the JDK hints (which store
                // @ImmutableContainer(hc=true) on Object), the deep side defaulted to MUTABLE and the two
                // disagreed on every Object getter implementing such a declaration: the abstract-method fold
                // then tried to downgrade @Independent(hc=true) to @Dependent on every pass (refused, and
                // reported at certification; refactor-base's support module, maddi-mod#53).
                dynamicBaseValue = bestType.isJavaLangObject()
                        ? ValueImpl.ImmutableImpl.IMMUTABLE_HC
                        : ValueImpl.ImmutableImpl.MUTABLE;
            } else {
                dynamicBaseValue = inMap;
            }
        }
        if (dynamicBaseValue.isAtLeastImmutableHC() && !parameterizedType.parameters().isEmpty()) {
            Value.Bool ignoreTypeParameters = bestType.analysis().getOrDefault(PropertyImpl.IMMUTABLE_TYPE_INDEPENDENT_OF_TYPE_PARAMETERS,
                    FALSE);
            if (ignoreTypeParameters.isFalse()) {
                Value.Immutable ofArguments = parameterizedType.parameters().stream()
                        .map(pt -> typeImmutable(pt, dynamicValues, false, byClass))
                        .reduce(ValueImpl.ImmutableImpl.IMMUTABLE, Value.Immutable::min);
                // #81: hidden content beyond the type parameters stays, but a mutable type argument still lowers
                // the value (Lazy<StringBuilder>: the StringBuilder is reachable, and not hidden from the holder)
                return hiddenContentOnlyFromTypeParameters(bestType) ? ofArguments : ofArguments.min(dynamicBaseValue);
            }
        }
        return dynamicBaseValue;
    }

    /*
     CodeLaser/maddi-mod#81: the type arguments replace a parameterized type's hidden content only when that hidden
     content comes from the type parameters alone. An extensible type (an interface, a non-final non-sealed class) is
     hidden content whatever its type arguments are: a field of type Wrap<String> may hold any implementation of Wrap,
     and what that implementation carries is hidden content (road-to-immutability: "extensible => hidden content").
     A non-extensible source type keeps the substitution when every instance field is typed by a type parameter, or
     is deeply immutable once the type parameters are (Optional<T>, Box<T>); a field that is hidden content otherwise
     (Object, an interface) makes it hc whatever T is. A non-extensible library type keeps it: its fields are not
     visible. Gate NOEXTENSIBLEHC: the substitution for every type, as before.
     */
    private static final boolean EXTENSIBLE_HC_OFF = System.getenv("NOEXTENSIBLEHC") != null;
    private static final ThreadLocal<Set<TypeInfo>> HC_VISITING =
            ThreadLocal.withInitial(HashSet::new);

    private boolean hiddenContentOnlyFromTypeParameters(TypeInfo typeInfo) {
        if (EXTENSIBLE_HC_OFF) return true;
        if (typeInfo.isExtensible()) return false;
        if (!isPartOfSourceCode(typeInfo)) return true;
        Set<TypeInfo> visiting = HC_VISITING.get();
        if (!visiting.add(typeInfo)) return true; // a recursive type: decided by its other fields
        try {
            // the type's own type parameters read as deeply immutable, at any depth (Optional<T>'s T); matched on the
            // type parameter, not on ParameterizedType equality, which includes annotations and nullability
            Set<?> own = Set.copyOf(typeInfo.typeParameters());
            Map<ParameterizedType, Value.Immutable> typeParametersImmutable = new AbstractMap<>() {
                @Override
                public Value.Immutable get(Object key) {
                    return key instanceof ParameterizedType pt && pt.arrays() == 0 && pt.typeParameter() != null
                           && own.contains(pt.typeParameter()) ? ValueImpl.ImmutableImpl.IMMUTABLE : null;
                }

                @Override
                public Set<Entry<ParameterizedType, Value.Immutable>> entrySet() {
                    return Set.of();
                }
            };
            for (var fieldInfo : typeInfo.fields()) {
                if (fieldInfo.isStatic()) continue;
                ParameterizedType type = fieldInfo.type();
                if (type.typeParameter() != null && type.arrays() == 0) continue;
                Value.Immutable immutable = typeImmutable(type, typeParametersImmutable, false);
                if (immutable == null || !immutable.isImmutable()) return false;
            }
            return true;
        } finally {
            visiting.remove(typeInfo);
        }
    }

    // the class of the result: only its class is used when read by class
    private static Value.Immutable immutableClassOrNull(Value.Immutable v) {
        return v == null ? null : immutableClass(v);
    }

    private Value.Immutable containerTypeImmutable(TypeInfo containerType,
                                                   Map<ParameterizedType, Value.Immutable> dynamicValues,
                                                   boolean nullIfUndecided, boolean byClass) {
        Value.Immutable result = ValueImpl.ImmutableImpl.IMMUTABLE;
        for (var fieldInfo : containerType.fields()) {
            Value.Immutable component = typeImmutable(fieldInfo.type(), dynamicValues, nullIfUndecided, byClass);
            if (component == null) return null;
            result = result.min(component);
        }
        return result;
    }

    /*
    If a type is external, the shallow analyzer/annotated API system has provided values.
    Then, we must fall back to the default.
     */
    private boolean isPartOfSourceCode(TypeInfo bestType) {
        SourceSet sourceSet = bestType.compilationUnit().sourceSet();
        return sourceSet != null && !sourceSet.externalLibrary();
    }

    public Value.Immutable typeImmutable(TypeInfo currentType, ParameterizedType type) {
        List<ParameterizedType> parts = compoundParts(type);
        if (parts != null) {
            return parts.stream().map(part -> typeImmutable(currentType, part))
                    .reduce(ValueImpl.ImmutableImpl.IMMUTABLE, Value.Immutable::min);
        }
        if (type.typeInfo() == null) {
            return ValueImpl.ImmutableImpl.IMMUTABLE_HC;
        }
        if (currentType.primaryType().equals(type.typeInfo().primaryType())) {
            return ValueImpl.ImmutableImpl.MUTABLE; // self-ref; ALWAYS mutable
        }
        return typeImmutable(type, Map.of());
    }


    public Value.Independent typeIndependent(ParameterizedType parameterizedType) {
        if (parameterizedType.arrays() > 0 || parameterizedType.pointers() > 0) {
            // because the "fields" of the array, i.e. the cells, can be mutated
            return ValueImpl.IndependentImpl.DEPENDENT;
        }
        List<ParameterizedType> parts = compoundParts(parameterizedType);
        if (parts != null) {
            return parts.stream().map(this::typeIndependent)
                    .reduce(ValueImpl.IndependentImpl.INDEPENDENT, Value.Independent::min);
        }
        TypeInfo bestType = parameterizedType.bestTypeInfo();
        if (bestType == null) {
            // unbound type parameter, null constant
            return ValueImpl.IndependentImpl.INDEPENDENT_HC;
        }
        if (bestType.isPrimitiveExcludingVoid()) {
            return ValueImpl.IndependentImpl.INDEPENDENT;
        }
        Value.Immutable immutable = bestType.analysis().getOrDefault(PropertyImpl.IMMUTABLE_TYPE,
                ValueImpl.ImmutableImpl.MUTABLE);
        if (immutable.isImmutableHC() && !parameterizedType.parameters().isEmpty()) {
            Value.Bool tpBool = bestType.analysis().getOrDefault(PropertyImpl.IMMUTABLE_TYPE_INDEPENDENT_OF_TYPE_PARAMETERS,
                    FALSE);
            if (tpBool.isFalse()) {
                Value.Independent ofArguments = parameterizedType.parameters().stream()
                        .map(this::typeIndependent)
                        .reduce(ValueImpl.IndependentImpl.INDEPENDENT, Value.Independent::min);
                // #81: as typeImmutable, the arguments can lower the value, never raise it past the hidden content
                if (hiddenContentOnlyFromTypeParameters(bestType)) return ofArguments;
                return ofArguments.min(independentOfType(bestType));
            }
        }
        return independentOfType(bestType);
    }

    private static Value.Independent independentOfType(TypeInfo bestType) {
        Value.Independent independent = bestType.analysis().getOrNull(PropertyImpl.INDEPENDENT_TYPE,
                ValueImpl.IndependentImpl.class);
        if (independent != null) return independent;
        // see typeImmutable: Object without a stored value is hidden content
        return bestType.isJavaLangObject() ? ValueImpl.IndependentImpl.INDEPENDENT_HC : ValueImpl.IndependentImpl.DEPENDENT;
    }

    /** What the type alone says: a primitive is non-null; anything else is not decided by its type. */
    public Value.Nullability nullabilityOfType(ParameterizedType parameterizedType) {
        if (parameterizedType.isPrimitiveExcludingVoid()) return ValueImpl.NullabilityImpl.NONNULL;
        return ValueImpl.NullabilityImpl.UNSPECIFIED;
    }

    public Value.Bool typeContainer(ParameterizedType parameterizedType) {
        if (parameterizedType.arrays() > 0 || parameterizedType.pointers() > 0) {
            return TRUE;
        }
        if (parameterizedType.isTypeOfNullConstant()) {
            return FALSE;
        }
        List<ParameterizedType> parts = compoundParts(parameterizedType);
        if (parts != null) {
            for (ParameterizedType part : parts) {
                if (!typeContainer(part).isTrue()) return FALSE;
            }
            return TRUE;
        }
        if (parameterizedType.isUnboundTypeParameter()) {
            return TRUE;
        }
        TypeInfo bestType = parameterizedType.bestTypeInfo();
        if (bestType == null) {
            return TRUE;
        }
        return bestType.analysis().getOrDefault(PropertyImpl.CONTAINER_TYPE, FALSE);
    }

    public Value.Independent typeIndependentFromImmutableOrNull(TypeInfo currentType, ParameterizedType type) {
        Value.Independent independent = typeIndependentFromImmutableOrNull(type);
        if (independent == null && currentType.equals(type.bestTypeInfo())) {
            return DEPENDENT; // self-reference
        }
        return independent;
    }

    public Value.Independent typeIndependentFromImmutableOrNull(ParameterizedType type) {
        Value.Immutable immutable = typeImmutableNullIfUndecided(type);
        if (immutable == null) return null;
        if (immutable.isMutable()) return DEPENDENT;
        if (immutable.isImmutableHC()) return INDEPENDENT_HC;
        return INDEPENDENT;
    }
}
