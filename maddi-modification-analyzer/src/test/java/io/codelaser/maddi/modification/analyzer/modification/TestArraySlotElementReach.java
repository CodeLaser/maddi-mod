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
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * CodeLaser/maddi-mod#238. An object put into a local array is the object of the array's slot and one of its
 * elements: modifying {@code a[0]}, or the loop variable of a for-each over the array, modifies it. The engine said
 * so; the reachability pass stopped at the array. {@code readOnly} is the control.
 */
public class TestArraySlotElementReach extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            public class X {
                static class Conn { int n; void set() { n++; } }
                static void inline(Conn c) { Conn[] a = {c}; a[0].set(); }
                static void inlineLoop(Conn c) { Conn[] a = {c}; for (Conn x : a) x.set(); }
                static void slotLoop(Conn c) { Conn[] a = new Conn[1]; a[0] = c; for (Conn x : a) x.set(); }
                static int readOnly(Conn c) { Conn[] a = {c}; return a[0].n; }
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
        for (String name : new String[]{"inline", "inlineLoop", "slotLoop", "readOnly"}) {
            MethodInfo m = X.findUniqueMethod(name, 1);
            sb.append(name).append('=').append(m.parameters().getFirst().isUnmodified() ? "U" : "M").append(' ');
        }
        assertEquals("inline=M inlineLoop=M slotLoop=M readOnly=U ", sb.toString(),
                "modification reachability " + (modificationViaReachability ? "on" : "off"));
    }
}
