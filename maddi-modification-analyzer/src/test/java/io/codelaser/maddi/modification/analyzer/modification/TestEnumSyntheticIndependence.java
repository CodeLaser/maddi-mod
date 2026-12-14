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

import io.codelaser.maddi.cst.api.analysis.Property;
import io.codelaser.maddi.cst.api.element.Element;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * An enum's compiler-made values() and valueOf(String) have no body; their independence is their type's: values()
 * makes a new array of the constants each call, valueOf returns a constant, its name is a String. Before, nothing
 * decided them, in any configuration.
 */
public class TestEnumSyntheticIndependence extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package a.b;
            enum Color { RED, GREEN }
            """;

    private static String independent(Element info, Property property) {
        ValueImpl.IndependentImpl v = info.analysis().getOrNull(property, ValueImpl.IndependentImpl.class);
        return v == null ? "-" : v.toString();
    }

    @Test
    public void test() {
        TypeInfo color = javaInspector.parse("a.b.Color", INPUT);
        List<Info> ao = prepWork(color);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().build()).analyze(ao);
        MethodInfo values = color.findUniqueMethod("values", 0);
        MethodInfo valueOf = color.findUniqueMethod("valueOf", 1);
        assertEquals("@Independent", independent(values, PropertyImpl.INDEPENDENT_METHOD));
        assertEquals("@Independent", independent(valueOf, PropertyImpl.INDEPENDENT_METHOD));
        assertEquals("@Independent", independent(valueOf.parameters().getFirst(), PropertyImpl.INDEPENDENT_PARAMETER));
    }
}
