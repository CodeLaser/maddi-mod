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
import java.util.Map;
import java.util.TreeMap;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * #306: a method that returns a part of its parameter says so in the parameter's independence, and an abstract method
 * takes it over from its implementations. The other half, which field the part is, is in the link engine.
 */
public class TestReturnedPart extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            public class X {
                static final class Node { Node next; String name; }
                static abstract class Helper {
                    abstract Node itself(Node f);
                    abstract Node part(Node f);
                    abstract String immutablePart(Node f);
                    abstract Node unrelated(Node f);
                    abstract Node oneOfTwo(Node f);
                    abstract int number(int f);
                }
                static final class A extends Helper {
                    Node itself(Node f) { return f; }
                    Node part(Node f) { return f.next; }
                    String immutablePart(Node f) { return f.name; }
                    Node unrelated(Node f) { return new Node(); }
                    Node oneOfTwo(Node f) { return new Node(); }
                    int number(int f) { return f; }
                }
                static final class B extends Helper {
                    Node itself(Node f) { return f; }
                    Node part(Node f) { return f.next; }
                    String immutablePart(Node f) { return f.name; }
                    Node unrelated(Node f) { return new Node(); }
                    Node oneOfTwo(Node f) { return f.next; }
                    int number(int f) { return f; }
                }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(30).setModificationViaReachability(true).build()).analyze(ao);
        assertEquals(Map.of("itself", true, "part", true, "immutablePart", false, "unrelated", false, "oneOfTwo", true,
                "number", false),
                returned(X, "Helper"));
        assertEquals(Map.of("itself", true, "part", true, "immutablePart", false, "unrelated", false, "oneOfTwo", false,
                "number", false),
                returned(X, "A"));
        assertEquals(Map.of("itself", true, "part", true, "immutablePart", false, "unrelated", false, "oneOfTwo", true,
                "number", false),
                returned(X, "B"));
    }

    private static Map<String, Boolean> returned(TypeInfo X, String type) {
        Map<String, Boolean> result = new TreeMap<>();
        X.findSubType(type).methods().forEach(m -> result.put(m.name(), m.parameters().getFirst().analysis()
                .getOrDefault(PropertyImpl.INDEPENDENT_PARAMETER, ValueImpl.IndependentImpl.DEPENDENT)
                .linkToParametersReturnValue().containsKey(-1)));
        return result;
    }

    @Language("java")
    private static final String KEPT_AND_RETURNED = """
            package a.c;
            import java.util.ArrayList;
            import java.util.List;
            public class Y {
                interface Case<T> { T apply(T t); }
                static final class Keep<T> implements Case<T> {
                    private final List<T> seen = new ArrayList<>();
                    public T apply(T t) { seen.add(t); return t; }
                }
                static final class Match<T> {
                    private final T value;
                    Match(T value) { this.value = value; }
                    T of(Case<T>[] cases) { for (Case<T> c : cases) { return c.apply(value); } return null; }
                    T one(Case<T> c) { return c.apply(value); }
                    void put(Case<T> c) { c.apply(value); }
                }
            }
            """;

    /*
     vavr's API.Match.of: 'apply' returns its parameter and keeps it as well. Its value says both (hc=true and
     dependentReturnValue), and a caller that hands over its own field shares that content with the case.
     */
    @Test
    public void keptAndReturned() {
        TypeInfo Y = javaInspector.parse("a.c.Y", KEPT_AND_RETURNED);
        List<Info> ao = prepWork(Y);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(30).setModificationViaReachability(true).build()).analyze(ao);
        assertEquals("@Independent(hc=true, dependentReturnValue=true)", independent(Y, "Case", "apply"));
        for (String name : List.of("of", "one", "put")) {
            assertEquals("@Independent(hc=true)", independent(Y, "Match", name), name);
        }
    }

    private static String independent(TypeInfo type, String subType, String method) {
        return type.findSubType(subType).findUniqueMethod(method, 1).parameters().getFirst().analysis()
                .getOrDefault(PropertyImpl.INDEPENDENT_PARAMETER, ValueImpl.IndependentImpl.DEPENDENT).toString();
    }
}
