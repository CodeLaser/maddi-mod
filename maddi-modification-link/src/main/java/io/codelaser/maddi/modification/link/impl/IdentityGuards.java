package io.codelaser.maddi.modification.link.impl;

import java.util.Iterator;
import java.util.List;

import io.codelaser.maddi.cst.api.expression.Expression;
import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.modification.prepwork.variable.Stage;
import io.codelaser.maddi.modification.prepwork.variable.VariableData;


import java.util.ArrayList;
import java.util.List;

import io.codelaser.maddi.cst.api.expression.And;
import io.codelaser.maddi.cst.api.expression.BinaryOperator;
import io.codelaser.maddi.cst.api.expression.Expression;
import io.codelaser.maddi.cst.api.expression.VariableExpression;
import io.codelaser.maddi.cst.api.statement.Block;
import io.codelaser.maddi.cst.api.statement.IfElseStatement;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.modification.prepwork.Util;

/**
 * #232: inside {@code if (x == l) { .. }} (and the else of {@code x != l}) the two variables hold the same object,
 * which no link says: {@code for (L x : ls) if (x == l) x.detach()} modifies {@code l}. A modification of one side in
 * such a block is one of the other side. Only modifications: links stay as they are. Used by the link computer and
 * mirrored by the reachability pass. Gate NOIDENTITYGUARD.
 */
public final class IdentityGuards {
    public static final boolean DISABLED = Gate.isSet("NOIDENTITYGUARD");

    public record Guard(Variable a, Variable b) {
        /** the other side when {@code v}, or the object {@code v} is a field of, is one side; else null */
        public Variable partnerOf(Variable v) {
            Variable primary = Util.primary(v);
            if (a.equals(primary)) return b;
            if (b.equals(primary)) return a;
            return null;
        }
    }

    private IdentityGuards() {
    }

    /** the guards that hold throughout {@code block}, a sub-block of {@code ie} */
    public static List<Guard> of(IfElseStatement ie, Block block) {
        if (DISABLED) return List.of();
        Expression condition = ie.expression();
        List<Guard> guards = new ArrayList<>();
        if (block == ie.block()) {
            pairs(condition, guards);
        } else if (block == ie.elseBlock() && condition instanceof BinaryOperator bo
                   && objectOperator(bo, "!=")) {
            Guard guard = pair(bo);
            if (guard != null) guards.add(guard);
        }
        return guards;
    }

    private static void pairs(Expression condition, List<Guard> guards) {
        if (condition instanceof And and) {
            and.expressions().forEach(e -> pairs(e, guards));
        } else if (condition instanceof BinaryOperator bo) {
            if ("&&".equals(bo.operator().name())) {
                pairs(bo.lhs(), guards);
                pairs(bo.rhs(), guards);
            } else if (objectOperator(bo, "==")) {
                Guard guard = pair(bo);
                if (guard != null) guards.add(guard);
            }
        }
    }

    // reference (in)equality: the operator on Object, not one of the primitive ones
    private static boolean objectOperator(BinaryOperator bo, String name) {
        return name.equals(bo.operator().name()) && bo.operator().typeInfo().isJavaLangObject();
    }

    private static Guard pair(BinaryOperator bo) {
        if (bo.lhs() instanceof VariableExpression l && bo.rhs() instanceof VariableExpression r
            && !l.parameterizedType().isPrimitiveExcludingVoid() && !r.parameterizedType().isPrimitiveExcludingVoid()
            && !l.variable().equals(r.variable())) {
            return new Guard(l.variable(), r.variable());
        }
        return null;
    }
}
