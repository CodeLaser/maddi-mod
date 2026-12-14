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
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * A type extending a library class that has no independence verdict (ArrayList, AbstractList) is @Dependent: nothing
 * is known about what the supertype shares. Before, the subtype waited for a verdict that never came, and stayed
 * undecided in every configuration.
 */
public class TestLibrarySuperIndependence extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.AbstractList;
            import java.util.ArrayList;
            class X {
                static class Stk<T> extends ArrayList<T> {
                    private int pointer;
                    void push(T item) { add(item); pointer++; }
                }
                static class Fixed extends AbstractList<String> {
                    public String get(int i) { return "x"; }
                    public int size() { return 1; }
                }
                static class Plain {
                    private int n;
                    int next() { return ++n; }
                }
            }
            """;

    private static String independent(TypeInfo typeInfo) {
        ValueImpl.IndependentImpl v = typeInfo.analysis().getOrNull(PropertyImpl.INDEPENDENT_TYPE,
                ValueImpl.IndependentImpl.class);
        return v == null ? "-" : v.toString();
    }

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().build()).analyze(ao);
        assertEquals("@Dependent", independent(X.findSubType("Stk")));
        assertEquals("@Dependent", independent(X.findSubType("Fixed")));
        assertEquals("@Independent", independent(X.findSubType("Plain")));
    }
}
