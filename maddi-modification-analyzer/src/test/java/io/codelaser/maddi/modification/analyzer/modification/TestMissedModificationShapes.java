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
import java.util.stream.Stream;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * Two modifications that the reachability pass missed, seen in the C# corpora, where the fixpoint had them right.
 * <ul>
 * <li>Below an element of a call's result: {@code getLines()[i].slice.trim()}. The walk stopped at the element, whose
 * array is an expression and not a variable (gate NOSHADOWCALLRESULTELEMENT). The assignment
 * {@code getLines()[0].slice.start = 3} was missed by the fixpoint too (gate NOEVALASSIGNDEEPSCOPE).</li>
 * <li>An interface method implemented by a superclass that knows nothing of the interface: {@code class C extends P
 * implements J}. {@code P.setSpan} does not override {@code J.setSpan}, so the latter seemed to have no implementation,
 * and was upgraded to non-modifying (gate NOINHERITEDIMPLEMENTATION).</li>
 * </ul>
 */
public class TestMissedModificationShapes extends CommonTest {

    @Language("java")
    private static final String ELEMENT_OF_RESULT = """
            package a.b;
            class X {
                static class Slice { int start; void trim() { start++; } int length() { return 10 - start; } }
                static class Line { Slice slice = new Slice(); }
                static class Group {
                    private final Line[] lines = new Line[4];
                    private int count;
                    Line[] getLines() { return lines; }
                    Group self() { return this; }
                    void trim() { for (int i = 0; i < count; i++) getLines()[i].slice.trim(); }
                    void assign() { getLines()[0].slice.start = 3; }
                    void assignBelowField() { self().lines[0].slice.start = 3; }
                    int length() { return getLines()[0].slice.length(); }
                }
            }
            """;

    private TypeInfo analyze(String input, boolean reachability) {
        TypeInfo X = javaInspector.parse("a.b.X", input);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                .setModificationViaReachability(reachability).build()).analyze(ao);
        return X;
    }

    private static String methods(TypeInfo X, String type, String... names) {
        return Stream.of(names).map(n -> n + "=" + (X.findSubType(type).methodStream()
                        .filter(m -> n.equals(m.name())).findFirst().orElseThrow().isNonModifying() ? "NM" : "M"))
                .collect(Collectors.joining(" "));
    }

    private void elementOfResult(boolean reachability) {
        TypeInfo X = analyze(ELEMENT_OF_RESULT, reachability);
        assertEquals("trim=M assign=M assignBelowField=M length=NM getLines=NM",
                methods(X, "Group", "trim", "assign", "assignBelowField", "length", "getLines"));
        assertEquals(false, X.findSubType("Group").getFieldByName("lines", true).isUnmodified());
    }

    @Test
    public void elementOfResult() {
        elementOfResult(true);
    }

    @Test
    public void elementOfResultFixpoint() {
        elementOfResult(false);
    }

    @Language("java")
    private static final String INHERITED = """
            package a.b;
            class X {
                interface J { void setSpan(int s); int getSpan(); void both(int i); }
                static abstract class P {
                    private int span;
                    public void setSpan(int s) { span = s; }
                    public int getSpan() { return span; }
                    public void both(int i) { }
                }
                static class C extends P implements J { }
                static class D implements J {
                    private int i;
                    public void setSpan(int s) { }
                    public int getSpan() { return 0; }
                    public void both(int i) { this.i = i; }
                }
            }
            """;

    @Test
    public void inheritedImplementation() {
        TypeInfo X = analyze(INHERITED, true);
        assertEquals("setSpan=M getSpan=NM both=M", methods(X, "J", "setSpan", "getSpan", "both"));
        assertEquals("setSpan=M getSpan=NM both=NM", methods(X, "P", "setSpan", "getSpan", "both"));
        assertEquals("setSpan=NM getSpan=NM both=M", methods(X, "D", "setSpan", "getSpan", "both"));
    }
}
