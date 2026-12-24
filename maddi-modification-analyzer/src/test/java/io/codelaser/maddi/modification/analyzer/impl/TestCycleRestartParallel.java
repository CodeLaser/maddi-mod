package io.codelaser.maddi.modification.analyzer.impl;

import static io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.METHOD_LINKS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl;

/**
 * The restart computes the methods of one call cycle in parallel, round by round: every method reads the summaries of
 * the round before, so the result is that of one method after the other (#210).
 */
public class TestCycleRestartParallel extends CommonTest {
    private static final int N = 12;

    // m0 -> m1 -> ... -> m11 -> m0; a parameter reaches the result, or a field, some calls further on
    private static String input() {
        StringBuilder sb = new StringBuilder("""
                package a.b;
                import java.util.List;
                public class X {
                    List<String> kept;
                """);
        for (int i = 0; i < N; i++) {
            String next = "m" + (i + 1) % N;
            sb.append("    List<String> m").append(i).append("(int n, List<String> a, List<String> b) {\n")
                    .append(i % 5 == 4 ? "        if (n == 3) kept = b;\n" : "")
                    .append(i % 4 == 3 ? "        if (n == 2) a.add(\"x\");\n" : "")
                    .append("        return n == 0 ? ").append(i % 3 == 0 ? "a" : "b").append(" : ").append(next)
                    .append(i % 2 == 0 ? "(n - 1, b, a);\n    }\n" : "(n - 1, a, b);\n    }\n");
        }
        return sb.append("}\n").toString();
    }

    @DisplayName("a cycle's methods in parallel give the summaries of one after the other")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", input());
        List<Info> order = prepWork(X);
        List<MethodInfo> methods = X.methods();
        assertEquals(N, methods.size());
        SingleIterationAnalyzerImpl analyzer = new SingleIterationAnalyzerImpl(javaInspector,
                new IteratingAnalyzerImpl.ConfigurationBuilder().build());
        analyzer.setCallCycles(methods.stream().collect(Collectors.toMap(m -> m, _ -> 0)));
        Map<MethodInfo, Set<MethodInfo>> calls = new HashMap<>();
        for (int i = 0; i < N; i++) {
            calls.put(X.findUniqueMethod("m" + i, 3), Set.of(X.findUniqueMethod("m" + (i + 1) % N, 3)));
        }
        analyzer.setCallOrder(new CallCycles.Order(List.of(methods), calls));
        analyzer.go(order);
        boolean before = SingleIterationAnalyzerImpl.sequentialCycleRounds;
        try {
            SingleIterationAnalyzerImpl.sequentialCycleRounds = true;
            Map<String, String> sequential = restart(analyzer, methods);
            assertTrue(new HashSet<>(sequential.values()).size() > 1, sequential.toString());
            SingleIterationAnalyzerImpl.sequentialCycleRounds = false;
            for (int i = 0; i < 20; i++) assertEquals(sequential, restart(analyzer, methods));
        } finally {
            SingleIterationAnalyzerImpl.sequentialCycleRounds = before;
        }
    }

    private static Map<String, String> restart(SingleIterationAnalyzerImpl analyzer, List<MethodInfo> methods) {
        int computed = analyzer.restartCallCycles();
        assertTrue(computed >= 2 * N, "at least two rounds: " + computed);
        Map<String, String> result = new TreeMap<>();
        methods.forEach(m -> result.put(m.name(), String.valueOf(m.analysis().getOrNull(METHOD_LINKS,
                MethodLinkedVariablesImpl.class))));
        return result;
    }
}
