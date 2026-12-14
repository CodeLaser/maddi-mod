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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;

/**
 * A link that runs through a local of a block holds after the block: {@code if (c) { List<E> fs = first.get(1);
 * out.add(fs); }} puts elements of the receiver's lists in {@code out}, as the same two statements without the block
 * do (CodeLaser/maddi-mod#244, reduced from fernflower's SwitchStatement.mapEdgeIndicesToEdges).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class TestBlockLocalBetweenSurvivors extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            public class C {
                static class E { int n; }
                static class S {
                    final Map<String, List<E>> map = new HashMap<>();
                    List<E> get(int type) {
                        List<E> res;
                        if (type == 0) {
                            res = map.get("a");
                            res = res == null ? new ArrayList<>() : new ArrayList<>(res);
                        } else {
                            res = new ArrayList<>();
                            for (String k : map.keySet()) {
                                List<E> lst = map.get(k);
                                if (lst != null) res.addAll(lst);
                            }
                        }
                        return res;
                    }
                }
                S first;

                void noBlock(int[] values, List<List<E>> out) {
                    List<E> fs = first.get(1);
                    out.add(fs);
                }
                void inIf(int[] values, List<List<E>> out) {
                    if (values.length > 0) {
                        List<E> fs = first.get(1);
                        out.add(fs);
                    }
                }
                void inLoop(int[] values, List<List<E>> out) {
                    for (int v : values) {
                        List<E> fs = first.get(v);
                        out.add(fs);
                    }
                }
            }
            """;

    private Map<String, String> cache;

    private String mlv(String name) {
        if (cache == null) {
            TypeInfo c = javaInspector.parse("a.b.C", INPUT);
            new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(c);
            LinkComputerImpl lc = new LinkComputerImpl(javaInspector);
            cache = new HashMap<>();
            c.recursiveSubTypeStream().flatMap(TypeInfo::constructorAndMethodStream).forEach(m -> {
                MethodLinkedVariables mlv = lc.doMethod(m);
                cache.put(m.name(), mlv.toString());
            });
        }
        return cache.get(name);
    }

    @Test
    public void test() {
        String linked = "[-, 1:out*.§ess∩this.first.map.§<$$>s,1:out*.§ess∩this.first.map.§<$$>s[-1],"
                        + "1:out*.§ess∩this.first.map.§<$$>s[-2]] --> -";
        // the write-out keeps the nearest hop, 'out.§ess ≥ fs.§es', and the merge of the block lost what followed
        // from it when fs left scope. Gate NOSCOPEHOPS.
        String inBlock = System.getenv("NOSCOPEHOPS") != null ? "[-, -] --> -" : linked;
        assertEquals("[-] --> get.§es∩this.map.§<$$>s[-1],get.§es∩this.map.§<$$>s[-2]", mlv("get"));
        assertEquals(linked, mlv("noBlock"));
        assertEquals(inBlock, mlv("inIf"));
        assertEquals(inBlock, mlv("inLoop"));
    }
}
