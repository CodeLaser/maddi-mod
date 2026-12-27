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
 * The book's consequence of rule 1 (050): all methods in an immutable type must be {@code @NotModified}. A method can
 * modify something no field of the type tells: the outer object, a captured variable, an inherited field's object.
 */
public class TestOwnMethods extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import io.codelaser.maddi.annotation.Modified;
            import io.codelaser.maddi.annotation.rare.IgnoreModifications;
            import java.util.*;
            import java.util.function.Consumer;
            class X {
                interface Sink { void put(String s); }
                // modifies its outer object
                private final List<String> log = new ArrayList<>();
                final class View implements Sink { @Override public void put(String s) { log.add(s); } }
                // reads its outer object
                final class Size { int size() { return log.size(); } }
                // modifies what it captured: a local, a parameter (CAPTUREDPARAMETER)
                static Sink capturingLocal() {
                    List<String> list = new ArrayList<>();
                    return new Sink() { @Override public void put(String s) { list.add(s); } };
                }
                static Sink capturing(List<String> list) {
                    return new Sink() { @Override public void put(String s) { list.add(s); } };
                }
                static Sink ignoring() {
                    return new Sink() { @Override public void put(String s) { } };
                }
                // applies a function it was given: ignored (080, function-types); so is an annotated parameter
                static Sink applying(Consumer<String> consumer) {
                    return new Sink() { @Override public void put(String s) { consumer.accept(s); } };
                }
                static Sink applyingModified(@Modified Consumer<String> consumer) {
                    return new Sink() { @Override public void put(String s) { consumer.accept(s); } };
                }
                static Sink disclaimed(@IgnoreModifications List<String> list) {
                    return new Sink() { @Override public void put(String s) { list.add(s); } };
                }
                // guava's Synchronized: the parent keeps an Object, the method knows better
                static class Holder {
                    private final Object delegate;
                    Holder(Object delegate) { this.delegate = delegate; }
                    Object delegate() { return delegate; }
                }
                static final class ListHolder extends Holder {
                    ListHolder(List<String> list) { super(list); }
                    @SuppressWarnings("unchecked")
                    void add(String s) { ((List<String>) delegate()).add(s); }
                }
                // guava's AbstractCache: the method only throws, an overriding class modifies: that class's business
                static class Throwing {
                    void clear() { throw new UnsupportedOperationException(); }
                }
                static final class Clears extends Throwing {
                    private int n;
                    @Override void clear() { n = 0; }
                }
                static final class KeepsThrowing extends Throwing { int one() { return 1; } }
                // a method that is part of construction may assign
                static final class Constructed {
                    private int n;
                    Constructed(int n) { set(n); }
                    private void set(int n) { this.n = n; }
                    int n() { return n; }
                }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                .setModificationViaReachability(true).build()).analyze(ao);
        String captured = System.getenv("CAPTUREDPARAMETER") == null ? "@Immutable(hc=true)" : "@FinalFields";
        assertEquals("""
                $0 @FinalFields
                $1 %s
                $2 @Immutable(hc=true)
                $3 @Immutable(hc=true)
                $4 %s
                $5 @Immutable(hc=true)
                Clears @Mutable
                Constructed @Immutable
                Holder @Immutable(hc=true)
                KeepsThrowing @Immutable
                ListHolder @FinalFields
                Sink @FinalFields
                Size @Immutable
                Throwing @Immutable(hc=true)
                View @FinalFields""".formatted(captured, captured), ao.stream().filter(i -> i instanceof TypeInfo && i != X).map(i -> (TypeInfo) i)
                .map(t -> t.simpleName() + " " + t.analysis().getOrNull(PropertyImpl.IMMUTABLE_TYPE,
                        ValueImpl.ImmutableImpl.class)).sorted().collect(Collectors.joining("\n")));
    }
}
