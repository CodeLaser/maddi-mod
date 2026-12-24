package io.codelaser.maddi.modification.link.impl;

import java.util.HashMap;
import java.util.Map;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.statement.Block;
import io.codelaser.maddi.cst.api.statement.Statement;

/**
 * The statements of a method's body by index, not those of the lambdas and switch expressions in it. Block.findStatementByIndex
 * takes block 0 for the primary block, which a switch with arrows does not have: a NullPointerException for every statement in one.
 */
class StatementLookup {
    private final MethodInfo methodInfo;
    private Map<String, Statement> byIndex;

    StatementLookup(MethodInfo methodInfo) {
        this.methodInfo = methodInfo;
    }

    /** null when there is none */
    Statement get(String index) {
        if (byIndex == null) {
            byIndex = new HashMap<>();
            if (methodInfo != null && methodInfo.methodBody() != null) add(methodInfo.methodBody());
        }
        return byIndex.get(index);
    }

    private void add(Block block) {
        for (Statement statement : block.statements()) {
            if (statement.source() != null) byIndex.put(statement.source().index(), statement);
            statement.subBlockStream().forEach(this::add);
        }
    }
}
