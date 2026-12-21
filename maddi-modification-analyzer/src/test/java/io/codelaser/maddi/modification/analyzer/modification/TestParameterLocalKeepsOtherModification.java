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
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/*
 PARAMLOCAL: a method that reassigns one parameter (an out parameter in the closed-core front end) and hands another
 parameter to a call that modifies it. Making the reassigned parameter a local must not change the verdict on the
 other one. Translating the body to the local copied
 every lambda and anonymous class, without their analysis (gate PARAMLOCALCOPIESLAMBDA): 'reassign',
 'reassignLater', 'viaOther', 'find' and 'anonymous' had 'args' unmodified.
 */
public class TestParameterLocalKeepsOtherModification extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.List;
            import java.util.function.Function;
            public class X {
                static class Result { Object o; }
                static class Behaviour {
                    Function<Object[], Boolean> guard;
                    boolean check(Object[] a) { return guard.apply(a); }
                }
                List<Behaviour> list;
                public boolean plain(Object key, Object[] args, Result handler) {
                    return list.stream().anyMatch(h -> h.check(args));
                }
                public boolean reassign(Object key, Object[] args, Result handler) {
                    handler = null;
                    return list.stream().anyMatch(h -> h.check(args));
                }
                public boolean reassignLater(Object key, Object[] args, Result handler) {
                    boolean b = list.stream().anyMatch(h -> h.check(args));
                    handler = new Result();
                    return b;
                }
                public boolean direct(Object key, Object[] args, Result handler) {
                    handler = null;
                    return list.get(0).check(args);
                }
                public boolean viaOther(Object key, Object[] args, Result handler) {
                    handler = null;
                    return reassign(key, args, handler);
                }
                // the shape of the closed-core case: the lambda creates an object from the modifying call
                static class Unmet {
                    public java.util.List<String> unmetDirect(Object[] args) { args[0] = null; return java.util.List.of(); }
                }
                static class Found {
                    final Unmet unmet; final java.util.List<String> list;
                    Found(Unmet unmet, java.util.List<String> list) { this.unmet = unmet; this.list = list; }
                }
                java.util.Map<String, java.util.List<Unmet>> behaviours = new java.util.HashMap<>();
                public Found find(Object key, Object[] args, Found handler) {
                    java.util.List<Unmet> possible = behaviours.get((String) key);
                    if (possible == null) { handler = null; return null; }
                    Found[] actual = possible.stream().map(h -> new Found(h, h.unmetDirect(args))).toArray(Found[]::new);
                    handler = actual.length == 0 ? null : actual[0];
                    return handler;
                }
                // an anonymous class instead of the lambda
                public boolean anonymous(Object key, Object[] args, Result handler) {
                    handler = null;
                    return list.stream().anyMatch(new java.util.function.Predicate<Behaviour>() {
                        public boolean test(Behaviour h) { return h.check(args); }
                    });
                }
            }
            """;

    @Test
    public void test() {
        run(false);
    }

    @Test
    public void reachability() {
        run(true);
    }

    private void run(boolean reach) {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(reach).build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String name : List.of("plain", "reassign", "reassignLater", "direct", "viaOther", "find", "anonymous")) {
            MethodInfo m = X.findUniqueMethod(name, 3);
            sb.append(name).append(": args unmodified=").append(m.parameters().get(1).isUnmodified()).append('\n');
        }
        assertEquals("""
                plain: args unmodified=false
                reassign: args unmodified=false
                reassignLater: args unmodified=false
                direct: args unmodified=false
                viaOther: args unmodified=false
                find: args unmodified=false
                anonymous: args unmodified=false
                """, sb.toString());
    }
}
