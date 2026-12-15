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
 * A fresh copy, modified without a local: 'new ArrayList<>(b).add(t)' or '.clear()' leaves b unmodified, as
 * 'c = new ArrayList<>(b); c.add(..)' does; an element taken from the copy is one of b's, so modifying it modifies b.
 * A wrapper that keeps the list itself ('new Wrapper(b).add(t)') modifies b. The engine had it right; the reachability
 * pass took every constructor argument linked into a field of the new object as captured, so production read b
 * modified, against the one-pass bound (ShadowModificationPass.capture, gate NOCONTENTCAPTURE fails production).
 */
public class TestModifiedFreshCopy extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            class X {
                static class E { int n; void touch() { n++; } }
                static class Wrapper {
                    private final List<E> list;
                    Wrapper(List<E> list) { this.list = list; }
                    void add(E e) { list.add(e); }
                }
                static void add(List<E> b) { new ArrayList<>(b).add(new E()); }
                static void clear(List<E> b) { new ArrayList<>(b).clear(); }
                static void addLocal(List<E> b) { List<E> c = new ArrayList<>(b); c.add(new E()); }
                static void element(List<E> b) { new ArrayList<>(b).get(0).touch(); }
                static void elementLocal(List<E> b) { List<E> c = new ArrayList<>(b); c.get(0).touch(); }
                static void wrapper(List<E> b) { new Wrapper(b).add(new E()); }
                static void view(List<E> b) { b.subList(0, 1).add(new E()); }
            }
            """;

    private static final String EXPECTED = "add=U clear=U addLocal=U element=M elementLocal=M wrapper=M view=M";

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
        TypeInfo x = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(x);
        new IteratingAnalyzerImpl(javaInspector, configuration).analyze(ao);
        return List.of("add", "clear", "addLocal", "element", "elementLocal", "wrapper", "view").stream()
                .map(n -> {
                    MethodInfo m = x.methods().stream().filter(mi -> mi.name().equals(n)).findFirst().orElseThrow();
                    return n + "=" + (m.parameters().getFirst().isUnmodified() ? "U" : "M");
                })
                .collect(Collectors.joining(" "));
    }
}
