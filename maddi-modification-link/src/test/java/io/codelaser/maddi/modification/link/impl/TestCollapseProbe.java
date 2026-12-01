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

import java.util.Map;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/**
 * The probe of "collapse instead of delete" (CollapseProbe, gate COLLAPSEPROBE) sees both deletions of the export:
 * a path round a field cycle ({@code n.next.next.value}) and the faces of a created object
 * ({@code fillAfter}, the shape of TestSummaryObjectCreationFaces). The probe counts against the export by deletion,
 * so the test switches collapse off (NOCOLLAPSEEXPORT): with collapse on, the collapsed links are among the kept ones.
 */
public class TestCollapseProbe extends CommonTest {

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
        CollapseProbe.ON = System.getenv("COLLAPSEPROBE") != null;
        CollapseProbe.reset();
        ExportCollapse.ON = !Gate.isSet("NOCOLLAPSEEXPORT");
    }

    @Test
    public void test() {
        CollapseProbe.ON = true;
        ExportCollapse.ON = false;
        CollapseProbe.reset();
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        new LinkComputerImpl(javaInspector, LinkComputer.Options.PRODUCTION).doPrimaryType(X);
        Map<String, Long> totals = CollapseProbe.totals();
        System.out.println(CollapseProbe.report());
        // deep: 'deep←0:n.next.next.value' and its mirror on the parameter, collapsed onto 'n.next'; fillAfter: the three
        // faces of 'oc:15-31' (TestSummaryObjectCreationFaces lists them under KEEPOCFACES), collapsed onto the marker
        assertEquals("{kept links=5, deleted (oc face)=3, deleted (field cycle)=2, collapse: new pairs=5, "
                     + "collapse: absorbed=0, collapse: trivial=0, collapse: nested=0, modified deleted=0, "
                     + "modified: new prefixes=0, assigned deleted=0, assigned: new prefixes=0}", totals.toString());
    }
}
