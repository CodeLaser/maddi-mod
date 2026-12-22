package io.codelaser.maddi.modification.link.impl.graph;

import java.util.Comparator;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.BinaryOperator;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * An optional observer of an {@link IncrementalFixpointEngine}'s mutations, each reported on entry with its
 * arguments, before the engine acts on it. For diagnostics and for replaying an engine elsewhere (e.g. with other
 * vertex objects). Off unless a {@link Factory} is installed; then each new engine asks it for a tap, and a copy
 * asks the original's tap.
 */
public interface EngineTap<V, L> {

    /** Asked once per engine built through the public constructors; may return null (no tap for that engine). */
    interface Factory {
        <V, L> EngineTap<V, L> created(IncrementalFixpointEngine<V, L> engine,
                                       BinaryOperator<L> combine,
                                       BinaryOperator<L> best,
                                       Predicate<L> valid,
                                       Function<L, Integer> scoreFunction,
                                       UnaryOperator<L> reverse,
                                       Function<V, String> vertexPrinter,
                                       Comparator<V> vertexComparator,
                                       Predicate<V> acceptForComposite,
                                       BiPredicate<Fact<V, L>, V> acceptComposite);
    }

    final class Install {
        private static volatile Factory factory;

        private Install() {
        }

        public static void factory(Factory f) {
            factory = f;
        }

        static Factory factory() {
            return factory;
        }
    }

    void setImplicitLabel(L label, Predicate<V> middleOk, BiPredicate<V, V> pairOk);

    void addVertex(V v);

    void addSymmetricEdge(V from, V to, L label, String statementIndex);

    void removeVertices(Set<V> vertices);

    void recompute(Set<V> affected, String statementIndex, Predicate<Fact<V, L>> acceptRemoval);

    void replaceReturnAffected(V from, V to, L currentLabel, L newLabel, String skipStatementIndex,
                               Predicate<Fact<V, L>> acceptRaw);

    void refreshImplicit();

    /** {@code engine.unionWith(other)}; {@code other} is an engine with a tap of its own, or none. */
    void unionWith(IncrementalFixpointEngine<V, L> other);

    /** The tap of {@code copy}, a fresh {@code copy()} of this tap's engine. */
    EngineTap<V, L> copied(IncrementalFixpointEngine<V, L> copy);

    default void removeSymmetricEdge(V from, V to, String statementIndex) {
    }

    /** {@code chargeExtraction}: the work of the links the extraction wrote, against the work ceiling. */
    default void chargeExtraction(int links) {
    }

    /** What {@code drainTouched} returns. */
    default void drained(Set<V> touched) {
    }

    /**
     * The end of the operation reported last, with its result: a {@code Boolean} ({@code addVertex},
     * {@code removeVertices}), an {@code Integer} ({@code addSymmetricEdge}), a {@code Set<V>}
     * ({@code replaceReturnAffected}) or null. An operation that throws (the work ceiling) has no end.
     */
    default void done(Object result) {
    }

    /**
     * One answer of {@code replaceReturnAffected}'s {@code acceptRaw}, as the walk asks it: the walk can reach a
     * pair of the witness index that is in neither the closure nor the raw edges any more.
     */
    default void rawAnswer(V source, V target, boolean accepted) {
    }
}
