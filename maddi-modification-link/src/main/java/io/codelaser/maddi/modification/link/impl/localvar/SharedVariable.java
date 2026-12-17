package io.codelaser.maddi.modification.link.impl.localvar;

import io.codelaser.maddi.cst.api.expression.Expression;
import io.codelaser.maddi.cst.api.info.InfoMapView;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.cst.impl.variable.LocalVariableImpl;
import io.codelaser.maddi.modification.link.impl.LinkVariable;

/**
 * The representative of a group of shared variables, as a variable: only a name and a type. The group itself, its members
 * and recorded assignments, belongs to the method's link graph ({@code IdSharedVariable}, {@code Graph.groupMembers}).
 */
public class SharedVariable extends LocalVariableImpl implements LinkVariable {
    public static final String PREFIX = "$__sv_";

    public SharedVariable(String name, ParameterizedType parameterizedType, Runtime runtime) {
        super(name, parameterizedType, runtime.newEmptyExpression());
    }

    private SharedVariable(String name, ParameterizedType parameterizedType, Expression assignmentExpression) {
        super(name, parameterizedType, assignmentExpression);
    }

    // a shared variable stays one on a rewired type, see MarkerVariable.rewire
    @Override
    public Variable rewire(InfoMapView infoMap) {
        SharedVariable done = infoMap.rewiredIfPresent(this);
        if (done != null) return done;
        SharedVariable copy = new SharedVariable(simpleName(), parameterizedType().rewire(infoMap),
                assignmentExpression() == null ? null : assignmentExpression().rewire(infoMap));
        infoMap.registerRewired(this, copy);
        return copy;
    }

    @Override
    public boolean acceptForLinkedVariables() {
        // a shared-variable rep is a synthetic group representative ($__sv_); it must never surface directly in
        // the output — its real members are expanded (iterateOverShared) and filtered individually. If a rep
        // reaches this filter unexpanded, drop it rather than emit the synthetic name (mirrors IntermediateVariable).
        return false;
    }
}
