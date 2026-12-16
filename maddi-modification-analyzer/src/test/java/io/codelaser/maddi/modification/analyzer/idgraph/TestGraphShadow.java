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

package io.codelaser.maddi.modification.analyzer.idgraph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import io.codelaser.maddi.modification.link.impl.idgraph.GraphShadow;

/**
 * The link graph on ids builds the graphs the real one builds: the analyzer runs on each input with the
 * {@link GraphShadow} installed, and every statement's graph is compared.
 */
public class TestGraphShadow {

    @AfterAll
    public static void afterAll() {
        GraphShadow.uninstall();
    }

    @TestFactory
    public Stream<DynamicTest> test() {
        return Stream.of("GRAPH_WALK", "BRANCHES", "SMALL", "TYPE_PARAM_M", "ENTRY_ARRAY", "SAMPLE_ENTRIES",
                        "MAP_FIELD_COPY", "BUILD_AND_RESET", "CELL_EQUALS", "ADAPTER_CHAIN", "CONSTANT_FACES", "INDEXED_BUILDER",
                        "MAP_WRAPPER")
                .map(name -> DynamicTest.dynamicTest(name, () -> test(name)));
    }

    private void test(String name) throws IOException {
        GraphShadow.install(false, 1);
        Inputs.analyze(name, GraphShadow::reset);
        GraphShadow.Stats stats = GraphShadow.stats();
        System.out.println(name + ": " + stats);
        stats.examples().forEach((k, v) -> v.forEach(e -> System.out.println("  " + k + ": " + e)));
        assertTrue(stats.get("comparisons") > 0, "no statement compared: " + stats);
        assertEquals(0, stats.counts().entrySet().stream().filter(e -> e.getKey().startsWith("failure:"))
                .mapToLong(Map.Entry::getValue).sum(), stats.examples().toString());
        assertEquals(0, stats.mismatches(), stats.examples().toString());
    }
}
