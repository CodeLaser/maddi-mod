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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.analysis.PropertyValueMap;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * CodeLaser/maddi-mod#352: a library constructor makes a copy that shares objects with its argument, and the copy is in a
 * variable: what modifies the copy modifies the argument. Manifest(Manifest) has no hint, because of this; here it gets the one
 * it should have, {@code @Independent(absent = true) @NotModified}.
 */
public class TestSharingCopy extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            import java.util.jar.*;
            class X {
                static void modDirect(Manifest m) { new Manifest(m).getAttributes("a").putValue("k", "v"); }
                static void modVariable(Manifest m) { Manifest c = new Manifest(m); c.getAttributes("a").putValue("k", "v"); }
                static void modVariables(Manifest m) { Manifest c = new Manifest(m); var at = c.getAttributes("a"); at.putValue("k", "v"); }
                static void modAssigned(Manifest m, boolean b) {
                    Manifest c;
                    if (b) c = new Manifest(m); else c = new Manifest();
                    c.getAttributes("a").clear();
                }
                static void modAlias(Manifest m) { Manifest c = new Manifest(m); Manifest d = c; d.getAttributes("a").clear(); }
                static void modPassed(Manifest m) { Manifest c = new Manifest(m); modWipe(c); }
                static void modWipe(Manifest m) { m.getAttributes("a").clear(); }
                static int okReads(Manifest m) { Manifest c = new Manifest(m); return c.getAttributes("a").size(); }
                // the copy's own map; too cautious, the hint does not say what is shared. The same without the variable
                static void modCopyItself(Manifest m) { Manifest c = new Manifest(m); c.clear(); }
                static void modCopyItselfDirect(Manifest m) { new Manifest(m).clear(); }
                // copies that share their elements only
                static void okList(List<StringBuilder> m) { List<StringBuilder> c = new ArrayList<>(m); c.clear(); }
                static void okMap(Map<String, StringBuilder> m) { Map<String, StringBuilder> c = new TreeMap<>(m); c.clear(); }
                static void modListElement(List<StringBuilder> m) { List<StringBuilder> c = new ArrayList<>(m); c.get(0).append("x"); }
            }
            """;

    @DisplayName("a copy that shares objects, in a variable")
    @Test
    public void test() {
        TypeInfo manifest = javaInspector.compiledTypesManager().getOrLoad(java.util.jar.Manifest.class);
        MethodInfo copy = manifest.constructors().stream().filter(c -> c.parameters().size() == 1
                && manifest.equals(c.parameters().getFirst().parameterizedType().typeInfo())).findFirst().orElseThrow();
        PropertyValueMap hint = copy.parameters().getFirst().analysis();
        hint.removeIf(p -> p == PropertyImpl.UNMODIFIED_PARAMETER || p == PropertyImpl.INDEPENDENT_PARAMETER);
        hint.set(PropertyImpl.UNMODIFIED_PARAMETER, ValueImpl.BoolImpl.TRUE);
        hint.set(PropertyImpl.INDEPENDENT_PARAMETER, ValueImpl.IndependentImpl.DEPENDENT);

        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                .setModificationViaReachability(true).build()).analyze(ao);
        assertEquals("", X.methods().stream()
                .filter(m -> m.name().startsWith("ok") != m.parameters().getFirst().isUnmodified())
                .map(MethodInfo::name).sorted().collect(Collectors.joining(", ")));
    }
}
