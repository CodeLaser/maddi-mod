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

package io.codelaser.maddi.modification.link.impl.linkgraph;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntBinaryOperator;

import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTable;

/**
 * Gate BOUNDARYSTATS (diagnostic): how often the link core calls back into Java, through the table's field maker and
 * type order, per method graph and over the run. Per callback: calls, the distinct argument tuples within one method
 * graph (what a per-method cache would leave), and the time spent in Java. Printed at exit, with the number of
 * method graphs and statements. See core-boundary.txt.
 */
final class BoundaryStats {
    static final boolean ON = Gate.isSet("BOUNDARYSTATS");

    private static final List<String> NAMES = List.of("reowned", "reownedForType", "ownContent", "mFieldForType",
            "mField", "fieldTypeIn", "elementType", "sliceType", "typeOrder", "modificationEquivalence");
    private static final AtomicLong[] CALLS = counters();
    private static final AtomicLong[] DISTINCT = counters();
    private static final AtomicLong[] NANOS = counters();
    static final AtomicLong GRAPHS = new AtomicLong();
    static final AtomicLong STATEMENTS = new AtomicLong();

    static {
        if (ON) {
            Runtime.getRuntime().addShutdownHook(new Thread(BoundaryStats::print));
        }
    }

    private BoundaryStats() {
    }

    private static AtomicLong[] counters() {
        AtomicLong[] a = new AtomicLong[NAMES.size()];
        for (int i = 0; i < a.length; i++) a[i] = new AtomicLong();
        return a;
    }

    private static void print() {
        StringBuilder sb = new StringBuilder("BOUNDARYSTATS graphs=" + GRAPHS.get() + " statements="
                                             + STATEMENTS.get());
        for (int i = 0; i < NAMES.size(); i++) {
            sb.append("\nBOUNDARYSTATS ").append(NAMES.get(i)).append(" calls=").append(CALLS[i].get())
                    .append(" distinctPerGraph=").append(DISTINCT[i].get())
                    .append(" ms=").append(NANOS[i].get() / 1_000_000);
        }
        System.out.println(sb);
    }

    /** one per method graph: the distinct argument tuples are counted per graph */
    private static final class Counter {
        private final Set<List<Integer>>[] seen;

        @SuppressWarnings("unchecked")
        Counter() {
            seen = new Set[NAMES.size()];
            for (int i = 0; i < seen.length; i++) seen[i] = new HashSet<>();
        }

        long start() {
            return System.nanoTime();
        }

        int end(int which, long start, int result, Integer... args) {
            NANOS[which].addAndGet(System.nanoTime() - start);
            CALLS[which].incrementAndGet();
            if (seen[which].add(List.of(args))) DISTINCT[which].incrementAndGet();
            return result;
        }
    }

    static VertexTable.FieldMaker fieldMaker(VertexTable.FieldMaker m) {
        Counter c = new Counter();
        return new VertexTable.FieldMaker() {
            @Override
            public String describe(int field, int type) {
                return m.describe(field, type);
            }

            @Override
            public int reowned(int field, int ownerTypeInfo) {
                long s = c.start();
                return c.end(0, s, m.reowned(field, ownerTypeInfo), field, ownerTypeInfo);
            }

            @Override
            public int reownedForType(int field, int type) {
                long s = c.start();
                return c.end(1, s, m.reownedForType(field, type), field, type);
            }

            @Override
            public int ownContent(int field, int type) {
                long s = c.start();
                return c.end(2, s, m.ownContent(field, type), field, type);
            }

            @Override
            public int mFieldForType(int type) {
                long s = c.start();
                return c.end(3, s, m.mFieldForType(type), type);
            }

            @Override
            public int mField(int ownerTypeInfo) {
                long s = c.start();
                return c.end(4, s, m.mField(ownerTypeInfo), ownerTypeInfo);
            }

            @Override
            public int fieldTypeIn(int field, int scopeType) {
                long s = c.start();
                return c.end(5, s, m.fieldTypeIn(field, scopeType), field, scopeType);
            }

            @Override
            public int modificationEquivalence(int fromType, int toType) {
                long s = c.start();
                return c.end(9, s, m.modificationEquivalence(fromType, toType), fromType, toType);
            }

            @Override
            public int elementType(int type) {
                long s = c.start();
                return c.end(6, s, m.elementType(type), type);
            }

            @Override
            public int sliceType(int type, int negativeIndex) {
                long s = c.start();
                return c.end(7, s, m.sliceType(type, negativeIndex), type, negativeIndex);
            }
        };
    }

    static IntBinaryOperator typeOrder(IntBinaryOperator order) {
        Counter c = new Counter();
        return (a, b) -> {
            long s = c.start();
            return c.end(8, s, order.applyAsInt(a, b), a, b);
        };
    }
}
