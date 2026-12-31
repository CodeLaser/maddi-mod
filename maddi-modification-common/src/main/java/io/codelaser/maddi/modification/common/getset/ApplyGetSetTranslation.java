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

package io.codelaser.maddi.modification.common.getset;


import java.util.Map;
import java.util.function.BiConsumer;

import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.element.Source;
import io.codelaser.maddi.cst.api.expression.*;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.translate.TranslationMap;
import io.codelaser.maddi.cst.api.type.NamedType;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.Variable;

public record ApplyGetSetTranslation(Runtime runtime,
                                     BiConsumer<MethodInfo, Value.FieldValue> observer)
        implements TranslationMap {

    public ApplyGetSetTranslation(Runtime runtime) {
        this(runtime, (_, _) -> {
        });
    }

    /**
     * A callee's getter/setter status as this translation reads it, for a caller that must know what its result
     * depended on: prep records it per type, so that a rewired type can tell whether its carried prep data still holds
     * ({@code PrepAnalyzer.GET_SET_ASSUMPTIONS}).
     */
    public static String describe(Value.FieldValue getSet) {
        if (getSet == null || getSet.field() == null) return "-";
        return (getSet.setter() ? "set " : "get ") + getSet.field().fullyQualifiedName() + "/"
               + getSet.parameterIndexOfIndex() + (getSet.list() ? " list" : "");
    }

    /** The status {@link #translateExpression} would read, computed on demand as it does. */
    public static Value.FieldValue currentGetSet(MethodInfo methodInfo) {
        ensureGetSet(methodInfo);
        return methodInfo.getSetField(); // includes the status a library method inherits (MethodInfoImpl)
    }

    @Override
    public Variable translateVariableRecursively(Variable variable) {
        return runtime.translateVariableRecursively(this, variable);
    }

    @Override
    public boolean isClearAnalysis() {
        return false;
    }

    /*
    a chain of @Fluent setters will be translated to a chain of comma expressions, as follows:

    new Builder().setA(a).setB(b).setC(c).build()

    becomes

    (e.a = a, e.b = b, e.c = c, e.build())  with e the 'new Builder()' object.

    This ensures that all assignments have the same scope object.
    To do this properly, we must (a) properly implement comma expressions, (b) have simple @Fluent already analyzed

     */
    @Override
    public Expression translateExpression(Expression expression) {
        if (expression instanceof Lambda || expression instanceof ConstructorCall cc && cc.anonymousClass() != null) {
            return null; // keep hands off
        }
        if (expression instanceof SwitchExpression se) {
            Expression tSelect = se.selector().translate(this);
            if (tSelect == se.selector()) return null; // no change, we'll not go deeper here but someplace else
            return se.withSelector(tSelect);
        }
        if (expression instanceof MethodCall mc) {
            ensureGetSet(mc.methodInfo());

            Value.FieldValue getSet = mc.methodInfo().getSetField();
            observer.accept(mc.methodInfo(), getSet);
            if (getSet.field() != null) {
                ParameterizedType type = mc.concreteReturnType();
                Source objectSourceIn = mc.object().source();
                Source objectSource = objectSourceIn == null ? runtime.noSource() : objectSourceIn;
                assert objectSource != null;

                if (getSet.setter()) {
                    // setter
                    return replaceByAssignmentOrComma(mc, getSet, type, objectSource);
                }
                // getter
                return replaceByVariableExpression(mc, getSet, type, objectSource);
            }
        }
        return expression;
    }

    // getter
    private VariableExpression replaceByVariableExpression(MethodCall mc,
                                                           Value.FieldValue getSet,
                                                           ParameterizedType type,
                                                           Source objectSource) {
        Expression object = unwrap(mc.object().translate(this));
        Variable variable;
        if (mc.parameterExpressions().size() == 1) {
            ParameterizedType ofCall = type.copyWithArrays(type.arrays() + 1);
            // a list field keeps the array form of the call's type: its elements are read as an array's
            ParameterizedType arrayType = getSet.field().type().arrays() == 0 ? ofCall
                    : fieldType(runtime, getSet.field(), object.parameterizedType(), ofCall);
            FieldReference fr = runtime.newFieldReference(getSet.field(), object, arrayType);
            Expression index = mc.parameterExpressions().getFirst();
            Expression replacedIndex = index.translate(this);
            VariableExpression arrayExpression = runtime.newVariableExpressionBuilder()
                    .setVariable(fr)
                    .setSource(objectSource)
                    .build();
            variable = runtime.newDependentVariable(arrayExpression, replacedIndex, type);
        } else {
            variable = runtime.newFieldReference(getSet.field(), object,
                    fieldType(runtime, getSet.field(), object.parameterizedType(), type));
        }
        return runtime.newVariableExpressionBuilder().setVariable(variable).setSource(mc.source()).build();
    }

    // setter
    private Expression replaceByAssignmentOrComma(MethodCall mc,
                                                  Value.FieldValue getSet,
                                                  ParameterizedType type,
                                                  Source objectSource) {

        Expression translatedObject = mc.object().translate(this);
        Expression object;
        CommaExpression previousFluent;
        if (translatedObject instanceof CommaExpression ce) {
            previousFluent = ce;
            object = ce.expressions().getLast();
        } else {
            object = unwrap(translatedObject);
            previousFluent = null;
        }
        Variable v;
        if (getSet.hasIndex()) {
            Expression replacedIndex = mc.parameterExpressions().get(getSet.parameterIndexOfIndex())
                    .translate(this);
            ParameterizedType ofCall = type.copyWithArrays(type.arrays() + 1);
            // a list field keeps the array form of the call's type: its elements are read as an array's
            ParameterizedType arrayType = getSet.field().type().arrays() == 0 ? ofCall
                    : fieldType(runtime, getSet.field(), object.parameterizedType(), ofCall);
            FieldReference fr = runtime.newFieldReference(getSet.field(), object, arrayType);
            VariableExpression arrayExpression = runtime.newVariableExpressionBuilder()
                    .setVariable(fr)
                    .setSource(objectSource)
                    .build();
            v = runtime.newDependentVariable(arrayExpression, replacedIndex, type);
        } else {
            v = runtime.newFieldReference(getSet.field(), object,
                    fieldType(runtime, getSet.field(), object.parameterizedType(),
                            TYPE_OF_CALL ? object.parameterizedType() : getSet.field().type()));
        }
        VariableExpression target = runtime.newVariableExpressionBuilder().setVariable(v).setSource(mc.source()).build();
        int index = getSet.parameterIndexOfValue();
        Expression parameterExpression = index < mc.parameterExpressions().size() ? mc.parameterExpressions().get(index)
                : runtime.newEmptyExpression();
        Expression replacedValue = parameterExpression.translate(this);
        Assignment assignment = runtime.newAssignmentBuilder()
                .setSource(mc.source()).
                setTarget(target).setValue(replacedValue).build();

        if (GetSetHelper.isFluentSetter(mc.methodInfo()) || previousFluent != null) {
            CommaExpression.Builder builder = runtime().newCommaBuilder();
            if (previousFluent != null) {
                builder.addExpressions(previousFluent.expressions().subList(0, previousFluent.expressions().size() - 1));
            }
            builder.addExpression(assignment);
            builder.addExpression(object);
            return builder.build();
        }
        return assignment;
    }

    // go back to the type of the call
    private static final boolean TYPE_OF_CALL = System.getenv("GETSETCALLTYPE") != null;

    /**
     * The type of {@code field} read or written by a getter or setter called on an object of type {@code objectType}: the
     * field's own, with the object's type arguments, never that of the call. A getter can return a supertype
     * ({@code Map asMap()} of a {@code ConcurrentHashMap} field) and a fluent setter returns its object. One
     * variable has one type: the type decides the virtual fields made on it (CodeLaser/maddi-mod#250).
     *
     * @param typeOfCall for a field typed by a type parameter that the object's type does not bind
     */
    public static ParameterizedType fieldType(Runtime runtime, FieldInfo field, ParameterizedType objectType,
                                              ParameterizedType typeOfCall) {
        if (TYPE_OF_CALL) return typeOfCall;
        ParameterizedType declared = field.type();
        TypeInfo owner = field.owner();
        ParameterizedType result = declared;
        if (!owner.typeParameters().isEmpty() && objectType.typeInfo() != null && objectType.arrays() == 0) {
            ParameterizedType concreteOwner = objectType.typeInfo() == owner ? objectType
                    : objectType.concreteSuperType(owner.asParameterizedType());
            if (concreteOwner != null) {
                Map<NamedType, ParameterizedType> map = concreteOwner.initialTypeParameterMap();
                if (!map.isEmpty()) result = declared.applyTranslation(runtime, map);
            }
        }
        return result.typeParameter() != null ? typeOfCall : result;
    }

    private static Expression unwrap(Expression object) {
        if (object instanceof EnclosedExpression ee) return unwrap(ee.inner());
        if (object instanceof Cast cast && cast.expression() instanceof VariableExpression ve) {
            return unwrap(ve);
        }
        return object;
    }

    /*
    Depending on the order of the primary types in "PrepAnalyzer.doPrimaryTypes", the getSet analysis may have
    happened already, or not. TestCallGraph2 contains an example where this can go wrong, but note that the execution
    order for the modification analyzer does not catch this problem.

     */
    private static void ensureGetSet(MethodInfo methodInfo) {
        // A qualified explicit constructor invocation 'outer.super(...)' (JLS 8.8.7.1) is represented as a MethodCall
        // whose methodInfo() is the superclass constructor. Get/set analysis is meaningless for a constructor, and
        // GetSetHelper.doGetSetAnalysis asserts against being given one, so exclude constructors here.
        // A method resolved from a compiled (byte-code) type has no source body; get/set cannot be computed for it
        // and doGetSetAnalysis asserts methodBody != null, so exclude those too.
        if (!methodInfo.isAbstract() && !methodInfo.isConstructor() && methodInfo.methodBody() != null) {
            GetSetHelper.doGetSetAnalysis(methodInfo, methodInfo.methodBody());
        }
    }
}
