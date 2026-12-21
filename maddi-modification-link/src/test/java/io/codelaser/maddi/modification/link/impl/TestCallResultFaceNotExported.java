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
 * CodeLaser/maddi-mod#212: a field of a call's result inside the method ('n.kids.get(0)@18-39.kids') is no variable a
 * caller can name. The summary speaks of the parameter and the return value only, the same shape at every depth of
 * the chain. Default since 2026-12-21, with RESPELLSCOPE spelling a face that is the only link through what the call
 * returns (TestScopeRespelled); opt-out KEEPCALLRESULTFACES.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class TestCallResultFaceNotExported extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            class C {
                static class Node { List<Node> kids = new ArrayList<>(); Object data; }
                static Node kid1(Node n) { return n.kids.get(0); }
                static Node kid2(Node n) { return n.kids.get(0).kids.get(0); }
                static Node kid3(Node n) { return n.kids.get(0).kids.get(0).kids.get(0); }
                static void add2(Node n, Node x) { n.kids.get(0).kids.add(x); }
            }
            """;

    private Map<String, String> cache;

    private String mlv(String name) {
        if (cache == null) {
            TypeInfo c = javaInspector.parse("a.b.C", INPUT);
            new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(c);
            LinkComputerImpl lc = new LinkComputerImpl(javaInspector);
            cache = new HashMap<>();
            c.recursiveSubTypeStream().flatMap(TypeInfo::constructorAndMethodStream)
                    .forEach(m -> cache.put(m.name(), lc.doMethod(m).toString()));
        }
        return cache.get(name);
    }

    @Test
    public void test() {
        boolean keep = Gate.isSet("KEEPCALLRESULTFACES") || Gate.isSet("NORESPELLSCOPE");
        assertEquals("[-] --> kid1∈0:n.kids.§es", mlv("kid1"));
        assertEquals(keep ? "[0:n≥n.kids.get(0)@6-39.kids,0:n.kids.§es≥n.kids.get(0)@6-39.kids.§es] --> "
                            + "kid2≤0:n.kids.§es,kid2∈n.kids.get(0)@6-39.kids.§es"
                : "[-] --> kid2≤0:n.kids.§es", mlv("kid2"));
        if (!keep) assertEquals("[-] --> kid3≤0:n.kids.§es", mlv("kid3"));
        // the modification of the element's list still reaches the parameter
        if (!keep) assertEquals("[0:n*.kids.§es≥1:x, 1:x≤0:n*.kids.§es] --> -", mlv("add2"));
    }
}
