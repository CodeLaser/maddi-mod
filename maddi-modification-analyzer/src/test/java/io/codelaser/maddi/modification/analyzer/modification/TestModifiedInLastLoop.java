package io.codelaser.maddi.modification.analyzer.modification;

import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * fernflower's NestedMemberAccess.computeMethodTypes(node): the last loop builds the graph of each method of 'node'.
 * With a first version of CodeLaser/maddi-mod#292 the parameter's links no longer took part in the pruning of the
 * other variables' in the sub-blocks of the last statement: 'method' lost its link to 'node.parent' for an overlap
 * with 'node.nested', and 'node' read as unmodified. In the mode production runs in, with the reachability pass.
 */
public class TestModifiedInLastLoop extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            class X {
                static class VBS<E, K> extends ArrayList<E> { private HashMap<K, Integer> map = new HashMap<>(); private ArrayList<K> lstKeys = new ArrayList<>(); void addWithKey(E e, K k) { map.put(k, super.size()); super.add(e); lstKeys.add(k); } }
                static class Root { Root parent; List<Root> stats = new ArrayList<>(); int n; }
                static class DN { List<Integer> exprents = new ArrayList<>(); Root statement; }
                static class Graph { VBS<DN, String> nodes = new VBS<>(); DN first; }
                static class Helper { private Root root; private final Map<Integer, String[]> m = new HashMap<>(); Graph build(Root r) { this.root = r; Graph g = new Graph(); DN d = new DN(); d.statement = r; g.first = d; g.nodes.addWithKey(d, "x"); r.n++; return g; } }
                static class MW { final Root root; Graph graph; final String ms; MW(Root r, String s) { root = r; ms = s; } Graph build() { if (graph == null && root != null) { graph = new Helper().build(root); } return graph; } }
                static class CW { private final VBS<MW, String> methods = new VBS<>(); VBS<MW, String> getMethods() { return methods; } }
                static class Node { int type; Node parent; final List<Node> nested = new ArrayList<>(); private CW wrapper; CW getWrapper() { Node n = this; while (n.type == 8) n = n.parent; return n.wrapper; } String name; }
                private final Map<MW, Integer> types = new HashMap<>();
                private void one(Node node, MW method) { int type = 0; if (method.root != null) { Graph g = method.build(); if (g.nodes.size() == 2) { if (g.first.exprents.size() == 1) { Integer e = g.first.exprents.get(0); if (e == 3 && node.name.equals("x")) type = 1; } } } if (type != 0) { types.put(method, type); } else { types.remove(method); } }
                void full(Node node) { if (node.type == 1) return; for (Node nd : node.nested) { full(nd); } for (MW method : node.getWrapper().getMethods()) { one(node, method); } }
            }
            """;

    @DisplayName("a parameter modified through an element, in the method's last loop")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> analysisOrder = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                .setModificationViaReachability(true).setTrackObjectCreations(true).build()).analyze(analysisOrder);
        assertFalse(X.findUniqueMethod("full", 1).parameters().getFirst().isUnmodified());
    }
}
