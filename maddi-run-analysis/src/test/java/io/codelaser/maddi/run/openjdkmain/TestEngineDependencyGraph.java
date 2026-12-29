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
package io.codelaser.maddi.run.openjdkmain;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.codelaser.maddi.analysis.api.ModificationOptions;
import io.codelaser.maddi.analysis.api.ModificationRequest;
import io.codelaser.maddi.callgraph.ComputeAnalysisOrder;
import io.codelaser.maddi.callgraph.ComputeCallGraph;
import io.codelaser.maddi.callgraph.DependencyGraph;
import io.codelaser.maddi.cst.api.element.SourceSet;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.graph.G;
import io.codelaser.maddi.inspection.api.integration.JavaInspector;
import io.codelaser.maddi.inspection.api.parser.ParseResult;
import io.codelaser.maddi.inspection.openjdk.JavaInspectorImpl;
import io.codelaser.maddi.inspection.resource.InputConfigurationImpl;
import io.codelaser.maddi.inspection.resource.SourceSetImpl;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.io.AnalysisFingerprint;
import io.codelaser.maddi.run.analysis.AnalysisEngineImpl;

/**
 * CodeLaser/maddi-mod#344: the engine takes any {@link DependencyGraph}. A request with a plain list of edges and waves
 * gives the analysis of the call graph it was copied from.
 */
public class TestEngineDependencyGraph {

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

    private static final ModificationOptions OPTIONS = new ModificationOptions(20, true, true, true, false, false, false, false);

    @TempDir
    Path root;

    private record Edge(Info from, Info to) {
    }

    private record StoredGraph(List<Edge> edges, List<List<List<Info>>> waves,
                               AtomicInteger reads) implements DependencyGraph {
        static StoredGraph copyOf(G<Info> callGraph) {
            DependencyGraph graph = DependencyGraph.of(callGraph);
            List<Edge> edges = new ArrayList<>();
            graph.forEachEdge((from, to) -> edges.add(new Edge(from, to)));
            return new StoredGraph(List.copyOf(edges), graph.waves(), new AtomicInteger());
        }

        @Override
        public void forEachEdge(BiConsumer<Info, Info> fromTo) {
            reads.incrementAndGet();
            edges.forEach(e -> fromTo.accept(e.from, e.to));
        }
    }

    private enum Graph {CALL_GRAPH, STORED, BOTH}

    /** Parse, prepare and analyze from scratch; the verdicts, by element and property. */
    private Map<String, String> verdicts(Graph which) throws IOException {
        Path src = Files.createDirectories(root.resolve("src"));
        Files.writeString(Files.createDirectories(src.resolve("a/b")).resolve("X.java"), INPUT);
        SourceSet main = new SourceSetImpl.Builder().setName("main").setSourceDirectories(List.of(src))
                .setUri(src.toUri()).build();
        JavaInspector javaInspector = new JavaInspectorImpl();
        javaInspector.initialize(new InputConfigurationImpl.Builder().addSourceSets(main)
                .addClassPath(InputConfigurationImpl.DEFAULT_MODULES).build());
        ParseResult pr = javaInspector.parse(new JavaInspector.ParseOptions.Builder().build()).parseResult();
        ComputeCallGraph ccg = new PrepAnalyzer(javaInspector.runtime()).doPrimaryTypesReturnComputeCallGraph(
                Set.copyOf(pr.primaryTypes()), pr.sourceSetToModuleInfoMap().values(), t -> false, false);
        List<Info> order = new ComputeAnalysisOrder().go(ccg.graph(), false);

        ModificationRequest onCallGraph = new ModificationRequest(javaInspector, order,
                which == Graph.STORED ? null : ccg.graph(), pr.primaryTypes(), OPTIONS, null);
        StoredGraph stored = StoredGraph.copyOf(ccg.graph());
        assertFalse(stored.edges.isEmpty());
        new AnalysisEngineImpl().modification(which == Graph.CALL_GRAPH ? onCallGraph
                : onCallGraph.withDependencyGraph(stored));
        assertEquals(which != Graph.CALL_GRAPH, stored.reads.get() > 0, "is the stored graph the one that is read?");

        Map<String, String> verdicts = new TreeMap<>();
        for (Info info : order) {
            info.analysis().propertyValueStream()
                    .filter(pv -> AnalysisFingerprint.CROSS_TYPE_DERIVED_ONLY.test(pv.property()))
                    .forEach(pv -> verdicts.put(info.fullyQualifiedName() + " " + pv.property().key(),
                            String.valueOf(pv.value())));
        }
        return verdicts;
    }

    @DisplayName("a stored list of edges gives the verdicts of the call graph it was copied from")
    @Test
    public void storedGraph() throws IOException {
        Map<String, String> expected = verdicts(Graph.CALL_GRAPH);
        assertFalse(expected.isEmpty());
        assertEquals(expected, verdicts(Graph.STORED));
        assertEquals(expected, verdicts(Graph.BOTH));
    }
}
