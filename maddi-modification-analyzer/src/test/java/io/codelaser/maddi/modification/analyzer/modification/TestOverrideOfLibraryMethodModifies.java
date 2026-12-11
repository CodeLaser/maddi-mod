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
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * A library method annotated as not modifying its argument, overridden in the analysed code by a method that does
 * modify it, and called through the library type.
 * <p>
 * The JDK hints annotate {@code OutputStream.write(byte[] b)} as {@code @NotModified} on {@code b}. {@code MyStream}
 * overrides it with {@code b[0] = 1}. {@code callJdk(OutputStream os, byte[] b)} calls {@code os.write(b)}; when
 * {@code os} is a {@code MyStream}, {@code b} is modified.
 * <p>
 * KNOWN BUG, the tests are disabled until it is fixed (they fail in both modes, with and without
 * modification reachability): the analysis computes {@code MyStream.write}'s parameter as modified,
 * but {@code callJdk}'s {@code b} as unmodified, because a call through the library type uses only the library's
 * annotation. For a base method in the analysed code, the override is taken into account: the control
 * {@code callOwn(Base, byte[])}, with {@code Base.write} empty and {@code Sub.write} modifying, is computed modified.
 * <p>
 * Found in jetty 7.3.0: {@code ConnectHandler.handleAuthentication(request, response, address)} is {@code return true;}
 * and so annotated as not modifying {@code request}; jetty's own tests override it and write into the request.
 *
 * <p>Runs in two modes, with and without modification reachability. maddi's library analysis runs with it on
 * ({@code AnalysisEngineImpl}, unless {@code MODREACH=0}), so the hints are made in that mode. On maddi-mod devel
 * 2b5666086 the analysis computes, with modification reachability on: callJdk's b unmodified, the bug; off: the same.
 */
public class TestOverrideOfLibraryMethodModifies extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.io.IOException;
            import java.io.OutputStream;
            public class X {
                static class MyStream extends OutputStream {
                    @Override public void write(int i) { }
                    @Override public void write(byte[] b) { b[0] = 1; }
                }
                static void callJdk(OutputStream os, byte[] b) throws IOException { os.write(b); }

                static class Base { void write(byte[] b) { } }
                static class Sub extends Base { @Override void write(byte[] b) { b[0] = 1; } }
                static void callOwn(Base base, byte[] b) { base.write(b); }
            }
            """;

    private static String um(MethodInfo m, int i) {
        return m.parameters().get(i).isUnmodified() ? "U" : "M";
    }

    @Disabled("KNOWN BUG, both modes: a call through a library type, whose override in the analysed code modifies the argument, leaves the argument unmodified")
    @Test
    public void defaultMode() {
        run(false);
    }

    @Disabled("KNOWN BUG, both modes: a call through a library type, whose override in the analysed code modifies the argument, leaves the argument unmodified")
    @Test
    public void modificationReachability() {
        run(true);
    }

    private void run(boolean modificationViaReachability) {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(modificationViaReachability).build()).analyze(ao);
        MethodInfo myStreamWrite = X.findSubType("MyStream").methods().stream()
                .filter(m -> "write".equals(m.name()) && m.parameters().getFirst().parameterizedType().arrays() == 1)
                .findFirst().orElseThrow();
        String actual = "MyStream.write=" + um(myStreamWrite, 0)
                        + " callJdk=" + um(X.findUniqueMethod("callJdk", 2), 1)
                        + " Sub.write=" + um(X.findSubType("Sub").findUniqueMethod("write", 1), 0)
                        + " callOwn=" + um(X.findUniqueMethod("callOwn", 2), 1);
        // what the source does: every write(byte[] b) shown modifies b, so both callers can modify b
        assertEquals("MyStream.write=M callJdk=M Sub.write=M callOwn=M", actual,
                "per method, its byte[] parameter U unmodified or M modified. Expected: what the source code does. "
                + "Actual: what the analysis computes, modification reachability "
                + (modificationViaReachability ? "on" : "off"));
    }
}
