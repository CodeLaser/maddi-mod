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
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * A hidden-content field handed to a parameter the callee modifies only after a downcast (Polly's
 * TaskExecution.Outcome, reduced by maddi-null). Road 080 exempts a field of type T handed to a modifying parameter:
 * the holder knows nothing of a T. Through 'o instanceof Disposable d' it does, and 'tryDispose(outcome.result())'
 * modifies the outcome as 'T r = outcome.result(); tryDispose(r)' and the concrete Holder do. Gate NODOWNCASTHIDDEN.
 * Without modification via reachability TD stays unmodified: the link 'r ← this.outcome.result' does not carry the
 * modification past the hidden-content field (open).
 */
public class TestHiddenContentThroughDowncast extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package a.b;
            class X {
                interface Disposable { void dispose(); }
                static final class Res implements Disposable { int n; public void dispose() { n++; } }
                record Outcome<T>(T result, Exception exception) { }
                static boolean tryDispose(Object o) { if (o instanceof Disposable d) { d.dispose(); return true; } return false; }
                static final class TA<T> { private Outcome<T> outcome;
                    void setOutcome(Outcome<T> o) { outcome = o; }
                    void reset() { tryDispose(outcome.result()); } }
                static final class TD<T> { private Outcome<T> outcome;
                    void setOutcome(Outcome<T> o) { outcome = o; }
                    void reset() { T r = outcome.result(); tryDispose(r); } }
                static final class Holder { private Outcome<Res> outcome;
                    void setOutcome(Outcome<Res> o) { outcome = o; }
                    void reset() { tryDispose(outcome.result()); } }
            }
            """;

    @Test
    public void withReachability() {
        test(true);
    }

    @Test
    public void withoutReachability() {
        test(false);
    }

    private void test(boolean reach) {
        boolean fix = System.getenv("NODOWNCASTHIDDEN") == null;
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setModificationViaReachability(reach).build()).analyze(ao);

        assertEquals(false, X.findUniqueMethod("tryDispose", 1).parameters().getFirst().isUnmodified());
        TypeInfo ta = X.findSubType("TA"), td = X.findSubType("TD"), holder = X.findSubType("Holder");

        assertEquals(!fix, ta.getFieldByName("outcome", true).isUnmodified(), "TA.outcome");
        assertEquals(!fix, ta.findUniqueMethod("setOutcome", 1).parameters().getFirst().isUnmodified());
        assertEquals(!fix, ta.findUniqueMethod("reset", 0).isNonModifying());

        assertEquals(!reach, td.getFieldByName("outcome", true).isUnmodified(), "TD.outcome");
        assertEquals(false, td.findUniqueMethod("reset", 0).isNonModifying());

        assertEquals(false, holder.getFieldByName("outcome", true).isUnmodified());
        assertEquals(false, holder.findUniqueMethod("reset", 0).isNonModifying());
    }
}
