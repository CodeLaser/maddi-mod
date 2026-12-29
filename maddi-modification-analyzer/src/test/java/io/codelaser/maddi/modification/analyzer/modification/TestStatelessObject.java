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
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/** CodeLaser/maddi-mod#349, opt-in STATELESSOBJECT: a constant whose object has no fields cannot be modified. */
public class TestStatelessObject extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            class X {
                interface I { void touch(); }
                static final class Counter implements I { int n; @Override public void touch() { n++; } }
                static class NoState implements I { static int calls; @Override public void touch() { } }
                static final class Below extends Counter2 { @Override public void touch() { n++; } }
                static class Counter2 implements I { int n; @Override public void touch() { } }
                class Inner implements I { @Override public void touch() { own++; } }
                int own;
                static final I OK_CONSTANT = new NoState();
                static final I MOD_CONSTANT = new Counter();
                static final I MOD_INHERITED = new Below();
                final I modInner = new Inner();
                static I MOD_NOT_FINAL = new NoState();
                static void one(boolean b) { I i = b ? OK_CONSTANT : MOD_CONSTANT; i.touch(); }
                static void two(boolean b) { I i = b ? MOD_INHERITED : MOD_NOT_FINAL; i.touch(); }
                void three() { modInner.touch(); }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                .setModificationViaReachability(true).build()).analyze(ao);
        String modified = X.fields().stream().filter(f -> !"own".equals(f.name()) && !f.isUnmodified())
                .map(f -> f.name()).sorted().collect(Collectors.joining(", "));
        assertEquals("MOD_CONSTANT, MOD_INHERITED, MOD_NOT_FINAL, " + (Gate.isSet("STATELESSOBJECT") ? "" : "OK_CONSTANT, ")
                     + "modInner", modified);
    }
}
