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
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.EventualCluster;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.analyzer.impl.TypeEventualAnalyzerImpl;

/**
 * Dispatch narrowing (spec-eventually-unmodified-parameter §11): {@code Named.name()} is modifying as the union
 * over its implementations, one of which ({@code Counter}) genuinely modifies. On a receiver of declared type
 * {@code Ty}, only {@code TyImpl.name()} can run; it modifies only before {@code inspection} is committed, so the
 * parameter earns {@code [inspection]}. On a {@code Named} receiver, {@code Counter.name()} can run: no promise.
 */
public class TestDispatchNarrowing extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            import io.codelaser.maddi.support.EventuallyFinalOnDemand;

            public class B {
              interface Named { String name(); String alias(); }
              interface Ty extends Named { int arity(); }
              static class TyImpl implements Ty {
                private final EventuallyFinalOnDemand<String> inspection = new EventuallyFinalOnDemand<>();
                public void commit(String s) { inspection.setFinal(s); }
                public String name() { return inspection.get(); }
                public String alias() { return "t"; }
                public int arity() { return 0; }
              }
              static class Counter implements Named {
                private int count;
                public String name() { count++; return "c" + count; }
                public String alias() { return "c"; }
              }
              static class Helper {
                static int len(Ty t) { return t.name().length(); }
                static int lenNamed(Named n) { return n.name().length(); }
              }
            }
            """;

    private static Set<String> eup(TypeInfo typeInfo, String methodName) {
        return typeInfo.findUniqueMethod(methodName, 1).parameters().getFirst().analysis()
                .getOrDefault(PropertyImpl.EVENTUALLY_UNMODIFIED_PARAMETER, ValueImpl.SetOfStringsImpl.EMPTY_SET)
                .set();
    }

    @Test
    public void test() {
        boolean saved = EventualCluster.ENABLED;
        boolean savedNarrow = TypeEventualAnalyzerImpl.DISPATCH_NARROW;
        EventualCluster.ENABLED = true;
        TypeEventualAnalyzerImpl.DISPATCH_NARROW = true; // opt-in until the plain layer narrows too
        try {
            TypeInfo B = javaInspector.parse("B", INPUT);
            new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                    .setMaxIterations(10)
                    .setModificationViaReachability(true)
                    .build()).analyze(prepWork(B));
            TypeInfo helper = B.findSubType("Helper");
            assertEquals(Set.of("inspection"), eup(helper, "len"));
            assertEquals(Set.of(), eup(helper, "lenNamed"));
        } finally {
            EventualCluster.ENABLED = saved;
            TypeEventualAnalyzerImpl.DISPATCH_NARROW = savedNarrow;
        }
    }
}
