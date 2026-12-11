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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.VariableCauses;

/**
 * A method that calls itself is computed in two rounds (CodeLaser/maddi-mod#127): the first without a summary of the
 * call to itself, the second with the first round's. Each round writes the method's causes (#224), and the two differ:
 * here the first round misses {@code getExprents()} on {@code tmp}, which the second round links to {@code stat}
 * through the call's summary. Counted per write, the causes changed every iteration, back and forth, and the analysis
 * never settled (fernflower MergeHelper.getLastDirectData). Counted once per computation of the method
 * (LinkComputerImpl.causesChanged), it settles with the second round's causes.
 */
public class TestCausesOfARecursiveMethod extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            public class X {
                static class Cancel {
                    private int count;
                    void checkCanceled() { count++; }
                }
                static class Statement {
                    private final Cancel cancellationManager = new Cancel();
                    private List<String> exprents;
                    private final List<Statement> stats = new ArrayList<>();
                    List<String> getExprents() {
                        cancellationManager.checkCanceled();
                        return exprents;
                    }
                    List<Statement> getStats() {
                        cancellationManager.checkCanceled();
                        return stats;
                    }
                }
                private static Statement getLastDirectData(Statement stat) {
                    if (stat.getExprents() != null) {
                        return stat;
                    }
                    for (int i = stat.getStats().size() - 1; i >= 0; i--) {
                        Statement tmp = getLastDirectData(stat.getStats().get(i));
                        if (tmp == null || tmp.getExprents() != null && !tmp.getExprents().isEmpty()) {
                            return tmp;
                        }
                    }
                    return null;
                }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        IteratingAnalyzerImpl analyzer = new IteratingAnalyzerImpl(javaInspector,
                new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(20).build());
        analyzer.analyze(ao);
        assertTrue(analyzer.certifiedWithoutFrozenValues(), "the analysis settles");
        MethodInfo getLastDirectData = X.findUniqueMethod("getLastDirectData", 1);
        // the causes of each variable, sorted: a set, printed in hash order
        assertEquals("stat=[a.b.X.Cancel.checkCanceled(), a.b.X.Statement.getExprents()]",
                getLastDirectData.analysis().getOrDefault(Util.VARIABLE_CAUSES, VariableCauses.EMPTY).map().entrySet()
                        .stream().map(e -> e.getKey().simpleName() + "=" + e.getValue().stream()
                                .map(MethodInfo::fullyQualifiedName).sorted().toList())
                        .sorted().collect(Collectors.joining(", ")));
    }
}
