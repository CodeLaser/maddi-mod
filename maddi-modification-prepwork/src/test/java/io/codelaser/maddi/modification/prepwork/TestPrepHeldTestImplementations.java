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

import static io.codelaser.maddi.inspection.api.integration.JavaInspector.InvalidationState.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.codelaser.maddi.callgraph.CallGraphContributions;
import io.codelaser.maddi.cst.api.element.SourceSet;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.inspection.api.integration.JavaInspector;
import io.codelaser.maddi.inspection.api.parser.ParseResult;
import io.codelaser.maddi.inspection.api.resource.InputConfiguration;
import io.codelaser.maddi.inspection.openjdk.JavaInspectorImpl;
import io.codelaser.maddi.inspection.resource.InputConfigurationImpl;
import io.codelaser.maddi.inspection.resource.SourceSetImpl;

/**
 * Without {@code testImplementationsCount}, a method of main code lists its test implementations only when main code has
 * none. A re-parse can change which of the two it is, while the interface and the test class are kept
 * (CodeLaser/maddi-mod#359).
 */
public class TestPrepHeldTestImplementations {
    @TempDir
    Path root;

    private void write(String file, String content) throws IOException {
        Files.createDirectories(root.resolve(file).getParent());
        Files.writeString(root.resolve(file), "package a;\n" + content);
    }

    private static void prep(JavaInspector inspector, ParseResult pr, CallGraphContributions contributions,
                             boolean parallel) {
        PrepAnalyzer.Options options = new PrepAnalyzer.Options.Builder().setTestImplementationsCount(false).build();
        new PrepAnalyzer(inspector.runtime(), options).doPrimaryTypesReturnComputeCallGraph(
                Set.copyOf(pr.primaryTypes()), List.of(), _ -> false, parallel, List.of(), null, contributions);
    }

    private static String list(TypeInfo maker) {
        MethodInfo make = maker.findUniqueMethod("make", 0);
        return ((ValueImpl.SetOfMethodInfoImpl) make.analysis().getOrDefault(PropertyImpl.IMPLEMENTATIONS,
                ValueImpl.SetOfMethodInfoImpl.EMPTY)).nice();
    }

    @DisplayName("a main implementation comes, next to a test one, and goes: the list is that of a parse of everything")
    @Test
    public void test() throws IOException {
        test(false);
    }

    @DisplayName("the same, prepped in parallel")
    @Test
    public void testParallel() throws IOException {
        test(true);
    }

    private void test(boolean parallel) throws IOException {
        write("main/a/Maker.java", "public interface Maker { int make(); }\n");
        write("test/a/T.java", "public class T implements Maker { public int make() { return 1; } }\n");
        SourceSet main = set("main", List.of());
        InputConfiguration configuration = new InputConfigurationImpl.Builder()
                .addSourceSets(main, set("test", List.of(main))).addClassPath(InputConfigurationImpl.DEFAULT_MODULES)
                .build();
        JavaInspector inspector = new JavaInspectorImpl(true, false);
        inspector.initialize(configuration);
        CallGraphContributions contributions = new CallGraphContributions();
        ParseResult first = inspector.parse(Map.of(), JavaInspectorImpl.DETAILED_SOURCES).parseResult();
        prep(inspector, first, contributions, parallel);
        TypeInfo maker = first.findType("a.Maker");
        assertEquals("a.T.make()", list(maker), "no other implementation");

        write("main/a/M.java", "public class M implements Maker { public int make() { return 2; } }\n");
        assertSame(maker, reparse(inspector, configuration, contributions, parallel), "the premise: Maker is kept");
        assertEquals("a.M.make()", list(maker));

        Files.delete(root.resolve("main/a/M.java"));
        assertSame(maker, reparse(inspector, configuration, contributions, parallel), "the premise: Maker is kept");
        assertEquals("a.T.make()", list(maker));
    }

    private static TypeInfo reparse(JavaInspector inspector, InputConfiguration configuration,
                                    CallGraphContributions contributions, boolean parallel) throws IOException {
        inspector.reloadSources(configuration, Map.of());
        ParseResult pr = inspector.parse(Map.of(), new JavaInspector.ParseOptions.Builder().setFailFast(true)
                .setDetailedSources(true)
                .setInvalidated(t -> "a.M".equals(t.fullyQualifiedName()) ? INVALID : UNCHANGED).build()).parseResult();
        prep(inspector, pr, contributions, parallel);
        return pr.findType("a.Maker");
    }

    private SourceSet set(String name, List<SourceSet> dependencies) {
        Path src = root.resolve(name);
        return new SourceSetImpl.Builder().setName(name).setTest("test".equals(name)).setSourceDirectories(List.of(src))
                .setUri(src.toUri()).setDependencies(dependencies).build();
    }
}
