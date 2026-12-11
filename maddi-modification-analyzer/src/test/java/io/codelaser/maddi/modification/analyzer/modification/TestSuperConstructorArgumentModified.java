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
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * A constructor passes its parameter to {@code super(...)}, and the superclass constructor modifies it:
 * {@code Sub(Request r) { super(r); }} with {@code Base(Request r) { r.set("id"); }}. So {@code new Sub(r)} modifies
 * {@code r}, and so does a method that calls it.
 * <p>
 * Two bugs, one per mode, found with a control that calls the modifying constructor directly ({@code createBase}):
 * <ul>
 *     <li>without modification reachability, {@code new Base(r)} left {@code r} unmodified: a constructor call did not
 *     apply the constructor's own parameter verdicts (ExpressionVisitor.constructorArgumentsModified, gate
 *     NOCONSTRUCTORARGUMENTS); {@code super(r)} was linked as a call (#150) and worked;</li>
 *     <li>with it, {@code super(r)} left {@code r} unmodified: the reachability pass did not take the statement for a
 *     call site, and its argument links were written onto a call made only for the visit
 *     (ShadowModificationPass.handleBlock, LinkComputerImpl, gate NOSUPERARGUMENTS); {@code new Base(r)} worked.</li>
 * </ul>
 * <p>
 * Found in jetty 7.3.0: {@code HashSessionManager.HashedSession(HttpServletRequest request)} is {@code super(request)};
 * {@code AbstractSessionManager.Session(HttpServletRequest)} sets an attribute on the request. The analysis had
 * {@code HashSessionManager.newSession(request)} and {@code AbstractSessionManager.newHttpSession(request)} leaving the
 * request unmodified; jetty's own tests see the attribute written.
 *
 * <p>
 * Runs in two modes, with and without modification reachability. maddi's library analysis runs with it on
 * ({@code AnalysisEngineImpl}, unless {@code MODREACH=0}), so the hints are made in that mode. Pinned by Tom Tourwé
 * (CodeLaser/maddi-mod#218).
 */
public class TestSuperConstructorArgumentModified extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.HashMap;
            import java.util.Map;
            public class X {
                static class Request {
                    private final Map<String, Object> attributes = new HashMap<>();
                    void set(String key) { attributes.put(key, "x"); }
                }
                static class Base {
                    Base(Request r) { r.set("id"); }
                }
                static class Sub extends Base {
                    Sub(Request r) { super(r); }
                }
                static Base create(Request r) { return new Sub(r); }
                static Base createBase(Request r) { return new Base(r); }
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
        MethodInfo base = X.findSubType("Base").findConstructor(1);
        MethodInfo sub = X.findSubType("Sub").findConstructor(1);
        MethodInfo create = X.findUniqueMethod("create", 1);
        String actual = "Base(r)=" + verdict(base) + " Sub(r)=" + verdict(sub) + " create(r)=" + verdict(create)
                          + " createBase(r)=" + verdict(X.findUniqueMethod("createBase", 1));
        // what the source says: all four modify r
        assertEquals("Base(r)=M Sub(r)=M create(r)=M createBase(r)=M", actual,
                "per constructor or method, its parameter r Unmodified or Modified. Expected: what the source code does. "
                + "Actual: what the analysis computes, modification reachability "
                + (modificationViaReachability ? "on" : "off"));
    }

    private static String verdict(MethodInfo m) {
        return m.parameters().getFirst().isUnmodified() ? "U" : "M";
    }
}
