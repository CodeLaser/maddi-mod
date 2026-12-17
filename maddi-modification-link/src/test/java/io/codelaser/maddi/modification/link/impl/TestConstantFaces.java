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

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.statement.Statement;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.link.impl.idgraph.IdGraph;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.Links;
import io.codelaser.maddi.modification.prepwork.variable.VariableData;
import io.codelaser.maddi.modification.prepwork.variable.VariableInfo;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;

/**
 * Constant faces (#158, IdGraph.CONST_NO_FACES, default; KEEPCONSTFACES turns it off): no face of a constant marker enters a method's link graph. The shape
 * of guava's SubtypeTester.isSubtype: a callee's summary applied with a literal argument ('null', a format string)
 * puts the callee's links on that parameter's fields onto the constant ('$_ce0.§$s', '$_ce2.names').
 */
public class TestConstantFaces extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            class X {
                static class Tok {
                    final Object runtimeType; Object owner; List<String> names;
                    Tok(Object t) { runtimeType = t; }
                }
                static Tok of(Object t) {
                    Tok k = new Tok(t);
                    k.owner = String.class;
                    k.names = List.of("a", "b");
                    return k;
                }
                static Object use(Object a, Object b, boolean c) {
                    Tok x = of(a);
                    Tok y = of(b);
                    Tok z = c ? x : y;
                    List<String> n = z.names;
                    Object o = z.owner;
                    return c ? o : n;
                }
                static void copyInto(List<Object> dst, List<Object> src) { dst.addAll(src); }
                static Tok wrap(Object a, Tok b) { Tok t = new Tok(a); t.names = b.names; return t; }
                static Object args(List<Object> dst) {
                    copyInto(dst, null);
                    Tok t = wrap("%s is a subtype of %s", null);
                    return t;
                }
                static List<String> copy(Tok t) {
                    List<String> l = new ArrayList<>(t.names);
                    l.add("c");
                    return l;
                }
            }
            """;

    private static final Pattern FACE = Pattern.compile("\\$_ce\\d+\\.");

    @AfterEach
    public void restore() {
        IdGraph.CONST_NO_FACES = !Gate.isSet("KEEPCONSTFACES");
    }

    @Test
    public void off() {
        IdGraph.CONST_NO_FACES = false;
        List<String> faces = faces();
        System.out.println("off: " + faces.size() + " " + faces);
        // 'copyInto(dst, null)' gives 'dst.§$s ~ $_ce0.§$s'; 'wrap(.., null)' gives 't.names ← $_ce2.names'
        assertEquals(9, faces.size());
    }

    @Test
    public void on() {
        IdGraph.CONST_NO_FACES = true;
        List<String> faces = faces();
        System.out.println("on: " + faces.size() + " " + faces);
        assertEquals(List.of(), faces);
    }

    // every statement-level link of 'use' and 'copy' with an end that is a face of a constant
    private List<String> faces() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        new LinkComputerImpl(javaInspector, LinkComputer.Options.PRODUCTION).doPrimaryType(X);
        List<String> out = new ArrayList<>();
        for (String name : new String[]{"use", "copy", "args"}) {
            MethodInfo m = X.methods().stream().filter(mi -> mi.name().equals(name)).findFirst().orElseThrow();
            for (Statement st : m.methodBody().statements()) {
                VariableData vd = VariableDataImpl.of(st);
                if (vd == null) continue;
                for (VariableInfo vi : vd.variableInfoIterable()) {
                    Links links = vi.linkedVariables();
                    if (links == null) continue;
                    links.forEach(l -> {
                        String s = l.toString();
                        if (FACE.matcher(s).find()) out.add(name + "@" + st.source().index() + " " + s);
                    });
                }
            }
        }
        return out;
    }
}
