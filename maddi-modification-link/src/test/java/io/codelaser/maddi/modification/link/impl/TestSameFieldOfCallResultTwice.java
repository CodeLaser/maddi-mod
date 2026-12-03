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

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

/**
 * The same field read twice on the result of the same call, {@code s.holder(key).items}: once as the iterable of a
 * for-each loop, once indexed. Each read is its own FieldReference object, but both print as
 * {@code s.holder(key).items}, and LinkGraph.compute failed its assertion that every node of the graph prints
 * differently.
 */
public class TestSameFieldOfCallResultTwice extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            class X {
                static class Item { }
                static class Holder { Item[] items; }
                interface Source { Holder holder(Object key); }

                static List<Item> loopOverElement(Source s, Object key) {
                    List<Item> result = new ArrayList<>();
                    for (Item item : s.holder(key).items) {
                        result.add(item);
                    }
                    result.add(s.holder(key).items[0]);
                    return result;
                }
            }
            """;

    @Test
    public void linkingDoesNotThrow() {
        TypeInfo x = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(x);
        LinkComputerImpl lc = new LinkComputerImpl(javaInspector);
        MethodInfo method = x.findUniqueMethod("loopOverElement", 2);
        assertDoesNotThrow(() -> lc.doMethod(method), "linking a.b.X.loopOverElement threw");
    }
}
