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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.impl.LinkEndInterner;

/**
 * CodeLaser/maddi-mod#195: an abstract method demanded through recurseMethod (a caller's computation needs its summary
 * before any pass computed it) is summarised shallow, from its properties, as doMethod does. Computed as a body it
 * stored '[-] --> -' with modified=[]; a summary's modified set can only shrink, so the shallow [this] was refused
 * for good. Whether the demand came first depended on the pass order (Guava's Network.incidentNodes). Gate
 * NOABSTRACTDEMAND.
 */
public class TestAbstractOnDemand extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            interface Bag {
                void add(String s);
            }
            """;

    @DisplayName("an abstract method demanded before any pass is summarised shallow, and stored so")
    @Test
    public void test() {
        TypeInfo bag = javaInspector.parse("a.b.Bag", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(bag);
        LinkComputerImpl lc = new LinkComputerImpl(javaInspector, new LinkComputer.Options.Builder()
                .setRecurse(true).setCheckDuplicateNames(true).build());
        MethodInfo add = bag.findUniqueMethod("add", 1);
        MethodLinkedVariables demanded;
        try (LinkEndInterner _ = LinkEndInterner.open()) {
            demanded = lc.recurseMethod(add);
        }
        // undecided reads as modifying: the receiver is modified, as in the shallow summary of a later pass
        assertEquals("[this]", demanded.modified().toString());
        MethodLinkedVariables stored = add.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                MethodLinkedVariablesImpl.class);
        assertEquals(demanded, stored);
        assertEquals(demanded, lc.doMethod(add), "the shallow summary of a pass is the same value");
    }
}
