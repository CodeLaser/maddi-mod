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
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * A setter's parameter is as independent as its type: the setter stores it in a field, and hands the object no more
 * than the type lets through. Before this was decided, setter parameters had no independence verdict at all, in
 * any configuration.
 */
public class TestSetterParameterIndependence extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.List;
            class X {
                private int i;
                private String s;
                private List<String> list;
                void setI(int i) { this.i = i; }
                void setS(String s) { this.s = s; }
                void setList(List<String> list) { this.list = list; }
                X withI(int i) { this.i = i; return this; }
            }
            """;

    // a type parameter and an indexed setter
    @Language("java")
    private static final String INPUT2 = """
            package a.b;
            class Y<T> {
                private T t;
                private final String[] array = new String[3];
                void setT(T t) { this.t = t; }
                void setArray(int k, String v) { array[k] = v; }
            }
            """;

    private static String independent(ParameterInfo pi) {
        ValueImpl.IndependentImpl v = pi.analysis().getOrNull(PropertyImpl.INDEPENDENT_PARAMETER,
                ValueImpl.IndependentImpl.class);
        return v == null ? "-" : v.toString();
    }

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().build()).analyze(ao);
        assertEquals("@Independent", independent(X.findUniqueMethod("setI", 1).parameters().getFirst()));
        assertEquals("@Independent", independent(X.findUniqueMethod("setS", 1).parameters().getFirst()));
        assertEquals("@Dependent", independent(X.findUniqueMethod("setList", 1).parameters().getFirst()));
        assertEquals("@Independent", independent(X.findUniqueMethod("withI", 1).parameters().getFirst()));
    }

    @Test
    public void test2() {
        TypeInfo Y = javaInspector.parse("a.b.Y", INPUT2);
        List<Info> ao = prepWork(Y);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().build()).analyze(ao);
        assertEquals("@Independent(hc=true)", independent(Y.findUniqueMethod("setT", 1).parameters().getFirst()));
        MethodInfo setArray = Y.findUniqueMethod("setArray", 2);
        assertEquals("@Independent", independent(setArray.parameters().get(0)));
        assertEquals("@Independent", independent(setArray.parameters().get(1)));
    }
}
