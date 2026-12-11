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
 * {@code java.util.concurrent.atomic.AtomicLong} in the JDK hints, as {@code AtomicInteger} already is: the reads
 * ({@code get}, {@code getPlain}, {@code getOpaque}, {@code getAcquire}, the {@code Number} conversions) do not modify
 * it, every write does. Before, the class had no hints, so {@code get()} counted as modifying.
 * <p>
 * Found in jetty 7.3.0: every statistics getter ({@code StatisticsHandler.getRequests()},
 * {@code AbstractConnector.getConnectionsOpen()}, ...) reads an {@code AtomicLong} and came out modifying.
 */
public class TestJdkHintsAtomicLong extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.concurrent.atomic.AtomicLong;
            public class X {
                static long read(AtomicLong a) { return a.get(); }
                static double mean(AtomicLong total, AtomicLong count) { return (double) total.get() / count.longValue(); }
                static long bump(AtomicLong a) { return a.incrementAndGet(); }
                static void reset(AtomicLong a) { a.set(0L); }
                static boolean max(AtomicLong a, long v) { long old = a.get(); return v > old && a.compareAndSet(old, v); }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(true).build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (var m : X.methods()) {
            sb.append(m.name()).append('=');
            m.parameters().stream().filter(p -> !p.parameterizedType().isPrimitiveExcludingVoid())
                    .forEach(p -> sb.append(p.isUnmodified() ? "U" : "M"));
            sb.append(' ');
        }
        // what the JDK's source says: reads leave the AtomicLong unmodified, writes modify it
        assertEquals("read=U mean=UU bump=M reset=M max=M ", sb.toString(),
                "per method of X, each AtomicLong parameter Unmodified or Modified. Expected: what the JDK's source does. "
                + "Actual: what the analysis computes");
    }
}
