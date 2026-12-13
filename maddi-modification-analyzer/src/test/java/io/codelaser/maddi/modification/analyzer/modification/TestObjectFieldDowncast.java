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

/**
 * A modification counts for a variable only as far as its declared type sees it (Bart, 2026-12-13): an object held
 * in a field declared {@code Object} and modified after a downcast ({@code o instanceof Deleg d; d.run()}) leaves the
 * field, its owner and every value stored into it unmodified. The shape of guava's AbstractFutureState.valueField,
 * whose modification reached every value set into a future, and from there Function.apply's input and Cache.put's
 * key. The reachability pass stopped stepping onto the Object variable (ShadowModificationPass.downcastCut, gate
 * NODOWNCASTCUT); default mode had it right already. Controls: a parameter declared Object that is downcast and
 * modified stays modified for its callers (the open point; DOWNCASTCUTPARAMS=1 cuts it), and a List field reached
 * through an Object local is still modified.
 */
public class TestObjectFieldDowncast extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            public class X {
                static final class Deleg implements Runnable {
                    int runs;
                    public void run() { runs++; }
                }
                static class Fut<V> {
                    volatile Object valueField;
                    static boolean cas(Fut<?> future, Object expect, Object update) {
                        synchronized (future) {
                            if (future.valueField == expect) { future.valueField = update; return true; }
                            return false;
                        }
                    }
                    boolean set(V value) { Object v = value == null ? "N" : value; return cas(this, null, v); }
                    boolean setDeleg() { Deleg d = new Deleg(); return cas(this, null, d); }
                    void fire() { Object o = valueField; if (o instanceof Deleg d) d.run(); }
                }
                static class Ref<V> {
                    final Fut<V> fut = new Fut<>();
                    boolean set(V newValue) { return fut.set(newValue); }
                }
                static class P {
                    @SuppressWarnings("unchecked")
                    static void addTo(Object o) { ((List<Integer>) o).add(1); }
                }
                static class H {
                    final List<Integer> list = new ArrayList<>();
                    @SuppressWarnings("unchecked")
                    void viaObject() { Object o = list; ((List<Integer>) o).add(1); }
                }
            }
            """;

    private static final String EXPECTED = "valueField=U cas.update=U Fut.set=U Ref.set=U fire=nonMod addTo=M list=M ";

    @Test
    public void defaultMode() {
        assertEquals(EXPECTED, run(false));
    }

    @Test
    public void modificationReachability() {
        assertEquals(EXPECTED, run(true));
    }

    private String run(boolean modificationViaReachability) {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(modificationViaReachability).build()).analyze(ao);
        TypeInfo fut = X.findSubType("Fut");
        MethodInfo cas = fut.findUniqueMethod("cas", 3);
        MethodInfo futSet = fut.findUniqueMethod("set", 1);
        MethodInfo fire = fut.findUniqueMethod("fire", 0);
        MethodInfo refSet = X.findSubType("Ref").findUniqueMethod("set", 1);
        MethodInfo addTo = X.findSubType("P").findUniqueMethod("addTo", 1);
        return "valueField=" + u(fut.getFieldByName("valueField", true).isUnmodified())
               + " cas.update=" + u(cas.parameters().get(2).isUnmodified())
               + " Fut.set=" + u(futSet.parameters().getFirst().isUnmodified())
               + " Ref.set=" + u(refSet.parameters().getFirst().isUnmodified())
               + " fire=" + (fire.isNonModifying() ? "nonMod" : "mod")
               + " addTo=" + u(addTo.parameters().getFirst().isUnmodified())
               + " list=" + u(X.findSubType("H").getFieldByName("list", true).isUnmodified()) + " ";
    }

    private static String u(boolean unmodified) {
        return unmodified ? "U" : "M";
    }
}
