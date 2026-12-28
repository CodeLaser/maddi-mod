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
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * CodeLaser/maddi-mod#319: a type that hands out a shared constant of a subtype, as guava's Cut does, is immutable when
 * nothing else is wrong with it.
 */
public class TestSelfSharing extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            class X {
                static abstract class Cut<C extends Comparable> implements Comparable<Cut<C>>, Check<C> {
                    @Override public boolean apply(C c) { return endpoint.compareTo(c) < 0; }
                    final C endpoint;
                    Cut(C e) { endpoint = e; }
                    C endpoint() { return endpoint; }
                    static <C extends Comparable> Cut<C> all() { return (Cut<C>) All.INSTANCE; }
                    abstract Cut<C> cp();
                    @Override public int compareTo(Cut<C> that) { return endpoint.compareTo(that.endpoint); }
                    @Override public boolean equals(Object o) { return o instanceof Cut<?> c && compareTo((Cut<C>) c) == 0; }
                }
                static final class Above<C extends Comparable> extends Cut<C> {
                    Above(C e) { super(e); }
                    Cut<C> cp() { return endpoint == null ? Cut.all() : this; }
                }
                static final class All extends Cut<Comparable<?>> {
                    static final All INSTANCE = new All();
                    All() { super(""); }
                    Cut<Comparable<?>> cp() { throw new IllegalStateException(); }
                }
                // an interface that another class implements with a modifying method: not held against Cut
                interface Check<T> { boolean apply(T t); }
                static final class Counting implements Check<String> {
                    private int count;
                    @Override public boolean apply(String s) { return ++count > 3; }
                }
                static final class Range<C extends Comparable> {
                    static final Range<Comparable> ALL = new Range<>(Cut.all(), Cut.all());
                    final Cut<C> lower;
                    final Cut<C> upper;
                    Range(Cut<C> lower, Cut<C> upper) { this.lower = lower; this.upper = upper; }
                    Cut<C> lower() { return lower; }
                    static <C extends Comparable> Range<C> all() { return (Range<C>) (Range) ALL; }
                    Range<C> canonical() { return lower == upper ? Range.all() : this; }
                }
                // the same shape, with something wrong in one of the types: a list handed out; a mutable constant
                static abstract class List1 {
                    final List<String> list;
                    List1(List<String> list) { this.list = list; }
                    static List1 none() { return None1.INSTANCE; }
                    abstract List1 cp();
                    List<String> list() { return list; }
                }
                static final class Some1 extends List1 {
                    Some1(List<String> l) { super(l); }
                    List1 cp() { return list == null ? List1.none() : this; }
                }
                static final class None1 extends List1 {
                    static final None1 INSTANCE = new None1();
                    None1() { super(new ArrayList<>()); }
                    List1 cp() { return this; }
                }
                static abstract class Count2 {
                    static Count2 none() { return None2.INSTANCE; }
                    abstract Count2 cp();
                }
                static final class Some2 extends Count2 {
                    Count2 cp() { return hashCode() == 3 ? Count2.none() : this; }
                }
                static final class None2 extends Count2 {
                    static final None2 INSTANCE = new None2();
                    private int count;
                    void inc() { ++count; }
                    Count2 cp() { return this; }
                }
                static final class Registry {
                    private static final Registry INSTANCE = new Registry();
                    private final Map<String, String> map = new HashMap<>();
                    static Registry get() { return INSTANCE; }
                    void put(String k) { map.put(k, k); }
                }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                .setModificationViaReachability(true).build()).analyze(ao);
        assertEquals("""
                Above @Immutable(hc=true)
                All @Immutable(hc=true)
                Check @FinalFields
                Count2 @FinalFields
                Counting @Mutable
                Cut @Immutable(hc=true)
                List1 @FinalFields
                None1 @FinalFields
                None2 @Mutable
                Range @Immutable(hc=true)
                Registry @FinalFields
                Some1 @FinalFields
                Some2 @FinalFields""", X.subTypes().stream()
                .map(t -> t.simpleName() + " " + t.analysis().getOrNull(PropertyImpl.IMMUTABLE_TYPE,
                        ValueImpl.ImmutableImpl.class)).sorted().collect(Collectors.joining("\n")));
        assertEquals("@Dependent @Dependent", X.findSubType("Registry").findUniqueMethod("get", 0).analysis()
                .getOrNull(PropertyImpl.INDEPENDENT_METHOD, ValueImpl.IndependentImpl.class) + " "
                + X.findSubType("Count2").findUniqueMethod("none", 0).analysis()
                .getOrNull(PropertyImpl.INDEPENDENT_METHOD, ValueImpl.IndependentImpl.class));
    }
}
