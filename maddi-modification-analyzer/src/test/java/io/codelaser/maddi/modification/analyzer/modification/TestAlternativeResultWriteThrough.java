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
 * CodeLaser/maddi-mod#246 at the analyzer: 'pick' returns EMPTY or a new object holding its argument. With the fix
 * (opt-in gate PARTIALALT), 'read' leaves its argument unmodified and independent of EMPTY, 'write' still
 * modifies it and still links the stored value to both EMPTY's array and the argument; the argument is not linked
 * to EMPTY. EMPTY's own modification by 'write' is seen in the reachability mode only, with and without the fix.
 */
public class TestAlternativeResultWriteThrough extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            public class X {
                static final class Regular {
                    final Object[] array;
                    Regular(Object[] array) { this.array = array; }
                }
                static final Regular EMPTY = new Regular(new Object[1]);
                static final Regular OTHER = new Regular(new Object[1]);
                static Regular pick(Object[] e, boolean c) {
                    if (c) {
                        return EMPTY;
                    } else {
                        return new Regular(e);
                    }
                }
                static void write(Object[] e, boolean c, Object x) {
                    Regular r = pick(e, c);
                    r.array[0] = x;
                }
                static Object[] read(Object[] e, boolean c) {
                    Regular r = pick(e, c);
                    return r.array;
                }
                static void noCall(Object[] e, Object x) {
                    OTHER.array[0] = x;
                }
            }
            """;

    @Test
    public void defaultMode() {
        run(false);
    }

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
        for (String n : java.util.List.of("pick", "write", "read", "noCall")) {
            MethodInfo mi = X.findUniqueMethod(n, n.equals("write") ? 3 : 2);
            sb.append(n).append(' ').append(mi.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                    MethodLinkedVariablesImpl.class)).append(" e:").append(mi.parameters().getFirst().isUnmodified() ? "U" : "M")
                    .append(' ').append(mi.parameters().getFirst().analysis().getOrDefault(PropertyImpl.INDEPENDENT_PARAMETER,
                            ValueImpl.IndependentImpl.DEPENDENT)).append('\n');
        }
        for (String f : java.util.List.of("EMPTY", "OTHER")) {
            var fi = X.getFieldByName(f, true);
            sb.append(f).append(" field ").append(fi.isUnmodified() ? "U" : "M").append('\n');
        }
        boolean off = System.getenv("PARTIALALT") == null;
        String expected;
        if (modificationViaReachability) {
            expected = off ? """
                pick [-, -] --> pick←X.EMPTY,pick.array←0:e,pick←oc:13-20,pick.array.§m≡0:e.§m e:M @Independent
                write [0:e*∋2:x,0:e*[0]≤X.EMPTY,0:e*[0]←2:x,0:e*[0]≤oc:13-20,0:e*.§m≡X.EMPTY.array.§m, -, 2:x≤X.EMPTY,2:x∈0:e*,2:x→0:e*[0],2:x≤oc:13-20] --> - e:M @Dependent
                read [-, -] --> read≺X.EMPTY,read←0:e,read≺oc:13-20,read.§m≡X.EMPTY.array.§m,read.§m≡0:e.§m e:M @Independent(dependentReturnValue=true)
                noCall [-, 1:x∈X.OTHER.array*,1:x→X.OTHER.array*[0]] --> - e:U @Independent
                EMPTY field M
                OTHER field M
                """ : """
                pick [-, -] --> pick←X.EMPTY,pick.array←0:e,pick←oc:13-20,pick.array.§m≡0:e.§m e:M @Independent
                write [0:e*∋2:x, -, 2:x∈X.EMPTY.array,2:x∈0:e*] --> - e:M @Independent
                read [-, -] --> read←X.EMPTY.array,read←0:e,read.§m≡X.EMPTY.array.§m,read.§m≡0:e.§m e:M @Independent(dependentReturnValue=true)
                noCall [-, 1:x∈X.OTHER.array*,1:x→X.OTHER.array*[0]] --> - e:U @Independent
                EMPTY field M
                OTHER field M
                """;
        } else {
            expected = off ? """
                pick [-, -] --> pick←X.EMPTY,pick.array←0:e,pick.array.§m≡0:e.§m e:U @Independent
                write [0:e*→X.EMPTY.array,0:e*∋2:x,0:e*[0]≤X.EMPTY,0:e*[0]←2:x, -, 2:x≤X.EMPTY,2:x∈X.EMPTY.array,2:x∈0:e*,2:x→0:e*[0]] --> - e:M @Dependent
                read [0:e→X.EMPTY.array, -] --> read←X.EMPTY.array,read←0:e,read.§m≡0:e.§m e:M @Dependent
                noCall [-, 1:x∈X.OTHER.array*,1:x→X.OTHER.array*[0]] --> - e:U @Independent
                EMPTY field U
                OTHER field M
                """ : """
                pick [-, -] --> pick←X.EMPTY,pick.array←0:e,pick.array.§m≡0:e.§m e:U @Independent
                write [0:e*∋2:x, -, 2:x∈X.EMPTY.array,2:x∈0:e*] --> - e:M @Independent
                read [-, -] --> read←X.EMPTY.array,read←0:e,read.§m≡X.EMPTY.array.§m,read.§m≡0:e.§m e:U @Independent(dependentReturnValue=true)
                noCall [-, 1:x∈X.OTHER.array*,1:x→X.OTHER.array*[0]] --> - e:U @Independent
                EMPTY field U
                OTHER field M
                """;
        }
        if (System.getenv("NOELEMSIB") != null) {
            // without #175: what is written into the element is not linked to the array
            expected = expected.replace("0:e*∋2:x,0:e*[0]", "0:e*[0]").replace(",2:x∈X.EMPTY.array,2:x∈0:e*,2:x→0:e*[0]", "")
                    .replace(",2:x∈0:e*,2:x→0:e*[0]", "");
        }
        assertEquals(expected, sb.toString());
    }
}
