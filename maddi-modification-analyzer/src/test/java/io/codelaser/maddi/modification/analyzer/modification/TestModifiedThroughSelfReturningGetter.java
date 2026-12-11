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
 * The interface method was {@code @Independent} and linked nothing: its only implementation returns {@code this}, which
 * the independence fold counts independent (it hands out the object, not its state), and an abstract method was never
 * {@code @Fluent}. Called through the interface ({@code viaCast}, {@code viaInterface}), a modification of the result
 * did not reach the receiver. Now an abstract method is fluent when each implementation is
 * (AbstractMethodAnalyzerImpl.methodFluent), and its summary links the result to the receiver
 * (ShallowMethodLinkComputer). Gate NOABSTRACTFLUENT.
 * <p>
 * {@code SessionIf} has two methods, as jetty's (it extends {@code HttpSession}). With {@code getSession()} alone it is a
 * functional interface, and a call on a parameter of that type is the application of a function the caller passes:
 * its result is not the receiver, as for {@code Supplier.get()}; {@code viaInterface} stays unmodified there.
 * <p>
 * Found in jetty 7.3.0: {@code AbstractSessionManager.access(HttpSession session, boolean secure)} and
 * {@code complete(HttpSession)} are {@code Session s = ((SessionIf) session).getSession(); s.access(now);}. The
 * analysis had the session parameter unmodified; jetty's own tests see {@code Session._requests} written.
 *
 * <p>
 * Runs in two modes, with and without modification reachability. maddi's library analysis runs with it on
 * ({@code AnalysisEngineImpl}, unless {@code MODREACH=0}), so the hints are made in that mode. Pinned by Tom Tourwé
 * (CodeLaser/maddi-mod#218).
 */
public class TestModifiedThroughSelfReturningGetter extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            public class X {
                interface SessionIf { Session getSession(); long getCreationTime(); }
                static class Session implements SessionIf {
                    private int requests;
                    public Session getSession() { return this; }
                    void access(long now) { requests++; }
                    public long getCreationTime() { return 0L; }
                }
                static void viaCast(Object o) { Session s = ((SessionIf) o).getSession(); s.access(1L); }
                static void viaInterface(SessionIf si) { Session s = si.getSession(); s.access(1L); }
                static void viaClass(Session session) { Session s = session.getSession(); s.access(1L); }
                static void direct(Session session) { session.access(1L); }
            }
            """;

    @Test
    public void defaultMode() {
        run(false);
    }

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
        // what the source says: all four modify the object passed in
        assertEquals("viaCast=M viaInterface=M viaClass=M direct=M ", sb.toString(),
                "per method of X, its parameter Unmodified or Modified. Expected: what the source code does. "
                + "Actual: what the analysis computes, modification reachability "
                + (modificationViaReachability ? "on" : "off"));
    }
}
