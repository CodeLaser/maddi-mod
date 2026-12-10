package io.codelaser.maddi.modification.link.impl;

import static io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.METHOD_LINKS;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.TreeMap;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/*
 A branch that returns or throws has left the method: what it established is the method's (its return value, what
 it did to a parameter or a field), and it is not the following statements'. Linked in the one graph the
 following statements write to, a later return cleared the return variable and a later assignment erased the
 field (notes section 38; langchain4j's ListeningEmbeddingModel.withAdditionalListeners, EmbeddingModel
 .addListeners and the constructor of ChatRequest read as independent).
 */
public class TestEarlyExit extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            class X {
                static class P { int i; }
                static class B { P p; boolean simple; List<String> names = new ArrayList<>(); }
                static class L {
                    final List<String> ls;
                    L(List<String> ls) { this.ls = ls; }
                    // 'return this' on the early path, a new object on the other
                    L with(List<String> more) {
                        if (more == null || more.isEmpty()) { return this; }
                        List<String> merged = new ArrayList<>(ls);
                        merged.addAll(more);
                        return new L(merged);
                    }
                }
                static class C {
                    P p; List<String> names;
                    // the field takes the parameter's on the early path, and is assigned again on the other
                    C(B b) {
                        if (b.simple) { this.p = b.p; this.names = b.names; return; }
                        this.p = new P();
                        this.names = new ArrayList<>();
                    }
                }
                // both branches of the inner if-else return
                static Object nested(Object a, Object b, int k) {
                    if (k > 0) { if (k > 1) { return a; } else { return b; } }
                    return null;
                }
                // a branch that throws after it has added to a parameter
                static void orThrow(List<Object> out, Object o, boolean bad) {
                    if (bad) { out.add(o); throw new IllegalStateException(); }
                    out.clear();
                }
                // three early returns in a row, then a fourth value
                static Object row(Object a, Object b, Object c, int k) {
                    if (k == 0) return a;
                    if (k == 1) return b;
                    if (k == 2) return c;
                    return new Object();
                }
                // an early return inside a loop
                static Object find(List<Object> list, Object fallback) {
                    for (Object o : list) { if (o != null) { return o; } }
                    return fallback;
                }
            }
            """;

    @DisplayName("what a branch that leaves established reaches the summary")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        LinkComputerImpl tlc = new LinkComputerImpl(javaInspector);
        tlc.doPrimaryType(X);
        Map<String, String> links = new TreeMap<>();
        X.recursiveSubTypeStream().forEach(t -> {
            t.methods().forEach(mi -> links.put(mi.name(), String.valueOf(mi.analysis().getOrNull(METHOD_LINKS, MethodLinkedVariablesImpl.class))));
            t.constructors().forEach(mi -> links.put(t.simpleName() + ".<init>", String.valueOf(mi.analysis().getOrNull(METHOD_LINKS, MethodLinkedVariablesImpl.class))));
        });
        links.forEach((k, v) -> System.out.println("EARLYEXIT\t" + k + "\t" + v));
        // without EXITFORK: 'C.<init>' is '[-] --> -' (the parameter's fields do not reach the object's), and 'row'
        // links its parameters to each other ('0:a→1:b,0:a→2:c'), three values of one return variable composed
        if (System.getenv("EXITFORK") != null || System.getenv("COMBOLABELS") != null && System.getenv("NOEXITFORK") == null) {
            String init = links.get("C.<init>");
            assertTrue(init.contains("0:b.p→this*.p") && init.contains("0:b.names→this*.names"), init);
            assertTrue(links.get("row").startsWith("[-, -, -, -] --> "), links.get("row"));
            for (String value : new String[]{"row←0:a", "row←1:b", "row←2:c", "row←$_v"}) {
                assertTrue(links.get("row").contains(value), links.get("row"));
            }
            assertTrue(links.get("with").contains("with←this"), links.get("with"));
            for (String value : new String[]{"nested←0:a", "nested←1:b"}) {
                assertTrue(links.get("nested").contains(value), links.get("nested"));
            }
        }
    }
}
