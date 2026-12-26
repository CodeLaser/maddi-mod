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
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * A class that implements a functional interface of a library is judged by its own implementation, not by what any other
 * implementation may do (CodeLaser/maddi-mod#320).
 */
@EnabledIfEnvironmentVariable(named = "LIBRARYFUNCTIONWALK", matches = ".+")
public class TestLibraryFunctionWalk extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            import java.util.function.*;
            class X {
                static final class AddOne implements Function<Integer, Integer> {
                    @Override public Integer apply(Integer i) { return i + 1; }
                }
                static final class Counter implements Function<Integer, Integer> {
                    private int n;
                    @Override public Integer apply(Integer i) { return i + (++n); }
                }
                // the field is final, only the method is wrong
                static final class Remember implements Predicate<String> {
                    private final Set<String> seen = new HashSet<>();
                    @Override public boolean test(String s) { return seen.add(s); }
                }
                // through a source interface, as guava's Range
                interface Check<T> extends Predicate<T> {
                    boolean apply(T t);
                    @Override default boolean test(T t) { return apply(t); }
                }
                static final class Above implements Check<Integer> {
                    private final int bound;
                    Above(int bound) { this.bound = bound; }
                    @Override public boolean apply(Integer i) { return i > bound; }
                }
                static final class Counting implements Check<Integer> {
                    private int n;
                    @Override public boolean apply(Integer i) { return ++n > i; }
                }
                // does not implement get: Supplier's own method counts, whatever the subtypes do (the safe side)
                static abstract class Good implements Supplier<String> { }
                static final class Good1 extends Good { @Override public String get() { return "a"; } }
                static abstract class Bad implements Supplier<String> { }
                static final class Bad1 extends Bad { @Override public String get() { return "a"; } }
                static final class Bad2 extends Bad {
                    private int n;
                    @Override public String get() { return "a" + (++n); }
                }
                // no implementation at all: the interface's own method counts
                static abstract class Nobody implements Supplier<String> { }
                // no field of their own is modified, but their method modifies: the outer object, or a captured one
                private int runs;
                final class Task implements Runnable { @Override public void run() { ++runs; } }
                static final class Outer {
                    private final List<String> log = new ArrayList<>();
                    final class Logging implements Check<String> {
                        @Override public boolean apply(String s) { return log.add(s); }
                    }
                }
                // more than one abstract method: as before
                static final class Empty implements Iterator<String> {
                    @Override public boolean hasNext() { return false; }
                    @Override public String next() { throw new NoSuchElementException(); }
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
                Above @Immutable
                AddOne @Immutable
                Bad @FinalFields
                Bad1 @FinalFields
                Bad2 @Mutable
                Check @FinalFields
                Counter @Mutable
                Counting @Mutable
                Empty @FinalFields
                Good @FinalFields
                Good1 @FinalFields
                Nobody @FinalFields
                Outer @FinalFields
                Remember @FinalFields
                Task @FinalFields""", X.subTypes().stream()
                .map(t -> t.simpleName() + " " + t.analysis().getOrNull(PropertyImpl.IMMUTABLE_TYPE,
                        ValueImpl.ImmutableImpl.class)).sorted().collect(Collectors.joining("\n")));
        assertEquals("@FinalFields", X.findSubType("Outer").findSubType("Logging").analysis().getOrNull(
                PropertyImpl.IMMUTABLE_TYPE, ValueImpl.ImmutableImpl.class).toString());
    }
}
