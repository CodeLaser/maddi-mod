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
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * CodeLaser/maddi-mod#312: the receiver rule of #178 asks the receiver type's own override of a non-modifying library
 * method. An override that calls {@code super.m()}, or that passes {@code this} to a helper calling {@code m}, asked for
 * its own verdict: undecided counted as modifying, and it confirmed itself. An override that does modify still counts.
 */
public class TestOverrideAsksItself extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            class X {
                static class SuperCall<K, V> extends AbstractMap.SimpleImmutableEntry<K, V> {
                    SuperCall(K k, V v) { super(k, v); }
                    @Override public K getKey() { return super.getKey(); }
                }
                static class CountingSuper<K, V> extends AbstractMap.SimpleImmutableEntry<K, V> {
                    private int count;
                    CountingSuper(K k, V v) { super(k, v); }
                    @Override public K getKey() { count++; return super.getKey(); }
                    K other() { return super.getKey(); }
                    K own() { return getKey(); }
                }
                static class ByHelper<K, V> extends AbstractMap.SimpleImmutableEntry<K, V> {
                    ByHelper(K k, V v) { super(k, v); }
                    @Override public K getKey() { return helper(this); }
                }
                static class CountingByHelper<K, V> extends AbstractMap.SimpleImmutableEntry<K, V> {
                    private int count;
                    CountingByHelper(K k, V v) { super(k, v); }
                    @Override public K getKey() { count++; return null; }
                    K viaHelper() { return helper(this); }
                }
                static <K, V> K helper(Map.Entry<K, V> entry) { return entry.getKey(); }
                static Object useSuperCall(SuperCall<String, String> s) { return s.getKey(); }
                static Object useCounting(CountingSuper<String, String> c) { return c.getKey(); }
                static Object useCountingLocal(CountingSuper<String, String> c) {
                    Map.Entry<String, String> e = c;
                    return e.getKey();
                }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(true).setFinishPessimistically(true)
                .build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String type : List.of("SuperCall", "CountingSuper", "ByHelper", "CountingByHelper")) {
            for (MethodInfo m : X.findSubType(type).methods()) {
                sb.append(type).append('.').append(m.name()).append(" nonModifying=").append(m.isNonModifying())
                        .append('\n');
            }
        }
        for (String name : List.of("useSuperCall", "useCounting", "useCountingLocal")) {
            sb.append(name).append(" unmodified=")
                    .append(X.findUniqueMethod(name, 1).parameters().getFirst().isUnmodified()).append('\n');
        }
        assertEquals("""
                SuperCall.getKey nonModifying=true
                CountingSuper.getKey nonModifying=false
                CountingSuper.other nonModifying=true
                CountingSuper.own nonModifying=false
                ByHelper.getKey nonModifying=true
                CountingByHelper.getKey nonModifying=false
                CountingByHelper.viaHelper nonModifying=false
                useSuperCall unmodified=true
                useCounting unmodified=false
                useCountingLocal unmodified=false
                """, sb.toString());
    }
}
