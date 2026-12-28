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
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * CodeLaser/maddi-mod#326: what a method without implementations hands out is the object's, as far as its type allows.
 */
public class TestGetterWithoutImplementation extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import io.codelaser.maddi.annotation.*;
            import io.codelaser.maddi.annotation.method.GetSet;
            import java.util.*;
            import java.util.function.*;
            class X {
                interface Bare<T> {
                    @NotModified T get();
                    @NotModified List<String> list();
                    @NotModified StringBuilder[] array();
                    @NotModified String string();
                    @NotModified int size();
                    @NotModified Object object();
                    @NotModified Bare<T> next();
                    @NotModified void none();
                }
                interface Single<T> { @NotModified T get(); }
                static <T, R> R okSingle(Single<T> val, Function<T, R> f) { return f.apply(val.get()); }
                static void modSingleDirect(Single<List<String>> v) { v.get().add("x"); }
                static void modSingle(Single<List<String>> v) { okSingle(v, e -> e.add("x")); }
                // immutable as long as nothing says otherwise: its immutability and next()'s independence wait for each other
                interface Node { @NotModified Node next(); @NotModified int value(); }
                interface Left { @NotModified Right right(); }
                interface Right { @NotModified Left left(); }
                // the same circles, with something in them that says otherwise
                interface NodeList { @NotModified NodeList next(); @NotModified List<String> list(); }
                interface LeftModifying { @NotModified RightModifying right(); void set(int i); }
                interface RightModifying { @NotModified LeftModifying left(); }
                interface Setter { @GetSet String getS(); @GetSet @Fluent Setter setS(String s); }
                static <T, R> R okApply(Bare<T> val, Function<T, R> f) { return f.apply(val.get()); }
                static void modDirect(Bare<List<String>> v) { v.get().add("x"); }
                static void modThrough(Bare<List<String>> v) { okApply(v, e -> e.add("x")); }
                static void modReference(Bare<List<String>> v) { okApply(v, List::removeFirst); }
                static void modList(Bare<String> v) { v.list().add("x"); }
                static void modArray(Bare<String> v) { v.array()[0] = null; }
                static void okReads(Bare<List<String>> v) { okApply(v, e -> e.size()); v.list().size(); v.string(); v.next().size(); }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                .setModificationViaReachability(true).build()).analyze(ao);
        assertEquals("""
                Bare.array @Dependent
                Bare.get @Independent(hc=true)
                Bare.list @Dependent
                Bare.next @Dependent
                Bare.none @Independent
                Bare.object @Independent(hc=true)
                Bare.size @Independent
                Bare.string @Independent
                Left.right @Independent(hc=true)
                LeftModifying.right @Dependent
                LeftModifying.set @Independent
                Node.next @Independent(hc=true)
                Node.value @Independent
                NodeList.list @Dependent
                NodeList.next @Dependent
                Right.left @Independent(hc=true)
                RightModifying.left @Dependent
                Setter.getS @Independent
                Setter.setS @Dependent
                Single.get @Independent(hc=true)""", ao.stream()
                .filter(i -> i instanceof MethodInfo mi && mi.typeInfo().isInterface())
                .map(i -> i.typeInfo().simpleName() + "." + i.simpleName() + " " + i.analysis().getOrNull(
                        PropertyImpl.INDEPENDENT_METHOD, ValueImpl.IndependentImpl.class))
                .sorted().collect(Collectors.joining("\n")));
        assertEquals("""
                Bare @FinalFields
                Left @Immutable(hc=true)
                LeftModifying @FinalFields
                Node @Immutable(hc=true)
                NodeList @FinalFields
                Right @Immutable(hc=true)
                RightModifying @FinalFields
                Setter @Mutable
                Single @Immutable(hc=true)""", ao.stream()
                .filter(i -> i instanceof TypeInfo ti && ti.isInterface())
                .map(i -> i.simpleName() + " " + i.analysis().getOrNull(PropertyImpl.IMMUTABLE_TYPE,
                        ValueImpl.ImmutableImpl.class)).sorted().collect(Collectors.joining("\n")));
        // the name says what is expected of the first parameter
        assertEquals("", ao.stream().filter(i -> i instanceof MethodInfo mi && mi.isStatic()).map(i -> (MethodInfo) i)
                .filter(mi -> mi.name().startsWith("ok") != mi.parameters().getFirst().isUnmodified())
                .map(MethodInfo::name).sorted().collect(Collectors.joining(", ")));
    }
}
