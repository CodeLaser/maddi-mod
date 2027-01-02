package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.link.impl.idgraph.IdGraph;
import io.codelaser.maddi.modification.link.impl.idgraph.IdSharedVariables;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * CodeLaser/maddi-mod#209, opt-out NOARMNAMES: the join after 'if (nc != null) nc.append(child); else last.insertAfter(child);', where siblings
 * and parents point at each other. One slot has a name through each of the groups of an arm; at the join each became a vertex:
 * 14 and 8 vertices in the arms, 77 after the join. The names that start at something only that arm knows stay in their group.
 * Work on 2026-12-30, off and on: loopEither 2,173,107 and 227,335; loopAfter 31,583 and 10,718; loopAppend 125,161 and 72,371.
 */
public class TestArmNames extends CommonTest {

    private static final String INPUT = """
            package %s;
            class X {
            static class Inline {
                private Container parent; private Inline prev; private Inline next; boolean closed; int start; int end;
                Container getParent() { return parent; }
                void setParent(Container p) { parent = p; }
                Inline getPrev() { return prev; }
                void setPrev(Inline p) { prev = p; }
                Inline getNext() { return next; }
                void setNext(Inline n) { next = n; }
                void insertAfter(Inline n) {
                    if (n.getParent() != null) throw new IllegalArgumentException();
                    Inline previousNext = getNext();
                    if (previousNext != null) previousNext.setPrev(n);
                    n.setPrev(this);
                    n.setNext(previousNext);
                    setNext(n);
                    if (getParent() != null) { getParent().onChildInsert(n); n.setParent(getParent()); }
                }
                void insertBefore(Inline p) {
                    if (p.getParent() != null) throw new IllegalArgumentException();
                    Inline previousSibling = getPrev();
                    if (previousSibling != null) previousSibling.setNext(p);
                    setPrev(p);
                    p.setNext(this);
                    if (getParent() != null) { getParent().onChildInsert(p); p.setParent(getParent()); }
                }
                void remove() {
                    if (getPrev() != null) getPrev().setNext(getNext());
                    if (getNext() != null) getNext().setPrev(getPrev());
                    if (getParent() != null) { getParent().onChildRemove(this); setPrev(null); setNext(null); setParent(null); }
                }
            }
            static class Container extends Inline {
                private Inline first; private Inline last;
                Inline getFirst() { return first; }
                void setFirst(Inline f) { first = f; }
                Inline getLast() { return last; }
                void setLast(Inline l) { last = l; }
                Container append(Inline child) {
                    if (child.getParent() != null) throw new IllegalArgumentException();
                    if (getFirst() == null) { setFirst(child); setLast(child); child.setParent(this); }
                    else { getLast().insertAfter(child); }
                    return this;
                }
                void onChildInsert(Inline child) {
                    if (child.getPrev() == null && child.getNext() == getFirst()) setFirst(child);
                    else if (child.getNext() == null && child.getPrev() == getLast()) setLast(child);
                    if (getLast() == null) setLast(getFirst()); else if (getFirst() == null) setFirst(getLast());
                }
                void onChildRemove(Inline child) {
                    if (child == getFirst()) {
                        if (getFirst() == getLast()) { setFirst(null); setLast(null); }
                        else { setFirst(child.getNext() != null ? child.getNext() : getLast()); }
                    } else if (child == getLast()) { setLast(child.getPrev() != null ? child.getPrev() : getFirst()); }
                }
            }

                static void loopAfter(Inline last, Inline child) {
                    while (child != null) { Inline n = child.getNext(); child.remove(); last.insertAfter(child); last = child; child = n; }
                }
                static void loopAppend(Container nc, Inline child) {
                    while (child != null) { Inline n = child.getNext(); child.remove(); nc.append(child); child = n; }
                }
                static void loopEither(Container nc, Inline last, Inline child) {
                    while (child != null) {
                        Inline n = child.getNext();
                        child.remove();
                        if (nc != null) nc.append(child); else last.insertAfter(child);
                        last = child;
                        child = n;
                    }
                }
                // after append, the previous one's next is the child, and its parent is 'a' itself
                static Container parentAgain(Container a, Inline c) { a.append(c); return c.getPrev().getNext().getParent(); }
                static class Node { Node next; int i; Node getNext() { return next; } }
                // each arm gives r another object
                static void disagree(boolean c, Node a, Node b, Node v, Node w) {
                    Node r;
                    if (c) { r = a.getNext(); r.next = v; } else { r = b.getNext(); r.next = w; }
                    r.i = 3;
                }
                static Node oneArm(boolean c, Node a, Node v) {
                    Node r = a;
                    if (c) { Node n = a.getNext(); n.next = v; r = n; }
                    return r.next;
                }
            }
            """;

    private static final List<String> ORDER = List.of("onChildInsert", "onChildRemove", "insertAfter", "insertBefore",
            "remove", "append", "parentAgain", "loopAfter", "loopAppend", "loopEither", "disagree", "oneArm");

    private record Outcome(MethodLinkedVariables mlv, long work) {
        List<String> modified() {
            return mlv.modified().stream().map(v -> v.toString().replaceAll("\\b(off|on|shortest)2?\\.", "")).sorted().toList();
        }

        String links() {
            return mlv.toString().replaceAll("\\b(off|on|shortest)2?\\.", "");
        }
    }

    private Map<String, Outcome> compute(boolean on) {
        boolean before = IdSharedVariables.armNames;
        IdSharedVariables.armNames = on;
        try {
            String pkg = (on ? IdGraph.shortScopes ? "shortest" : "on" : "off") + (IdSharedVariables.rememberFaces ? "" : "2");
            TypeInfo X = javaInspector.parse(pkg + ".X", INPUT.formatted(pkg));
            new PrepAnalyzer(runtime).doPrimaryType(X);
            LinkComputerImpl linkComputer = new LinkComputerImpl(javaInspector,
                    new LinkComputer.Options.Builder().setRecurse(true).setTrackObjectCreations(true).build());
            linkComputer.recordWork();
            Map<String, Outcome> outcomes = new LinkedHashMap<>();
            for (String name : ORDER) {
                MethodInfo method = X.recursiveSubTypeStream().flatMap(TypeInfo::methodStream)
                        .filter(m -> name.equals(m.name())).findFirst().orElseThrow();
                MethodLinkedVariables done = method.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                        MethodLinkedVariablesImpl.class);
                MethodLinkedVariables mlv = done != null ? done : linkComputer.doMethod(method);
                LinkComputerImpl.WorkOf workOf = linkComputer.workOf().get(method.fullyQualifiedName());
                assertFalse(workOf != null && workOf.tripped(), name + " reached the ceiling");
                outcomes.put(name, new Outcome(mlv, workOf == null ? 0 : workOf.work()));
            }
            return outcomes;
        } finally {
            IdSharedVariables.armNames = before;
        }
    }

    private static void atMost(long limit, Outcome outcome) {
        assertTrue(outcome.work <= limit, "work " + outcome.work + ", at most " + limit);
    }

    @DisplayName("less work, the same modifications")
    @Test
    public void test() {
        Map<String, Outcome> off = compute(false);
        Map<String, Outcome> on = compute(true);
        atMost(251_000, on.get("loopEither"));
        atMost(11_800, on.get("loopAfter"));
        atMost(80_000, on.get("loopAppend"));
        for (String name : ORDER) assertEquals(off.get(name).modified(), on.get(name).modified(), name);
        // where the arms give one name another object, nothing changes
        for (String name : List.of("disagree", "oneArm")) assertEquals(off.get(name).links(), on.get(name).links(), name);
        assertTrue(on.get("disagree").modified().containsAll(List.of("a.next", "b.next")), on.get("disagree").modified().toString());
        String links = on.get("disagree").links();
        assertTrue(links.contains("1:a.next*≥3:v") && links.contains("2:b.next*≥4:w"), links);
    }

    /**
     * SHORTSCOPES: with the groups kept together, one object has many names that differ only in how they reach its parent:
     * 'child.parent.first', 'child.prev.parent.first'. A longer name starts at the shortest ones.
     */
    @DisplayName("names built on the shortest scopes: smaller summaries, the same modifications")
    @Test
    public void testShortScopes() {
        boolean before = IdGraph.shortScopes;
        try {
            IdGraph.shortScopes = false;
            Map<String, Outcome> all = compute(true);
            IdGraph.shortScopes = true;
            Map<String, Outcome> shortest = compute(true);
            for (String name : ORDER) {
                List<String> modified = new java.util.ArrayList<>(all.get(name).modified());
                if (List.of("loopAppend", "loopEither").contains(name)) {
                    // since STOREDINFIELD, longer names of 'nc.last' and 'nc.first', which are there with the shortest scopes too
                    assertTrue(modified.removeAll(List.of("nc.last.next.prev", "nc.last.parent.first")), modified.toString());
                    assertTrue(modified.containsAll(List.of("nc.last", "nc.first")), modified.toString());
                }
                assertEquals(modified, shortest.get(name).modified(), name);
            }
            long before0 = all.get("append").mlv.ofParameters().getFirst().size();
            long now = shortest.get("append").mlv.ofParameters().getFirst().size();
            assertTrue(now <= 30 && now < before0, "links of append's parameter: " + before0 + ", now " + now);
            // a longer name of the parent is still known to be the parent, and so is what a caller reads through it
            for (Map<String, Outcome> outcomes : List.of(all, shortest)) {
                String links = outcomes.get("append").links();
                assertTrue(links.contains("0:child.prev*.next.parent←this*"), links);
                String returned = outcomes.get("parentAgain").links();
                assertTrue(returned.contains("parentAgain←0:a*"), returned);
            }
            atMost(180_000, shortest.get("loopEither"));
            atMost(37_000, shortest.get("loopAppend"));
        } finally {
            IdGraph.shortScopes = before;
        }
    }

    @DisplayName("remembering the expansion of a group changes nothing but the time")
    @Test
    public void testRememberFaces() {
        boolean before = IdGraph.shortScopes;
        try {
            for (boolean shortScopes : new boolean[]{false, true}) {
                IdGraph.shortScopes = shortScopes;
                Map<String, Outcome> with = compute(true);
                IdSharedVariables.rememberFaces = false;
                Map<String, Outcome> without = compute(true);
                IdSharedVariables.rememberFaces = true;
                for (String name : ORDER) {
                    assertEquals(without.get(name).links(), with.get(name).links(), name);
                    assertEquals(without.get(name).work(), with.get(name).work(), name);
                }
            }
        } finally {
            IdSharedVariables.rememberFaces = true;
            IdGraph.shortScopes = before;
        }
    }
}
