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

package io.codelaser.maddi.modification.analyzer.field;

import static io.codelaser.maddi.cst.impl.analysis.PropertyImpl.INDEPENDENT_PARAMETER;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.IteratingAnalyzer;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * An argument stored in a map that is itself an element of a field's container: {@code me.get(k).put(k, v)}. A list
 * or set in between was linked ('0:v ∈ inner.§es', the owner's spine 'inner ≻ inner.§es', 'inner ∈ this.le.§$$s[-2]');
 * a map in between was not, because its values are a slice of a face ('inner.§$$s[-2]'), and only a face got the spine
 * (Graph.addField). The argument kept no link to the field: a mutable one read @Independent, an Object one
 * @Independent instead of @Independent(hc=true). The dynamic check (rust repository, part 2h) contradicted it on
 * TestNullGraph's 'map.computeIfAbsent(service, ..).put(key, value)'. Gate NOSLICESPINE.
 */
public class TestNestedMapStoredArgument extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            import java.util.concurrent.ConcurrentHashMap;
            import java.util.concurrent.ConcurrentMap;
            class X {
                static class E { int n; void inc() { n++; } }
                private final Map<String, List<E>> le = new HashMap<>();
                private final Map<String, Map<String, E>> me = new HashMap<>();
                private final Map<String, Map<String, Object>> mo = new HashMap<>();
                private final List<Map<String, E>> lm = new ArrayList<>();
                private final ConcurrentMap<String, ConcurrentMap<String, Object>> cm = new ConcurrentHashMap<>();
                void inList(String k, E v) { le.get(k).add(v); }
                void inMap(String k, E v) { me.get(k).put("x", v); }
                void inMapLocal(String k, E v) { Map<String, E> inner = me.get(k); inner.put("x", v); }
                void objectInMap(String k, Object v) { mo.get(k).put("x", v); }
                void inListOfMaps(String k, E v) { lm.get(0).put(k, v); }
                void computed(String k, Object v) { cm.computeIfAbsent(k, x -> new ConcurrentHashMap<>()).put("x", v); }
            }
            """;

    private static final String EXPECTED = "inList=@Dependent inMap=@Dependent inMapLocal=@Dependent "
                                           + "objectInMap=@Independent(hc=true) inListOfMaps=@Dependent "
                                           + "computed=@Independent(hc=true)";

    /*
     The pessimistic one-pass bound: the mutable arguments are @Dependent already; the Object ones may still be undecided
     there, and so @Dependent, a value production can only raise. The gate shows in production only.
     */
    @Test
    public void onePass() {
        String verdicts = run(new IteratingAnalyzerImpl.ConfigurationBuilder().setFinishPessimistically(true).build());
        assertEquals("inList=@Dependent inMap=@Dependent inMapLocal=@Dependent inListOfMaps=@Dependent",
                java.util.Arrays.stream(verdicts.split(" ")).filter(v -> !v.matches("(objectInMap|computed)=.*"))
                        .collect(Collectors.joining(" ")));
    }

    @Test
    public void production() {
        assertEquals(EXPECTED, run(new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(30)
                .setModificationViaReachability(true).setFinishPessimistically(true).build()));
    }

    private String run(IteratingAnalyzer.Configuration configuration) {
        TypeInfo x = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(x);
        new IteratingAnalyzerImpl(javaInspector, configuration).analyze(ao);
        return x.methods().stream().filter(m -> !m.isConstructor())
                .map(m -> m.name() + "=" + m.parameters().getLast().analysis()
                        .getOrNull(INDEPENDENT_PARAMETER, ValueImpl.IndependentImpl.class))
                .collect(Collectors.joining(" "));
    }
}
