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

package io.codelaser.maddi.modification.prepwork.variable;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.statement.Statement;
import io.codelaser.maddi.modification.prepwork.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.impl.Assignments;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/*
The update of a 'for' loop and the condition of a 'do' loop, 1:E, are evaluated after the body, but their assignments are
known before those of the body (maddi-mod PR #360).
 */
public class TestAssignmentsLoopUpdate extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            class X {
                static String forLoop(String[] args, int n) {
                    String file = null;
                    for (int i = 0; i < n; i++) {
                        if (args[i].equals("-f")) {
                            i++;
                            file = args[i];
                        }
                    }
                    return file;
                }
                static int doLoop(int n) {
                    int i = 0;
                    do {
                        i = i + 2;
                        if (n > 3) {
                            i = 7;
                        }
                    } while (i++ < n);
                    return i;
                }
            }
            """;

    private Assignments assignmentsOfI(String methodName, int numParameters, int... path) {
        TypeInfo X = javaInspector.parse(ABX, INPUT);
        MethodInfo method = X.findUniqueMethod(methodName, numParameters);
        new PrepAnalyzer(runtime).doMethod(method);
        Statement statement = method.methodBody().statements().get(path[0]);
        for (int k = 1; k < path.length; k++) {
            statement = statement.block().statements().get(path[k]);
        }
        return VariableDataImpl.of(statement).variableInfo("i").assignments();
    }

    @DisplayName("for (..; i++) { if (..) { i++; file = args[i]; } }")
    @Test
    public void forLoop() {
        Assignments i = assignmentsOfI("forLoop", 2, 1, 0, 1);
        assertEquals("D:1+E, A:[1+E, 1.0.0.0.0, 1:E]", i.toString());
        assertTrue(i.contains("1.0.0.0.0"));
        assertTrue(i.between("1.0.0.0.0", "1.0.0.0.0~"));
    }

    @DisplayName("do { i = i + 2; if (..) { i = 7; } } while (i++ < n)")
    @Test
    public void doLoop() {
        Assignments i = assignmentsOfI("doLoop", 1, 1, 1, 0);
        assertEquals("D:0, A:[0, 1.0.0, 1.0.1.0.0, 1:E]", i.toString());
        assertTrue(i.contains("1.0.0"));
        assertTrue(i.between("1.0.1.0.0", "1.0.1.0.0~"));
    }
}
