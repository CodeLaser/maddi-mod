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
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl;

/**
 * The array of a call that passes its varargs one by one is made at the call: it is none of the arguments, and its
 * slot k is argument k. The callee's array parameter used to be translated to the last argument, so guava's
 * 'ImmutableList.of(e1, e2)', which keeps the array as the list's own, modified e2 with the list. Gate NOVARARGSWHOLE
 * restores the old translation, which was unsound too: 'first(x, y).append("!")' modified y and left x unmodified.
 */
public class TestVarargsWholeArray extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            public class X {
                static Object[] id(Object... a) { return a; }
                static Object[] two(Object x, Object y) { return id(x, y); }
                static Object[] one(Object x) { return id(x); }
                static Object[] twoE(Object x, Object y) { return new Object[] { x, y }; }
                static StringBuilder first(StringBuilder... a) { return a[0]; }
                static StringBuilder firstOfTwo(StringBuilder x, StringBuilder y) { return first(x, y); }
                static void clearTwo(Object x, Object y) { Object[] a = id(x, y); a[0] = null; }
                static void appendFirst(StringBuilder x, StringBuilder y) { first(x, y).append("!"); }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String n : List.of("two", "one", "twoE", "firstOfTwo", "clearTwo", "appendFirst")) {
            MethodInfo mi = X.findUniqueMethod(n, n.equals("one") ? 1 : 2);
            sb.append(n).append(' ').append(mi.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                    MethodLinkedVariablesImpl.class));
            for (ParameterInfo pi : mi.parameters()) sb.append(' ').append(pi.name()).append(':').append(pi.isUnmodified() ? "U" : "M");
            sb.append('\n');
        }
        boolean off = System.getenv("NOVARARGSWHOLE") != null;
        assertEquals(off ? """
                two [-, -] --> two←1:y,two.§m≡1:y.§m x:U y:U
                one [-] --> one←0:x,one.§m≡0:x.§m x:U
                twoE [-, -] --> twoE∋0:x,twoE∋1:y,twoE[0]←0:x,twoE[1]←1:y x:U y:U
                firstOfTwo [-, -] --> firstOfTwo∈1:y,firstOfTwo←1:y[0] x:U y:U
                clearTwo [-, 1:y*∋$_ce1,1:y*[0]←$_ce1] --> - x:U y:M
                appendFirst [-, -] --> - x:U y:M
                """ : """
                two [-, -] --> two∋0:x,two∋1:y x:U y:U
                one [-] --> one∋0:x x:U
                twoE [-, -] --> twoE∋0:x,twoE∋1:y,twoE[0]←0:x,twoE[1]←1:y x:U y:U
                firstOfTwo [-, -] --> firstOfTwo←0:x x:U y:U
                clearTwo [-, -] --> - x:U y:U
                appendFirst [-, -] --> - x:M y:U
                """, sb.toString());
    }
}
