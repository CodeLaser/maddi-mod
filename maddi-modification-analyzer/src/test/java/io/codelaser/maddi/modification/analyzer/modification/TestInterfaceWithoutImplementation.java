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
 * An interface method without an implementation is decided as soon as it is seen: independent, its parameters
 * unmodified and independent. Production's configuration (more passes, the reachability pass, which clears the
 * independence family and re-derives it) must end there too; it left them undecided while the method analyzer wrote
 * them in the first pass only.
 */
public class TestInterfaceWithoutImplementation extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package a.b;
            public interface X {
                String get(int index);
                void set(int i, String s);
            }
            """;

    private static String independent(Element info, Property property) {
        ValueImpl.IndependentImpl v = info.analysis().getOrNull(property, ValueImpl.IndependentImpl.class);
        return v == null ? "-" : v.toString();
    }

    private void check(IteratingAnalyzerImpl.ConfigurationBuilder builder) {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, builder.build()).analyze(ao);
        MethodInfo get = X.findUniqueMethod("get", 1);
        MethodInfo set = X.findUniqueMethod("set", 2);
        assertEquals("@Independent", independent(get, PropertyImpl.INDEPENDENT_METHOD));
        assertEquals("@Independent", independent(get.parameters().getFirst(), PropertyImpl.INDEPENDENT_PARAMETER));
        assertEquals("@Independent", independent(set.parameters().get(0), PropertyImpl.INDEPENDENT_PARAMETER));
        assertEquals("@Independent", independent(set.parameters().get(1), PropertyImpl.INDEPENDENT_PARAMETER));
        assertEquals("@Independent", independent(X, PropertyImpl.INDEPENDENT_TYPE));
    }

    @Test
    public void onePass() {
        check(new IteratingAnalyzerImpl.ConfigurationBuilder());
    }

    @Test
    public void production() {
        check(new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(30)
                .setModificationViaReachability(true)
                .setFinishPessimistically(true));
    }
}
