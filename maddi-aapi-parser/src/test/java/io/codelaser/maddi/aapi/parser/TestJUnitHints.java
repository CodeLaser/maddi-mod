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

package io.codelaser.maddi.aapi.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.codelaser.maddi.callgraph.ComputeAnalysisOrder;
import io.codelaser.maddi.cst.api.element.SourceSet;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.inspection.api.integration.JavaInspector;
import io.codelaser.maddi.inspection.openjdk.JavaInspectorImpl;
import io.codelaser.maddi.inspection.resource.InputConfigurationImpl;
import io.codelaser.maddi.inspection.resource.SourceSetImpl;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.io.LoadAnalysisResults;

/**
 * The assertions of JUnit 3 and 4 (libs/junit4, CodeLaser/maddi#304) do not modify what they compare. Without the
 * hints, the arrays of {@code assertArrayEquals} and the matcher of {@code assertThat} counted as modified; a parameter
 * of type {@code Object} did not. The same for the arrays, iterables and lists of JUnit 5 (libs/test).
 * {@code assertThrows} runs a lambda, and what that modifies, stays modified.
 */
public class TestJUnitHints {

    private static final String COMPARISONS = """
                static void equal(List<StringBuilder> a, Map<String, List<String>> b) { ASSERT.assertEquals(a, b); }
                static void equalWithMessage(List<StringBuilder> a, StringBuilder b) { ASSERT.assertEquals("m", a, b); }
                static void same(List<String> a, StringBuilder b) { ASSERT.assertSame(a, b); }
                static void notNull(List<String> a) { ASSERT.assertNotNull(a); }
                static void elements(List<StringBuilder> a) { ASSERT.assertEquals(a.get(0), a.get(1)); }
            """;
    private static final String JUNIT4_ONLY = """
                static void ints(int[] a, int[] b) { ASSERT.assertArrayEquals(a, b); }
                static void doubles(double[] a, double[] b) { ASSERT.assertArrayEquals("m", a, b, 0.1); }
                static void objects(StringBuilder[] a, StringBuilder[] b) { ASSERT.assertArrayEquals(a, b); }
                static void that(List<String> a, org.hamcrest.Matcher<Object> m) { ASSERT.assertThat(a, m); }
                static void thatWithReason(List<String> a, org.hamcrest.Matcher<Object> m) { ASSERT.assertThat("r", a, m); }
                static void throwsReading(List<String> a) { ASSERT.assertThrows(RuntimeException.class, () -> a.get(0)); }
                static void throwsModifying(List<String> a) { ASSERT.assertThrows(RuntimeException.class, () -> a.clear()); }
                static void throwsMethodReference(List<String> a) { ASSERT.assertThrows(RuntimeException.class, a::clear); }
            """;

    private static final String JUNIT5 = """
                static void ints(int[] a, int[] b) { ASSERT.assertArrayEquals(a, b); }
                static void doubles(double[] a, double[] b) { ASSERT.assertArrayEquals(a, b, 0.1, "m"); }
                static void objects(StringBuilder[] a, StringBuilder[] b) { ASSERT.assertArrayEquals(a, b, () -> "m"); }
                static void iterables(List<StringBuilder> a, Set<String> b) { ASSERT.assertIterableEquals(a, b); }
                static void lines(List<String> a, List<String> b) { ASSERT.assertLinesMatch(a, b); }
                static void linesOfStreams(java.util.stream.Stream<String> a, java.util.stream.Stream<String> b) { ASSERT.assertLinesMatch(a, b); }
                static void throwsModifying(List<String> a) { ASSERT.assertThrows(RuntimeException.class, () -> a.clear()); }
            """;

    private static final Map<String, TypeInfo> CLIENTS = new HashMap<>();

    @BeforeAll
    public static void beforeAll(@TempDir Path tmp) throws IOException {
        Path sources = tmp.resolve("src");
        write(sources, "JUnit3", COMPARISONS.replace("ASSERT", "junit.framework.Assert"));
        write(sources, "JUnit3Case extends junit.framework.TestCase", COMPARISONS.replace("ASSERT.", ""));
        write(sources, "JUnit4", (COMPARISONS + JUNIT4_ONLY).replace("ASSERT", "org.junit.Assert"));
        write(sources, "JUnit5", (COMPARISONS.replace("\"m\", a, b", "a, b, \"m\"") + JUNIT5)
                .replace("ASSERT", "org.junit.jupiter.api.Assertions"));
        SourceSet jupiter = SourceSetImpl.sourceSetOf(org.junit.jupiter.api.Assertions.class);
        SourceSet junit = SourceSetImpl.sourceSetOf(org.junit.Assert.class);
        SourceSet hamcrest = SourceSetImpl.sourceSetOf(org.hamcrest.Matcher.class);
        SourceSet main = new SourceSetImpl.Builder().setName("main").setSourceDirectories(List.of(sources))
                .setUri(sources.toUri()).setDependencies(List.of(junit, hamcrest, jupiter)).build();
        JavaInspector javaInspector = new JavaInspectorImpl(true, false);
        javaInspector.initialize(new InputConfigurationImpl.Builder().addSourceSets(main)
                .addClassPath(InputConfigurationImpl.DEFAULT_MODULES).addClassPathParts(junit, hamcrest, jupiter).build());
        var types = javaInspector.parse(Map.of(), JavaInspectorImpl.DETAILED_SOURCES).parseResult().primaryTypes();
        new LoadAnalysisResults(javaInspector.runtime(), main).go(LoadAnalysisResults.ANALYZED_RESULTS);
        var callGraph = new PrepAnalyzer(javaInspector.runtime()).doPrimaryTypesReturnGraph(Set.copyOf(types));
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(20)
                .setModificationViaReachability(true).build()).analyze(new ComputeAnalysisOrder().go(callGraph));
        types.forEach(t -> CLIENTS.put(t.simpleName(), t));
    }

    private static void write(Path sources, String declaration, String body) throws IOException {
        Path file = sources.resolve("a").resolve(declaration.split(" ")[0] + ".java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "package a;\nimport java.util.*;\npublic class " + declaration + " {\n" + body + "}\n");
    }

    /** The methods of the client of which a parameter is modified. */
    private static Set<String> modified(String client) {
        return CLIENTS.get(client).methods().stream().filter(m -> m.parameters().stream().anyMatch(p -> !p.isUnmodified()))
                .map(m -> m.name()).collect(Collectors.toCollection(TreeSet::new));
    }

    @DisplayName("JUnit 3: Assert's methods, called directly and from a TestCase")
    @Test
    public void junit3() {
        assertEquals(Set.of(), modified("JUnit3"));
        assertEquals(Set.of(), modified("JUnit3Case"));
    }

    @DisplayName("JUnit 4: only what the code given to assertThrows modifies")
    @Test
    public void junit4() {
        assertEquals(Set.of("throwsMethodReference", "throwsModifying"), modified("JUnit4"));
    }

    @DisplayName("JUnit 5: a stream is consumed, arrays, iterables and lists are only read")
    @Test
    public void junit5() {
        assertEquals(Set.of("linesOfStreams", "throwsModifying"), modified("JUnit5"));
    }
}
