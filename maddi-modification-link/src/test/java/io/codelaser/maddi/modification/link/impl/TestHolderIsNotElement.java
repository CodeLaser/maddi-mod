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
 * CodeLaser/maddi-mod#181. {@code d.set(c.get(0))}, d an {@code AtomicReference}: a container whose only accessor
 * hands back one value has hidden content of multiplicity 1, so the link is {@code c.§ ∋ d.§$}, d's hidden content
 * an element of c. The ∋ rule (#62: modifying an element modifies its container deeply) took the element's first real
 * variable, d, for the element, and set's modification of d made c modified. Modifying d itself leaves what it holds
 * alone; only a modification of d's hidden content ({@code d.get().append(..)}) is one of c's element. With
 * {@code List.add} the link is {@code ~} and with {@code Optional.get} {@code ←}, so neither showed it. Gate
 * NOHOLDERISNOTELEMENT.
 * <p>
 * The same through a field of the element, {@code d.set(c.get().text)}: {@code c ≻ d.§$} and the derived
 * {@code c ≈ d}, through which d's modification reached c (the C# {@code descriptions.Add(condition.Description)}
 * over a list whose only accessor is {@code get_Item}).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class TestHolderIsNotElement extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            import java.util.concurrent.atomic.AtomicReference;
            public class C {
                static class Cond { String text; StringBuilder sb; }
                void ref(AtomicReference<StringBuilder> d, List<StringBuilder> c) { d.set(c.get(0)); }
                void refLocal(AtomicReference<StringBuilder> d, List<StringBuilder> c) { StringBuilder e = c.get(0); d.set(e); }
                void list(List<StringBuilder> d, List<StringBuilder> c) { d.add(c.get(0)); }
                void refField(AtomicReference<String> d, AtomicReference<Cond> c) { d.set(c.get().text); }
                void refFieldDeep(AtomicReference<StringBuilder> d, AtomicReference<Cond> c) { d.set(c.get().sb); d.get().append("x"); }
                void refDeep(AtomicReference<StringBuilder> d, List<StringBuilder> c) { d.set(c.get(0)); d.get().append("x"); }
            }
            """;

    private Map<String, String> cache;

    private String mod(String name) {
        if (cache == null) {
            TypeInfo c = javaInspector.parse("a.b.C", INPUT);
            new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(c);
            LinkComputerImpl lc = new LinkComputerImpl(javaInspector);
            cache = new HashMap<>();
            c.methodStream().filter(m -> m.typeInfo() == c).forEach(m -> {
                MethodLinkedVariables mlv = lc.doMethod(m);
                cache.put(m.name(), mlv.toString().replaceAll("a\\.b\\.C\\.[a-zA-Z]+\\([^)]*\\):", "")
                                    + "  MOD[" + mlv.sortedModifiedString()
                                            .replaceAll("a\\.b\\.C\\.[a-zA-Z]+\\([^)]*\\):", "") + "]");
            });
        }
        return cache.get(name);
    }

    private String modOnly(String name) {
        String s = mod(name);
        return s.substring(s.indexOf("MOD["));
    }

    @DisplayName("d.set(c.get(0)): d is modified, c is not")
    @Test
    public void ref() {
        assertEquals("[0:d*.§v∈1:c.§es, 1:c.§es∋0:d*.§v] --> -  MOD[0:d]", mod("ref"));
        assertEquals("[0:d*.§v∈1:c.§es, 1:c.§es∋0:d*.§v] --> -  MOD[0:d]", mod("refLocal"));
    }

    @DisplayName("the same with a list: '~', c not modified")
    @Test
    public void list() {
        assertEquals("[0:d*.§es~1:c.§es, 1:c.§es~0:d*.§es] --> -  MOD[0:d]", mod("list"));
    }

    @DisplayName("d.set(c.get().text): d shares with c only through its hidden content; d modified, c not")
    @Test
    public void refField() {
        assertEquals("MOD[0:d]", modOnly("refField"));
    }

    @DisplayName("d.set(c.get().sb), then d's hidden content modified: c's element's field is, so c is")
    @Test
    public void refFieldDeep() {
        // #212 RESPELLSCOPE (default): the field is also spelled through what 'c.get()' returns, 'c.§v.sb'
        assertEquals(Gate.isSet("NORESPELLSCOPE") ? "MOD[0:d, 1:c, c.get().sb]" : "MOD[0:d, 1:c, c.get().sb, c.§v.sb]",
                modOnly("refFieldDeep"));
    }

    @DisplayName("d's hidden content modified: one of c's elements is, so c is, deeply")
    @Test
    public void refDeep() {
        assertEquals("[0:d*.§v∈1:c*.§es, 1:c*.§es∋0:d*.§v] --> -  MOD[0:d, 1:c]", mod("refDeep"));
    }
}
