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
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * CodeLaser/maddi-mod#351: an object is stored in a field, and modified afterwards through a local: the field is modified.
 * Opt-in STOREDINFIELD, half in the link engine, half in the reachability pass.
 */
public class TestModifiedAfterStoring extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            class X {
                // guava's MoreObjects.ToStringHelper: a called method stores the new object
                static class Mod1 { Object value; Mod1 next; }
                static class A { final Mod1 head = new Mod1(); Mod1 tail = head;
                    private Mod1 add() { Mod1 n = new Mod1(); tail = tail.next = n; return n; }
                    void put(Object o) { Mod1 n = add(); n.value = o; } }
                static class Mod2 { Object value; Mod2 next; }
                static class B { final Mod2 head = new Mod2(); Mod2 tail = head;
                    void put(Object o) { Mod2 n = new Mod2(); tail = tail.next = n; n.value = o; } }
                static class Mod3 { Object value; Mod3 next; }
                static class C { final Mod3 head = new Mod3(); Mod3 tail = head;
                    void put(Object o) { Mod3 n = new Mod3(); tail.next = n; tail = n; n.value = o; } }
                static class Mod4 { Object value; Mod4 next; }
                static class D { final Mod4 head = new Mod4();
                    private Mod4 add() { Mod4 n = new Mod4(); head.next = n; return n; }
                    void put(Object o) { Mod4 n = add(); n.value = o; } }
                // written before it is stored
                static class Ok1 { Object value; Ok1 next; }
                static class E { final Ok1 head = new Ok1(); Ok1 tail = head;
                    void put(Object o) { Ok1 n = new Ok1(); n.value = o; tail.next = n; tail = n; } }
                // the object is only read after the call
                static class Ok2 { Object value; Ok2 next; }
                static class F { final Ok2 head = new Ok2();
                    private Ok2 add() { Ok2 n = new Ok2(); head.next = n; return n; }
                    Object get() { Ok2 n = add(); return n.value; } }
                // another object than the stored one
                static class Ok3 { Object value; Ok3 next; }
                static class G { final Ok3 head = new Ok3();
                    private Ok3 add() { head.next = new Ok3(); return new Ok3(); }
                    void put(Object o) { Ok3 n = add(); n.value = o; } }
                // stored in an object that the method itself makes and returns: guava's RegularImmutableMultiset.entries
                static class Ok4 { Object value; Ok4 next; }
                static class H {
                    private static Ok4 link(Ok4 to) { Ok4 n = new Ok4(); to.next = n; return n; }
                    Ok4 make(Object o) { Ok4 r = new Ok4(); Ok4 n = link(r); n.value = o; return r; } }
                // ... and in a parameter's
                static class Mod5 { Object value; Mod5 next; }
                static class K {
                    private static Mod5 link(Mod5 to) { Mod5 n = new Mod5(); to.next = n; return n; }
                    void put(Mod5 to, Object o) { Mod5 n = link(to); n.value = o; } }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                .setModificationViaReachability(true).build()).analyze(ao);
        String modified = X.subTypes().stream().filter(t -> t.simpleName().matches("(Mod|Ok)[0-9]"))
                .filter(t -> !t.getFieldByName("next", true).isUnmodified())
                .map(TypeInfo::simpleName).sorted().collect(Collectors.joining(", "));
        assertEquals(Gate.isSet("STOREDINFIELD") ? "Mod1, Mod2, Mod3, Mod4, Mod5" : "Mod2", modified);
    }
}
