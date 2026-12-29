package io.codelaser.maddi.modification.analyzer.shadow;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.analyzer.impl.ModAnalyzerForTesting;
import io.codelaser.maddi.modification.analyzer.impl.SingleIterationAnalyzerImpl;

/**
 * PLAN-modification-reachability phase 1: validate the shadow pass. Two obligations:
 * (1) on the known frozen-saturation case (the deep capture chain of TestDeepCaptureChain), the
 * shadow must flag exactly the prematurely frozen TRUEs as divergences — and nothing else;
 * (2) on correctly-analyzed code (the functional-capture shapes), the shadow must agree with the
 * frozen properties in both directions.
 * <p>
 * P3 (primitive seeding, docs/design/handoff-verification-residue.md §7.5): reverse divergences are no
 * longer categorically "a bug in the pass" — with summary-fold seeding gone, they are the class
 * of frozen pessimism the cutover repairs (recursion through abstract declarations, stale early-
 * iteration conservatism the monotone write discipline cannot revisit). Each pinned reverse below
 * is individually justified.
 */
public class TestShadowModificationPass extends CommonTest {

    private ModAnalyzerForTesting trackingAnalyzer() {
        // LINKED_VARIABLES_ARGUMENTS (E1's food) is only written under trackObjectCreations
        return new SingleIterationAnalyzerImpl(javaInspector,
                new IteratingAnalyzerImpl.ConfigurationBuilder().setTrackObjectCreations(true).build());
    }

    @Language("java")
    private static final String DEEP_CHAIN = """
            package a.b;
            import java.util.List;
            class X {
                static class FC1 { List<Integer> f; FC1(List<Integer> in) { this.f = in; } void pass() { new FC2(this.f).pass(); } }
                static class FC2 { List<Integer> f; FC2(List<Integer> in) { this.f = in; } void pass() { new FC3(this.f).pass(); } }
                static class FC3 { List<Integer> f; FC3(List<Integer> in) { this.f = in; } void pass() { new FC4(this.f).pass(); } }
                static class FC4 { List<Integer> f; FC4(List<Integer> in) { this.f = in; } void pass() { new FC5(this.f).pass(); } }
                static class FC5 { List<Integer> f; FC5(List<Integer> in) { this.f = in; } void pass() { SINK.receive(this.f); } }
                static class SINK { static void receive(List<Integer> r) { r.removeFirst(); } }
            }
            """;

    @DisplayName("shadow flags exactly the frozen-TRUE downgrades of the deep capture chain")
    @Test
    public void testDeepChain() {
        TypeInfo X = javaInspector.parse("a.b.X", DEEP_CHAIN);
        List<Info> ao = prepWork(X);
        ModAnalyzerForTesting analyzer = trackingAnalyzer();
        analyzer.go(ao, 7);

        ShadowModificationPass.Report report = new ShadowModificationPass().go(ao);
        System.out.println("SHADOW " + report.summary());
        report.divergences().forEach(d -> System.out.println("SHADOW DIV " + d + " || " + report.explain(d.info())));
        report.reverseDivergences().forEach(d -> System.out.println("SHADOW REV " + d));

        assertEquals(List.of(), report.reverseDivergences(), "reverse divergences are shadow-pass bugs");
        assertEquals(0, report.callSitesWithoutArgumentLinks());
        // the frozen saturation boundary under trackObjectCreations used to sit here: only FC5 (adjacent to the
        // sink) was decided, FC1..FC4 froze TRUE, and the shadow flagged each level's constructor parameter, field and
        // pass(). The cause was a summary bug: pass() has no parameters and returns void, so its summary (no links,
        // modified: this, this.f) counted as empty, and its modifications never reached the caller's receiver.
        // Carried over (CodeLaser/maddi-mod#150, gate NOMODIFIEDONLYSUMMARY), the fixpoint decides every level
        // modified itself, and the shadow agrees in both directions.
        assertEquals(List.of(), report.sortedDivergenceStrings());
    }

    @Language("java")
    private static final String FUNCTIONAL = """
            package a.b;
            class X {
                interface Op { int apply(String s); }
                int j;
                int go(String in) {
                    return run(in, t -> { j = t.length(); return j; });
                }
                int run(String s, Op op) {
                    return op.apply(s);
                }
            }
            """;

    @DisplayName("shadow agrees with the frozen properties on the functional-capture shape")
    @Test
    public void testFunctional() {
        TypeInfo X = javaInspector.parse("a.b.X", FUNCTIONAL);
        List<Info> ao = prepWork(X);
        ModAnalyzerForTesting analyzer = trackingAnalyzer();
        analyzer.go(ao);

        ShadowModificationPass.Report report = new ShadowModificationPass().go(ao);
        System.out.println("SHADOW " + report.summary());
        report.divergences().forEach(d -> System.out.println("SHADOW DIV " + d + " || " + report.explain(d.info())));
        report.reverseDivergences().forEach(d -> System.out.println("SHADOW REV " + d));

        assertEquals(List.of(), report.reverseDivergences(), "reverse divergences are shadow-pass bugs");
        assertEquals(List.of(), report.sortedDivergenceStrings(),
                "correctly-analyzed code must diff clean");
    }

    @Language("java")
    private static final String BUILDER_CALLBACK = """
            package a.b;
            import java.util.HashSet;
            import java.util.Set;
            public class X {
                @FunctionalInterface
                public interface ThrowingFunction {
                    void apply(TryData o) throws Throwable;
                }
                public interface TryData {
                    ThrowingFunction throwingFunction();
                }
                public static class TryDataImpl implements TryData {
                    private final ThrowingFunction throwingFunction;
                    public TryDataImpl(ThrowingFunction throwingFunction) {
                        this.throwingFunction = throwingFunction;
                    }
                    @Override
                    public ThrowingFunction throwingFunction() {
                        return throwingFunction;
                    }
                }
                public static void run(TryData td) {
                    try {
                        td.throwingFunction().apply(td);
                    } catch (Throwable e) {
                        throw new UnsupportedOperationException();
                    }
                }
                public static void outer(TryData td) {
                    run(td);
                }
                private Set<Integer> someSet = new HashSet<>();
                public void method() {
                    TryData td = new TryDataImpl(this::methodBody);
                    outer(td);
                }
                private void methodBody(TryData tryData) {
                    this.someSet.add(5);
                }
            }
            """;

    @DisplayName("shadow agrees on the forwarding-hop callback shape (E7 via creation-site seeds)")
    @Test
    public void testBuilderCallback() {
        TypeInfo X = javaInspector.parse("a.b.X", BUILDER_CALLBACK);
        List<Info> ao = prepWork(X);
        ModAnalyzerForTesting analyzer = trackingAnalyzer();
        analyzer.go(ao, 7);

        ShadowModificationPass.Report report = new ShadowModificationPass().go(ao);
        System.out.println("SHADOW " + report.summary());
        report.divergences().forEach(d -> System.out.println("SHADOW DIV " + d + " || " + report.explain(d.info())));
        report.reverseDivergences().forEach(d -> System.out.println("SHADOW REV " + d));

        // Re-pinned 2026-09-24, when type independence stopped being written as INDEPENDENT while a type's own
        // members were undecided (TestIndependenceNotWrittenWhileUndecided). Before, TryData/TryDataImpl were frozen
        // @Independent -- wrong, throwingFunction() hands out the stored lambda -- and run:td / outer:td kept a
        // stale FALSE written while apply was undecided: two reverses. Now TryData is @Dependent, run:td / outer:td
        // agree, and the staleness sits one level over: run's summary still lists the CALLEE's parameter
        // ThrowingFunction.apply:0:o as modified (written while apply was undecided), while apply:0 aggregates
        // unmodified=TRUE from its sole implementation (methodBody never touches tryData). The pass seeds another
        // method's parameter from a caller's summary by design (seedVariable), so the stale entry showed as one
        // divergence. apply:0:o is genuinely unmodified. Since a callee's own parameter no longer enters its
        // caller's set (gate NOFOREIGNPARAMETER), run's summary does not hold it, and the pass agrees.
        // 2026-12-29, CodeLaser/maddi-mod#141: calling the function that TryDataImpl holds in a final field does not modify
        // the TryDataImpl. Only the pass has this rule, the fixpoint does not.
        assertEquals("[nonModifyingMethod a.b.X.TryDataImpl.<init>(a.b.X.ThrowingFunction)]",
                report.reverseDivergences().stream().map(Object::toString).toList().toString());
        assertEquals(List.of(), report.sortedDivergenceStrings());
    }
}
