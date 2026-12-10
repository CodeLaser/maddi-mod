package io.codelaser.maddi.modification.link.impl;

import static io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.METHOD_LINKS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
 How the graph of ONE method grows with how deep its code reaches into a recursive structure (notes section 38).
 The export of a summary collapses a lap round a field cycle (TestSummaryFieldCycle, ExportCollapse); nothing
 bounds what a method builds before that. Each family is the same code reaching 1, 2, 3, 4 levels deep; the test
 prints vertices, closure pairs and work per method, and the summaries.

 It asserts little: that a chain in one expression costs what one step costs, and a wide margin on work and
 pairs. The printed numbers are the baseline a bound on a variable's fields is to be measured against.
 */
public class TestGraphGrowthWithinMethod extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            class X {
                static class Node { Node next; Node other; List<Node> kids = new ArrayList<>(); Object data; }

                // a ring of one field, read deeper and deeper
                static Node next1(Node n) { return n.next; }
                static Node next2(Node n) { return n.next.next; }
                static Node next3(Node n) { return n.next.next.next; }
                static Node next4(Node n) { return n.next.next.next.next; }

                // the same, through locals
                static Node local1(Node n) { Node a = n.next; return a; }
                static Node local2(Node n) { Node a = n.next; Node b = a.next; return b; }
                static Node local3(Node n) { Node a = n.next; Node b = a.next; Node c = b.next; return c; }
                static Node local4(Node n) { Node a = n.next; Node b = a.next; Node c = b.next; Node d = c.next; return d; }

                // written deeper and deeper
                static void set1(Node n, Object o) { n.data = o; }
                static void set2(Node n, Object o) { n.next.data = o; }
                static void set3(Node n, Object o) { n.next.next.data = o; }
                static void set4(Node n, Object o) { n.next.next.next.data = o; }

                // a ring of two fields
                static Node zig1(Node n) { return n.next.other; }
                static Node zig2(Node n) { return n.next.other.next.other; }
                static Node zig3(Node n) { return n.next.other.next.other.next.other; }

                // through the elements of a collection of the same type
                static Node kid1(Node n) { return n.kids.get(0); }
                static Node kid2(Node n) { return n.kids.get(0).kids.get(0); }
                static Node kid3(Node n) { return n.kids.get(0).kids.get(0).kids.get(0); }
                static Node kid4(Node n) { return n.kids.get(0).kids.get(0).kids.get(0).kids.get(0); }

                // a map of maps, as a JSON tree: the declared type says Object
                @SuppressWarnings("unchecked")
                static Object map1(Map<String, Object> m) { return m.get("a"); }
                @SuppressWarnings("unchecked")
                static Object map2(Map<String, Object> m) { return ((Map<String, Object>) m.get("a")).get("b"); }
                @SuppressWarnings("unchecked")
                static Object map3(Map<String, Object> m) {
                    return ((Map<String, Object>) ((Map<String, Object>) m.get("a")).get("b")).get("c");
                }
                @SuppressWarnings("unchecked")
                static Object map4(Map<String, Object> m) {
                    Map<String, Object> a = (Map<String, Object>) m.get("a");
                    Map<String, Object> b = (Map<String, Object>) a.get("b");
                    Map<String, Object> c = (Map<String, Object>) b.get("c");
                    return c.get("d");
                }

                // a loop walking the ring, and its recursive twin
                static Node last(Node n) { Node c = n; while (c.next != null) { c = c.next; } return c; }
                static Node lastR(Node n) { return n.next == null ? n : lastR(n.next); }

                // linking deeper and deeper: every level stores into the next
                static void link1(Node a, Node b) { a.next = b; }
                static void link2(Node a, Node b) { a.next = b; b.next = a; }
                static void link3(Node a, Node b, Node c) { a.next = b; b.next = c; c.next = a; }
                static void link4(Node a, Node b, Node c, Node d) { a.next = b; b.next = c; c.next = d; d.next = a; }
            }
            """;

    @Language("java")
    private static final String CYCLES = """
            package a.b;
            import java.util.*;
            class Y {
                static class Node { Node next; List<Node> kids = new ArrayList<>(); Object data; }
                sealed interface Tree permits Leaf, Fork {}
                record Leaf(Object value) implements Tree {}
                record Fork(List<Tree> parts, Object tag) implements Tree {}

                // locals assigned round a cycle
                static Node swap(Node a, Node b, boolean f) { Node x = a; Node y = b; if (f) { Node t = x; x = y; y = t; } return x; }
                static Node rotate(Node a, Node b, Node c, int k) {
                    Node x = a, y = b, z = c;
                    for (int i = 0; i < k; i++) { Node t = x; x = y; y = z; z = t; }
                    return x;
                }
                static Node chase(Node a, Node b) { Node x = a; Node y = b; while (x != y) { x = y.next; y = x.next; } return x; }

                // two methods calling each other
                static Node even(Node n) { return n.next == null ? n : odd(n.next); }
                static Node odd(Node n) { return n.next == null ? n : even(n.next); }

                // three, with a collection in the ring
                static void walkA(Node n, List<Node> out) { out.add(n); if (n.next != null) walkB(n.next, out); }
                static void walkB(Node n, List<Node> out) { for (Node k : n.kids) walkC(k, out); }
                static void walkC(Node n, List<Node> out) { out.add(n); walkA(n, out); }

                // decomposition by instanceof and recursion, recombined (the parseq shape, small)
                static void flatten(Tree t, List<Object> out) {
                    if (t instanceof Leaf l) { out.add(l.value()); return; }
                    if (t instanceof Fork f) { for (Tree p : f.parts()) flatten(p, out); out.add(f.tag()); }
                }
                static Tree rebuild(Tree t) {
                    if (t instanceof Fork f) {
                        List<Tree> parts = new ArrayList<>();
                        for (Tree p : f.parts()) parts.add(rebuild(p));
                        return new Fork(parts, f.tag());
                    }
                    return t;
                }
                static Tree graft(Tree t, Tree onto) {
                    if (onto instanceof Fork f) {
                        List<Tree> parts = new ArrayList<>(f.parts());
                        parts.add(graft(t, parts.isEmpty() ? t : parts.get(0)));
                        return new Fork(parts, f.tag());
                    }
                    return new Fork(List.of(t, onto), null);
                }
            }
            """;

    @DisplayName("cycles of locals, mutual recursion, decomposition and recombination: sizes and summaries")
    @Test
    public void cycles() {
        TypeInfo Y = javaInspector.parse("a.b.Y", CYCLES);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(Y);
        LinkComputerImpl tlc = new LinkComputerImpl(javaInspector);
        tlc.recordWork();
        tlc.doPrimaryType(Y);
        System.out.print(growth(Y, tlc));
        assertSmall(tlc.workOf());
    }

    private static LinkComputerImpl.WorkOf of(Map<String, LinkComputerImpl.WorkOf> work, String name) {
        return work.entrySet().stream().filter(e -> e.getKey().contains("." + name + "(")).findFirst().orElseThrow()
                .getValue();
    }

    // a wide margin over what these take today (section 38: at most 4,000 units, 122 pairs)
    public static void assertSmall(Map<String, LinkComputerImpl.WorkOf> work) {
        work.forEach((method, w) -> {
            assertFalse(w.tripped(), method);
            assertTrue(w.work() < 500_000, method + " work " + w.work());
            assertTrue(w.closure() < 5_000, method + " pairs " + w.closure());
        });
    }

    public static String growth(TypeInfo type, LinkComputerImpl tlc) {
        Map<String, LinkComputerImpl.WorkOf> work = new TreeMap<>(tlc.workOf());
        StringBuilder sb = new StringBuilder();
        type.recursiveSubTypeStream().flatMap(t -> t.methods().stream()).forEach(mi -> {
            LinkComputerImpl.WorkOf w = work.get(mi.fullyQualifiedName());
            if (w == null) return;
            sb.append("GROWTH\t").append(mi.typeInfo().simpleName()).append('.').append(mi.name()).append('\t')
                    .append(w.vertices()).append('\t').append(w.closure()).append('\t').append(w.work()).append('\t')
                    .append(w.tripped() ? "TRIPPED" : "ok").append('\t')
                    .append(mi.analysis().getOrNull(METHOD_LINKS, MethodLinkedVariablesImpl.class)).append('\n');
        });
        return sb.toString();
    }

    @DisplayName("vertices, pairs and work of one method against the depth its code reaches")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        LinkComputerImpl tlc = new LinkComputerImpl(javaInspector);
        tlc.recordWork();
        tlc.doPrimaryType(X);
        System.out.print(growth(X, tlc));
        Map<String, LinkComputerImpl.WorkOf> work = tlc.workOf();
        // a chain of field reads or writes in one expression costs what one step costs, in either label mode
        for (String family : new String[]{"next", "set", "zig"}) {
            LinkComputerImpl.WorkOf one = of(work, family + "1");
            for (int depth = 2; depth <= (family.equals("zig") ? 3 : 4); depth++) {
                LinkComputerImpl.WorkOf deeper = of(work, family + depth);
                assertEquals(one.vertices(), deeper.vertices(), family + depth);
                assertEquals(one.closure(), deeper.closure(), family + depth);
            }
        }
        assertSmall(work);
    }
}
