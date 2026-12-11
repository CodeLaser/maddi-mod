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
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * A decorator implements an abstract method by calling it on the object it wraps: {@code int get() { return
 * base.get(); }}. The abstract method's verdict is the union over its implementations, the decorator among them, and
 * the decorator's verdict is the union's. The union started pessimistic (modifying), the decorator followed, and the
 * union confirmed itself: every decorator, the abstract method, and all its callers came out modifying.
 * <p>
 * The abstract fold now leaves out an implementation all of whose modification comes from calls into the union
 * (LinkComputerImpl.MODIFICATION_CAUSES, AbstractMethodAnalyzerImpl.modifiesOnlyThroughUnion; gate NOUNIONCAUSES).
 * The controls: a decorator that also modifies itself ({@code D3}, {@code n++}) stays modifying, and so does a
 * decorator over a modifying implementation ({@code D4}), and with them the union and its callers.
 * <p>
 * Found through TestAbstractMethodLoopThroughCopy (Tom Tourwé, from joda-time 2.15.0): there,
 * {@code AssembledChronology.getZone()} is such a decorator. That test's own loop, through a mutable copy, is not
 * solved by this.
 */
public class TestDecoratorModification extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            public class X {
                static abstract class Zone { abstract int offset(long t); }
                static abstract class C { abstract Zone get(); }
                static final class P extends C { private final Zone z; P(Zone z) { this.z = z; } Zone get() { return z; } }
                static final class D extends C { private final C base; D(C base) { this.base = base; } Zone get() { return base.get(); } }
                static final class U { private final C c; U(C c) { this.c = c; } Zone use() { return c.get(); } }
                static abstract class C2 { abstract int get(); }
                static final class P2 extends C2 { int get() { return 1; } }
                static final class D2 extends C2 { private final C2 base; D2(C2 base) { this.base = base; } int get() { return base.get(); } }
                static abstract class C3 { abstract int get(); }
                static final class P3 extends C3 { int get() { return 1; } }
                static final class D3 extends C3 {
                    private final C3 base; private int n;
                    D3(C3 base) { this.base = base; }
                    int get() { n++; return base.get(); }
                }
                static final class U3 { private final C3 c; U3(C3 c) { this.c = c; } int use() { return c.get(); } }
                static abstract class C4 { abstract int get(); }
                static final class P4 extends C4 { private int n; int get() { return ++n; } }
                static final class D4 extends C4 { private final C4 base; D4(C4 base) { this.base = base; } int get() { return base.get(); } }
                static final class U4 { private final C4 c; U4(C4 c) { this.c = c; } int use() { return c.get(); } }
                static abstract class C5 { abstract void fill(java.util.List<String> l); }
                static final class P5 extends C5 { void fill(java.util.List<String> l) { l.add("x"); } }
                static final class D5 extends C5 {
                    private final C5 base; private final java.util.List<String> mine = new java.util.ArrayList<>();
                    D5(C5 base) { this.base = base; }
                    void fill(java.util.List<String> l) { base.fill(mine); }
                }
            }
            """;

    @Test
    public void defaultMode() {
        run(false);
    }

    @Test
    public void modificationReachability() {
        run(true);
    }

    private void run(boolean modificationViaReachability) {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(modificationViaReachability).build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String t : List.of("C", "P", "D", "U", "C2", "P2", "D2", "C3", "P3", "D3", "U3", "C4", "P4", "D4", "U4", "C5", "P5", "D5")) {
            X.findSubType(t).methodStream().forEach(mi ->
                    sb.append(t).append('.').append(mi.name()).append('=').append(mi.isNonModifying() ? "NM" : "M")
                            .append(' '));
        }
        assertEquals("C.get=NM P.get=NM D.get=NM U.use=NM C2.get=NM P2.get=NM D2.get=NM "
                     + "C3.get=M P3.get=NM D3.get=M U3.use=M C4.get=M P4.get=M D4.get=M U4.use=M "
                     + "C5.fill=M P5.fill=NM D5.fill=M ", sb.toString(),
                "per method, NonModifying or Modifying, modReach=" + modificationViaReachability);
    }
}
