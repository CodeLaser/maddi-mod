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
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * {@code @Modified(downcast = true, downcastTo = {..})} at the call site (Bart, 2026-12-13): a callee modifies a
 * parameter declared Object only through its downcasts, so an argument whose type cannot be one of the cast targets
 * is not modified by the call. The reachability pass reads DOWNCAST_PARAMETER (ShadowModificationPass.downcastExcludes,
 * gate NODOWNCASTTO); the engine does not yet, so default mode keeps those arguments modified.
 */
public class TestDowncastTo extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.Collection;
            import java.util.List;
            public class X {
                static final class Fin { int n; }
                static class Open { int n; }
                @SuppressWarnings("unchecked")
                static void addTo(Object o) { ((List<Integer>) o).add(1); }
                @SuppressWarnings("unchecked")
                static void addIf(Object o) { if (o instanceof List<?> l) ((List<Integer>) l).add(1); }
                static void viaList(List<Integer> l) { addTo(l); }
                static void viaCollection(Collection<Integer> c) { addTo(c); }
                static void viaObject(Object x) { addTo(x); }
                static void viaOpen(Open p) { addTo(p); }
                static void viaBuilder(StringBuilder sb) { addTo(sb); }
                static void viaFinal(Fin f) { addTo(f); }
                static void ifList(List<Integer> l) { addIf(l); }
                static void ifBuilder(StringBuilder sb) { addIf(sb); }
            }
            """;

    // a StringBuilder or a final class without List can never be a List; an interface, an Object or an open class
    // may be. The same in both modes: the engine (MethodModification.downcastExcludes) and the reachability pass
    // (ShadowModificationPass.downcastExcludes) read DOWNCAST_PARAMETER, one gate for both, NODOWNCASTTO. viaBuilder
    // and viaFinal need the cast of a call's receiver recorded ('((List) o).add(1)', ExpressionVisitor.receiverCasts,
    // gate NOCALLCASTS); the instanceof pattern of addIf always was.
    private static String expected() {
        boolean downcastTo = System.getenv("NODOWNCASTTO") == null;
        String pattern = downcastTo ? "U" : "M";
        String receiver = downcastTo && System.getenv("NOCALLCASTS") == null ? "U" : "M";
        return "addIf=M addTo=M ifBuilder=" + pattern + " ifList=M viaBuilder=" + receiver
               + " viaCollection=M viaFinal=" + receiver + " viaList=M viaObject=M viaOpen=M ";
    }

    @Test
    public void defaultMode() {
        assertEquals(expected(), run(false));
    }

    @Test
    public void modificationReachability() {
        assertEquals(expected(), run(true));
    }

    private String run(boolean modificationViaReachability) {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(modificationViaReachability).build()).analyze(ao);
        return X.methods().stream()
                .map(m -> m.name() + "=" + (m.parameters().getFirst().isUnmodified() ? "U" : "M"))
                .sorted().collect(Collectors.joining(" ", "", " "));
    }
}
