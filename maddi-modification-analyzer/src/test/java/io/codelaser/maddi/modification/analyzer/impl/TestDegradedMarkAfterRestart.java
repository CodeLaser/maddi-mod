package io.codelaser.maddi.modification.analyzer.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.intellij.lang.annotations.Language;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.link.impl.LinkComputerImpl;

/**
 * CodeLaser/maddi-mod#210: a method that hit the work ceiling in a pass before the restart, and whose computation
 * completes from the restart on, is no longer marked as degraded; one that hits it again is, and so is one that was
 * marked before the first pass (prepwork could not finish its type).
 */
public class TestDegradedMarkAfterRestart extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            public class X {
                int count;
                int even(int n) { return n == 0 ? count : odd(n - 1); }
                int odd(int n) { return n == 0 ? 0 : even(n - 1); }
                int single(int n) { return n + count; }
            }
            """;

    @AfterEach
    public void reset() {
        LinkComputerImpl.DEGRADE_FOR_TESTING = null;
    }

    private MethodInfo even;
    private MethodInfo odd;
    private MethodInfo single;
    private List<Info> order;

    private SingleIterationAnalyzerImpl prepare() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        order = prepWork(X);
        even = X.findUniqueMethod("even", 1);
        odd = X.findUniqueMethod("odd", 1);
        single = X.findUniqueMethod("single", 1);
        SingleIterationAnalyzerImpl analyzer = new SingleIterationAnalyzerImpl(javaInspector,
                new IteratingAnalyzerImpl.ConfigurationBuilder().setGuardContracts(false).build());
        analyzer.setCallCycles(Map.of(even, 0, odd, 0));
        analyzer.setCallOrder(new CallCycles.Order(List.of(List.of(even, odd), List.of(single)),
                Map.of(even, Set.of(odd), odd, Set.of(even), single, Set.of())));
        return analyzer;
    }

    private String marks() {
        StringBuilder sb = new StringBuilder();
        for (MethodInfo m : List.of(even, odd, single)) {
            if (m.analysis().getOrDefault(PropertyImpl.DEGRADED_ANALYSIS_METHOD, ValueImpl.BoolImpl.FALSE).isTrue()) {
                sb.append(m.name()).append(' ');
            }
        }
        return sb.toString().trim();
    }

    @DisplayName("the mark follows the last computation, from the restart on")
    @Test
    public void ceiling() {
        SingleIterationAnalyzerImpl analyzer = prepare();
        LinkComputerImpl.DEGRADE_FOR_TESTING = m -> m == even || m == odd || m == single;
        analyzer.go(order);
        assertEquals("even odd single", marks());

        LinkComputerImpl.DEGRADE_FOR_TESTING = m -> m == odd;
        analyzer.restartCallCycles();
        assertEquals("odd single", marks(), "even completed, odd did not, single is not part of the restart");

        analyzer.go(order, false, false);
        assertEquals("odd", marks(), "the pass after the restart computes single again");
    }

    @DisplayName("a method marked before the first pass stays marked")
    @Test
    public void markedByPrepwork() {
        SingleIterationAnalyzerImpl analyzer = prepare();
        even.analysis().set(PropertyImpl.DEGRADED_ANALYSIS_METHOD, ValueImpl.BoolImpl.TRUE);
        analyzer.go(order);
        analyzer.restartCallCycles();
        assertEquals("even", marks());
    }
}
