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

package io.codelaser.maddi.modification.prepwork.io;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.prepwork.CommonTest;

/**
 * {@code @Independent(hc = true, except = "remove")} is printed with its exceptions (CodeLaser/maddi#280). Without
 * them, hints composed from the verdicts say that {@code iterator().remove()} does not reach the collection.
 */
public class TestDecorateIndependentExcept extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.Iterator;
            import java.util.ListIterator;
            interface X {
                Iterator<String> iterator();
                ListIterator<String> listIterator();
                Iterator<String> plain();
            }
            """;

    @DisplayName("the methods of the result that stay dependent are printed")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        assertEquals("@Independent(hc=true,except=\"remove\")", independent(X, "iterator", "remove"));
        assertEquals("@Independent(hc=true,except={\"remove\",\"set\",\"add\"})",
                independent(X, "listIterator", "remove", "set", "add"));
        assertEquals("@Independent(hc=true)", independent(X, "plain"));
    }

    private String independent(TypeInfo type, String name, String... except) {
        MethodInfo method = type.findUniqueMethod(name, 0);
        List<MethodInfo> methods = ValueImpl.IndependentImpl.makeDependentExceptions(except, method);
        assertEquals(except.length, methods.size());
        method.analysis().set(PropertyImpl.INDEPENDENT_METHOD, new ValueImpl.IndependentImpl(1, Map.of(), methods));
        return new DecoratorImpl(runtime, javaInspector.mainSources()).annotations(method).stream()
                .filter(a -> "Independent".equals(a.typeInfo().simpleName()))
                .findFirst().orElseThrow().toString().replace(" ", "");
    }
}
