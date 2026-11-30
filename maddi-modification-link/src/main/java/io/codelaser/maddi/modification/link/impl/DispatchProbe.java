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

package io.codelaser.maddi.modification.link.impl;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Measurement only (docs/design/dispatch-narrowing.md §Cost): counts and times every dispatch-cone computation, the
 * receiver cone rule's ({@link ReceiverLevel}) and the eventual layer's. Environment {@code DISPATCHPROBE}
 * (presence); without it every entry point is one volatile-free boolean test.
 */
public final class DispatchProbe {
    public static final boolean ON = System.getenv("DISPATCHPROBE") != null;

    private static final Map<String, Counter> COUNTERS = new ConcurrentHashMap<>();

    private DispatchProbe() {
    }

    private static final class Counter {
        final LongAdder calls = new LongAdder();
        final LongAdder applied = new LongAdder();
        final LongAdder nanos = new LongAdder();
        final LongAdder coneSize = new LongAdder();
        final LongAdder fullSize = new LongAdder();
    }

    public static long start() {
        return ON ? System.nanoTime() : 0L;
    }

    /**
     * One computation at {@code site}, started at {@code start}; {@code coneSize} -1 when the rule did not apply,
     * {@code fullSize} the callee's implementations (the union the cone replaces).
     */
    public static void record(String site, long start, int coneSize, int fullSize) {
        if (!ON) return;
        long elapsed = System.nanoTime() - start;
        Counter c = COUNTERS.computeIfAbsent(site, k -> new Counter());
        c.calls.increment();
        c.nanos.add(elapsed);
        if (coneSize >= 0) {
            c.applied.increment();
            c.coneSize.add(coneSize);
            c.fullSize.add(fullSize);
        }
    }

    /** A plain event count, e.g. a verdict the cone changed. */
    public static void count(String site) {
        if (!ON) return;
        COUNTERS.computeIfAbsent(site, k -> new Counter()).calls.increment();
    }

    public static String report() {
        StringBuilder sb = new StringBuilder("DISPATCHPROBE report (site: calls, applied, ms, mean cone / mean union)");
        for (Map.Entry<String, Counter> e : new TreeMap<>(COUNTERS).entrySet()) {
            Counter c = e.getValue();
            long applied = c.applied.sum();
            sb.append("\nDISPATCHPROBE ").append(e.getKey()).append(": ").append(c.calls.sum()).append(", ")
                    .append(applied).append(", ").append(String.format("%.1f", c.nanos.sum() / 1e6));
            if (applied > 0) {
                sb.append(", ").append(String.format("%.2f", c.coneSize.sum() / (double) applied)).append(" / ")
                        .append(String.format("%.2f", c.fullSize.sum() / (double) applied));
            }
        }
        return sb.toString();
    }

    public static void reset() {
        COUNTERS.clear();
    }
}
