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

package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.TreeSet;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.statement.Statement;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.VariableData;
import io.codelaser.maddi.modification.prepwork.variable.VariableInfo;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;

/**
 * CodeLaser/maddi-mod#180 (default; NOCALLEECONSTANTS turns it off): constants are numbered per method, so the callee's '$_ce1' (the
 * 'true' of Status.early) and the caller's '$_ce1' (its "b") were one vertex. Under the gate the callee's constants
 * are renamed at the call site. Prints the constants of the last statement's links of 'solve'.
 */
public class TestCalleeConstants extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            class Z {
                record Status(boolean terminated, boolean early, int stepCount) {
                    static Status early(int n) { return new Status(true, true, n); }
                }
                static class Phase { Object holder; }
                static Status solve(Phase phase, int k) {
                    Object marker = "a";
                    Object other = "b";
                    phase.holder = other;
                    Status early = Status.early(k);
                    return early;
                }
            }
            """;

    @Test
    public void test() {
        TypeInfo Z = javaInspector.parse("a.b.Z", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(Z);
        new LinkComputerImpl(javaInspector, LinkComputer.Options.PRODUCTION).doPrimaryType(Z);
        MethodInfo solve = Z.findUniqueMethod("solve", 2);
        Statement last = solve.methodBody().statements().getLast();
        VariableData vd = VariableDataImpl.of(last);
        TreeSet<String> ends = new TreeSet<>();
        for (VariableInfo vi : vd.variableInfoIterable()) {
            if (vi.linkedVariables() == null) continue;
            vi.linkedVariables().forEach(l -> {
                String s = l.toString();
                if (s.contains("$_ce1")) ends.add(s);
            });
        }
        System.out.println("CE " + ends);
        boolean gate = !Gate.isSet("NOCALLEECONSTANTS");
        // the caller's "b" is '$_ce1'; the callee's 'true' is '$_ce1' too without the gate, '$_ce1@<method>:<line in it>-..' with it
        assertEquals(gate, ends.stream().anyMatch(s -> s.contains("$_ce1@")));
    }
}
