package io.codelaser.maddi.modification.link.impl;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import io.codelaser.maddi.cst.api.expression.Assignment;
import io.codelaser.maddi.cst.api.expression.Expression;
import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.expression.VariableExpression;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.statement.ExpressionAsStatement;
import io.codelaser.maddi.cst.api.statement.ReturnStatement;
import io.codelaser.maddi.cst.api.statement.Statement;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.modification.prepwork.Util;

/*
 #224, gate NOCLEARBYCALL. 'b = box.copy(); b.set(new ArrayList<>())', with 'void set(List<String> x) { l = x; }': the
 call replaces b.l as 'b.l = new ArrayList<>()' does, and its old links ('b.l ← this.box.l', which made this.box and b
 share) must go the same way (LinkGraph.clear). Only when the replacement is certain:
 - the statement is the call itself, 'b.set(x);': within an expression the call may not be evaluated ('c && b.set(x)');
 - no override can run instead: a final or private method, or a final type;
 - a top-level statement of its body assigns the field of 'this', and no return comes before it, at any depth (a
   return in a lambda counts too: conservative). An exception before it is read as for 'b.l = f()' when f throws;
 - no argument mentions b, whose old field the callee may read ('b.set(b.l)').
 */
public final class DefinitelyAssigned {
    public static final boolean NO_CLEAR_BY_CALL = Gate.isSet("NOCLEARBYCALL");

    private DefinitelyAssigned() {
    }

    /** the fields of the receiver this statement certainly reassigns, spelled in the caller's terms; empty otherwise */
    public static Set<Variable> clearedBy(Runtime runtime, Statement statement) {
        if (NO_CLEAR_BY_CALL || !(statement instanceof ExpressionAsStatement eas)
            || !(eas.expression() instanceof MethodCall mc)
            || !(mc.object() instanceof VariableExpression ve)) {
            return Set.of();
        }
        Variable receiver = ve.variable();
        for (Expression argument : mc.parameterExpressions()) {
            if (argument.variableStreamDescend().anyMatch(v -> Util.scopeVariables(v).contains(receiver)
                                                               || v.equals(receiver))) {
                return Set.of();
            }
        }
        Set<FieldInfo> fields = ownFields(mc.methodInfo());
        if (fields.isEmpty()) return Set.of();
        Set<Variable> set = new HashSet<>();
        for (FieldInfo f : fields) {
            set.add(runtime.newFieldReference(f, runtime.newVariableExpression(receiver), f.type()));
        }
        return set;
    }

    static Set<FieldInfo> ownFields(MethodInfo m) {
        if (m.isAbstract() || m.isStatic() || m.isConstructor() || m.methodBody() == null
            || !(m.isFinal() || m.access().isPrivate() || m.typeInfo().isFinal())) {
            return Set.of();
        }
        Set<FieldInfo> set = new HashSet<>();
        List<Statement> statements = m.methodBody().statements();
        for (Statement s : statements) {
            if (s instanceof ExpressionAsStatement eas && eas.expression() instanceof Assignment a
                && a.variableTarget() instanceof FieldReference fr && fr.scopeIsThis()
                && fr.fieldInfo().owner() == m.typeInfo()) {
                set.add(fr.fieldInfo());
            }
            boolean[] returns = new boolean[1];
            s.visit(e -> {
                if (e instanceof ReturnStatement) returns[0] = true;
                return !returns[0];
            });
            if (returns[0]) break;
        }
        return set;
    }
}
