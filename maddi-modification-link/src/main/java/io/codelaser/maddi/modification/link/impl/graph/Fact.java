package io.codelaser.maddi.modification.link.impl.graph;

import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

import org.jetbrains.annotations.NotNull;

/*
IMPORTANT: equality is on source+target, because of the map in WitnessIndex
If we don't do that, we cannot find a "better" witness.

Not a record: the hash is CACHED. Facts are the keys of every engine map (closure, witness index, history
sets), and hashing recomputes the source/target hash tuple on each probe — on merge-heavy shapes
(clone-bench Function18752956) Fact.hashCode was a top frame. The vertex hashes themselves are cheap
(cached FQN strings), but the per-probe recomputation adds up across millions of map operations.
 */
public final class Fact<V, L> implements Comparable<Fact<V, L>> {
    private final V source;
    private final V target;
    private final L label;
    private final int hashCode;

    public Fact(V source, V target, L label) {
        assert !source.equals(target);
        this(source, target, label, true);
    }

    // 'source' and 'target' can be the same only for the moment between a rename and the check of its result
    private Fact(V source, V target, L label, boolean checked) {
        this.source = source;
        this.target = target;
        this.label = label;
        // ids are small numbers: 31 * source + target gives many facts one hash, and every map of facts long chains
        this.hashCode = source instanceof Integer s && target instanceof Integer t ? mix(s, t)
                : Objects.hash(source, target);
    }

    /** A hash of two small numbers that keeps them apart. */
    public static int mix(int a, int b) {
        int h = a * 0x9E3779B9 + b;
        h *= 0x85EBCA6B;
        return h ^ h >>> 15;
    }

    /** This fact with other names for its ends, itself when they keep theirs; the ends can become one, ask before using it. */
    Fact<V, L> rename(Map<V, V> renamed) {
        V s = renamed.getOrDefault(source, source);
        V t = renamed.getOrDefault(target, target);
        return s.equals(source) && t.equals(target) ? this : new Fact<>(s, t, label, false);
    }

    public V source() {
        return source;
    }

    public V target() {
        return target;
    }

    public L label() {
        return label;
    }

    @Override
    public boolean equals(Object object) {
        if (this == object) return true;
        if (!(object instanceof Fact<?, ?> fact)) return false;
        return hashCode == fact.hashCode
               && Objects.equals(source(), fact.source()) && Objects.equals(target(), fact.target());
    }

    @Override
    public int hashCode() {
        return hashCode;
    }

    /**
     * Comparable for one load-bearing reason: {@code java.util.HashMap} treeifies buckets with 8+
     * hash-colliding keys, and inside a treeified bin, keys that are NOT mutually Comparable have their
     * insertion/iteration ties broken by {@code System.identityHashCode} ({@code HashMap.tieBreakOrder})
     * — per-JVM-run order. Facts key every engine map (closure, witness index, history sets); an
     * identity tie-break there is exactly the "identical event trace, different surviving instance"
     * nondeterminism measured on the composed dogfood (docs/design/eventual-info-hierarchy.md §"The trace
     * round"). Order on (source, target), consistent with {@link #equals} (label excluded). V is a
     * {@code Variable} in every engine instantiation, and Variable is Comparable by FQN.
     */
    @Override
    @SuppressWarnings("unchecked")
    public int compareTo(@NotNull Fact<V, L> o) {
        int c = ((Comparable<V>) source).compareTo(o.source);
        if (c != 0) return c;
        return ((Comparable<V>) target).compareTo(o.target);
    }

    public String print(Function<V, String> vertexPrinter) {
        return vertexPrinter.apply(source) + " " + label + " " + vertexPrinter.apply(target);
    }

    @Override
    public @NotNull String toString() {
        return source + " " + label + " " + target;
    }
}
