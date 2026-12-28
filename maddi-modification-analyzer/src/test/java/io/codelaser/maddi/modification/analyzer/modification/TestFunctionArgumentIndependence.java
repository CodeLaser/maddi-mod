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
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * CodeLaser/maddi-mod#328, the book's §080: a function that is applied to a part of the object sees that part.
 */
public class TestFunctionArgumentIndependence extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            import java.util.function.*;
            class X<T> {
                private final T t;
                private final List<T> list;
                private final List<String> strings;
                private final StringBuilder sb = new StringBuilder();
                X(T t, List<T> list, List<String> strings) { this.t = t; this.list = List.copyOf(list); this.strings = new ArrayList<>(strings); }
                // hidden content
                void hcField(Consumer<T> f) { f.accept(t); }
                void hcLoop(Consumer<T> f) { for (T e : list) f.accept(e); }
                void hcLocal(Consumer<T> f) { T local = t; f.accept(local); }
                <R> R hcResult(Function<T, R> f) { return f.apply(t); }
                // accessible content
                void depList(Consumer<List<String>> f) { f.accept(strings); }
                void depBuilder(Consumer<StringBuilder> f) { f.accept(sb); }
                void depSecond(BiConsumer<Integer, StringBuilder> f) { f.accept(3, sb); }
                // through a call
                List<String> strings() { return strings; }
                void depView(Consumer<List<String>> f) { f.accept(strings.subList(0, 1)); }
                void depGetter(Consumer<List<String>> f) { f.accept(strings()); }
                void hcCall(Consumer<T> f) { f.accept(list.get(0)); }
                // KNOWN GAP: applied inside a lambda, of which the method's summary has no link: should be dependent, hc
                void gapInLambda(Consumer<List<String>> f) { Runnable r = () -> f.accept(strings); r.run(); }
                void gapCallInLambda(Consumer<List<String>> f) { Runnable r = () -> f.accept(strings.subList(0, 1)); r.run(); }
                void gapInForEach(Consumer<T> f) { list.forEach(e -> f.accept(e)); }
                // nothing of the object
                void okSize(Consumer<Integer> f) { f.accept(strings.size()); }
                void okString(Consumer<String> f) { for (String s : strings) f.accept(s); }
                void okParameter(T p, Consumer<T> f) { f.accept(p); }
                void okNew(Consumer<StringBuilder> f) { f.accept(new StringBuilder()); }
                void okCopy(Consumer<List<String>> f) { f.accept(new ArrayList<>(strings)); }
                static <S> void okStatic(List<S> in, Consumer<S> f) { for (S s : in) f.accept(s); }
            }
            """;

    private static String level(String name) {
        if (System.getenv("FUNCTIONARGUMENTINDEPENDENCE") == null || name.startsWith("ok")
            || name.startsWith("gap")) return "@Independent";
        return name.startsWith("hc") ? "@Independent(hc=true)" : "@Dependent";
    }

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                .setModificationViaReachability(true).build()).analyze(ao);
        // the name says what is expected of the function
        assertEquals("", X.methodStream().filter(mi -> !mi.parameters().isEmpty())
                .filter(mi -> !level(mi.name()).equals(String.valueOf(mi.parameters().getLast().analysis().getOrNull(
                        PropertyImpl.INDEPENDENT_PARAMETER, ValueImpl.IndependentImpl.class))))
                .map(mi -> mi.name() + " " + mi.parameters().getLast().analysis().getOrNull(
                        PropertyImpl.INDEPENDENT_PARAMETER, ValueImpl.IndependentImpl.class))
                .sorted().collect(Collectors.joining(", ")));
    }
}
