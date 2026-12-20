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

import java.io.File;
import java.io.FileOutputStream;
import java.util.List;
import java.util.Set;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.common.util.EffectFree;

/**
 * CodeLaser/deduplication#13: effects outside the heap. {@code File.delete()} is non-modifying ({@code File} is
 * immutable) yet a call of it cannot be dropped when its result is unused. The annotated APIs contract
 * {@code @ExternalEffects} on the library methods; the analyzer carries the kinds to the source methods that call
 * them, through recursion, a lambda, a method reference, an anonymous class, an abstract method's implementation, a
 * constructor and an instance field's initializer.
 */
public class TestExternalEffects extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.io.File;
            import java.io.FileOutputStream;
            import java.io.IOException;
            import java.util.List;
            class X {
                static void removeFiles(File[] files, boolean recursive) {
                    for (File f : files) {
                        if (recursive && f.isDirectory()) removeFiles(f.listFiles(), true);
                        f.delete();
                    }
                }
                static void callsRemove(File dir) { removeFiles(dir.listFiles(), false); }
                static boolean exists(File f) { return f.exists(); }
                static void viaLambda(List<File> files) { files.forEach(f -> f.delete()); }
                static void viaReference(List<File> files) { files.forEach(File::delete); }
                static Runnable anonymous(File f) {
                    return new Runnable() {
                        @Override
                        public void run() { f.mkdirs(); }
                    };
                }
                static void load(String name) throws ClassNotFoundException { Class.forName(name); }
                static void open(File f) throws IOException { new FileOutputStream(f).close(); }
                static void both(File f, String name) throws ClassNotFoundException { f.delete(); load(name); }

                interface Store { void save(File f); }
                static class FileStore implements Store {
                    @Override
                    public void save(File f) { f.mkdir(); }
                }
                static void store(Store s, File f) { s.save(f); }

                static class Maker {
                    private final boolean made;
                    Maker(File dir) { made = dir.mkdirs(); }
                }
                static boolean make(File dir) { return new Maker(dir).made; }

                static class Initialized {
                    private final boolean ok = new File("x").delete();
                    Initialized() { }
                }

                static int pure(int a) { return a + 1; }
            }
            """;

    private static final List<String> METHODS = List.of("removeFiles", "callsRemove", "exists", "viaLambda",
            "viaReference", "anonymous", "load", "open", "both", "store", "make", "pure");

    private static final String EXPECTED = """
            removeFiles=[fileSystem]
            callsRemove=[fileSystem]
            exists=[]
            viaLambda=[fileSystem]
            viaReference=[fileSystem]
            anonymous=[fileSystem]
            load=[classInit]
            open=[fileSystem]
            both=[classInit, fileSystem]
            store=[fileSystem]
            make=[fileSystem]
            pure=[]
            Store.save=[fileSystem]
            Maker.<init>=[fileSystem]
            Initialized.<init>=[fileSystem]
            """;

    @Test
    public void contracts() {
        TypeInfo file = javaInspector.compiledTypesManager().type(File.class);
        assertEquals(Set.of("fileSystem"), EffectFree.externalEffects(file.findUniqueMethod("delete", 0)));
        assertEquals(Set.of("fileSystem"), EffectFree.externalEffects(file.findUniqueMethod("mkdirs", 0)));
        assertEquals(Set.of(), EffectFree.externalEffects(file.findUniqueMethod("exists", 0)));
        TypeInfo fos = javaInspector.compiledTypesManager().type(FileOutputStream.class);
        MethodInfo fosFile = fos.constructors().stream()
                .filter(c -> c.parameters().size() == 1
                             && "java.io.File".equals(c.parameters().getFirst().parameterizedType().typeInfo()
                        .fullyQualifiedName()))
                .findFirst().orElseThrow();
        assertEquals(Set.of("fileSystem"), EffectFree.externalEffects(fosFile));
        TypeInfo clazz = javaInspector.compiledTypesManager().type(Class.class);
        MethodInfo forName = clazz.methods().stream()
                .filter(m -> m.name().equals("forName") && m.parameters().size() == 1
                             && "java.lang.String".equals(m.parameters().getFirst().parameterizedType().typeInfo()
                        .fullyQualifiedName()))
                .findFirst().orElseThrow();
        assertEquals(Set.of("classInit"), EffectFree.externalEffects(forName));

        // non-modifying, and still not removable
        assertFalse(EffectFree.removableIfResultUnused(file.findUniqueMethod("delete", 0)));
        assertTrue(EffectFree.removableIfResultUnused(file.findUniqueMethod("exists", 0)));
    }

    @Test
    public void propagation() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String name : METHODS) {
            sb.append(name).append('=').append(sorted(method(X, name))).append('\n');
        }
        sb.append("Store.save=").append(sorted(X.findSubType("Store").findUniqueMethod("save", 1))).append('\n');
        sb.append("Maker.<init>=").append(sorted(X.findSubType("Maker").findConstructor(1))).append('\n');
        sb.append("Initialized.<init>=").append(sorted(X.findSubType("Initialized").findConstructor(0))).append('\n');
        assertEquals(EXPECTED, sb.toString());

        assertFalse(EffectFree.removableIfResultUnused(method(X, "removeFiles")));
        assertTrue(EffectFree.removableIfResultUnused(method(X, "exists")));
        assertTrue(EffectFree.removableIfResultUnused(method(X, "pure")));
    }

    private static MethodInfo method(TypeInfo typeInfo, String name) {
        return typeInfo.methods().stream().filter(m -> m.name().equals(name)).findFirst().orElseThrow();
    }

    private static List<String> sorted(MethodInfo methodInfo) {
        return EffectFree.externalEffects(methodInfo).stream().sorted().toList();
    }
}
