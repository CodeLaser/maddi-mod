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
 * CodeLaser/maddi-mod#83: writes in a private method that nothing calls are no modifications. {@code Person}'s two
 * setters are never called: its fields are effectively final, and the type is immutable (with hidden content: it is
 * not final). {@code Holder}'s {@code add} is never called: its list is unmodified. The controls call the same
 * methods from a public one. A static initializer is run by the JVM: {@code HolderStatic}'s list is modified.
 * {@code PersonCtor}'s setter is called only from its constructor: part of construction, so it does not make the type
 * mutable either (maddi-mod#240, the setter exit of TypeImmutableAnalyzerImpl).
 */
public class TestUnreachablePrivateMethod extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            class X {
                static class Person {
                    private String name;
                    private int age;
                    Person(String name, int age) { this.name = name; this.age = age; }
                    public String getName() { return name; }
                    private void setName(String name) { this.name = name; }
                    public int getAge() { return age; }
                    private void setAge(int age) { this.age = age; }
                }
                static class PersonCtor {
                    private String name;
                    PersonCtor(String name) { setName(name); }
                    public String getName() { return name; }
                    private void setName(String name) { this.name = name; }
                }
                static class PersonControl {
                    private String name;
                    PersonControl(String name) { this.name = name; }
                    public String getName() { return name; }
                    public void rename(String n) { setName(n); }
                    private void setName(String name) { this.name = name; }
                }
                static class Holder {
                    private final List<String> list = new ArrayList<>();
                    public int size() { return list.size(); }
                    private void add(String s) { list.add(s); }
                }
                static class HolderStatic {
                    private static final List<String> list = new ArrayList<>();
                    static { list.add("x"); }
                    public static int size() { return list.size(); }
                }
                static class HolderControl {
                    private final List<String> list = new ArrayList<>();
                    public int size() { return list.size(); }
                    public void put(String s) { add(s); }
                    private void add(String s) { list.add(s); }
                }
            }
            """;

    private static final String EXPECTED = """
            Holder: list unmodified=true
            HolderControl: list unmodified=false
            HolderStatic: list unmodified=false
            Person: age final=true, name final=true; @Immutable(hc=true) @Container @Independent
            PersonControl: name final=false; @Container @Independent
            PersonCtor: name final=true; @Immutable(hc=true) @Container @Independent
            """;

    @Test
    public void fixpoint() {
        assertEquals(EXPECTED, run(false));
    }

    @Test
    public void reachability() {
        assertEquals(EXPECTED, run(true));
    }

    private String run(boolean modReach) {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10)
                .setModificationViaReachability(modReach)
                .build()).analyze(ao);
        return X.subTypes().stream().map(this::line).sorted().collect(Collectors.joining("\n", "", "\n"));
    }

    private String line(TypeInfo t) {
        if (t.simpleName().startsWith("Holder")) {
            return t.simpleName() + ": list unmodified=" + t.getFieldByName("list", true).isUnmodified();
        }
        String fields = t.fields().stream().map(f -> f.name() + " final=" + f.isPropertyFinal()).sorted()
                .collect(Collectors.joining(", "));
        return t.simpleName() + ": " + fields + "; " + typeVerdict(t);
    }

    private static String typeVerdict(TypeInfo t) {
        ValueImpl.ImmutableImpl immutable = t.analysis().getOrDefault(PropertyImpl.IMMUTABLE_TYPE,
                ValueImpl.ImmutableImpl.MUTABLE);
        boolean container = t.analysis().getOrDefault(PropertyImpl.CONTAINER_TYPE, ValueImpl.BoolImpl.FALSE).isTrue();
        io.codelaser.maddi.cst.api.analysis.Value.Independent independent = t.analysis().getOrDefault(PropertyImpl.INDEPENDENT_TYPE,
                ValueImpl.IndependentImpl.DEPENDENT);
        String s = immutable.isMutable() ? "" : immutable + " ";
        return (s + (container ? "@Container " : "") + (independent.isIndependent() ? "@Independent" : independent))
                .trim();
    }
}
