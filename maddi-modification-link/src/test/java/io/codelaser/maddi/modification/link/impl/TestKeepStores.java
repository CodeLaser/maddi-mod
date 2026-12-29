package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.link.impl.idgraph.IdGraph;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/*
 CodeLaser/maddi-mod#343, opt-out NOKEEPSTORES: what is stored through a local stays known when the local gets another value.
 */
public class TestKeepStores extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            class X {
                static class N { Object value; N next; void set(Object o) { value = o; } }

                static void toNull(N e, Object q) { N r = e; r.value = q; r = null; }
                static void toNew(N e, Object q) { N r = e; r.value = q; r = new N(); }
                static void toOther(N e, Object q, N f) { N r = e; r.value = q; r = f; }
                static void byCall(N e, Object q, N f) { N r = e; r.set(q); r = f; }
                static void inBlock(N e, Object q, N f, boolean b) { N r = e; if (b) { r.value = q; r = f; } }
                static void inPart(N e, Object q, N f) { N r = e.next; r.value = q; r = f; }
                static void below(N e, Object q, N f) { N r = e; r.next.value = q; r = f; }
                static void ternary(N e, Object q, N f, boolean b) { N r = b ? e : f; r.value = q; r = null; }

                static void step(N e, N q, Object o) { N r = e; r.next = q; r = r.next; r.value = o; }
                static Object read(N e, Object q, N f) { N r = e; r.value = q; r = f; return e.value; }
                static N ofNew(N e, Object q) { N r = new N(); N h = r; r.value = q; r = e; return h; }

                static N wrap(N e, Object q, boolean b, boolean c) {
                    N r = e;
                    if (b) { r = new N(); r.next = e; }
                    if (c) { N s = new N(); s.next = r; r = s; }
                    return r;
                }
                static class W extends N { W(N n) { next = n; } }
                static N wrapNew(N e, Object q, boolean b, boolean c) {
                    N r = e;
                    if (b) r = new W(r);
                    if (c) r = new W(r);
                    return r;
                }

                static N pick(N e, Object q, boolean b) { if (b) return e; N n = new N(); n.value = q; return n; }
                static void ofResult(N e, Object q, N f, boolean b) { N r = pick(e, q, b); r = f; }

                static void noStore(N e, Object q, N f) { N r = e; r = f; r.value = q; }
                static void overwritten(N e, Object q, Object p, N f) { N r = e; r.value = q; r.value = p; r = f; }
                static void twoNames(N e, Object q, Object p, N f) { N r = e; e.value = p; r.value = q; r = f; }
            }
            """;

    private final boolean before = IdGraph.KEEP_STORES;

    @AfterEach
    public void reset() {
        IdGraph.KEEP_STORES = before;
    }

    private Map<String, MethodLinkedVariables> links(boolean on) {
        IdGraph.KEEP_STORES = on;
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime).doPrimaryType(X);
        LinkComputer linkComputer = new LinkComputerImpl(javaInspector,
                new LinkComputer.Options.Builder().setRecurse(true).setTrackObjectCreations(true).build());
        Map<String, MethodLinkedVariables> result = new TreeMap<>();
        for (MethodInfo methodInfo : X.methods()) result.put(methodInfo.name(), linkComputer.doMethod(methodInfo));
        return result;
    }

    private static String ofQ(Map<String, MethodLinkedVariables> links, String method) {
        return links.get(method).ofParameters().get(1).toString().replace("*", "");
    }

    private static final String[] STORES = {"toNull", "toNew", "toOther", "byCall", "inBlock", "read"};

    @Test
    public void on() {
        Map<String, MethodLinkedVariables> links = links(true);
        for (String name : STORES) assertEquals("1:q→0:e.value", ofQ(links, name), name);
        assertEquals("1:q→0:e.next.value", ofQ(links, "inPart"));
        assertEquals("1:q→0:e.next.value", ofQ(links, "below"));
        assertTrue(links.get("ofNew").ofReturnValue().toString().contains("ofNew.value←1:q"));
    }

    @Test
    public void modification() {
        // r is q in the end
        assertTrue(modifiesQ(links(true)));
    }

    @Test
    public void nothingMore() {
        Map<String, MethodLinkedVariables> links = links(true);
        assertEquals("1:q→2:f.value", ofQ(links, "noStore"));
        assertEquals("-", ofQ(links, "overwritten"));
        assertEquals("-", ofQ(links, "ofResult"));
        // not covered: r is one of two objects
        assertEquals("-", ofQ(links, "ternary"));
        // not covered: the slot has a value under its other name
        assertEquals("-", ofQ(links, "twoNames"));
    }

    @Test
    public void ofTheNewObjectOnly() {
        Map<String, MethodLinkedVariables> links = links(true);
        for (String name : new String[]{"wrap", "wrapNew"}) {
            String all = links.get(name).toString();
            assertFalse(all.contains("0:e.next←0:e") || all.contains("0:e→0:e.next") || all.contains("→0:e.next"), name + all);
        }
    }

    @Test
    public void off() {
        Map<String, MethodLinkedVariables> links = links(false);
        for (String name : STORES) assertEquals("-", ofQ(links, name), name);
        assertFalse(modifiesQ(links));
    }

    private static boolean modifiesQ(Map<String, MethodLinkedVariables> links) {
        return links.get("step").modified().stream().anyMatch(v -> v.toString().endsWith("1:q"));
    }
}
