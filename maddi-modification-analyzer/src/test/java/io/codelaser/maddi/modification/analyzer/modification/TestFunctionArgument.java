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
import static org.junit.jupiter.api.Assertions.assertFalse;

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
 * What a function does to its argument must be seen somewhere (the book's §080). For a parameter of the method that
 * applies the function, the caller that supplies the function sees it (TestFunctionParameter). For a field, a static
 * field, or a captured function there is no such caller: the method that applies the function is modifying. Reading
 * CodeLaser/maddi-mod#160 as an implicit {@code @IgnoreModifications} lost all of these, and made Plain immutable.
 */
public class TestFunctionArgument extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            import java.util.function.*;
            class X {
                static final class Plain {
                    private final StringBuilder t = new StringBuilder();
                    <U> U okApply(Function<StringBuilder, U> f) { return f.apply(t); }
                    void modSelf() { okApply(s -> s.append("x")); }
                    int okSelf() { return okApply(s -> s.length()); }
                }
                static void modField(Plain p) { p.okApply(s -> s.append("x")); }
                static void modFieldReference(Plain p) { p.okApply(StringBuilder::reverse); }
                static int okField(Plain p) { return p.okApply(s -> s.length()); }
                static final class Own { int n; void modInc() { n++; } int okN() { return n; } }
                static final class Holder {
                    private final Own own = new Own();
                    void okWith(Consumer<Own> f) { f.accept(own); }
                    void okTwice(Consumer<Own> f) { okWith(f); okWith(f); }
                }
                static void modOwn(Holder h) { h.okWith(o -> o.modInc()); }
                static void modOwnReference(Holder h) { h.okWith(Own::modInc); }
                static void modOwnTwice(Holder h) { h.okTwice(Own::modInc); }
                static void okOwn(Holder h) { h.okWith(o -> o.okN()); }
                static void modUnknown(Holder h, Object any) { h.okWith((Consumer<Own>) any); }
                // the function is captured, and applied later
                interface Check { void modCheck(Own o); }
                static Check capture(Consumer<Own> f) { return new Check() { @Override public void modCheck(Own o) { f.accept(o); } }; }
                static Check captureLambda(Consumer<Own> f) { return o -> f.accept(o); }
                static void modLater(Own o) { capture(Own::modInc).modCheck(o); }
                static final class Stored {
                    private final Consumer<Own> f;
                    Stored(Consumer<Own> f) { this.f = f; }
                    void modRun(Own o) { f.accept(o); }
                }
                static final Own SHARED = new Own();
                static void hands(Consumer<Own> f) { f.accept(SHARED); }
                static void increments() { hands(Own::modInc); }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                .setModificationViaReachability(true).build()).analyze(ao);
        String wrong = ao.stream().filter(i -> i instanceof MethodInfo mi && mi.name().matches("(ok|mod)[A-Z].*"))
                .map(i -> (MethodInfo) i)
                .filter(mi -> mi.name().startsWith("ok") != (mi.isStatic() || mi.name().equals("modCheck") || mi.name().equals("modRun")
                        ? mi.parameters().getFirst().isUnmodified() : mi.isNonModifying()))
                .map(MethodInfo::fullyQualifiedName).sorted().collect(Collectors.joining("\n"));
        // the ones that only read are modifying for now: the function supplied is not looked at for a field
        assertEquals("""
                a.b.X.Holder.okTwice(java.util.function.Consumer)
                a.b.X.Holder.okWith(java.util.function.Consumer)
                a.b.X.Plain.okApply(java.util.function.Function)
                a.b.X.Plain.okSelf()
                a.b.X.okField(a.b.X.Plain)
                a.b.X.okOwn(a.b.X.Holder)""", wrong);
        assertFalse(X.getFieldByName("SHARED", true).isUnmodified());
        for (String name : List.of("Plain", "Holder")) {
            assertEquals("@FinalFields", X.findSubType(name).analysis()
                    .getOrNull(PropertyImpl.IMMUTABLE_TYPE, ValueImpl.ImmutableImpl.class).toString());
        }
    }
}
