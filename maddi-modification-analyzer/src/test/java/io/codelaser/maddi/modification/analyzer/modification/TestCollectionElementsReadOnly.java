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
 * CodeLaser/maddi-mod#233 and #236, the controls of {@link TestModificationOfCollectionElements} and
 * {@link TestResultOfReturnedArgumentWritten}: the same shapes, with the element only read. The collection stays unmodified in both modes: reaching it from a call result
 * ({@code touchIt(es.get(0))}), through an iterator's elements ({@code it.next().touch()}) and through what a called
 * method's result holds ({@code query(root).get(0)}) only carries a
 * modification that is there.
 */
public class TestCollectionElementsReadOnly extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            import java.util.function.BiConsumer;
            public class X {
                static class E { int n; int read() { return n; } }
                static int readIt(E e) { return e.read(); }
                static int iteratorDirect(Collection<E> es) {
                    int s = 0;
                    Iterator<E> it = es.iterator();
                    while (it.hasNext()) s += it.next().read();
                    return s;
                }
                static int iteratorHelper(Collection<E> es) {
                    int s = 0;
                    Iterator<E> it = es.iterator();
                    while (it.hasNext()) s += readIt(it.next());
                    return s;
                }
                static int getHelper(List<E> es) { return readIt(es.get(0)); }
                static int forEachHelper(Collection<E> es) { int s = 0; for (E e : es) s += readIt(e); return s; }
                static class Node { int n; Node child; }
                static List<Node> query(Node root) { List<Node> r = new ArrayList<>(); r.add(root.child); return r; }
                static int partRead(Node root) { return query(root).get(0).n; }
                static void forEachEntry(Map<String, String> map, BiConsumer<String, String> action) {
                    for (Map.Entry<String, String> entry : map.entrySet()) action.accept(entry.getKey(), entry.getValue());
                }
            }
            """;

    private static final String EXPECTED = "forEachEntry=U forEachHelper=U getHelper=U iteratorDirect=U iteratorHelper=U partRead=U ";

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
        return X.methods().stream().filter(m -> m.name().startsWith("iterator") || m.name().startsWith("get")
                                                || m.name().startsWith("forEach") || m.name().startsWith("part"))
                .map(m -> m.name() + "=" + (m.parameters().getFirst().isUnmodified() ? "U" : "M"))
                .sorted().collect(Collectors.joining(" ", "", " "));
    }
}
