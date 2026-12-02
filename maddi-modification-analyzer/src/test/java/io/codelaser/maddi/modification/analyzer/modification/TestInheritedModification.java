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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.common.defaults.InheritedModification;

/**
 * CodeLaser/maddi-mod#178 (was maddi#216): {@code DirectoryStream} inherits {@code forEach} from {@code Iterable}, where
 * the hints say {@code @NotModified}; the JDK hints say {@code @Modified} for it on the one-shot stream. A call on a
 * receiver typed {@code DirectoryStream} (or below) modifies it; one typed {@code Iterable} or {@code List} does not.
 */
public class TestInheritedModification extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.nio.file.DirectoryStream;
            import java.nio.file.Path;
            import java.nio.file.SecureDirectoryStream;
            import java.util.List;
            class X {
                static void stream(DirectoryStream<Path> ds, List<Path> out) { ds.forEach(out::add); }
                static void secure(SecureDirectoryStream<Path> ds, List<Path> out) { ds.forEach(out::add); }
                static void iterable(Iterable<Path> it, List<Path> out) { it.forEach(out::add); }
                static void list(List<Path> list, List<Path> out) { list.forEach(out::add); }
            }
            """;

    private static final String EXPECTED = """
            stream=false
            secure=false
            iterable=true
            list=true
            """;

    @Test
    public void fixpoint() {
        assertEquals(EXPECTED, run(false));
    }

    @Test
    public void reachability() {
        assertEquals(EXPECTED, run(true));
    }

    @Test
    public void loadedHint() {
        TypeInfo iterable = javaInspector.compiledTypesManager().type(Iterable.class);
        MethodInfo forEach = iterable.findUniqueMethod("forEach", 1);
        TypeInfo directoryStream = javaInspector.compiledTypesManager().type(java.nio.file.DirectoryStream.class);
        TypeInfo list = javaInspector.compiledTypesManager().type(List.class);
        assertTrue(InheritedModification.modifiesReceiver(forEach, directoryStream.asParameterizedType()));
        assertFalse(InheritedModification.modifiesReceiver(forEach, iterable.asParameterizedType()));
        assertFalse(InheritedModification.modifiesReceiver(forEach, list.asParameterizedType()));
        MethodInfo iterator = iterable.findUniqueMethod("iterator", 0);
        assertFalse(InheritedModification.modifiesReceiver(iterator, list.asParameterizedType()));
    }

    private String run(boolean modReach) {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10)
                .setModificationViaReachability(modReach)
                .build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String name : List.of("stream", "secure", "iterable", "list")) {
            sb.append(name).append('=')
                    .append(X.findUniqueMethod(name, 2).parameters().getFirst().isUnmodified()).append('\n');
        }
        return sb.toString();
    }
}
