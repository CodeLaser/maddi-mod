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
 * CodeLaser/maddi-mod#160, the book's §080: a parameter of function type is implicitly {@code @IgnoreModifications}, on
 * every method, unless it is annotated {@code @Modified}. What the function does to its argument is not ignored.
 */
public class TestFunctionParameter extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import io.codelaser.maddi.annotation.Modified;
            import io.codelaser.maddi.annotation.rare.IgnoreModifications;
            import java.util.*;
            import java.util.function.*;
            class X {
                @FunctionalInterface interface Own { void run(String s); }
                interface Single { void run(String s); }
                static final class Plain<T> {
                    private final T t;
                    Plain(T t) { this.t = t; }
                    void visit(Consumer<T> f) { f.accept(t); }
                }
                static final class Explicit<T> {
                    private final T t;
                    Explicit(T t) { this.t = t; }
                    void visit(@IgnoreModifications Consumer<T> f) { f.accept(t); }
                }
                static void contracted(@Modified Consumer<String> f) { f.accept("a"); }
                static void own(Own f) { f.run("a"); }
                static void single(Single f) { f.run("a"); }
                static void handsOn(Consumer<String> f) { new Plain<>("a").visit(f); }
                interface Visitor { void visitAll(Consumer<String> f); }
                static final class Impl implements Visitor {
                    @Override public void visitAll(Consumer<String> f) { f.accept("a"); }
                }
                // what the function does to its argument
                static void each(List<StringBuilder> list, Consumer<StringBuilder> f) { for (StringBuilder s : list) f.accept(s); }
                static void clears(List<StringBuilder> clearedList) { each(clearedList, s -> s.setLength(0)); }
                static void one(StringBuilder list, Consumer<StringBuilder> f) { f.accept(list); }
                static void clearsOne(StringBuilder clearedList) { one(clearedList, s -> s.setLength(0)); }
                static void passesOn(List<StringBuilder> list, Consumer<StringBuilder> f) { each(list, f); }
                static void clearsIndirectly(List<StringBuilder> clearedList) { passesOn(clearedList, s -> s.setLength(0)); }
                static void reads(List<StringBuilder> list) { each(list, s -> s.length()); }
                // what the function does to something else
                private int n;
                void counts() { new Plain<>("a").visit(s -> n++); }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                .setModificationViaReachability(true).build()).analyze(ao);
        String parameters = ao.stream().filter(i -> i instanceof MethodInfo mi && !mi.isConstructor())
                .map(i -> (MethodInfo) i)
                .flatMap(mi -> mi.parameters().stream()).filter(pi -> pi.name().matches("f|list|clearedList"))
                .map(pi -> pi.methodInfo().typeInfo().simpleName() + "." + pi.methodInfo().name() + ":" + pi.name() + " "
                           + (pi.isUnmodified() ? "@NotModified" : "@Modified")).sorted().collect(Collectors.joining("\n"));
        String containers = ao.stream().filter(i -> i instanceof TypeInfo).map(i -> (TypeInfo) i)
                .filter(t -> t.simpleName().matches("Plain|Explicit|Impl|Visitor"))
                .map(t -> t.simpleName() + " " + t.analysis().getOrNull(PropertyImpl.CONTAINER_TYPE, ValueImpl.BoolImpl.class))
                .sorted().collect(Collectors.joining("\n"));
        boolean on = System.getenv("FUNCTIONPARAMETERIGNORED") != null;
        assertEquals("""
                Explicit.visit:f @NotModified
                Impl.visitAll:f %1$s
                Plain.visit:f %1$s
                Visitor.visitAll:f %1$s
                X.clears:clearedList @Modified
                X.clearsIndirectly:clearedList @Modified
                X.clearsOne:clearedList @Modified
                X.contracted:f @Modified
                X.each:f %1$s
                X.each:list @NotModified
                X.handsOn:f %1$s
                X.one:f %1$s
                X.one:list @NotModified
                X.own:f %1$s
                X.passesOn:f %1$s
                X.passesOn:list @NotModified
                X.reads:list @NotModified
                X.single:f @Modified
                Explicit true
                Impl %2$s
                Plain %2$s
                Visitor %2$s
                counts true""".formatted(on ? "@NotModified" : "@Modified", on),
                parameters + "\n" + containers + "\ncounts " + X.findUniqueMethod("counts", 0).isModifying());
    }
}
