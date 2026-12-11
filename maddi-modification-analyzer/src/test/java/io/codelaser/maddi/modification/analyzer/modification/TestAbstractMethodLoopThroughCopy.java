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
 * Nothing in this fixture modifies anything: every {@code withZone} returns {@code this} or a new object, and
 * {@code MutInstant.setZone} only reassigns its own field ({@code chrono = chrono.withZone(z)}), so it modifies the
 * {@code MutInstant} but not the {@code Chrono} it held. {@code Limit.withZone} modifies only a fresh copy
 * ({@code m}), never {@code this}.
 * <p>
 * KNOWN BUG, the tests are disabled until it is fixed (they fail in both modes, with and without
 * modification reachability): the analysis computes every {@code withZone} except {@code Plain}'s modifying, and with them
 * their caller {@code User.use}. The methods form a loop: the abstract {@code Chrono.withZone} is decided from its
 * implementations, {@code Limit.withZone} calls {@code MutInstant.setZone} on a copy that holds the same
 * {@code Chrono} object as {@code this.lower}, and {@code setZone} calls the abstract {@code Chrono.withZone} again.
 * A method not yet decided counts as modifying, and around this loop that first guess confirms itself. Without
 * {@code Limit} the same classes are all computed non-modifying. Neither {@code NODISPATCHUNION=1} nor
 * {@code @NotModified} on the abstract method repairs the callers.
 * <p>
 * Two loops, it turned out. {@code Assembled.getZone()} is a decorator of the abstract {@code Chrono.getZone()}
 * (TestDecoratorModification). The other is #224: {@code m.setZone(z)} modifies the copy {@code m} legitimately (it
 * assigns {@code m.chrono}), and {@code m.chrono}'s object only because of the pessimistic {@code Chrono.withZone};
 * that object is {@code this.lower.chrono}. Two changes resolve it. The causes of a modification follow the modified
 * variable through calls and links (Util.VARIABLE_CAUSES, gate NOVARIABLECAUSES), so that {@code Limit.withZone}
 * modifies its receiver only through the union and the abstract fold leaves it out. And the copy's own assignment no
 * longer reaches {@code lower} through {@code this.lower ≈ m} (WriteLinksAndModification.slotOnlyShares, gate
 * NOSLOTONLYSHARES; TestCopyModification). Either gate brings the bug back. The reachability pass does not have the
 * second change.
 * <p>
 * Found in joda-time 2.15.0: {@code LimitChronology.withZone} copies its limits with {@code toMutableDateTime()} and
 * calls {@code setZoneRetainFields}, which calls {@code Chronology.withZone}. Through the loop
 * {@code Chronology.withZone} is computed modifying, and so are {@code DateTime.withZone} and every other method
 * that changes a date's zone.
 */
public class TestAbstractMethodLoopThroughCopy extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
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

    @Test
    public void defaultMode() {
        run(false);
    }

    @Disabled("KNOWN GAP (#224): the reachability pass does not have the narrowing of x ≈ y for a copy modified in its own fields (WriteLinksAndModification.slotOnlyShares); the default mode does")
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
        for (String[] tm : new String[][]{{"Chrono", "withZone"}, {"Plain", "withZone"}, {"Limit", "withZone"},
                {"MutInstant", "setZone"}, {"User", "use"}}) {
            boolean nm = X.findSubType(tm[0]).findUniqueMethod(tm[1], 1).isNonModifying();
            sb.append(tm[0]).append('.').append(tm[1]).append('=').append(nm ? "NM" : "M").append(' ');
        }
        // what the source says: only MutInstant.setZone modifies (its receiver); the other four are non-modifying.
        // Today the analysis computes Chrono.withZone=M Limit.withZone=M User.use=M: the bug.
        assertEquals("Chrono.withZone=NM Plain.withZone=NM Limit.withZone=NM MutInstant.setZone=M User.use=NM ",
                sb.toString(), "per method, NonModifying or Modifying. Expected: what the source code does. Actual: what the analysis computes, modReach=" + modificationViaReachability);
    }
}
