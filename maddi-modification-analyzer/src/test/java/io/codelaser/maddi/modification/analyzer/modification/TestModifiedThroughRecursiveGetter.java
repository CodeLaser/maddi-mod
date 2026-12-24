package io.codelaser.maddi.modification.analyzer.modification;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl;

/**
 * CodeLaser/maddi-mod#130, #127, fernflower's FinallyProcessor.verifyFinallyEx: what a recursive getter returns
 * ('getBasichead() { return leaf ? (Leaf) this : first.getBasichead(); }') is part of its receiver.
 */
public class TestModifiedThroughRecursiveGetter extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            class X {
                static class Block { final List<String> seq = new ArrayList<>(); List<String> getSeq() { return seq; } }
                static class St {
                    boolean leaf; St first;
                    LeafSt head() { if (leaf) { return (LeafSt) this; } else { return first.head(); } }
                    St top() { return first == null ? this : first.top(); }
                    St getFirst() { return first; }
                }
                static class LeafSt extends St { Block block; Block getBlock() { return block; } }
                static class CatchSt extends St { St handler; St getHandler() { return handler; } }
                static void remove(Block b) { List<String> s = b.getSeq(); s.remove(0); }
                static void direct(LeafSt a) { remove(a.getBlock()); }
                static void viaHandler(CatchSt a) { remove(((LeafSt) a.getHandler()).getBlock()); }
                static void viaHead(St a) { remove(a.head().getBlock()); }
                static void viaHeadLocal(St a) { LeafSt l = a.head(); remove(l.getBlock()); }
                static void viaHandlerHead(CatchSt a) { remove(a.getHandler().head().getBlock()); }
                static void viaTop(St a) { a.top().leaf = true; }
                static void viaHeadField(St a) { remove(a.head().block); }
                static St fresh(St a) { St s = new LeafSt(); s.leaf = a.leaf; return s; }
                static LeafSt pick(St a, LeafSt b) { return a.leaf ? b : new LeafSt(); }
                static void ofFresh(St a) { remove(((LeafSt) fresh(a)).getBlock()); }
                static void ofPickFirst(St a, LeafSt b) { remove(pick(a, b).getBlock()); }
                static void ofPickSecond(LeafSt b, St a) { remove(pick(a, b).getBlock()); }
                static int size(Block b) { return b.getSeq().size(); }
                static int readHead(St a) { return size(a.head().getBlock()); }
                static int read(CatchSt a) { return a.getHandler().head().getBlock().getSeq().size(); }
            }
            """;

    @DisplayName("modified through what a recursive getter returns")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(30)
                .setModificationViaReachability(true).build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        X.methods().forEach(m -> sb.append(m.name()).append('=')
                .append(m.parameters().getFirst().isUnmodified() ? "unmodified" : "modified").append('\n'));
        for (String n : List.of("head", "top")) System.out.println("SUMMARY " + n + " " + X.findSubType("St")
                .findUniqueMethod(n, 0).analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS, MethodLinkedVariablesImpl.class));
        assertEquals("""
                remove=modified
                direct=modified
                viaHandler=modified
                viaHead=modified
                viaHeadLocal=modified
                viaHandlerHead=modified
                viaTop=modified
                viaHeadField=modified
                fresh=unmodified
                pick=unmodified
                ofFresh=unmodified
                ofPickFirst=unmodified
                ofPickSecond=modified
                size=unmodified
                readHead=unmodified
                read=unmodified
                """, sb.toString());
    }
}
