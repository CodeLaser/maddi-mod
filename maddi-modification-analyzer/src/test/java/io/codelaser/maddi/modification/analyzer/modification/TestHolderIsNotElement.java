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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * CodeLaser/maddi-mod#181, through the analyzer: a list's element added to a container whose only accessor returns
 * one T (multiplicity 1: N7, a C# List<T> stub with get_Item and no Iterator; AtomicReference) made the list field
 * modified. N2 adds an Iterator, multiplicity 2, and never did. The link-level test: TestHolderIsNotElement in
 * maddi-modification-link.
 */
public class TestHolderIsNotElement extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import io.codelaser.maddi.annotation.*;
            import java.util.*;
            import java.util.concurrent.atomic.AtomicReference;
            public class X {
                @Container
                interface N7<T> {
                    @Modified void add(@NotModified @Independent(hc = true) T item);
                    @NotModified @Independent(hc = true) T first();
                }
                @Container
                interface N2<T> {
                    @Modified void add(@NotModified @Independent(hc = true) T item);
                    @NotModified @Independent(hc = true) T first();
                    @NotModified @Independent(hc = true) Iterator<T> iterator();
                }
                static class U7 {
                    private final List<StringBuilder> c;
                    U7(List<StringBuilder> c) { this.c = c; }
                    int t(N7<StringBuilder> d) { d.add(c.get(0)); return 0; }
                }
                static class U2 {
                    private final List<StringBuilder> c;
                    U2(List<StringBuilder> c) { this.c = c; }
                    int t(N2<StringBuilder> d) { d.add(c.get(0)); return 0; }
                }
                static class A {
                    private final List<StringBuilder> c;
                    A(List<StringBuilder> c) { this.c = c; }
                    int t(AtomicReference<StringBuilder> d) { d.set(c.get(0)); return 0; }
                }
                static class D {
                    private final List<StringBuilder> c;
                    D(List<StringBuilder> c) { this.c = c; }
                    int t(AtomicReference<StringBuilder> d) { d.set(c.get(0)); d.get().append("x"); return 0; }
                }
            }
            """;

    @DisplayName("an element passed to a single-slot container's mutator leaves its list unmodified")
    @Test
    public void test() {
        TypeInfo x = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(x);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String n : List.of("U7", "U2", "A", "D")) {
            TypeInfo u = x.findSubType(n);
            sb.append(n).append(": c ").append(u.getFieldByName("c", true).isUnmodified() ? "unmodified" : "modified")
                    .append(", t ").append(u.findUniqueMethod("t", 1).isModifying() ? "modifying" : "non-modifying")
                    .append("; ");
        }
        assertEquals("U7: c unmodified, t non-modifying; U2: c unmodified, t non-modifying; "
                     + "A: c unmodified, t non-modifying; D: c modified, t modifying; ", sb.toString());
    }
}
