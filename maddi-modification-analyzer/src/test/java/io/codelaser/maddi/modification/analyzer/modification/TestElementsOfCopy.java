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
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * CodeLaser/maddi-mod#347: a called method that modifies the elements of a copy, or of a wrapper, modifies those of the
 * collection it was made from. Opt-in ELEMENTSOFCOPY.
 */
public class TestElementsOfCopy extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            import java.util.function.*;
            class X {
                static class F { int i; void sub() { i = 3; } int get() { return i; } }
                static void all(Iterable<? extends F> fs) { for (F f : fs) f.sub(); }
                static int read(Iterable<? extends F> fs) { int s = 0; for (F f : fs) s += f.get(); return s; }
                static void clear(List<F> fs) { fs.clear(); }
                static <T> void onlyT(List<T> ts) { ts.clear(); }
                static <T> Iterable<T> named(Iterable<T> it) {
                    return new Iterable<>() { @Override public Iterator<T> iterator() { return it.iterator(); } };
                }
                static final class Holder {
                    private final List<F> fs;
                    Holder(List<F> fs) { this.fs = fs; for (F f : fs) f.sub(); }
                }
                // stored in a field, the elements are modified by another method: guava's Futures.allAsList
                static class Base {
                    private final List<F> fs;
                    Base(List<F> fs) { this.fs = fs; }
                    final void init() { for (F f : fs) f.sub(); }
                }
                static final class Sub extends Base { Sub(List<F> fs) { super(fs); init(); } }
                static final class Clears {
                    private final List<F> fs;
                    Clears(List<F> fs) { this.fs = fs; }
                    void empty() { fs.clear(); }
                }
                // a 'new' that only stores the list does not modify it (#218)
                static Base okOnlyStoredDirect(List<F> a) { return new Base(a); }
                static Base okOnlyStored(List<F> a) { return new Base(new ArrayList<>(a)); }
                static Base modStoredSuper(List<F> a) { return new Sub(new ArrayList<>(a)); }
                static Base modStoredSuperDirect(List<F> a) { return new Sub(a); }
                static final class Own {
                    private final List<F> fs;
                    Own(List<F> fs) { this.fs = fs; init(); }
                    private void init() { for (F f : fs) f.sub(); }
                }
                static Own modOwnDirect(List<F> a) { return new Own(a); }
                static Own modOwn(List<F> a) { return new Own(new ArrayList<>(a)); }
                static Base modStoredArray(F[] a) { return new Sub(Arrays.asList(a)); }
                static Clears okStoredClears(List<F> a) { return new Clears(new ArrayList<>(a)); }
                // a container that knows its elements as E only: what feed() does to those of one Store says nothing about
                // another's (guava's ImmutableList, vavr's Queue)
                static final class Store<E> {
                    private final List<E> es;
                    Store(List<E> es) { es.remove(null); this.es = es; }
                    void feed(Consumer<Object> sink) { for (E e : es) sink.accept(e); }
                }
                static Store<F> okStore(List<F> a) { return new Store<>(new ArrayList<>(a)); }
                static Store<F> okStoreElement(F a) { List<F> l = new ArrayList<>(); l.add(a); return new Store<>(l); }
                // ... nor when it knows them as Object only (guava's RegularImmutableSet.EMPTY)
                static final class Seen {
                    private final List<Object> os;
                    Seen(List<Object> os) { os.remove(null); this.os = os; }
                    void feed(Consumer<Object> sink) { for (Object o : os) sink.accept(o); }
                }
                static Seen okSeenElement(F a) { List<Object> l = new ArrayList<>(); l.add(a); return new Seen(l); }
                // ... and what cannot be modified does not make it known (fernflower's VBStyleCollection.map)
                static final class Keyed<K> {
                    private final Map<K, Integer> ks;
                    Keyed(Map<K, Integer> ks) { ks.remove(null); this.ks = ks; }
                    Keyed<K> copy() { return new Keyed<>(new HashMap<>(ks)); }
                }
                static void changeOne(Keyed<F> one) { for (F f : one.ks.keySet()) f.sub(); }
                static Keyed<F> okKeyedCopy(Keyed<F> a) { return a.copy(); }
                static Keyed<F> okKeyed(Map<F, Integer> a) { return new Keyed<>(new HashMap<>(a)); }
                static Keyed<F> okKeyedElement(F a) { Map<F, Integer> m = new HashMap<>(); m.put(a, 1); return new Keyed<>(m); }
                static final class OwnKeys {
                    private final Map<F, Integer> ks;
                    OwnKeys(Map<F, Integer> ks) { this.ks = ks; init(); }
                    private void init() { for (F f : ks.keySet()) f.sub(); }
                }
                static OwnKeys modOwnKeys(Map<F, Integer> a) { return new OwnKeys(new HashMap<>(a)); }
                static <E> void change(Iterable<? extends E> es) { for (E e : es) ((F) e).sub(); }
                static void okStrings(String[] a) { change(Arrays.asList(a)); }
                static void modDirect(List<F> a) { all(a); }
                static void modLoop(List<F> a) { List<F> n = new ArrayList<>(a); for (F f : n) f.sub(); }
                static void modCopy(List<F> a) { all(new ArrayList<>(a)); }
                static void modCopyLocal(List<F> a) { List<F> n = new ArrayList<>(a); all(n); }
                static void modCopyOf(List<F> a) { all(List.copyOf(a)); }
                static void modCopyOfList(List<F> a) { List<List<F>> l = List.of(a); for (List<F> k : l) all(new ArrayList<>(k)); }
                // lists of lists: without a copy, with one, and with the lists in a parameter or a local
                static void modListsDirect(List<List<F>> ls) { for (List<F> k : ls) all(k); }
                static void modLists(List<List<F>> ls) { for (List<F> k : ls) all(new ArrayList<>(k)); }
                static void modListsLocal(List<List<F>> ls) { for (List<F> k : ls) { List<F> n = new ArrayList<>(k); all(n); } }
                static void modListsGet(List<List<F>> ls) { all(new ArrayList<>(ls.get(0))); }
                static void modInListDirect(List<F> a) { List<List<F>> l = List.of(a); for (List<F> k : l) all(k); }
                static void modInListLoop(List<F> a) { List<List<F>> l = List.of(a); for (List<F> k : l) for (F f : k) f.sub(); }
                static void modInListClear(List<F> a) { List<List<F>> l = List.of(a); for (List<F> k : l) k.clear(); }
                static void okInListRead(List<F> a) { List<List<F>> l = List.of(a); for (List<F> k : l) read(k); }
                static void okInListOther(List<F> a, F b) { Map<F, List<F>> m = new HashMap<>(); m.put(b, a); for (F f : m.keySet()) f.sub(); }
                static void okListsClear(List<List<F>> ls) { for (List<F> k : ls) clear(new ArrayList<>(k)); }
                static void okListsRead(List<List<F>> ls) { for (List<F> k : ls) read(new ArrayList<>(k)); }
                static void modNamed(List<F> a) { all(named(a)); }
                static void modNamedLocal(List<F> a) { Iterable<F> n = named(a); all(n); }
                static void modAddAll(List<F> a) { List<F> n = new ArrayList<>(); n.addAll(a); all(n); }
                static void modValues(Map<String, F> a) { all(new ArrayList<>(a.values())); }
                static Holder modConstructor(List<F> a) { return new Holder(new ArrayList<>(a)); }
                static void modArray(F[] a) { all(Arrays.asList(a)); }
                static void modElement(F a) { all(List.of(a)); }
                static void modElementCopy(F a) { List<F> l = List.of(a); all(new ArrayList<>(l)); }
                static void modElementCopyLocal(F a) { List<F> l = List.of(a); List<F> n = new ArrayList<>(l); all(n); }
                static void modElementNamed(F a) { List<F> l = List.of(a); all(named(l)); }
                static void okElementRead(F a) { List<F> l = List.of(a); read(new ArrayList<>(l)); }
                static void okElementClear(F a) { List<F> l = List.of(a); clear(new ArrayList<>(l)); }
                static void okClear(List<F> a) { clear(new ArrayList<>(a)); }
                static void okClearLocal(List<F> a) { List<F> n = new ArrayList<>(a); clear(n); }
                static void okOnlyT(List<F> a) { onlyT(new ArrayList<>(a)); }
                static void okRead(List<F> a) { read(new ArrayList<>(a)); }
                static void okSize(List<F> a) { List<F> n = new ArrayList<>(a.size()); all(n); }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                .setModificationViaReachability(true).build()).analyze(ao);
        String wrong = X.methods().stream().filter(m -> m.name().matches("(ok|mod)[A-Z].*"))
                .filter(m -> m.name().startsWith("ok") != m.parameters().getFirst().isUnmodified())
                .map(MethodInfo::name).sorted().collect(Collectors.joining(", "));
        // a copy of a local, made in the call, needs ARGUMENTLOCALS: the argument's links leave the local out otherwise.
        // A list put in a list and taken out again needs NESTEDCOELEMENT, with or without a copy.
        boolean on = Gate.isSet("ELEMENTSOFCOPY");
        boolean locals = on && Gate.isSet("ARGUMENTLOCALS");
        boolean nested = Gate.isSet("NESTEDCOELEMENT");
        List<String> expected = new java.util.ArrayList<>();
        if (!locals || !nested) expected.add("modCopyOfList");
        if (!locals) expected.addAll(List.of("modElementCopy", "modElementNamed", "modLists", "modListsGet"));
        if (!nested) expected.addAll(List.of("modInListClear", "modInListDirect", "modInListLoop"));
        if (!on) expected.addAll(List.of("modAddAll", "modArray", "modConstructor", "modCopy", "modCopyLocal", "modCopyOf",
                "modElementCopyLocal", "modListsLocal", "modNamed", "modNamedLocal", "modOwn", "modOwnKeys", "modStoredArray",
                "modStoredSuper", "modValues"));
        assertEquals(expected.stream().sorted().collect(Collectors.joining(", ")), wrong);
    }
}
