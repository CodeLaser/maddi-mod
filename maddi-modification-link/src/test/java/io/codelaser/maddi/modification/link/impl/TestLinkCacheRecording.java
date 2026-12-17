package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.AnalysisAccessRecorder;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.Util;

/**
 * The link cache (#76, SingleIterationAnalyzerImpl) skips a method whose recorded inputs still hold their values. A
 * computation that reads a slot and then writes another value into it makes its own recording unusable: from 2026-12-11 to
 * 12-16 the comparison of a method's modification causes did that for nearly every method, and nothing noticed.
 */
public class TestLinkCacheRecording extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            class X {
                private final List<String> list = new ArrayList<>();
                int n;
                void add(String s) { list.add(s); }
                void twice(String s) { add(s); add(s); }
                void count(X other, String s) { other.twice(s); ++n; }
                int size() { return list.size(); }
                void even(int i) { if (i > 0) { add("e"); odd(i - 1); } }
                void odd(int i) { if (i > 0) { list.clear(); even(i - 1); } }
                void down(int i) { if (i > 0) { add("x"); down(i - 1); } }
            }
            """;

    @DisplayName("a repeated computation leaves a recording the link cache can use")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        PrepAnalyzer analyzer = new PrepAnalyzer(runtime);
        List<Info> order = analyzer.doPrimaryType(X);
        LinkComputerImpl linkComputer = new LinkComputerImpl(javaInspector);
        // settled: the third round and later compute what is there
        for (int i = 0; i < 3; i++) linkComputer.doPrimaryType(X);

        AnalysisAccessRecorder.arm();
        boolean causes = false;
        for (Info info : order) {
            if (!(info instanceof MethodInfo mi) || mi.isConstructor()) continue;
            AnalysisAccessRecorder.Recording first = AnalysisAccessRecorder.start();
            linkComputer.doMethod(mi);
            AnalysisAccessRecorder.stop(first);
            assertNull(first.unusable(), mi.fullyQualifiedName());
            assertNull(first.firstChange(null), mi.fullyQualifiedName());
            // recomputing a callee to equal values changes nothing for its callers' recordings either
            linkComputer.doMethod(mi);
            assertNull(first.firstChange(null), "after a recomputation of " + mi.fullyQualifiedName());
            causes |= mi.analysis().haveAnalyzedValueFor(Util.MODIFICATION_CAUSES);
        }
        assertFalse(!causes, "no method has modification causes: the test tests nothing");
    }
}
