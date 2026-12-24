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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
 * a certified run is the same with the step on or off, and so is one that was cut and certified later (#300).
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

    // TestAbstractMethodLoopThroughCopy's: the first round needs five passes, the later ones three
    @Language("java")
    private static final String SLOW = """
            package PKG;
            public class X {
                static abstract class Zone { abstract int offset(long t); }
                static abstract class Chrono {
                    abstract Zone getZone();
                    abstract Chrono withZone(Zone z);
                }
                static abstract class Assembled extends Chrono {
                    private final Chrono base;
                    Assembled(Chrono base) { this.base = base; }
                    protected final Chrono getBase() { return base; }
                    Zone getZone() { return base.getZone(); }
                }
                static final class Plain extends Chrono {
                    private final Zone zone;
                    Plain(Zone zone) { this.zone = zone; }
                    Zone getZone() { return zone; }
                    Chrono withZone(Zone z) { if (z == zone) return this; return new Plain(z); }
                }
                static final class Instant {
                    private final long millis;
                    private final Chrono chrono;
                    Instant(long m, Chrono c) { millis = m; chrono = c; }
                    MutInstant toMutable() { return new MutInstant(millis, chrono); }
                }
                static final class MutInstant {
                    private long millis;
                    private Chrono chrono;
                    MutInstant(long m, Chrono c) { millis = m; chrono = c; }
                    void setZone(Zone z) { chrono = chrono.withZone(z); }
                    Instant toInstant() { return new Instant(millis, chrono); }
                }
                static final class Limit extends Assembled {
                    private final Instant lower;
                    Limit(Chrono base, Instant lower) { super(base); this.lower = lower; }
                    Chrono withZone(Zone z) {
                        if (z == getZone()) return this;
                        Instant low = lower;
                        if (low != null) { MutInstant m = low.toMutable(); m.setZone(z); low = m.toInstant(); }
                        return new Limit(getBase().withZone(z), low);
                    }
                }
                static final class User {
                    private final Chrono c;
                    User(Chrono c) { this.c = c; }
                    Chrono use(Zone z) { return c.withZone(z); }
                }
            }
            """;

    /*
     #300: cut in its first round, certified in a later one. The verdicts are those of the run that was never cut; they
     were all weakened. A cap so small that every round is cut still weakens. Gate KEEPITERATIONCUT: the old rule.
     */
    @Test
    public void certifiedAfterACut() {
        for (boolean reachability : new boolean[]{true, false}) {
            Map<String, Integer> full = run("b.full" + reachability, 100, 0, true, SLOW, reachability);
            for (int cap : reachability ? new int[]{3, 4, 5} : new int[]{4, 5}) {
                assertEquals(full, run("b.cap" + cap + reachability, cap, 0, true, SLOW, reachability),
                        "maxIterations " + cap + ", reachability " + reachability);
            }
            // with reachability, two passes certify after the first clear (#285, rederiveTypesFirst); one never does
            int never = reachability ? 1 : 2;
            Map<String, Integer> alwaysCut = run("b.cap2" + reachability, never, 0, true, SLOW, reachability);
            assertNotEquals(full, alwaysCut);
            full.forEach((k, v) -> assertTrue(v == null || alwaysCut.get(k) <= v, k));
        }
    }

    // TestCycleThroughAbstractVisitor's: its second reachability round upgrades six verdicts and lowers none
    @Language("java")
    private static final String UPGRADES = """
            package PKG;
            public class X {
                static abstract class Expression { abstract void to(Builder qb); }
                static final class Builder {
                    private final StringBuilder sb = new StringBuilder();
                    Builder append(Expression expr) { expr.to(this); return this; }
                    Builder append(String s) { sb.append(s); return this; }
                }
                static final class EqOp extends Expression {
                    private final Expression left;
                    private final Expression right;
                    EqOp(Expression left, Expression right) { this.left = left; this.right = right; }
                    @Override void to(Builder qb) { qb.append(left); qb.append("="); qb.append(right); }
                }
                static final class IsNull extends Expression {
                    private final Expression e;
                    IsNull(Expression e) { this.e = e; }
                    @Override void to(Builder qb) { qb.append(e).append(" IS NULL"); }
                }
            }
            """;

    /*
     #210: the last allowed reachability round has only upgrades. It leaves them out, and the run is not weakened: on
     trino one element still moving in round 10 cost every verdict of the program. Gate NOLASTROUNDHOLD: the old rule.
     */
    @Test
    public void lastRoundOnlyUpgrades() {
        Map<String, Integer> full = run("c.full", 30, 0, true, UPGRADES, true);
        for (int maxIterations : new int[]{30, 3}) { // 3: the first round is cut by the iteration cap as well
            Map<String, Integer> two = run("c.two" + maxIterations, maxIterations, 2, true, UPGRADES, true);
            List<String> weaker = new ArrayList<>();
            full.forEach((k, v) -> {
                if (v == null) return;
                assertTrue(two.get(k) != null && two.get(k) <= v, k);
                if (two.get(k) < v) weaker.add(k);
            });
            assertEquals(List.of("X.EqOp.<init>/2:0 unmodified", "X.EqOp.<init>/2:1 unmodified",
                    "X.EqOp.left unmodified", "X.EqOp.right unmodified", "X.IsNull.<init>/1:0 unmodified",
                    "X.IsNull.e unmodified"), weaker, "maxIterations " + maxIterations);
        }
    }

    @Test
    public void certifiedRunUnchanged() {
        assertEquals(run("a.off", 30, 0, false), run("a.on", 30, 0, true));
    }

    // per verdict: its strength, higher is stronger; null when undecided
    private Map<String, Integer> run(String pkg, int maxIterations, int reachabilityRounds, boolean finish) {
        return run(pkg, maxIterations, reachabilityRounds, finish, INPUT, true);
    }

    private Map<String, Integer> run(String pkg, int maxIterations, int reachabilityRounds, boolean finish,
                                     String input, boolean reachability) {
        TypeInfo X = javaInspector.parse(pkg + ".X", input.replace("PKG", pkg));
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(maxIterations).setMaxReachabilityRounds(reachabilityRounds)
                .setModificationViaReachability(reachability).setFinishPessimistically(finish).build()).analyze(ao);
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
