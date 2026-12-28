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
package io.codelaser.maddi.modification.analyzer.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.callgraph.ComputeCallGraph;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.DependencyGraph;

/**
 * CodeLaser/maddi-mod#195, CYCLEORDER (default, gate NOCYCLEORDER): the cycle restart walks the components of the call graph callees first.
 * The cycle 'a1 ↔ a2' calls 'm', which calls the cycle 'z1 ↔ z2'. In name order the a-cycle restarts first and reads
 * 'm' as the passes before the restart left it, computed on the z-cycle's values from before its own restart; on
 * Guava that made TypeToken.getSubtype's cycle depend on the pass order through resolveTypeArgsForSubclass.
 */
public class TestCallCyclesOrder extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.List;
            class X {
                static int a1(List<String> l) { return l.isEmpty() ? 0 : a2(l.subList(1, l.size())) + m(l); }
                static int a2(List<String> l) { return l.isEmpty() ? 1 : a1(l.subList(1, l.size())); }
                static int m(List<String> l) { return z1(l) + 1; }
                static int z1(List<String> l) { return l.isEmpty() ? 2 : z2(l.subList(1, l.size())); }
                static int z2(List<String> l) { return l.isEmpty() ? 3 : z1(l.subList(1, l.size())); }
            }
            """;

    @Test
    public void calleesFirst() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        prepWork(X);
        DependencyGraph graph = DependencyGraph.of(new ComputeCallGraph(runtime, X).go().graph());
        MethodInfo a1 = X.findUniqueMethod("a1", 1);
        MethodInfo a2 = X.findUniqueMethod("a2", 1);
        MethodInfo m = X.findUniqueMethod("m", 1);
        MethodInfo z1 = X.findUniqueMethod("z1", 1);
        MethodInfo z2 = X.findUniqueMethod("z2", 1);

        Map<MethodInfo, Integer> cycles = CallCycles.of(graph);
        assertEquals(cycles.get(a1), cycles.get(a2));
        assertEquals(cycles.get(z1), cycles.get(z2));
        assertTrue(!cycles.containsKey(m), "m is in no cycle");
        assertTrue(!cycles.get(a1).equals(cycles.get(z1)), "two cycles");

        CallCycles.Order order = CallCycles.order(graph);
        List<List<MethodInfo>> components = order.components();
        int z = indexOf(components, z1);
        int mm = indexOf(components, m);
        int a = indexOf(components, a1);
        assertEquals(z, indexOf(components, z2), "z1 and z2 are one component");
        assertEquals(a, indexOf(components, a2), "a1 and a2 are one component");
        assertTrue(z < mm && mm < a, "callees first: z-cycle " + z + ", m " + mm + ", a-cycle " + a);
        assertTrue(order.calls().getOrDefault(a1, java.util.Set.of()).contains(m), "the edges come along");
        assertTrue(order.calls().getOrDefault(m, java.util.Set.of()).contains(z1));
    }

    private static int indexOf(List<List<MethodInfo>> components, MethodInfo m) {
        for (int i = 0; i < components.size(); i++) {
            if (components.get(i).contains(m)) return i;
        }
        throw new AssertionError("no component holds " + m);
    }
}
