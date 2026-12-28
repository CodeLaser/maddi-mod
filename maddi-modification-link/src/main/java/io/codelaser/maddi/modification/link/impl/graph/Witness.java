package io.codelaser.maddi.modification.link.impl.graph;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.jetbrains.annotations.NotNull;

// explains how a certain fact was derived
public sealed interface Witness<V, L>
        permits Witness.DirectWitness, Witness.CompositeWitness {

    Set<Fact<V, L>> support();

    String print(Function<V, String> vertexPrinter);

    /**
     * This derivation with other names for some vertices; itself when it mentions none of them, null when what it
     * derives has become one vertex. An edge with another name is one of the statement of the rename. {@code done}: by identity, the derivations share their parts.
     */
    Witness<V, L> rename(Map<V, V> renamed, String statementIndex, Map<Witness<V, L>, Witness<V, L>> done);

    record DirectWitness<V, L>(Fact<V, L> fact, String statementIndex) implements Witness<V, L> {

        @Override
        public String print(Function<V, String> vertexPrinter) {
            return statementIndex + "(" + fact.print(vertexPrinter) + ")";
        }

        @Override
        public Set<Fact<V, L>> support() {
            return Set.of(fact);
        }

        @Override
        public Witness<V, L> rename(Map<V, V> renamed, String nowAt, Map<Witness<V, L>, Witness<V, L>> done) {
            Fact<V, L> now = fact.rename(renamed);
            return now == fact ? this : now.source().equals(now.target()) ? null : new DirectWitness<>(now, nowAt);
        }
    }

    // DAG of explanations for the reduction engine. NOT a record: the support set — the RAW facts underpinning
    // the derivation — is materialized LAZILY and memoized. Eager materialization built a fresh union set for
    // EVERY candidate composite (including the many that lose the putIfBetter race); on merge-heavy shapes
    // (clone-bench Function18752956's 100-arm switch) that was a dominant cost. The child WITNESSES are held
    // instead: memory is shared across the DAG, and only witnesses whose support is actually queried
    // (doesNotCreateCycle on winners, orphan materialization, dumps) pay for it, once.
    final class CompositeWitness<V, L> implements Witness<V, L> {
        private final Fact<V, L> left;
        private final Fact<V, L> right;
        private final boolean inferred;
        private final Witness<V, L> leftWitness;
        private final Witness<V, L> rightWitness;
        private Set<Fact<V, L>> support;

        private CompositeWitness(Witness<V, L> leftWitness, Witness<V, L> rightWitness,
                                 Fact<V, L> left, Fact<V, L> right, boolean inferred) {
            this.left = left;
            this.right = right;
            this.inferred = inferred;
            this.leftWitness = leftWitness;
            this.rightWitness = rightWitness;
        }

        public static <V, L> CompositeWitness<V, L> of(Witness<V, L> leftWitness,
                                                       Witness<V, L> rightWitness,
                                                       Fact<V, L> left,
                                                       Fact<V, L> right,
                                                       boolean inferred) {
            return new CompositeWitness<>(leftWitness, rightWitness, left, right, inferred);
        }

        public Fact<V, L> left() {
            return left;
        }

        public Fact<V, L> right() {
            return right;
        }

        public boolean inferred() {
            return inferred;
        }

        @Override
        public Set<Fact<V, L>> support() {
            if (support == null) {
                Set<Fact<V, L>> s = new HashSet<>(leftWitness.support());
                s.addAll(rightWitness.support());
                support = s;
            }
            return support;
        }

        @Override
        public Witness<V, L> rename(Map<V, V> renamed, String statementIndex, Map<Witness<V, L>, Witness<V, L>> done) {
            if (done.containsKey(this)) return done.get(this);
            Witness<V, L> leftNow = leftWitness.rename(renamed, statementIndex, done);
            Witness<V, L> rightNow = rightWitness.rename(renamed, statementIndex, done);
            Fact<V, L> l = left.rename(renamed);
            Fact<V, L> r = right.rename(renamed);
            Witness<V, L> now;
            if (leftNow == leftWitness && rightNow == rightWitness && l == left && r == right) now = this;
            else if (l.source().equals(r.target())) now = null;
            // one half says nothing any more: the other is the derivation
            else if (l.source().equals(l.target())) now = rightNow;
            else if (r.source().equals(r.target())) now = leftNow;
            else if (leftNow == null || rightNow == null) now = null;
            else now = new CompositeWitness<>(leftNow, rightNow, l, r, inferred);
            done.put(this, now);
            return now;
        }

        @Override
        public @NotNull String toString() {
            return (inferred ? "*" : "") + "[" + left + ", " + right + "]";
        }

        @Override
        public String print(Function<V, String> vertexPrinter) {
            Set<Fact<V, L>> support = support();
            return (inferred ? "*" : "")
                   + "[" + left.print(vertexPrinter) + ", " + right.print(vertexPrinter) + "]"
                   + (support.size() > 2 ? support.stream()
                    .filter(f -> !f.equals(left) && !f.equals(right))
                    .map(f -> f.print(vertexPrinter))
                    .sorted() // the support set is unordered; sort for deterministic output (dumps, tie-break keys)
                    .collect(Collectors.joining(", ", " support: ", "")) : "");
        }
    }
}
