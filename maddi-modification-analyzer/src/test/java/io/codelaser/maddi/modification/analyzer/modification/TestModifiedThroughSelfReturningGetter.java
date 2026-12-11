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
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * A parameter is cast to an interface whose getter, in its only implementation, returns the object itself
 * ({@code Session getSession() { return this; }}), and the result is modified:
 * {@code ((SessionIf) o).getSession().access(now)}. The object passed in is the object modified, so the parameter is
 * modified.
 * <p>
 * KNOWN BUG, the tests are disabled until it is fixed (they fail in both modes, with and without
 * modification reachability): when {@code getSession()} is called through the interface, the
 * analysis computes the parameter as NOT modified: {@code viaCast} (an {@code Object} parameter cast to the interface)
 * and {@code viaInterface} (a parameter declared as the interface) read {@code U}. Called through the class
 * ({@code viaClass}), and the control that modifies the parameter directly ({@code direct}), read {@code M}. The
 * interface method has one implementation, which returns {@code this}; the analysis does not let a modification of
 * the interface method's result reach its receiver.
 * <p>
 * Found in jetty 7.3.0: {@code AbstractSessionManager.access(HttpSession session, boolean secure)} and
 * {@code complete(HttpSession)} are {@code Session s = ((SessionIf) session).getSession(); s.access(now);}. The
 * analysis has the session parameter unmodified; jetty's own tests see {@code Session._requests} written.
 *
 * <p>Runs in two modes, with and without modification reachability. maddi's library analysis runs with it on
 * ({@code AnalysisEngineImpl}, unless {@code MODREACH=0}), so the hints are made in that mode. On maddi-mod devel
 * 2b5666086 the analysis computes, with modification reachability on: viaCast and viaInterface unmodified, the bug;
 * off: the same.
 */
public class TestModifiedThroughSelfReturningGetter extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            public class X {
                interface SessionIf { Session getSession(); }
                static class Session implements SessionIf {
                    private int requests;
                    public Session getSession() { return this; }
                    void access(long now) { requests++; }
                }
                static void viaCast(Object o) { Session s = ((SessionIf) o).getSession(); s.access(1L); }
                static void viaInterface(SessionIf si) { Session s = si.getSession(); s.access(1L); }
                static void viaClass(Session session) { Session s = session.getSession(); s.access(1L); }
                static void direct(Session session) { session.access(1L); }
            }
            """;

    @Disabled("KNOWN BUG, both modes: an object modified through an interface getter that returns this is unmodified")
    @Test
    public void defaultMode() {
        run(false);
    }

    @Disabled("KNOWN BUG, both modes: an object modified through an interface getter that returns this is unmodified")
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
        for (String m : List.of("viaCast", "viaInterface", "viaClass", "direct")) {
            sb.append(m).append('=').append(X.findUniqueMethod(m, 1).parameters().getFirst().isUnmodified() ? "U" : "M")
                    .append(' ');
        }
        // what the source says: all four modify the object passed in. In both modes viaCast=U
        // viaInterface=U: the bug.
        assertEquals("viaCast=M viaInterface=M viaClass=M direct=M ", sb.toString(),
                "per method of X, its parameter Unmodified or Modified. Expected: what the source code does. "
                + "Actual: what the analysis computes, modification reachability "
                + (modificationViaReachability ? "on" : "off"));
    }
}
