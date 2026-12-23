package io.codelaser.maddi.modification.analyzer.impl;

import static io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.METHOD_LINKS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.intellij.lang.annotations.Language;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;

/**
 * The restart of the call cycles is as tolerant of a failing method as a pass: the method is reported, and the rest of
 * the analysis goes on. A NullPointerException in one method's links ended the analysis of trino in the restart, where
 * the passes before it had isolated the same failure.
 */
public class TestFailureInCycleRestart extends CommonTest {

    @Language("java")
    private static final String GOOD = """
            package a.b;
            public class Good {
                int count;
                int even(int n) { return n == 0 ? count : odd(n - 1); }
                int odd(int n) { return n == 0 ? 0 : even(n - 1); }
            }
            """;

    @Language("java")
    private static final String BAD = """
            package a.b;
            public class Bad {
                int count;
                int even(int n) { int m = n - 1; return n == 0 ? count : odd(m); }
                int odd(int n) { int m = n - 1; return n == 0 ? 0 : even(m); }
            }
            """;

    private MethodInfo badEven;
    private MethodInfo goodEven;

    private SingleIterationAnalyzerImpl prepare(boolean faultTolerant) {
        TypeInfo good = javaInspector.parse("a.b.Good", GOOD);
        List<Info> order = prepWork(good);
        TypeInfo bad = javaInspector.parse("a.b.Bad", BAD);
        // not prepped, but marked as if it was: linking its statements fails (as in TestFaultIsolation)
        bad.methods().forEach(m -> m.analysis().set(VariableDataImpl.VARIABLE_DATA,
                new VariableDataImpl.Builder().build()));
        badEven = bad.findUniqueMethod("even", 1);
        goodEven = good.findUniqueMethod("even", 1);
        MethodInfo badOdd = bad.findUniqueMethod("odd", 1);
        MethodInfo goodOdd = good.findUniqueMethod("odd", 1);
        SingleIterationAnalyzerImpl analyzer = new SingleIterationAnalyzerImpl(javaInspector,
                new IteratingAnalyzerImpl.ConfigurationBuilder().setFaultTolerant(faultTolerant)
                        .setGuardContracts(false).build());
        analyzer.setCallCycles(Map.of(badEven, 0, badOdd, 0, goodEven, 1, goodOdd, 1));
        analyzer.setCallOrder(new CallCycles.Order(List.of(List.of(badEven, badOdd), List.of(goodEven, goodOdd)),
                Map.of(badEven, Set.of(badOdd), badOdd, Set.of(badEven), goodEven, Set.of(goodOdd),
                        goodOdd, Set.of(goodEven))));
        analyzer.go(order); // the good type only: the restart is the first to meet the bad methods
        return analyzer;
    }

    @DisplayName("fault-tolerant: the failing cycle is reported, the other one restarts")
    @Test
    public void isolated() {
        SingleIterationAnalyzerImpl analyzer = prepare(true);
        analyzer.restartCallCycles();
        assertTrue(badEven.analysis().getOrDefault(PropertyImpl.DEGRADED_ANALYSIS_METHOD, ValueImpl.BoolImpl.FALSE)
                .isTrue());
        assertTrue(badEven.analysis().haveAnalyzedValueFor(METHOD_LINKS), "its shallow summary");
        assertEquals(2, analyzer.messages().stream().filter(m -> m.level().isError()).count(), "once per method");
        assertTrue(goodEven.analysis().haveAnalyzedValueFor(METHOD_LINKS));
        assertFalse(goodEven.analysis().getOrDefault(PropertyImpl.DEGRADED_ANALYSIS_METHOD, ValueImpl.BoolImpl.FALSE)
                .isTrue());
    }

    @DisplayName("default (fail-fast): the failure ends the run")
    @Test
    public void failFast() {
        SingleIterationAnalyzerImpl analyzer = prepare(false);
        assertThrows(Throwable.class, analyzer::restartCallCycles);
    }
}
