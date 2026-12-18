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

package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/*
 Extraction reuse must be exact (CodeLaser/maddi-mod#262): a variable outside a statement's dirty web reuses its
 previous links, and those must be the links a full computation gives. Options.checkReuse computes every such
 variable in full and records each difference.
 */
public class TestReuseExactness extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            class X<T> {
                static class Node<T> { T e; Node<T> next; List<T> list = new ArrayList<>(); }
                Node<T> head;
                int count;
                T push(T t, List<T> all, T[] array, int i) {
                    Node<T> n = new Node<>();
                    n.e = t;
                    n.next = head;
                    n.list.addAll(all);
                    n.list.add(array[i]);
                    array[0] = all.get(i);
                    head = n;
                    count = i;
                    return head.next == null ? n.e : head.next.list.get(0);
                }

            }
            """;

    @Language("java")
    private static final String SCC = """
            package a.b;
            import java.util.*;
            class Scc {
                static class Tree { final List<Tree> children = new ArrayList<>(); }
                private final Deque<Tree> component = new ArrayDeque<>();
                private final Map<Tree, Integer> indices = new HashMap<>();
                void visit(Tree t) { component.push(t); indices.put(t, indices.size()); for (Tree c : t.children) visit(c); }
            }
            """;

    private List<String> mismatches(String fqn, String input, String method, int n) {
        TypeInfo X = javaInspector.parse(fqn, input);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        LinkComputer.Options options = new LinkComputer.Options.Builder().setRecurse(true)
                .setCheckDuplicateNames(true).setCheckReuse(true).build();
        LinkComputer tlc = new LinkComputerImpl(javaInspector, options);
        if (method == null) tlc.doPrimaryType(X);
        else tlc.doMethod(X.findUniqueMethod(method, n));
        return tlc.reuseMismatches();
    }

    // from TestVertexIds: at 'count = i' the reused links of array[i] keep an '∩' and three '∈' links the full
    // computation does not give
    @Disabled("CodeLaser/maddi-mod#262: fails until reuse is exact")
    @Test
    public void push() {
        assertEquals(List.of(), mismatches("a.b.X", INPUT, "push", 4));
    }

    // from TestRecursiveMethodSummary: in the loop of a recursive method, the reused links of c and t.children keep
    // '≤ this.indices' links the full computation does not give
    @Disabled("CodeLaser/maddi-mod#262: fails until reuse is exact")
    @Test
    public void recursiveLoop() {
        assertEquals(List.of(), mismatches("a.b.Scc", SCC, null, 0));
    }
}
