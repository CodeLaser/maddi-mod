/*
 * maddi: a modification analyzer for duplication detection and immutability.
 * Copyright 2020-2026, CodeLaser BV, https://github.com/CodeLaser/maddi
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.codelaser.maddi.modification.analyzer.integration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BiConsumer;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.callgraph.ComputeCallGraph;
import io.codelaser.maddi.cst.api.analysis.Property;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.DependencyGraph;
import io.codelaser.maddi.modification.analyzer.IteratingAnalyzer;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * CodeLaser/maddi-mod#338: the analyzer reads its dependency graph through {@link DependencyGraph} only. A graph that
 * is a plain list of edges and waves gives the same analysis as the graph of ComputeCallGraph it was copied from.
 */
public class TestDependencyGraph extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            class X {
                interface Sink { void put(String s); }
                static class ListSink implements Sink {
                    private final List<String> list = new ArrayList<>();
                    @Override public void put(String s) { list.add(s); }
                    int size() { return list.size(); }
                }
                static int even(Sink sink, int n) { return n == 0 ? 0 : odd(sink, n - 1); }
                static int odd(Sink sink, int n) { sink.put("odd"); return n == 0 ? 1 : even(sink, n - 1); }
                static int start(ListSink sink) { return even(sink, 3) + sink.size(); }
            }
            """;

    private static final java.util.function.Predicate<Property> CROSS_TYPE_DERIVED =
            p -> p.analysisTier() == Property.AnalysisTier.CROSS_TYPE_DERIVED;

    private record Edge(Info from, Info to) {
    }

    private record StoredGraph(List<Edge> edges, List<List<List<Info>>> waves) implements DependencyGraph {
        static StoredGraph copyOf(DependencyGraph graph) {
            List<Edge> edges = new ArrayList<>();
            graph.forEachEdge((from, to) -> edges.add(new Edge(from, to)));
            return new StoredGraph(List.copyOf(edges), graph.waves());
        }

        @Override
        public void forEachEdge(BiConsumer<Info, Info> fromTo) {
            edges.forEach(e -> fromTo.accept(e.from, e.to));
        }
    }

    private IteratingAnalyzer newAnalyzer() {
        return new IteratingAnalyzerImpl(javaInspector,
                new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10).build());
    }

    private static Map<String, String> verdicts(List<Info> analysisOrder) {
        Map<String, String> verdicts = new TreeMap<>();
        for (Info info : analysisOrder) {
            info.analysis().propertyValueStream().filter(pv -> CROSS_TYPE_DERIVED.test(pv.property()))
                    .forEach(pv -> verdicts.put(info.fullyQualifiedName() + " " + pv.property().key(),
                            String.valueOf(pv.value())));
        }
        return verdicts;
    }

    @DisplayName("a stored list of edges gives the verdicts of the graph it was copied from")
    @Test
    public void storedGraph() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> analysisOrder = prepWork(X);
        var g = new ComputeCallGraph(runtime, X).go().graph();
        StoredGraph stored = StoredGraph.copyOf(DependencyGraph.of(g));
        assertFalse(stored.edges.isEmpty());
        assertEquals(Set.copyOf(analysisOrder), Set.copyOf(stored.waves.stream().flatMap(List::stream)
                .flatMap(List::stream).toList()), "the waves hold the elements of the analysis order");

        newAnalyzer().analyze(analysisOrder, g);
        Map<String, String> expected = verdicts(analysisOrder);
        assertFalse(expected.isEmpty());

        analysisOrder.forEach(i -> i.analysis().removeIf(CROSS_TYPE_DERIVED));
        newAnalyzer().analyze(analysisOrder, stored, null, null);
        assertEquals(expected, verdicts(analysisOrder));
    }

    @DisplayName("a seeded analysis follows the edges of the graph it is given")
    @Test
    public void seeded() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> analysisOrder = prepWork(X);
        var g = new ComputeCallGraph(runtime, X).go().graph();
        StoredGraph stored = StoredGraph.copyOf(DependencyGraph.of(g));
        Info seed = analysisOrder.getFirst();

        List<Info> withG = new ArrayList<>();
        newAnalyzer().analyze(analysisOrder, g);
        analysisOrder.forEach(i -> i.analysis().removeIf(CROSS_TYPE_DERIVED));
        newAnalyzer().analyze(analysisOrder, g, Set.of(seed), withG::add);
        assertTrue(withG.size() > 1, "something propagates");

        List<Info> withStored = new ArrayList<>();
        newAnalyzer().analyze(analysisOrder, g);
        analysisOrder.forEach(i -> i.analysis().removeIf(CROSS_TYPE_DERIVED));
        newAnalyzer().analyze(analysisOrder, stored, Set.of(seed), withStored::add);
        assertEquals(withG, withStored);
    }
}
