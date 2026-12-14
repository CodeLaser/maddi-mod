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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * docs/design/pessimistic-finish.md: a run cut short by the iteration cap or the reachability round cap finishes on
 * the weak side. Each verdict of a capped run is at most as strong as the certified run's, and none is undecided;
 * a certified run is the same with the step on or off.
 */
public class TestPessimisticFinish extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package PKG;
            import java.util.ArrayList;
            import java.util.List;
            public class X {
                interface Sink { void accept(List<String> l); }
                static final class Adder implements Sink { public void accept(List<String> l) { l.add("x"); } }
                static final class Reader implements Sink { public void accept(List<String> l) { l.size(); } }
                static final class Holder {
                    private final List<String> list = new ArrayList<>();
                    private Sink sink;
                    void set(Sink s) { sink = s; }
                    void run() { sink.accept(list); }
                    int size() { return list.size(); }
                    List<String> get() { return list; }
                }
                static int even(int n, List<String> l) { return n == 0 ? l.size() : odd(n - 1, l); }
                static int odd(int n, List<String> l) { if (n == 1) l.add("o"); return n == 0 ? 0 : even(n - 1, l); }
                record Point(int x, int y) { Point move(int d) { return new Point(x + d, y); } }
                static final class Counter { int n; void inc() { n++; } int get() { return n; } }
                static void bump(Counter c) { c.inc(); }
                static int peek(Counter c) { return c.get(); }
                static int both(Counter c, List<String> l) { bump(c); return even(3, l) + peek(c); }
            }
            """;

    // acyclic: one pass in dependency order decides every element, and the clock can tell
    @Language("java")
    private static final String ACYCLIC = """
            package PKG;
            public class X {
                record Point(int x, int y) { }
                static final class Box {
                    private final Point p;
                    Box(Point p) { this.p = p; }
                    Point p() { return p; }
                    int sum() { return p.x() + p.y(); }
                }
                static final class Counter { private int n; void inc() { n++; } int get() { return n; } }
                static int read(Box b) { return b.sum(); }
                static void bump(Counter c) { c.inc(); }
            }
            """;

    // guava ChecksumHashFunction.ChecksumMethodHandles: a capped run kept updateByteBuffer non-modifying
    @Language("java")
    private static final String HANDLES = """
            package PKG;
            import java.lang.invoke.MethodHandle;
            import java.lang.invoke.MethodHandles;
            import java.lang.invoke.MethodType;
            import java.nio.ByteBuffer;
            import java.util.zip.Checksum;
            public class X {
                private static final MethodHandle UPDATE_BB = updateByteBuffer();
                static boolean updateByteBuffer(Checksum cs, ByteBuffer bb) {
                    if (UPDATE_BB != null) {
                        try {
                            UPDATE_BB.invokeExact(cs, bb);
                        } catch (Throwable e) {
                            throw new RuntimeException(e);
                        }
                        return true;
                    }
                    return false;
                }
                private static MethodHandle updateByteBuffer() {
                    try {
                        Class<?> clazz = Class.forName("java.util.zip.Checksum");
                        return MethodHandles.lookup().findVirtual(clazz, "update",
                                MethodType.methodType(void.class, ByteBuffer.class));
                    } catch (ClassNotFoundException | IllegalAccessException | NoSuchMethodException e) {
                        throw new AssertionError(e);
                    }
                }
            }
            """;

    @Test
    public void methodHandles() {
        Map<String, Integer> full = run("c.full", HANDLES, 30, 0, true);
        for (int cap : new int[]{1, 3}) {
            Map<String, Integer> capped = run("c.cap" + cap, HANDLES, cap, 0, true);
            List<String> wrong = new ArrayList<>();
            full.forEach((k, v) -> {
                Integer c = capped.get(k);
                if (c == null && v != null) wrong.add("undecided " + k);
                else if (c != null && v != null && c > v) wrong.add("stronger " + k + ": " + c + " > " + v);
            });
            assertEquals(List.of(), wrong, "full " + full + "\ncapped " + capped);
        }
    }

    @Test
    public void acyclicOnePassIsFinal() {
        Map<String, Integer> full = run("b.full", ACYCLIC, 30, 0, true);
        Map<String, Integer> capped = run("b.cap1", ACYCLIC, 1, 0, true);
        assertEquals(full, capped);
        assertEquals(1, full.get("X.Point.x/0 nonModifying"));
        assertEquals(0, full.get("X.Counter.inc/0 nonModifying"));
    }

    @Test
    public void capsGiveNoStrongerAndNoUndecided() {
        Map<String, Integer> certified = run("a.full", 30, 0, true);
        assertTrue(certified.size() > 40, "the fixture's verdicts: " + certified.size());
        for (int[] caps : new int[][]{{1, 0}, {2, 0}, {3, 0}, {30, 1}, {1, 1}}) {
            String pkg = "a.cap" + caps[0] + "r" + caps[1];
            Map<String, Integer> capped = run(pkg, caps[0], caps[1], true);
            List<String> wrong = new ArrayList<>();
            certified.forEach((k, v) -> {
                Integer c = capped.get(k);
                // a value the certified run leaves undecided is not the cap's doing
                if (c == null && v != null) wrong.add("undecided " + k);
                else if (c != null && v != null && c > v) wrong.add("stronger " + k + ": " + c + " > " + v);
            });
            assertEquals(List.of(), wrong, "maxIterations " + caps[0] + ", reachability rounds " + caps[1]);
        }
    }

    @Test
    public void certifiedRunUnchanged() {
        assertEquals(run("a.off", 30, 0, false), run("a.on", 30, 0, true));
    }

    // per verdict: its strength, higher is stronger; null when undecided
    private Map<String, Integer> run(String pkg, int maxIterations, int reachabilityRounds, boolean finish) {
        return run(pkg, INPUT, maxIterations, reachabilityRounds, finish);
    }

    private Map<String, Integer> run(String pkg, String input, int maxIterations, int reachabilityRounds,
                                     boolean finish) {
        TypeInfo X = javaInspector.parse(pkg + ".X", input.replace("PKG", pkg));
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(maxIterations).setMaxReachabilityRounds(reachabilityRounds)
                .setModificationViaReachability(true).setFinishPessimistically(finish).build()).analyze(ao);
        Map<String, Integer> verdicts = new TreeMap<>();
        X.recursiveSubTypeStream().forEach(t -> {
            String tn = t.fullyQualifiedName().substring(pkg.length() + 1);
            put(verdicts, tn + " immutable", t, PropertyImpl.IMMUTABLE_TYPE);
            put(verdicts, tn + " independent", t, PropertyImpl.INDEPENDENT_TYPE);
            for (FieldInfo f : t.fields()) {
                put(verdicts, tn + "." + f.name() + " unmodified", f, PropertyImpl.UNMODIFIED_FIELD);
                put(verdicts, tn + "." + f.name() + " independent", f, PropertyImpl.INDEPENDENT_FIELD);
            }
            t.constructorAndMethodStream().filter(m -> m.methodBody() != null || m.isAbstract()).forEach(m -> {
                String mn = tn + "." + m.name() + "/" + m.parameters().size();
                put(verdicts, mn + " nonModifying", m, PropertyImpl.NON_MODIFYING_METHOD);
                put(verdicts, mn + " independent", m, PropertyImpl.INDEPENDENT_METHOD);
                for (ParameterInfo p : m.parameters()) {
                    put(verdicts, mn + ":" + p.index() + " unmodified", p, PropertyImpl.UNMODIFIED_PARAMETER);
                    put(verdicts, mn + ":" + p.index() + " independent", p, PropertyImpl.INDEPENDENT_PARAMETER);
                }
            });
        });
        return verdicts;
    }

    private static void put(Map<String, Integer> verdicts, String key, Info info,
                            io.codelaser.maddi.cst.api.analysis.Property property) {
        Value v = info.analysis().getOrNull(property, Value.class);
        verdicts.put(key, strength(v));
    }

    private static Integer strength(Value v) {
        return switch (v) {
            case null -> null;
            case ValueImpl.BoolImpl b -> b.isTrue() ? 1 : 0;
            case ValueImpl.IndependentImpl i -> i.isIndependent() ? 2 : i.isAtLeastIndependentHc() ? 1 : 0;
            case ValueImpl.ImmutableImpl i -> i.isImmutable() ? 3 : i.isAtLeastImmutableHC() ? 2
                    : i.isFinalFields() ? 1 : 0;
            default -> null;
        };
    }
}
