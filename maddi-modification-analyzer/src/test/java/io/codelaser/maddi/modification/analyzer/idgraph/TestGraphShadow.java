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
import java.util.HashSet;
import java.util.Set;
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

    // Still different, with nullability only (the real runs have it on: object creations and null constants in the
    // graph). The test fails when one of them no longer differs: then remove it here.
    // ADAPTER_CHAIN: 'return wrapList.delegate' has two types: ArrayListAdapter.delegate (an ArrayList) and
    // RandomAccessListAdapter.delegate (a List) are both re-owned to the interface MutableList, under one name
    // (CanonicalVirtuals.reowned). The real graph has a type per instance, the id graph one per name.
    // PARTITION: '$__sv_array[count]' is the rep made for 'array[count]' and an element of the rep of 'array'; one
    // vertex for the id graph, two kinds of variable for the real one. Gone with REPNAMES=1 (#175).
    // TO_ARRAY: the same, for the element 0 of the returned array. Without nullability as well.
    // HIDDEN_FIELD: as ADAPTER_CHAIN (#251): a field and the one it hides, re-owned to an interface, are one name; back
    // on the class the id graph finds the first of the two for both. Without nullability as well.
    // DECORATORS: the same, in a chain of calls.
    // The three of #251 are gone with REALFIELDKEEP=identity.
    private static final Set<String> KNOWN = known();
    private static final Set<String> KNOWN_ALWAYS = Set.of("HIDDEN_FIELD", "DECORATORS", "TO_ARRAY");

    private static Set<String> known() {
        Set<String> known = new HashSet<>();
        if (!"identity".equals(System.getenv("REALFIELDKEEP"))) {
            known.addAll(Set.of("ADAPTER_CHAIN", "HIDDEN_FIELD", "DECORATORS"));
        }
        if (System.getenv("REPNAMES") == null && System.getenv("NOELEMSIB") != null) known.addAll(Set.of("PARTITION", "TO_ARRAY"));
        return known;
    }

    @TestFactory
    public Stream<DynamicTest> test() {
        return Stream.of("GRAPH_WALK", "BRANCHES", "SMALL", "TYPE_PARAM_M", "ENTRY_ARRAY", "SAMPLE_ENTRIES",
                        "MAP_FIELD_COPY", "BUILD_AND_RESET", "CELL_EQUALS", "ADAPTER_CHAIN", "CONSTANT_FACES", "INDEXED_BUILDER",
                        "MAP_WRAPPER", "CONVERTER_REVERSE", "PARTITION",
                        "NODE_FLOOR", "HIDDEN_FIELD", "TO_ARRAY", "ENCLOSE_ALL", "NESTED_BUILDERS", "DECORATORS", "REVERSE_LIST", "LAST_ENTRIES", "ENTRIES_AS_OBJECTS", "CALL_ELEMENT", "ROOT_REFERENCE")
                .flatMap(name -> Stream.of(false, true).flatMap(nullability -> Stream.of(1, 3, 10).map(sample ->
                        DynamicTest.dynamicTest(name + (nullability ? " with nullability" : "")
                                                + (sample == 1 ? "" : ", one in " + sample),
                                () -> test(name, nullability, sample)))));
    }

    // The corpus runs compare one statement in n: comparing must not change what is compared (it gives every vertex its
    // id). ENCLOSE_ALL only differed in such a run.
    private void test(String name, boolean nullability, int sample) throws IOException {
        GraphShadow.install(nullability, sample);
        Inputs.analyze(name, nullability, GraphShadow::reset);
        GraphShadow.Stats stats = GraphShadow.stats();
        System.out.println(name + "/" + nullability + (sample == 1 ? "" : "/" + sample) + ": " + stats);
        stats.examples().forEach((k, v) -> v.forEach(e -> System.out.println("  " + k + ": " + e)));
        assertTrue(stats.get("comparisons") > 0, "no statement compared: " + stats);
        assertEquals(0, stats.counts().entrySet().stream().filter(e -> e.getKey().startsWith("failure:"))
                .mapToLong(Map.Entry::getValue).sum(), stats.examples().toString());
        if (KNOWN.contains(name) && (nullability || KNOWN_ALWAYS.contains(name))) {
            // a sparse run can miss the difference
            assertTrue(sample > 1 || stats.mismatches() > 0, name + " no longer differs: remove it from KNOWN");
        } else {
            assertEquals(0, stats.mismatches(), stats.examples().toString());
        }
    }
}
