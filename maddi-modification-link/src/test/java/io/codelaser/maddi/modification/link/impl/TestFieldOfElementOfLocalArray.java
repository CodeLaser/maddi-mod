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

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/**
 * CodeLaser/maddi-mod#201: a field of an element of a local array, {@code Token[] array = tokens.tokens;
 * return array[0].ids;}, linked to nothing in the summary. The field is rooted in the local 'array', and the
 * summary respells such a field through the members of its scope's group (WriteLinksAndModification.addScopeAliases,
 * #107), which went through fields only. Now also through an element's array: 'array[0]' is '0:tokens.tokens[0]'.
 * The field-only shapes ('fieldOfLocal', 'fieldOfFieldOfLocal') are the controls. Gate NOELEMFIELD.
 */
public class TestFieldOfElementOfLocalArray extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            class X {
                static class Token { List<Long> ids = new ArrayList<>(); }
                static class Tokens {
                    private final Token[] tokens = new Token[4];
                    Token[] tokens() { return tokens; }
                }
                static class Holder { Token token; }
                static class Holders { Holder holder; }

                static List<Long> viaGetterAndLocal(Tokens tokens) {
                    Token[] array = tokens.tokens();
                    Token first = array[0];
                    return first.ids;
                }
                static List<Long> viaGetter(Tokens tokens) {
                    Token[] array = tokens.tokens();
                    return array[0].ids;
                }
                static List<Long> viaLocal(Tokens tokens) {
                    Token[] array = tokens.tokens;
                    Token first = array[0];
                    return first.ids;
                }
                static List<Long> nested(Token[][] aa) {
                    Token[] array = aa[0];
                    return array[0].ids;
                }
                static void store(Tokens tokens, List<Long> ids) {
                    Token[] array = tokens.tokens;
                    Token first = array[0];
                    first.ids = ids;
                }
                static List<Long> elementParameter(Token[] array) {
                    Token first = array[0];
                    return first.ids;
                }
                static List<Long> fieldOfLocal(Holder h) {
                    Token t = h.token;
                    return t.ids;
                }
                static List<Long> fieldOfFieldOfLocal(Holders hs) {
                    Holder h = hs.holder;
                    return h.token.ids;
                }
            }
            """;

    private static String mlv(TypeInfo x, String method, int n) {
        return String.valueOf(x.findUniqueMethod(method, n).analysis()
                .getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS, MethodLinkedVariablesImpl.class));
    }

    @Test
    public void test() {
        TypeInfo x = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(x);
        new LinkComputerImpl(javaInspector).doPrimaryType(x);

        assertEquals("[0:tokens.tokens[0]∈0:tokens.tokens] --> viaGetterAndLocal←0:tokens.tokens[0].ids"
                     // as TestPrimaryOfElementOfCallResult.idsOfFirst
                     + (!Gate.isSet("NOELEMSIB") ? ",viaGetterAndLocal≤0:tokens.tokens" : ""),
                mlv(x, "viaGetterAndLocal", 1));
        assertEquals("[0:tokens.tokens[0]∈0:tokens.tokens] --> viaGetter←0:tokens.tokens[0].ids",
                mlv(x, "viaGetter", 1));
        assertEquals("[0:tokens.tokens[0]∈0:tokens.tokens] --> viaLocal←0:tokens.tokens[0].ids"
                     + (!Gate.isSet("NOELEMSIB") ? ",viaLocal≤0:tokens.tokens" : ""),
                mlv(x, "viaLocal", 1));
        assertEquals("[0:aa[0][0]∈0:aa[0]] --> nested←0:aa[0][0].ids", mlv(x, "nested", 1));
        // a store through the element: the parameter's row names the field the value went to
        assertEquals(!Gate.isSet("NOELEMSIB")
                        ? "[0:tokens.tokens*≥1:ids,0:tokens.tokens*[0]∈0:tokens.tokens*, 1:ids→0:tokens.tokens*[0].ids,1:ids≤0:tokens.tokens*,1:ids≤0:tokens*] --> -"
                        : "[0:tokens.tokens*[0]∈0:tokens.tokens*, 1:ids→0:tokens.tokens*[0].ids] --> -",
                mlv(x, "store", 2));

        // the controls: an element of a parameter, fields of locals
        assertEquals("[-] --> elementParameter←0:array[0].ids,elementParameter≤0:array", mlv(x, "elementParameter", 1));
        assertEquals("[-] --> fieldOfLocal←0:h.token.ids", mlv(x, "fieldOfLocal", 1));
        assertEquals("[-] --> fieldOfFieldOfLocal←0:hs.holder.token.ids", mlv(x, "fieldOfFieldOfLocal", 1));
    }
}
