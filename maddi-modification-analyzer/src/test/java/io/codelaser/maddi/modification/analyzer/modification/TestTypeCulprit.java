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

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.analysis.Property;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.common.util.Culprits;

public class TestTypeCulprit extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            public class X {
                static final class Counter {
                    private int count;
                    void bump() { count = count + 1; }
                    int get() { return count; }
                }
                static final class Bag {
                    private final List<String> items = new ArrayList<>();
                    void add(String s) { items.add(s); }
                    int size() { return items.size(); }
                }
                static final class Holder {
                    private final List<String> items = new ArrayList<>();
                    List<String> items() { return items; }
                }
                interface Shape {
                    double area();
                }
                static final class Circle implements Shape {
                    private static int calls;
                    private final double radius;
                    Circle(double radius) { this.radius = radius; }
                    public double area() { calls++; return 3.14 * radius * radius; }
                }
                static final class Square implements Shape {
                    private final double side;
                    Square(double side) { this.side = side; }
                    public double area() { return side * side; }
                }
                static final class Box<T> {
                    private final T t;
                    Box(T t) { this.t = t; }
                    T get() { return t; }
                }
                static class Name {
                    private final String name;
                    Name(String name) { this.name = name; }
                    String name() { return name; }
                }
                static final class Point {
                    private final int x;
                    Point(int x) { this.x = x; }
                    int x() { return x; }
                }
            }
            """;

    private static String culprit(Info info, Property property) {
        var c = info.analysis().getOrNull(property, ValueImpl.CulpritImpl.class);
        return c == null ? null : c.steps().stream().map(st -> st.line() + " " + st.text())
                .collect(Collectors.joining(" <- "));
    }

    // the steps that open a reason: their stable kind and the elements they name (CodeLaser/maddi-mod#202)
    private static String kinds(Info info, Property property) {
        var c = info.analysis().getOrNull(property, ValueImpl.CulpritImpl.class);
        return c == null ? null : c.steps().stream().filter(st -> st.kind() != null)
                .map(st -> st.kind() + st.elements().stream().map(TestTypeCulprit::name)
                        .collect(Collectors.joining(",", "[", "]")))
                .collect(Collectors.joining(" "));
    }

    private static String name(Info info) {
        return switch (info) {
            case TypeInfo t -> t.simpleName();
            case MethodInfo m -> m.name() + "()";
            default -> info.simpleName();
        };
    }

    private TypeInfo analyze() {
        TypeInfo x = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepAnalyzer.doPrimaryTypes(Set.of(x));
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10)
                .setModificationViaReachability(true)
                .build()).analyze(ao);
        return x;
    }

    private static final Property IMMUTABLE = PropertyImpl.IMMUTABLE_CULPRIT;

    private static String why(TypeInfo x, String name) {
        return culprit(nested(x, name), PropertyImpl.IMMUTABLE_CULPRIT);
    }

    private static String container(TypeInfo y, String name) {
        return culprit(nested(y, name), PropertyImpl.CONTAINER_CULPRIT);
    }

    private static TypeInfo nested(TypeInfo x, String name) {
        return x.subTypes().stream().filter(t -> name.equals(t.simpleName())).findFirst().orElseThrow();
    }

    @DisplayName("why a type is not @Immutable: the first rule it fails, at the member that fails it")
    @Test
    public void test() {
        boolean before = Culprits.ENABLED;
        Culprits.ENABLED = true;
        try {
            TypeInfo x = analyze();
            // @Mutable: rule 0, the field and where it is assigned after construction
            assertEquals("6 field count is assigned after construction (rule 0: all fields effectively final)"
                         + " <- 7 assigned in bump(..): this.count=this.count+1", why(x, "Counter"));
            // @FinalFields: rule 1, with the guard's evidence
            assertEquals("11 field items is modified (rule 1: all fields @NotModified)"
                         + " <- 12 Method 'add' modifies field 'items' ('items.add(...)')", why(x, "Bag"));
            // @FinalFields: rule 3; and the type is @Dependent for the same reason, said without the rule
            assertEquals("16 field items is dependent: exposed to, or shared with, the outside world (rule 3)"
                         + " <- 17 Method 'items' returns field 'items': the caller can modify it", why(x, "Holder"));
            assertEquals("16 field items is dependent: exposed to, or shared with, the outside world"
                         + " <- 17 Method 'items' returns field 'items': the caller can modify it",
                    culprit(nested(x, "Holder"), PropertyImpl.DEPENDENT_CULPRIT));
            // @FinalFields on an interface: its abstract method is modifying because an implementation is
            assertEquals("20 abstract method area(..) is @Modified (abstract methods must be @NotModified)"
                         + " <- 26 because Circle.area(..), which implements it, is @Modified: modifies its type's"
                         + " own static state", why(x, "Shape"));
            assertEquals("23 field calls is assigned after construction (rule 0: all fields effectively final)"
                         + " <- 26 assigned in area(..): Circle.calls++", why(x, "Circle"));
            // @Immutable(hc=true): a type parameter, or a type that can be extended
            assertEquals("34 field t is of type parameter T: its objects are hidden content, of any type",
                    why(x, "Box"));
            assertEquals("38 Name can be extended: a subtype may add content this type cannot see", why(x, "Name"));
            // @Immutable: nothing to explain
            assertNull(why(x, "Square"));
            assertNull(why(x, "Point"));
            assertNull(culprit(nested(x, "Bag"), PropertyImpl.DEPENDENT_CULPRIT), "independent");

            // the same reasons, as a program reads them: a stable kind, and the members named
            assertEquals("FIELD_ASSIGNED_AFTER_CONSTRUCTION[count,bump()]", kinds(nested(x, "Counter"), IMMUTABLE));
            assertEquals("MODIFIED_FIELD[items,add()]", kinds(nested(x, "Bag"), IMMUTABLE));
            assertEquals("DEPENDENT_FIELD[items,items()]", kinds(nested(x, "Holder"), IMMUTABLE));
            assertEquals("DEPENDENT_FIELD[items,items()]", kinds(nested(x, "Holder"), PropertyImpl.DEPENDENT_CULPRIT));
            assertEquals("MODIFYING_ABSTRACT_METHOD[area(),area()]", kinds(nested(x, "Shape"), IMMUTABLE));
            assertEquals("TYPE_PARAMETER_FIELD[t]", kinds(nested(x, "Box"), IMMUTABLE));
            assertEquals("EXTENSIBLE[Name]", kinds(nested(x, "Name"), IMMUTABLE));
        } finally {
            Culprits.ENABLED = before;
        }
    }

    @Language("java")
    private static final String CONTAINERS = """
            package a.b;
            import java.util.List;
            public class Y {
                static final class Sink {
                    void fill(List<String> list) { list.add("x"); }
                    int size(List<String> list) { return list.size(); }
                }
                static final class Two {
                    Two(List<String> a) { a.clear(); }
                    void both(List<String> b, List<String> c) { b.add("b"); helper(c); }
                    private static void helper(List<String> d) { d.add("d"); }
                }
                interface Filler {
                    void fill(List<String> list);
                }
                static final class Adding implements Filler {
                    public void fill(List<String> list) { list.add("a"); }
                }
                static final class Reading implements Filler {
                    public void fill(List<String> list) { System.out.println(list.size()); }
                }
                static final class Fine {
                    int size(List<String> list) { return list.size(); }
                }
            }
            """;

    @DisplayName("why a type is not @Container: each modified parameter, where it is modified")
    @Test
    public void container() {
        boolean before = Culprits.ENABLED;
        Culprits.ENABLED = true;
        try {
            TypeInfo y = javaInspector.parse("a.b.Y", CONTAINERS);
            List<Info> ao = prepAnalyzer.doPrimaryTypes(Set.of(y));
            new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                    .setMaxIterations(10)
                    .setModificationViaReachability(true)
                    .build()).analyze(ao);
            assertEquals("5 parameter list of fill(..) is modified: calls list.add(..), a modifying method outside"
                         + " the analysis", container(y, "Sink"));
            // one step per modified parameter, the constructor's included; a private method's parameters do not count
            assertEquals("9 parameter a of the constructor is modified: calls a.clear(..), a modifying method outside"
                         + " the analysis <- 10 parameter b of both(..) is modified: calls b.add(..), a modifying"
                         + " method outside the analysis <- 10 parameter c of both(..) is modified: calls helper(..)",
                    container(y, "Two"));
            // an abstract method's parameter: the implementation that modifies it
            assertEquals("14 parameter list of fill(..) is modified: Adding.fill(..), which implements it, modifies it",
                    container(y, "Filler"));
            assertEquals("MODIFIED_PARAMETER[a,<init>()] MODIFIED_PARAMETER[b,both()] MODIFIED_PARAMETER[c,both()]",
                    kinds(nested(y, "Two"), PropertyImpl.CONTAINER_CULPRIT));
            assertEquals("MODIFIED_PARAMETER[list,fill(),fill()]", kinds(nested(y, "Filler"),
                    PropertyImpl.CONTAINER_CULPRIT));
            assertNull(container(y, "Reading"));
            assertNull(container(y, "Fine"));
        } finally {
            Culprits.ENABLED = before;
        }
    }

    @Language("java")
    private static final String MANY = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            public class Z {
                static final class Two {
                    private int a;
                    private int b;
                    void bumpA() { a = a + 1; }
                    void setB(int b) { this.b = b; }
                }
                static final class Mods {
                    private final List<String> one = new ArrayList<>();
                    private final List<String> two = new ArrayList<>();
                    void add(String s) { one.add(s); two.add(s); }
                }
                static class Hidden<T> {
                    private final T t;
                    Hidden(T t) { this.t = t; }
                    T get() { return t; }
                }
            }
            """;

    @DisplayName("every reason a type misses the next level, when a run asks for all of them (#203)")
    @Test
    public void allReasons() {
        boolean before = Culprits.ENABLED;
        boolean allBefore = Culprits.ALL_REASONS;
        Culprits.ENABLED = true;
        try {
            Culprits.ALL_REASONS = false;
            TypeInfo first = analyzeZ("Z");
            assertEquals("FIELD_ASSIGNED_AFTER_CONSTRUCTION[a,bumpA()]", kinds(nested(first, "Two"), IMMUTABLE));
            assertEquals("MODIFIED_FIELD[one,add()]", kinds(nested(first, "Mods"), IMMUTABLE));
            assertEquals("TYPE_PARAMETER_FIELD[t]", kinds(nested(first, "Hidden"), IMMUTABLE));

            Culprits.ALL_REASONS = true;
            TypeInfo z = analyzeZ("W"); // the same types, parsed once more under another name
            assertEquals("FIELD_ASSIGNED_AFTER_CONSTRUCTION[a,bumpA()] FIELD_ASSIGNED_AFTER_CONSTRUCTION[b,setB()]"
                         + " SETTER[setB()]", kinds(nested(z, "Two"), IMMUTABLE));
            assertEquals("MODIFIED_FIELD[one,add()] MODIFIED_FIELD[two,add()]", kinds(nested(z, "Mods"), IMMUTABLE));
            assertEquals("TYPE_PARAMETER_FIELD[t] EXTENSIBLE[Hidden]", kinds(nested(z, "Hidden"), IMMUTABLE));
            // the follow-up steps stay with their reason: the first reason reads as it does alone
            assertTrue(culprit(nested(z, "Two"), IMMUTABLE).startsWith(culprit(nested(first, "Two"), IMMUTABLE)));
        } finally {
            Culprits.ENABLED = before;
            Culprits.ALL_REASONS = allBefore;
        }
    }

    private TypeInfo analyzeZ(String name) {
        TypeInfo z = javaInspector.parse("a.b." + name, MANY.replace("public class Z", "public class " + name));
        List<Info> ao = prepAnalyzer.doPrimaryTypes(Set.of(z));
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10)
                .setModificationViaReachability(true)
                .build()).analyze(ao);
        return z;
    }

    @DisplayName("no type culprit unless a run asks for it")
    @Test
    public void offByDefault() {
        TypeInfo x = analyze();
        assertNull(culprit(nested(x, "Counter"), PropertyImpl.IMMUTABLE_CULPRIT));
    }
}
