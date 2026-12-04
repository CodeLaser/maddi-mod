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

package io.codelaser.maddi.modification.prepwork;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Set;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.element.Element;
import io.codelaser.maddi.cst.api.expression.ConstructorCall;
import io.codelaser.maddi.cst.api.expression.Lambda;
import io.codelaser.maddi.cst.api.info.InfoMap;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.statement.Statement;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;

/**
 * CodeLaser/maddi-mod#199: a caller that keeps a transform's source types after their rewire releases their prep
 * data, rather than holding it next to the copy the rewired types' prep computes.
 */
public class TestReleasePrep extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.function.Supplier;
            class X {
                private final Supplier<String> field = () -> { String s = "f"; return s; };
                int compute(int n) {
                    int acc = 0;
                    for (int i = 0; i < n; i++) acc += i;
                    Runnable r = new Runnable() {
                        @Override
                        public void run() { int k = 3; System.out.println(k); }
                    };
                    Supplier<Integer> sup = () -> { int j = 4; return j; };
                    r.run();
                    return acc + sup.get();
                }
            }
            """;

    @DisplayName("a transform's rewire carries no prep data; releasing the sources leaves them re-preppable")
    @Test
    public void transform() {
        TypeInfo x = javaInspector.parse(ABX, INPUT);
        new PrepAnalyzer(runtime).doPrimaryTypes(Set.of(x));
        assertTrue(x.analysis().haveAnalyzedValueFor(PrepAnalyzer.PREPPED));
        Counts before = count(x);
        assertTrue(before.body > 0 && before.anonymous > 0 && before.lambda > 0 && before.fieldLambda > 0,
                "prep must write VARIABLE_DATA everywhere the release has to reach: " + before);

        TypeInfo x2 = runtime.newInfoMap(Set.of(x)).rewireAll().iterator().next();
        assertNotSame(x, x2);
        assertFalse(x2.analysis().haveAnalyzedValueFor(PrepAnalyzer.PREPPED), "a transform carries no marker");
        assertEquals(new Counts(0, 0, 0, 0), count(x2), "...and no VARIABLE_DATA: the only copy is the source's");

        PrepAnalyzer.releasePrep(x);
        assertFalse(x.analysis().haveAnalyzedValueFor(PrepAnalyzer.PREPPED), "the marker leaves with the data");
        assertEquals(new Counts(0, 0, 0, 0), count(x));

        // the rewired type is prepped from scratch, as before
        new PrepAnalyzer(runtime).doPrimaryTypes(Set.of(x2));
        assertEquals(before, count(x2));

        // a released source is prepped again, not skipped as prepped-without-data
        new PrepAnalyzer(runtime).doPrimaryTypes(Set.of(x));
        assertTrue(x.analysis().haveAnalyzedValueFor(PrepAnalyzer.PREPPED));
        assertEquals(before, count(x));
    }

    @DisplayName("releasing the sources of a carrying rewire leaves the carried copies intact")
    @Test
    public void carried() {
        TypeInfo x = javaInspector.parse(ABX, INPUT);
        new PrepAnalyzer(runtime).doPrimaryTypes(Set.of(x));
        Counts before = count(x);

        InfoMap infoMap = runtime.newInfoMap(Set.of(x), Set.of(), true);
        TypeInfo x2 = infoMap.rewireAll().iterator().next();
        assertTrue(x2.analysis().haveAnalyzedValueFor(PrepAnalyzer.PREPPED), "a partial re-parse carries prep");
        assertEquals(before, count(x2));
        Statement first2 = x2.findUniqueMethod("compute", 1).methodBody().statements().getFirst();
        var vd2 = VariableDataImpl.of(first2);
        assertNotNull(vd2);

        PrepAnalyzer.releasePrep(x);
        assertEquals(new Counts(0, 0, 0, 0), count(x));
        assertTrue(x2.analysis().haveAnalyzedValueFor(PrepAnalyzer.PREPPED));
        assertEquals(before, count(x2), "the carried copies do not share containers with the source");
        assertSame(vd2, VariableDataImpl.of(first2));
    }

    // statements holding VARIABLE_DATA: in the bodies of the type's own methods, of the anonymous class, of the
    // lambda in a method body, and of the lambda in the field initializer
    private record Counts(int body, int anonymous, int lambda, int fieldLambda) {
    }

    private static Counts count(TypeInfo x) {
        int[] c = new int[4];
        x.constructorAndMethodStream().forEach(mi -> {
            if (mi.methodBody() != null) countIn(mi.methodBody(), 0, c);
        });
        x.fields().forEach(fi -> {
            if (fi.initializer() != null) countIn(fi.initializer(), 3, c);
        });
        return new Counts(c[0], c[1], c[2], c[3]);
    }

    private static void countIn(Element root, int slot, int[] c) {
        root.visit(e -> {
            if (e instanceof Statement st && VariableDataImpl.of(st) != null) c[slot]++;
            if (e instanceof ConstructorCall cc && cc.anonymousClass() != null) {
                cc.anonymousClass().constructorAndMethodStream().forEach(mi -> {
                    if (mi.methodBody() != null) countIn(mi.methodBody(), 1, c);
                });
                return false;
            }
            if (e instanceof Lambda lambda) {
                if (lambda.methodInfo().methodBody() != null) {
                    countIn(lambda.methodInfo().methodBody(), slot == 3 ? 3 : 2, c);
                }
                return false;
            }
            return true;
        });
    }
}
