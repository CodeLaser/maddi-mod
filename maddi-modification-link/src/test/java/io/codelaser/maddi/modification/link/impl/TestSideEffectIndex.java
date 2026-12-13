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

import static io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.METHOD_LINKS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;

/**
 * CodeLaser/maddi-mod#188: a container that stores an item at 'children[count++]' and sets the item's back-link
 * ('item.parent = this'). The element at a side-effecting index was spelled out with its index expression, which every
 * call nested one level deeper through the back-link, and link work grew polynomially in the number of calls. Such an
 * element is now an element at a local index: lifted to '∈' in the summary, never re-spelled in a caller.
 */
public class TestSideEffectIndex extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            public class P {
                static class Block { Container parent; int end; }
                static class Container extends Block {
                    Block[] children = new Block[4]; int count;
                    void add(Block item) {
                        children[count++] = item;
                        item.parent = this;
                    }
                }
                static void six(Container document) {
                    Container c0 = new Container(); document.add(c0);
                    Container c1 = new Container(); c0.add(c1);
                    Container c2 = new Container(); c1.add(c2);
                    Container c3 = new Container(); c2.add(c3);
                    Container c4 = new Container(); c3.add(c4);
                    Container c5 = new Container(); c4.add(c5);
                }
            }
            """;

    @DisplayName("an element at 'count++' is an element of the array in the summary, and is not nested by callers")
    @Test
    public void test() {
        TypeInfo P = javaInspector.parse("a.b.P", INPUT);
        prepAnalyzer.doPrimaryType(P);
        LinkComputerImpl tlc = new LinkComputerImpl(javaInspector);
        TypeInfo container = P.findSubType("Container");
        container.methods().forEach(m -> m.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(m)));
        String add = container.findUniqueMethod("add", 1).analysis()
                .getOrNull(METHOD_LINKS, MethodLinkedVariablesImpl.class).toString();
        assertTrue(add.contains("0:item*∈this.children*"), add);
        assertFalse(add.contains("count++"), add);

        MethodInfo six = P.findUniqueMethod("six", 1);
        String summary = six.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(six)).toString();
        // #174: the int 'count' is no part of what the array holds (was '0:document.children*≥0:document*.count')
        assertEquals("[-] --> -", summary);
        // the statement-level links of the last statement: no element spelled with an index expression
        VariableDataImpl.of(six.methodBody().lastStatement()).variableInfoStream().forEach(vi ->
                assertFalse(vi.linkedVariables().toString().contains("count++"), vi.variable() + ": "
                                                                                 + vi.linkedVariables()));
    }
}
