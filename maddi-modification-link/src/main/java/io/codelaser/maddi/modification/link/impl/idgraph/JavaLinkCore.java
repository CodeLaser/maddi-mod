package io.codelaser.maddi.modification.link.impl.idgraph;

import io.codelaser.maddi.modification.link.impl.core.CoreGraph;
import io.codelaser.maddi.modification.link.impl.core.CoreTable;
import io.codelaser.maddi.modification.link.impl.core.LinkCore;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTable;

/** The Java core, the default {@link LinkCore}: {@link VertexTable}, and {@link IdLinkGraph} on it. */
public final class JavaLinkCore implements LinkCore {

    @Override
    public String name() {
        return "java";
    }

    @Override
    public boolean isJava() {
        return true;
    }

    @Override
    public CoreTable newTable() {
        return new VertexTable();
    }

    @Override
    public CoreGraph newGraph(CoreTable table, boolean objectGraphLinks, boolean nullTerminal, boolean altSourcesOff) {
        if (!(table instanceof VertexTable vertexTable)) {
            throw new IllegalArgumentException("the Java link core works on its own table, not on "
                                               + table.getClass().getName());
        }
        return new JavaCoreGraph(IdLinkGraph.create(vertexTable, objectGraphLinks, nullTerminal, altSourcesOff),
                vertexTable);
    }
}
