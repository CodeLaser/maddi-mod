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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;

/**
 * CodeLaser/maddi#91: a method's summary must not carry the deep FACES of the objects it creates ('fillAfter.keys.§m ≡ oc:15-31.§m',
 * 'ret.selector.sorter.keys.§es ∩ oc:N.a.b.§es'). Such an object is anonymous to every caller: the caller reaches it
 * only through the return value or a parameter's fields, and those paths are in the summary already ('fillAfter.keys
 * ← oc:15-31' plus 'fillAfter.keys.§$s ~ 0:keys.§$s'). On timefold's selector factories the faces were 55 % of all
 * summary links, re-imported and re-exported by every caller up the chain (a 3,000-link summary, 24 methods at the
 * work ceiling per pass); dropping them at export took a pass from 653M to 282M work with no verdict moving on the
 * clone bench, the shadow bench or detekt.
 * <p>
 * What stays: the bare marker ('fillAfter ← oc:15-20', fresh-object provenance). No face at all, not even the
 * return value's own one-hop virtual provenance ('fillAfter ≻ oc:15-31.§$s'): keeping those ~450 links on timefold
 * cost two extra MODREACH re-derivation rounds (56 -> 101 iterations, 818 -> 1536 s), the whole slow-battery
 * budget. A consumer that needs where a returned object's elements came from reads the callee's return statement,
 * where the statement-level links are intact. Gate KEEPOCFACES restores the old export (A/B only).
 * <p>
 * PRODUCTION options: object creations are tracked (TEST switches them off, so it never sees a marker).
 */
public class TestSummaryObjectCreationFaces extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            import java.util.function.Supplier;
            class X {
                static class Sorter { final List<String> keys; Supplier<String> first; Sorter(List<String> keys) { this.keys = keys; } }
                static class Selector {
                    final Sorter sorter; final List<String> names;
                    Selector(Sorter sorter, List<String> names) { this.sorter = sorter; this.names = names; }
                }
                static class Holder { Selector selector; int size; Holder(Selector selector, int size) { this.selector = selector; this.size = size; } }

                // A: the created object's collection is filled from the parameter after construction
                static Sorter fillAfter(List<String> keys) {
                    Sorter s = new Sorter(new ArrayList<>());
                    s.keys.addAll(keys);
                    return s;
                }
                // B: the created object is stored into a parameter's field (no return)
                static void storeInto(List<String> keys, Holder h) {
                    Sorter s = new Sorter(keys);
                    h.selector = new Selector(s, List.of());
                }
                // C: a lambda over the parameter is stored in the created object's field
                static Sorter withSupplier(List<String> keys) {
                    Sorter s = new Sorter(List.of());
                    s.first = () -> keys.get(0);
                    return s;
                }
                // D: the created object is returned wrapped one level deeper, its field assigned from the parameter
                static Holder wrap(List<String> keys, List<String> names, boolean sorted) {
                    Sorter sorter;
                    if (sorted) {
                        sorter = new Sorter(keys);
                    } else {
                        sorter = new Sorter(List.of());
                    }
                    Selector selector = new Selector(sorter, names);
                    return new Holder(selector, keys.size());
                }
                // E: the caller of D
                static Holder top(List<String> keys, List<String> names) {
                    Holder h = wrap(keys, names, true);
                    h.size = 2;
                    return h;
                }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        LinkComputer tlc = new LinkComputerImpl(javaInspector, LinkComputer.Options.PRODUCTION);
        tlc.doPrimaryType(X);
        boolean pruned = !Gate.isSet("KEEPOCFACES");
        for (String name : new String[]{"fillAfter", "storeInto", "withSupplier", "wrap", "top"}) {
            String s = summary(X, name);
            assertFalse(s.contains("$__sv_"), name + " summary carries a shared-variable rep: " + s);
            if (pruned) {
                assertFalse(s.matches("(?s).*oc:\\d+-\\d+\\..*"), name + " summary carries a face of an object-creation marker: " + s);
            }
        }
        if (pruned) {
            // with KEEPOCFACES: [0:keys.§$s~oc:15-31.§$s] --> ..., fillAfter≻oc:15-31.§$s, ..., fillAfter.keys.§m≡oc:15-31.§m
            // collapse at the export (#158, TestExportCollapse): 'fillAfter≻oc:15-31.§$s' and '0:keys.§$s~oc:15-31.§$s'
            // survive on the marker as overlaps; under NOCOLLAPSEEXPORT the two '∩' links are absent
            String collapsed = ExportCollapse.ON ? "[0:keys.§es∩oc:15-31] --> " : "[-] --> ";
            assertEquals(collapsed + "fillAfter.keys←oc:15-31,fillAfter←oc:15-20,fillAfter.keys.§es~0:keys.§es"
                         + (ExportCollapse.ON ? ",fillAfter∩oc:15-31" : ""), summary(X, "fillAfter"));
            // with KEEPOCFACES: ..., withSupplier.first←Λoc:26-20.first, ...; collapse keeps it on the marker as '≤',
            // true and redundant next to 'withSupplier←oc:26-20', and left out (#285, NOCREATEDASSIGNEDONLY)
            assertEquals("[-] --> withSupplier.first←Λ$_fi2,withSupplier←oc:26-20"
                         + (ExportCollapse.ON && !ExportCollapse.CREATED_ASSIGNED_ONLY ? ",withSupplier.first≤oc:26-20" : ""), summary(X, "withSupplier"));
            // with KEEPOCFACES: ..., top.size←oc:39-16.size, ...; collapsed: 'top.size≤oc:39-16'
            // 'oc:43-20:43-42|..': the objects of the call at 43-20 (CodeLaser/maddi-mod#260)
            // the other links to these objects are left out (#285, NOCREATEDASSIGNEDONLY)
            assertEquals(ExportCollapse.ON && ExportCollapse.CREATED_ASSIGNED_ONLY
                    ? "[-, -] --> top.selector←oc:43-20:43-42|38-29,top.size←$_ce2,top.selector.names←1:names,"
                      + "top←oc:43-20:43-42|39-16,top.selector.names.§m≡1:names.§m"
                    : "[-, -] --> top.selector≈oc:43-20:43-42|34-22,top.selector≈oc:43-20:43-42|36-22,top.selector←oc:43-20:43-42|38-29,top.size←$_ce2,"
                         + "top.selector.names←1:names,top≈oc:43-20:43-42|34-22,top≈oc:43-20:43-42|36-22,top←oc:43-20:43-42|39-16,top.selector.names.§m≡1:names.§m"
                         + (ExportCollapse.ON ? ",top.size≤oc:43-20:43-42|39-16" : ""), summary(X, "top"));
        }
        // the object stored into a parameter's field keeps its path spelled on the parameter, in both modes
        // the parameter that is stored there does not say so without OWNERNAMES=all (CodeLaser/maddi-mod#118)
        assertEquals("[-, 1:h*.selector←oc:22-22,1:h*.selector.sorter←oc:21-20,1:h*.selector.sorter.keys←0:keys,"
                     + "1:h*.selector.sorter.keys.§m≡0:keys.§m] --> -", summary(X, "storeInto"));
    }

    private static String summary(TypeInfo X, String name) {
        MethodInfo m = X.methods().stream().filter(mi -> mi.name().equals(name)).findFirst().orElseThrow();
        MethodLinkedVariables mlv = m.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS, MethodLinkedVariablesImpl.class);
        assertNotNull(mlv);
        return mlv.toString();
    }
}
