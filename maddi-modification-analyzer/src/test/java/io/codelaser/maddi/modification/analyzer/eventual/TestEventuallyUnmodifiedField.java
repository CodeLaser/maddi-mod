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

package io.codelaser.maddi.modification.analyzer.eventual;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Set;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.modification.link.impl.LinkComputerImpl;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.EventualCluster;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * Capture (spec-eventually-unmodified-parameter §10): a constructor that stores its argument in a private final
 * field leaves it unmodified once the labels end the modifications the class's own code performs through that
 * field, on any instance. The constructor parameter earns those labels, a delegating {@code this(..)} passes them
 * on, and a caller handing bare {@code this} to {@code new Holder(..)} consumes them.
 */
public class TestEventuallyUnmodifiedField extends CommonTest {

    // the ECI links are opt-in (ECILINKS) until the eventual layer can excuse what they reveal
    private boolean savedEciLinks;

    @BeforeEach
    public void eciLinksOn() {
        savedEciLinks = LinkComputerImpl.ECI_LINKS;
        LinkComputerImpl.ECI_LINKS = true;
    }

    @AfterEach
    public void eciLinksRestore() {
        LinkComputerImpl.ECI_LINKS = savedEciLinks;
    }

    @Language("java")
    private static final String INPUT = """
            import io.codelaser.maddi.support.EventuallyFinalOnDemand;

            public class A {
              static class T {
                private final EventuallyFinalOnDemand<String> inspection = new EventuallyFinalOnDemand<>();
                public void commit(String s) { inspection.setFinal(s); }
                public String data() { return inspection.get(); }
                public int viaHolder() { return new Holder(this).size(); }
                public int viaPoker() { return new Poker(this).size(); }
              }
              static class Holder {
                private final T t;
                Holder(T t) { this(t, 0); }
                private Holder(T t, int x) { this.t = t; }
                int size() { return t.data().length(); }
                // storing an int computed from t is no capture of t
                private int cached;
                int cache() { cached = t.data().length(); return cached; }
              }
              // the class's own code commits ANOTHER instance's captured T: a transition, which no label excuses
              static class Poker {
                private final T t;
                Poker(T t) { this.t = t; }
                int size() { return t.data().length(); }
                void poke(Poker o) { o.t.commit("x"); }
              }
            }
            """;

    private static Set<String> eup(MethodInfo constructor, int index) {
        return constructor.parameters().get(index).analysis()
                .getOrDefault(PropertyImpl.EVENTUALLY_UNMODIFIED_PARAMETER, ValueImpl.SetOfStringsImpl.EMPTY_SET)
                .set();
    }

    private static Set<String> enm(MethodInfo methodInfo) {
        return methodInfo.analysis()
                .getOrDefault(PropertyImpl.EVENTUALLY_NON_MODIFYING_METHOD, ValueImpl.SetOfStringsImpl.EMPTY_SET)
                .set();
    }

    @Test
    public void test() {
        boolean saved = EventualCluster.ENABLED;
        EventualCluster.ENABLED = true;
        try {
            TypeInfo A = javaInspector.parse("A", INPUT);
            new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                    .setMaxIterations(10)
                    .setModificationViaReachability(true)
                    .build()).analyze(prepWork(A));
            TypeInfo T = A.findSubType("T");
            TypeInfo holder = A.findSubType("Holder");
            TypeInfo poker = A.findSubType("Poker");

            // the storing constructor: capture into t, whose content Holder's code reads only through T's
            // eventual field
            assertEquals(Set.of("inspection"), eup(holder.findConstructor(2), 0));
            // the delegating constructor passes the storing constructor's promise on
            assertEquals(Set.of("inspection"), eup(holder.findConstructor(1), 0));
            // the caller hands bare this to new Holder(..): committed after inspection
            assertEquals(Set.of("inspection"), enm(T.findUniqueMethod("viaHolder", 0)));

            // Poker's code commits another instance's t: its constructor parameter gets no promise
            assertEquals(Set.of(), eup(poker.findConstructor(1), 0));
            // the caller is still excused, by the wrapper-capture fold: the fresh Poker is local, and the one
            // call made on it, size(), stops modifying the captured this after inspection
            assertEquals(Set.of("inspection"), enm(T.findUniqueMethod("viaPoker", 0)));
        } finally {
            EventualCluster.ENABLED = saved;
        }
    }
}
