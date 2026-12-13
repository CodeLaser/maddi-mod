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



import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

public class TestImmutableArgumentStoredNextToModified extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.io.*;
            import java.nio.charset.Charset;
            import java.nio.file.Files;
            import java.util.List;
            public class X {
              static class W {
                public void write(File file, Charset charset, String... content) throws IOException {
                  try (PrintWriter writer =
                      new PrintWriter(new OutputStreamWriter(new FileOutputStream(file), charset))) {
                    for (String line : content) {
                      writer.println(line);
                    }
                  }
                }
                public Writer one(OutputStream os, Charset charset) {
                  return new OutputStreamWriter(os, charset);
                }
                public void two(OutputStream os, Charset charset) throws IOException {
                  Writer w = new OutputStreamWriter(os, charset);
                  w.write("x");
                }
                public String three(byte[] bs, Charset charset) {
                  return new String(bs, charset);
                }
                public Reader four(InputStream is, Charset charset) {
                  return new InputStreamReader(is, charset);
                }
                public Writer six(OutputStream os, java.nio.charset.CharsetEncoder encoder) throws IOException {
                  Writer w = new OutputStreamWriter(os, encoder);
                  w.write("x");
                  return w;
                }
              }
            }
            """;

    /*
     'new OutputStreamWriter(out, charset)' keeps both arguments, and modifies 'out'. The two are linked by '≈' only
     because the writer holds both; a Charset is immutable, so what happens to the stream is not a modification of
     it. Before, the constructor's modification of the stream (#218), or any later use of the writer, made the
     Charset parameter modified (TestShadowCloneBench: TextFileWriter.write, isEqual). Gate NOIMMUTABLESTOREDCUT.
     */
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        // without the reachability pass, which overrides the parameter verdicts
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(false).build()).analyze(ao);
        TypeInfo W = X.findSubType("W");
        boolean cut = System.getenv("NOIMMUTABLESTOREDCUT") == null;

        MethodInfo write = W.findUniqueMethod("write", 3);
        assertTrue(write.parameters().get(0).isUnmodified());
        assertEquals(cut, write.parameters().get(1).isUnmodified());

        // the stream is modified, by the constructor and by the writer; the Charset is not
        for (String name : List.of("one", "two", "four")) {
            MethodInfo m = W.findUniqueMethod(name, 2);
            assertFalse(m.parameters().get(0).isUnmodified(), name);
            assertEquals(cut, m.parameters().get(1).isUnmodified(), name);
        }
        MethodInfo three = W.findUniqueMethod("three", 2);
        assertTrue(three.parameters().get(1).isUnmodified());
        // a mutable argument next to the stream stays modified with it
        MethodInfo six = W.findUniqueMethod("six", 2);
        assertFalse(six.parameters().get(0).isUnmodified());
    }
}
