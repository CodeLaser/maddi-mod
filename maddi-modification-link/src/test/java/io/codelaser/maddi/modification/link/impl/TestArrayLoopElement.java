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
import java.util.HashMap;
import java.util.Map;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;

/**
 * #234: a for-each over an array of a plain type links its loop variable to an element of the array, as one over a
 * type-parameter array always did. It went down the Iterable path ('a.iterator().next()'), which an array does not
 * have: the loop variable was linked to nothing, and modifying it reached neither the array nor what it holds.
 * Gate NOARRAYLOOPELEMENT.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class TestArrayLoopElement extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            public class X {
                static class Conn { int n; void set() { n++; } }
                static void setAll(Conn[] cs) { for (Conn c : cs) c.set(); }
                static void initializer(Conn c) { Conn[] a = {c}; for (Conn x : a) x.set(); }
                static void slot(Conn c) { Conn[] a = new Conn[1]; a[0] = c; for (Conn x : a) x.set(); }
                static void list(Conn c) { List<Conn> a = new ArrayList<>(); a.add(c); for (Conn x : a) x.set(); }
                static void readOnly(Conn c) { Conn[] a = {c}; int s = 0; for (Conn x : a) s += x.n; }
            }
            """;

    private Map<String, String> cache;

    private String mlv(String name) {
        if (cache == null) {
            TypeInfo c = javaInspector.parse("a.b.X", INPUT);
            new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(c);
            LinkComputerImpl lc = new LinkComputerImpl(javaInspector);
            cache = new HashMap<>();
            c.methodStream().forEach(m -> {
                MethodLinkedVariables mlv = lc.doMethod(m);
                cache.put(m.name(), mlv + "  MOD[" + mlv.sortedModifiedString() + "]");
            });
        }
        return cache.get(name);
    }

    @DisplayName("the loop variable modified: the parameter's array is")
    @Test
    public void setAll() {
        assertEquals("[-] --> -  MOD[a.b.X.setAll(a.b.X.Conn[]):0:cs]", mlv("setAll"));
    }

    @DisplayName("an array built from an initializer: modifying its loop variable modifies what was put in")
    @Test
    public void initializer() {
        // was 'MOD[]'
        assertEquals("[-] --> -  MOD[a.b.X.initializer(a.b.X.Conn):0:c]", mlv("initializer"));
    }

    @DisplayName("an array filled slot by slot, the same")
    @Test
    public void slot() {
        // was 'MOD[]'
        assertEquals("[-] --> -  MOD[a.b.X.slot(a.b.X.Conn):0:c]", mlv("slot"));
    }

    @DisplayName("as it always was for a list")
    @Test
    public void list() {
        assertEquals("[-] --> -  MOD[a.b.X.list(a.b.X.Conn):0:c]", mlv("list"));
    }

    @DisplayName("a loop that only reads modifies nothing")
    @Test
    public void readOnly() {
        assertEquals("[-] --> -  MOD[]", mlv("readOnly"));
    }
}
