package io.codelaser.maddi.modification.link.impl;

import static io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.METHOD_LINKS;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/**
 * #123/#253: a method that reuses a local's name in sibling scopes gets the summary of the same method with the
 * names made distinct. Locals are equal by name; this holds as long as no analysis structure keeps a local past its
 * scope (the graph, the shared-variable groups, the '§m' groups: BLOCKENDGROUPS).
 */
public class TestLocalNameTwins extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            class X {
                static class Item { Object o; }
                static void loops(List<Item> a, List<Item> b, List<Item> out) {
                    for (Item x : a) { out.add(x); }
                    System.out.println("mid");
                    for (Item x : b) { out.add(x); }
                }
                static void loopsD(List<Item> a, List<Item> b, List<Item> out) {
                    for (Item x : a) { out.add(x); }
                    System.out.println("mid");
                    for (Item x2 : b) { out.add(x2); }
                }
                static void patterns(Object a, Object b, List<Item> out) {
                    if (a instanceof Item t) { out.add(t); }
                    System.out.println("mid");
                    if (b instanceof Item t) { out.add(t); }
                }
                static void patternsD(Object a, Object b, List<Item> out) {
                    if (a instanceof Item t) { out.add(t); }
                    System.out.println("mid");
                    if (b instanceof Item t2) { out.add(t2); }
                }
                static void adjacent(Object a, Object b, List<Item> out) {
                    if (a instanceof Item t) { out.add(t); }
                    if (b instanceof Item t) { out.add(t); }
                }
                static void adjacentD(Object a, Object b, List<Item> out) {
                    if (a instanceof Item t) { out.add(t); }
                    if (b instanceof Item t2) { out.add(t2); }
                }
                static Item patternReturn(Object a, Object b) {
                    if (a instanceof Item t) { System.out.println(t); }
                    System.out.println("mid");
                    if (b instanceof Item t) { return t; }
                    return null;
                }
                static Item patternReturnD(Object a, Object b) {
                    if (a instanceof Item t) { System.out.println(t); }
                    System.out.println("mid");
                    if (b instanceof Item t2) { return t2; }
                    return null;
                }
                static void tries(List<Item> a, List<Item> b, List<Item> out) {
                    try (Scanner s = new Scanner("x")) { out.addAll(a); }
                    System.out.println("mid");
                    for (Iterator<Item> it = a.iterator(); it.hasNext(); ) { out.add(it.next()); }
                    System.out.println("mid");
                    for (Iterator<Item> it = b.iterator(); it.hasNext(); ) { out.add(it.next()); }
                }
                static void triesD(List<Item> a, List<Item> b, List<Item> out) {
                    try (Scanner s = new Scanner("x")) { out.addAll(a); }
                    System.out.println("mid");
                    for (Iterator<Item> it = a.iterator(); it.hasNext(); ) { out.add(it.next()); }
                    System.out.println("mid");
                    for (Iterator<Item> it2 = b.iterator(); it2.hasNext(); ) { out.add(it2.next()); }
                }
                static Selector twoPaths(boolean b, String c) {
                    if (b) { Selector s = mimic(c); s = filter(s); return s; }
                    Selector s = base(c); s = filter(s); return s;
                }
                static Selector twoPathsD(boolean b, String c) {
                    if (b) { Selector s = mimic(c); s = filter(s); return s; }
                    Selector s2 = base(c); s2 = filter(s2); return s2;
                }
                interface Selector { Selector inner(); }
                static Selector mimic(String c) { return null; }
                static Selector base(String c) { return null; }
                static Selector filter(Selector s) { return s; }
            }
            """;

    @Test
    @org.junit.jupiter.api.DisplayName("a reused local name gives the summary of distinct names")
    public void twins() {
        // until BLOCKENDGROUPS is the default
        org.junit.jupiter.api.Assumptions.assumeTrue(io.codelaser.maddi.modification.link.impl.idgraph.IdGraph.BLOCK_END_GROUPS);
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        new LinkComputerImpl(javaInspector).doPrimaryType(X);
        java.util.Map<String, String> links = new java.util.TreeMap<>();
        X.methods().forEach(mi -> links.put(mi.name(), String.valueOf(mi.analysis().getOrNull(METHOD_LINKS, MethodLinkedVariablesImpl.class))));
        for (String m : new String[]{"loops", "patterns", "adjacent", "patternReturn", "tries", "twoPaths"}) {
            String reused = links.get(m), distinct = links.get(m + "D").replace(m + "D", m).replace("x2", "x")
                    .replace("t2", "t").replace("it2", "it").replace("s2", "s");
            org.junit.jupiter.api.Assertions.assertEquals(distinct, reused, m);
        }
    }
}
