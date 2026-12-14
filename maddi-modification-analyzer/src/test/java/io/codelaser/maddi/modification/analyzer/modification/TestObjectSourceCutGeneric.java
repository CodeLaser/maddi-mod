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



import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

public class TestObjectSourceCutGeneric extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package a.b;
            public class X {
              interface Fn<F, T> { T apply(F f); }
              static final class Box { int n; int next() { return n++; } }
              static final class BoxFn implements Fn<Box, Integer> {
                public Integer apply(Box b) { return b.next(); }
              }
              static final class Eq {
                Fn<Object, Integer> fn;
                boolean same(Object a, Object b) { return fn.apply(a).equals(fn.apply(b)); }
              }
              static final class Cache {
                Eq eq;
                Object stored;
                void remove(Object key) { eq.same(key, stored); }
                void removeAll(Iterable<?> keys) { for (Object key : keys) remove(key); }
              }
            }
            """;

    /*
     Ruling (a) does not extend to generic substitution (Bart 2026-12-14). An Object reaches BoxFn.apply's Box
     parameter only through Fn.apply(F), the union over its implementations, and the compiler's bridge: no downcast
     is written. Guava's LocalCache.invalidateAll -> keyEquivalence.equivalent -> FunctionalEquivalence ->
     Function.apply -> Suppliers.SupplierFunctionImpl. So the Object local 'key' and the Object field 'stored' are
     modified like everything else on the chain. Gate OBJECTSOURCECUTANY cuts them (the Object-source cut of
     ShadowModificationPass without the written-downcast condition).
     */
    @Test
    public void test() {
        boolean cutAny = System.getenv("OBJECTSOURCECUTANY") != null;
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(true).build()).analyze(ao);
        TypeInfo eq = X.findSubType("Eq");
        TypeInfo cache = X.findSubType("Cache");
        assertFalse(X.findSubType("Fn").findUniqueMethod("apply", 1).parameters().getFirst().isUnmodified());
        assertFalse(eq.findUniqueMethod("same", 2).parameters().getFirst().isUnmodified());
        assertFalse(cache.findUniqueMethod("remove", 1).parameters().getFirst().isUnmodified());
        assertEquals(cutAny, cache.findUniqueMethod("removeAll", 1).parameters().getFirst().isUnmodified());
        assertEquals(cutAny, cache.getFieldByName("stored", true).isUnmodified());
    }
}
