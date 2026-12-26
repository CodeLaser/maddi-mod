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

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Predicate;

import io.codelaser.maddi.cst.api.analysis.Property;
import io.codelaser.maddi.cst.api.expression.And;
import io.codelaser.maddi.cst.api.expression.Assignment;
import io.codelaser.maddi.cst.api.expression.BinaryOperator;
import io.codelaser.maddi.cst.api.expression.ConstructorCall;
import io.codelaser.maddi.cst.api.expression.EnclosedExpression;
import io.codelaser.maddi.cst.api.expression.Expression;
import io.codelaser.maddi.cst.api.expression.InlineConditional;
import io.codelaser.maddi.cst.api.expression.VariableExpression;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.FieldModifier;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.statement.IfElseStatement;
import io.codelaser.maddi.cst.api.statement.LocalVariableCreation;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.LocalVariable;
import io.codelaser.maddi.cst.api.variable.This;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;

/**
 * The lazily cached value (CodeLaser/maddi#208, maddi-mod#124): a field that, outside construction, is only written
 * once its value is still the "not computed yet" constant,
 * <pre>
 * private int hashCode = -1;
 * public int hashCode() {
 *     if (hashCode == -1) hashCode = var * 3 + version;
 *     return hashCode;
 * }
 * </pre>
 * or, as {@code String.hashCode()} does it, through a local copy: {@code int h = hash; if (h == 0) { h = ...; hash = h; }}.
 * Such a write is a memo, not a modification: {@code String}'s cached hash is why the JDK hints declare it
 * {@code @NotModified}. Treating it as one made every key put into, or looked up in, a {@code HashMap} modified (the
 * map calls {@code hashCode()} on it), and through that the types holding such keys mutable. hashCode, equals,
 * compareTo and toString are queries by contract; the alternative to recognising the idiom was asking the author for
 * an {@code @IgnoreModifications} on the cache field, which is what this decides for them.
 * <p>
 * The recognised field is marked {@link PropertyImpl#IGNORE_MODIFICATIONS_FIELD}, exactly as the annotation would,
 * so that every consumer agrees. The rule is narrow on purpose: an instance field of a primitive, boxed or
 * {@code String} type (the cached value has no content of its own to modify; boxed: maddi-mod#264, {@code Integer
 * size} guarded by {@code size == null}), written only by parameterless instance methods of its own type, each write guarded by an {@code ==} test of that field (or a local copy of it) against a constant.
 * <p>
 * A lazily created VIEW is a memo as well (maddi-mod#136, Bart 2026-11-17): gson's
 * {@code LinkedTreeMap.entrySet() { if (entrySet == null) entrySet = new EntrySet(); return entrySet; }}, as the JDK's
 * {@code HashMap.entrySet()} which the hints declare {@code @NotModified}. Same rule, for a field of an object type
 * whose every guarded write stores a new object built from {@code this} and constants only, and that captures the
 * instance (an inner class of the owner, or {@code this} as an argument): a function of the instance. A new object
 * holding nothing of the instance ({@code if (pool == null) pool = new Object()}) is lazily created state, not a view. Such a field gets {@link #LAZY_CACHE_FIELD} but NOT {@code IGNORE_MODIFICATIONS_FIELD}: only the
 * assignment of the slot is disclaimed ({@link #isMemoSlot}), while a modification through the view
 * ({@code map.entrySet().clear()}) still modifies its owner.
 * <p>
 * A field of another type that only ever receives such values ({@code Object value; if (value == null) value =
 * Long.valueOf(reference);}) caches a value too (maddi-mod#264), and is treated as a view: the slot is disclaimed. What
 * counts is the static type of the expression written; one of unknown content ({@code value = compute()}, returning an
 * {@code Object}) may be newly created state, and is not recognised.
 */
public final class LazyCacheField {

    /**
     * INTRINSIC: the field is a lazily cached value. Derived from the bodies with {@code FINAL_FIELD}; it is what
     * {@code ClearDerived} restores {@link PropertyImpl#IGNORE_MODIFICATIONS_FIELD} from, because that property is in
     * the cross-type-derived tier, which a seeded analysis clears.
     */
    public static final Property LAZY_CACHE_FIELD = new PropertyImpl("lazyCacheField", ValueImpl.BoolImpl.FALSE,
            Property.AnalysisTier.INTRINSIC);

    // maddi-mod#264: boxed values, and values in a field of a wider type; opt-out for A/B
    private static final boolean NO_BOXED_CACHE = System.getenv("NOBOXEDCACHE") != null;

    // maddi-mod#316: the conditional expression, and a final field as argument; opt-out for A/B
    private static final boolean NO_LAZY_SHAPES = System.getenv("NOLAZYSHAPES") != null;

    private static final boolean NO_LAZY_INIT = System.getenv("NOLAZYINIT") != null;

    private LazyCacheField() {
    }

    public static boolean isLazyCacheField(FieldInfo fieldInfo) {
        return fieldInfo.analysis().getOrDefault(LAZY_CACHE_FIELD, ValueImpl.BoolImpl.FALSE).isTrue();
    }

    /**
     * Write both properties. Called once a non-final field's assigning methods are known.
     */
    static void mark(FieldInfo fieldInfo) {
        if (!fieldInfo.analysis().haveAnalyzedValueFor(LAZY_CACHE_FIELD)) {
            fieldInfo.analysis().set(LAZY_CACHE_FIELD, ValueImpl.BoolImpl.TRUE);
        }
        restoreIgnoreModifications(fieldInfo);
    }

    /**
     * Whether assigning this field modifies nothing: an {@code @IgnoreModifications} field (slot and content
     * disclaimed), or a lazily cached value or view (the slot only). The link engine's slot writes ask this.
     */
    public static boolean isMemoSlot(FieldInfo fieldInfo) {
        return fieldInfo.isIgnoreModifications() || isLazyCacheField(fieldInfo);
    }

    /**
     * After a clear of the derived tier: put the disclaimer back on a recognised field. Not on a view: its content
     * is the instance's, and stays modifiable.
     */
    public static void restoreIgnoreModifications(FieldInfo fieldInfo) {
        if (isLazyCacheField(fieldInfo) && valueType(fieldInfo.type())
            && !fieldInfo.analysis().haveAnalyzedValueFor(PropertyImpl.IGNORE_MODIFICATIONS_FIELD)) {
            fieldInfo.analysis().set(PropertyImpl.IGNORE_MODIFICATIONS_FIELD, ValueImpl.BoolImpl.TRUE);
        }
    }

    /**
     * @param assigningMethods every method, outside the field's construction, that assigns the field; not empty
     * @param finalField       is a field (effectively) final; decided for the fields of the owner, declared for others
     * @param writtenElsewhere for a field that is not private: does a method of another primary type write it?
     */
    static boolean isLazyCache(FieldInfo fieldInfo, Collection<MethodInfo> assigningMethods,
                               Predicate<FieldInfo> finalField, boolean writtenElsewhere) {
        if (assigningMethods.isEmpty() || fieldInfo.isStatic() || fieldInfo.access() == null
            || !fieldInfo.access().isPrivate() && (writtenElsewhere || !isPackagePrivateLazyInit(fieldInfo))) {
            return false;
        }
        boolean view = !valueType(fieldInfo.type());
        if (view && (fieldInfo.type().arrays() > 0 || fieldInfo.type().isPrimitiveExcludingVoid())) return false;
        boolean lazyInit = view && isLazyInit(fieldInfo);
        for (MethodInfo methodInfo : assigningMethods) {
            if (methodInfo.isStatic() || !methodInfo.parameters().isEmpty() || methodInfo.typeInfo() != fieldInfo.owner()
                || methodInfo.methodBody() == null || !onlyGuardedWrites(methodInfo, fieldInfo)
                || view && !lazyInit && !onlyViewOrValueWrites(methodInfo, fieldInfo, finalField)) {
                return false;
            }
        }
        return true;
    }

    private static final String LAZY_INIT = "com.google.errorprone.annotations.concurrent.LazyInit";

    /*
     CodeLaser/maddi-mod#314: the author says that the field is a cache, with Error Prone's annotation. Then the value may
     come from anywhere ('keySet = createKeySet()'): whether that is a view or newly created state is what the code does
     not tell. The other conditions stay, as Guava also has the annotation on fields that are set and cleared
     (Futures.NonCancellationPropagatingFuture). As for a view, only the slot is disclaimed. Gate NOLAZYINIT.
     Such a field may be package-private, when nothing outside its compilation unit writes it. And the guarded block may
     fill the cache of the new object as well: 'result.descendingSet = this' (Guava's ImmutableSortedSet).
     */
    static boolean isPackagePrivateLazyInit(FieldInfo fieldInfo) {
        // not access(), which combines with the type's: a public subclass exposes a protected field of a package-private type
        return !fieldInfo.isFinal() && !fieldInfo.owner().isInterface()
               && fieldInfo.modifiers().stream().noneMatch(FieldModifier::isAccessModifier) && isLazyInit(fieldInfo);
    }

    private static boolean isLazyInit(FieldInfo fieldInfo) {
        return !NO_LAZY_INIT && fieldInfo.annotations().stream()
                .anyMatch(ae -> ae.typeInfo() != null && LAZY_INIT.equals(ae.typeInfo().fullyQualifiedName()));
    }

    // every write of the field stores 'new T(..)', its arguments 'this', constants or final fields of the instance: a function of the instance; or a
    // value without content of its own
    private static boolean onlyViewOrValueWrites(MethodInfo methodInfo, FieldInfo fieldInfo,
                                                 Predicate<FieldInfo> finalField) {
        boolean[] ok = {true};
        methodInfo.methodBody().visit(e -> {
            if (e instanceof Assignment a && isWriteOf(a, fieldInfo)
                && !isViewCreation(a.value(), fieldInfo, finalField)
                && (NO_BOXED_CACHE || !valueType(a.value().parameterizedType()))) {
                ok[0] = false;
            }
            return ok[0];
        });
        return ok[0];
    }

    /*
     A view captures the instance: an inner class of the field's owner (its implicit outer instance, 'new EntrySet()'),
     or 'this' passed explicitly ('new KeyView(this)'). A new object that holds nothing of the instance ('new Object()',
     'new ArrayList<>()', 'new ArrayList<>(items)') is lazily created STATE: its creation stays a modification (TestModificationOfElementFromGetter's
     getPool).
     */
    private static boolean isViewCreation(Expression value, FieldInfo fieldInfo, Predicate<FieldInfo> finalField) {
        if (!(unwrap(value) instanceof ConstructorCall cc) || cc.constructor() == null || cc.anonymousClass() != null
            || cc.object() != null && !isThis(cc.object())
            || !cc.parameterExpressions().stream().allMatch(p -> isThis(p) || constant(unwrap(p)) || isFinalFieldOfThis(p, finalField))) {
            return false;
        }
        TypeInfo created = cc.constructor().typeInfo();
        boolean innerOfOwner = created.isInnerClass() && created != fieldInfo.owner()
                               && created.isEqualToOrInnerClassOf(fieldInfo.owner());
        return innerOfOwner || cc.parameterExpressions().stream().anyMatch(LazyCacheField::isThis);
    }

    // maddi-mod#316: 'new ElementSet<>(entries, this)', a final field of the instance is a function of the instance too.
    // It does not make the new object a view: that still takes 'this' or an inner class
    private static boolean isFinalFieldOfThis(Expression e, Predicate<FieldInfo> finalField) {
        return !NO_LAZY_SHAPES && unwrap(e) instanceof VariableExpression ve && ve.variable() instanceof FieldReference fr
               && !fr.fieldInfo().isStatic() && (fr.isDefaultScope() || fr.scopeIsThis()) && finalField.test(fr.fieldInfo());
    }

    private static boolean isThis(Expression e) {
        return unwrap(e) instanceof VariableExpression ve && ve.variable() instanceof This;
    }

    private static boolean valueType(ParameterizedType type) {
        return type.arrays() == 0
               && (type.isPrimitiveExcludingVoid() || !NO_BOXED_CACHE && type.isBoxedExcludingVoid()
                   || type.isJavaLangString());
    }

    private static boolean onlyGuardedWrites(MethodInfo methodInfo, FieldInfo fieldInfo) {
        // locals initialised with a read of the field: 'int h = hash;'
        Set<Variable> copies = new HashSet<>();
        methodInfo.methodBody().visit(e -> {
            if (e instanceof LocalVariableCreation lvc) {
                lvc.localVariableStream().forEach(lv -> {
                    if (readsField(lv.assignmentExpression(), fieldInfo)) copies.add(lv);
                });
            }
            return true;
        });
        // the writes inside the then-block of 'if (f == K)' / 'if (copy == K)', and in the first value of
        // 'copy == K ? f = .. : copy' (maddi-mod#316)
        Set<Assignment> guarded = new HashSet<>();
        methodInfo.methodBody().visit(e -> {
            if (e instanceof IfElseStatement ifElse && guardTest(ifElse.expression(), fieldInfo, copies)) {
                ifElse.block().visit(inner -> {
                    if (inner instanceof Assignment a && isWriteOf(a, fieldInfo)) guarded.add(a);
                    return true;
                });
            }
            if (!NO_LAZY_SHAPES && e instanceof InlineConditional ic && guardTest(ic.condition(), fieldInfo, copies)) {
                ic.ifTrue().visit(inner -> {
                    if (inner instanceof Assignment a && isWriteOf(a, fieldInfo)) guarded.add(a);
                    return true;
                });
            }
            return true;
        });
        boolean anyObject = isLazyInit(fieldInfo);
        boolean[] ok = {true};
        methodInfo.methodBody().visit(e -> {
            if (e instanceof Assignment a && isWriteOf(a, fieldInfo)
                && (!guarded.contains(a) || !anyObject && !onThis(a))) ok[0] = false;
            return ok[0];
        });
        return ok[0];
    }

    // the guard says something about this object's field, not about another object's: 'if (v == null) other.v = new V()'
    private static boolean onThis(Assignment a) {
        return a.variableTarget() instanceof FieldReference fr && (fr.isDefaultScope() || fr.scopeIsThis());
    }

    private static boolean isWriteOf(Assignment a, FieldInfo fieldInfo) {
        return a.variableTarget() instanceof FieldReference fr && fr.fieldInfo() == fieldInfo;
    }

    // 'f == K', 'K == f', possibly one conjunct of '&&'
    private static boolean guardTest(Expression condition, FieldInfo fieldInfo, Set<Variable> copies) {
        Expression c = unwrap(condition);
        if (c instanceof And and) {
            return and.expressions().stream().anyMatch(e -> guardTest(e, fieldInfo, copies));
        }
        if (!(c instanceof BinaryOperator bo)) return false;
        String op = bo.operator().name();
        if ("&&".equals(op)) {
            return guardTest(bo.lhs(), fieldInfo, copies) || guardTest(bo.rhs(), fieldInfo, copies);
        }
        if (!"==".equals(op)) return false;
        Expression lhs = unwrap(bo.lhs());
        Expression rhs = unwrap(bo.rhs());
        return cacheRead(lhs, fieldInfo, copies) && constant(rhs) || cacheRead(rhs, fieldInfo, copies) && constant(lhs);
    }

    private static boolean cacheRead(Expression e, FieldInfo fieldInfo, Set<Variable> copies) {
        return readsField(e, fieldInfo)
               || e instanceof VariableExpression ve && ve.variable() instanceof LocalVariable && copies.contains(ve.variable());
    }

    private static boolean readsField(Expression e, FieldInfo fieldInfo) {
        return e != null && unwrap(e) instanceof VariableExpression ve && ve.variable() instanceof FieldReference fr
               && fr.fieldInfo() == fieldInfo && (fr.isDefaultScope() || fr.scopeIsThis());
    }

    private static boolean constant(Expression e) {
        return e.isConstant() || e.isNullConstant() || e.numericValue() != null;
    }

    private static Expression unwrap(Expression e) {
        Expression x = e;
        while (x instanceof EnclosedExpression ee) x = ee.inner();
        return x;
    }
}
