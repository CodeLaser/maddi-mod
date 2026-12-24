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

package io.codelaser.maddi.modification.analyzer.eventual;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;

/**
 * After the mark, an implementation that shares a field holding an immutable copy ({@code List.copyOf}) shares its
 * elements only. The shape of {@code ParameterizedTypeImpl.applyTranslation}: the elements commit at the mark, so the
 * type is not capped by the declared {@code java.util.List}. Two vetoes: a list that is not a copy, and a copy whose
 * elements never commit. Gate NOCOPYCOMMITS. A field with {@code @IgnoreModifications} does not count either, the shape
 * of {@code MethodInfoImpl.rewirePhase3}: gate NODISCLAIMEDARGUMENT.
 */
public class TestEventualSharedCopy extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            import io.codelaser.maddi.annotation.eventual.Mark;
            import io.codelaser.maddi.annotation.rare.IgnoreModifications;
            import io.codelaser.maddi.support.SetOnce;
            import java.util.ArrayList;
            import java.util.List;

            public class B {
              static class Node {
                private final SetOnce<String> t = new SetOnce<>();
                @Mark("t") void commit(String s) { t.set(s); }
                String get() { return t.get(); }
              }
              static class Mu {
                private int i;
                void inc() { ++i; }
                int get() { return i; }
              }
              static class Collector {
                private final List<Object> collected = new ArrayList<>();
                void add(Object o) { collected.add(o); }
              }
              interface Copy {
                @Mark("t") void commit(String s);
                void print(Collector c);
              }
              static class CopyImpl implements Copy {
                private final Node node = new Node();
                private final List<Node> nodes;
                CopyImpl(List<Node> in) { this.nodes = List.copyOf(in); }
                @Override public void commit(String s) { node.commit(s); }
                @Override public void print(Collector c) { c.add(nodes); }
              }
              interface Plain {
                @Mark("t") void commit(String s);
                void print(Collector c);
              }
              static class PlainImpl implements Plain {
                private final Node node = new Node();
                private final List<Node> nodes;
                PlainImpl(List<Node> in) { this.nodes = new ArrayList<>(in); }
                @Override public void commit(String s) { node.commit(s); }
                @Override public void print(Collector c) { c.add(nodes); }
              }
              interface Mutable {
                @Mark("t") void commit(String s);
                void print(Collector c);
              }
              static class MutableImpl implements Mutable {
                private final Node node = new Node();
                private final List<Mu> mus;
                MutableImpl(List<Mu> in) { this.mus = List.copyOf(in); }
                @Override public void commit(String s) { node.commit(s); }
                @Override public void print(Collector c) { c.add(mus); }
              }
              interface Disclaimed {
                @Mark("t") void commit(String s);
                void print(Collector c);
              }
              static class DisclaimedImpl implements Disclaimed {
                private final Node node = new Node();
                @IgnoreModifications
                private final List<Mu> overlay = new ArrayList<>();
                @Override public void commit(String s) { node.commit(s); }
                @Override public void print(Collector c) { c.add(overlay); }
              }
            }
            """;

    private static Value.EventuallyImmutable eventual(TypeInfo typeInfo) {
        return typeInfo.analysis().getOrDefault(PropertyImpl.EVENTUALLY_IMMUTABLE_TYPE,
                ValueImpl.EventuallyImmutableImpl.NOT_EVENTUAL);
    }

    private static boolean immutableAfterMark(TypeInfo typeInfo) {
        Value.EventuallyImmutable ev = eventual(typeInfo);
        return ev.isEventual() && ev.immutableAfterMark().isAtLeastImmutableHC();
    }

    @DisplayName("sharing an immutable copy of eventually immutable elements does not cap the type")
    @Test
    public void test() {
        TypeInfo B = javaInspector.parse("B", INPUT);
        List<Info> ao = prepWork(B);
        analyzer.go(ao);
        for (String name : List.of("Copy", "Plain", "Mutable")) {
            assertTrue(B.findSubType(name).findUniqueMethod("print", 1).parameters().getFirst().analysis()
                    .getOrDefault(PropertyImpl.INDEPENDENT_PARAMETER, ValueImpl.IndependentImpl.DEPENDENT)
                    .isDependent(), "the premise: before the mark, the list is shared by " + name);
        }
        TypeInfo copy = B.findSubType("Copy");
        assertTrue(immutableAfterMark(copy), "is " + eventual(copy));
        TypeInfo plain = B.findSubType("Plain");
        assertFalse(immutableAfterMark(plain), "a plain ArrayList is shared, is " + eventual(plain));
        TypeInfo mutable = B.findSubType("Mutable");
        assertFalse(immutableAfterMark(mutable), "the elements never commit, is " + eventual(mutable));
        TypeInfo disclaimed = B.findSubType("Disclaimed");
        assertTrue(immutableAfterMark(disclaimed), "disclaimed content does not count, is " + eventual(disclaimed));
    }
}
