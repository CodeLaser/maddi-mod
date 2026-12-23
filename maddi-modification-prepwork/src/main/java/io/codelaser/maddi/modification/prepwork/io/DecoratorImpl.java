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

package io.codelaser.maddi.modification.prepwork.io;

import static io.codelaser.maddi.cst.impl.analysis.PropertyImpl.*;
import static io.codelaser.maddi.cst.impl.analysis.ValueImpl.BoolImpl.FALSE;
import static io.codelaser.maddi.cst.impl.analysis.ValueImpl.ImmutableImpl.MUTABLE;
import static io.codelaser.maddi.cst.impl.analysis.ValueImpl.IndependentImpl.DEPENDENT;

import java.util.*;

import io.codelaser.maddi.annotation.*;
import io.codelaser.maddi.annotation.eventual.Mark;
import io.codelaser.maddi.annotation.eventual.Only;
import io.codelaser.maddi.annotation.eventual.TestMark;
import io.codelaser.maddi.annotation.method.GetSet;
import io.codelaser.maddi.annotation.rare.AllowsInterrupt;
import io.codelaser.maddi.annotation.rare.ExternalEffects;
import io.codelaser.maddi.annotation.rare.Finalizer;
import io.codelaser.maddi.annotation.rare.IgnoreModifications;
import io.codelaser.maddi.annotation.rare.StaticSideEffects;
import io.codelaser.maddi.annotation.type.ExtensionClass;
import io.codelaser.maddi.annotation.type.Singleton;
import io.codelaser.maddi.annotation.type.UtilityClass;
import io.codelaser.maddi.cst.api.analysis.Property;
import io.codelaser.maddi.cst.api.analysis.PropertyValueMap;
import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.element.Comment;
import io.codelaser.maddi.cst.api.element.Element;
import io.codelaser.maddi.cst.api.element.ImportStatement;
import io.codelaser.maddi.cst.api.element.SourceSet;
import io.codelaser.maddi.cst.api.expression.AnnotationExpression;
import io.codelaser.maddi.cst.api.expression.Expression;
import io.codelaser.maddi.cst.api.info.*;
import io.codelaser.maddi.cst.api.output.Qualification;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.type.NullableState;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;

public class DecoratorImpl implements Qualification.Decorator {
    private final Runtime runtime;
    private final AnnotationExpression notModifiedAnnotation;
    private final AnnotationExpression modifiedAnnotation;
    private final TypeInfo immutableTi;
    private final TypeInfo independentTi;
    private final TypeInfo immutableContainerTi;
    private final TypeInfo notNullTi;
    private final TypeInfo nullableTi;
    private final TypeInfo commutableTi;
    private final TypeInfo getSetTi;
    private final TypeInfo modifiedTi;
    // eventual: the after-mark verdicts (@Immutable(after=)/@FinalFields(after=)/@Mark/@Only/@TestMark/
    // @NotModified(after=)/@Final(after=)) -- the write twin of AnnotationToProperty's eventual parsing
    private final TypeInfo notModifiedTi;
    private final TypeInfo finalTi;
    private final TypeInfo finalFieldsTi;
    private final TypeInfo markTi;
    private final TypeInfo onlyTi;
    private final TypeInfo testMarkTi;
    private final AnnotationExpression ignoreModifications;
    private final AnnotationExpression identityAnnotation;
    private final AnnotationExpression unmodifiableViewAnnotation;
    private final AnnotationExpression fluentAnnotation;
    private final AnnotationExpression finalAnnotation;
    private final AnnotationExpression containerAnnotation;
    private final AnnotationExpression utilityClassAnnotation;
    private final AnnotationExpression singletonAnnotation;
    private final TypeInfo extensionClassTi;
    private final AnnotationExpression allowInterruptAnnotation;
    private final AnnotationExpression finalizerAnnotation;
    private final AnnotationExpression staticSideEffectsAnnotation;
    // the ownership pass's verdicts (maddi-mod docs/roadmap/ownership.md): present only when it ran
    private final AnnotationExpression freshAnnotation;
    private final AnnotationExpression borrowedAnnotation;
    private final TypeInfo ownedTi;
    private final SourceSet sourceSetOfRequest;

    private final Set<Class<?>> importsNeeded = new HashSet<>();
    // EXPLICIT mode: print every computed verdict, including the ones this decorator otherwise leaves to a default.
    // The defaults assumed here are not the hints compiler's: an unannotated parameter reads back @NotModified when
    // its type is @Immutable(hc) (a T), an unannotated @FinalFields type reads back mutable. Hints written from a
    // source analysis (ComposeAnalysisHints) must round-trip to the computed verdicts, so they use this mode: on vavr
    // the default mode turned 731 computed-modified parameters and 143 dependent ones into optimistic claims.
    private final boolean explicit;

    private final Map<Element, Element> translationMap;

    public DecoratorImpl(Runtime runtime, SourceSet sourceSetOfRequest) {
        this(runtime, sourceSetOfRequest, null);
    }

    public DecoratorImpl(Runtime runtime, SourceSet sourceSetOfRequest, Map<Element, Element> translationMap) {
        this(runtime, sourceSetOfRequest, translationMap, false);
    }

    /** {@code explicit}: print every computed verdict, not only the ones that differ from this decorator's defaults. */
    public DecoratorImpl(Runtime runtime, SourceSet sourceSetOfRequest, Map<Element, Element> translationMap,
                         boolean explicit) {
        this.explicit = explicit;
        this.sourceSetOfRequest = sourceSetOfRequest;
        this.runtime = runtime;
        notModifiedTi = runtime.getFullyQualified(NotModified.class, true, sourceSetOfRequest);
        notModifiedAnnotation = runtime.newAnnotationExpressionBuilder().setTypeInfo(notModifiedTi).build();
        modifiedTi = runtime.getFullyQualified(Modified.class, true, sourceSetOfRequest);
        modifiedAnnotation = runtime.newAnnotationExpressionBuilder().setTypeInfo(modifiedTi).build();
        independentTi = runtime.getFullyQualified(Independent.class, true, sourceSetOfRequest);
        immutableTi = runtime.getFullyQualified(Immutable.class, true, sourceSetOfRequest);
        finalFieldsTi = runtime.getFullyQualified(FinalFields.class, true, sourceSetOfRequest);
        markTi = runtime.getFullyQualified(Mark.class, true, sourceSetOfRequest);
        onlyTi = runtime.getFullyQualified(Only.class, true, sourceSetOfRequest);
        testMarkTi = runtime.getFullyQualified(TestMark.class, true, sourceSetOfRequest);
        finalTi = runtime.getFullyQualified(Final.class, true, sourceSetOfRequest);
        TypeInfo containerTi = runtime.getFullyQualified(Container.class, true, sourceSetOfRequest);
        immutableContainerTi = runtime.getFullyQualified(ImmutableContainer.class, true, sourceSetOfRequest);
        finalAnnotation = runtime.newAnnotationExpressionBuilder().setTypeInfo(finalTi).build();
        containerAnnotation = runtime.newAnnotationExpressionBuilder().setTypeInfo(containerTi).build();
        TypeInfo identityTi = runtime.getFullyQualified(Identity.class, true, sourceSetOfRequest);
        identityAnnotation = runtime.newAnnotationExpressionBuilder().setTypeInfo(identityTi).build();
        TypeInfo unmodifiableViewTi = runtime.getFullyQualified(UnmodifiableView.class, true, sourceSetOfRequest);
        unmodifiableViewAnnotation = runtime.newAnnotationExpressionBuilder().setTypeInfo(unmodifiableViewTi).build();
        TypeInfo fluentTi = runtime.getFullyQualified(Fluent.class, true, sourceSetOfRequest);
        fluentAnnotation = runtime.newAnnotationExpressionBuilder().setTypeInfo(fluentTi).build();
        notNullTi = runtime.getFullyQualified(NotNull.class, true, sourceSetOfRequest);
        nullableTi = runtime.getFullyQualified(Nullable.class, true, sourceSetOfRequest);
        this.translationMap = translationMap;
        TypeInfo utilityClassTi = runtime.getFullyQualified(UtilityClass.class, true, sourceSetOfRequest);
        utilityClassAnnotation = runtime.newAnnotationExpressionBuilder().setTypeInfo(utilityClassTi).build();
        singletonAnnotation = runtime.newAnnotationExpressionBuilder()
                .setTypeInfo(runtime.getFullyQualified(Singleton.class, true, sourceSetOfRequest)).build();
        extensionClassTi = runtime.getFullyQualified(ExtensionClass.class, true, sourceSetOfRequest);
        TypeInfo ignoreModsTi = runtime.getFullyQualified(IgnoreModifications.class, true, sourceSetOfRequest);
        ignoreModifications = runtime.newAnnotationExpressionBuilder().setTypeInfo(ignoreModsTi).build();
        TypeInfo allowInterruptTi = runtime.getFullyQualified(AllowsInterrupt.class, true, sourceSetOfRequest);
        allowInterruptAnnotation = runtime.newAnnotationExpressionBuilder().setTypeInfo(allowInterruptTi).build();
        TypeInfo finalizerTi = runtime.getFullyQualified(Finalizer.class, true, sourceSetOfRequest);
        finalizerAnnotation = runtime.newAnnotationExpressionBuilder().setTypeInfo(finalizerTi).build();
        TypeInfo staticSideEffectsTi = runtime.getFullyQualified(StaticSideEffects.class, true, sourceSetOfRequest);
        staticSideEffectsAnnotation = runtime.newAnnotationExpressionBuilder().setTypeInfo(staticSideEffectsTi).build();
        freshAnnotation = runtime.newAnnotationExpressionBuilder()
                .setTypeInfo(runtime.getFullyQualified(Fresh.class, true, sourceSetOfRequest)).build();
        borrowedAnnotation = runtime.newAnnotationExpressionBuilder()
                .setTypeInfo(runtime.getFullyQualified(Borrowed.class, true, sourceSetOfRequest)).build();
        ownedTi = runtime.getFullyQualified(Owned.class, true, sourceSetOfRequest);
        commutableTi = runtime.getFullyQualified(Commutable.class, true, sourceSetOfRequest);
        getSetTi = runtime.getFullyQualified(GetSet.class, true, sourceSetOfRequest);
    }

    /**
     * {@code @ExternalEffects("fileSystem")}, or {@code @ExternalEffects({"fileSystem", "process"})}, sorted. Looked
     * up only when a method has effects, unlike the others: the annotation is of 2026-12, and a class path with an
     * older maddi-annotation lacks it. Null then: nothing can be written.
     */
    private AnnotationExpression externalEffectsAnnotation(Set<String> kinds) {
        TypeInfo ti = runtime.getFullyQualified(ExternalEffects.class, false, sourceSetOfRequest);
        if (ti == null) return null;
        List<Expression> values = kinds.stream().sorted().<Expression>map(runtime::newStringConstant).toList();
        Expression value = values.size() == 1 ? values.getFirst()
                : runtime.newArrayInitializerBuilder().setExpressions(values)
                .setCommonType(runtime.stringParameterizedType()).build();
        return runtime.newAnnotationExpressionBuilder().setTypeInfo(ti).addKeyValuePair("value", value).build();
    }

    @Override
    public List<Comment> comments(Element hasAnnotations) {
        if (hasAnnotations instanceof Info info) {
            Value.Message errorMessage = info.analysis().getOrDefault(PropertyImpl.ANALYZER_ERROR, ValueImpl.MessageImpl.EMPTY);
            if (!errorMessage.isEmpty()) {
                return List.of(runtime.newSingleLineComment(null, errorMessage.message()));
            }
        }
        return List.of();
    }

    protected record AnnotationProperty(AnnotationExpression annotationExpression, Property property) {
    }

    @Override
    public List<AnnotationExpression> annotations(Element info) {
        return annotationAndProperties(info).stream().map(AnnotationProperty::annotationExpression).toList();
    }

    protected boolean isAnnotated(Info info, Property property) {
        return false;
    }

    protected List<AnnotationProperty> annotationAndProperties(Element infoIn) {
        Element info = translationMap == null ? infoIn : translationMap.getOrDefault(infoIn, infoIn);
        Property propertyUnmodified = null;
        Property propertyModifiedAnnotated = null;
        boolean modifiedHcOnly = false; // @Modified(hc=true): the structural twin is TRUE where the deep verdict is modified (#25)
        Value.Immutable immutable = null;
        Property propertyImmutable = null;
        Value.Independent independent = null;
        Map<Integer, Integer> linkToParametersReturnValue = null;
        Property propertyIndependent = null;
        Property propertyFinalField = null;
        Property propertyContainer = null;
        Property propertyIdentity = null;
        Property propertyUnmodifiableView = null;
        Property propertyFluent = null;
        Property propertyFinalizer = null;
        Property propertyFresh = null;
        Property propertyBorrowed = null;
        Property propertyOwned = null;
        boolean ownedElements = false;
        // the declared type of the value whose nullability is printed, and its property (explicit mode only:
        // user-facing null annotations are NullabilityDecorator's, in the flavour the user chose)
        ParameterizedType nullabilityType = null;
        Property propertyNullability = null;
        PropertyValueMap analysis = info.analysis();
        Property propertyUtilityClass = null;
        Property propertySingleton = null;
        TypeInfo extensionOf = null; // EXTENSION_CLASS: @ExtensionClass(of=E.class) in place of @UtilityClass
        Property propertyIgnoreModifications = null;
        Property propertyStaticSideEffects = null;
        Set<String> externalEffects = Set.of();             // EXTERNAL_EFFECTS_METHOD
        Property propertyAllowInterrupt = null;
        Value.CommutableData commutableData = null;
        Value.FieldValue fieldValue = null;
        Value.GetSetEquivalent getSetEquivalent = null;
        Property downcast = null;
        Value.VariableToTypeInfoSet downcastValue = null;
        // eventual after-mark verdicts (the write twin of AnnotationToProperty)
        Value.Eventual eventual = null;                    // EVENTUAL_METHOD / EVENTUAL_PARAMETER
        Value.EventuallyImmutable eventuallyImmutable = null;  // EVENTUALLY_IMMUTABLE_TYPE
        Set<String> eventuallyFinalLabels = null;          // EVENTUALLY_FINAL_FIELD
        Set<String> eventuallyNonModifyingLabels = null;   // EVENTUALLY_NON_MODIFYING_METHOD / _UNMODIFIED_PARAMETER
        switch (info) {
            case MethodInfo methodInfo -> {
                boolean noReturn = methodInfo.isConstructor() || !methodInfo.hasReturnValue();
                if (!noReturn) {
                    immutable = immutable(analysis.getOrDefault(IMMUTABLE_METHOD, MUTABLE),
                            methodInfo.returnType());
                    Value.Independent independentValue = analysis.getOrDefault(INDEPENDENT_METHOD, DEPENDENT);
                    independent = independent(independentValue, methodInfo.returnType());
                    linkToParametersReturnValue = independentValue.linkToParametersReturnValue();
                    nullabilityType = methodInfo.returnType();
                }
                propertyIndependent = INDEPENDENT_METHOD;
                propertyNullability = NULLABILITY_METHOD;
                propertyImmutable = IMMUTABLE_METHOD;
                propertyUnmodified = !methodInfo.isConstructor() && analysis.getOrDefault(NON_MODIFYING_METHOD, FALSE).isTrue()
                        ? NON_MODIFYING_METHOD : null;
                modifiedHcOnly = propertyUnmodified == null && !methodInfo.isConstructor() && analysis.getOrDefault(
                        PropertyImpl.STRUCTURALLY_NON_MODIFYING_METHOD, FALSE).isTrue();
                // a "hidden content only" modification is a positive verdict, printed like @NotModified is
                if ((explicit || modifiedHcOnly) && !methodInfo.isConstructor() && propertyUnmodified == null) {
                    propertyModifiedAnnotated = NON_MODIFYING_METHOD;
                }
                propertyIdentity = methodInfo.isIdentity() ? IDENTITY_METHOD : null;
                propertyUnmodifiableView = !methodInfo.isConstructor()
                                           && analysis.getOrDefault(UNMODIFIABLE_VIEW_METHOD, FALSE).isTrue()
                        ? UNMODIFIABLE_VIEW_METHOD : null;
                propertyFluent = methodInfo.isFluent() ? FLUENT_METHOD : null;
                propertyIgnoreModifications = methodInfo.isIgnoreModification() ? IGNORE_MODIFICATION_METHOD : null;
                propertyStaticSideEffects = analysis.getOrDefault(STATIC_SIDE_EFFECTS_METHOD, FALSE).isTrue()
                        ? STATIC_SIDE_EFFECTS_METHOD : null;
                externalEffects = analysis.getOrDefault(EXTERNAL_EFFECTS_METHOD,
                        ValueImpl.SetOfStringsImpl.EMPTY_SET).set();
                propertyAllowInterrupt = methodInfo.allowsInterrupts() ? METHOD_ALLOWS_INTERRUPTS : null;
                propertyFinalizer = methodInfo.analysis().getOrDefault(FINALIZER_METHOD, FALSE).isTrue()
                        ? FINALIZER_METHOD : null;
                propertyFresh = !noReturn && analysis.getOrDefault(FRESH_METHOD, FALSE).isTrue() ? FRESH_METHOD : null;
                commutableData = analysis.getOrNull(COMMUTABLE_METHODS, ValueImpl.CommutableDataImpl.class);
                fieldValue = methodInfo.getSetField();
                getSetEquivalent = analysis.getOrNull(GET_SET_EQUIVALENT, ValueImpl.GetSetEquivalentImpl.class);
                eventual = analysis.getOrDefault(EVENTUAL_METHOD, ValueImpl.EventualImpl.NOT_EVENTUAL);
                Value.SetOfStrings enm = analysis.getOrDefault(EVENTUALLY_NON_MODIFYING_METHOD,
                        ValueImpl.SetOfStringsImpl.EMPTY_SET);
                if (!enm.set().isEmpty()) eventuallyNonModifyingLabels = enm.set();
            }
            case FieldInfo fieldInfo -> {
                propertyUnmodified = !fieldInfo.type().isPrimitiveStringClass()
                                     && analysis.getOrDefault(UNMODIFIED_FIELD, FALSE).isTrue() ? UNMODIFIED_FIELD : null;
                immutable = immutable(analysis.getOrDefault(IMMUTABLE_FIELD, MUTABLE), fieldInfo.type());
                propertyImmutable = IMMUTABLE_FIELD;
                independent = independent(analysis.getOrDefault(INDEPENDENT_FIELD, DEPENDENT), fieldInfo.type());
                propertyIndependent = INDEPENDENT_FIELD;
                propertyFinalField = !fieldInfo.isFinal() && fieldInfo.isPropertyFinal() ? FINAL_FIELD : null;
                propertyIgnoreModifications = fieldInfo.isIgnoreModifications() ? IGNORE_MODIFICATIONS_FIELD : null;
                propertyNullability = NULLABILITY_FIELD;
                nullabilityType = fieldInfo.type();
                Value.SetOfStrings eff = analysis.getOrDefault(EVENTUALLY_FINAL_FIELD,
                        ValueImpl.SetOfStringsImpl.EMPTY_SET);
                if (!eff.set().isEmpty()) eventuallyFinalLabels = eff.set();
                propertyOwned = analysis.getOrDefault(OWNED_FIELD, FALSE).isTrue() ? OWNED_FIELD : null;
                ownedElements = propertyOwned != null && analysis.getOrDefault(OWNED_ELEMENTS_FIELD, FALSE).isTrue();
            }
            case ParameterInfo pi -> {
                boolean isUnmodified = analysis.getOrDefault(UNMODIFIED_PARAMETER, FALSE).isTrue();
                propertyUnmodified = !pi.parameterizedType().isPrimitiveStringClass()
                                     && isUnmodified ? UNMODIFIED_PARAMETER : null;
                modifiedHcOnly = !isUnmodified && analysis.getOrDefault(
                        PropertyImpl.STRUCTURALLY_UNMODIFIED_PARAMETER, FALSE).isTrue();
                propertyModifiedAnnotated = !pi.parameterizedType().isPrimitiveStringClass()
                                            && !isUnmodified
                                            && (explicit || modifiedHcOnly || isAnnotated(pi, UNMODIFIED_PARAMETER))
                        ? UNMODIFIED_PARAMETER : null;
                immutable = immutable(analysis.getOrDefault(IMMUTABLE_PARAMETER, MUTABLE), pi.parameterizedType());
                propertyImmutable = IMMUTABLE_PARAMETER;
                Value.Independent independentValue = analysis.getOrDefault(INDEPENDENT_PARAMETER, DEPENDENT);
                independent = independent(independentValue, pi.parameterizedType());
                linkToParametersReturnValue = independentValue.linkToParametersReturnValue();
                propertyIndependent = INDEPENDENT_PARAMETER;
                propertyNullability = NULLABILITY_PARAMETER;
                nullabilityType = pi.parameterizedType();
                propertyIgnoreModifications = pi.isIgnoreModifications() ? IGNORE_MODIFICATIONS_PARAMETER : null;
                propertyBorrowed = analysis.getOrDefault(BORROWED_PARAMETER, FALSE).isTrue() ? BORROWED_PARAMETER : null;
                Value.VariableToTypeInfoSet casts = analysis.getOrDefault(DOWNCAST_PARAMETER, ValueImpl.VariableToTypeInfoSetImpl.EMPTY);
                if (!casts.variableToTypeInfoSet().isEmpty() && !pi.isUnmodified()) {
                    downcast = DOWNCAST_PARAMETER;
                    downcastValue = casts;
                }
                eventual = analysis.getOrDefault(EVENTUAL_PARAMETER, ValueImpl.EventualImpl.NOT_EVENTUAL);
                Value.SetOfStrings eup = analysis.getOrDefault(EVENTUALLY_UNMODIFIED_PARAMETER,
                        ValueImpl.SetOfStringsImpl.EMPTY_SET);
                if (!eup.set().isEmpty()) eventuallyNonModifyingLabels = eup.set();
            }
            case TypeInfo typeInfo -> {
                immutable = analysis.getOrDefault(IMMUTABLE_TYPE, MUTABLE);
                independent = nonTrivialIndependentType(analysis.getOrDefault(INDEPENDENT_TYPE, DEPENDENT), immutable);
                // only the most specific: @ExtensionClass, else @UtilityClass, else @Immutable/@Independent
                // (CodeLaser/maddi-mod#78)
                boolean utilityClass = analysis.getOrDefault(UTILITY_CLASS, FALSE).isTrue();
                Set<TypeInfo> extensionClass = analysis.getOrDefault(EXTENSION_CLASS,
                        ValueImpl.SetOfTypeInfoImpl.EMPTY).typeInfoSet();
                if (extensionClass.size() == 1) {
                    extensionOf = extensionClass.iterator().next();
                } else if (utilityClass) {
                    propertyUtilityClass = UTILITY_CLASS;
                } else {
                    propertyImmutable = IMMUTABLE_TYPE;
                    propertyIndependent = INDEPENDENT_TYPE;
                }
                propertyContainer = analysis.getOrDefault(CONTAINER_TYPE, FALSE).isTrue() ? CONTAINER_TYPE : null;
                propertySingleton = analysis.getOrDefault(SINGLETON, FALSE).isTrue() ? SINGLETON : null;
                eventuallyImmutable = analysis.getOrDefault(EVENTUALLY_IMMUTABLE_TYPE,
                        ValueImpl.EventuallyImmutableImpl.NOT_EVENTUAL);
            }
            case TypeParameter typeParameter -> {
                immutable = MUTABLE;
                independent = analysis.getOrDefault(INDEPENDENT_TYPE_PARAMETER, DEPENDENT);
                propertyImmutable = IMMUTABLE_TYPE;
                propertyIndependent = INDEPENDENT_TYPE_PARAMETER;
            }
            default -> throw new UnsupportedOperationException();
        }

        List<AnnotationProperty> list = new ArrayList<>();
        if (propertyFinalField != null) {
            importsNeeded.add(Final.class);
            list.add(new AnnotationProperty(finalAnnotation, propertyFinalField));
        }
        if (propertyIdentity != null) {
            importsNeeded.add(Identity.class);
            list.add(new AnnotationProperty(identityAnnotation, propertyIdentity));
        }
        if (propertyUnmodifiableView != null) {
            importsNeeded.add(UnmodifiableView.class);
            list.add(new AnnotationProperty(unmodifiableViewAnnotation, propertyUnmodifiableView));
        }
        if (propertyFluent != null) {
            importsNeeded.add(Fluent.class);
            list.add(new AnnotationProperty(fluentAnnotation, propertyFluent));
        }
        if (propertyFresh != null) {
            importsNeeded.add(Fresh.class);
            list.add(new AnnotationProperty(freshAnnotation, propertyFresh));
        }
        if (propertyBorrowed != null) {
            importsNeeded.add(Borrowed.class);
            list.add(new AnnotationProperty(borrowedAnnotation, propertyBorrowed));
        }
        if (propertyOwned != null) {
            importsNeeded.add(Owned.class);
            var b = runtime.newAnnotationExpressionBuilder().setTypeInfo(ownedTi);
            if (ownedElements) b.addKeyValuePair("elements", runtime.constantTrue());
            list.add(new AnnotationProperty(b.build(), propertyOwned));
        }
        if (propertyAllowInterrupt != null) {
            importsNeeded.add(AllowsInterrupt.class);
            list.add(new AnnotationProperty(allowInterruptAnnotation, propertyAllowInterrupt));
        }
        if (propertyIgnoreModifications != null) {
            importsNeeded.add(IgnoreModifications.class);
            list.add(new AnnotationProperty(ignoreModifications, propertyIgnoreModifications));
        }
        if (propertyStaticSideEffects != null) {
            importsNeeded.add(StaticSideEffects.class);
            list.add(new AnnotationProperty(staticSideEffectsAnnotation, propertyStaticSideEffects));
        }
        if (!externalEffects.isEmpty()) {
            AnnotationExpression ee = externalEffectsAnnotation(externalEffects);
            if (ee != null) {
                importsNeeded.add(ExternalEffects.class);
                list.add(new AnnotationProperty(ee, EXTERNAL_EFFECTS_METHOD));
            }
        }
        if (propertyImmutable != null && immutable != null && !immutable.isMutable()) {
            TypeInfo ti;
            if (propertyContainer != null) {
                ti = immutableContainerTi;
                importsNeeded.add(ImmutableContainer.class);
            } else {
                ti = immutableTi;
                importsNeeded.add(Immutable.class);
            }
            AnnotationExpression.Builder b = runtime.newAnnotationExpressionBuilder().setTypeInfo(ti);
            if (immutable.isImmutableHC()) {
                b.addKeyValuePair("hc", runtime.constantTrue());
            }
            list.add(new AnnotationProperty(b.build(), propertyImmutable));
        } else if (explicit && propertyImmutable == IMMUTABLE_TYPE && immutable != null && immutable.isFinalFields()) {
            // isMutable() counts @FinalFields as mutable, so the default mode prints nothing here, and the hints
            // compiler then reads the type as MUTABLE
            importsNeeded.add(FinalFields.class);
            list.add(new AnnotationProperty(runtime.newAnnotationExpressionBuilder().setTypeInfo(finalFieldsTi)
                    .build(), propertyImmutable));
            if (propertyContainer != null) {
                importsNeeded.add(Container.class);
                list.add(new AnnotationProperty(containerAnnotation, propertyContainer));
            }
        } else if (propertyContainer != null) {
            importsNeeded.add(Container.class);
            list.add(new AnnotationProperty(containerAnnotation, propertyContainer));
        }
        if (propertyIndependent != null && independent != null
            && (!independent.isDependent() || linkToParametersReturnValue != null && !linkToParametersReturnValue.isEmpty())) {
            importsNeeded.add(Independent.class);
            AnnotationExpression.Builder b = runtime.newAnnotationExpressionBuilder().setTypeInfo(independentTi);

            if (linkToParametersReturnValue != null && !linkToParametersReturnValue.isEmpty()) {
                Integer level = linkToParametersReturnValue.get(-1);
                if (level != null) {
                    if (level == 0) b.addKeyValuePair("dependentReturnValue", runtime.constantTrue());
                    else if (level == 1) b.addKeyValuePair("hcReturnValue", runtime.constantTrue());
                    else throw new UnsupportedOperationException("Level " + level);
                }
                List<Expression> keysAt0 = linkToParametersReturnValue.entrySet().stream()
                        .filter(e -> e.getValue() == 0 && e.getKey() >= 0)
                        .map(e -> (Expression) runtime.newInt(e.getKey())).toList();
                if (!keysAt0.isEmpty()) {
                    b.addKeyValuePair("dependentParameters", runtime.newArrayInitializerBuilder()
                            .setCommonType(runtime.intParameterizedType())
                            .setExpressions(keysAt0).build());
                }
                List<Expression> keysAt1 = linkToParametersReturnValue.entrySet().stream()
                        .filter(e -> e.getValue() == 1 && e.getKey() >= 0)
                        .map(e -> (Expression) runtime.newInt(e.getKey())).toList();
                if (!keysAt1.isEmpty()) {
                    b.addKeyValuePair("hcParameters", runtime.newArrayInitializerBuilder()
                            .setCommonType(runtime.intParameterizedType())
                            .setExpressions(keysAt1).build());
                }
            } else if (independent.isIndependentHc()) {
                b.addKeyValuePair("hc", runtime.constantTrue());
            }
            // the methods of the result that stay dependent: an iterator's remove()
            List<Expression> except = independent.dependentMethods().stream()
                    .map(m -> (Expression) runtime.newStringConstant(m.name())).toList();
            if (except.size() == 1) {
                b.addKeyValuePair("except", except.getFirst());
            } else if (!except.isEmpty()) {
                b.addKeyValuePair("except", runtime.newArrayInitializerBuilder()
                        .setCommonType(runtime.stringParameterizedType()).setExpressions(except).build());
            }
            list.add(new AnnotationProperty(b.build(), propertyIndependent));
        } else if (explicit && !(info instanceof TypeParameter)
                   && propertyIndependent != null && independent != null && independent.isDependent()) {
            // no @Dependent annotation exists; absent=true reads back as DEPENDENT (AnnotationToProperty)
            importsNeeded.add(Independent.class);
            list.add(new AnnotationProperty(runtime.newAnnotationExpressionBuilder().setTypeInfo(independentTi)
                    .addKeyValuePair("absent", runtime.constantTrue()).build(), propertyIndependent));
        }
        if (propertyUnmodified != null) {
            importsNeeded.add(NotModified.class);
            list.add(new AnnotationProperty(notModifiedAnnotation, propertyUnmodified));
        }
        if (propertyModifiedAnnotated != null) {
            importsNeeded.add(Modified.class);
            AnnotationExpression modified = modifiedHcOnly
                    ? runtime.newAnnotationExpressionBuilder().setTypeInfo(modifiedTi)
                    .addKeyValuePair("hc", runtime.constantTrue()).build()
                    : modifiedAnnotation;
            list.add(new AnnotationProperty(modified, propertyModifiedAnnotated));
        }
        if (explicit && nullabilityType != null
            && !(nullabilityType.isPrimitiveExcludingVoid() && nullabilityType.arrays() == 0)) {
            Value.Nullability nullability = analysis.getOrDefault(propertyNullability,
                    ValueImpl.NullabilityImpl.UNSPECIFIED);
            if (nullability.state() == NullableState.NONNULL) {
                importsNeeded.add(NotNull.class);
                AnnotationExpression.Builder b = runtime.newAnnotationExpressionBuilder().setTypeInfo(notNullTi);
                if (!nullability.arguments().isEmpty() && nullability.arguments().stream()
                        .allMatch(a -> a.state() == NullableState.NONNULL)) {
                    b.addKeyValuePair("content", runtime.constantTrue());
                }
                list.add(new AnnotationProperty(b.build(), propertyNullability));
            } else if (nullability.state() == NullableState.NULLABLE) {
                importsNeeded.add(Nullable.class);
                list.add(new AnnotationProperty(runtime.newAnnotationExpressionBuilder().setTypeInfo(nullableTi)
                        .build(), propertyNullability));
            }
        }
        if (propertyUtilityClass != null) {
            importsNeeded.add(UtilityClass.class);
            list.add(new AnnotationProperty(utilityClassAnnotation, propertyUtilityClass));
        }
        if (extensionOf != null) {
            importsNeeded.add(ExtensionClass.class);
            AnnotationExpression ec = runtime.newAnnotationExpressionBuilder().setTypeInfo(extensionClassTi)
                    .addKeyValuePair("of", runtime.newClassExpressionBuilder(extensionOf.asSimpleParameterizedType())
                            .build()).build();
            list.add(new AnnotationProperty(ec, EXTENSION_CLASS));
        }
        if (propertySingleton != null) {
            importsNeeded.add(Singleton.class);
            list.add(new AnnotationProperty(singletonAnnotation, propertySingleton));
        }
        if (propertyFinalizer != null) {
            importsNeeded.add(Finalizer.class);
            list.add(new AnnotationProperty(finalizerAnnotation, propertyFinalizer));
        }
        if (commutableData != null) {
            importsNeeded.add(Commutable.class);
            AnnotationExpression.Builder commutable = runtime.newAnnotationExpressionBuilder()
                    .setTypeInfo(commutableTi);
            if (commutableData.multi() != null && !commutableData.multi().isBlank()) {
                commutable.addKeyValuePair("multi", runtime.newStringConstant(commutableData.multi()));
            }
            if (commutableData.par() != null && !commutableData.par().isBlank()) {
                commutable.addKeyValuePair("par", runtime.newStringConstant(commutableData.par()));
            }
            if (commutableData.seq() != null && !commutableData.seq().isBlank()) {
                commutable.addKeyValuePair("seq", runtime.newStringConstant(commutableData.seq()));
            }
            list.add(new AnnotationProperty(commutable.build(), COMMUTABLE_METHODS));
        }
        if (fieldValue != null && fieldValue.field() != null) {
            assert getSetEquivalent == null;
            importsNeeded.add(GetSet.class);
            AnnotationExpression getSet = runtime.newAnnotationExpressionBuilder()
                    .setTypeInfo(getSetTi)
                    .addKeyValuePair("value", runtime.newStringConstant(fieldValue.field().name())).build();
            list.add(new AnnotationProperty(getSet, GET_SET_FIELD));
        } else if (getSetEquivalent != null) {
            importsNeeded.add(GetSet.class);
            AnnotationExpression.Builder getSet = runtime.newAnnotationExpressionBuilder()
                    .setTypeInfo(getSetTi);
            MethodInfo methodInfo = (MethodInfo) info;
            if (!methodInfo.isConstructor() && !methodInfo.isFactoryMethod()) {
                getSet.addKeyValuePair("equivalent", runtime.constantTrue()).build();
            }
            list.add(new AnnotationProperty(getSet.build(), GET_SET_EQUIVALENT));
        }
        if (downcast != null) {
            importsNeeded.add(Modified.class);
            AnnotationExpression.Builder modified = runtime.newAnnotationExpressionBuilder().setTypeInfo(modifiedTi);
            if (modifiedHcOnly) modified.addKeyValuePair("hc", runtime.constantTrue());
            modified.addKeyValuePair("downcast", runtime.constantTrue());
            if (downcastValue != null) {
                // task #42: name the cast targets — actionable for the caller (an argument that is
                // none of these types is not modified by this method)
                List<Expression> targets = downcastValue.variableToTypeInfoSet().values().stream()
                        .flatMap(Set::stream)
                        .map(TypeInfo::fullyQualifiedName)
                        .distinct().sorted()
                        .map(fqn -> (Expression) runtime.newStringConstant(fqn))
                        .toList();
                if (!targets.isEmpty()) {
                    modified.addKeyValuePair("downcastTo", runtime.newArrayInitializerBuilder()
                            .setCommonType(runtime.stringParameterizedType())
                            .setExpressions(targets).build());
                }
            }
            list.add(new AnnotationProperty(modified.build(), downcast));
        }
        // eventual after-mark verdicts. These are the novel computed output of the eventual-immutability
        // analysis; without them the decorator prints a plain @Immutable (or nothing) and the "after=" nature is
        // lost. Mirrors AnnotationToProperty's parsing (the read twin); see road-to-immutability section 060.
        if (eventuallyImmutable != null && eventuallyImmutable.isEventual()) {
            Value.Immutable level = eventuallyImmutable.immutableAfterMark();
            AnnotationExpression.Builder b = runtime.newAnnotationExpressionBuilder();
            if (level.isFinalFields()) {
                importsNeeded.add(FinalFields.class);
                b.setTypeInfo(finalFieldsTi);
            } else {
                importsNeeded.add(Immutable.class);
                b.setTypeInfo(immutableTi);
                if (level.isImmutableHC()) b.addKeyValuePair("hc", runtime.constantTrue());
            }
            b.addKeyValuePair("after", runtime.newStringConstant(eventuallyImmutable.markLabel()));
            list.add(new AnnotationProperty(b.build(), EVENTUALLY_IMMUTABLE_TYPE));
        }
        if (eventual != null && eventual.isEventual()) {
            AnnotationExpression.Builder b = runtime.newAnnotationExpressionBuilder();
            if (eventual.isMark()) {
                importsNeeded.add(Mark.class);
                b.setTypeInfo(markTi).addKeyValuePair("value", runtime.newStringConstant(eventual.markLabel()));
            } else if (eventual.isTestMark()) {
                importsNeeded.add(TestMark.class);
                b.setTypeInfo(testMarkTi).addKeyValuePair("value", runtime.newStringConstant(eventual.markLabel()));
                // before=true is the inverted sense (method returns true in the 'before' state)
                if (!Boolean.TRUE.equals(eventual.test())) b.addKeyValuePair("before", runtime.constantTrue());
            } else { // @Only, carrying exactly one of after=/before=
                importsNeeded.add(Only.class);
                b.setTypeInfo(onlyTi).addKeyValuePair(Boolean.TRUE.equals(eventual.after()) ? "after" : "before",
                        runtime.newStringConstant(eventual.markLabel()));
            }
            list.add(new AnnotationProperty(b.build(),
                    info instanceof ParameterInfo ? EVENTUAL_PARAMETER : EVENTUAL_METHOD));
        }
        if (eventuallyNonModifyingLabels != null) {
            importsNeeded.add(NotModified.class);
            AnnotationExpression nm = runtime.newAnnotationExpressionBuilder().setTypeInfo(notModifiedTi)
                    .addKeyValuePair("after", runtime.newStringConstant(joinLabels(eventuallyNonModifyingLabels)))
                    .build();
            list.add(new AnnotationProperty(nm, info instanceof ParameterInfo
                    ? EVENTUALLY_UNMODIFIED_PARAMETER : EVENTUALLY_NON_MODIFYING_METHOD));
        }
        if (eventuallyFinalLabels != null) {
            importsNeeded.add(Final.class);
            AnnotationExpression fin = runtime.newAnnotationExpressionBuilder().setTypeInfo(finalTi)
                    .addKeyValuePair("after", runtime.newStringConstant(joinLabels(eventuallyFinalLabels)))
                    .build();
            list.add(new AnnotationProperty(fin, EVENTUALLY_FINAL_FIELD));
        }
        return list;
    }

    // a label set is printed as its field names, comma-separated, sorted for determinism (the inverse of
    // EventualImpl.labelToFields)
    private static String joinLabels(Set<String> labels) {
        return String.join(",", new TreeSet<>(labels));
    }

    // we're only showing IMMUTABLE in non-trivial cases
    private Value.Immutable immutable(Value.Immutable immutable, ParameterizedType parameterizedType) {
        if (parameterizedType.isPrimitiveStringClass() || parameterizedType.isUnboundTypeParameter()) return null;
        return immutable;
    }

    // we're only showing INDEPENDENT when both the type and the current type are not immutable (hc or not).
    private Value.Independent independent(Value.Independent independent, ParameterizedType parameterizedType) {
        if (parameterizedType.isVoidOrJavaLangVoid() || parameterizedType.isPrimitiveStringClass()) return null;
        return independent;
    }

    private Value.Independent nonTrivialIndependentType(Value.Independent independent, Value.Immutable immutable) {
        if (immutable.isImmutable() || immutable.isImmutableHC() && independent.isIndependentHc()) return null;
        return independent;
    }

    @Override
    public List<ImportStatement> importStatements() {
        return importsNeeded.stream().map(Class::getCanonicalName).sorted()
                .map(s -> runtime.newImportStatementBuilder().setImport(s).build())
                .toList();
    }
}
