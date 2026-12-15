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
import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.IteratingAnalyzer;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * Stream.collect(Supplier, BiConsumer, BiConsumer), the dynamic check's 2h on TestCallResults' CC.deprecated:
 * <ul>
 *     <li>the accumulator modifies its first parameter, the container the supplier made, not the element it is handed
 *     second: the call does not modify the stream's elements, nor the owner of its source (MethodModification
 *     .receivesElement, gate NOSAMELEMENTPARAM; a Consumer handed the elements, forEach, still does);</li>
 *     <li>the result may hold the elements: 'result.§ ∩ object.§ts', so handing out a map of the mutable elements of
 *     a field is dependence (LinkMethodCall.accumulatorReturnValue, gate NOACCUMULATORRESULT). The sound reading,
 *     not a precise one: an accumulator that puts nothing in still links (noop).</li>
 * </ul>
 */
public class TestStreamCollectAccumulator extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            class CC {
                static class Plugin { String url; Plugin(String url) { this.url = url; } void touch() { url = "t"; } }
                private final List<Plugin> plugins = new ArrayList<>();
                private final List<String> names = new ArrayList<>();
                void add() { plugins.add(new Plugin(null)); names.add("n"); }
                Map<Plugin, String> deprecated() {
                    return plugins.stream().collect(LinkedHashMap::new, (map, plugin) -> map.put(plugin, plugin.url), Map::putAll);
                }
                List<Plugin> list() {
                    return plugins.stream().collect(ArrayList::new, (l, p) -> l.add(p), (a, b) -> a.addAll(b));
                }
                List<Plugin> methodReferences() {
                    return plugins.stream().collect(ArrayList::new, ArrayList::add, ArrayList::addAll);
                }
                List<String> strings() {
                    return names.stream().collect(ArrayList::new, ArrayList::add, ArrayList::addAll);
                }
                List<Plugin> noop() {
                    return plugins.stream().collect(ArrayList::new, (l, p) -> { }, (a, b) -> { });
                }
                void touchAll() {
                    plugins.stream().forEach(p -> p.touch());
                }
            }
            """;

    private static final String EXPECTED = "deprecated=true @Dependent, list=true @Dependent, "
                                           + "methodReferences=true @Dependent, strings=true @Independent, "
                                           + "noop=true @Dependent, touchAll=false";

    @Test
    public void production() {
        assertEquals(EXPECTED, run(new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(30)
                .setModificationViaReachability(true).setFinishPessimistically(true).build()));
    }

    @Test
    public void withoutReachability() {
        assertEquals(EXPECTED, run(new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(30)
                .setFinishPessimistically(true).build()));
    }

    private String run(IteratingAnalyzer.Configuration configuration) {
        TypeInfo cc = javaInspector.parse("a.b.CC", INPUT);
        List<Info> ao = prepWork(cc);
        new IteratingAnalyzerImpl(javaInspector, configuration).analyze(ao);
        return List.of("deprecated", "list", "methodReferences", "strings", "noop", "touchAll").stream()
                .map(n -> {
                    MethodInfo m = cc.findUniqueMethod(n, 0);
                    return n + "=" + m.isNonModifying() + (m.isVoid() ? "" : " " + m.analysis()
                            .getOrDefault(PropertyImpl.INDEPENDENT_METHOD, ValueImpl.IndependentImpl.DEPENDENT));
                })
                .collect(Collectors.joining(", "));
    }
}
