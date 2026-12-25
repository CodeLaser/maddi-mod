package io.codelaser.maddi.modification.link.impl;

import java.util.stream.Stream;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CodeLaser/maddi-mod#285, opt-out NOCREATEDASSIGNEDONLY: a summary leaves out the links to created objects that do not say who is one.
 * They stay where such an object is all that connects two: Guava's RegularContiguousSet.headSetImpl(toElement).
 */
public class TestCreatedAssignedOnly extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package PACKAGE;
            class X {
                static class Cut<C> { final C endpoint; Cut(C c) { this.endpoint = c; } }
                static class Range<C> { final Cut<C> lower; final Cut<C> upper; Range(Cut<C> l, Cut<C> u) { this.lower = l; this.upper = u; } }
                static class CSet<C> { final Range<C> r; CSet(Range<C> r) { this.r = r; } }
                static class Reg<C> extends CSet<C> { Reg(Range<C> r) { super(r); } }
                static <C> Range<C> upTo(C e) { return new Range<>(null, new Cut<>(e)); }
                static <C> CSet<C> create(Range<C> q) { return new Reg<C>(q); }
                static <C> CSet<C> head(C to) { return create(upTo(to)); }
            }
            """;

    // after vavr's LinkedHashMap.put
    @Language("java")
    private static final String PUT = """
            package PACKAGE; class X {
                static final class Tup<A, B> { final A _1; final B _2; Tup(A a, B b) { this._1 = a; this._2 = b; } }
                static <A, B> Tup<A, B> tup(A a, B b) { return new Tup<>(a, b); }
                interface Li<T> { T head(); Li<T> tail(); boolean isEmpty(); static <T> Li<T> empty() { return (Li<T>) Nil.INSTANCE; }
                  default Li<T> prepend(T t) { return new Cons<>(t, this); }
                  default Li<T> replace(T cur, T neu) { Li<T> pre = empty(); Li<T> tail = this; boolean found = false;
                    while (!found && !tail.isEmpty()) { final T h = tail.head(); if (h.equals(cur)) { found = true; } else { pre = pre.prepend(h); } tail = tail.tail(); }
                    if (!found) { return this; } Li<T> result = tail.prepend(neu);
                    for (Li<T> l = pre; !l.isEmpty(); l = l.tail()) { result = result.prepend(l.head()); } return result; } }
                static final class Cons<T> implements Li<T> { private final T head; private final Li<T> tail; Cons(T h, Li<T> t) { this.head = h; this.tail = t; }
                  public T head() { return head; } public Li<T> tail() { return tail; } public boolean isEmpty() { return false; } }
                static final class Nil<T> implements Li<T> { private static final Nil<?> INSTANCE = new Nil<>();
                  public T head() { throw new RuntimeException(); } public Li<T> tail() { throw new RuntimeException(); } public boolean isEmpty() { return true; } }
                static final class Qu<T> { private static final Qu<?> EMPTY = new Qu<>(Li.empty(), Li.empty()); private final Li<T> front; private final Li<T> rear;
                  Qu(Li<T> f, Li<T> r) { this.front = f.isEmpty() ? r : f; this.rear = f.isEmpty() ? f : r; } boolean isEmpty() { return front.isEmpty(); }
                  Qu<T> enqueue(T t) { return new Qu<>(front, rear.prepend(t)); }
                  Qu<T> append(T t) { return enqueue(t); }
                  static <T> Qu<T> empty() { return (Qu<T>) EMPTY; }
                  Qu<T> replace(T cur, T neu) { final Li<T> nf = front.replace(cur, neu); final Li<T> nr = rear.replace(cur, neu); return nf.isEmpty() ? empty() : nf == front && nr == rear ? this : new Qu<>(nf, nr); } }
                static class HM<K, V> { final Li<Tup<K, V>> es; HM(Li<Tup<K, V>> es) { this.es = es; } V get(K k) { return es.isEmpty() ? null : es.head()._2; } HM<K, V> hput(K k, V v) { return new HM<>(es.prepend(new Tup<>(k, v))); } }
                static class LHM<K, V> { private static final LHM<?, ?> EMPTY = new LHM<>(null, null); final Qu<Tup<K, V>> list; final HM<K, V> map; LHM(Qu<Tup<K, V>> l, HM<K, V> m) { this.list = l; this.map = m; }
                  static <K, V> LHM<K, V> wrap(Qu<Tup<K, V>> l, HM<K, V> m) { return l.isEmpty() ? (LHM<K, V>) EMPTY : new LHM<>(l, m); }
                  LHM<K, V> put(K key, V value) { final Qu<Tup<K, V>> nl; V cur = map.get(key); if (cur != null) { nl = list.replace(tup(key, cur), tup(key, value)); } else { nl = list.append(tup(key, value)); } HM<K, V> nm = map.hput(key, value); return wrap(nl, nm); } } }
            """;

    private final boolean before = ExportCollapse.CREATED_ASSIGNED_ONLY;

    @AfterEach
    public void reset() {
        ExportCollapse.CREATED_ASSIGNED_ONLY = before;
    }

    private String head(String pkg, boolean on) {
        return links(pkg, on, INPUT, "X", "head", 1, 3);
    }

    private String links(String pkg, boolean on, String input, String type, String method, int parameters, int rounds) {
        ExportCollapse.CREATED_ASSIGNED_ONLY = on;
        TypeInfo X = javaInspector.parse(pkg + ".X", input.replace("PACKAGE", pkg));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        LinkComputerImpl linkComputer = new LinkComputerImpl(javaInspector,
                new LinkComputer.Options.Builder().setTrackObjectCreations(true).build());
        // rounds: a caller needs the summaries of its callees
        for (int i = 0; i < rounds; i++) {
            Stream.concat(X.recursiveSubTypeStream(), Stream.of(X)).distinct()
                    .flatMap(TypeInfo::constructorAndMethodStream)
                    .forEach(m -> m.analysis().overwrite(MethodLinkedVariablesImpl.METHOD_LINKS, linkComputer.doMethod(m)));
        }
        return String.valueOf(X.recursiveSubTypeStream()
                .filter(ti -> type.equals(ti.simpleName())).findFirst().orElse(X).findUniqueMethod(method, parameters).analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                MethodLinkedVariablesImpl.class));
    }

    @DisplayName("the argument in the Cut in the Range in the result")
    @Test
    public void test() {
        String off = head("a.off", false);
        assertTrue(off.startsWith("[0:to≤oc:"), off);
        String on = head("a.on", true);
        // through the Cut only: stays, on both sides
        assertTrue(on.startsWith("[0:to≤oc:"), on);
        assertTrue(on.contains("head.r.upper←oc:"), on);
        // the lower bound has nothing to do with the argument
        assertTrue(off.contains("head.r.lower≤oc:"), off);
        assertFalse(on.contains("head.r.lower≤oc:"), on);
    }

    @DisplayName("the parameter in a created object that the result contains")
    @Test
    public void testThroughPart() {
        String off = links("b.off", false, PUT, "LHM", "put", 2, 6);
        assertTrue(off.contains("0:key≤put.list") || off.contains("≥0:key"), off);
        String on = links("b.on", true, PUT, "LHM", "put", 2, 6);
        assertTrue(on.contains("put.list≥0:key"), on);
        assertTrue(on.contains("put.list≥1:value"), on);
        // the longest name of the result only
        assertFalse(on.contains("put≥0:key"), on);
    }
}
