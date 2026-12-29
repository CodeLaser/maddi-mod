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

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.codelaser.maddi.callgraph.ComputeAnalysisOrder;
import io.codelaser.maddi.cst.api.element.SourceSet;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.inspection.api.integration.JavaInspector;
import io.codelaser.maddi.inspection.openjdk.JavaInspectorImpl;
import io.codelaser.maddi.inspection.resource.InputConfigurationImpl;
import io.codelaser.maddi.inspection.resource.SourceSetImpl;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.io.LoadAnalysisResults;

/**
 * Client code of the JDK hints of CodeLaser/maddi#306. What a method only reads is not modified by calling it; where its
 * result is part of the object, or shares objects with it, a modification through the result still counts.
 */
public class TestJdkHintsClients {

    /** The first parameter must be modified. */
    private static final String MODIFYING = """
                static void lock(ReentrantReadWriteLock rw) { rw.writeLock().lock(); }
                static void lockVariable(ReentrantReadWriteLock rw) { var lock = rw.readLock(); lock.lock(); }
                static void lockInterface(ReadWriteLock rw) { rw.readLock().lock(); }
                static void lockInterfaceVariable(ReadWriteLock rw) { Lock lock = rw.writeLock(); lock.unlock(); }
                static void manifestCopy(Manifest m) { new Manifest(m).getAttributes("a").putValue("k", "v"); }
                static void manifestCopyVariable(Manifest m) { Manifest c = new Manifest(m); c.getAttributes("a").putValue("k", "v"); }
                static void manifestClone(Manifest m) { Manifest c = (Manifest) m.clone(); c.getAttributes("a").clear(); }
                static void manifestMain(Manifest m) { m.getMainAttributes().putValue("k", "v"); }
                static void writeTo(OutputStream out, Manifest m) throws IOException { m.write(out); }
                static void provider(Mac mac) { mac.getProvider().clear(); }
                static void macBuffer(ByteBuffer b, Mac mac) { mac.update(b); }
                static void macOutput(byte[] out, Mac mac) throws Exception { mac.doFinal(out, 0); }
                static void arena(java.lang.foreign.Arena a, FileChannel c) throws IOException { c.map(FileChannel.MapMode.READ_ONLY, 0, 1, a); }
            """;
    /** The first parameter must not be modified. */
    private static final String READING = """
                static boolean waiters(ReentrantLock lock, Condition c) { return lock.hasWaiters(c); }
                static boolean waitersCondition(Condition c, ReentrantLock lock) { return lock.hasWaiters(c); }
                static Object askLock(ReentrantReadWriteLock rw) { return rw.readLock(); }
                static void write(Manifest m, OutputStream out) throws IOException { m.write(out); }
                static void macInput(byte[] in, Mac mac) { mac.update(in); mac.update(in, 0, 1); mac.doFinal(in); }
                static void macKey(java.security.Key key, Mac mac) throws Exception { mac.init(key); }
                static Object decoder(CharsetDecoder d) { return d.replacement() + d.malformedInputAction(); }
                static byte[] encoder(CharsetEncoder e) { byte[] r = e.replacement(); r[0] = 0; return r; }
                static Object open(Set<StandardOpenOption> options, java.nio.file.Path p) throws IOException { return FileChannel.open(p, options); }
            """;

    private static TypeInfo client;

    @BeforeAll
    public static void beforeAll(@TempDir Path tmp) throws IOException {
        Path sources = tmp.resolve("src");
        Files.writeString(Files.createDirectories(sources.resolve("a")).resolve("X.java"), """
                package a;
                import java.io.*;
                import java.nio.ByteBuffer;
                import java.nio.channels.FileChannel;
                import java.nio.charset.*;
                import java.nio.file.StandardOpenOption;
                import java.util.Set;
                import java.util.concurrent.locks.*;
                import java.util.jar.Manifest;
                import javax.crypto.Mac;
                public class X {
                """ + MODIFYING + READING + "}\n");
        SourceSet main = new SourceSetImpl.Builder().setName("main").setSourceDirectories(List.of(sources))
                .setUri(sources.toUri()).build();
        JavaInspector javaInspector = new JavaInspectorImpl(true, false);
        javaInspector.initialize(new InputConfigurationImpl.Builder().addSourceSets(main)
                .addClassPath(InputConfigurationImpl.DEFAULT_MODULES).build());
        var types = javaInspector.parse(Map.of(), JavaInspectorImpl.DETAILED_SOURCES).parseResult().primaryTypes();
        new LoadAnalysisResults(javaInspector.runtime(), main).go(LoadAnalysisResults.ANALYZED_RESULTS);
        var callGraph = new PrepAnalyzer(javaInspector.runtime()).doPrimaryTypesReturnGraph(Set.copyOf(types));
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(20)
                .setModificationViaReachability(true).build()).analyze(new ComputeAnalysisOrder().go(callGraph));
        client = types.iterator().next();
    }

    @DisplayName("exactly the methods of MODIFYING modify their first parameter")
    @Test
    public void modifiedFirstParameter() {
        Set<String> modified = client.methods().stream().filter(m -> !m.parameters().getFirst().isUnmodified())
                .map(m -> m.name()).collect(Collectors.toCollection(TreeSet::new));
        Set<String> expected = MODIFYING.lines().map(l -> l.replaceAll("\\s*static \\w+ (\\w+)\\(.*", "$1"))
                .collect(Collectors.toCollection(TreeSet::new));
        assertEquals(expected, modified);
    }
}
