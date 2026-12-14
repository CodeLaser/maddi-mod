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
 * A call hands out an object of its container's content ({@code d.get()}, {@code d.get(0)}, {@code m.get(k)}); the
 * statement's links may have put that object into another variable's content too ({@code d.set(c.get(0))}:
 * {@code 0:d.§v ∈ 1:c.§es}). Modifying the object handed out then modifies that variable, as modifying
 * {@code c.get(0)} directly does. The engine's own walk always said so; the reachability pass, production's single
 * writer of modification, did not, and wrote c unmodified ({@code refDeep}, found by the run-time check of the tier
 * inputs). Gate NOCONTENTSHARERS, read by both arms here.
 * <p>
 * The controls: a write to the holder itself, a read of the shared object, and a map whose keys, not values, are
 * shared, leave c unmodified.
 */
public class TestContentSharers extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.List;
            import java.util.Map;
            import java.util.concurrent.atomic.AtomicReference;
            public class C {
                void refDeep(AtomicReference<StringBuilder> d, List<StringBuilder> c) { d.set(c.get(0)); d.get().append("x"); }
                void localDeep(List<StringBuilder> c) { StringBuilder e = c.get(0); e.append("x"); }
                void viaList(List<StringBuilder> d, List<StringBuilder> c) { d.add(c.get(0)); d.get(0).append("x"); }
                void valuesShared(Map<String, StringBuilder> m, List<StringBuilder> c) { m.put("k", c.get(0)); m.get("k").append("x"); }
                void holderOnly(AtomicReference<StringBuilder> d, List<StringBuilder> c) { d.set(c.get(0)); d.set(new StringBuilder()); }
                int readOnly(AtomicReference<StringBuilder> d, List<StringBuilder> c) { d.set(c.get(0)); return d.get().length(); }
                void keysShared(Map<StringBuilder, StringBuilder> m, List<StringBuilder> c) {
                    m.put(c.get(0), new StringBuilder());
                    m.values().iterator().next().append("x");
                }
                void clearHolder(List<StringBuilder> d, List<StringBuilder> c) { d.addAll(c); d.clear(); }
            }
            """;

    @Test
    public void test() {
        TypeInfo C = javaInspector.parse("a.b.C", INPUT);
        List<Info> ao = prepWork(C);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(30)
                .setModificationViaReachability(true).build()).analyze(ao);
        String verdicts = C.methodStream().map(mi -> mi.name() + mi.parameters().stream()
                        .map(p -> " " + p.name() + ":" + (p.isUnmodified() ? "U" : "M")).collect(Collectors.joining()))
                .collect(Collectors.joining("\n"));
        boolean off = System.getenv("NOCONTENTSHARERS") != null;
        assertEquals("""
                refDeep d:M c:%s
                localDeep c:M
                viaList d:M c:%s
                valuesShared m:M c:%s
                holderOnly d:M c:U
                readOnly d:M c:U
                keysShared m:M c:U
                clearHolder d:M c:U""".formatted(off ? "U" : "M", off ? "U" : "M", off ? "U" : "M"), verdicts);
    }
}
