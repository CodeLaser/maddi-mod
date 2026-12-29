package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.impl.idgraph.IdGraph;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/*
 CodeLaser/maddi-mod#246, opt-out NOFLOWENDS: 'r = empty(); for (T t : es) r = r.prepend(t);' r is the shared empty list at first,
 and a new list that holds t later. Neither makes t a part of the empty list. A store in r does, in whatever r is.
 */
public class TestFlowEnds extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.Iterator;
            class X {
                static class N {
                    static final N SHARED = new N(null, null);
                    Object value; N next;
                    N(Object value, N next) { this.value = value; this.next = next; }
                    static N shared() { return SHARED; }
                    N prepend(Object o) { return new N(o, this); }
                    void set(Object o) { this.value = o; }
                }

                // no store in the shared object

                static N loop(Iterable<Object> es) {
                    N r = N.shared();
                    for (Object e : es) r = r.prepend(e);
                    return r;
                }
                static N loopNew(Iterable<Object> es) {
                    N r = N.SHARED;
                    for (Object e : es) r = new N(e, r);
                    return r;
                }
                static N loopElement(Object e, int n) {
                    N r = N.shared();
                    for (int i = 0; i < n; i++) r = r.prepend(e);
                    return r;
                }

                // a store in what may be the shared object

                static N storeInLoop(Iterable<Object> es) {
                    N r = N.shared();
                    for (Object e : es) { r.value = e; r = r.prepend(null); }
                    return r;
                }
                static N storeAfterLoop(Object e, int n) {
                    N r = N.shared();
                    for (int i = 0; i < n; i++) r = r.prepend(null);
                    r.value = e;
                    return r;
                }
                static N storeByCall(Object e, int n) {
                    N r = N.shared();
                    for (int i = 0; i < n; i++) r = r.prepend(null);
                    r.set(e);
                    return r;
                }
                static N storeByAlias(Object e, int n) {
                    N r = N.shared();
                    for (int i = 0; i < n; i++) r = r.prepend(null);
                    N s = r;
                    s.value = e;
                    return r;
                }
                static N storeInPart(Object e, int n) {
                    N r = N.shared();
                    for (int i = 0; i < n; i++) r = r.prepend(null);
                    N s = r.next;
                    s.value = e;
                    return r;
                }
                static void storeOfPart(N n) {
                    N r = N.shared();
                    while (r.value == null) { n.next = r; r = r.next; }
                }
            }
            """;

    private boolean keep;

    private boolean keepStores;

    @BeforeEach
    public void keepGate() {
        keep = AlternativeEnds.flow;
        keepStores = IdGraph.KEEP_STORES;
        IdGraph.KEEP_STORES = false; // adds 'es ∋ SHARED.value' to storeInLoop
    }

    @AfterEach
    public void restoreGate() {
        AlternativeEnds.flow = keep;
        IdGraph.KEEP_STORES = keepStores;
    }

    private Map<String, String> links(boolean flow) {
        AlternativeEnds.flow = flow;
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime).doPrimaryType(X);
        LinkComputerImpl linkComputer = new LinkComputerImpl(javaInspector);
        Map<String, String> result = new TreeMap<>();
        for (MethodInfo methodInfo : X.methods()) {
            MethodLinkedVariables mlv = linkComputer.doMethod(methodInfo);
            result.put(methodInfo.name(), mlv.ofParameters().toString());
        }
        return result;
    }

    private static final String[] NO_STORE = {"loop", "loopNew", "loopElement"};
    private static final String[] STORE = {"storeInLoop", "storeAfterLoop", "storeByCall", "storeByAlias", "storeInPart",
            "storeOfPart"};

    @Test
    public void noStore() {
        Map<String, String> links = links(true);
        for (String name : NO_STORE) assertFalse(links.get(name).contains("SHARED"), name + " " + links.get(name));
    }

    @Test
    public void storesAreUnchanged() {
        Map<String, String> links = links(true);
        for (String name : STORE) assertEquals(expected(name), links.get(name), name);
    }

    @Test
    public void off() {
        Map<String, String> links = links(false);
        for (String name : new String[]{"loop", "loopNew"}) assertEquals("[0:es.§ts∩N.SHARED]", links.get(name), name);
        for (String name : STORE) assertEquals(expected(name), links.get(name), name);
    }

    private static String expected(String name) {
        return switch (name) {
            case "storeInLoop" -> "[0:es.§ts∩N.SHARED]";
            case "storeOfPart" -> "[0:n.next←N.SHARED,0:n.next←N.SHARED.next]";
            default -> "[0:e→N.SHARED.value, -]";
        };
    }
}
