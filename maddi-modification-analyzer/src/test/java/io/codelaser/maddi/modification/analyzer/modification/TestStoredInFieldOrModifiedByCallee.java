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
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * CodeLaser/maddi-mod#351, a false alarm of the rule: a field in the summary of a method that does not mention it was
 * not always given an object by a called method. The called method may itself be said to modify the field, and then the
 * verdict is decided there. In Style3, build() only advances a new iterator (#332).
 */
public class TestStoredInFieldOrModifiedByCallee extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            class X {
                static class State { final String name; State(String n) { name = n; } String getName() { return name; } }
                static class Graph { private final Map<String, State> states = new HashMap<>();
                    void add(State s) { states.put(s.getName(), s); }
                    Map<String, State> getStates() { return states; } }
                static class Style1 { private final Graph okGraph; private final Map<String, String> aliases = new HashMap<>();
                    Style1(Graph g) { okGraph = g; }
                    private void build() {
                        Iterator<State> it = okGraph.getStates().values().iterator();
                        while (it.hasNext()) { State s = it.next(); aliases.put(s.getName(), s.getName()); } }
                    String prefix() { build(); return "p" + aliases.size(); } }
                static class Style2 { private final Graph okGraph; private final Map<String, String> aliases = new HashMap<>();
                    Style2(Graph g) { okGraph = g; }
                    private void build() { for (State s : okGraph.getStates().values()) aliases.put(s.getName(), s.getName()); }
                    String prefix() { build(); return "p" + aliases.size(); } }
                static class Nodes implements Iterable<State> { private final State[] all = new State[3];
                    public Iterator<State> iterator() { return new It(all); } }
                static class It implements Iterator<State> { private final State[] of; private int i; It(State[] a) { of = a; }
                    public boolean hasNext() { return i < of.length; } public State next() { return of[i++]; } }
                static class Style3 { private final Nodes okNodes; private int n;
                    Style3(Nodes g) { okNodes = g; }
                    private void build() { Iterator<State> it = okNodes.iterator(); while (it.hasNext()) { n += it.next().getName().length(); } }
                    String prefix() { build(); return "p" + n; } }
                static class Style4 { private final Graph modGraph;
                    Style4(Graph g) { modGraph = g; }
                    private void build() { modGraph.getStates().clear(); }
                    String prefix() { build(); return "p"; } }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                .setModificationViaReachability(true).build()).analyze(ao);
        assertEquals("", X.subTypes().stream().flatMap(t -> t.fields().stream())
                .filter(f -> f.name().matches("(ok|mod)[A-Z].*"))
                .filter(f -> f.name().startsWith("ok") != f.isUnmodified())
                .map(f -> f.owner().simpleName() + "." + f.name()).sorted().collect(Collectors.joining(", ")));
    }
}
