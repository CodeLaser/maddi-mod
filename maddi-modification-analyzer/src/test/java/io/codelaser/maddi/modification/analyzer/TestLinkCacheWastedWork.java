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
package io.codelaser.maddi.modification.analyzer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.analyzer.impl.LinkCacheStatistics;

/**
 * Two causes of recomputed link summaries that came out unchanged, found on Guava on 2026-12-18 (86% of the link CPU
 * time went to such computations). Each assertion fails with its opt-out gate set; the numbers in the comments are
 * those of this input.
 */
public class TestLinkCacheWastedWork extends CommonTest {

    @Language("java")
    private static final String SRC = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;

            public class Q {
                // a cycle of types with final fields: their immutability is decided late, at cycle breaking
                static class Node { final String name; final Edge first; final List<Edge> out = new ArrayList<>();
                    Node(String name, Edge first) { this.name = name; this.first = first; }
                    Edge first() { return first; } void add(Edge e) { out.add(e); } }
                static class Edge { final Node from; final Node to; final int weight;
                    Edge(Node from, Node to, int weight) { this.from = from; this.to = to; this.weight = weight; }
                    Node to() { return to; } int weight() { return weight; } }
                static class Graph { final List<Node> nodes = new ArrayList<>();
                    void add(Node n) { nodes.add(n); } Node get(int i) { return nodes.get(i); } }
                static int total(Node n) { int t = 0; Edge e = n.first(); while (e != null) { t += e.weight(); e = e.to().first(); } return t; }
                static Node next(Edge e) { return e.to(); }
                static void link(Graph g, Node a, Node b) { Edge e = new Edge(a, b, 1); a.add(e); g.add(b); }
                static Edge pick(List<Edge> edges, int i) { return edges.isEmpty() ? null : edges.get(i % edges.size()); }
                static String names(Graph g) { StringBuilder sb = new StringBuilder(); for (Node n : g.nodes) sb.append(n.name); return sb.toString(); }
            }
            """;

    private LinkCacheStatistics analyze() throws IOException {
        AnalyzerBundle bundle = buildAnalyzerBundle();
        TypeInfo typeInfo = bundle.javaInspector().parse("a.b.Q", SRC);
        List<Info> analysisOrder = bundle.prepAnalyzer().doPrimaryType(typeInfo);
        IteratingAnalyzerImpl analyzer = new IteratingAnalyzerImpl(bundle.javaInspector(),
                new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(20).build());
        analyzer.analyze(analysisOrder);
        return analyzer.linkCacheStatistics();
    }

    /*
     A method read a type's immutability while it was undecided, and the type was then decided @FinalFields: the
     linker cannot tell the two apart (both are "mutable"), but the cache recorded the raw value, and recomputed the
     method for nothing. The linker reads the class of the value (AnalysisHelper.typeImmutableClass). With
     NOIMMUTABLECLASS=1: 5 misses on immutableType.
     */
    @Test
    public void undecidedThenFinalFieldsIsNoChange() throws IOException {
        assumeTrue(System.getenv("NOLINKCACHE") == null && System.getenv("NOIMMUTABLECLASS") == null);
        LinkCacheStatistics statistics = analyze();
        assertTrue(statistics.lookups() >= 20, "too few lookups to say anything: " + statistics);
        assertEquals(0, statistics.misses().getOrDefault("immutableType", 0), statistics.toString());
    }

    /*
     A computation that reads a slot only to decide how to write it (TolerantWrite, last-write-wins argument links)
     writes it for the first time in pass 1: recorded as an input, '<absent> -> value' made the recording unusable,
     and pass 2 recomputed everything. Such a slot is an output (PropertyValueMap.peekForWrite). With
     NOWRITEPROTOCOL=1: 15 recordings not stored (13 unmodifiedVariable, 2 nonModifyingMethod).
     */
    @Test
    public void firstWriteKeepsTheRecording() throws IOException {
        assumeTrue(System.getenv("NOLINKCACHE") == null && System.getenv("NOWRITEPROTOCOL") == null);
        LinkCacheStatistics statistics = analyze();
        Map<String, Integer> reproduced = new TreeMap<>();
        statistics.notStored().forEach((k, v) -> {
            if (k.startsWith("reproduced:")) reproduced.put(k, v);
        });
        assertEquals(Map.of(), reproduced, statistics.toString());
        assertEquals(0, statistics.misses().getOrDefault("new", 0), statistics.toString());
    }
}
