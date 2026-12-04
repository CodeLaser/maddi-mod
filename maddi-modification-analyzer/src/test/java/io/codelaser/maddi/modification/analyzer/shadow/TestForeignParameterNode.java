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

package io.codelaser.maddi.modification.analyzer.shadow;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/*
 timefold, 2026-12-04: 'Arrays.stream(entities).filter(monitoredClass::isInstance)', then each element modified. The
 method reference put Class.isInstance's own parameter among the element's links; the reachability walk made it a
 node, modified, and its E1 edges carried that to the argument of every other call to Class.isInstance in the
 program: a parameter that is only tested with isInstance came out modified.
 */
public class TestForeignParameterNode extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.Arrays;
            public class X {
                public static class Entity { int n; void touch() { n++; } }
                private final Class<?> monitored;
                public X(Class<?> monitored) { this.monitored = monitored; }
                public void touchAll(Object[] entities) {
                    Object[] chosen = Arrays.stream(entities).filter(monitored::isInstance).toArray();
                    for (Object o : chosen) ((Entity) o).touch();
                }
                public boolean isMonitored(Object candidate) { return monitored.isInstance(candidate); }
            }
            """;

    @DisplayName("a parameter of a method a method reference names is no node of the caller")
    @Test
    public void test() {
        TypeInfo x = javaInspector.parse("a.b.X", INPUT);
        List<Info> analysisOrder = prepWork(x);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(true).build()).analyze(analysisOrder);
        var isMonitored = x.findUniqueMethod("isMonitored", 1).parameters().getFirst();
        System.out.println("### isMonitored(candidate) unmodified=" + isMonitored.isUnmodified() + " touchAll(entities) unmodified="
                           + x.findUniqueMethod("touchAll", 1).parameters().getFirst().isUnmodified());
        assertTrue(isMonitored.isUnmodified());
    }
}
