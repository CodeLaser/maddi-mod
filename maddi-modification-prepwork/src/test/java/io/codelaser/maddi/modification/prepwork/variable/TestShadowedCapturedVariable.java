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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.io.IOException;
import java.net.URISyntaxException;
import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.expression.ConstructorCall;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.statement.ForEachStatement;
import io.codelaser.maddi.cst.api.statement.IfElseStatement;
import io.codelaser.maddi.cst.api.statement.LocalVariableCreation;
import io.codelaser.maddi.cst.api.statement.ReturnStatement;
import io.codelaser.maddi.cst.api.statement.Statement;
import io.codelaser.maddi.cst.api.variable.LocalVariable;
import io.codelaser.maddi.modification.prepwork.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;

/**
 * Regression (originally surfaced by Jenkins' {@code hudson.Launcher.decorateByEnv}): an anonymous class captures
 * a local variable of the enclosing method ({@code env}), and one of its methods declares a for-each loop whose
 * loop variable ({@code env}) shadows that captured variable.
 * <p>
 * The captured variable and the loop variable are two distinct {@code LocalVariable} instances that used to share
 * the same {@code fullyQualifiedName()} ("env"). The prep analyzer's {@code MethodAnalyzer} keys its
 * variable maps by FQN, so the two collided; a {@code VariableInfoContainer} then ended up whose own
 * {@code variable()} differed from its best {@code VariableInfo}'s {@code variable()}, tripping the identity
 * assertion in {@code VariableInfoContainerImpl}'s constructor and aborting prep for the method.
 * <p>
 * Since the shadow index (LocalVariable.shadowIndex, CodeLaser/maddi 6bcf5e3da and #241) the loop variable is
 * {@code env'1}: the two no longer share a key, and prep must keep them apart as before.
 */
public class TestShadowedCapturedVariable extends CommonTest {

    // the collision arose with the openjdk front-end, which gave the captured local and the shadowing loop variable
    // the same fullyQualifiedName ("env"); it now gives the loop variable a shadow index ("env'1"). Force the
    // openjdk parser here regardless of the maddi_parser system property, so this guards that front end.
    @Override
    @BeforeEach
    public void beforeEach() throws IOException, URISyntaxException {
        openJdkParser();
        runtime = javaInspector.runtime();
    }

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.List;
            public class X {
                interface Sink {
                    void run(List<String> items);
                }
                Sink make(String raw) {
                    final String env = raw + "!";
                    return new Sink() {
                        @Override
                        public void run(List<String> items) {
                            StringBuilder e = new StringBuilder(env);
                            if (items != null) {
                                for (String env : items) {
                                    e.append(env);
                                }
                            }
                            System.out.println(e);
                        }
                    };
                }
            }
            """;

    @DisplayName("prep keeps the outer captured 'env' and the shadowing loop 'env' separate")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse(ABX, INPUT);
        PrepAnalyzer analyzer = new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build());
        assertDoesNotThrow(() -> analyzer.doPrimaryType(X));

        // navigate: make() -> its local 'env' (outer) and the anonymous Sink -> run() -> the for-each 'env' (inner)
        MethodInfo make = X.findUniqueMethod("make", 1);
        LocalVariable outerEnv = ((LocalVariableCreation) make.methodBody().statements().get(0)).localVariable();
        ConstructorCall cc = (ConstructorCall) ((ReturnStatement) make.methodBody().lastStatement()).expression();
        MethodInfo run = cc.anonymousClass().findUniqueMethod("run", 1);

        List<Statement> runStmts = run.methodBody().statements();
        Statement builderStmt = runStmts.get(0);          // StringBuilder e = new StringBuilder(env);  -- reads outer
        IfElseStatement ifStmt = (IfElseStatement) runStmts.get(1);
        ForEachStatement forEach = (ForEachStatement) ifStmt.block().statements().get(0);
        LocalVariable innerEnv = forEach.initializer().localVariable();
        Statement appendStmt = forEach.block().statements().get(0);   // e.append(env);  -- reads inner
        Statement lastStmt = run.methodBody().lastStatement();        // System.out.println(e);

        assertNotSame(outerEnv, innerEnv, "sanity: they are distinct LocalVariable instances");
        assertEquals("env", outerEnv.fullyQualifiedName());
        assertEquals("env'1", innerEnv.fullyQualifiedName(), "the shadow index: the loop's 'env' is another variable");
        assertNotEquals(outerEnv, innerEnv);

        // the live 'env' before/after the loop is the OUTER; inside the loop body it is the INNER
        assertSame(outerEnv, VariableDataImpl.of(builderStmt).variableInfoContainerOrNull("env").variable());
        assertSame(outerEnv, VariableDataImpl.of(lastStmt).variableInfoContainerOrNull("env").variable());
        assertSame(innerEnv, VariableDataImpl.of(appendStmt).variableInfoContainerOrNull("env'1").variable());

        // the OUTER 'env' at the last statement: read only where it is actually read (the StringBuilder), never at
        // the inner read; assigned only outside run() (never inside the loop)
        // OUTER 'env' (at the last statement of run()): read only where it is actually read -- the StringBuilder
        // at index 0 -- and never at the inner read (1.0.0.0.0); assigned nowhere inside run(), so the loop's
        // assignment to the inner 'env' does not leak in.
        VariableInfo outerVi = VariableDataImpl.of(lastStmt).variableInfo(outerEnv);
        assertEquals("0", outerVi.reads().toString());
        assertFalse(outerVi.reads().toString().contains("1.0.0"),
                "the outer 'env' must not pick up the inner loop's read");
        assertEquals("D:+, A:[]", outerVi.assignments().toString());
        assertFalse(outerVi.assignments().toString().contains("1.0.0"),
                "the outer 'env' must not pick up the inner loop's assignment");

        // INNER 'env' (inside the loop body): read only at the append (1.0.0.0.0), never at the outer read (0);
        // declared and assigned by the loop (1.0.0), as any for-each variable is (TestAssignments.test2c: "D:0+E,
        // A:[0+E]"), not by anything belonging to the outer -- while it shared the outer's key, it was "D:+".
        VariableInfo innerVi = VariableDataImpl.of(appendStmt).variableInfo(innerEnv);
        assertEquals("1.0.0.0.0", innerVi.reads().toString());
        assertEquals("D:1.0.0+E, A:[1.0.0+E]", innerVi.assignments().toString());
    }
}
