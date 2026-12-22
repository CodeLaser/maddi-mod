package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/**
 * CodeLaser/maddi-mod#292: a value read through an element of a parameter array, stored in a field inside a sub-block
 * of the method's last statement. The summary reads the parameters in that statement, whose links are the merge of
 * those of its sub-blocks: a link dropped there as redundant was gone. Opt-out NOINNERLAST=1.
 */
public class TestStoreInBranch extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            class X {
                static class S { int[] d = new int[3]; }
                static class M { S[][] e = new S[3][]; S get(int k) { S[] a = e[0]; return a[k]; } }
                private final Map<String, S> phi = new HashMap<>();
                void noBranch(M[] ms, String k, int c) { M m = ms[0]; S v = m.get(1); phi.put(k, v); }
                void notLast(M[] ms, String k, int c) { M m = ms[0]; S v = m.get(1); if (c == 0) { phi.put(k, v); } System.out.println(k); }
                void earlyReturn(M[] ms, String k, int c) { M m = ms[0]; S v = m.get(1); if (c == 0) { phi.put(k, v); return; } System.out.println(k); }
                void branch(M[] ms, String k, int c) { M m = ms[0]; S v = m.get(1); if (c == 0) { phi.put(k, v); } }
                void orElse(M[] ms, String k, int c) { M m = ms[0]; S v = m.get(1); if (c == 0) { phi.clear(); } else { phi.put(k, v); } }
                void nested(M[] ms, String k, int c) { M m = ms[0]; S v = m.get(1); if (c == 0) { if (k != null) { phi.put(k, v); } } }
                void notLastInBranch(M[] ms, String k, int c) { M m = ms[0]; S v = m.get(1); if (c == 0) { phi.put(k, v); System.out.println(k); } }
                void loop(M[] ms, String k, int c) { M m = ms[0]; S v = m.get(1); while (c == 0) { phi.put(k, v); } }
                void tryFinally(M[] ms, String k, int c) { M m = ms[0]; S v = m.get(1); try { phi.put(k, v); } finally { System.out.println(k); } }
                void switchCase(M[] ms, String k, int c) { M m = ms[0]; S v = m.get(1); switch (c) { case 1: phi.put(k, v); break; default: phi.clear(); } }
                void inSynchronized(M[] ms, String k, int c) { M m = ms[0]; S v = m.get(1); synchronized (this) { phi.put(k, v); } }
            }
            """;

    @DisplayName("the parameter's link to the field survives the sub-block")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        new LinkComputerImpl(javaInspector).doPrimaryType(X);
        List<String> withoutLink = X.methods().stream()
                .filter(m -> !m.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                        MethodLinkedVariablesImpl.class).toString().contains("0:ms[0].e~this.phi*.§<$$>s[-2]"))
                .map(MethodInfo::name).toList();
        assertEquals(List.of(), withoutLink);
    }
}
