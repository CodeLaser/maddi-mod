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

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * A list element is tested with a pattern-matching {@code instanceof} and modified through the pattern variable:
 * {@code if (pairs.get(0) instanceof Sep s) s.set("x");}. The list's content is modified, so the list parameter is
 * modified.
 * <p>
 * KNOWN BUG, the tests are disabled until it is fixed (they fail in both modes, with and without
 * modification reachability): the analysis says the list is NOT modified ({@code pattern} reads
 * {@code U}). The same code written with a classic cast, {@code Sep s = (Sep) pairs.get(0); s.set("x");}, is computed
 * modified ({@code cast}).
 * <p>
 * Found while reducing a joda-time 2.15.0 case ({@code PeriodFormatterBuilder.toFormatter}, see
 * TestCastElementReassigned); joda-time itself, written for Java 5, has no pattern variables.
 */
public class TestPatternVariableModification extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.List;
            public class X {
                static final class Sep {
                    Object after;
                    void set(Object a) { after = a; }
                }
                static void pattern(List<Object> pairs) { if (pairs.get(0) instanceof Sep s) s.set("x"); }
                static void cast(List<Object> pairs) {
                    if (pairs.get(0) instanceof Sep) { Sep s = (Sep) pairs.get(0); s.set("x"); }
                }
            }
            """;

    @Disabled("KNOWN BUG, both modes: a list element modified through a pattern variable leaves the list parameter unmodified")
    @Test
    public void defaultMode() {
        run(false);
    }

    @Disabled("KNOWN BUG, both modes: a list element modified through a pattern variable leaves the list parameter unmodified")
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
        for (String m : List.of("pattern", "cast")) {
            sb.append(m).append('=').append(X.findUniqueMethod(m, 1).parameters().getFirst().isUnmodified() ? "U" : "M")
                    .append(' ');
        }
        // what the source says: both methods modify their parameter's content, so both should read M.
        // today the analysis computes pattern=U: the bug.
        assertEquals("pattern=M cast=M ", sb.toString(),
                "per method of X, its parameter Unmodified or Modified. Expected: what the source code does. Actual: what the analysis computes, modReach=" + modificationViaReachability);
    }
}
