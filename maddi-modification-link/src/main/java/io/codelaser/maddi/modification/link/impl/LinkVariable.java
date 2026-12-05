package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.expression.Assignment;
import io.codelaser.maddi.cst.api.variable.DependentVariable;
import io.codelaser.maddi.cst.api.variable.LocalVariable;
import io.codelaser.maddi.cst.api.variable.Variable;

public interface LinkVariable {

    boolean acceptForLinkedVariables();

    static boolean acceptForLinkedVariables(Variable variable) {
        return variable.variableStreamDescend()
                .allMatch(v -> (!(v instanceof LocalVariable lv) ||
                                lv instanceof LinkVariable linkVariable && linkVariable.acceptForLinkedVariables())
                               && !(!NO_SIDE_EFFECT_INDEX && v instanceof DependentVariable dv && sideEffectIndex(dv)));
    }

    /*
     An element at an index with a side effect ('children[count++]') is never named again: the next evaluation of the
     index is another element. Spelled out, it carried its index expression into every caller, nested one level deeper
     per call through a back-link ('c0.children[c0.count++].children[c0.children[c0.count++].count++]'), and link work
     grew polynomially in the number of calls (CodeLaser/maddi-mod#188). It is treated as an element at a local index:
     kept in the method, lifted to an element of the array ('∈ this.children') in a summary. Gate NOSIDEEFFECTINDEX.
     */
    boolean NO_SIDE_EFFECT_INDEX = System.getenv("NOSIDEEFFECTINDEX") != null;

    private static boolean sideEffectIndex(DependentVariable dv) {
        if (dv.indexExpression() == null) return false;
        boolean[] found = {false};
        dv.indexExpression().visit(e -> {
            if (e instanceof Assignment) found[0] = true;
            return !found[0];
        });
        return found[0];
    }
}
