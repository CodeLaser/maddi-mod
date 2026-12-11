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
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * A link made in a try block, and a modification through it in that try's catch or finally block. Prepwork started
 * every sub-block of a try statement from the try statement's own variables, as the branches of an if: a variable
 * first met in the try block was unknown in the catch and finally blocks. The link engine visits a statement's
 * variables only, so at {@code box.list.clear()} it never marked {@code p}, although the graph held
 * {@code box.list ← p}: {@code p} came out unmodified in the default mode.
 * <p>
 * A catch or finally block now also knows the variables the try block (and, for finally, the catch blocks) met
 * first (MethodAnalyzer.doTryBlocks; gate NOTRYBLOCKVARIABLES). {@code vB}, where the link is made before the try,
 * was right already.
 */
public class TestTryBlockModification extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            class X {
                static class Item { Object o; }
                static class Box { List<Item> list = new ArrayList<>(); }
                static void vA(Box box, List<Item> p) {
                    try { box.list = p; } finally { box.list.clear(); }
                }
                static void vB(Box box, List<Item> p) {
                    box.list = p;
                    try { System.out.println("x"); } finally { box.list.clear(); }
                }
                static void vE(Box box, List<Item> p) {
                    try { box.list = p; } catch (RuntimeException e) { box.list.clear(); }
                }
                static void vH(Box box, List<Item> p) {
                    List<Item> l = null;
                    try { l = p; } finally { l.clear(); }
                }
                static void fin(Box box, List<Item> p) {
                    try {
                        if (p.isEmpty()) { box.list = p; return; }
                        System.out.println("x");
                    } finally {
                        box.list.clear();
                    }
                }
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
        for (String m : List.of("vA", "vB", "vE", "vH", "fin")) {
            var v = X.findUniqueMethod(m, 2).parameters().get(1).analysis()
                    .getOrNull(PropertyImpl.UNMODIFIED_PARAMETER, ValueImpl.BoolImpl.class);
            sb.append(m).append(".p=").append(v == null ? "?" : v.isTrue() ? "NM" : "M").append(' ');
        }
        assertEquals("vA.p=M vB.p=M vE.p=M vH.p=M fin.p=M ", sb.toString(),
                "modReach=" + modificationViaReachability);
    }
}
