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
import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * A library method without hints whose parameter is declared {@code Object}, and which writes that argument:
 * commons-beanutils' {@code BeanUtils.setProperty(bean, name, value)} calls the bean's setter.
 * <p>
 * KNOWN BUG, the tests are disabled until it is fixed (they fail in both modes, with and without
 * modification reachability): the analysis computes {@code bean} as unmodified, both when it is
 * declared {@code Object} ({@code untyped}) and when it is declared as a class with a setter ({@code typed}). The
 * default for a parameter of a method without hints is "modified", except for a parameter whose type is immutable;
 * {@code java.lang.Object} is annotated {@code @ImmutableContainer(hc = true)} in the JDK hints, so a parameter
 * declared {@code Object} counts as unmodified, and so does every argument passed to it.
 * <p>
 * Found in commons-configuration 1.4: {@code BeanHelper.initBean(bean, data)} sets the bean's properties through
 * {@code BeanUtils.setProperty}; it came out leaving {@code bean} unmodified.
 *
 * <p>Runs in two modes, with and without modification reachability. maddi's library analysis runs with it on
 * ({@code AnalysisEngineImpl}, unless {@code MODREACH=0}), so the hints are made in that mode. On maddi-mod devel
 * 2b5666086 the analysis computes, with modification reachability on: untyped and typed both unmodified, the bug; off:
 * the same.
 */
public class TestLibraryObjectParameterModified extends CommonTest {

    @Override
    protected List<io.codelaser.maddi.cst.api.element.SourceSet> extraClassPathParts() {
        return List.of(io.codelaser.maddi.inspection.resource.SourceSetImpl.sourceSetOf(
                org.apache.commons.beanutils.BeanUtils.class));
    }

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import org.apache.commons.beanutils.BeanUtils;
            public class X {
                public static class Bean { private int n; public void setN(int n) { this.n = n; } }
                static void untyped(Object bean) throws Exception { BeanUtils.setProperty(bean, "n", "1"); }
                static void typed(Bean bean) throws Exception { BeanUtils.setProperty(bean, "n", "1"); }
            }
            """;

    @Disabled("KNOWN BUG (#230), both modes: an argument written by a library method without hints (commons-beanutils' setProperty) is unmodified")
    @Test
    public void defaultMode() {
        run(false);
    }

    @Disabled("KNOWN BUG (#230), both modes: an argument written by a library method without hints (commons-beanutils' setProperty) is unmodified")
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
        for (String name : List.of("untyped", "typed")) {
            MethodInfo m = X.methods().stream().filter(mi -> mi.name().equals(name)).findFirst().orElseThrow();
            sb.append(name).append('=').append(m.parameters().stream().map(p -> p.isUnmodified() ? "U" : "M")
                    .collect(Collectors.joining())).append(' ');
        }
        // what the source does
        assertEquals("untyped=M typed=M ", sb.toString(),
                "per method, each parameter U unmodified or M modified. Expected: what the source code does. "
                + "Actual: what the analysis computes, modification reachability "
                + (modificationViaReachability ? "on" : "off"));
    }
}
