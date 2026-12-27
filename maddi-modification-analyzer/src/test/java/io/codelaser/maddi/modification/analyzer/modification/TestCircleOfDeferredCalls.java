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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.List;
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
 * As {@link TestCircleOfChainedCalls}, with a body that hands on a function, or has a local class: guava's
 * TransformedEntriesMultimap.createAsMap() returns transformEntries(fromMultimap.asMap(), this::transform).
 */
public class TestCircleOfDeferredCalls extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            import java.util.function.*;
            class X {
                static final class Mapped {
                    final Mapped source;
                    final Function<String, String> function;
                    final int n;
                    Mapped(Mapped source, Function<String, String> function, int n) {
                        this.source = source; this.function = function; this.n = n;
                    }
                    int okN() { return n; }
                }
                static Mapped map(Mapped source, Function<String, String> function) {
                    return new Mapped(source, function, source.okN());
                }
                static Mapped map(Mapped source, Function<String, String> function, Predicate<String> predicate) {
                    return new Mapped(source, function, predicate.test("a") ? 1 : 2);
                }
                interface Multi { Mapped okView(); int okSize(); }
                static abstract class Base implements Multi {
                    abstract Mapped okCreate();
                    @Override public Mapped okView() { return okCreate(); }
                    @Override public int okSize() { return okView().okN(); }
                }
                static final class Leaf extends Base {
                    @Override Mapped okCreate() { return new Mapped(null, null, 3); }
                }
                static final class Bound extends Base {
                    private final Multi from;
                    Bound(Multi from) { this.from = from; }
                    String okTransform(String s) { return s + from.okSize(); }
                    @Override Mapped okCreate() { return map(from.okView(), this::okTransform); }
                }
                static final class InLambda extends Base {
                    private final Multi from;
                    InLambda(Multi from) { this.from = from; }
                    @Override Mapped okCreate() { return map(from.okView(), s -> s + from.okSize()); }
                }
                static final class InLocalClass extends Base {
                    private final Multi from;
                    InLocalClass(Multi from) { this.from = from; }
                    @Override Mapped okCreate() {
                        class F implements Function<String, String> {
                            @Override public String apply(String s) { return s + from.okSize(); }
                        }
                        return map(from.okView(), new F());
                    }
                }
                // the same shapes, and the function does modify
                static final class Counting {
                    private final List<String> log = new ArrayList<>();
                    private int n;
                    private final Mapped mapped = new Mapped(null, null, 2);
                    String modCount(String s) { n++; return s; }
                    Mapped modBound() { return map(mapped, this::modCount); }
                    Mapped modInLambda() { return map(mapped, s -> modCount(s)); }
                    Mapped modAssignsInLambda() { return map(mapped, s -> { n++; return s; }); }
                    Mapped modLibraryInLambda() { return map(mapped, s -> { log.add(s); return s; }); }
                    Mapped modLibraryBound() { return map(mapped, String::valueOf, log::add); }
                }
            }
            """;

    @Test
    public void test() {
        assumeTrue(System.getenv("FUNCTIONCALLSONLY") != null, "opt-in rule");
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepAnalyzer.doPrimaryTypes(Set.of(X));
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                .setModificationViaReachability(true).build()).analyze(ao);
        // the name says what is expected
        String wrong = ao.stream().filter(i -> i instanceof MethodInfo mi && mi.name().matches("(ok|mod)[A-Z].*"))
                .map(i -> (MethodInfo) i)
                .filter(mi -> (mi.name().startsWith("ok")) != mi.isNonModifying())
                .map(MethodInfo::fullyQualifiedName).sorted().collect(Collectors.joining("\n"));
        assertEquals("", wrong);
    }
}
