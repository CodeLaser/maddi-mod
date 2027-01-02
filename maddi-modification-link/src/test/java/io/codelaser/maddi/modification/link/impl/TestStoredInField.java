package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * CodeLaser/maddi-mod#351, opt out with NOSTOREDINFIELD: a called method stores an object in a field and returns it; what is done to it after that
 * modifies the field, also when the method does not mention the field.
 */
public class TestStoredInField extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package PACKAGE;
            class X {
                static class N { Object value; N next; }
                static final N INSTANCE = new N();
                final N head = new N();
                N tail = head;
                N add() { N n = new N(); head.next = n; return n; }
                N append() { N n = new N(); tail = tail.next = n; return n; }
                N either(boolean b) { return b ? INSTANCE : new N(); }
                N get() { return head.next; }
                static N in(N x) { N n = new N(); x.next = n; return n; }
                void stored(Object o) { N n = add(); n.value = o; }
                void appended(Object o) { N n = append(); n.value = o; }
                static void inParameter(N p, Object o) { N n = in(p); n.value = o; }
                Object onlyRead() { N n = add(); return n.value; }
                void comesFrom(boolean b, Object o) { N n = either(b); n.value = o; }
                void reassigned(Object o) { N n = add(); n = new N(); n.value = o; }
                void moved(Object o) { N n = new N(); tail.next = n; tail = n; n.value = o; }
                void writtenFirst(Object o) { N n = new N(); n.value = o; tail.next = n; tail = n; }
                void movedReassigned(Object o) { N n = new N(); tail.next = n; tail = n; n = new N(); n.value = o; }
                void left(boolean b, Object o) { N n = new N(); if (b) { tail.next = n; tail = n; return; } n.value = o; }
                void replacedInBranch(boolean b, Object o) { N n = new N(); tail.next = n; tail = n; if (b) n = new N(); n.value = o; }
                void otherBranch(boolean b, Object o) { N n = new N(); if (b) { tail.next = n; tail = n; } else { n.value = o; } }
                static class Keep { final N kept; Keep(N n) { kept = n; } }
                static void created(java.util.List<Keep> l, Object o) { N n = new N(); l.add(new Keep(n)); n.value = o; }
                static Keep returned(boolean b, Object o) { N n = new N(); Keep k = new Keep(n); n.value = o; return k; }
                static N stat;
                static void inStatic(Object o) { N n = new N(); stat.next = n; stat = n; n.value = o; }
                static void otherClass(Other p, Object o) { N n = p.add(); n.value = o; }
                static void otherClassMoved(Other p, Other q, Object o) { N n = new N(); p.held = n; p = q; n.value = o; }
                Object movedOnlyRead() { N n = new N(); tail.next = n; tail = n; return n.value; }
            }
            class Other { X.N held; X.N add() { X.N n = new X.N(); held = n; return n; } }
            """;

    private final boolean before = WriteLinksAndModification.storedInField;

    @AfterEach
    public void reset() {
        WriteLinksAndModification.storedInField = before;
    }

    private String modified(String pkg, boolean on) {
        WriteLinksAndModification.storedInField = on;
        // parse returns either of the two types of the file
        List<TypeInfo> types = javaInspector.parse(pkg + ".X", INPUT.replace("PACKAGE", pkg)).compilationUnit().types();
        types.forEach(t -> new PrepAnalyzer(runtime).doPrimaryType(t));
        TypeInfo X = types.stream().filter(t -> "X".equals(t.simpleName())).findFirst().orElseThrow();
        LinkComputerImpl linkComputer = new LinkComputerImpl(javaInspector,
                new LinkComputer.Options.Builder().setRecurse(true).setTrackObjectCreations(true).build());
        return X.methods().stream().filter(m -> m.methodBody().size() > 1 && !m.name().matches("add|append|in"))
                .map(m -> m.name() + " " + linkComputer.doMethod(m).modified().stream()
                        .map(v -> v.toString().replaceAll("^.*\\):", "").replace(pkg + ".", "")).sorted().toList())
                .collect(Collectors.joining("\n", "", "\n"));
    }

    @DisplayName("the field the object was stored in, and no field that it may only come from")
    @Test
    public void on() {
        assertEquals("""
                stored [this, this.head, this.head.next]
                appended [this, this.tail, this.tail.next]
                inParameter [0:p, p.next]
                onlyRead [this, this.head]
                comesFrom []
                reassigned [this, this.head]
                moved [this, this.tail, this.tail.next]
                writtenFirst [this, this.tail]
                movedReassigned [this, this.tail]
                left [left, this, this.tail]
                replacedInBranch [this, this.tail, this.tail.next]
                otherBranch [this, this.tail]
                created [0:l, 1:o]
                returned []
                inStatic [X.stat, X.stat.next]
                otherClass [0:p]
                otherClassMoved [0:p]
                movedOnlyRead [this, this.tail]
                """, modified("a.b", true));
    }

    @Test
    public void off() {
        assertEquals("""
                stored [this, this.head]
                appended [this, this.tail]
                inParameter [0:p]
                onlyRead [this, this.head]
                comesFrom []
                reassigned [this, this.head]
                moved [this, this.tail]
                writtenFirst [this, this.tail]
                movedReassigned [this, this.tail]
                left [left, this, this.tail]
                replacedInBranch [this, this.tail]
                otherBranch [this, this.tail]
                created [0:l, 1:o]
                returned []
                inStatic [X.stat]
                otherClass [0:p]
                otherClassMoved [0:p]
                movedOnlyRead [this, this.tail]
                """, modified("a.c", false));
    }

    @Language("java")
    private static final String HOLDER = """
            package PACKAGE;
            class H {
                static class M { String key; void setKey(String k) { key = k; } }
                static abstract class Holder {
                    private M kept; private int count;
                    abstract M part();
                    void keep(M m) { kept = m; }
                    void touch() { count++; }
                    int count() { return count; }
                }
                static void holderModified(Holder h) { M m = h.part(); if (h.count() > 3) { h.keep(m); } h.touch(); }
                static void partModified(Holder h, String s) { M m = h.part(); if (h.count() > 3) { h.keep(m); } m.setKey(s); }
            }
            """;

    private boolean keptModified(String method, boolean on) {
        WriteLinksAndModification.storedInField = on;
        String pkg = "holder." + method + on;
        TypeInfo H = javaInspector.parse(pkg + ".H", HOLDER.replace("PACKAGE", pkg));
        new PrepAnalyzer(runtime).doPrimaryType(H);
        LinkComputerImpl linkComputer = new LinkComputerImpl(javaInspector,
                new LinkComputer.Options.Builder().setRecurse(true).setTrackObjectCreations(true).build());
        return linkComputer.doMethod(H.methods().stream().filter(m -> method.equals(m.name())).findFirst().orElseThrow())
                .modified().stream().anyMatch(v -> "h.kept".equals(v.toString()));
    }

    /**
     * 'm' comes out of the holder, so that the modification mark of the holder is also its own. 'h.touch()' modifies the
     * holder, not what is in its field; what is done to 'm' itself, does modify the field.
     */
    @DisplayName("an object that is modified only as part of its holder")
    @Test
    public void testOnlyThroughHolder() {
        assertEquals(false, keptModified("holderModified", true));
        assertEquals(true, keptModified("partModified", true));
    }
}
