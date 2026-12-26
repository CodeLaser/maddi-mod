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
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * Methods that call each other in a circle, through a call on a call's result, as guava's ImmutableMap.keySet(),
 * createKeySet() and ImmutableBiMap.values() do: nothing in the circle modifies anything, but an entry of the first
 * round, 'values() modifies something this holds', kept all of them modifying.
 */
public class TestCircleOfChainedCalls extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            import com.google.errorprone.annotations.concurrent.LazyInit;
            class X {
                static abstract class Coll {
                    abstract int okSize();
                }
                static class Leaf extends Coll {
                    final int n;
                    Leaf(int n) { this.n = n; }
                    @Override int okSize() { return n; }
                }
                static abstract class M {
                    abstract Coll okCreateKeys();
                    Coll okKeys() { return okCreateKeys(); }
                    abstract Coll okValues();
                    boolean okIsEmpty() { return okKeys().okSize() == 0; }
                }
                static abstract class Bi extends M {
                    abstract Bi okInverse();
                    @Override Coll okValues() { return okInverse().okKeys(); }
                }
                static class RealBi extends Bi {
                    final Bi inverse;
                    final M index;
                    RealBi(Bi inverse, M index) { this.inverse = inverse; this.index = index; }
                    @Override Bi okInverse() { return inverse; }
                    M okIndex() { return index; }
                    @Override Coll okCreateKeys() { return okIsEmpty() ? new Leaf(0) : okIndex().okKeys(); }
                }
                static class View extends Coll {
                    final M m;
                    View(M m) { this.m = m; }
                    M okMap() { return m; }
                    @Override int okSize() { return okMap().okKeys().okSize(); }
                }
                // with type parameters, a key set that holds its map, and an abstract way to the other map
                static abstract class GSet<E> {
                    abstract int okCount();
                    abstract E okAt(int i);
                    abstract boolean okPartial();
                }
                static abstract class GMap<K, V> {
                    @LazyInit private GSet<K> keys;
                    GSet<K> okKeySet() { GSet<K> r = keys; return r == null ? keys = okCreateKeySet() : r; }
                    abstract GSet<K> okCreateKeySet();
                    abstract GSet<V> okValueSet();
                    abstract int okLength();
                    boolean okNone() { return okLength() == 0; }
                }
                static class KeySet<K, V> extends GSet<K> {
                    private final GMap<K, V> map;
                    KeySet(GMap<K, V> map) { this.map = map; }
                    @Override int okCount() { return map.okLength(); }
                    @Override K okAt(int i) { return map.okKeySet().okAt(i); }
                    @Override boolean okPartial() { return true; }
                }
                static abstract class GBi<K, V> extends GMap<K, V> {
                    abstract GBi<V, K> okInv();
                    @Override GSet<V> okValueSet() { return okInv().okKeySet(); }
                }
                static class ArrayMap<K, V> extends GMap<K, V> {
                    final GMap<K, Integer> index;
                    final V[] vs;
                    ArrayMap(GMap<K, Integer> index, V[] vs) { this.index = index; this.vs = vs; }
                    GMap<K, Integer> okKeyToIndex() { return index; }
                    private boolean okFull() { return vs.length == okKeyToIndex().okLength(); }
                    @Override GSet<K> okCreateKeySet() { return okFull() ? okKeyToIndex().okKeySet() : new KeySet<>(this); }
                    @Override GSet<V> okValueSet() { return null; }
                    @Override int okLength() { return okKeyToIndex().okKeySet().okCount(); }
                }
                static class JdkBi<K, V> extends GBi<K, V> {
                    final Map<K, V> fwd;
                    final GBi<V, K> inv;
                    JdkBi(Map<K, V> fwd, GBi<V, K> inv) { this.fwd = fwd; this.inv = inv; }
                    @Override GBi<V, K> okInv() { return inv; }
                    @Override GSet<K> okCreateKeySet() { return new KeySet<>(this); }
                    @Override int okLength() { return fwd.size(); }
                }
                // a captured local and an anonymous class: guava's Sets.CartesianSet, IndexedImmutableSet.createAsList
                static abstract class L<E> { abstract int okLen(); abstract E okGet(int i); }
                static abstract class St<E> {
                    @LazyInit private L<E> asList;
                    L<E> okAsList() { L<E> r = asList; return r == null ? asList = okCreateAsList() : r; }
                    abstract L<E> okCreateAsList();
                    abstract int okCard();
                }
                static abstract class Indexed<E> extends St<E> {
                    abstract E okElement(int i);
                    @Override L<E> okCreateAsList() {
                        return new L<E>() {
                            @Override E okGet(int i) { return Indexed.this.okElement(i); }
                            @Override int okLen() { return Indexed.this.okCard(); }
                        };
                    }
                }
                static class OfList<E> extends Indexed<E> {
                    final L<E> elements;
                    OfList(L<E> elements) { this.elements = elements; }
                    @Override E okElement(int i) { return elements.okGet(i); }
                    @Override int okCard() { return elements.okLen(); }
                }
                static <E> L<L<E>> okAxes(L<St<E>> axes) {
                    return new L<L<E>>() {
                        @Override int okLen() { return axes.okLen(); }
                        @Override L<E> okGet(int i) { return axes.okGet(i).okAsList(); }
                    };
                }
                // must stay modifying: the methods of the anonymous class modify what it captured
                interface Step { int modStep(); }
                static class Steps {
                    final Counter counter = new Counter();
                    Counter okCounter() { return counter; }
                    Step modSteps() { return new Step() { @Override public int modStep() { return okCounter().modNext(); } }; }
                    static Step modCaptured(Counter c) {
                        Counter k = c;
                        return new Step() { @Override public int modStep() { return k.modNext(); } };
                    }
                }
                static class Counter { int c; int modNext() { return ++c; } }
                static class Holder {
                    final List<Counter> counters = new ArrayList<>();
                    Counter okFirst() { return counters.get(0); }
                    int modBump() { return okFirst().modNext(); }
                    int modViaOther(Holder other) { return other.self().modBump(); }
                    Holder self() { return this; }
                    int modSelf() { return self().okFirst().modNext(); }
                }
            }
            """;

    @Language("java")
    private static final String LAZY_INIT = """
            package com.google.errorprone.annotations.concurrent;
            public @interface LazyInit { }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse(Map.of("com.google.errorprone.annotations.concurrent.LazyInit", LAZY_INIT,
                "a.b.X", INPUT), javaInspector.failFast()).parseResult().findType("a.b.X");
        List<Info> ao = prepAnalyzer.doPrimaryTypes(Set.of(X));
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                .setModificationViaReachability(true).build()).analyze(ao);
        // the name says what is expected; modViaOther modifies its argument
        String wrong = ao.stream().filter(i -> i instanceof MethodInfo mi && mi.name().matches("(ok|mod)[A-Z].*"))
                .map(i -> (MethodInfo) i)
                .filter(mi -> (mi.name().startsWith("ok")) != (mi.parameters().isEmpty() ? mi.isNonModifying()
                        : mi.parameters().getFirst().isUnmodified()))
                .map(MethodInfo::fullyQualifiedName).sorted().collect(Collectors.joining("\n"));
        assertEquals("", wrong);
    }
}
