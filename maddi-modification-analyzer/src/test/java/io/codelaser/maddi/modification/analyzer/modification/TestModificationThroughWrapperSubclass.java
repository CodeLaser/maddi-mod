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
 * A reader or writer wrapped in a subclass of a JDK wrapper ({@code LineNumberReader}, {@code FilterWriter}) whose
 * constructor passes it to {@code super(in)}; reading or writing through the wrapper reads or writes the wrapped
 * object.
 * <p>
 * KNOWN BUG, the tests are disabled until it is fixed (they fail in both modes, with and without
 * modification reachability): the analysis computes the wrapped object as unmodified when it is
 * read through a subclass of {@code LineNumberReader} whose constructor calls {@code super(in)}
 * ({@code subclassRead}), and when it is written through a subclass of {@code FilterWriter} held in a local variable
 * ({@code subclassWriteViaLocal}). The controls are computed as modified: the JDK wrappers themselves
 * ({@code jdkRead}, {@code jdkWriteViaLocal}), and the {@code FilterWriter} subclasses called without a local variable
 * ({@code subclassWrite}, {@code subclassWithFieldWrite}).
 * <p>
 * Found in commons-configuration 1.4: {@code PropertiesConfigurationLayout.load(Reader)} and {@code save(Writer)} wrap
 * their argument in {@code PropertiesReader extends LineNumberReader} and
 * {@code PropertiesWriter extends FilterWriter}; both came out leaving the argument unmodified.
 *
 * <p>Runs in two modes, with and without modification reachability. maddi's library analysis runs with it on
 * ({@code AnalysisEngineImpl}, unless {@code MODREACH=0}), so the hints are made in that mode. On maddi-mod devel
 * 2b5666086 the analysis computes, with modification reachability on: subclassRead and subclassWriteViaLocal
 * unmodified, the bug; off: only subclassRead unmodified, the bug.
 */
public class TestModificationThroughWrapperSubclass extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.io.*;
            public class X {
                static class R extends LineNumberReader { R(Reader in) { super(in); } }
                static void subclassRead(Reader r) throws IOException { new R(r).readLine(); }
                static void jdkRead(Reader r) throws IOException { new LineNumberReader(r).readLine(); }
                static class W extends FilterWriter { W(Writer out) { super(out); } }
                static void subclassWrite(Writer w) throws IOException { new W(w).write("x"); }
                static class WF extends FilterWriter {
                    private final char delimiter;
                    WF(Writer out, char delimiter) { super(out); this.delimiter = delimiter; }
                }
                static void subclassWithFieldWrite(Writer w) throws IOException { new WF(w, ',').write("x"); }
                static void subclassWriteViaLocal(Writer w) throws IOException { W ww = new W(w); ww.write("x"); }
                static void jdkWriteViaLocal(Writer w) throws IOException { Writer bw = new BufferedWriter(w); bw.write("x"); }
            }
            """;

    @Disabled("KNOWN BUG, both modes: reading or writing through a subclass of LineNumberReader or FilterWriter that wraps the argument leaves the argument unmodified")
    @Test
    public void defaultMode() {
        run(false);
    }

    @Disabled("KNOWN BUG, both modes: reading or writing through a subclass of LineNumberReader or FilterWriter that wraps the argument leaves the argument unmodified")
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
        for (String name : List.of("subclassRead", "jdkRead", "subclassWrite", "subclassWithFieldWrite",
                "subclassWriteViaLocal", "jdkWriteViaLocal")) {
            MethodInfo m = X.methods().stream().filter(mi -> mi.name().equals(name)).findFirst().orElseThrow();
            sb.append(name).append('=').append(m.parameters().stream().map(p -> p.isUnmodified() ? "U" : "M")
                    .collect(Collectors.joining())).append(' ');
        }
        // what the source does
        assertEquals("subclassRead=M jdkRead=M subclassWrite=M subclassWithFieldWrite=M subclassWriteViaLocal=M "
                + "jdkWriteViaLocal=M ", sb.toString(),
                "per method, each parameter U unmodified or M modified. Expected: what the source code does. "
                + "Actual: what the analysis computes, modification reachability "
                + (modificationViaReachability ? "on" : "off"));
    }
}
