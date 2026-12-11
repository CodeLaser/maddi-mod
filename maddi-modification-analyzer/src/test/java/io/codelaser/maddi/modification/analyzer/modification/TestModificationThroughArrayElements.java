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
 * An object put into a new array, where the array is passed to a method that modifies every element.
 * {@code setAll(Conn[] cs)} calls {@code c.set()} on each element and is computed as modifying its parameter. A method
 * calling it with {@code new Conn[]{c}} modifies {@code c}.
 * <p>
 * KNOWN BUG, the tests are disabled until it is fixed (they fail in both modes, with and without
 * modification reachability): the analysis computes {@code c} as unmodified when it is put into the
 * array directly ({@code viaNewArray}), through a helper that returns a copy with {@code c} appended
 * ({@code viaHelper}), and through {@code Method.invoke(null, new Object[]{c})} ({@code viaInvoke}). It computes
 * {@code c} as modified when it is passed as a varargs argument ({@code viaInvokeVarargs}), the control.
 * <p>
 * Found in jetty 7.3.0: {@code Server.addConnector(connector)} is
 * {@code setConnectors((Connector[]) LazyList.addToArray(getConnectors(), connector, Connector.class))}, and
 * {@code setConnectors} calls {@code setServer} on each element; {@code IterativeDescriptorProcessor.visit} calls the
 * visitor with {@code m.invoke(this, new Object[]{context, descriptor, node})}, and the visitors write the context.
 * Both came out leaving their argument unmodified.
 *
 * <p>Runs in two modes, with and without modification reachability. maddi's library analysis runs with it on
 * ({@code AnalysisEngineImpl}, unless {@code MODREACH=0}), so the hints are made in that mode. On maddi-mod devel
 * 2b5666086 the analysis computes, with modification reachability on: viaNewArray, viaHelper and viaInvoke unmodified,
 * the bug; off: the same.
 */
public class TestModificationThroughArrayElements extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.lang.reflect.Method;
            public class X {
                static class Conn { int n; void set() { n++; } }
                static void setAll(Conn[] cs) { for (Conn c : cs) c.set(); }
                static void viaNewArray(Conn c) { setAll(new Conn[]{c}); }
                static Object[] append(Object[] a, Object o) {
                    Object[] r = new Object[a.length + 1];
                    System.arraycopy(a, 0, r, 0, a.length);
                    r[a.length] = o;
                    return r;
                }
                static void viaHelper(Conn[] old, Conn c) { setAll((Conn[]) append(old, c)); }
                static void viaInvoke(Method m, Conn c) throws Exception { m.invoke(null, new Object[]{c}); }
                static void viaInvokeVarargs(Method m, Conn c) throws Exception { m.invoke(null, c); }
            }
            """;

    @Disabled("KNOWN BUG (#234), both modes: an object put into a new array whose elements are then modified is unmodified")
    @Test
    public void defaultMode() {
        run(false);
    }

    @Disabled("KNOWN BUG (#234), both modes: an object put into a new array whose elements are then modified is unmodified")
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
        for (String name : List.of("setAll", "viaNewArray", "viaHelper", "viaInvoke", "viaInvokeVarargs")) {
            MethodInfo m = X.methods().stream().filter(mi -> mi.name().equals(name)).findFirst().orElseThrow();
            sb.append(name).append('=').append(m.parameters().getLast().isUnmodified() ? "U" : "M").append(' ');
        }
        // what the source does: in every method, the last parameter can be modified
        assertEquals("setAll=M viaNewArray=M viaHelper=M viaInvoke=M viaInvokeVarargs=M ", sb.toString(),
                "per method, its last parameter U unmodified or M modified. Expected: what the source code does. "
                + "Actual: what the analysis computes, modification reachability "
                + (modificationViaReachability ? "on" : "off"));
    }
}
