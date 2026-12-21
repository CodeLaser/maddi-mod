package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.HashMap;
import java.util.Map;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/**
 * CodeLaser/maddi-mod#212, opt-out gates NORESPELLSCOPE and KEEPCALLRESULTFACES. A field of a call's result ('current.get()
 * .collector', 'c.get().sb') or of a local ('k.sb' after 'Cond k = c.get()') is no variable a caller can name. It is
 * spelled through the one variable its scope is assigned from ('X.current.§t', 'c.§v'), in the links and in the
 * modified set, so that each form below has the summary of its twin through a local. Each pair is pinned side by side.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class TestScopeRespelled extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            import java.util.concurrent.atomic.AtomicReference;
            public class X {
                static class Collector { final List<String> names = new ArrayList<>(); }
                static class Ctx { Collector collector; }
                static class Node { List<Node> kids = new ArrayList<>(); Collector c; }
                static class Cond { StringBuilder sb; }
                private static final ThreadLocal<Ctx> current = new ThreadLocal<>();
                public static void startLocal(Collector c) { Ctx ctx = current.get(); ctx.collector = c; }
                public static void startDirect(Collector c) { current.get().collector = c; }
                public static Collector getDirect() { return current.get().collector; }
                static void setKidLocal(Node n, Collector c) { Node k = n.kids.get(0); k.c = c; }
                static void setKid(Node n, Collector c) { n.kids.get(0).c = c; }
                void refFieldLocal(AtomicReference<StringBuilder> d, AtomicReference<Cond> c) {
                    Cond k = c.get();
                    d.set(k.sb);
                    d.get().append("x");
                }
                void refFieldDeep(AtomicReference<StringBuilder> d, AtomicReference<Cond> c) {
                    d.set(c.get().sb);
                    d.get().append("x");
                }
            }
            """;

    private Map<String, String> cache;

    private String mlv(String name) {
        if (cache == null) {
            TypeInfo x = javaInspector.parse("a.b.X", INPUT);
            new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(x);
            LinkComputerImpl lc = new LinkComputerImpl(javaInspector);
            cache = new HashMap<>();
            x.recursiveSubTypeStream().flatMap(TypeInfo::constructorAndMethodStream).forEach(m -> {
                var mlv = lc.doMethod(m);
                cache.put(m.name(), (mlv + "  MOD[" + mlv.sortedModifiedString() + "]")
                        .replaceAll("a\\.b\\.X\\.[a-zA-Z]+\\([^)]*\\):", ""));
            });
        }
        return cache.get(name);
    }

    // the default, or one of the opt-outs (NORESPELLSCOPE implies KEEPCALLRESULTFACES); KEEPCALLRESULTFACES alone is not
    // pinned
    private static final boolean ON = WriteLinksAndModification.RESPELL_SCOPE && System.getenv("KEEPCALLRESULTFACES") == null;

    @org.junit.jupiter.api.BeforeEach
    public void onlyPinnedArms() {
        org.junit.jupiter.api.Assumptions.assumeTrue(ON || !WriteLinksAndModification.RESPELL_SCOPE);
    }

    @Test
    public void threadLocalContent() {
        assertEquals("[0:c→X.current*.§t.collector] --> -  MOD[a.b.X.current]", mlv("startLocal"));
        assertEquals(ON ? "[0:c→X.current*.§t.collector] --> -  MOD[a.b.X.current]"
                : "[0:c→X.current.get()@11-51.collector] --> -  MOD[a.b.X.current]", mlv("startDirect"));
        assertEquals(ON ? "[] --> getDirect←X.current.§t.collector  MOD[]"
                : "[] --> getDirect←X.current.get()@12-50.collector,getDirect≺X.current,getDirect≺X.current.§t  MOD[]",
                mlv("getDirect"));
    }

    @Test
    public void elementOfACallResult() {
        // an element is no value the result is assigned from: no spelling, the face leaves the summary
        assertEquals("[0:n.kids*.§es≥1:c, 1:c≤0:n.kids*.§es] --> -  MOD[0:n, n.kids]", mlv("setKidLocal"));
        assertEquals(ON ? "[0:n.kids*.§es≥1:c, 1:c≤0:n.kids*.§es] --> -  MOD[0:n, n.kids]"
                : "[0:n.kids*.§es≥n.kids.get(0)@14-47.c,0:n.kids*.§es≥1:c, 1:c→n.kids.get(0)@14-47.c,1:c≤0:n.kids*.§es] --> -"
                  + "  MOD[0:n, n.kids]", mlv("setKid"));
    }

    @Test
    public void contentOfAHolderModified() {
        // the StringBuilder in Cond.sb is appended to: 'c.§v.sb' is modified, through a local or not
        // (the call's own face stays in the modified set: a face of a call result that is an element has no spelling,
        // and only its name carries the modification of the element's field)
        String links = "0:d*≈1:c*,0:d*≈1:c*.§v,0:d*.§v≺1:c*,0:d*.§v≺1:c*.§v, 1:c*≈0:d*,1:c*≻0:d*.§v,1:c*.§v≈0:d*,"
                       + "1:c*.§v≻0:d*.§v";
        assertEquals("[" + links + "] --> -  MOD[0:d, 1:c" + (ON ? ", c.§v.sb]" : "]"), mlv("refFieldLocal"));
        assertEquals(ON ? "[0:d*≈1:c*,0:d*≈1:c*.§v,0:d*.§v←1:c.§v.sb*,0:d*.§v≺1:c*,0:d*.§v≺1:c*.§v, 1:c*≈0:d*,"
                          + "1:c*≻0:d*.§v,1:c*.§v≈0:d*,1:c*.§v≻0:d*.§v] --> -  MOD[0:d, 1:c, c.get().sb, c.§v.sb]"
                : "[0:d*≈1:c*,0:d*≈1:c*.§v,0:d*.§v←c.get()@21-15.sb*,0:d*.§v≺1:c*,0:d*.§v≺1:c*.§v, 1:c*≻c.get()@21-15.sb*,"
                  + "1:c*≈0:d*,1:c*≻0:d*.§v,1:c*.§v≻c.get()@21-15.sb*,1:c*.§v≈0:d*,1:c*.§v≻0:d*.§v] --> -"
                  + "  MOD[0:d, 1:c, c.get().sb]", mlv("refFieldDeep"));
    }
}
