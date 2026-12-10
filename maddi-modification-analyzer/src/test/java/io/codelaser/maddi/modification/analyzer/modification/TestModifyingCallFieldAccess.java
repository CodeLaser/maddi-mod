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
 * {@code lookup} writes a field of {@code this}, so it modifies, and so does every method that calls it on
 * {@code this}, whatever it does with the result.
 * <p>
 * KNOWN BUG in the default mode (without modification reachability), that test is disabled until it is fixed:
 * when the caller reads a field of the call's result ({@code lookup(y).year}), the call's modification is lost and
 * the caller reads {@code NM}: {@code fieldOfCall}, {@code arith}, {@code localThenField}, {@code printField}.
 * Returning the result, calling a method on it, or first assigning it to a local is right. With modification
 * reachability every method is right.
 * <p>
 * Found while reviewing TestIgnoreModificationsArrayField (Tom Tourwé, from joda-time 2.15.0), where
 * {@code PlainArray.year}, {@code return lookup(y).year}, read {@code NM} in the default mode.
 */
public class TestModifyingCallFieldAccess extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            public class X {
                static final class Info { final int year; Info(int y) { year = y; } int get() { return year; } }
                static final class F {
                    private int last;
                    Info lookup(int y) { last = y; return new Info(y); }
                    int fieldOfCall(int y) { return lookup(y).year; }
                    int arith(int y) { return lookup(y).year + 1; }
                    int localThenField(int y) { int v = lookup(y).year; return v; }
                    void printField(int y) { System.out.println(lookup(y).year); }
                    Info callOnly(int y) { return lookup(y); }
                    int methodOfCall(int y) { return lookup(y).get(); }
                    int localCall(int y) { Info i = lookup(y); return i.year; }
                }
            }
            """;

    @Disabled("KNOWN BUG, default mode: reading a field of a modifying call's result loses the call's modification")
    @Test
    public void defaultMode() {
        run(false);
    }

    @Test
    public void modificationReachability() {
        run(true);
    }

    private void run(boolean modificationViaReachability) {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(modificationViaReachability).build()).analyze(ao);
        TypeInfo f = X.findSubType("F");
        StringBuilder sb = new StringBuilder();
        for (String m : List.of("lookup", "fieldOfCall", "arith", "localThenField", "printField", "callOnly",
                "methodOfCall", "localCall")) {
            sb.append(m).append('=').append(f.findUniqueMethod(m, 1).isNonModifying() ? "NM" : "M").append(' ');
        }
        // what the source says: every method calls lookup on this, so every one modifies
        assertEquals("lookup=M fieldOfCall=M arith=M localThenField=M printField=M callOnly=M methodOfCall=M "
                     + "localCall=M ", sb.toString(),
                "per method of F, NonModifying or Modifying. Expected: what the source code does. Actual: what the"
                + " analysis computes, modReach=" + modificationViaReachability);
    }
}
