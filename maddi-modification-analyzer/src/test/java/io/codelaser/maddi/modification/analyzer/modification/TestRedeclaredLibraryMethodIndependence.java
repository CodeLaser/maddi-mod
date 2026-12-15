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

import java.util.HashSet;
import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.analysis.Property;
import io.codelaser.maddi.cst.api.element.Element;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * An interface re-declares Iterable.iterator(); one implementation hands out its own cursor. The re-declaration's
 * independence is the fold over its implementations, @Dependent, and with it the interface's. The JDK's value for
 * Iterable.iterator() is no contract on it: written by the link computer's shallow analysis of the bodiless method,
 * it used to win over the fold in one configuration and lose in another, and on Guava (SortedIterable) its order
 * against the fold changed between runs.
 */
public class TestRedeclaredLibraryMethodIndependence extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package PKG;
            import java.util.*;
            interface Ordered<T> extends Iterable<T> {
                Comparator<? super T> comparator();
                @Override Iterator<T> iterator();
            }
            class Cursor<T> implements Ordered<T> {
                private final ListIterator<T> cursor;
                private final Comparator<? super T> c;
                Cursor(List<T> list, Comparator<? super T> c) { this.cursor = list.listIterator(); this.c = c; }
                public Comparator<? super T> comparator() { return c; }
                public Iterator<T> iterator() { return cursor; }
                void back() { cursor.previous(); }
            }
            """;

    private static String independent(Element element, Property property) {
        ValueImpl.IndependentImpl v = element.analysis().getOrNull(property, ValueImpl.IndependentImpl.class);
        return v == null ? "-" : v.toString();
    }

    private void check(String pkg, IteratingAnalyzerImpl.ConfigurationBuilder builder) {
        TypeInfo ordered = javaInspector.parse(pkg + ".Ordered", INPUT.replace("PKG", pkg));
        List<Info> ao = prepAnalyzer.doPrimaryTypes(new HashSet<>(ordered.compilationUnit().types()));
        new IteratingAnalyzerImpl(javaInspector, builder.build()).analyze(ao);
        TypeInfo cursor = ordered.compilationUnit().types().stream()
                .filter(t -> t.simpleName().equals("Cursor")).findFirst().orElseThrow();
        assertEquals("@Dependent", independent(cursor.findUniqueMethod("iterator", 0), PropertyImpl.INDEPENDENT_METHOD));
        assertEquals("@Dependent", independent(ordered.findUniqueMethod("iterator", 0), PropertyImpl.INDEPENDENT_METHOD));
        assertEquals("@Dependent", independent(ordered, PropertyImpl.INDEPENDENT_TYPE));
    }

    @Test
    public void onePass() {
        check("a.one", new IteratingAnalyzerImpl.ConfigurationBuilder());
    }

    @Test
    public void production() {
        check("a.prod", new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(30)
                .setModificationViaReachability(true)
                .setFinishPessimistically(true));
    }
}
