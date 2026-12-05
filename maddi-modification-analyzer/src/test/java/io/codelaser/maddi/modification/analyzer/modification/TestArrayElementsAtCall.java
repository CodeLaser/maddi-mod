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
        assertEquals("@Independent(hc=true)", independent(X.findUniqueMethod("toArrayLocal", 1)));

        assertEquals("[0:other*~this.§es] --> toArray←0:other*,toArray~this.§es",
                links(X.findUniqueMethod("toArray", 1)));
        assertEquals("@Independent(hc=true)", independent(X.findUniqueMethod("toArray", 1)));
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
