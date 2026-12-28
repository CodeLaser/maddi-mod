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
 * CodeLaser/maddi-mod#329: a type that puts its own mutable object into a collection of the caller hands it out.
 */
public class TestFieldInCollectionOfCaller extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            class X {
                // as a getter
                static class DepGetter { private final List<String> l; DepGetter(List<String> l) { this.l = new ArrayList<>(l); }
                    public List<String> get() { return l; } }
                static class DepAdd { private final List<String> l; DepAdd(List<String> l) { this.l = new ArrayList<>(l); }
                    public void addTo(List<List<String>> all) { all.add(l); } }
                static class DepPut { private final List<String> l; DepPut(List<String> l) { this.l = new ArrayList<>(l); }
                    public void addTo(Map<String, List<String>> all) { all.put("k", l); } }
                static class DepReturned { private final List<String> l; DepReturned(List<String> l) { this.l = new ArrayList<>(l); }
                    public List<List<String>> all() { List<List<String>> all = new ArrayList<>(); all.add(l); return all; } }
                static class DepOf { private final List<String> l; DepOf(List<String> l) { this.l = new ArrayList<>(l); }
                    public List<List<String>> all() { return List.of(l); } }
                // taken from the caller's collection
                static class DepTaken { private final List<String> l; DepTaken(List<List<String>> all) { this.l = all.get(0); } }
                // the elements only, which cannot change
                static class OkElements { private final List<String> l; OkElements(List<String> l) { this.l = new ArrayList<>(l); }
                    public void addTo(List<String> all) { all.addAll(l); } }
                static class OkCopy { private final List<String> l; OkCopy(List<String> l) { this.l = new ArrayList<>(l); }
                    public void addTo(List<List<String>> all) { all.add(new ArrayList<>(l)); } }
                static class OkImmutable { private final String s; OkImmutable(String s) { this.s = s; }
                    public void addTo(List<String> all) { all.add(s); } }
                // the object itself, not its field
                static class OkRegisters { private final List<String> l; OkRegisters(List<String> l) { this.l = new ArrayList<>(l); }
                    public void register(List<OkRegisters> all) { all.add(this); } }
                static class OkCreated { private final List<String> l; private OkCreated(List<String> l) { this.l = new ArrayList<>(l); }
                    static void create(Map<String, OkCreated> all) { all.put("k", new OkCreated(List.of("a"))); } }
                // the field, in another object: hands out the list
                record Box(List<String> in) { }
                static class DepBoxed { private final List<String> l; DepBoxed(List<String> l) { this.l = new ArrayList<>(l); }
                    public void addTo(List<Box> all) { all.add(new Box(l)); } }
                // hidden content
                static class HcAdd<T> { private final T t; HcAdd(T t) { this.t = t; }
                    public void addTo(List<T> all) { all.add(t); } }
            }
            """;

    // the name says what the type should be
    private static String expected(String name) {
        if (name.startsWith("Ok")) return "@Immutable(hc=true) @Independent"; // the classes can be extended
        if (name.startsWith("Hc")) return "@Immutable(hc=true) @Independent(hc=true)";
        return "@FinalFields @Dependent";
    }

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                .setModificationViaReachability(true).build()).analyze(ao);
        assertEquals("", X.subTypes().stream().filter(t -> !t.simpleName().equals("Box")).filter(t -> !expected(t.simpleName()).equals(verdict(t)))
                .map(t -> t.simpleName() + " " + verdict(t)).sorted().collect(Collectors.joining("\n")));
    }

    private static String verdict(TypeInfo t) {
        return t.analysis().getOrNull(PropertyImpl.IMMUTABLE_TYPE, ValueImpl.ImmutableImpl.class) + " "
               + t.analysis().getOrNull(PropertyImpl.INDEPENDENT_TYPE, ValueImpl.IndependentImpl.class);
    }
}
