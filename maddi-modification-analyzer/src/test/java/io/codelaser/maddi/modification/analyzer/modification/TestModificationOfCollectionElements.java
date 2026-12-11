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
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * A collection whose elements are written: each method takes elements out of {@code es} and calls {@code touch()} on
 * them, which writes the element. Writing an element of a collection parameter makes the parameter modified, as the
 * for-each loops show.
 * <p>
 * KNOWN BUG, the tests are disabled until it is fixed (they fail in both modes, with and without
 * modification reachability): the analysis computes {@code es} as unmodified when the element is
 * taken out with an explicit iterator ({@code iteratorDirect}, {@code iteratorHelper}), with {@code List.get}
 * ({@code getHelper}), or in a constructor that walks the collection with an iterator ({@code viaConstructor}). The
 * controls, the for-each loops ({@code forEachDirect}, {@code forEachHelper}), are computed as modified.
 * <p>
 * Found in commons-configuration 1.4: {@code new CompositeConfiguration(configurations)} walks the collection with
 * {@code iterator()} and calls {@code addConfiguration} on each element, which calls
 * {@code setThrowExceptionOnMissing} on it; it came out leaving {@code configurations} unmodified.
 *
 * <p>Runs in two modes, with and without modification reachability. maddi's library analysis runs with it on
 * ({@code AnalysisEngineImpl}, unless {@code MODREACH=0}), so the hints are made in that mode. On maddi-mod devel
 * 2b5666086 the analysis computes, with modification reachability on: iteratorDirect, iteratorHelper, getHelper and
 * viaConstructor unmodified, the bug; off: only viaConstructor unmodified, the bug.
 */
public class TestModificationOfCollectionElements extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            public class X {
                static class E { int n; void touch() { n++; } }
                static void touchIt(E e) { e.touch(); }
                static void iteratorDirect(Collection<E> es) {
                    Iterator<E> it = es.iterator();
                    while (it.hasNext()) it.next().touch();
                }
                static void iteratorHelper(Collection<E> es) {
                    Iterator<E> it = es.iterator();
                    while (it.hasNext()) touchIt(it.next());
                }
                static void getHelper(List<E> es) { touchIt(es.get(0)); }
                static class H {
                    H(Collection<E> es) {
                        Iterator<E> it = es.iterator();
                        while (it.hasNext()) touchIt(it.next());
                    }
                }
                static void viaConstructor(Collection<E> es) { new H(es); }
                static void forEachDirect(Collection<E> es) { for (E e : es) e.touch(); }
                static void forEachHelper(Collection<E> es) { for (E e : es) touchIt(e); }
            }
            """;

    @Disabled("KNOWN BUG, both modes: an element taken from a collection by iterator() or get() and then written leaves the collection unmodified")
    @Test
    public void defaultMode() {
        run(false);
    }

    @Disabled("KNOWN BUG, both modes: an element taken from a collection by iterator() or get() and then written leaves the collection unmodified")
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
        for (String name : List.of("iteratorDirect", "iteratorHelper", "getHelper", "viaConstructor",
                "forEachDirect", "forEachHelper")) {
            MethodInfo m = X.methods().stream().filter(mi -> mi.name().equals(name)).findFirst().orElseThrow();
            sb.append(name).append('=').append(m.parameters().stream().map(p -> p.isUnmodified() ? "U" : "M")
                    .collect(Collectors.joining())).append(' ');
        }
        // what the source does
        assertEquals("iteratorDirect=M iteratorHelper=M getHelper=M viaConstructor=M forEachDirect=M "
                + "forEachHelper=M ", sb.toString(),
                "per method, each parameter U unmodified or M modified. Expected: what the source code does. "
                + "Actual: what the analysis computes, modification reachability "
                + (modificationViaReachability ? "on" : "off"));
    }
}
