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
 * A list element is cast, modified by a call whose return type is its own class and which returns {@code this}
 * ({@code Sep finish(Object a) { after = a; return this; }}), and the variable holding the element is reassigned to
 * that call's result: {@code s = s.finish("x")}. The list's content is modified, so the list parameter is modified.
 * <p>
 * KNOWN BUG, the tests are disabled until it is fixed (they fail in both modes, with and without
 * modification reachability): with the element taken from a {@code List<Object>} and cast to
 * {@code Sep}, the analysis says the list is NOT modified ({@code reassignCast} reads {@code U}). Each of the three
 * changes in the controls brings the modification back: no reassignment ({@code castNoReassign}), a {@code List<Sep>}
 * without a cast ({@code reassignTyped}), the element as a parameter ({@code reassignParam}).
 * <p>
 * Found in joda-time 2.15.0, {@code PeriodFormatterBuilder.toFormatter(List<Object>, boolean, boolean)}: its
 * {@code elementPairs} parameter is claimed unmodified, and running joda-time's own tests under the dynamic
 * modification agent shows {@code Separator.finish} writing {@code iAfterParser} on an element of that list.
 */
public class TestCastElementReassigned extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.List;
            public class X {
                static final class Sep {
                    Object after;
                    Sep finish(Object a) { after = a; return this; }
                }
                static Object reassignCast(List<Object> pairs) {
                    if (pairs.get(0) instanceof Sep) { Sep s = (Sep) pairs.get(0); s = s.finish("x"); return s; }
                    return null;
                }
                static Object castNoReassign(List<Object> pairs) {
                    if (pairs.get(0) instanceof Sep) { Sep s = (Sep) pairs.get(0); return s.finish("x"); }
                    return null;
                }
                static Object reassignTyped(List<Sep> pairs) { Sep s = pairs.get(0); s = s.finish("x"); return s; }
                static Object reassignParam(Sep s) { s = s.finish("x"); return s; }
            }
            """;

    @Disabled("KNOWN BUG, both modes: a cast list element reassigned to the result of its own modifying call (s = s.finish(..)) leaves the list parameter unmodified")
    @Test
    public void defaultMode() {
        run(false);
    }

    @Disabled("KNOWN BUG, both modes: a cast list element reassigned to the result of its own modifying call (s = s.finish(..)) leaves the list parameter unmodified")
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
        for (String m : List.of("reassignCast", "castNoReassign", "reassignTyped", "reassignParam")) {
            sb.append(m).append('=').append(X.findUniqueMethod(m, 1).parameters().getFirst().isUnmodified() ? "U" : "M")
                    .append(' ');
        }
        // what the source says: every method modifies its parameter's content, so all four should read M.
        // today the analysis computes reassignCast=U: the bug.
        assertEquals("reassignCast=M castNoReassign=M reassignTyped=M reassignParam=M ", sb.toString(),
                "per method of X, its parameter Unmodified or Modified. Expected: what the source code does. Actual: what the analysis computes, modReach=" + modificationViaReachability);
    }
}
