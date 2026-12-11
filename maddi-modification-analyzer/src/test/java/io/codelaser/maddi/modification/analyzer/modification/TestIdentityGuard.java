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
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * #232, the edges of the identity guard (IdentityGuards): where 'x == l' makes a modification of x one of l, and where
 * it does not. Gate NOIDENTITYGUARD.
 */
public class TestIdentityGuard extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.List;
            public class X {
                static class L { int n; void detach() { n++; } }
                static void eq(List<L> ls, L l) { for (L x : ls) if (x == l) x.detach(); }
                static void notEqElse(List<L> ls, L l) { for (L x : ls) if (x != l) { } else x.detach(); }
                static void notEqThen(List<L> ls, L l) { for (L x : ls) if (x != l) x.detach(); }
                static void and(List<L> ls, L l, boolean b) { for (L x : ls) if (b && x == l) x.detach(); }
                static void or(List<L> ls, L l, boolean b) { for (L x : ls) if (b || x == l) x.detach(); }
                static void field(List<L> ls, L l) { for (L x : ls) if (l == x) x.n = 3; }
                static void readOnly(List<L> ls, L l) { int s = 0; for (L x : ls) if (x == l) s += x.n; }
                static void outside(List<L> ls, L l) { for (L x : ls) { if (x == l) { } x.detach(); } }
                static void viaHelper(L x, L l) { if (x == l) detach(x); }
                static void detach(L y) { y.detach(); }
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
        for (String name : List.of("eq", "notEqElse", "notEqThen", "and", "or", "field", "readOnly", "outside",
                "viaHelper")) {
            MethodInfo m = X.methods().stream().filter(mi -> mi.name().equals(name)).findFirst().orElseThrow();
            sb.append(name).append('=').append(m.parameters().stream().filter(p -> p.name().equals("l"))
                    .map(p -> p.isUnmodified() ? "U" : "M").collect(Collectors.joining())).append(' ');
        }
        // l is modified where the modified x is certainly l: the then of ==, the else of !=, == in a conjunction.
        // Not where x is certainly not l, may or may not be ('||'), or is only read, nor outside the guarded block.
        assertEquals("eq=M notEqElse=M notEqThen=U and=M or=U field=M readOnly=U outside=U viaHelper=M ",
                sb.toString(), "parameter l, modification reachability " + (modificationViaReachability ? "on" : "off"));
    }
}
