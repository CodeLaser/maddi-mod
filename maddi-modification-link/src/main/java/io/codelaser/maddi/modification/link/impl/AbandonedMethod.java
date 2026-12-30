package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.element.Element;
import io.codelaser.maddi.cst.api.element.RecordPattern;
import io.codelaser.maddi.cst.api.expression.ArrayLength;
import io.codelaser.maddi.cst.api.expression.Assignment;
import io.codelaser.maddi.cst.api.expression.BinaryOperator;
import io.codelaser.maddi.cst.api.expression.ConstructorCall;
import io.codelaser.maddi.cst.api.expression.Expression;
import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.expression.MethodReference;
import io.codelaser.maddi.cst.api.expression.VariableExpression;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.statement.LocalTypeDeclaration;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.DependentVariable;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;

import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;

/**
 * What is still known of a method whose analysis was abandoned ({@code DEGRADED_ANALYSIS_METHOD}: the work ceiling, a
 * crash, no prep data). Without evidence every parameter counts as modified and dependent; but a parameter that the
 * body never mentions is neither, whatever the engine did not get to: Markdig's {@code ProcessEmphasis(processor, ..)}
 * trips the ceiling and never uses {@code processor} (CodeLaser/maddi-mod#285, #239).
 */
public final class AbandonedMethod {
    private static final boolean NO_UNMENTIONED = Gate.isSet("NOUNMENTIONEDPARAMETER");
    /**
     * CodeLaser/maddi-mod#354, on by default since 2026-12-30, opt-out NOABANDONEDFIELDS: the fields that an abandoned
     * method reads ({@link #fieldsRead}) are taken as modified, as its parameters are. Settable for tests.
     */
    public static volatile boolean abandonedFields = !Gate.isSet("NOABANDONEDFIELDS");

    private AbandonedMethod() {
    }

    /**
     * True for a parameter of an abandoned source method whose body does not mention it, in a lambda, an anonymous or
     * a local class neither. It speaks for the body only: an override can still modify its own.
     * Not for constructors: a record's compact one assigns its parameters without a mention.
     * Gate NOUNMENTIONEDPARAMETER.
     */
    public static boolean leavesAlone(ParameterInfo pi) {
        if (NO_UNMENTIONED) return false;
        MethodInfo methodInfo = pi.methodInfo();
        return methodInfo.analysis().getOrDefault(PropertyImpl.DEGRADED_ANALYSIS_METHOD, ValueImpl.BoolImpl.FALSE).isTrue()
               && !methodInfo.isConstructor() && !methodInfo.isAbstract()
               && methodInfo.methodBody() != null && !methodInfo.methodBody().isEmpty()
               && !mentions(methodInfo.methodBody(), pi);
    }

    private static boolean mentions(Element element, ParameterInfo pi) {
        boolean[] found = new boolean[1];
        element.visit(e -> {
            if (found[0]) return false;
            if (e.variableStreamDescend().anyMatch(pi::equals)
                // the walk does not enter these
                || e instanceof ConstructorCall cc && cc.anonymousClass() != null && mentions(cc.anonymousClass(), pi)
                || e instanceof LocalTypeDeclaration ltd && mentions(ltd.typeInfo(), pi)) {
                found[0] = true;
            }
            return !found[0];
        });
        return found[0];
    }

    private static boolean mentions(TypeInfo typeInfo, ParameterInfo pi) {
        return typeInfo.recursiveSubTypeStream().anyMatch(t ->
                t.fields().stream().map(FieldInfo::initializer).anyMatch(i -> i != null && mentions(i, pi))
                || t.constructorAndMethodStream().anyMatch(m -> m.methodBody() != null && mentions(m.methodBody(), pi)));
    }

    /**
     * CodeLaser/maddi-mod#354: the fields that the body of this method reads, its own, static ones and those of other objects. In
     * an abandoned method any of them may be modified through a local variable, 'Container c = p.local; c.removeFirst()', and
     * nothing says so. A call or a reference of a getter reads its field, a record pattern those of the record. A field that is only
     * assigned is not read; one with '+=' or '++' is. Nor is one that is only compared ('p.f == x'), or only asked for a number, a boolean
     * or a string ('p.f.size()', 'p.f.i'): no object of it reaches a variable. Lambdas, anonymous and local classes included, constructors as well.
     * Whether the type of the field can be modified is for the caller to decide. Not seen: a method that returns a field and
     * is no getter.
     */
    public static Set<FieldInfo> fieldsRead(MethodInfo methodInfo) {
        Set<FieldInfo> fields = new LinkedHashSet<>();
        if (methodInfo.methodBody() != null) fieldsRead(methodInfo.methodBody(), fields);
        return fields;
    }

    private static void fieldsRead(Element element, Set<FieldInfo> fields) {
        element.visit(e -> {
            switch (e) {
                case Assignment a -> {
                    fieldsRead(a.value(), fields);
                    if (a.assignmentOperator() == null && a.prefixPrimitiveOperator() == null
                        && a.variableTarget() instanceof FieldReference target) {
                        fieldsRead(target.scope(), fields);
                    } else {
                        // 'p.array[0] = x', 'p.f.i++': what p.array and p.f hold changes
                        addAll(a.variableTarget(), fields);
                        fieldsInside(a.variableTarget(), fields);
                    }
                    return false;
                }
                case VariableExpression ve -> {
                    if (carriesNoObject(ve.parameterizedType())) {
                        // 'p.f.i', 'p.array[i]' of int: a value is all that leaves p.f
                        fieldsInside(ve.variable(), fields);
                        return false;
                    }
                    addAll(ve.variable(), fields);
                }
                case MethodCall mc -> {
                    addGetter(mc.methodInfo(), fields);
                    // 'p.f.size()': whether the call itself modifies p.f, is seen without the links
                    if (mc.object() instanceof VariableExpression ve && carriesNoObject(mc.concreteReturnType())
                        && mc.parameterExpressions().stream().allMatch(x -> carriesNoObject(x.parameterizedType()))) {
                        fieldsInside(ve.variable(), fields);
                        mc.parameterExpressions().forEach(x -> fieldsRead(x, fields));
                        return false;
                    }
                }
                case MethodReference mr -> addGetter(mr.methodInfo(), fields);
                case BinaryOperator bo when "==".equals(bo.operator().name()) || "!=".equals(bo.operator().name()) -> {
                    withoutObject(bo.lhs(), fields);
                    withoutObject(bo.rhs(), fields);
                    return false;
                }
                case ArrayLength al -> {
                    withoutObject(al.scope(), fields);
                    return false;
                }
                case RecordPattern rp when rp.recordType() != null && rp.recordType().typeInfo() != null ->
                        fields.addAll(rp.recordType().typeInfo().fields().stream().filter(f -> !f.isStatic()).toList());
                // the walk does not enter these
                case ConstructorCall cc when cc.anonymousClass() != null -> fieldsRead(cc.anonymousClass(), fields);
                case LocalTypeDeclaration ltd -> fieldsRead(ltd.typeInfo(), fields);
                default -> {
                }
            }
            return true;
        });
    }

    // the variable itself is not offered by the walk; with 'p.next.f' both fields
    private static void addAll(Variable variable, Set<FieldInfo> fields) {
        variable.variableStreamDescend().forEach(v -> {
            if (v instanceof FieldReference fr) fields.add(fr.fieldInfo());
        });
    }

    // an operand of '==', the array of 'p.array.length'
    private static void withoutObject(Expression operand, Set<FieldInfo> fields) {
        if (operand instanceof VariableExpression ve) fieldsInside(ve.variable(), fields);
        else fieldsRead(operand, fields);
    }

    // not the fields on the path of this variable, but what its indices and its scope read: 'k' in 'p.array[k]', 'p.id(q.f).g'
    private static void fieldsInside(Variable variable, Set<FieldInfo> fields) {
        Expression scope;
        if (variable instanceof FieldReference fr) {
            scope = fr.scope();
        } else if (variable instanceof DependentVariable dv) {
            fieldsRead(dv.indexExpression(), fields);
            scope = dv.arrayExpression();
        } else {
            return;
        }
        if (scope instanceof VariableExpression ve) fieldsInside(ve.variable(), fields);
        else if (scope != null) fieldsRead(scope, fields);
    }

    private static boolean carriesNoObject(ParameterizedType type) {
        return type.arrays() == 0 && (type.isVoid() || type.isPrimitiveStringClass());
    }

    private static void fieldsRead(TypeInfo typeInfo, Set<FieldInfo> fields) {
        typeInfo.recursiveSubTypeStream().forEach(t -> {
            t.fields().stream().map(FieldInfo::initializer).filter(Objects::nonNull).forEach(i -> fieldsRead(i, fields));
            t.constructorAndMethodStream().filter(m -> m.methodBody() != null)
                    .forEach(m -> fieldsRead(m.methodBody(), fields));
        });
    }

    private static void addGetter(MethodInfo methodInfo, Set<FieldInfo> fields) {
        Value.FieldValue getSet = methodInfo == null ? null : methodInfo.getSetField();
        if (getSet != null && getSet.field() != null && !getSet.setter()) fields.add(getSet.field());
    }
}
