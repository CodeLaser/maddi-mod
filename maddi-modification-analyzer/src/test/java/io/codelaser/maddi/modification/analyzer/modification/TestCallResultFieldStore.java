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

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * A store into a field reached through a call. Found by running the test inputs under the dynamic check: maddi claimed
 * 't' unmodified by 't.s().r().i = 3' (record accessors), and 'node' independent of 'requireNonNull(tail).next = node'
 * and 'getLazy().after = value'. Each form here has its spelled-out twin (field access, a local), which was right.
 * Both arms: gates NOEVALASSIGNSCOPE (the accessors) and NOCALLRESULTEVAL (the call results).
 */
public class TestCallResultFieldStore extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.Objects;
            class X {
                static class R { int i; }
                record S(R r, int k) {}
                record T(S s, int l) {}
                static class Node { Node next; }
                static class Props { Node after; }
                private Props direct = new Props();
                private Node tail = new Node();
                void method1(T t) { t.s.r.i = 3; }
                void method2(T t) { t.s().r().i = 3; }
                void method3(S s) { s.r().i = 3; }
                void method4(T t) { R r = t.s().r(); r.i = 3; }
                Props getDirect() { return direct; }
                private Props lazy;
                Props getLazy() { if (lazy == null) lazy = new Props(); return lazy; }
                void setNoCopyLazy(Node value) { getLazy().after = value; }
                void setNoCopyLazyLocal(Node value) { Props p = getLazy(); p.after = value; }
                void setNoCopy(Node value) { getDirect().after = value; }
                void setFieldNoCopy(Node value) { Props p = direct; p.after = value; }
                void append(Node node) { Objects.requireNonNull(tail).next = node; }
                void appendLocal(Node node) { Node t = Objects.requireNonNull(tail); t.next = node; }
            }
            """;

    @Test
    public void test() {
        boolean evalScope = System.getenv("NOEVALASSIGNSCOPE") == null;
        boolean callResult = System.getenv("NOCALLRESULTEVAL") == null;
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().build()).analyze(ao);

        assertEquals(false, parameter(X, "method1").isUnmodified());
        assertEquals(!evalScope, parameter(X, "method2").isUnmodified());
        assertEquals(!evalScope, parameter(X, "method3").isUnmodified());
        assertEquals(false, parameter(X, "method4").isUnmodified());

        for (String m : List.of("setNoCopy", "setFieldNoCopy", "appendLocal", "setNoCopyLazyLocal")) {
            assertEquals("@Dependent", independence(parameter(X, m)), m);
        }
        assertEquals(callResult ? "@Dependent" : "@Independent", independence(parameter(X, "append")));
        assertEquals(callResult ? "@Dependent" : "@Independent", independence(parameter(X, "setNoCopyLazy")), "setNoCopyLazy");
    }

    /*
     Production's configuration: 30 passes, modification via reachability, which tracks object creations. 'getLazy()'
     is then assigned from 'this.lazy' and from the 'new Props()' it stores there; the call still stands for the
     field (gate NOCALLRESULTCREATION: it did not, and the parameters stored through the lazy getter came out
     independent, found by the run-time check of the tier inputs).
     OPEN: the local form, 'Props p = getLazy(); p.after = value'. There 'p ← oc:.., p ← this.lazy' makes p a
     recipient of alternatives (linkgraph Graph), which keeps it out of this.lazy's group, so the store stays on p and
     value reads independent. Without object-creation tracking the summary has one source and the store reaches
     this.lazy.after. Pinned as it is.
     */
    @Test
    public void withReachability() {
        boolean callResult = System.getenv("NOCALLRESULTEVAL") == null;
        boolean creation = callResult && System.getenv("NOCALLRESULTCREATION") == null;
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(30)
                .setModificationViaReachability(true).setFinishPessimistically(true).build()).analyze(ao);
        for (String m : List.of("setNoCopy", "setFieldNoCopy", "appendLocal")) {
            assertEquals("@Dependent", independence(parameter(X, m)), m);
        }
        assertEquals(creation ? "@Dependent" : "@Independent", independence(parameter(X, "setNoCopyLazy")), "setNoCopyLazy");
        assertEquals("@Independent", independence(parameter(X, "setNoCopyLazyLocal")), "setNoCopyLazyLocal (OPEN)");
    }

    private static ParameterInfo parameter(TypeInfo X, String method) {
        return X.findUniqueMethod(method, 1).parameters().getFirst();
    }

    private static String independence(ParameterInfo pi) {
        return pi.analysis().getOrDefault(PropertyImpl.INDEPENDENT_PARAMETER, ValueImpl.IndependentImpl.DEPENDENT).toString();
    }
}
