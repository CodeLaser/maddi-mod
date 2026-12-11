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
 * CodeLaser/maddi-mod#234, the call site. A callee modifies the elements of the container it receives and not the
 * container ({@code setAll}: its parameter is modified, structurally unmodified). The object the caller put into
 * that container is one of those elements, so it is modified: through a new array, a local array, an assigned slot,
 * and a list.
 */
public class TestContainerArgumentElements extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            public class X {
                static class Conn { int n; void set() { n++; } }
                static void setAll(Conn[] cs) { for (Conn c : cs) c.set(); }
                static void viaNewArray(Conn c) { setAll(new Conn[]{c}); }
                static void viaLocal(Conn c) { Conn[] a = {c}; setAll(a); }
                static void viaSlot(Conn c) { Conn[] a = new Conn[1]; a[0] = c; setAll(a); }
                static void setAllList(List<Conn> cs) { for (Conn c : cs) c.set(); }
                static void viaList(Conn c) { List<Conn> a = new ArrayList<>(); a.add(c); setAllList(a); }
                static int readAll(Conn[] cs) { int s = 0; for (Conn c : cs) s += c.n; return s; }
                static int viaLocalRead(Conn c) { Conn[] a = {c}; return readAll(a); }
                static void clearAll(List<Conn> cs) { cs.clear(); }
                static void viaListCleared(Conn c) { List<Conn> a = new ArrayList<>(); a.add(c); clearAll(a); }
                static void slotOnly(Conn c) { Conn[] a = new Conn[1]; a[0] = c; }
                static void fillNull(Conn[] cs) { cs[0] = null; }
                static void viaFill(Conn c) { Conn[] a = {c}; fillNull(a); }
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
        for (String name : new String[]{"setAll", "viaNewArray", "viaLocal", "viaSlot", "setAllList", "viaList",
                "readAll", "viaLocalRead", "clearAll", "viaListCleared", "slotOnly", "viaFill"}) {
            MethodInfo m = X.findUniqueMethod(name, 1);
            sb.append(name).append('=').append(m.parameters().getFirst().isUnmodified() ? "U" : "M").append(' ');
        }
        // the last four: a callee that only reads, and one that modifies the list and not its elements
        // slotOnly: writing a slot modifies no element. viaFill: not exact, fillNull writes a slot only; an array has
        // no hidden content to tell the two apart, so a call of a method with a body that modifies it counts
        assertEquals("setAll=M viaNewArray=M viaLocal=M viaSlot=M setAllList=M viaList=M "
                     + "readAll=U viaLocalRead=U clearAll=M viaListCleared=U slotOnly=U viaFill=M ", sb.toString(),
                "modification reachability " + (modificationViaReachability ? "on" : "off"));
    }
}
