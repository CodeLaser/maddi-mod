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

package io.codelaser.maddi.modification.analyzer.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.link.impl.LinkNatureImpl;
import io.codelaser.maddi.modification.prepwork.variable.impl.LinksImpl;
import io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.variable.Link;

/**
 * CodeLaser/maddi-mod#315: '0:p ≥ this.list.§es', the elements of a field are in the parameter's graph, is judged by the
 * type of the elements, as the detailed '0:p.list.§es ~ this.list.§es' is. By default the detailed link is there as well;
 * in a summary at object level (#285) only the first is left. So the link is made here from the detailed one.
 */
public class TestObjectGraphContainsElements extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            class X {
                static class M { int i; void inc() { i++; } }
                static class P {
                    final List<M> ms = new ArrayList<>();
                    final List<String> strings = new ArrayList<>();
                }
                private final List<M> ms = new ArrayList<>();
                private final List<String> strings = new ArrayList<>();
                void mutable(P p) { ms.addAll(p.ms); }
                void immutable(P p) { strings.addAll(p.strings); }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(true).build()).analyze(ao);
        assertEquals("detailed: a.b.X.M, object level: a.b.X.M, @Dependent", judge(X, "mutable"));
        assertEquals("detailed: String, object level: String, @Independent", judge(X, "immutable"));
    }

    private static String judge(TypeInfo X, String name) {
        MethodInfo method = X.findUniqueMethod(name, 1);
        var p = method.parameters().getFirst();
        Link detailed = method.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                        MethodLinkedVariablesImpl.class).ofParameters().getFirst().stream()
                .filter(l -> l.linkNature().equals(LinkNatureImpl.SHARES_ELEMENTS) && Util.virtual(l.to()))
                .findFirst().orElseThrow();
        Link objectLevel = new LinksImpl.LinkImpl(p, LinkNatureImpl.OBJECT_GRAPH_CONTAINS, detailed.to());
        return "detailed: " + print(LinkToField.reachedFieldType(detailed, method))
               + ", object level: " + print(LinkToField.reachedFieldType(objectLevel, method))
               + ", " + p.analysis().getOrDefault(PropertyImpl.INDEPENDENT_PARAMETER,
                ValueImpl.IndependentImpl.DEPENDENT);
    }

    private static String print(ParameterizedType type) {
        return type == null ? "not judged" : type.detailedString().replace("java.lang.", "");
    }
}
