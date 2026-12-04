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

package io.codelaser.maddi.modification.analyzer.link;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.expression.ConstructorCall;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.statement.Statement;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.prepwork.variable.VariableData;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;

/*
 jenkins Launcher.decorateByEnv (CodeLaser/maddi-mod#206): an anonymous class's method declares 'String env' in a
 loop, hiding the enclosing method's 'env' that it captures. Locals were equal by name, so both were one variable:
 after the 'if', the captured list held the loop's links too ('env ∈ 0:starter.envs.§$s', under VFIDENT=position), and
 the modification of the list reached the array the loop iterated (the arrays of eleven Launcher.launch overloads
 came out modified); without the 'if', the loop's declaration wiped the captured local's links.
 */
public class TestShadowingLocalLinks extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            public class Z {
                public static class Starter {
                    String[] envs;
                    public Starter envs(String... overrides) { this.envs = overrides; return this; }
                }
                public interface Launcher { int launch(Starter starter); }
                public static Launcher decorate(List<String> source) {
                    final List<String> env = new ArrayList<>(source);
                    return new Launcher() {
                        @Override public int launch(Starter starter) {
                            List<String> e = env;
                            if (starter.envs != null) {
                                for (String env : starter.envs) e.add(env);
                            }
                            return e.size();
                        }
                        public int count(Starter starter) {
                            List<String> e = env;
                            for (String env : starter.envs) e.add(env);
                            return e.size();
                        }
                    };
                }
            }
            """;

    @DisplayName("a loop variable hiding a captured local keeps its links apart from the captured one's")
    @Test
    public void test() {
        TypeInfo z = javaInspector.parse("a.b.Z", INPUT);
        List<Info> analysisOrder = prepWork(z);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(true).build()).analyze(analysisOrder);
        List<TypeInfo> anonymous = new ArrayList<>();
        z.findUniqueMethod("decorate", 1).methodBody().visit(e -> {
            if (e instanceof ConstructorCall cc && cc.anonymousClass() != null) anonymous.add(cc.anonymousClass());
            return true;
        });
        MethodInfo launch = anonymous.getFirst().findUniqueMethod("launch", 1);
        Statement ifStatement = launch.methodBody().statements().get(1);
        VariableData vd = VariableDataImpl.of(ifStatement);
        String captured = vd.variableInfo("env").linkedVariablesOrEmpty().toString();
        assertTrue(captured.contains("env→e"), captured);
        assertFalse(captured.contains("∈0:starter.envs"), captured);

        // without the 'if', the loop's declaration replaced the captured local: after the loop, it had no links left
        MethodInfo count = anonymous.getFirst().findUniqueMethod("count", 1);
        String after = VariableDataImpl.of(count.methodBody().statements().getLast()).variableInfo("env")
                .linkedVariablesOrEmpty().toString();
        assertTrue(after.contains("env→e"), after);

        TypeInfo starter = z.findSubType("Starter");
        assertTrue(starter.findUniqueMethod("envs", 1).parameters().getFirst().isUnmodified());
    }
}
