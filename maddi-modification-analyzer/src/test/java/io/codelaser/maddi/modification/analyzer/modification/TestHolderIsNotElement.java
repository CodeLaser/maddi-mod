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

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * CodeLaser/maddi-mod#181, through the analyzer: a list's element added to a container whose only accessor returns
 * one T (multiplicity 1: N7, a C# List<T> stub with get_Item and no Iterator; AtomicReference) made the list field
 * modified. N2 adds an Iterator, multiplicity 2, and never did. U9: a field of such an element ('d.add(c.first()
 * .getText())', the C# 'descriptions.Add(condition.Description)'). The link-level test: TestHolderIsNotElement in
 * maddi-modification-link.
 */
public class TestHolderIsNotElement extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import io.codelaser.maddi.annotation.*;
            import java.util.*;
            import java.util.concurrent.atomic.AtomicReference;
            public class X {
                @Container @Independent(hc = true)
                interface IEnumerator_1<T> {
                    @Modified boolean MoveNext();
                    @NotModified @Independent(hc = true) T get_Current();
                }
                @Container
                interface IList_1<T> {
                    @NotModified @Independent(hc = true) IEnumerator_1<T> GetEnumerator();
                    @NotModified @Independent(hc = true) T get_Item(@NotModified int index);
                    @Modified void Add(@NotModified @Independent(hc = true) T item);
                }
                static class Transition { final IList_1<String> dest; Transition(IList_1<String> d) { dest = d; } }
                static class State { final IList_1<Transition> arriving; State(IList_1<Transition> a) { arriving = a; }
                    IList_1<Transition> getArriving() { return arriving; } }
                static class Loop {
                    private final IList_1<State> states;
                    Loop(IList_1<State> s) { states = s; }
                    void t(int i) {
                        State state = states.get_Item(i);
                        IEnumerator_1<Transition> e = state.getArriving().GetEnumerator();
                        while (e.MoveNext()) { Transition t = e.get_Current(); t.dest.Add("x"); }
                    }
                }
                static class LoopOnly {
                    private final IList_1<State> states;
                    LoopOnly(IList_1<State> s) { states = s; }
                    void t(int i) {
                        State state = states.get_Item(i);
                        IEnumerator_1<Transition> e = state.getArriving().GetEnumerator();
                        while (e.MoveNext()) { Transition t = e.get_Current(); System.out.println(t); }
                    }
                }
                static class LoopField {
                    private final IList_1<Transition> ts;
                    LoopField(IList_1<Transition> s) { ts = s; }
                    void t(int i) {
                        IEnumerator_1<Transition> e = ts.GetEnumerator();
                        while (e.MoveNext()) { Transition t = e.get_Current(); t.dest.Add("x"); }
                    }
                }
                static class TwoSlots {
                    static class JT { final List<String> dest = new ArrayList<>(); }
                    private final AtomicReference<JT> ts;
                    TwoSlots(AtomicReference<JT> s) { ts = s; }
                    void t(int i) { Optional<JT> o = Optional.ofNullable(ts.get()); JT t = o.get(); t.dest.add("x"); }
                }
                @Container
                interface N7<T> {
                    @Modified void add(@NotModified @Independent(hc = true) T item);
                    @NotModified @Independent(hc = true) T first();
                }
                @Container
                interface N2<T> {
                    @Modified void add(@NotModified @Independent(hc = true) T item);
                    @NotModified @Independent(hc = true) T first();
                    @NotModified @Independent(hc = true) Iterator<T> iterator();
                }
                static class U7 {
                    private final List<StringBuilder> c;
                    U7(List<StringBuilder> c) { this.c = c; }
                    int t(N7<StringBuilder> d) { d.add(c.get(0)); return 0; }
                }
                static class U2 {
                    private final List<StringBuilder> c;
                    U2(List<StringBuilder> c) { this.c = c; }
                    int t(N2<StringBuilder> d) { d.add(c.get(0)); return 0; }
                }
                static class A {
                    private final List<StringBuilder> c;
                    A(List<StringBuilder> c) { this.c = c; }
                    int t(AtomicReference<StringBuilder> d) { d.set(c.get(0)); return 0; }
                }
                static class Cond { private final String text; Cond(String t) { text = t; } String getText() { return text; } }
                static class U9 {
                    private final N7<Cond> c;
                    U9(N7<Cond> c) { this.c = c; }
                    int t(N7<String> d) { d.add(c.first().getText()); return 0; }
                }
                static class D {
                    private final List<StringBuilder> c;
                    D(List<StringBuilder> c) { this.c = c; }
                    int t(AtomicReference<StringBuilder> d) { d.set(c.get(0)); d.get().append("x"); return 0; }
                }
            }
            """;

    /*
     The other side: what does modify the list. Loop is Stateless's StateGraph.ProcessOnEntryFrom over C#-style
     single-slot enumerators: it came out modifying through MoveNext alone (LoopOnly was modifying too), and the
     modification of t never reached states. LoopField and TwoSlots (pure JDK) were not modifying at all.
     */
    @DisplayName("an object held through single-slot containers, modified: its list is")
    @Test
    public void heldModified() {
        TypeInfo x = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(x);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String n : List.of("Loop", "LoopOnly", "LoopField", "TwoSlots")) {
            TypeInfo u = x.findSubType(n);
            sb.append(n).append(": ").append(u.fields().getFirst().isUnmodified() ? "unmodified" : "modified")
                    .append(", t ").append(u.findUniqueMethod("t", 1).isModifying() ? "modifying" : "non-modifying")
                    .append("; ");
        }
        assertEquals("Loop: modified, t modifying; LoopOnly: unmodified, t non-modifying; "
                     + "LoopField: modified, t modifying; TwoSlots: modified, t modifying; ", sb.toString());
    }

    @DisplayName("an element passed to a single-slot container's mutator leaves its list unmodified")
    @Test
    public void test() {
        TypeInfo x = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(x);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String n : List.of("U7", "U2", "A", "U9", "D")) {
            TypeInfo u = x.findSubType(n);
            sb.append(n).append(": c ").append(u.getFieldByName("c", true).isUnmodified() ? "unmodified" : "modified")
                    .append(", t ").append(u.findUniqueMethod("t", 1).isModifying() ? "modifying" : "non-modifying")
                    .append("; ");
        }
        assertEquals("U7: c unmodified, t non-modifying; U2: c unmodified, t non-modifying; "
                     + "A: c unmodified, t non-modifying; U9: c unmodified, t non-modifying; D: c modified, t modifying; ", sb.toString());
    }
}
