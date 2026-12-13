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
 * CodeLaser/maddi-mod#231, the part both modes can see: a method of a non-static inner class that writes the
 * enclosing object ({@code n++} in {@code H}, which is {@code C.this.n++}), called on a fresh object
 * ({@code new H().touch()}) or on one held in a local, modifies the enclosing object. A method of an inner class that
 * writes only its own fields ({@code G.bump}) does not. The part through a library callback is
 * {@link TestModificationByInnerClassMethod}.
 */
public class TestInnerClassOuterInstance extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            public class X {
                static class C {
                    int n;
                    class H { void touch() { n++; } }
                    class G { int own; void bump() { own++; } }
                    void handleDirectly() { new H().touch(); }
                    void ownOnly() { new G().bump(); }
                    void viaLocal() { H h = new H(); h.touch(); }
                }
                static void direct(C c) { c.handleDirectly(); }
                static void own(C c) { c.ownOnly(); }
                static void local(C c) { c.viaLocal(); }
            }
            """;

    private static final String EXPECTED = "direct=M own=U local=M ";

    @Test
    public void defaultMode() {
        assertEquals(EXPECTED, run(false));
    }

    @Test
    public void modificationReachability() {
        assertEquals(EXPECTED, run(true));
    }

    private String run(boolean modificationViaReachability) {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(modificationViaReachability).build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String name : List.of("direct", "own", "local")) {
            MethodInfo m = X.methods().stream().filter(mi -> mi.name().equals(name)).findFirst().orElseThrow();
            sb.append(name).append('=').append(m.parameters().stream().map(p -> p.isUnmodified() ? "U" : "M")
                    .collect(Collectors.joining())).append(' ');
        }
        return sb.toString();
    }
}
