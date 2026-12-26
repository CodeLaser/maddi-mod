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

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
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
