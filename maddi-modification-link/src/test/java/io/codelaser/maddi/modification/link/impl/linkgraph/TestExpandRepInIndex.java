package io.codelaser.maddi.modification.link.impl.linkgraph;

import io.codelaser.maddi.modification.link.impl.core.GraphLog;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.variable.DependentVariable;
import io.codelaser.maddi.cst.api.variable.LocalVariable;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.impl.graph.IncrementalFixpointEngine;
import io.codelaser.maddi.modification.link.impl.idgraph.IdGraph;
import io.codelaser.maddi.modification.link.impl.localvar.SharedVariable;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTable;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTableBuilder;
import io.codelaser.maddi.modification.prepwork.variable.LinkNature;

/**
 * A group representative in the INDEX of an array access ('this.names[$__sv_i]') is expanded to the members, as one in
 * the array base is. It reached the stored links of 19 hibernate-core fields, where the writer refused it.
 */
public class TestExpandRepInIndex extends CommonTest {

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", """
                package a.b;
                class X { String[] names; }
                """);
        FieldInfo names = X.getFieldByName("names", true);
        Variable namesRef = runtime.newFieldReference(names);
        LocalVariable i = runtime.newLocalVariable("i", runtime.intParameterizedType());
        LocalVariable k = runtime.newLocalVariable("k", runtime.intParameterizedType());
        SharedVariable rep = new SharedVariable(SharedVariable.PREFIX + "i", runtime.intParameterizedType(), runtime);
        ids = new VertexTableBuilder(new VertexTable());
        graph = new IdGraph(((VertexTable) GraphLog.inner(ids.table())), new IncrementalFixpointEngine<>(LinkNature::combine, LinkNature::best,
                LinkNature::valid, LinkNature::score, LinkNature::reverse, ((VertexTable) GraphLog.inner(ids.table()))::printed, ((VertexTable) GraphLog.inner(ids.table()))::compare,
                _ -> true, (_, _) -> true), false);
        members = Map.of(ids.id(rep), List.of(ids.id(i), ids.id(k)));
        DependentVariable dv = runtime.newDependentVariable(runtime.newVariableExpression(namesRef),
                runtime.newVariableExpression(rep), runtime.stringParameterizedType());
        List<String> expanded = expand(ids.id(dv)).map(v -> ids.materialize(v, runtime).toString()).toList();
        assertEquals(List.of("this.names[i]", "this.names[k]"), expanded);

        // deeper in the index: 'names[$__sv_i[0]]'-like, the rep as the base of the index's own access
        DependentVariable inner = runtime.newDependentVariable(runtime.newVariableExpression(rep),
                runtime.newVariableExpression(k), runtime.intParameterizedType());
        DependentVariable outer = runtime.newDependentVariable(runtime.newVariableExpression(namesRef),
                runtime.newVariableExpression(inner), runtime.stringParameterizedType());
        List<String> deep = expand(ids.id(outer)).map(v -> ids.materialize(v, runtime).toString()).toList();
        assertEquals(List.of("this.names[i[k]]", "this.names[k[k]]"), deep);

        // no rep anywhere: itself
        DependentVariable plain = runtime.newDependentVariable(runtime.newVariableExpression(namesRef),
                runtime.newVariableExpression(i), runtime.stringParameterizedType());
        assertEquals(List.of(ids.id(plain)), expand(ids.id(plain)).toList());
    }

    private IdGraph graph;
    private VertexTableBuilder ids;
    private Map<Integer, List<Integer>> members;

    // as IdGraph.expandRepToMembers, without groups: a rep to its members, an element through expandDependent
    private Stream<Integer> expand(int v) {
        if (members.containsKey(v)) return members.get(v).stream();
        return v < 0 || ((VertexTable) GraphLog.inner(ids.table())).kind(v) != VertexTable.Kind.ELEMENT ? Stream.of(v) : graph.expandDependent(v, this::expand);
    }
}
