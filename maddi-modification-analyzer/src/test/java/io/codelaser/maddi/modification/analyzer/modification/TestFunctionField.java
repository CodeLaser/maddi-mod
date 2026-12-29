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

import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.link.impl.Gate;

/**
 * CodeLaser/maddi-mod#141, opt-out NOFUNCTIONFIELDIGNORED: calling the function in a final field does not modify the object
 * that holds the field. What the function does to its argument, and what a function of the type's own does, counts.
 */
public class TestFunctionField extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import io.codelaser.maddi.annotation.Modified;
            import java.util.*;
            import java.util.function.*;
            class X {
                // vavr's Multimap.ContainerType
                enum Kind {
                    SET((c, e) -> c + e), SEQ((c, e) -> e + c);
                    private final BiFunction<String, String, String> add;
                    Kind(BiFunction<String, String, String> add) { this.add = add; }
                    String okAdd(String c, String e) { return add.apply(c, e); }
                }
                static final class Uses {
                    private final Kind kind;
                    Uses(Kind kind) { this.kind = kind; }
                    String okUse() { return kind.okAdd("a", "b"); }
                }
                static final class Given {
                    private final Function<String, String> f;
                    Given(Function<String, String> f) { this.f = f; }
                    String okCall() { return f.apply("a"); }
                    String okLocal() { Function<String, String> g = f; return g.apply("a"); }
                }
                static String okGiven(Given g) { return g.okCall() + g.f.apply("b"); }
                // the type's own functions
                static final class Counts {
                    int n;
                    private final Runnable inc = () -> n++;
                    private final Runnable step = this::modStep;
                    private final Runnable inConstructor;
                    private final Supplier<Integer> read = () -> n;
                    Counts() { inConstructor = () -> { n += 2; }; }
                    void modStep() { n++; }
                    void modInc() { inc.run(); }
                    void modByReference() { step.run(); }
                    void modInConstructor() { inConstructor.run(); }
                    int okRead() { return read.get(); }
                }
                static void modCounts(Counts counts) { counts.inc.run(); }
                // what the function does to its argument
                static final class Argument {
                    private final Consumer<StringBuilder> f;
                    private final StringBuilder sb = new StringBuilder();
                    Argument(Consumer<StringBuilder> f) { this.f = f; }
                    void modOwn() { f.accept(sb); }
                }
                static final class Hands {
                    private final Consumer<StringBuilder> f;
                    Hands(Consumer<StringBuilder> f) { this.f = f; }
                    void okHands(StringBuilder s) { f.accept(s); }
                }
                // not final, not a function type, contracted
                static final class Others {
                    private Function<String, String> notFinal = s -> s;
                    private final Iterator<String> iterator;
                    @Modified private final Function<String, String> contracted;
                    Others(Iterator<String> i, Function<String, String> f) { iterator = i; contracted = f; }
                    void set(Function<String, String> f) { notFinal = f; }
                    String modNotFinal() { return notFinal.apply("a"); }
                    String modNoFunction() { return iterator.next(); }
                    String modContracted() { return contracted.apply("a"); }
                }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                .setModificationViaReachability(true).build()).analyze(ao);
        // the name says what is expected
        String wrong = ao.stream().filter(i -> i instanceof MethodInfo mi && mi.name().matches("(ok|mod)[A-Z].*"))
                .map(i -> (MethodInfo) i)
                .filter(mi -> mi.name().startsWith("ok") != (mi.isStatic() ? mi.parameters().getFirst().isUnmodified()
                        : mi.isNonModifying()))
                .map(mi -> mi.typeInfo().simpleName() + "." + mi.name()).sorted().collect(Collectors.joining(", "));
        assertEquals(!Gate.isSet("NOFUNCTIONFIELDIGNORED") ? ""
                : "Counts.okRead, Given.okCall, Given.okLocal, Hands.okHands, Kind.okAdd, Uses.okUse, X.okGiven", wrong);
        // the function fields: modified only when a function of the type's own modifies (the book's §070)
        String fields = ao.stream().filter(i -> i instanceof FieldInfo f && f.name().matches("add|f|inc|step|inConstructor|read"))
                .map(i -> (FieldInfo) i).filter(f -> !f.isUnmodified()).map(f -> f.owner().simpleName() + "." + f.name())
                .sorted().collect(Collectors.joining(", "));
        assertEquals(!Gate.isSet("NOFUNCTIONFIELDIGNORED") ? "Counts.inConstructor, Counts.inc, Counts.step"
                : "Argument.f, Counts.inConstructor, Counts.inc, Counts.read, Counts.step, Given.f, Hands.f, Kind.add", fields);
        assertEquals("Hands.okHands:s false", ao.stream()
                .filter(i -> i instanceof MethodInfo mi && mi.name().equals("okHands")).map(i -> (MethodInfo) i)
                .map(mi -> "Hands.okHands:s " + mi.parameters().getFirst().isUnmodified()).findFirst().orElseThrow());
    }

    @Language("java")
    private static final String STORES = """
            package a.b;
            import java.util.function.*;
            class S {
                static class Fn { private final Function<String, String> f; Fn(Function<String, String> f) { this.f = f; } }
                static class NotFn { private final StringBuilder f; NotFn(StringBuilder f) { this.f = f; } }
                static class Two { private final Function<String, String> f; private final String g;
                    Two(Function<String, String> f, String g) { this.f = f; this.g = g; } }
                static class Empty { private final Runnable r = null; Empty() { } }
            }
            """;

    // a constructor that stores a function writes to the new object, as with a field of any other type
    @Test
    public void stores() {
        TypeInfo S = javaInspector.parse("a.b.S", STORES);
        List<Info> ao = prepWork(S);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                .setModificationViaReachability(true).build()).analyze(ao);
        assertEquals("Empty false, Fn true, NotFn true, Two true", S.subTypes().stream()
                .map(t -> t.simpleName() + " " + t.constructors().getFirst().isModifying()).collect(Collectors.joining(", ")));
        assertEquals("true, true", S.findSubType("Fn").fields().getFirst().isUnmodified() + ", "
                                   + S.findSubType("Fn").constructors().getFirst().parameters().getFirst().isUnmodified());
    }
}
