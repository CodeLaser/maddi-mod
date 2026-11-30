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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.link.impl.DispatchCone;

/**
 * The edges of the dispatch cone (docs/design/dispatch-narrowing.md §3.1), at a call whose callee's union modifies
 * ({@code Counter.name()}, {@code Bad.apply}): where the cone applies the parameter comes out unmodified, where it
 * must not apply the union stands.
 */
public class TestDispatchCone extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            class X {
                interface Named { String name(); String alias(); }
                static class Counter implements Named {
                    private int c;
                    public String name() { c++; return "c" + c; }
                    public String alias() { return "c"; }
                }

                // the cone through a redeclaration: the callee is Ty.name(), whose union holds TyBad's; below TySub
                // only TySubImpl's can run, which overrides Ty.name() and Named.name()
                interface Ty extends Named { String name(); int arity(); }
                static class TyBad implements Ty {
                    private int b;
                    public String name() { b++; return "b" + b; }
                    public String alias() { return "b"; }
                    public int arity() { return b; }
                }
                interface TySub extends Ty { }
                static class TySubImpl implements TySub {
                    public String name() { return "t"; }
                    public String alias() { return "t"; }
                    public int arity() { return 0; }
                }
                static int len(TySub t) { return t.name().length(); }

                // no cone: a lambda may implement Op2, a functional interface
                interface Op { int apply(int x); }
                interface Op2 extends Op { }
                static class Bad implements Op { private int n; public int apply(int x) { n++; return x + n; } }
                static class Good implements Op2 { public int apply(int x) { return x; } }
                static int useOp2(Op2 o) { return o.apply(1); }

                // the cone holds the anonymous class, which modifies
                interface Ty2 extends Named { int arity(); }
                static class Ty2Impl implements Ty2 {
                    public String name() { return "t"; }
                    public String alias() { return "t"; }
                    public int arity() { return 0; }
                }
                static Ty2 make() {
                    return new Ty2() {
                        private int k;
                        public String name() { k++; return "k" + k; }
                        public String alias() { return "k"; }
                        public int arity() { return k; }
                    };
                }
                static int len2(Ty2 t) { return t.name().length(); }

                // no cone: below Ty4, C's name() is Ty3's default method, no class method
                interface Ty3 extends Named { default String name() { return "d"; } }
                interface Ty4 extends Named { int arity(); }
                static class C implements Ty4, Ty3 {
                    public String alias() { return "d"; }
                    public int arity() { return 0; }
                }
                static int len3(Ty4 t) { return t.name().length(); }
            }
            """;

    @AfterEach
    public void restore() {
        DispatchCone.setEnabled(true);
    }

    @Test
    public void fixpoint() {
        assertEquals(EXPECTED, run(false));
    }

    @Test
    public void reachability() {
        assertEquals(EXPECTED, run(true));
    }

    @Test
    public void coneOff() {
        DispatchCone.setEnabled(false);
        assertEquals("""
                len=false
                useOp2=false
                len2=false
                len3=false
                """, run(true));
    }

    private static final String EXPECTED = """
            len=true
            useOp2=false
            len2=false
            len3=false
            """;

    private String run(boolean modReach) {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10)
                .setModificationViaReachability(modReach)
                .build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String name : List.of("len", "useOp2", "len2", "len3")) {
            sb.append(name).append('=')
                    .append(X.findUniqueMethod(name, 1).parameters().getFirst().isUnmodified()).append('\n');
        }
        return sb.toString();
    }
}
