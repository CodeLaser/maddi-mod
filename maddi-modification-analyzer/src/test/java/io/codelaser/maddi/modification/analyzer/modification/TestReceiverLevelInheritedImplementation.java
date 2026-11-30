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

import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.link.impl.ReceiverLevel;

/**
 * The cone rule must follow dispatch, not declaring types: {@code TyImpl} is a {@code Ty} and inherits its
 * modifying {@code name()} from {@code Base}, which is no {@code Ty}. A cone that keeps only the implementations
 * DECLARED below {@code Ty} sees {@code TyOther.name()} alone and calls the receiver unmodified.
 */
@Disabled("RECEIVERLEVEL's cone keeps implementations by declaring type: unsound here (docs/design/dispatch-narrowing.md)")
public class TestReceiverLevelInheritedImplementation extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            class X {
                interface Named { String name(); }
                interface Ty extends Named { }
                static abstract class Base implements Named {
                    private int count;
                    public String name() { count++; return "b" + count; }
                }
                static class TyImpl extends Base implements Ty { }
                static class TyOther implements Ty { public String name() { return "o"; } }
                static int len(Ty t) { return t.name().length(); }
            }
            """;

    @Test
    public void fixpoint() {
        test(false);
    }

    @Test
    public void reachability() {
        test(true);
    }

    private void test(boolean modReach) {
        boolean saved = ReceiverLevel.enabled();
        ReceiverLevel.setEnabled(true);
        try {
            TypeInfo X = javaInspector.parse("a.b.X", INPUT);
            List<Info> ao = prepWork(X);
            new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                    .setMaxIterations(10)
                    .setModificationViaReachability(modReach)
                    .build()).analyze(ao);
            assertFalse(X.findUniqueMethod("len", 1).parameters().getFirst().isUnmodified(),
                    "TyImpl.name() is Base.name(), which modifies");
        } finally {
            ReceiverLevel.setEnabled(saved);
        }
    }
}
