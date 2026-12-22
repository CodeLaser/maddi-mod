package io.codelaser.maddi.modification.analyzer.modification;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * CodeLaser/maddi-mod#288: a field filled through a private constructor or method is as independent as what the
 * callers pass. Each class is analyzed on its own; the verdicts are the field's and its type's.
 */
public class TestPrivateConstructorIndependence extends CommonTest {
    private static final String AR = "AtomicReference<String>";
    private static final String HEAD = """
            import java.util.*;
            import java.util.function.*;
            import java.util.concurrent.atomic.AtomicReference;
            """;
    private static final String OF_REF = "private final " + AR + " ref; private A(" + AR + " r) { this.ref = r; } "
                                         + "String c() { return ref.get(); } ";

    private int counter;

    private String verdict(String body, boolean reachability) {
        String pkg = "p" + counter++;
        TypeInfo x = javaInspector.parse(pkg + ".X", "package " + pkg + ";\n" + HEAD + "class X {\n" + body + "\n}\n");
        List<Info> ao = prepWork(x);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setModificationViaReachability(reachability).setStopWhenCycleDetectedAndNoImprovements(true)
                .build()).analyze(ao);
        TypeInfo a = x.findSubType("A");
        return a.fields().stream().filter(f -> !f.isStatic()).findFirst().orElseThrow().analysis()
                       .getOrNull(PropertyImpl.INDEPENDENT_FIELD, ValueImpl.IndependentImpl.class)
               + " " + a.analysis().getOrNull(PropertyImpl.IMMUTABLE_TYPE, ValueImpl.ImmutableImpl.class);
    }

    private String ref(String more, boolean reachability) {
        return verdict("static class A { " + OF_REF + more + " }", reachability);
    }

    private static final String SHARED = "@Dependent @FinalFields";
    private static final String OWN = "@Independent @Immutable(hc=true)";

    @DisplayName("the caller of a non-private factory still holds the object")
    @Test
    public void testParameter() {
        parameter(false);
        parameter(true);
    }

    private void parameter(boolean r) {
        assertEquals(SHARED, ref("static A of(" + AR + " r) { return new A(r); }", r));
        assertEquals(SHARED, ref("static A of(" + AR + " r) { A a = new A(r); return a; }", r));
        assertEquals(SHARED, ref("static A of(" + AR + " r, boolean b) { return b ? null : new A(r); }", r));
        assertEquals(SHARED, ref("static A of(" + AR + " r, boolean b) { if (b) { A a = new A(r); a.c(); return a; } return null; }", r));
        if (r) {
            // the new object has no name: seen when object creations are tracked, as they are with the reachability pass
            assertEquals(SHARED, ref("static Optional<A> of(" + AR + " r) { return Optional.of(new A(r)); }", true));
            assertEquals("@Dependent", ref("private static final List<A> ALL = new ArrayList<>(); "
                                           + "static void add(" + AR + " r) { ALL.add(new A(r)); }", true).split(" ")[0]);
        }
        assertEquals(SHARED, ref("A with(" + AR + " r) { return new A(r); }", r));
    }

    @DisplayName("through a private helper, a lambda, the enclosing type")
    @Test
    public void testIndirect() {
        indirect(false);
        indirect(true);
    }

    private void indirect(boolean r) {
        assertEquals(SHARED, ref("private static A make(" + AR + " r) { return new A(r); } "
                                 + "static A of(" + AR + " r) { return make(r); }", r));
        assertEquals(SHARED, ref("static Supplier<A> of(" + AR + " r) { return () -> new A(r); }", r));
        assertEquals(SHARED, verdict("static class A { " + OF_REF + "} static A of(" + AR + " r) { return new A(r); }", r));
    }

    @DisplayName("an object that a static field holds, or a map in one")
    @Test
    public void testStatic() {
        staticField(false);
        staticField(true);
    }

    private void staticField(boolean r) {
        String g = "private static final " + AR + " G = new AtomicReference<>(); static void w() { G.set(\"a\"); } ";
        assertEquals(SHARED, verdict(g + "static class A { " + OF_REF + "static A of() { return new A(G); } }", r));
        String m = "private static final Map<String, " + AR + "> S = new HashMap<>(); "
                   + "static void w(String k) { S.get(k).set(\"a\"); } ";
        assertEquals(SHARED, verdict(m + "static class A { " + OF_REF + "static A of(String k) { return new A(S.get(k)); } }", r));
        // the shape of #266: a helper returns the shared object
        assertEquals("@Dependent", ref(m + "private static " + AR + " h(String k) { " + AR + " r = S.get(k); r.set(\"b\"); return r; } "
                                       + "static A of(String k) { return new A(h(k)); }", r).split(" ")[0]);
    }

    @DisplayName("a builder that keeps the list it passes; one that passes a copy")
    @Test
    public void testBuilder() {
        builder(false);
        builder(true);
    }

    private void builder(boolean r) {
        String a = "static class A { private final List<String> list; private A(List<String> l) { this.list = l; } "
                   + "int size() { return list.size(); } } ";
        String b = "static class B { private final List<String> list = new ArrayList<>(); "
                   + "void add(String s) { list.add(s); } A build() { return new A(%s); } }";
        assertEquals(SHARED, verdict(a + b.formatted("list"), r));
        assertEquals(OWN, verdict(a + b.formatted("new ArrayList<>(list)"), r));
    }

    @DisplayName("a new object, a copy, an untouched private constant: nothing is shared")
    @Test
    public void testNotShared() {
        notShared(false);
        notShared(true);
    }

    private void notShared(boolean r) {
        assertEquals(OWN, ref("static A of() { return new A(new AtomicReference<>(\"a\")); }", r));
        assertEquals(OWN, ref("static A of(" + AR + " r) { return new A(new AtomicReference<>(r.get())); }", r));
        assertEquals(OWN, ref("static A of(String s) { " + AR + " r = new AtomicReference<>(); r.set(s); return new A(r); }", r));
        // the type is @FinalFields for EMPTY itself, as before
        assertEquals("@Independent", ref("private static final " + AR + " EMPTY = new AtomicReference<>(); static A of() { return new A(EMPTY); }", r).split(" ")[0]);
    }

    @DisplayName("the created object is captured by a lambda, whose captures are fields without access")
    @Test
    public void testCaptured() {
        for (boolean r : new boolean[]{false, true}) {
            assertEquals(SHARED, ref("static Supplier<String> of(" + AR + " r) { A a = new A(r); return () -> a.c(); }", r));
            assertEquals(OWN, ref("static Supplier<String> of(String s) { A a = new A(new AtomicReference<>(s)); return () -> a.c(); }", r));
        }
    }

    @DisplayName("shapes from guava")
    @Test
    public void testGuava() {
        for (boolean r : new boolean[]{false, true}) {
            // InterruptibleTask.Blocker: holds the object that creates it
            assertEquals(SHARED, verdict("static class A { private final X task; private A(X task) { this.task = task; } "
                                 + "int go() { return task.n; } } int n; void run() { A a = new A(this); a.go(); n++; }", r));
            // AbstractService.isStoppable: created by the type itself, used by an inner class and a subclass
            assertEquals("@Independent @Mutable", verdict("static class A { private final int[] guard = new int[]{1}; private int k; private void check(int[] s) { k = s[0] + guard[0]; } "
                                 + "void start(int[] s) { check(s); } class In { void f(int[] q) { check(q); check(guard); } } }", r));
            // RegularImmutableMap.EMPTY: a shared constant of immutable type
            assertEquals("@Independent", verdict("static class E { private final int[] e = new int[]{1}; int f() { return e[0]; } } "
                                                 + "static final E EMPTY = new E(); static class A { private final E h; private int n; private A(E h) { this.h = h; } "
                                                 + "int g() { return n++ + h.f(); } static A of() { return new A(EMPTY); } }", r).split(" ")[0]);
            // HashBiMap.Inverse: works on the nodes of a map that is there already
            assertEquals("@Independent", verdict("static class N { N next; int i; } static class A { private N first = new N(); "
                                                 + "private void insert(N n) { n.next = first; first = n; } int s() { return first.i; } } "
                                                 + "static class Inv { private final A a = new A(); private N node = new N(); "
                                                 + "void f() { node.i++; a.insert(node); node = a.first.next; } }", r).split(" ")[0]);
            // HashBiMap: an array the type creates, filled with what a private method gets
            assertEquals("@Independent @FinalFields", verdict("static class E { E next; } static class A { private E[] table = new E[3]; private void insert(E e) { table[0] = e; } "
                                 + "void put(E e) { insert(e); } class In { void f(E e) { insert(e); A.this.table[1] = null; } } }", r));
        }
    }
}
