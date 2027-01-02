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
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * CodeLaser/maddi-mod#349: a container hands an object that it only stores, a value of a type parameter, to a function of
 * its caller. That modifies nothing in the container's method; a caller whose function modifies the object modifies the
 * container (the book's §080). Opt-out NOSTOREDTOFUNCTION, in ShadowModificationPass and MethodModification: nothing is too cautious
 * ("ok.."), nothing is missed ("mod..").
 */
public class TestStoredObjectToFunction extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            import java.util.function.*;
            class X {
                static final class Box<T> {
                    private final T t;
                    Box(T t) { this.t = t; }
                    T okGet() { return t; }
                    <U> U okDirect(Function<? super T, ? extends U> f) { return f.apply(t); }
                    <U> U okGetter(Function<? super T, ? extends U> f) { return f.apply(okGet()); }
                }
                static final class Projection<T> {
                    private final Box<T> box;
                    Projection(Box<T> box) { this.box = box; }
                    <U> U okOfBox(Function<? super T, ? extends U> f) { return f.apply(box.okGet()); }
                    <U> U okOfBoxField(Function<? super T, ? extends U> f) { return f.apply(box.t); }
                }
                interface Either<L> { L okLeft(); boolean okIsLeft(); }
                static final class Left<L> implements Either<L> {
                    private final L value;
                    Left(L value) { this.value = value; }
                    @Override public L okLeft() { return value; }
                    @Override public boolean okIsLeft() { return true; }
                }
                static final class Right<L> implements Either<L> {
                    @Override public L okLeft() { throw new NoSuchElementException(); }
                    @Override public boolean okIsLeft() { return false; }
                }
                static final class LeftProjection<L> {
                    private final Either<L> either;
                    LeftProjection(Either<L> either) { this.either = either; }
                    void okPeek(Consumer<? super L> f) { if (either.okIsLeft()) f.accept(either.okLeft()); }
                    <U> U okMap(Function<? super L, ? extends U> f) { return f.apply(either.okLeft()); }
                    boolean okTest(Predicate<? super L> f) { return f.test(either.okLeft()); }
                }
                static final class Elements<E> {
                    private final List<E> list;
                    Elements(List<E> list) { this.list = List.copyOf(list); }
                    void okEntry(ObjIntConsumer<? super E> f) { f.accept(list.get(0), 1); }
                    void okLoop(Consumer<? super E> f) { for (E e : list) f.accept(e); }
                }
                // a lambda, or a library method, in between
                static final class Vec<T> {
                    private final List<T> list;
                    Vec(List<T> list) { this.list = List.copyOf(list); }
                    Vec<T> okFilter(Predicate<? super T> p) { List<T> r = new ArrayList<>(); for (T t : list) if (p.test(t)) r.add(t); return new Vec<>(r); }
                    <U> Vec<T> okDistinctBy(Function<? super T, ? extends U> f) { Set<U> seen = new HashSet<>(); return okFilter(t -> seen.add(f.apply(t))); }
                    Vec<T> okDistinct() { Set<T> seen = new HashSet<>(); return okFilter(t -> seen.add(t)); }
                }
                static void modDistinctBy(Vec<StringBuilder> b) { b.okDistinctBy(s -> s.append("x")); }
                static void okReadDistinctBy(Vec<StringBuilder> b) { b.okDistinctBy(s -> s.length()); }
                static void modFilter(Vec<StringBuilder> b) { b.okFilter(s -> s.append("x").isEmpty()); }
                static final class Lib<T> {
                    private final List<T> list;
                    Lib(List<T> list) { this.list = List.copyOf(list); }
                    void okLib(Consumer<? super T> f) { list.forEach(f); }
                }
                static void modLib(Lib<StringBuilder> b) { b.okLib(s -> s.append("x")); }
                static void okReadLib(Lib<StringBuilder> b) { b.okLib(s -> s.length()); }
                static <T> void eachLambda(List<T> l, Consumer<? super T> f) { l.forEach(t -> f.accept(t)); }
                static void modEachLambda(List<StringBuilder> b) { eachLambda(b, s -> s.append("x")); }
                static void okReadEachLambda(List<StringBuilder> b) { eachLambda(b, s -> s.length()); }
                // the callers: the function does modify the stored object, or only reads it
                static void modDirect(Box<StringBuilder> b) { b.okDirect(s -> s.append("x")); }
                static void modGetter(Box<StringBuilder> b) { b.okGetter(s -> s.append("x")); }
                static void modOfBox(Projection<StringBuilder> b) { b.okOfBox(s -> s.append("x")); }
                static void modPeek(LeftProjection<StringBuilder> b) { b.okPeek(s -> s.append("x")); }
                static void modMap(LeftProjection<StringBuilder> b) { b.okMap(s -> s.append("x")); }
                static int okReadMap(LeftProjection<StringBuilder> b) { return b.okMap(s -> s.length()); }
                static void modMapReference(LeftProjection<StringBuilder> b) { b.okMap(StringBuilder::reverse); }
                static void modEntry(Elements<StringBuilder> b) { b.okEntry((s, i) -> s.append("x")); }
                static void modLoop(Elements<StringBuilder> b) { b.okLoop(s -> s.append("x")); }
                static void modList(List<StringBuilder> b) { b.forEach(s -> s.append("x")); }
                static void modOptional(Optional<StringBuilder> b) { b.ifPresent(s -> s.append("x")); }
                static void modTaken(Box<StringBuilder> b) { b.okGet().append("x"); }
                // a parameter of the method instead of a field
                static <T> void applyTo(Either<T> e, Consumer<? super T> f) { f.accept(e.okLeft()); }
                static void modApplyTo(Either<StringBuilder> b) { applyTo(b, s -> s.append("x")); }
                static <T> void each(List<T> l, Consumer<? super T> f) { for (T t : l) f.accept(t); }
                static void modEach(List<StringBuilder> b) { each(b, s -> s.append("x")); }
                static void modTwice(Elements<StringBuilder> b) { twice(b, s -> s.append("x")); }
                static <T> void twice(Elements<T> e, Consumer<? super T> f) { e.okLoop(f); e.okLoop(f); }
                static <T> void onLibrary(List<T> l, Consumer<? super T> f) { l.forEach(f); }
                static void modOnLibrary(List<StringBuilder> b) { onLibrary(b, s -> s.append("x")); }
                static void okReadOnLibrary(List<StringBuilder> b) { onLibrary(b, s -> s.length()); }
                static void okReadTwice(Elements<StringBuilder> b) { twice(b, s -> s.length()); }
                static void okReadDirect(Box<StringBuilder> b) { b.okDirect(s -> s.length()); }
                static void okReadPeek(LeftProjection<StringBuilder> b) { b.okPeek(s -> s.length()); }
                static void okReadLoop(Elements<StringBuilder> b) { b.okLoop(s -> s.length()); }
                static void okReadList(List<StringBuilder> b) { b.forEach(s -> s.length()); }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                .setModificationViaReachability(true).build()).analyze(ao);
        String wrong = ao.stream().filter(i -> i instanceof MethodInfo mi && mi.name().startsWith("ok"))
                .map(i -> (MethodInfo) i).filter(m -> m.isStatic() ? m.parameters().getFirst().isModified() : m.isModifying())
                .map(m -> m.typeInfo().simpleName() + "." + m.name()).sorted().collect(Collectors.joining(", "));
        String missed = ao.stream().filter(i -> i instanceof MethodInfo mi && mi.name().startsWith("mod"))
                .map(i -> (MethodInfo) i).filter(m -> m.parameters().getFirst().isUnmodified())
                .map(MethodInfo::name).sorted().collect(Collectors.joining(", "));
        String types = X.subTypes().stream().map(t -> t.simpleName() + " " + t.analysis()
                .getOrNull(PropertyImpl.IMMUTABLE_TYPE, ValueImpl.ImmutableImpl.class)).collect(Collectors.joining(", "));
        boolean on = !Gate.isSet("NOSTOREDTOFUNCTION");
        String type = on ? "@Immutable(hc=true)" : "@FinalFields";
        assertEquals((on ? "cautious:  | missed: "
                : "cautious: Elements.okEntry, Elements.okLoop, LeftProjection.okMap, LeftProjection.okPeek, X.okReadEachLambda,"
                  + " X.okReadLoop, X.okReadMap, X.okReadPeek, X.okReadTwice"
                  + " | missed: modDirect, modDistinctBy, modFilter, modGetter, modOfBox, modOnLibrary")
                     + " | Box @Immutable(hc=true), Either @Immutable(hc=true), Elements " + type + ", Left @Immutable(hc=true),"
                     + " LeftProjection " + type + ", Lib " + type + ", Projection @Immutable(hc=true), Right @Immutable,"
                     + " Vec @Immutable(hc=true)", "cautious: " + wrong + " | missed: " + missed + " | " + types);
    }
}
