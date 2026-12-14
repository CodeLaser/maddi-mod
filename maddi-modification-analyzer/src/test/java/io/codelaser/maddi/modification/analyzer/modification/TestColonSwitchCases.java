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
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl;

/**
 * What a case of a colon-form switch does before its {@code break} holds after the switch, whatever follows the
 * break: {@code switch (i) { case 1: f = o; break; default: break; }} stores {@code o} in the field.
 * <p>
 * The bug (CodeLaser/maddi-mod#245), until the merge of the switch read the end of every run of statements between
 * labels: only the block's last statement was read, and it does not continue from a case before it. The link was
 * lost in both modes ({@code o} read {@code @Independent}), and in default mode the modification too. A switch with
 * one label ({@code oneLabel}) and the arrow form ({@code arrow}) never had the problem. Gate NOSWITCHRUNENDS.
 * <p>
 * {@code fallThrough}, a case without {@code break} whose field no later case touches, needed prepwork too: the merge
 * of the switch had no entry for a variable that only the falling run touches (MethodAnalyzer.addFallThroughOnly,
 * gate NOFALLTHROUGHONLY).
 */
public class TestColonSwitchCases extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.List;
            public class X {
                Object f;
                void breakDefault(Object o, int i) { switch (i) { case 1: f = o; break; default: break; } }
                void oneLabel(Object o, int i) { switch (i) { case 1: f = o; break; } }
                void defaultAssigns(Object o, int i) { switch (i) { case 1: f = o; break; default: f = null; } }
                void twoCases(Object o, int i) {
                    switch (i) { case 1: f = o; break; case 2: f = o; break; default: break; }
                }
                void fallThrough(Object o, int i) { switch (i) { case 1: f = o; default: break; } }
                void arrow(Object o, int i) { switch (i) { case 1 -> f = o; default -> { } } }
                void add(List<Object> o, int i) { switch (i) { case 1: o.add(1); break; default: break; } }
                int returns(List<Object> o, int i) { switch (i) { case 1: o.add(1); return 1; default: return 0; } }
            }
            """;

    @Test
    public void defaultMode() {
        run(false);
    }

    @Test
    public void modificationReachability() {
        run(true);
    }

    private void run(boolean modificationViaReachability) {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(modificationViaReachability).build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String name : List.of("breakDefault", "oneLabel", "defaultAssigns", "twoCases", "fallThrough", "arrow", "add",
                "returns")) {
            MethodInfo mi = X.findUniqueMethod(name, 2);
            sb.append(name).append(' ').append(mi.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                            MethodLinkedVariablesImpl.class)).append(' ')
                    .append(mi.parameters().getFirst().analysis().getOrDefault(PropertyImpl.INDEPENDENT_PARAMETER,
                            ValueImpl.IndependentImpl.DEPENDENT))
                    .append(" method ").append(mi.isModifying() ? "M" : "U")
                    .append(" o ").append(mi.parameters().getFirst().isUnmodified() ? "U" : "M").append('\n');
        }
        boolean off = System.getenv("NOSWITCHRUNENDS") != null;
        // the method's own modification is repaired by the reachability pass, the links are not
        String m = modificationViaReachability ? "M" : "U";
        // fallThrough: without prepwork's merge entry for a field only the falling run assigns, nothing to link to
        String fallThrough = System.getenv("NOFALLTHROUGHONLY") != null
                ? "fallThrough [-, -] --> - @Independent method " + m + " o U"
                : "fallThrough [0:o→this*.f, -] --> - @Independent(hc=true) method M o U";
        String expected = off ? """
                breakDefault [-, -] --> - @Independent method %s o U
                oneLabel [0:o→this*.f, -] --> - @Independent(hc=true) method M o U
                defaultAssigns [-, -] --> - @Independent method M o U
                twoCases [-, -] --> - @Independent method %s o U
                fallThrough [-, -] --> - @Independent method %s o U
                arrow [0:o→this*.f, -] --> - @Independent(hc=true) method M o U
                add [-, -] --> - @Independent method U o %s
                returns [-, -] --> - @Independent method U o %s
                """.formatted(m, m, m, m, m) : """
                breakDefault [0:o→this*.f, -] --> - @Independent(hc=true) method M o U
                oneLabel [0:o→this*.f, -] --> - @Independent(hc=true) method M o U
                defaultAssigns [0:o→this*.f, -] --> - @Independent(hc=true) method M o U
                twoCases [0:o→this*.f, -] --> - @Independent(hc=true) method M o U
                %s
                arrow [0:o→this*.f, -] --> - @Independent(hc=true) method M o U
                add [0:o*.§es∋$_ce0, -] --> - @Independent method U o M
                returns [0:o*.§es∋$_ce0, -] --> - @Independent method U o M
                """.formatted(fallThrough);
        assertEquals(expected, sb.toString(), "per method: its summary, the independence of o, the method modifying or"
                                        + " not, o modified or not; modReach=" + modificationViaReachability);
    }
}
