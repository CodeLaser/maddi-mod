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

import static io.codelaser.maddi.cst.impl.analysis.PropertyImpl.INDEPENDENT_PARAMETER;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * A method stores a copy of its list argument in the receiver: the copy is a new list, but its elements are the
 * argument's. The receiver and the argument then share those elements, so the parameter is not independent of the
 * receiver: {@code touchAll()} modifies elements of the caller's list.
 * <p>
 * KNOWN BUG with modification reachability, that test is disabled until it is fixed (without it, the test runs
 * and passes): for {@code putCopy}, which puts the copy into a map held by the
 * receiver, the analysis computes the parameter as fully independent. The controls {@code setCopy} (the copy assigned
 * to a field) and {@code addAll} (the elements added to a list held by the receiver) come out dependent.
 * <p>
 * Found in jetty-webapp 7.3.0: {@code MetaData.addDiscoveredAnnotations(Resource, List)} does
 * {@code _webFragmentAnnotations.put(resource, new ArrayList<DiscoveredAnnotation>(annotations))}.
 *
 * <p>Runs in two modes, with and without modification reachability. maddi's library analysis runs with it on
 * ({@code AnalysisEngineImpl}, unless {@code MODREACH=0}), so the hints are made in that mode. On maddi-mod devel
 * 2b5666086 the analysis computes, with modification reachability on: putCopy independent, the bug; setCopy and addAll
 * share; off: all three share, correct.
 */
public class TestCopiedListElementsShared extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.HashMap;
            import java.util.List;
            import java.util.Map;
            public class X {
                public static class E { int n; public void touch() { n++; } }
                private final Map<String, List<E>> byKey = new HashMap<>();
                private List<E> copy = new ArrayList<>();
                private final List<E> all = new ArrayList<>();
                public void putCopy(String k, List<E> es) { byKey.put(k, new ArrayList<>(es)); }
                public void setCopy(List<E> es) { copy = new ArrayList<>(es); }
                public void addAll(List<E> es) { all.addAll(es); }
                public void touchAll() { for (E e : all) e.touch(); for (E e : copy) e.touch(); }
            }
            """;

    @Test
    public void defaultMode() {
        run(false);
    }

    @Disabled("KNOWN BUG (#228), modification reachability: a copy of a list argument put into a map field (byKey.put(k, new ArrayList<>(es))) leaves the parameter independent of the receiver")
    @Test
    public void modificationReachability() {
        run(true);
    }

    private void run(boolean modificationViaReachability) {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(modificationViaReachability).build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String name : List.of("putCopy", "setCopy", "addAll")) {
            var m = X.methods().stream().filter(mi -> mi.name().equals(name)).findFirst().orElseThrow();
            var p = m.parameters().getLast();
            var independent = p.analysis().getOrDefault(INDEPENDENT_PARAMETER, ValueImpl.IndependentImpl.DEPENDENT);
            sb.append(name).append('=').append(independent.isIndependent() ? "independent" : "shares").append(' ');
        }
        assertEquals("putCopy=shares setCopy=shares addAll=shares ", sb.toString(),
                "per method, whether its list parameter is independent of the receiver (independent) or shares "
                + "objects with it (shares: dependent, or dependent through its elements only). Expected: what the "
                + "source does (the receiver keeps the argument's elements). Actual: what the analysis computes, "
                + "modification reachability "
                + (modificationViaReachability ? "on" : "off"));
    }
}
