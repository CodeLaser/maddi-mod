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

package io.codelaser.maddi.modification.analyzer.field;

import static io.codelaser.maddi.cst.impl.analysis.PropertyImpl.INDEPENDENT_METHOD;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * fernflower's {@code Statement.getReversePostOrderList()}: a new list, filled by a static helper with the nodes
 * reachable from {@code this.first} over the successor edges, holds the receiver's statements (the dynamic check's 2c).
 * Each method grows one step towards the real shape.
 * <p>
 * {@code r5} is the core: the helper takes the root out of a local stack before adding it, and exports
 * {@code 0:root ∈? 1:lst.§$s}, a real variable against a hidden content. The call site refused that edge (only
 * {@code ∈ ∋} were admitted, Graph.invalidEdge), and LinkToField did not judge {@code ∋?}: the result came out
 * independent. {@code r0..r2} are the controls with a plain {@code ∈}; {@code r4(S)} walks from its parameter, not
 * from the receiver, and stays independent. Gate NOCOULDMEMBER.
 */
public class TestGraphWalkDependence extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            public class X {
                enum ET { REGULAR, EXCEPTION, ALL }
                static class E {
                    private final S source;
                    private final S destination;
                    private ET type;
                    E(S source, S destination, ET type) { this.source = source; this.destination = destination; this.type = type; }
                    S getSource() { return source; }
                    S getDestination() { return destination; }
                    ET getType() { return type; }
                }
                static class S {
                    S first;
                    final List<S> succ = new ArrayList<>();
                    private final EnumMap<ET, List<E>> mapSuccEdges = new EnumMap<>(ET.class);

                    List<E> getEdges(ET type) {
                        List<E> res;
                        if (type != ET.ALL) {
                            res = mapSuccEdges.get(type);
                            res = res == null ? new ArrayList<>() : new ArrayList<>(res);
                        } else {
                            res = new ArrayList<>();
                            for (ET t : ET.values()) {
                                List<E> lst = mapSuccEdges.get(t);
                                if (lst != null) res.addAll(lst);
                            }
                        }
                        return res;
                    }
                    List<E> getAllSuccessorEdges() { return getEdges(ET.ALL); }

                    List<S> r0() { List<S> res = new ArrayList<>(); add0(first, res); return res; }
                    static void add0(S root, List<? super S> lst) { lst.add(root); }

                    List<S> r1() { List<S> res = new ArrayList<>(); add1(first, res); return res; }
                    static void add1(S root, List<? super S> lst) { for (S s : root.succ) lst.add(0, s); }

                    List<S> r2() { List<S> res = new ArrayList<>(); add2(first, res); return res; }
                    static void add2(S root, List<? super S> lst) {
                        for (E e : root.getAllSuccessorEdges()) lst.add(0, e.getDestination());
                    }

                    List<S> r3() { List<S> res = new ArrayList<>(); add3(first, res); return res; }
                    static void add3(S root, List<? super S> lst) {
                        LinkedList<S> stackNode = new LinkedList<>();
                        LinkedList<Integer> stackIndex = new LinkedList<>();
                        HashSet<S> setVisited = new HashSet<>();
                        stackNode.add(root);
                        stackIndex.add(0);
                        while (!stackNode.isEmpty()) {
                            S node = stackNode.getLast();
                            int index = stackIndex.removeLast();
                            setVisited.add(node);
                            List<E> lstEdges = node.getAllSuccessorEdges();
                            for (; index < lstEdges.size(); index++) {
                                E edge = lstEdges.get(index);
                                S succ = edge.getDestination();
                                if (!setVisited.contains(succ) && (edge.getType() == ET.REGULAR || edge.getType() == ET.EXCEPTION)) {
                                    stackIndex.add(index + 1);
                                    stackNode.add(succ);
                                    stackIndex.add(0);
                                    break;
                                }
                            }
                            if (index == lstEdges.size()) {
                                lst.add(0, node);
                                stackNode.removeLast();
                            }
                        }
                    }

                    List<S> r5() { List<S> res = new ArrayList<>(); add5(first, res); return res; }
                    static void add5(S root, List<? super S> lst) {
                        LinkedList<S> st = new LinkedList<>(); st.add(root); S node = st.getLast(); lst.add(0, node);
                    }
                    List<S> r6() { List<S> res = new ArrayList<>(); add6(first, res); return res; }
                    static void add6(S root, List<? super S> lst) {
                        LinkedList<S> st = new LinkedList<>(); st.add(root);
                        while (!st.isEmpty()) { S node = st.getLast(); lst.add(0, node); st.removeLast(); }
                    }
                    List<S> r7() { List<S> res = new ArrayList<>(); add7(first, res); return res; }
                    static void add7(S root, List<? super S> lst) {
                        LinkedList<S> st = new LinkedList<>(); st.add(root);
                        while (!st.isEmpty()) {
                            S node = st.getLast();
                            for (E e : node.getAllSuccessorEdges()) { st.add(e.getDestination()); }
                            lst.add(0, node); st.removeLast();
                        }
                    }
                    List<S> r8() { List<S> res = new ArrayList<>(); add8(first, res); return res; }
                    static void add8(S root, List<? super S> lst) {
                        ArrayList<S> st = new ArrayList<>(); st.add(root);
                        while (!st.isEmpty()) { S node = st.get(st.size() - 1); lst.add(0, node); st.remove(st.size() - 1); }
                    }
                    List<S> r4() { return r4(first); }
                    List<S> r4(S stat) { List<S> res = new ArrayList<>(); add3(stat, res); return res; }
                }
            }
            """;

    @DisplayName("a list filled with the nodes reachable from a field over the edges is dependent")
    @Test
    public void test() {
        TypeInfo x = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(x);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).build()).analyze(ao);
        TypeInfo s = x.findSubType("S");
        String result = s.methods().stream()
                .filter(m -> m.name().matches("r\\d|getEdges|getAllSuccessorEdges"))
                .map(m -> m.name() + m.parameters().size() + "="
                          + m.analysis().getOrNull(INDEPENDENT_METHOD, ValueImpl.IndependentImpl.class))
                .collect(Collectors.joining(" "));
        assertEquals("getEdges1=@Dependent getAllSuccessorEdges0=@Dependent r00=@Dependent r10=@Dependent"
                     + " r20=@Dependent r30=@Dependent r50=@Dependent r60=@Dependent r70=@Dependent r80=@Dependent"
                     + " r40=@Dependent r41=@Independent", result);
    }
}
