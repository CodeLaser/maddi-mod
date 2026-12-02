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

package io.codelaser.maddi.modification.analyzer.guard;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.analysis.Message;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.prepwork.io.DecoratorImpl;

/**
 * CodeLaser/maddi-mod#78: {@code @UtilityClass}, {@code @Singleton} and {@code @ExtensionClass} computed, on the
 * shapes of the IDE demos (Strings, ListTools, Checks, Ranges, Clock) and around the rules' edges. A hand-written
 * annotation the computation does not uphold is written as it is, and reported.
 */
public class TestUtilityClass extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import io.codelaser.maddi.annotation.type.Singleton;
            import io.codelaser.maddi.annotation.type.UtilityClass;
            import java.util.Collections;
            import java.util.Comparator;
            import java.util.List;
            import java.util.Objects;
            public class P {
                static final class Strings {
                    private Strings() { }
                    public static String reverse(String s) { return new StringBuilder(s).reverse().toString(); }
                    public static boolean isPalindrome(String s) { return s.equals(reverse(s)); }
                    public static String repeat(String s, int n) { return s.repeat(n); }
                }
                @UtilityClass
                static final class ListTools {
                    private ListTools() { }
                    public static void sortInPlace(List<String> list) { Collections.sort(list); }
                    public static void addTwice(List<String> list, String s) { list.add(s); list.add(s); }
                    public static String first(List<String> list) { return list.get(0); }
                }
                static final class Checks {
                    private Checks() { }
                    public static <T> T requireNonNull(T t, String what) { Objects.requireNonNull(t, what); return t; }
                    public static int requirePositive(int i) {
                        if (i <= 0) throw new IllegalArgumentException("not positive: " + i);
                        return i;
                    }
                    public static String orDefault(String s, String dflt) { return s == null ? dflt : s; }
                }
                static final class Ranges {
                    private Ranges() { }
                    public static int span(int a, int b) { return Math.abs(a - b); }
                }
                static final class Clock {
                    public static final Clock INSTANCE = new Clock();
                    private long ticks;
                    private Clock() { }
                    public long tick() { return ++ticks; }
                }
                // one instance, no state, only called: a utility class written as a singleton
                static final class Stateless {
                    static final Stateless INSTANCE = new Stateless();
                    private Stateless() { }
                    int twice(int i) { return 2 * i; }
                    static int use() { return INSTANCE.twice(3); }
                }
                // one instance, no state, but returned: a singleton
                static final class Returned {
                    private static final Returned INSTANCE = new Returned();
                    private Returned() { }
                    static Returned get() { return INSTANCE; }
                    int twice(int i) { return 2 * i; }
                }
                // one instance, no state, with a supertype: a singleton
                static final class ByLength implements Comparator<String> {
                    static final ByLength INSTANCE = new ByLength();
                    private ByLength() { }
                    public int compare(String a, String b) { return Integer.compare(a.length(), b.length()); }
                }
                // two instances: neither
                static final class Two {
                    static final Two A = new Two();
                    static final Two B = new Two();
                    private Two() { }
                }
                // a public constructor: no candidate
                static final class Open {
                    public Open() { }
                    static int one() { return 1; }
                }
                // contracted @Singleton, computed a utility class: the contract is written, and reported
                @Singleton
                static final class Claimed {
                    private Claimed() { }
                    static int one() { return 1; }
                }
            }
            """;

    private static final String EXPECTED = """
            ByLength=Singleton
            Checks=UtilityClass
            Claimed=Singleton
            Clock=Singleton
            ListTools=ExtensionClass(of=List)
            Open=-
            Ranges=UtilityClass
            Returned=Singleton
            Stateless=UtilityClass
            Strings=ExtensionClass(of=String)
            Two=-
            """;

    @Test
    public void test() {
        TypeInfo P = javaInspector.parse("a.b.P", INPUT);
        List<Info> ao = prepWork(P);
        IteratingAnalyzerImpl analyzer = new IteratingAnalyzerImpl(javaInspector,
                new IteratingAnalyzerImpl.ConfigurationBuilder()
                        .setMaxIterations(10)
                        .setNullability(true)
                        .setGuardContracts(true)
                        .build());
        analyzer.analyze(ao);
        String result = P.subTypes().stream().map(t -> t.simpleName() + "=" + verdict(t)).sorted()
                .collect(Collectors.joining("\n", "", "\n"));
        assertEquals(EXPECTED, result);
        List<String> violations = analyzer.messages().stream()
                .filter(m -> "contract-violation".equals(m.category()))
                .map(Message::message).toList();
        assertEquals(List.of("type a.b.P.Claimed is not @Singleton, violating its contract; computed: @UtilityClass"),
                violations);

        // only the most specific annotation is shown: @ExtensionClass in place of @UtilityClass in place of @Immutable
        DecoratorImpl decorator = new DecoratorImpl(runtime, javaInspector.mainSources());
        String decorated = Stream.of("Strings", "ListTools", "Checks", "Clock", "Two")
                .map(n -> n + ": " + decorator.annotations(P.findSubType(n)).stream().map(Object::toString)
                        .collect(Collectors.joining(" ")))
                .collect(Collectors.joining("\n", "", "\n"));
        assertEquals("""
                Strings: @Container @ExtensionClass(of=String.class)
                ListTools: @ExtensionClass(of=List.class)
                Checks: @Container @UtilityClass
                Clock: @Container @Independent @Singleton
                Two: @ImmutableContainer
                """, decorated);
    }

    private static String verdict(TypeInfo t) {
        Set<TypeInfo> of = t.analysis().getOrDefault(PropertyImpl.EXTENSION_CLASS, ValueImpl.SetOfTypeInfoImpl.EMPTY)
                .typeInfoSet();
        if (!of.isEmpty()) return "ExtensionClass(of=" + of.iterator().next().simpleName() + ")";
        if (t.analysis().getOrDefault(PropertyImpl.UTILITY_CLASS, ValueImpl.BoolImpl.FALSE).isTrue()) {
            return "UtilityClass";
        }
        if (t.analysis().getOrDefault(PropertyImpl.SINGLETON, ValueImpl.BoolImpl.FALSE).isTrue()) return "Singleton";
        return "-";
    }
}
