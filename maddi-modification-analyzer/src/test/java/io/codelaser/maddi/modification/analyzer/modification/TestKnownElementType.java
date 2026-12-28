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
 * CodeLaser/maddi-mod#322, guava's {@code ClosingFuture.whenAllSucceed}: a method that receives an
 * {@code Iterable<Future<?>>} knows the futures and can modify them, although it does not know what is in them.
 */
public class TestKnownElementType extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            class X {
                static class Future<V> { V v; int i; void subsume() { i = 3; } int state() { return i; } }
                record Pair<K, V>(K k, V v) { }

                // knows the futures
                static class Combiner {
                    final Iterable<? extends Future<?>> inputs;
                    Combiner(boolean b, Iterable<? extends Future<?>> inputs) {
                        this.inputs = inputs;
                        for (Future<?> f : inputs) f.subsume();
                    }
                }
                static class Combiner2<V1, V2> extends Combiner {
                    final Future<V1> f1; final Future<V2> f2;
                    Combiner2(Future<V1> f1, Future<V2> f2) { super(true, List.of(f1, f2)); this.f1 = f1; this.f2 = f2; }
                }
                static <V1, V2> Combiner2<V1, V2> modFirst(Future<V1> a, Future<V2> b) { return new Combiner2<>(a, b); }
                static <V1, V2> Combiner2<V1, V2> modSecond(Future<V2> b, Future<V1> a) { return new Combiner2<>(a, b); }

                static void subsumeAll(Iterable<? extends Future<?>> futures) { for (Future<?> f : futures) f.subsume(); }
                static <V> void modInList(Future<V> a) { subsumeAll(List.of(a)); }
                static int stateOfAll(Iterable<? extends Future<?>> futures) { int s = 0; for (Future<?> f : futures) s += f.state(); return s; }
                static <V> int okReads(Future<V> a) { return stateOfAll(List.of(a)); }

                // knows the pairs, which cannot change; what is in them, it does not know: iterating modifies neither
                static <K, V> int count(Iterator<Pair<K, V>> pairs) { int n = 0; while (pairs.hasNext()) { pairs.next(); ++n; } return n; }
                static <K, V> int okPair(Pair<K, V> p) { return count(List.of(p).iterator()); }
                // knows its elements as T only
                static <T> int countAny(Iterator<T> ts) { int n = 0; while (ts.hasNext()) { ts.next(); ++n; } return n; }
                static <T> int okAny(T t) { return countAny(List.of(t).iterator()); }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                .setModificationViaReachability(true).build()).analyze(ao);
        // the name says what is expected of the first parameter; without the gate, what is modified in a collection is missed
        String expected = System.getenv("KNOWNELEMENTTYPE") != null ? "" : "modFirst, modInList, modSecond";
        assertEquals(expected, ao.stream().filter(i -> i instanceof MethodInfo mi && mi.name().matches("(ok|mod)[A-Z].*"))
                .map(i -> (MethodInfo) i)
                .filter(mi -> mi.name().startsWith("ok") != mi.parameters().getFirst().isUnmodified())
                .map(MethodInfo::name).sorted().collect(Collectors.joining(", ")));
    }
}
