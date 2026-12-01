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

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/**
 * Collapse at the export (#158, default; NOCOLLAPSEEXPORT turns it off): the export rewrites a path round a field cycle onto its bounded prefix, and a face of a
 * created object onto its marker, instead of deleting the link. Off, the summaries are those of
 * TestCollapseProbe's deletions.
 */
public class TestExportCollapse extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            class X {
                static class Node { Node next; Object value; }
                static Object deep(Node n) { return n.next.next.value; }

                static class Sorter { final List<String> keys; Sorter(List<String> keys) { this.keys = keys; } }
                static Sorter fillAfter(List<String> keys) {
                    Sorter s = new Sorter(new ArrayList<>());
                    s.keys.addAll(keys);
                    return s;
                }
            }
            """;

    @AfterEach
    public void restore() {
        ExportCollapse.ON = !Gate.isSet("NOCOLLAPSEEXPORT");
    }

    @Test
    public void on() {
        ExportCollapse.ON = true;
        TypeInfo X = analyze();
        // deep: 'deep←0:n.next.next.value' goes round Node.next; its bounded prefix holds the value in its graph.
        // fillAfter: 'fillAfter≻oc.§$s', '0:keys.§$s~oc.§$s' and the §m link went (TestSummaryObjectCreationFaces);
        // the first two survive on the marker as overlaps, the §m link cannot be spelled on the marker and still goes
        assertEquals("[-] --> deep≤0:n.next", summary(X, "deep"));
        assertEquals("[0:keys.§$s∩oc:10-31] --> fillAfter.keys←oc:10-31,fillAfter←oc:10-20,"
                     + "fillAfter.keys.§$s~0:keys.§$s,fillAfter∩oc:10-31", summary(X, "fillAfter"));
    }

    @Test
    public void off() {
        ExportCollapse.ON = false;
        TypeInfo X = analyze();
        assertEquals("[-] --> -", summary(X, "deep"));
        assertEquals("[-] --> fillAfter.keys←oc:10-31,fillAfter←oc:10-20,fillAfter.keys.§$s~0:keys.§$s",
                summary(X, "fillAfter"));
    }

    private TypeInfo analyze() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        new LinkComputerImpl(javaInspector, LinkComputer.Options.PRODUCTION).doPrimaryType(X);
        return X;
    }

    private static String summary(TypeInfo X, String name) {
        MethodInfo m = X.methods().stream().filter(mi -> mi.name().equals(name)).findFirst().orElseThrow();
        return m.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS, MethodLinkedVariablesImpl.class)
                .toString();
    }
}
