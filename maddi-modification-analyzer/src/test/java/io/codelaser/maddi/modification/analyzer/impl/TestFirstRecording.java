package io.codelaser.maddi.modification.analyzer.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.AnalysisAccessRecorder;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.common.util.TolerantWrite;
import io.codelaser.maddi.modification.link.impl.LinkComputerImpl;
import io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl;

/**
 * CodeLaser/maddi-mod#285: the first computation of a method, which writes everything for the first time, already
 * leaves a recording the link cache can use.
 */
public class TestFirstRecording extends CommonTest {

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
                String first(boolean b) { String s = null; if (b) { s = list.get(0); } return s; }
            }
            """;

    @Test
    public void on() {
        assertEquals(List.of(), notKept(true));
    }

    @Test
    public void off() {
        assertTrue(notKept(false).size() >= 5);
    }

    private List<String> notKept(boolean mergedWrites) {
        boolean before = TolerantWrite.mergedWrites;
        TolerantWrite.mergedWrites = mergedWrites;
        try {
            TypeInfo X = javaInspector.parse("a.b.X", INPUT);
            List<Info> order = prepWork(X);
            LinkComputerImpl linkComputer = new LinkComputerImpl(javaInspector);
            AnalysisAccessRecorder.arm();
            List<String> notKept = new ArrayList<>();
            for (Info info : order) {
                if (!(info instanceof MethodInfo mi) || mi.isConstructor()) continue;
                AnalysisAccessRecorder.Recording recording = AnalysisAccessRecorder.start();
                TolerantWrite.setLatestWins(mi.analysis(), MethodLinkedVariablesImpl.METHOD_LINKS,
                        linkComputer.doMethod(mi), mi);
                AnalysisAccessRecorder.stop(recording);
                String change = recording.firstChange(null);
                if (change != null) notKept.add(mi.name() + " " + change);
            }
            return notKept;
        } finally {
            TolerantWrite.mergedWrites = before;
        }
    }
}
