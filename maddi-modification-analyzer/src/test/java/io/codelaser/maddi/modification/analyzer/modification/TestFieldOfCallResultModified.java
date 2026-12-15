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
import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.IteratingAnalyzer;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * CodeLaser/maddi-mod#243: a field of a new object or of a call result, used as a scope without a local
 * ('new V(in).list.add("x")', 'one(in).list.add("x")'), is the result's field that the constructor or the callee
 * linked to the argument: modifying it modifies the argument, as with a local ('V v = one(in); v.list.add("x")').
 * The engine missed it (the field reference was a variable of its own, named after the expression); the
 * reachability pass hid that in production, but the one-pass bound read 'in' unmodified, the wrong direction.
 * Read-only uses stay unmodified. Gate NOEXPRSCOPEPART fails the one-pass arm.
 */
public class TestFieldOfCallResultModified extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.List;
            public class C {
                static class V {
                    final List<String> list;
                    V(List<String> list) { this.list = list; }
                }
                static V one(List<String> in) { return new V(in); }
                static V either(boolean c, List<String> in, V other) { if (c) return new V(in); return other; }
                static void viaNew(List<String> in) { new V(in).list.add("x"); }
                static void viaOne(List<String> in) { one(in).list.add("x"); }
                static void viaOneLocal(List<String> in) { V v = one(in); v.list.add("x"); }
                static void viaEither(List<String> in, V other) { either(true, in, other).list.add("x"); }
                static class W {
                    final List<String> list;
                    W(List<String> list) { this.list = list; }
                }
                static W wrap(List<String> in) { return new W(in); }
                static int readNew(List<String> in) { return new W(in).list.size(); }
                static boolean readOne(List<String> in) { return wrap(in).list.isEmpty(); }
            }
            """;

    private static final String EXPECTED = "viaNew=M viaOne=M viaOneLocal=M viaEither=MM readNew=U readOne=U "
                                           + "V.list=M V(list)=M W.list=U W(list)=U";

    @Test
    public void onePass() {
        assertEquals(EXPECTED, run(new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(30)
                .setFinishPessimistically(true).build()));
    }

    @Test
    public void production() {
        assertEquals(EXPECTED, run(new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(30)
                .setModificationViaReachability(true).setFinishPessimistically(true).build()));
    }

    private String run(IteratingAnalyzer.Configuration configuration) {
        TypeInfo c = javaInspector.parse("a.b.C", INPUT);
        List<Info> ao = prepWork(c);
        new IteratingAnalyzerImpl(javaInspector, configuration).analyze(ao);
        return List.of("viaNew", "viaOne", "viaOneLocal", "viaEither", "readNew", "readOne").stream()
                .map(n -> {
                    MethodInfo m = c.methods().stream().filter(mi -> mi.name().equals(n)).findFirst().orElseThrow();
                    return n + "=" + m.parameters().stream().map(p -> p.isUnmodified() ? "U" : "M")
                            .collect(Collectors.joining());
                })
                .collect(Collectors.joining(" "))
               + " " + List.of("V", "W").stream().map(n -> {
                    TypeInfo t = c.findSubType(n);
                    return n + ".list=" + (t.getFieldByName("list", true).isUnmodified() ? "U" : "M") + " " + n
                           + "(list)=" + (t.findConstructor(1).parameters().getFirst().isUnmodified() ? "U" : "M");
                }).collect(Collectors.joining(" "));
    }
}
