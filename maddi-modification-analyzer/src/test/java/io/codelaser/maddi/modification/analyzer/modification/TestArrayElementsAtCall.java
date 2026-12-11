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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl;

/**
 * An argument array filled with the receiver's elements by a call on 'this' (Guava's ImmutableCollection.toArray:
 * 'copyIntoArray(other, 0); return other;'). The callee says '0:dst ~ this.§es'; the call site has to keep
 * 'other ~ this.§es', so that 'other' depends on the receiver's hidden content. It was refused as an edge between a
 * real variable and a hidden content (Graph.invalidEdge), and 'other' read plainly independent. Before #188's fix the
 * side-effecting index ('dst[offset++]') carried the link around the refusal; a local index never did.
 * CodeLaser/maddi-mod#188, gate NOARRAYSHARE.
 */
public class TestArrayElementsAtCall extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.Iterator;
            public abstract class X<E> implements Iterable<E> {
                public abstract Iterator<E> iterator();
                private final java.util.Map<String, X<E>> parts = new java.util.HashMap<>();
                int copyNested(Object[] dst, int offset) {
                    for (X<E> part : parts.values()) {
                        offset = part.copyIntoArray(dst, offset);
                    }
                    return offset;
                }
                int copyIntoArray(Object[] dst, int offset) {
                    for (E e : this) {
                        dst[offset++] = e;
                    }
                    return offset;
                }
                int copyLocal(Object[] dst) {
                    int i = 0;
                    for (E e : this) {
                        dst[i] = e;
                        i++;
                    }
                    return i;
                }
                public final Object[] toArrayLocal(Object[] other) {
                    this.copyLocal(other);
                    return other;
                }
                public final <T> T[] toArray(T[] other) {
                    copyIntoArray(other, 0);
                    return other;
                }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).build()).analyze(ao);

        assertEquals("[0:dst*~this.§es] --> -", links(X.findUniqueMethod("copyLocal", 1)));
        assertEquals("@Independent(hc=true)", independent(X.findUniqueMethod("copyLocal", 1)));

        assertEquals("[0:other*~this.§es] --> toArrayLocal←0:other*,toArrayLocal~this.§es",
                links(X.findUniqueMethod("toArrayLocal", 1)));
        // #237: it returns its argument
        assertEquals("@Independent(hc=true, dependentReturnValue=true)", independent(X.findUniqueMethod("toArrayLocal", 1)));

        assertEquals("[0:other*~this.§es] --> toArray←0:other*,toArray~this.§es",
                links(X.findUniqueMethod("toArray", 1)));
        // #237: it returns its argument
        assertEquals("@Independent(hc=true, dependentReturnValue=true)", independent(X.findUniqueMethod("toArray", 1)));

        // the elements of the field's values: Guava's ImmutableMultimap.Values.copyIntoArray (NOARRAYOVERLAP)
        String nested = links(X.findUniqueMethod("copyNested", 2));
        assertTrue(nested.startsWith("[0:dst*∩this.parts*.§<$$S>s,0:dst*∩this.parts*.§<$$S>s[-2], -] --> "), nested);
        assertEquals("@Independent(hc=true)", independent(X.findUniqueMethod("copyNested", 2)));
    }

    @Language("java")
    private static final String INPUT2 = """
            package a.b;
            import java.util.*;
            public class Y {
                static class Table {
                    private int[] info = new int[0];
                    void read(int n) { info = new int[n]; for (int i = 0; i < n; i++) info[i] = i * 2; }
                    int[] raw() { return info; }
                }
                static class Tracer {
                    private final Table table = new Table();
                    private final Set<Integer> unmapped = new HashSet<>();
                    private final Map<Integer, Integer> mapping = new HashMap<>();
                    Map<Integer, Integer> lines() {
                        Map<Integer, Integer> res = new HashMap<>();
                        int[] data = table.raw();
                        for (int i = 0; i < data.length; i += 2) {
                            int offset = data[i];
                            int line = data[i + 1];
                            Integer newLine = mapping.get(offset);
                            if (newLine != null) res.put(line, newLine);
                            else unmapped.add(line);
                        }
                        return res;
                    }
                    Set<Integer> unmapped() { return unmapped; }
                }
                private final Set<Integer> unmappedLines = new TreeSet<>();
                public void addTracer(Tracer tracer) {
                    tracer.lines();
                    unmappedLines.addAll(tracer.unmapped());
                }
                public boolean has(int i) { return unmappedLines.contains(i); }
            }
            """;

    /*
     The field's content shares elements with an int[] of the argument's (fernflower's
     BytecodeSourceMapper.unmappedLines): the shared objects are ints, and the private Set<Integer> stays independent
     (#188, gate NOARRAYSHAREFIELD).
     */
    @Test
    public void testFieldSharesWithIntArray() {
        TypeInfo Y = javaInspector.parse("a.b.Y", INPUT2);
        List<Info> ao = prepWork(Y);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).build()).analyze(ao);
        String links = links(Y.findUniqueMethod("addTracer", 1));
        assertTrue(links.contains("0:tracer*.table.info~this.unmappedLines*.§es"), links);
        assertEquals("@Independent", String.valueOf(Y.getFieldByName("unmappedLines", true).analysis()
                .getOrNull(PropertyImpl.INDEPENDENT_FIELD, ValueImpl.IndependentImpl.class)));
    }

    private static String links(MethodInfo m) {
        return String.valueOf(m.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                MethodLinkedVariablesImpl.class));
    }

    private static String independent(MethodInfo m) {
        return String.valueOf(m.parameters().getFirst().analysis().getOrNull(PropertyImpl.INDEPENDENT_PARAMETER,
                ValueImpl.IndependentImpl.class));
    }
}
