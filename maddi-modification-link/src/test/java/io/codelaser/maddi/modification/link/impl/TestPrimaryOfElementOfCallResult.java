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
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;
import io.codelaser.maddi.modification.prepwork.variable.VariableData;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;

/**
 * A local holding an element of an array returned by a call, {@code Token last = path.tokens()[n]}, then a call on a
 * field of that local (CodeLaser/maddi-mod#197).
 * <ol>
 *     <li>The element's DependentVariable has no array variable; Util.primary returned null for it, and the link
 *     computation threw NullPointerException (Objects.requireNonNull in LinksImpl's constructor). The element is
 *     now its own primary, as a field of a call result is; TestElementOfCallResult (maddi-modification-prepwork)
 *     has the walkers of Util.</li>
 *     <li>Not throwing, the links still stopped at the call: built on the element before evaluation,
 *     {@code first = tokens.tokens()[0]} linked {@code first} to {@code tokens.tokens()[0]}, not to the inlined
 *     getter's {@code 0:tokens.tokens[0]}. Neither the returned {@code first.ids} nor the modified one reached the
 *     parameter, where the same code without the local ({@code tokens.tokens()[0].ids}), and a field of a call
 *     result through a local ({@code hs.holder().token}), do. Gate NOEVALELEMENT.</li>
 * </ol>
 */
public class TestPrimaryOfElementOfCallResult extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.Iterator;
            import java.util.List;
            class X {
                static class Token {
                    private final List<Long> ids = new ArrayList<>();
                    List<Long> getIds() { return ids; }
                }
                interface Path { Token[] tokens(); }
                static class Tokens {
                    private final Token[] tokens = new Token[4];
                    Token[] tokens() { return tokens; }
                }
                static class Holder { private final Token token = new Token(); }
                static class Holders { private final Holder holder = new Holder(); Holder holder() { return holder; } }

                static void iterateLast(Path path) {
                    Token last = path.tokens()[path.tokens().length - 1];
                    Iterator<Long> it = last.getIds().iterator();
                    it.next();
                }

                static void iterateLastField(Path path) {
                    Token last = path.tokens()[path.tokens().length - 1];
                    Iterator<Long> it = last.ids.iterator();
                    it.next();
                }

                static List<Long> idsOfFirst(Tokens tokens) {
                    Token first = tokens.tokens()[0];
                    return first.ids;
                }

                static void addToFirst(Tokens tokens) {
                    Token first = tokens.tokens()[0];
                    first.ids.add(3L);
                }

                static List<Long> idsOfFirstDirect(Tokens tokens) {
                    return tokens.tokens()[0].ids;
                }

                static void addToFirstDirect(Tokens tokens) {
                    tokens.tokens()[0].ids.add(3L);
                }

                static void addToFirstViaLocal(Tokens tokens) {
                    Token[] array = tokens.tokens();
                    Token first = array[0];
                    first.ids.add(3L);
                }

                static List<Long> idsOfHolder(Holders hs) {
                    Token t = hs.holder().token;
                    return t.ids;
                }

                static void addToHolder(Holders hs) {
                    Token t = hs.holder().token;
                    t.ids.add(3L);
                }
            }
            """;

    private TypeInfo x() {
        TypeInfo x = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(x);
        new LinkComputerImpl(javaInspector).doPrimaryType(x);
        return x;
    }

    private static String links(MethodInfo mi, int statement, String variable) {
        VariableData vd = VariableDataImpl.of(mi.methodBody().statements().get(statement));
        return vd.variableInfo(variable).linkedVariables().toString();
    }

    private static String mlv(TypeInfo x, String method) {
        MethodLinkedVariables mlv = x.findUniqueMethod(method, 1).analysis()
                .getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS, MethodLinkedVariablesImpl.class);
        return String.valueOf(mlv);
    }

    // an abstract Path.tokens(): the element links to nothing of 'path', but the method no longer throws, and the
    // element keeps its own index ('.length', not the array itself)
    @Test
    public void unknownArray() {
        TypeInfo x = x();
        MethodInfo viaGetter = x.findUniqueMethod("iterateLast", 1);
        assertEquals("last.ids.§es⊇it.§es,last.ids.§es←path.tokens()[path.tokens().length-1].ids.§es," +
                     "last.ids.§m☷it.§m,last←path.tokens()[path.tokens().length-1]", links(viaGetter, 1, "last"));
        assertEquals("it.§es⊆path.tokens()[path.tokens().length-1].ids.§es,it.§es⊆last.ids.§es,it.§m☷last.ids.§m",
                links(viaGetter, 1, "it"));
        assertEquals("[-] --> -", mlv(x, "iterateLast"));

        MethodInfo viaField = x.findUniqueMethod("iterateLastField", 1);
        assertEquals("it.§es⊆path.tokens()[path.tokens().length-1].ids.§es,it.§es⊆last.ids.§es,it.§m☷last.ids.§m",
                links(viaField, 1, "it"));
        assertEquals("[-] --> -", mlv(x, "iterateLastField"));
    }

    // an inlined getter: the element is 'tokens.tokens[0]', and the returned field links to the parameter
    @Test
    public void returned() {
        TypeInfo x = x();
        assertEquals("first∈0:tokens.tokens,first←0:tokens.tokens[0]",
                links(x.findUniqueMethod("idsOfFirst", 1), 0, "first"));
        assertEquals("[0:tokens.tokens[0]∈0:tokens.tokens] --> idsOfFirst←0:tokens.tokens[0].ids,idsOfFirst≤0:tokens.tokens",
                mlv(x, "idsOfFirst"));
        // without the local
        assertEquals("[0:tokens.tokens[0]∈0:tokens.tokens] --> idsOfFirstDirect←0:tokens.tokens[0].ids",
                mlv(x, "idsOfFirstDirect"));
        // a field of a call result through a local
        assertEquals("[-] --> idsOfHolder←0:hs.holder.token.ids", mlv(x, "idsOfHolder"));
    }

    // the element's field modified: the parameter's array is ('0:tokens.tokens*')
    @Test
    public void modified() {
        TypeInfo x = x();
        assertEquals("first∈0:tokens.tokens,first←0:tokens.tokens[0],first.ids.§es∋$_ce1," +
                     "first.ids.§es≤0:tokens.tokens,first.ids.§es←0:tokens.tokens[0].ids.§es", links(x.findUniqueMethod("addToFirst", 1), 1, "first"));
        assertEquals("[0:tokens.tokens*[0]*∈0:tokens.tokens*,0:tokens.tokens*[0]*.ids.§es∋$_ce1," +
                     "0:tokens.tokens*[0]*.ids.§es≤0:tokens.tokens*," +
                     "0:tokens.tokens*[0]*.ids.§es≺0:tokens.tokens*[0]*] --> -",
                mlv(x, "addToFirst"));
        // without the local; with a local for the array
        assertEquals("[0:tokens.tokens*[0]*∈0:tokens.tokens*,0:tokens.tokens[0].ids*.§es∋$_ce1] --> -",
                mlv(x, "addToFirstDirect"));
        // ELEMSIB: what addToFirst has
        assertEquals("[0:tokens.tokens*[0]∈0:tokens.tokens*" + (!Gate.isSet("NOELEMSIB")
                ? ",0:tokens.tokens*[0].ids.§es∋$_ce1,0:tokens.tokens*[0].ids.§es≤0:tokens.tokens*,"
                  + "0:tokens.tokens*[0].ids.§es≺0:tokens.tokens*[0]" : "") + "] --> -", mlv(x, "addToFirstViaLocal"));
        // a field of a call result through a local
        assertEquals("[0:hs.holder.token*.ids.§es∋$_ce0,0:hs.holder.token*.ids.§es≺0:hs.holder.token*] --> -",
                mlv(x, "addToHolder"));
    }
}
