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
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * The queries a StringBuilder inherits from AbstractStringBuilder do not modify it; its writes do. Before the hints
 * for AbstractStringBuilder (maddi d95043082) its methods had no analysis: length() and charAt() still came out right
 * through CharSequence's hints, indexOf() and lastIndexOf() through StringBuilder's own, but capacity() and substring()
 * fell to the default and modified their receiver. None of the test inputs called those two, so the verdict ratchet
 * (TestTierVerdicts) did not see the fix; this basic-tier input does.
 */
public class TestStringBuilderQueries extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package a.b;
            class X {
                private final StringBuilder sb = new StringBuilder();
                int length(StringBuilder p) { return p.length(); }
                char charAt(StringBuilder p) { return p.charAt(0); }
                int indexOf(StringBuilder p) { return p.indexOf("x"); }
                int lastIndexOf(StringBuilder p) { return p.lastIndexOf("x"); }
                int capacity(StringBuilder p) { return p.capacity(); }
                String substring(StringBuilder p) { return p.substring(1); }
                int fieldQueries() { return sb.length() + sb.capacity() + sb.substring(0).length(); }
                void append(StringBuilder p) { p.append("x"); }
                void setLength(StringBuilder p) { p.setLength(0); }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().build()).analyze(ao);
        for (String query : List.of("length", "charAt", "indexOf", "lastIndexOf", "capacity", "substring")) {
            assertEquals(true, X.findUniqueMethod(query, 1).parameters().getFirst().isUnmodified(), query);
        }
        assertEquals(true, X.getFieldByName("sb", true).isUnmodified());
        assertEquals(true, X.findUniqueMethod("fieldQueries", 0).isNonModifying());
        assertEquals(false, X.findUniqueMethod("append", 1).parameters().getFirst().isUnmodified());
        assertEquals(false, X.findUniqueMethod("setLength", 1).parameters().getFirst().isUnmodified());
    }
}
