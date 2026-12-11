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
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * An argument found again among the objects a receiver holds, by {@code ==}, and then written:
 * {@code Reg.remove(l)} walks its list and calls {@code detach()} on the element that is {@code l}.
 * <p>
 * KNOWN BUG, the tests are disabled until it is fixed (they fail in both modes, with and without
 * modification reachability): the analysis computes {@code l} as unmodified (the receiver
 * {@code g} as modified, correctly).
 * <p>
 * Found in commons-configuration 1.4: {@code CombinedConfiguration.removeConfiguration(config)} finds the stored
 * entry whose configuration {@code == config} and calls {@code removeConfigurationListener(this)} on it; it came out
 * leaving {@code config} unmodified.
 *
 * <p>Runs in two modes, with and without modification reachability. maddi's library analysis runs with it on
 * ({@code AnalysisEngineImpl}, unless {@code MODREACH=0}), so the hints are made in that mode. On maddi-mod devel
 * 2b5666086 the analysis computes, with modification reachability on: identity's l unmodified, the bug; off: the same.
 */
public class TestModificationOfArgumentFoundByIdentity extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            public class X {
                static class L { int n; void detach() { n++; } }
                static class Reg {
                    final List<L> ls = new ArrayList<>();
                    void add(L l) { ls.add(l); }
                    void remove(L l) { for (L x : ls) if (x == l) x.detach(); }
                }
                static void identity(Reg g, L l) { g.remove(l); }
            }
            """;

    @Disabled("KNOWN BUG (#232), both modes: an element found identical (==) to the parameter and then written leaves the parameter unmodified")
    @Test
    public void defaultMode() {
        run(false);
    }

    @Disabled("KNOWN BUG (#232), both modes: an element found identical (==) to the parameter and then written leaves the parameter unmodified")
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
        for (String name : List.of("identity")) {
            MethodInfo m = X.methods().stream().filter(mi -> mi.name().equals(name)).findFirst().orElseThrow();
            sb.append(name).append('=').append(m.parameters().stream().map(p -> p.isUnmodified() ? "U" : "M")
                    .collect(Collectors.joining())).append(' ');
        }
        // what the source does
        assertEquals("identity=MM ", sb.toString(),
                "per method, each parameter U unmodified or M modified. Expected: what the source code does. "
                + "Actual: what the analysis computes, modification reachability "
                + (modificationViaReachability ? "on" : "off"));
    }
}
