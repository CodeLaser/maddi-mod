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

package io.codelaser.maddi.modification.link.vf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.impl.LinkComputerImpl;

/**
 * Stage 6 of docs/design/virtual-identity-plan.md: the name census as a regression check. A virtual field or
 * container is named by its position, so two unequal ones never print alike. The input gathers the shapes that
 * confused names before: the contents of K and V bound to one type, containers of containers, rows of arrays, a
 * map's components re-owned through entries and streams, varargs, a subtype binding its supertype's parameters,
 * and three type parameters.
 */
public class TestVirtualNameUnicity extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            import java.util.function.*;
            import java.util.stream.*;
            public class X<K, V> {
                interface Table<R, C, W> {
                    W get(R r, C c);
                    Map<C, W> row(R r);
                    Map<R, Map<C, W>> rowMap();
                    W put(R r, C c, W w);
                }
                static class Pair<A, B> { A a; B b; Pair(A a, B b) { this.a = a; this.b = b; } }
                static class StringPair extends Pair<String, String> { StringPair(String x, String y) { super(x, y); } }
                static class Holder<T> implements Iterable<T> {
                    private final List<T> list = new ArrayList<>();
                    public Iterator<T> iterator() { return list.iterator(); }
                    void add(T t) { list.add(t); }
                }

                private final Map<K, V> map = new HashMap<>();
                private final Map<String, String> strings = new HashMap<>();
                private final Map<String, List<Integer>> nested = new HashMap<>();
                private final String[][] grid = new String[3][3];
                private final List<Map.Entry<K, V>> entries = new ArrayList<>();

                Map<V, K> swap() {
                    Map<V, K> result = new HashMap<>();
                    for (Map.Entry<K, V> e : map.entrySet()) result.put(e.getValue(), e.getKey());
                    return result;
                }
                Map<String, String> swapStrings() {
                    return strings.entrySet().stream().collect(Collectors.toMap(Map.Entry::getValue, Map.Entry::getKey));
                }
                List<String> keysAndValues() {
                    List<String> out = new ArrayList<>(strings.keySet());
                    out.addAll(strings.values());
                    return out;
                }
                List<Integer> flatten() {
                    return nested.values().stream().flatMap(List::stream).toList();
                }
                String[] row(int i) { return grid[i]; }
                List<String> cells() {
                    List<String> out = new ArrayList<>();
                    for (String[] r : grid) out.addAll(Arrays.asList(r));
                    return out;
                }
                void addAll(K k, V... vs) {
                    for (V v : vs) { map.put(k, v); entries.add(Map.entry(k, v)); }
                }
                Set<K> keys() { return map.keySet(); }
                Collection<V> values() { return map.values(); }
                Optional<V> first() { return entries.stream().map(Map.Entry::getValue).findFirst(); }
                StringPair pair(String x, String y) { return new StringPair(x, y); }
                String a(StringPair p) { return p.a; }
                <T> Holder<T> holder(List<T> ts) {
                    Holder<T> h = new Holder<>();
                    ts.forEach(h::add);
                    return h;
                }
                <R, C, W> Map<C, W> row(Table<R, C, W> t, R r) { return t.row(r); }
                <R, C, W> W put(Table<R, C, W> t, R r, C c, W w) { return t.put(r, c, w); }
                Function<K, V> lookup() { return map::get; }
                BiFunction<String, String, String> concat() { return (s, t) -> strings.getOrDefault(s, t); }
            }
            """;

    @DisplayName("two unequal virtual fields or containers never share a name")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        prepWork(X);
        new LinkComputerImpl(javaInspector).doPrimaryType(X);

        assertTrue(CanonicalVirtuals.size(runtime) > 20, "not vacuous: the analysis made virtual fields");
        List<String> shared = CanonicalVirtuals.sharedNames(runtime);
        assertEquals(List.of(), shared);
    }
}
