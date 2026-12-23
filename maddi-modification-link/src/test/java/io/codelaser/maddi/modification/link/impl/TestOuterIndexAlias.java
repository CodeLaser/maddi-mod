package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.impl.idgraph.IdSharedVariables;
import io.codelaser.maddi.modification.link.impl.linkgraph.LinkGraph;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/** CodeLaser/maddi-mod#299: a store below an element, 'ms[u].next = x', where the index has a second name or is a local. */
public class TestOuterIndexAlias extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            class X {
                static class M { int i; M next; }
                static void field(M[] ms, M x, int key) { int u = key; ms[u].next = x; }
                static void fieldKey(M[] ms, M x, int key) { ms[key].next = x; }
                static void fieldLoop(M[] ms, M x, int k) { while (k < 9) { ms[k].next = x; k++; } }
                static void constant(M[] ms, int key) { int u = key; ms[u].next.i = 3; }
                static void deep(M[][] t, M x, int key, int v) { int u = key; t[u][v] = x; }
                static M[][] param(M x, int n, int u, int v) { M[][] t = new M[n][n]; t[u][v] = x; u++; return t; }
            }
            """;

    @DisplayName("what is stored below an element is linked to the array")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        boolean faces = IdSharedVariables.OUTER_INDEX_FACES;
        boolean lift = LinkGraph.LIFT_ASSIGNED;
        IdSharedVariables.OUTER_INDEX_FACES = true;
        LinkGraph.LIFT_ASSIGNED = true;
        try {
            new LinkComputerImpl(javaInspector).doPrimaryType(X);
        } finally {
            IdSharedVariables.OUTER_INDEX_FACES = faces;
            LinkGraph.LIFT_ASSIGNED = lift;
        }
        assertEquals("""
                field [0:ms*≥1:x, 1:x≤0:ms*, -] --> -
                fieldKey [0:ms*[2:key]*.next←1:x, 1:x→0:ms*[2:key]*.next, -] --> -
                fieldLoop [0:ms*≥1:x, 1:x≤0:ms*, -] --> -
                constant [0:ms*[1:key].next.i←$_ce0, -] --> -
                deep [0:t*∋∋1:x,0:t*[2:key]∋1:x,0:t*[2:key][3:v]∈0:t*[2:key],0:t*[2:key][3:v]∈∈0:t*,0:t*∩0:t*[2:key], 1:x∈∈0:t*,1:x∈0:t*[2:key], -, -] --> -
                param [-, -, -, -] --> param∋∋0:x,param[2:u]∋0:x,param[2:u][3:v]∈param[2:u]\
                """, X.methods().stream().map(m -> m.name() + " " + m.analysis()
                        .getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS, MethodLinkedVariablesImpl.class))
                .collect(Collectors.joining("\n")));
    }
}
