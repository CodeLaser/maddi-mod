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

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.analyzer.impl.LinkCacheStatistics;

/**
 * The link cache (#76) skips most of the link computations after the first passes. When it stops doing so, no verdict
 * changes and every other test stays green: from 2026-12-11 to 12-16 the analyzer linked nearly every method in every
 * pass again, three times the running time on langchain4j. The numbers are approximate on purpose: a change of the
 * schedule moves them a little, a broken cache takes them to almost nothing.
 */
public class TestLinkCacheHitRate extends CommonTest {

    @Language("java")
    private static final String SRC = """
            package a.b;
            import java.util.ArrayList;
            import java.util.HashMap;
            import java.util.List;
            import java.util.Map;

            public class P {
                interface Source { List<String> items(); void add(String s); int count(); }
                static class A implements Source {
                    private final List<String> list = new ArrayList<>();
                    @Override public List<String> items() { return list; }
                    @Override public void add(String s) { list.add(s); }
                    @Override public int count() { return list.size(); }
                }
                static class B implements Source {
                    private final Map<String, A> map = new HashMap<>();
                    private int n;
                    @Override public List<String> items() { return new ArrayList<>(map.keySet()); }
                    @Override public void add(String s) { ++n; map.computeIfAbsent(s, k -> new A()).add(s); }
                    @Override public int count() { return n; }
                }
                static void fill(Source source, List<String> in) {
                    for (String s : in) { if (!s.isEmpty()) source.add(s); }
                }
                static void copy(Source from, Source to) { fill(to, from.items()); }
                static int even(Source s, int i) { return i == 0 ? s.count() : odd(s, i - 1); }
                static int odd(Source s, int i) { if (i == 0) { s.add("x"); return 0; } return even(s, i - 1); }
            }
            """;

    @DisplayName("after the first passes, most link computations come from the cache")
    @Test
    public void test() throws IOException {
        assumeTrue(System.getenv("NOLINKCACHE") == null);
        AnalyzerBundle bundle = buildAnalyzerBundle();
        TypeInfo typeInfo = bundle.javaInspector().parse("a.b.P", SRC);
        List<Info> analysisOrder = bundle.prepAnalyzer().doPrimaryType(typeInfo);
        IteratingAnalyzerImpl analyzer = new IteratingAnalyzerImpl(bundle.javaInspector(),
                new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(20).build());
        analyzer.analyze(analysisOrder);

        // 99 of 119 (83%) when written; 13% with the cache broken as above (CAUSESRECORDED=1)
        LinkCacheStatistics statistics = analyzer.linkCacheStatistics();
        assertTrue(statistics.lookups() >= 20, "too few lookups to say anything: " + statistics);
        assertTrue(statistics.hitRate() >= 0.70, "the link cache hardly works: " + statistics);
    }
}
