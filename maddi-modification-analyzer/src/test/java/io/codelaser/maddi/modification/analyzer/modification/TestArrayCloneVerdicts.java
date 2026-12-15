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
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.IteratingAnalyzer;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl;

/**
 * 'a.clone()' on an array resolves to Object.clone(), which carries no hint (the hint compiler takes public methods
 * only, and a contract there would bind every clone() override). The link engine translates it as a shallow copy
 * (LinkMethodCall.arrayCloneReturnValue, #159); the verdicts follow from that: the receiver is not modified, the
 * result shares the elements, so it is @Independent(hc=true) of an array of hidden content and @Dependent on an array
 * of mutable elements -- in every case the verdicts of Arrays.copyOf.
 */
public class TestArrayCloneVerdicts extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.Arrays;
            public class X {
                private final Object[] objs;
                private final String[] names;
                private final StringBuilder[] sbs;
                X(Object[] objs, String[] names, StringBuilder[] sbs) {
                    this.objs = objs.clone(); this.names = names.clone(); this.sbs = sbs.clone();
                }
                Object[] objs() { return objs.clone(); }
                Object[] objsOf() { return Arrays.copyOf(objs, objs.length); }
                String[] names() { return names.clone(); }
                String[] namesOf() { return Arrays.copyOf(names, names.length); }
                StringBuilder[] sbs() { return sbs.clone(); }
                StringBuilder[] sbsOf() { return Arrays.copyOf(sbs, sbs.length); }
                static void modifyCopy(int[] a) { int[] c = a.clone(); c[0] = 1; }
                static void modifyElementOfCopy(StringBuilder[] a) { StringBuilder[] c = a.clone(); c[0].append("x"); }
            }
            """;

    @Test
    public void test() {
        run(new IteratingAnalyzerImpl.ConfigurationBuilder().build());
    }

    /*
     The production configuration: the reachability pass must see that 'c[0]' of a copy may be one of a's elements
     ('c[0] ∩ 0:a.§$s'), as the engine does; it read modifyElementOfCopy's parameter as unmodified, which the dynamic
     check (rust repository, part 2h) contradicted. ShadowModificationPass, gate NOSLOTOVERLAP.
     */
    @Test
    public void reachability() {
        run(new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(30).setModificationViaReachability(true)
                .setFinishPessimistically(true).build());
    }

    private void run(IteratingAnalyzer.Configuration configuration) {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, configuration).analyze(ao);

        for (String m : List.of("objs", "names", "sbs")) {
            MethodInfo clone = X.findUniqueMethod(m, 0);
            MethodInfo copyOf = X.findUniqueMethod(m + "Of", 0);
            assertEquals(ind(copyOf), ind(clone), m);
            assertEquals(copyOf.isNonModifying(), clone.isNonModifying(), m);
            assertEquals(copyOf.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                            MethodLinkedVariablesImpl.class).toString()
                            .replace(m + "Of", m),
                    clone.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                            MethodLinkedVariablesImpl.class).toString(), m);
            assertEquals(true, clone.isNonModifying(), m);
        }
        assertEquals("@Independent(hc=true)", ind(X.findUniqueMethod("objs", 0)));
        assertEquals("@Independent", ind(X.findUniqueMethod("names", 0)));
        assertEquals("@Dependent", ind(X.findUniqueMethod("sbs", 0)));

        MethodInfo constructor = X.findConstructor(3);
        assertEquals(true, constructor.parameters().get(0).isUnmodified());
        assertEquals(true, constructor.parameters().get(2).isUnmodified());
        X.fields().forEach(f -> assertEquals(true, f.isUnmodified(), f.name()));

        // the copy is another array: writing it leaves the parameter alone; its elements are shared
        assertEquals(true, X.findUniqueMethod("modifyCopy", 1).parameters().getFirst().isUnmodified());
        assertEquals(false, X.findUniqueMethod("modifyElementOfCopy", 1).parameters().getFirst().isUnmodified());
    }

    private static String ind(MethodInfo mi) {
        return mi.analysis().getOrDefault(PropertyImpl.INDEPENDENT_METHOD, ValueImpl.IndependentImpl.DEPENDENT).toString();
    }
}
