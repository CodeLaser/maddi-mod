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

package io.codelaser.maddi.modification.analyzer.modification;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import io.codelaser.maddi.callgraph.ComputeAnalysisOrder;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.graph.G;
import io.codelaser.maddi.inspection.api.parser.ParseResult;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * CodeLaser/maddi-mod#179: a parameter passed on with {@code super(source)} to a constructor that stores it through a
 * private setter came out modified, where the super constructor's own parameter is unmodified. Top-level types, each in
 * its own file, analysed together, as in the report.
 */
public class TestSuperConstructorSetter extends CommonTest {

    private static final Map<String, String> SOURCES = Map.of(
            "demo.Node", """
                    package demo;
                    class Node { java.util.List<String> names = new java.util.ArrayList<>(); void name(String n) { names.add(n); } }
                    """,
            "demo.StepA", """
                    package demo;
                    class StepA {
                        private Node source;
                        private void setSource(Node v) { this.source = v; }
                        StepA(Node source) { setSource(source); }
                        Node getSource() { return source; }
                    }
                    """,
            "demo.NamedStepA", """
                    package demo;
                    class NamedStepA extends StepA {
                        private String label;
                        NamedStepA(Node source, String label) { super(source); this.label = label; }
                    }
                    """,
            "demo.StepB", """
                    package demo;
                    class StepB {
                        private Node source;
                        StepB(Node source) { this.source = source; }
                        Node getSource() { return source; }
                    }
                    """,
            "demo.NamedStepB", """
                    package demo;
                    class NamedStepB extends StepB {
                        private String label;
                        NamedStepB(Node source, String label) { super(source); this.label = label; }
                    }
                    """);

    private static final String EXPECTED = """
            StepA.<init>=true
            StepA.setSource=true
            NamedStepA.<init>=true
            StepB.<init>=true
            NamedStepB.<init>=true
            """;

    @Test
    public void fixpoint() {
        assertEquals(EXPECTED, run(false));
    }

    @Test
    public void reachability() {
        assertEquals(EXPECTED, run(true));
    }

    /*
     The report's call: PrepAnalyzer.doPrimaryTypes and IteratingAnalyzerImpl.analyze. The default configuration runs ONE
     pass (maxIterations 1), and that pass gives NamedStepA's parameter a modified verdict: setSource's and StepA's
     constructor's parameters are linked to the field, and are decided only at StepA's type step (TypeModIndyAnalyzerImpl,
     once the field's verdict is known), which the order puts after NamedStepA's constructor. The super(...) call reads
     the undecided parameter as modifying. A second pass corrects it.
     */
    @Test
    public void defaults() {
        ParseResult parseResult = javaInspector.parse(SOURCES, javaInspector.failFast()).parseResult();
        Set<TypeInfo> all = SOURCES.keySet().stream().map(parseResult::findType).collect(Collectors.toSet());
        List<Info> order = prepAnalyzer.doPrimaryTypes(all);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10)
                .build()).analyze(order);
        assertEquals(EXPECTED, verdicts(parseResult));
    }

    private String run(boolean modReach) {
        ParseResult parseResult = javaInspector.parse(SOURCES, javaInspector.failFast()).parseResult();
        Set<TypeInfo> all = SOURCES.keySet().stream().map(parseResult::findType).collect(Collectors.toSet());
        G<Info> graph = prepAnalyzer.doPrimaryTypesReturnGraph(all);
        List<Info> order = new ComputeAnalysisOrder().go(graph);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10)
                .setModificationViaReachability(modReach)
                .build()).analyze(order, graph);
        return verdicts(parseResult);
    }

    private static String verdicts(ParseResult parseResult) {
        StringBuilder sb = new StringBuilder();
        TypeInfo stepA = parseResult.findType("demo.StepA");
        line(sb, "StepA.<init>", stepA.findConstructor(1));
        line(sb, "StepA.setSource", stepA.findUniqueMethod("setSource", 1));
        line(sb, "NamedStepA.<init>", parseResult.findType("demo.NamedStepA").findConstructor(2));
        line(sb, "StepB.<init>", parseResult.findType("demo.StepB").findConstructor(1));
        line(sb, "NamedStepB.<init>", parseResult.findType("demo.NamedStepB").findConstructor(2));
        return sb.toString();
    }

    private static void line(StringBuilder sb, String name, MethodInfo methodInfo) {
        sb.append(name).append('=').append(methodInfo.parameters().getFirst().isUnmodified()).append('\n');
    }
}
