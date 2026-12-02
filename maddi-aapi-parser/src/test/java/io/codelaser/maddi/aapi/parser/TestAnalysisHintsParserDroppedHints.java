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

package io.codelaser.maddi.aapi.parser;

import static io.codelaser.maddi.modification.common.CommonTest.javaInspectorFactory;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;

/**
 * CodeLaser/maddi#216, now CodeLaser/maddi-mod#178: a hint for a method the type only inherits. A plain {@code @Modified}
 * on the method is kept, on the type ({@link AnalysisHintsParser#inheritedModifying()}); any other hint for an
 * inherited method, and a hint that matches no method at all, is dropped, and the parser reports it in
 * {@link AnalysisHintsParser#droppedHints()}, which CompileAnalysisHints fails on.
 */
public class TestAnalysisHintsParserDroppedHints {

    private static String shadow(String forEach) {
        return """
                package x.hints;
                import java.util.Iterator;
                import java.util.function.Consumer;
                import io.codelaser.maddi.annotation.Modified;
                import io.codelaser.maddi.annotation.NotModified;
                import io.codelaser.maddi.annotation.NotNull;
                public class JavaNioFileProbe {
                    public static final String PACKAGE_NAME = "java.nio.file";
                    class DirectoryStream$<T> {
                        @Modified Iterator<T> iterator() { return null; }
                        // inherited from Iterable, not declared by DirectoryStream
                        %s
                    }
                }
                """.formatted(forEach);
    }

    private static AnalysisHints hints(Path root, String source) throws IOException {
        Path dir = Files.createDirectories(root.resolve("x/hints"));
        Files.writeString(dir.resolve("JavaNioFileProbe.java"), source);
        return new AnalysisHints.Builder()
                .setLibraryName("probe")
                .setAnalysisResultsDir(root.resolve("out"))
                .setHintsPath(root)
                .setPackagePrefix("x.hints")
                .build();
    }

    private static AnalysisHintsParser parse(Path root, String forEach) throws IOException {
        AnalysisHintsParser parser = new AnalysisHintsParser(javaInspectorFactory());
        parser.go(hints(root, shadow(forEach)));
        return parser;
    }

    @Test
    public void inheritedModifiedIsKept(@TempDir Path root) throws IOException {
        AnalysisHintsParser parser = parse(root, "@Modified void forEach(Consumer<? super T> action) { }");
        assertEquals(List.of(), parser.droppedHints());
        Map<TypeInfo, List<MethodInfo>> inherited = parser.inheritedModifying();
        assertEquals(1, inherited.size(), inherited.toString());
        var entry = inherited.entrySet().iterator().next();
        assertEquals("java.nio.file.DirectoryStream", entry.getKey().fullyQualifiedName());
        assertEquals(1, entry.getValue().size());
        assertEquals("java.lang.Iterable.forEach(java.util.function.Consumer)",
                entry.getValue().getFirst().fullyQualifiedName());
    }

    private static final String[] NOT_KEPT = {
            "@NotModified void forEach(Consumer<? super T> action) { }",
            "@Modified @NotNull void forEach(Consumer<? super T> action) { }",
            "@Modified void forEach(@NotNull Consumer<? super T> action) { }",
            "void forEach(Consumer<? super T> action) { }",
            "@Modified void frobnicate() { }",
    };

    @Test
    public void otherHintsAreReported(@TempDir Path root) throws IOException {
        int i = 0;
        for (String forEach : NOT_KEPT) {
            AnalysisHintsParser parser = parse(root.resolve("r" + i++), forEach);
            List<String> dropped = parser.droppedHints();
            assertEquals(1, dropped.size(), forEach + ": " + dropped);
            String name = forEach.contains("frobnicate") ? "frobnicate" : "forEach";
            assertTrue(dropped.getFirst().contains(name)
                       && dropped.getFirst().contains("java.nio.file.DirectoryStream"), dropped.getFirst());
            assertEquals(1, parser.getWarnings());
            assertTrue(parser.inheritedModifying().isEmpty(), forEach);
        }
    }

    // the compiler writes the list on the type's entry; LoadAnalysisResults reads it back (TestInheritedModification)
    @Test
    public void compilerWritesTheList(@TempDir Path root) throws IOException {
        AnalysisHintsCompiler compiler = new AnalysisHintsCompiler(javaInspectorFactory());
        compiler.go(hints(root, shadow("@Modified void forEach(Consumer<? super T> action) { }")));
        assertEquals(List.of(), compiler.droppedHints());
        String json;
        try (Stream<Path> files = Files.walk(root.resolve("out"))) {
            Path file = files.filter(f -> f.toString().endsWith(".json")).findFirst().orElseThrow();
            json = Files.readString(file);
        }
        int type = json.indexOf("\"Tjava.nio.file.DirectoryStream\"");
        assertTrue(type >= 0, json);
        int line = json.indexOf('\n', type);
        String typeLine = json.substring(type, line < 0 ? json.length() : line);
        assertTrue(typeLine.contains("\"inheritedModifying\":") && typeLine.contains("java.lang.Iterable")
                   && typeLine.contains("forEach"), typeLine);
        assertFalse(json.contains("inheritedModifyingBelow"), json);
    }
}
