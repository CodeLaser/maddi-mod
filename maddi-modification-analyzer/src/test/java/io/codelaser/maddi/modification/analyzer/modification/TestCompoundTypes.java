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

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.IteratingAnalyzer;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.common.AnalysisHelper;

/**
 * maddi#258: a declared union {@code A | B} or intersection {@code A & B} is as weak as its weakest part, for
 * immutability, independence and container. A union's {@code typeInfo()} is its common supertype, here
 * {@code java.lang.Object}, which alone reads as pure hidden content; an intersection has no {@code typeInfo()} and
 * alone reads as an unbound type parameter. Neither can be written as a declared type in Java source, so the types are
 * built with the factory, over analyzed source types.
 */
public class TestCompoundTypes extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            public class X {
                static final class Order {
                    private int n;
                    void inc() { n++; }
                    int n() { return n; }
                }
                record Point(int x, int y) { }
                static final class Holder {
                    private final Order order = new Order();
                    Order order() { return order; }
                }
            }
            """;

    @DisplayName("a union or intersection is as weak as its weakest part")
    @Test
    public void test() throws IOException {
        AnalyzerBundle bundle = buildAnalyzerBundle();
        Runtime runtime = bundle.javaInspector().runtime();
        TypeInfo x = bundle.javaInspector().parse("a.b.X", INPUT);
        List<Info> analysisOrder = bundle.prepAnalyzer().doPrimaryType(x);
        IteratingAnalyzer analyzer = new IteratingAnalyzerImpl(bundle.javaInspector(),
                new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10).build());
        analyzer.analyze(analysisOrder);

        AnalysisHelper helper = new AnalysisHelper();
        ParameterizedType order = x.findSubType("Order").asParameterizedType();
        ParameterizedType point = x.findSubType("Point").asParameterizedType();
        ParameterizedType string = runtime.stringParameterizedType();

        assertSame(ValueImpl.ImmutableImpl.MUTABLE, helper.typeImmutable(order));
        assertSame(ValueImpl.ImmutableImpl.IMMUTABLE, helper.typeImmutable(point));
        assertSame(ValueImpl.ImmutableImpl.IMMUTABLE_HC, helper.typeImmutable(runtime.objectParameterizedType()));

        ParameterizedType stringOrOrder = runtime.newUnionType(List.of(string, order));
        assertTrue(stringOrOrder.isUnionType());
        assertTrue(stringOrOrder.isJavaLangObject(), "the common supertype");
        assertFalse(AnalysisHelper.isPlainObject(stringOrOrder));
        assertTrue(AnalysisHelper.isPlainObject(runtime.objectParameterizedType()));
        assertSame(ValueImpl.ImmutableImpl.MUTABLE, helper.typeImmutable(stringOrOrder));
        // Order exposes only an int: independent as a type
        assertEquals(helper.typeIndependent(string).min(helper.typeIndependent(order)),
                helper.typeIndependent(stringOrOrder));
        assertSame(ValueImpl.IndependentImpl.DEPENDENT, helper.typeIndependentFromImmutableOrNull(stringOrOrder));
        // container only when every alternative is one
        assertEquals(helper.typeContainer(order).isTrue() && helper.typeContainer(string).isTrue(),
                helper.typeContainer(stringOrOrder).isTrue());

        ParameterizedType stringOrPoint = runtime.newUnionType(List.of(string, point));
        assertEquals(helper.typeImmutable(string).min(helper.typeImmutable(point)), helper.typeImmutable(stringOrPoint));
        assertTrue(helper.typeImmutable(stringOrPoint).isImmutable());
        assertEquals(helper.typeIndependent(string).min(helper.typeIndependent(point)),
                helper.typeIndependent(stringOrPoint));

        ParameterizedType runnableAndOrder = runtime.newIntersectionType(null,
                List.of(runtime.getFullyQualified(Runnable.class, true).asParameterizedType(), order));
        assertTrue(runnableAndOrder.isIntersectionType());
        assertNull(runnableAndOrder.bestTypeInfo());
        assertSame(ValueImpl.ImmutableImpl.MUTABLE, helper.typeImmutable(runnableAndOrder));
        assertEquals(helper.typeIndependent(runtime.getFullyQualified(Runnable.class, true).asParameterizedType())
                .min(helper.typeIndependent(order)), helper.typeIndependent(runnableAndOrder));
        assertSame(ValueImpl.ImmutableImpl.MUTABLE, helper.typeImmutable(x, runnableAndOrder));
        assertEquals(helper.typeContainer(order).isTrue()
                     && helper.typeContainer(runtime.getFullyQualified(Runnable.class, true).asParameterizedType()).isTrue(),
                helper.typeContainer(runnableAndOrder).isTrue());

        // arrays are decided by their cells, as before
        assertSame(ValueImpl.ImmutableImpl.FINAL_FIELDS, helper.typeImmutable(stringOrOrder.copyWithArrays(1)));
    }
}
