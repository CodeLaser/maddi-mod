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

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * A method returns its argument, or a list holding a part of it; the caller writes into what it got back.
 * All methods are in source, no hints are involved.
 * <p>
 * KNOWN BUG, the tests are disabled until it is fixed (they fail in both modes, with and without
 * modification reachability): {@code array} and {@code part} come out unmodified. The controls
 * {@code list} (the same shape with a {@code List} written by {@code add}) and {@code date} come out modified.
 * <p>
 * Found in commons-configuration 1.4: {@code DataConfiguration.getIntArray(key, defaultValue)} returns
 * {@code defaultValue} when the key is missing; {@code DefaultExpressionEngine.query(root, key)} returns a list of
 * nodes of the tree under {@code root}. With the hints for those methods stating that (dependentReturnValue = true,
 * hcReturnValue = true), a caller that writes the result also comes out unmodified.
 *
 * <p>Runs in two modes, with and without modification reachability. maddi's library analysis runs with it on
 * ({@code AnalysisEngineImpl}, unless {@code MODREACH=0}), so the hints are made in that mode. On maddi-mod devel
 * 2b5666086 the analysis computes, with modification reachability on: array and part unmodified, the bug; off: only
 * array unmodified, the bug.
 */
public class TestResultOfReturnedArgumentWritten extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.Date;
            import java.util.List;
            public class X {
                static class Node { int n; Node child; }

                static int[] getArray(String k, int[] d) { return k == null ? d : new int[1]; }
                static List<Node> query(Node root) { List<Node> r = new ArrayList<>(); r.add(root.child); return r; }
                static List getList(String k, List d) { return k == null ? d : new ArrayList(); }
                static Date toDate(Object v) { if (v instanceof Date) return (Date) v; return new Date(); }

                static void array(int[] a) { getArray(null, a)[0] = 1; }
                static void part(Node root) { query(root).get(0).n++; }
                static void list(List l) { getList(null, l).add("x"); }
                static void date(Object o) { toDate(o).setTime(0L); }
            }
            """;

    @Disabled("KNOWN BUG (#236), both modes: writing into a returned array argument, or into part of an argument returned in a list, leaves the argument unmodified")
    @Test
    public void defaultMode() {
        run(false);
    }

    @Disabled("KNOWN BUG (#236), both modes: writing into a returned array argument, or into part of an argument returned in a list, leaves the argument unmodified")
    @Test
    public void modificationReachability() {
        run(true);
    }

    private void run(boolean modificationViaReachability) {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(modificationViaReachability).build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String name : List.of("array", "part", "list", "date")) {
            var m = X.findUniqueMethod(name, 1);
            sb.append(name).append('=').append(m.parameters().getFirst().isUnmodified() ? "U" : "M").append(' ');
        }
        assertEquals("array=M part=M list=M date=M ", sb.toString(),
                "per method, its parameter U unmodified or M modified. Expected: what the source code does (each "
                + "method writes into what it got back, which is its argument or a part of it). Actual: what the "
                + "analysis computes, modification reachability " + (modificationViaReachability ? "on" : "off"));
    }
}
