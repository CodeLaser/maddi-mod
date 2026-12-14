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

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.VariableData;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;

/**
 * A primitive that is one of two values, {@code int k = from < 0 ? index : from}, after {@code from = index} in a
 * branch. Reduced from fernflower's {@code MethodDescriptor.parseDescriptor(String)}, one of the twelve methods of
 * that corpus whose closures follow the order of a statement's edges; the work ceiling is not involved.
 * <p>
 * A recipient of several values forms no group with them (Graph.markMultiValuedRecipients), except when it is a
 * primitive, a String or a Class (Graph.aliasingIsMoot): then the two assignments are group-forming, and which
 * variables end in the group depends on which is entered first. In the usual order {@code index} joins the group
 * of {@code from} and its own link to its constant is gone; with the links reversed ({@code EDGEORDER=links}) it
 * stays outside. Without the exception ({@code NOALTPRIMITIVE}) the two orders give the same closure.
 * <p>
 * The written links are the same in both orders, as on fernflower, where no verdict line follows the order: only
 * the closure differs. The edge order is fixed when the JVM starts, so one run pins one order; the closure sizes
 * are checked when {@code CLOSUREDIGEST} is set ({@code CLOSUREDIGEST=C.pick} prints the pairs too). Run with
 * {@code EDGEORDER=links} and with {@code NOALTPRIMITIVE=1} for the other arms.
 * <p>
 * {@code PRIMITIVELEAF=1} is the experiment that replaces the exception: plain edges, and a value without identity
 * is never the middle of a composition. Both orders agree, and the closure is the edges that were written.
 */
public class TestPrimitiveAlternativesEdgeOrder extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            public class C {
                static int pick(boolean c) {
                    int from = -1, index = 0;
                    if (c) { from = index; }
                    int k = from < 0 ? index : from;
                    return k;
                }
            }
            """;

    @Test
    public void test() {
        TypeInfo c = javaInspector.parse("a.b.C", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(c);
        LinkComputerImpl lc = new LinkComputerImpl(javaInspector);
        MethodInfo pick = c.findUniqueMethod("pick", 1);
        PrintStream out = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            lc.doMethod(pick);
        } finally {
            System.setOut(out);
        }
        boolean leaf = System.getenv("PRIMITIVELEAF") != null;
        boolean noException = leaf || System.getenv("NOALTPRIMITIVE") != null;
        String order = System.getenv("EDGEORDER");
        boolean linksReversed = "links".equals(order) || "reverse".equals(order);

        // what is written for the statement 'int k = from < 0 ? index : from' does not follow the order. With the
        // exception, k is from ('≡'), which it need not be; without, it is assigned from it.
        VariableData vd = VariableDataImpl.of(pick.methodBody().statements().get(2));
        String links = "index: " + vd.variableInfo("index").linkedVariables()
                       + "; from: " + vd.variableInfo("from").linkedVariables()
                       + "; k: " + vd.variableInfo("k").linkedVariables();
        assertEquals(noException
                ? "index: index→from; from: from←$_ce0,from←$_ce1,from←index,from→k; k: k←from"
                : "index: index→from; from: from←$_ce0,from←$_ce1,from←index,from≡k,from→k; k: k≡from,k←from", links);

        // the closure does: its vertices and pairs after that statement, when CLOSUREDIGEST prints them
        if (System.getenv("CLOSUREDIGEST") != null) {
            String sizes = captured.toString(StandardCharsets.UTF_8).lines()
                    .filter(l -> l.startsWith("CLOSUREDIGEST\t")).map(l -> l.split("\t"))
                    .filter(p -> p.length > 4 && "2".equals(p[2])).map(p -> p[3] + " vertices, " + p[4] + " pairs")
                    .reduce((_, last) -> last).orElse("no digest line");
            // usual order: index is in the group of from, its link to its constant is the group's.
            // links reversed: index stays outside, 'index ← $_ce1' is a pair of its own. The order dependence.
            // PRIMITIVELEAF: no group, and nothing composed through a primitive: the pairs are the edges, both orders
            String expected = leaf ? "6 vertices, 12 pairs" : noException ? "6 vertices, 18 pairs"
                    : linksReversed ? "4 vertices, 6 pairs" : "3 vertices, 4 pairs";
            assertEquals(expected, sizes, "noException=" + noException + " linksReversed=" + linksReversed);
        }
    }
}
