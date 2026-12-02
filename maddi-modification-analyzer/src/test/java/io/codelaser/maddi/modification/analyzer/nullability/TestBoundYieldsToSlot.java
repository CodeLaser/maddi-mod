package io.codelaser.maddi.modification.analyzer.nullability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.Map;
import java.util.TreeMap;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.TypeParameter;

/**
 * CodeLaser/maddi-mod#57, timefold VariableListenerSupport: a field {@code Set<Object>} initialised with
 * {@code new LinkedIdentityHashSet<>()} gets nullable elements from the closure, but LinkedIdentityHashSet's {@code V}
 * is bounded by {@code Any} (a null-marked class), computed before the closure ran. Kotlin's sets are invariant:
 * {@code LinkedIdentityHashSet<Any?>} cannot be created, and the initialiser does not compile.
 */
public class TestBoundYieldsToSlot extends NullabilityFixtures {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.Iterator;
            import java.util.Set;
            class VL {
                @interface NullMarked {}
                @java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE_USE) @interface Nullable {}
                @NullMarked static class Pred<P> implements java.util.function.Predicate<@Nullable P> {
                    @Override public boolean test(@Nullable P p) { return p == null; }
                }
                java.util.function.Predicate<@Nullable Object> pred() { return new Pred<>(); }
                @NullMarked static class IdSet<V> extends java.util.AbstractSet<V> {
                    private final ArrayList<V> list = new ArrayList<>();
                    @Override public boolean add(V v) { return list.add(v); }
                    @Override public Iterator<V> iterator() { return list.iterator(); }
                    @Override public int size() { return list.size(); }
                }
                @NullMarked static class Kept<W> extends java.util.AbstractSet<W> {
                    private final ArrayList<W> list = new ArrayList<>();
                    @Override public Iterator<W> iterator() { return list.iterator(); }
                    @Override public int size() { return list.size(); }
                }
                @NullMarked static class LocalSet<L> extends java.util.AbstractSet<L> {
                    private final ArrayList<L> list = new ArrayList<>();
                    @Override public boolean add(L l) { return list.add(l); }
                    @Override public Iterator<L> iterator() { return list.iterator(); }
                    @Override public int size() { return list.size(); }
                }
                @NullMarked static class CondSet<C> extends java.util.AbstractSet<C> {
                    private final ArrayList<C> list = new ArrayList<>();
                    @Override public boolean add(C c) { return list.add(c); }
                    @Override public Iterator<C> iterator() { return list.iterator(); }
                    @Override public int size() { return list.size(); }
                }
                private final Set<Object> values = new IdSet<>();
                private final Set<Object> conditional;
                VL(boolean b) { this.conditional = b ? new CondSet<>() : java.util.Collections.emptySet(); }
                void put(Object o) { conditional.add(o); }
                private final Set<Object> others = new Kept<>();
                void moved(Object o) { values.add(o); }
                void call() { moved(null); others.add("x"); put(null); }
                int local() { Set<Object> s = new LocalSet<>(); s.add(null); return s.size(); }
            }
            """;

    @Test
    public void test() {
        Report report = run("a.b.VL", INPUT, Policy.KOTLIN);
        Map<String, String> s = new TreeMap<>();
        report.verdicts().forEach((info, pt) -> s.put(info.fullyQualifiedName(), k(pt)));
        Map<String, TypeParameter> tps = new TreeMap<>();
        parsed.subTypes().forEach(st -> st.typeParameters().forEach(tp -> tps.put(st.simpleName() + "." + tp.simpleName(), tp)));
        Map<String, Boolean> bounds = new TreeMap<>();
        tps.forEach((n, tp) -> bounds.put(n, report.nonNullTypeParameter(tp)));
        String all = "bounded by Any: " + bounds + "\n" + s + "\n" + explain(report);
        assertEquals("Set<Object?>", s.get("a.b.VL.values"), all);
        // the creation flows into a slot the closure made nullable: its type parameter yields
        assertFalse(report.nonNullTypeParameter(tps.get("IdSet.V")), all);
        // timefold's shape: assigned in the constructor, one alternative of a conditional
        assertFalse(report.nonNullTypeParameter(tps.get("CondSet.C")), all);
        // a local initialised with the creation, given a null
        assertFalse(report.nonNullTypeParameter(tps.get("LocalSet.L")), all);
        // control: the class itself declares the slot nullable ('implements Predicate<@Nullable P>', guava's
        // EquivalentToPredicate): P keeps its bound
        assertEquals(true, report.nonNullTypeParameter(tps.get("Pred.P")), all);
        // control: no null reaches 'others', Kept keeps its bound
        assertEquals("Set<Object>", s.get("a.b.VL.others"), all);
        assertEquals(true, report.nonNullTypeParameter(tps.get("Kept.W")), all);
    }
}
