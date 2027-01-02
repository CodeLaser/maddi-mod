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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.link.impl.AbandonedMethod;
import io.codelaser.maddi.modification.link.impl.LinkComputerImpl;

/**
 * CodeLaser/maddi-mod#354: the fields that an abandoned method reads are taken as modified, as its parameters are. Opt-out
 * NOABANDONEDFIELDS. A field's name says what it is: mod.. is modified by the go methods, read.. is only read, ok.. cannot be
 * modified or is not read.
 */
public class TestAbandonedMethodFields extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            class X {
                static class Container { final List<String> children = new ArrayList<>(); void removeFirst() { children.remove(0); }
                    int removeAndCount() { children.remove(0); return children.size(); } boolean same(Container o) { o.removeFirst(); return true; } }
                static class P {
                    Container modDirect; Container modLocal; Container modPassedOn; Container modInLambda;
                    private Container modGetter; Container getModGetter() { return modGetter; }
                    List<Container> modLoop;
                    Container modAskedValue; Container modArgument; Container modGetterValue; Container getModGetterValue() { return modGetterValue; }
                    Container okCompared; Container okValue; Container readOnly; Container okAssigned; Container okNotMentioned; String okString;
                }
                static class G<T> { T okT; }
                static class Own { final List<String> modOwn = new ArrayList<>(); void goOwn() { List<String> l = modOwn; l.add("x"); } }
                static final List<String> modStatic = new ArrayList<>();
                static void help(Container c) { c.removeFirst(); }
                static void go1(P p) { p.modDirect.removeFirst(); }
                static void go2(P p) { Container c = p.modLocal; c.removeFirst(); }
                static void go3(P p) { Container c = p.modPassedOn; help(c); }
                static void go4(P p) { Runnable r = () -> { Container c = p.modInLambda; c.removeFirst(); }; r.run(); }
                static void go5(P p) { Container c = p.getModGetter(); c.removeFirst(); }
                static void go6(P p) { for (Container c : p.modLoop) c.removeFirst(); }
                static void go7() { List<String> l = modStatic; l.add("x"); }
                static int go8(P p) { Container c = p.readOnly; return c.children.size() + p.okString.length(); }
                // a call that returns a number can modify its object, or its argument
                static int go11(P p) { return p.modAskedValue.removeAndCount(); }
                static boolean go12(P p, Container o) { return o.same(p.modArgument); }
                static int go13(P p) { return p.getModGetterValue().removeAndCount(); }
                static boolean go14(P p, Container o) { return p.okCompared == o; }
                static int go15(P p) { return p.okValue.children.size(); }
                static void go9(P p) { p.okAssigned = new Container(); }
                static <T> T go10(G<T> g) { T t = g.okT; return t; }
                static void unrelated(P p) { System.out.println(p.okNotMentioned); }
                static Container stores(P p, Container in) { p.modLocal = in; return null; }
            }
            """;

    private final boolean before = AbandonedMethod.abandonedFields;

    @AfterEach
    public void reset() {
        AbandonedMethod.abandonedFields = before;
        LinkComputerImpl.DEGRADE_FOR_TESTING = null;
    }

    private static final String ALL = "modArgument, modAskedValue, modDirect, modGetter, modGetterValue, modInLambda, modLocal, modLoop, "
                                      + "modOwn, modPassedOn, modStatic";

    @DisplayName("analyzed: what is modified")
    @Test
    public void analyzed() {
        assertEquals(ALL + "; in", modified(false, false));
    }

    @DisplayName("abandoned: also what is only read, and never less than when analyzed")
    @Test
    public void abandoned() {
        assertEquals(ALL + ", readOnly; in", modified(true, true));
    }

    @DisplayName("abandoned, without it: modifications are lost, also those of the parameter that is stored in the field")
    @Test
    public void without() {
        assertEquals("modArgument, modAskedValue, modDirect, modGetter, modGetterValue, modInLambda; ", modified(true, false));
    }

    private String modified(boolean abandon, boolean gate) {
        AbandonedMethod.abandonedFields = gate;
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        if (abandon) LinkComputerImpl.DEGRADE_FOR_TESTING = mi -> mi.name().startsWith("go");
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                .setModificationViaReachability(true).build()).analyze(ao);
        String fields = X.recursiveSubTypeStream().flatMap(t -> t.fields().stream())
                .filter(f -> f.name().matches("(mod|read|ok)[A-Z].*") && !f.isUnmodified())
                .map(f -> f.name()).sorted().collect(Collectors.joining(", "));
        boolean in = !X.findUniqueMethod("stores", 2).parameters().get(1).isUnmodified();
        return fields + "; " + (in ? "in" : "");
    }
}
