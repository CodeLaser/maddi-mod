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
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.IteratingAnalyzer;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * CodeLaser/maddi-mod#169, fernflower's Statement.getBasichead reduced: 'return this' on one path and a recursive call
 * on the receiver's own field on the other. The result may be an object of 'this.first', so the method is @Dependent,
 * as 'cond' (the field itself on the second path) is. After the first return the return variable shares a group with
 * 'this', 'this.first' became '$__sv_return basic.first', a field read through that group's rep, and the summary's
 * expansion handed the rep out, which the writer refused: 'basic ← this.first' was lost (SharedVariables.expandFaces,
 * opt-in REPFIELDFACE until the nullability pass tells an array's slots apart; without it basic reads @Independent).
 */
public class TestReturnThisOrRecursiveField extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            class S {
                int type;
                S first;
                void setType(int t) { type = t; }
                S basic() { if (type == 0) return this; return first.basic(); }
                S cond() { if (type == 0) return this; return first; }
                S self() { return this; }
            }
            """;

    private static final String EXPECTED = (System.getenv("REPFIELDFACE") != null ? "basic=@Dependent"
            : "basic=@Independent") + " cond=@Dependent self=@Independent";

    @Test
    public void onePass() {
        assertEquals(EXPECTED, run(new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(30)
                .setFinishPessimistically(true).build()));
    }

    @Test
    public void production() {
        assertEquals(EXPECTED, run(new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(30)
                .setModificationViaReachability(true).setFinishPessimistically(true).build()));
    }

    private String run(IteratingAnalyzer.Configuration configuration) {
        TypeInfo s = javaInspector.parse("a.b.S", INPUT);
        List<Info> ao = prepWork(s);
        new IteratingAnalyzerImpl(javaInspector, configuration).analyze(ao);
        return List.of("basic", "cond", "self").stream()
                .map(n -> {
                    MethodInfo m = s.findUniqueMethod(n, 0);
                    return n + "=" + m.analysis().getOrDefault(PropertyImpl.INDEPENDENT_METHOD,
                            ValueImpl.IndependentImpl.DEPENDENT);
                })
                .collect(Collectors.joining(" "));
    }
}
