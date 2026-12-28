package io.codelaser.maddi.modification.link.impl.graph;

import java.util.*;
import java.util.function.BiPredicate;
import java.util.function.BinaryOperator;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.codelaser.maddi.modification.link.impl.Gate;

/*
Features:

1. label function has a reverse and combine; these do not play well together
   e.g. rev(∋ + ∈) = rev(~) != rev(∋)+rev(∈) == X
   it also has a test for valid labels (X is never stored) and a score function (see further)
2. LabeledGraph is symmetric: if a B c is present, then c rev(B) a is present as well
   we do not need to store the reverse graph for efficiency reasons
3. ClosureGraph is symmetric: if a B c is present, then c rev(B) a is present as well
   we do not need to store the reverse graph for efficiency reasons
4. Witnesses keep support history to avoid cyclic reasoning
5. The incremental fixpoint algorithm must have a forward and a backward phase, because the lack of operator symmetry.
   Each phase must do one direction at a time!
6. we prefer direct high value edges over lower value edges, e.g. ← + ∈ is preferred over ∈ + ~
   Their outcome is different!
   As a consequence, the forward propagation must go over the closure rather
   than the graph, because otherwise it cannot find the best combination (it will find 'a' combination).
   See TestDependent,2 for an example, where ∈? finally gets replaced by ∈ because of an already existing combination
   in the closure.
7. the Graph and IdMakeGraph classes try to keep this graph as simple as possible, whilst generally being
   the cause for this graph system being ways too large in complex situations.
8. modifications on certain variables can cause a selection of edges to be removed. This class provides a
   'repair' function to recompute the closure.
9. return values cannot be used to create composite facts, see acceptForComposite, TestSharedVariables

 */
public final class IncrementalFixpointEngine<V, L> {
    private static final Logger LOGGER = LoggerFactory.getLogger(IncrementalFixpointEngine.class);

    private final LabeledGraph<V, L> graph;
    private final Closure<V, L> closure;
    private final WitnessIndex<V, L> witnessIndex;
    private final BinaryOperator<L> combine;
    private final BinaryOperator<L> best;
    private final Predicate<L> valid;
    private final UnaryOperator<L> reverse;
    private final Function<V, String> vertexPrinter;
    private final Comparator<V> vertexComparator;
    private final Predicate<V> acceptForComposite;
    // a derived fact must also be acceptable as a whole (source, target, label); see LinkComputerImpl: no
    // identity, assignment or sharing derived between a variable and its own field path
    private final BiPredicate<Fact<V, L>, V> acceptComposite;
    // EngineTap: an optional observer of the mutations below, null unless EngineTap.Install has a factory
    private EngineTap<V, L> tap;

    // Per-method effort ceiling. The engine lives for ONE method (created in SourceMethodComputer);
    // one pathological method must not consume minutes of CPU and gigabytes of closure (elasticsearch
    // first contact: a single method ground a worker 30+ min and OOM'd the 8G heap; with a per-POP
    // counter the same method then burned 96 min WITHOUT tripping — the explosion lives INSIDE one
    // fact's propagation loops, so the ceiling counts per EDGE VISIT in propagateForward/Backward.
    // Tripping throws the established "cycle protection" contract, which LinkComputerImpl catches and
    // degrades to the method's shallow summary. Opt-out: NOWORKCEILING=1; tune with -Dmaddi.workCeiling=N.
    // The reason is carried on the exception: this ceiling is a BUDGET (raise it and the method may well
    // complete), whereas LinkGraph's round limit is structural, and a degraded corpus needs to tell them apart.
    private static final long WORK_CEILING = Long.getLong("maddi.workCeiling", 10_000_000L);
    private static final boolean NO_WORK_CEILING = Gate.isSet("NOWORKCEILING");
    private static final boolean WITNESS_CHECK = Gate.isSet("WITNESSCHECK");
    /*
     LABELWITNESS (maddi-mod#173, on by default since 2026-12-01, opt-out NOLABELWITNESS): a derivation of a pair that
     the closure already holds with a better label is dropped: it neither replaces the pair's witness nor is queued.
     Without it, the witness index (keyed on the pair, not the label) takes the weaker derivation's witness when it is
     cheaper, and the weaker fact is propagated although the closure keeps the stronger label; whether that happens
     depends on the order of the work (#173: 'messages.§$s ⊇ rv6.§$s' re-derived as '~' through the seed's own mirror,
     then 'message ∈ messages.§$s ∘ ~' = '∈? rv6.§$s').
     */
    private static final boolean LABEL_WITNESS = !Gate.isSet("NOLABELWITNESS");
    /*
     SORTEDSUCC (opt-in, experiment for maddi-mod#173): propagation visits a vertex's successors in the order of their
     printed names instead of hash-map order, as the seeds already are (incrementalUpdate); likewise the orphans of
     materializeWitnessOrphans.
     */
    private static final boolean SORTED_SUCC = Gate.isSet("SORTEDSUCC");
    // INSERTIONORDER: the closure's rows keep insertion order (Closure), so the successors need no sort; the seeds
    // and the orphans still get their canonical order
    private static final boolean CANONICAL = SORTED_SUCC || Closure.INSERTION_ORDER;
    // PRINTDUP=live (#173, diagnostic): two distinct vertices among one statement's seeds that print alike, the tie
    // the canonical order breaks by the vertex comparator; once per printed name and pair, process-wide
    private static final boolean PRINT_DUP_LIVE = "live".equals(Gate.get("PRINTDUP"));
    private static final Set<String> PRINT_DUP_SEEN = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private void printDupLive(List<Fact<V, L>> seeds) {
        Map<String, V> byName = new HashMap<>();
        for (Fact<V, L> f : seeds) {
            for (V v : List.of(f.source(), f.target())) {
                String p = vertexPrinter.apply(v);
                V earlier = byName.putIfAbsent(p, v);
                if (earlier != null && !earlier.equals(v) && PRINT_DUP_SEEN.add(p + " " + earlier + " " + v)) {
                    System.out.println("PRINTDUPLIVE " + p + " | " + earlier + " | " + v + " | seed "
                                       + vertexPrinter.apply(f.source()) + " " + f.label() + " "
                                       + vertexPrinter.apply(f.target()));
                }
            }
        }
    }

    /*
     VERTEXORDER=reverse (maddi-mod#173, diagnostic): every choice the engine makes by the order of its vertices (seeds,
     repairs, ties between witnesses, implicit classes) is made in the reverse order. The closure must not depend on it. Printing keeps its order: it reverses again.
     */
    private static final boolean REVERSE_VERTICES = "reverse".equals(Gate.get("VERTEXORDER"));

    private static <V> Comparator<V> direction(Comparator<V> comparator) {
        return REVERSE_VERTICES && comparator != null ? comparator.reversed() : comparator;
    }

    private Comparator<Fact<V, L>> printedOrder() {
        return direction(Comparator.comparing((Fact<V, L> f) -> vertexPrinter.apply(f.source()))
                .thenComparing(f -> vertexPrinter.apply(f.target())));
    }

    // the canonical order of facts: by printed names, and by the vertices where two print alike; the label is not in it
    private Comparator<Fact<V, L>> factOrder() {
        return printedOrder().thenComparing(Fact::source, vertexComparator).thenComparing(Fact::target, vertexComparator);
    }

    private Iterable<Map.Entry<V, L>> ordered(Iterable<Map.Entry<V, L>> successors) {
        if (!SORTED_SUCC) return successors;
        List<Map.Entry<V, L>> list = new ArrayList<>();
        successors.forEach(e -> list.add(Map.entry(e.getKey(), e.getValue())));
        list.sort(Comparator.comparing((Map.Entry<V, L> e) -> vertexPrinter.apply(e.getKey()))
                .thenComparing(Map.Entry::getKey, vertexComparator));
        return list;
    }

    // LABELWITNESS: the closure already holds the pair with a strictly better label than this derivation's
    private boolean weakerThanStored(Fact<V, L> next) {
        if (!LABEL_WITNESS) return false;
        L stored = closure.label(next.source(), next.target());
        return stored != null && !stored.equals(next.label()) && best.apply(stored, next.label()).equals(stored);
    }
    private long work;

    // LINKTRACE forensics (set by LinkComputerImpl for the matching method): print every seed,
    // propagation step and witness decision. Volatile, off by default; zero overhead when false.
    public static volatile boolean TRACE = false;

    public static void traceOverlap(boolean on) {
        ImplicitOverlap.TRACE = on;
    }

    /*
    Extraction-reuse dirty tracking (remedy A, review 2026-08-05): the endpoints of every CLOSURE-CONTENT
    change (fact added, label upgraded, fact removed) since the last drain. Witness-only changes are
    deliberately NOT tracked: extraction reads closure rows, never witnesses. Drained once per statement by
    WriteLinksAndModification (via Graph.drainDirtyVariables), which closes the set over the link web and
    skips re-extraction for variables outside it.
     */
    private final Set<V> touched = new HashSet<>();

    /*
     CodeLaser/maddi-mod#92: the implicit label ('∩'). It absorbs every composition (anything composed with it gives it
     or nothing), so leaving it out of derivation changes no other fact. Stored as a composite it formed a near-complete
     pairwise set among the variables sharing content with a common one, most of the closure and most of the work.
     With an implicit label set, composites of that label are not derived; direct edges carrying it stay. The facts
     are computed from the rest of the closure, as classes (ImplicitOverlap), once per statement: refreshImplicit is
     called before the statement's links are extracted, and wherever the closure is read for '∩' after a change within
     the statement. Between two refreshes, reads answer from the last classes, filtered on the vertices still present.
     A removal keeps the closure rows of the removed vertices, in both directions, as ghost rows. The next refresh
     computes the classes once with the ghost rows and once without; the survivors of a class of the first that is no
     longer one class in the second are frozen: they stay one group, the way materializeWitnessOrphans keeps derived
     facts as direct edges. One group per class instead of an edge per pair; a frozen group loses its members as
     those are removed in turn.
     */
    private L implicit;
    private long implicitCacheVersion = -1;
    private long refreshedAt = -1;
    private final Map<V, Map<V, L>> implicitCache = new HashMap<>();
    // reversed rows of the vertices no composite targets (a return variable): propagateBackward composes through them
    private Map<V, Map<V, L>> reversedRows;
    private ImplicitOverlap<V, L> currentOverlap;
    private Predicate<V> implicitMiddleOk = _ -> true;
    private BiPredicate<V, V> implicitPairOk = (_, _) -> true;
    private List<List<V>> frozenGroups = new ArrayList<>();

    public void setImplicitLabel(L label, Predicate<V> middleOk, BiPredicate<V, V> pairOk) {
        if (tap != null) tap.setImplicitLabel(label, middleOk, pairOk);
        this.implicit = label;
        this.implicitMiddleOk = middleOk;
        this.implicitPairOk = pairOk;
        implicitCache.clear();
        currentOverlap = null;
        if (tap != null) tap.done(null);
    }

    private static final boolean REBORN_DEAD = System.getenv("NOREBORNDEAD") == null;
    private Set<V> pendingDead = new HashSet<>();
    private Map<V, Map<V, L>> ghostRows = new HashMap<>();

    private void addGhost(V from, V to, L label) {
        ghostRows.computeIfAbsent(from, _ -> new HashMap<>()).merge(to, label, best);
    }

    private void recordGhostRows(Set<V> dead) {
        pendingDead.addAll(dead);
        for (V d : dead) {
            if (reachImplicit()) {
                refreshReach();
                reachRow(d).forEach((to, label) -> {
                    addGhost(d, to, label);
                    if (!dead.contains(to)) addGhost(to, d, reverse.apply(label));
                });
            }
            for (Map.Entry<V, L> e : closure.successors(d)) {
                addGhost(d, e.getKey(), e.getValue());
                // a vertex no composite targets has no incoming row: its reversed row stands in (see buildOverlap)
                if (!acceptForComposite.test(d) && closure.label(e.getKey(), d) == null) {
                    addGhost(e.getKey(), d, reverse.apply(e.getValue()));
                }
            }
        }
        for (V source : closure.sources()) {
            if (dead.contains(source)) continue;
            for (V d : dead) {
                L label = closure.label(source, d);
                if (label != null) addGhost(source, d, label);
            }
        }
    }

    /*
     REACHCHECK (diagnostic for making '≤'/'≥' implicit, as '∩' is): the pairs of the 'down' label ('≥') computed from
     the raw edges of that label and the stored facts of the other labels, compared with the pairs the closure stores.
     A pair starts at a raw edge, or where two stored facts compose into the label through a middle; it grows along
     every stored fact that keeps the label, to the right and to the left, and along itself. 'missing': stored, not
     computed. 'extra': computed, and the closure has no label at all for the pair.
     */
    private L reachDown;
    public static final java.util.concurrent.atomic.AtomicLong REACH_CHECKS = new java.util.concurrent.atomic.AtomicLong(),
            REACH_STORED = new java.util.concurrent.atomic.AtomicLong(),
            REACH_MISSING = new java.util.concurrent.atomic.AtomicLong(),
            REACH_EXTRA = new java.util.concurrent.atomic.AtomicLong();

    public void setReachCheck(L down) {
        this.reachDown = down;
        if (reachImplicit()) closure.enableJournal();
    }

    /*
     REACHIMPLICIT: '≤'/'≥' implicit, as '∩' is (maddi-mod#92). Their composites are not derived or stored; direct
     edges stay. The pairs are computed once per closure version (computeReach) and read through implicitSuccessors,
     which the extraction, the overlap classes and the dirty tracking use. A pair between two survivors that held
     only through a vertex that is removed is kept as a raw edge (removeVertices), as materializeWitnessOrphans
     keeps a stored composite.
     */
    private static final boolean REACH_IMPLICIT = Gate.isSet("REACHIMPLICIT");
    private Map<V, Set<V>> reachGe = Map.of();
    private Map<V, Set<V>> reachGeReverse = Map.of();
    private long reachVersion = -1;

    private boolean reachImplicit() {
        return REACH_IMPLICIT && reachDown != null;
    }

    // statistics (the REACHCHECK/REACHIMPLICIT shutdown line): full computations, incremental ones, their steps
    public static final java.util.concurrent.atomic.AtomicLong REACH_FULL = new java.util.concurrent.atomic.AtomicLong(),
            REACH_INCREMENTAL = new java.util.concurrent.atomic.AtomicLong(),
            REACH_STEPS = new java.util.concurrent.atomic.AtomicLong(),
            REACH_NANOS = new java.util.concurrent.atomic.AtomicLong();
    // raw edges of the label seeded since the last computation (a seed on a pair the closure already labels does
    // not show in the closure's journal)
    private final List<Fact<V, L>> reachPendingRaw = new ArrayList<>();
    private final Map<V, Map<V, L>> reachRowCache = new HashMap<>();
    private Map<L, Map<L, Boolean>> reachCreates = new HashMap<>();

    /*
     Between two computations the closure only grew (its journal has the new pairs): the pairs grow with it, from
     the new facts alone. A changed label or a removal breaks the journal: computed again from nothing.
     */
    private void refreshReach() {
        if (reachVersion == closure.modCount() && reachPendingRaw.isEmpty()) return;
        long t0 = System.nanoTime();
        String savedOp = op;
        if (WORK_OPS) op = "reach";
        List<Fact<V, L>> added = reachVersion < 0 ? null : closure.drainJournal();
        reachVersion = -1; // a ceiling trip half-way leaves no partial result behind
        if (added == null) {
            computeReach();
        } else {
            REACH_INCREMENTAL.incrementAndGet();
            growReach(added);
        }
        reachPendingRaw.clear();
        reachRowCache.clear();
        reachVersion = closure.modCount();
        if (WORK_OPS) op = savedOp;
        REACH_NANOS.addAndGet(System.nanoTime() - t0);
    }

    private L reachLabel(V from, V to) {
        if (reachGe.getOrDefault(from, Set.of()).contains(to)) return reachDown;
        if (reachGeReverse.getOrDefault(from, Set.of()).contains(to)) return reverse.apply(reachDown);
        return null;
    }

    // the row of 'v' with the computed pairs the closure has no label for
    private Map<V, L> reachRow(V v) {
        Set<V> down = reachGe.getOrDefault(v, Set.of());
        Set<V> up = reachGeReverse.getOrDefault(v, Set.of());
        if (down.isEmpty() && up.isEmpty()) return Map.of();
        Map<V, L> cached = reachRowCache.get(v);
        if (cached != null) return cached;
        L upLabel = reverse.apply(reachDown);
        Map<V, L> row = new HashMap<>();
        for (V b : down) if (closure.label(v, b) == null) row.put(b, reachDown);
        for (V a : up) if (closure.label(v, a) == null) row.putIfAbsent(a, upLabel);
        reachRowCache.put(v, row);
        return row;
    }

    private boolean reachOther(L l) {
        return !l.equals(reachDown) && !l.equals(reverse.apply(reachDown)) && (implicit == null || !implicit.equals(l));
    }

    // does 'x' then 'y' compose to the label?
    private boolean reachCreates(L x, L y) {
        return reachCreates.computeIfAbsent(x, _ -> new HashMap<>())
                .computeIfAbsent(y, _ -> reachDown.equals(combine.apply(x, y)));
    }

    private void reachStep() {
        REACH_STEPS.incrementAndGet();
        if (REACH_IMPLICIT) countWork();
    }

    private void reachAdd(V a, V b, V middle, Deque<Fact<V, L>> work) {
        if (a.equals(b)) return;
        Fact<V, L> f = new Fact<>(a, b, reachDown);
        if (middle != null && (!acceptForComposite.test(b) || !acceptComposite.test(f, middle))) return;
        if (reachGe.computeIfAbsent(a, _ -> new HashSet<>()).add(b)) {
            reachGeReverse.computeIfAbsent(b, _ -> new HashSet<>()).add(a);
            work.add(f);
        }
    }

    private void computeReach() {
        REACH_FULL.incrementAndGet();
        closure.drainJournal();
        L down = reachDown;
        L up = reverse.apply(down);
        reachGe = new HashMap<>();
        reachGeReverse = new HashMap<>();
        reachRowCache.clear();
        Deque<Fact<V, L>> work = new ArrayDeque<>();
        for (V v : graph.vertices()) {
            for (Map.Entry<V, L> e : graph.edges(v).entrySet()) {
                if (e.getValue().equals(down)) reachAdd(v, e.getKey(), null, work);
                else if (e.getValue().equals(up)) reachAdd(e.getKey(), v, null, work);
            }
        }
        // creations: two facts of other labels around a middle, by label group
        for (V m : closure.sources()) {
            Map<L, List<V>> byLabel = new HashMap<>();
            for (Map.Entry<V, L> e : closure.successors(m)) {
                if (reachOther(e.getValue())) byLabel.computeIfAbsent(e.getValue(), _ -> new ArrayList<>()).add(e.getKey());
            }
            for (Map.Entry<L, List<V>> in : byLabel.entrySet()) {
                L x = reverse.apply(in.getKey());
                for (Map.Entry<L, List<V>> out : byLabel.entrySet()) {
                    reachStep();
                    if (!reachCreates(x, out.getKey())) continue;
                    for (V s : in.getValue()) {
                        for (V t : out.getValue()) {
                            reachStep();
                            reachAdd(s, t, m, work);
                        }
                    }
                }
            }
        }
        reachFixpoint(work);
    }

    private void growReach(List<Fact<V, L>> added) {
        L down = reachDown;
        L up = reverse.apply(down);
        Deque<Fact<V, L>> work = new ArrayDeque<>();
        for (Fact<V, L> f : reachPendingRaw) {
            if (f.label().equals(down)) reachAdd(f.source(), f.target(), null, work);
            else reachAdd(f.target(), f.source(), null, work);
        }
        for (Fact<V, L> f : added) {
            V m = f.source(), t = f.target();
            L y = closure.label(m, t);
            if (y == null) continue;
            if (y.equals(down) || y.equals(up)) continue; // a raw edge: in reachPendingRaw
            if (!reachOther(y)) continue;
            L ry = reverse.apply(y);
            // creations around 'm' with every other fact of its row
            for (Map.Entry<V, L> e : closure.successors(m)) {
                reachStep();
                L x = e.getValue();
                if (!reachOther(x) || e.getKey().equals(t)) continue;
                if (reachCreates(reverse.apply(x), y)) reachAdd(e.getKey(), t, m, work);
                if (reachCreates(ry, x)) reachAdd(t, e.getKey(), m, work);
            }
            // growth of the pairs that end or start at 'm'
            if (reachCreates(down, y)) {
                for (V a : List.copyOf(reachGeReverse.getOrDefault(m, Set.of()))) {
                    reachStep();
                    reachAdd(a, t, m, work);
                }
            }
            if (down.equals(combine.apply(ry, down))) {
                for (V b : List.copyOf(reachGe.getOrDefault(m, Set.of()))) {
                    reachStep();
                    reachAdd(t, b, m, work);
                }
            }
        }
        reachFixpoint(work);
    }

    private void reachFixpoint(Deque<Fact<V, L>> work) {
        L down = reachDown;
        boolean transitive = down.equals(combine.apply(down, down));
        while (!work.isEmpty()) {
            Fact<V, L> f = work.poll();
            V a = f.source(), b = f.target();
            for (Map.Entry<V, L> e : closure.successors(b)) {
                reachStep();
                if (reachOther(e.getValue()) && reachCreates(down, e.getValue())) reachAdd(a, e.getKey(), b, work);
            }
            for (Map.Entry<V, L> e : closure.successors(a)) {
                reachStep();
                if (reachOther(e.getValue()) && down.equals(combine.apply(reverse.apply(e.getValue()), down))) {
                    reachAdd(e.getKey(), b, a, work);
                }
            }
            if (transitive) {
                for (V c : List.copyOf(reachGe.getOrDefault(b, Set.of()))) {
                    reachStep();
                    reachAdd(a, c, b, work);
                }
                for (V x : List.copyOf(reachGeReverse.getOrDefault(a, Set.of()))) {
                    reachStep();
                    reachAdd(x, b, a, work);
                }
            }
        }
    }

    /*
     PATHCHECK (diagnostic): is the closure a function of the raw edges alone? For every vertex, its row is searched
     over the raw edges: the label of a path is the fold of its edges' labels, the label of a pair the best over its
     paths, a mirror is the reverse of the other direction. Compared with what the closure stores, per label.
     */
    private static final boolean PATH_CHECK = Gate.isSet("PATHCHECK");
    // PATHCHECK=fix: compare with the fixpoint over the raw edges instead of the left-to-right search
    private static final String PATH_DUMP = Gate.get("PATHDUMP");
    // PATHCHECK=ever: the fixpoint over every raw edge ever added, removed vertices and replaced labels included
    private static final boolean PATH_EVER = "ever".equals(Gate.get("PATHCHECK"));
    private final Map<V, Map<V, Set<L>>> everEdges = new HashMap<>();

    private void ever(V from, V to, L label) {
        if (from.equals(to)) return;
        everEdges.computeIfAbsent(from, _ -> new HashMap<>()).computeIfAbsent(to, _ -> new HashSet<>()).add(label);
        everEdges.computeIfAbsent(to, _ -> new HashMap<>()).computeIfAbsent(from, _ -> new HashSet<>()).add(reverse.apply(label));
    }

    private static final boolean PATH_MULTI = PATH_EVER || "multi".equals(Gate.get("PATHCHECK"));
    // PATHCHECK=strict: as 'fix', and a pair of a method's graph that differs from the fixpoint is an error (the
    // ratchet of notes/alias-faces-design.md section 22, meant for COMBOLABELS)
    private static final boolean PATH_STRICT = "strict".equals(Gate.get("PATHCHECK"));
    private static final boolean PATH_FIXPOINT = PATH_MULTI || PATH_STRICT || "fix".equals(Gate.get("PATHCHECK"));
    public static final Map<String, Long> PATH_STATS = new java.util.concurrent.ConcurrentHashMap<>();

    private Map<V, Map<V, L>> pathSearchRows() {
        Map<V, Map<V, L>> rows = new HashMap<>();
        for (V a : graph.vertices()) {
            Map<V, L> row = new HashMap<>();
            Set<Fact<V, L>> seen = new HashSet<>();
            Deque<Fact<V, L>> todo = new ArrayDeque<>();
            for (Map.Entry<V, L> e : graph.successors(a)) {
                if (a.equals(e.getKey())) continue;
                Fact<V, L> f = new Fact<>(a, e.getKey(), e.getValue());
                if (seen.add(f)) todo.add(f);
            }
            while (!todo.isEmpty()) {
                Fact<V, L> f = todo.poll();
                row.merge(f.target(), f.label(), best);
                if (isImplicit(f.label())) continue;
                for (Map.Entry<V, L> e : graph.successors(f.target())) {
                    V c = e.getKey();
                    if (c.equals(a) || isImplicit(e.getValue())) continue;
                    L n = combine.apply(f.label(), e.getValue());
                    if (!valid.test(n) || isImplicit(n) || !acceptForComposite.test(c)) continue;
                    Fact<V, L> next = new Fact<>(a, c, n);
                    if (!acceptComposite.test(next, f.target())) continue;
                    if (seen.add(next)) todo.add(next);
                }
            }
            rows.put(a, row);
        }
        return rows;
    }

    /*
     The closure computed from the raw edges alone, to a fixpoint: every stored pair composes with every pair of
     its target, in any grouping, where the search above folds a path from left to right only. The composition is
     not associative ('≻ . (← . ≺ . → . ≺)' is '≈', folded from the left it is not), so the two differ.
     */
    private Map<V, Map<V, Set<L>>> pathFixpointSets() {
        Map<V, Map<V, Set<L>>> rows = new HashMap<>();
        Deque<Fact<V, L>> todo = new ArrayDeque<>();
        if (PATH_EVER) {
            everEdges.forEach((a, row) -> row.forEach((b, ls) -> ls.forEach(l -> pathFixpointAdd(rows, todo,
                    new Fact<>(a, b, l)))));
        } else for (V a : graph.vertices()) {
            for (Map.Entry<V, L> e : graph.successors(a)) {
                if (!a.equals(e.getKey())) pathFixpointAdd(rows, todo, new Fact<>(a, e.getKey(), e.getValue()));
            }
        }
        while (!todo.isEmpty()) {
            Fact<V, L> f = todo.poll();
            if (!rows.get(f.source()).get(f.target()).contains(f.label()) || isImplicit(f.label())) continue;
            // forward: f, then a pair of its target
            rows.getOrDefault(f.target(), Map.of()).entrySet().stream()
                    .flatMap(e -> e.getValue().stream().map(l -> Map.entry(e.getKey(), l))).toList()
                    .forEach(e -> pathFixpointCompose(rows, todo, f.source(), f.target(), e.getKey(), f.label(), e.getValue()));
            // backward: a pair ending in f's source, then f
            for (V p : List.copyOf(rows.keySet())) {
                Set<L> ls = rows.get(p).get(f.source());
                if (ls != null) for (L l : List.copyOf(ls)) pathFixpointCompose(rows, todo, p, f.source(), f.target(), l, f.label());
            }
            // the loops of its two ends
            L atTarget = loops.get(f.target());
            if (atTarget != null) pathFixpointCompose(rows, todo, f.source(), f.target(), f.target(), f.label(), atTarget);
            L atSource = loops.get(f.source());
            if (atSource != null) pathFixpointCompose(rows, todo, f.source(), f.source(), f.target(), atSource, f.label());
        }
        return rows;
    }

    private void pathFixpointCompose(Map<V, Map<V, Set<L>>> rows, Deque<Fact<V, L>> todo, V a, V m, V c, L first, L second) {
        if (c.equals(a) || isImplicit(first) || isImplicit(second)) return;
        L n = restrict(combine.apply(first, second), a, c, m);
        if (n == null || !valid.test(n) || isImplicit(n) || !acceptForComposite.test(c)) return;
        Fact<V, L> next = new Fact<>(a, c, n);
        if (split == null && !acceptComposite.test(next, m)) return; // per member in 'restrict' otherwise
        String why = PATH_DUMP == null ? null : vertexPrinter.apply(a) + " " + first + " " + vertexPrinter.apply(m) + " "
                + second + " " + vertexPrinter.apply(c);
        if (pathFixpointAdd(rows, todo, next) && why != null) pathWhy.computeIfAbsent(next, _ -> new ArrayList<>()).add(n + " = " + why);
        L r = reverse.apply(n);
        if (!isImplicit(r) && valid.test(r) && acceptForComposite.test(a)) {
            Fact<V, L> mirror = new Fact<>(c, a, r);
            if (pathFixpointAdd(rows, todo, mirror) && why != null) pathWhy.computeIfAbsent(mirror, _ -> new ArrayList<>()).add(r + " = mirror of " + why);
        }
    }

    // PATHCHECK=multi keeps every label of a pair, PATHCHECK=fix the best one only
    private final Map<Fact<V, L>, List<String>> pathWhy = new HashMap<>();

    private boolean pathFixpointAdd(Map<V, Map<V, Set<L>>> rows, Deque<Fact<V, L>> todo, Fact<V, L> f) {
        Set<L> set = rows.computeIfAbsent(f.source(), _ -> new HashMap<>()).computeIfAbsent(f.target(), _ -> new HashSet<>());
        if (PATH_MULTI) {
            boolean added = set.add(f.label());
            if (added) todo.add(f);
            return added;
        }
        L now = set.isEmpty() ? null : set.iterator().next();
        L merged = now == null ? f.label() : best.apply(now, f.label());
        if (!merged.equals(now)) {
            set.clear();
            set.add(merged);
            todo.add(new Fact<>(f.source(), f.target(), merged));
            return true;
        }
        return false;
    }

    private void checkPaths() {
        pathWhy.clear();
        Map<V, Map<V, Set<L>>> sets = PATH_FIXPOINT ? pathFixpointSets() : Map.of();
        if (PATH_MULTI) {
            // every set of labels one pair holds, the same label on both sides once ('a ≻ b' is 'b ≺ a')
            sets.forEach((x, row) -> row.forEach((y, ls) -> {
                if (!graph.isKnown(x) || !graph.isKnown(y) || vertexPrinter.apply(x).compareTo(vertexPrinter.apply(y)) > 0) return;
                String key = ls.stream().map(String::valueOf).sorted().collect(java.util.stream.Collectors.joining(" "));
                PATH_SETS.merge(key, 1L, Long::sum);
                PATH_SET_EXAMPLES.putIfAbsent(key, vertexPrinter.apply(x) + " -> " + vertexPrinter.apply(y));
            }));
        }
        Map<V, Map<V, L>> rows;
        if (PATH_FIXPOINT) {
            rows = new HashMap<>();
            sets.forEach((a, row) -> row.forEach((b, ls) -> ls.stream().reduce(best::apply)
                    .ifPresent(l -> rows.computeIfAbsent(a, _ -> new HashMap<>()).put(b, l))));
        } else {
            rows = pathSearchRows();
        }
        Map<V, Map<V, L>> mirrored = new HashMap<>();
        rows.forEach((a, row) -> row.forEach((b, l) -> {
            mirrored.computeIfAbsent(a, _ -> new HashMap<>()).merge(b, l, best);
            L r = reverse.apply(l);
            if (!isImplicit(r) && valid.test(r) && acceptForComposite.test(a)) {
                mirrored.computeIfAbsent(b, _ -> new HashMap<>()).merge(a, r, best);
            }
        }));
        PATH_STATS.merge("checks", 1L, Long::sum);
        for (V a : graph.vertices()) {
            Map<V, L> searched = mirrored.getOrDefault(a, Map.of());
            Set<V> targets = new HashSet<>(searched.keySet());
            closure.successors(a).forEach(e -> targets.add(e.getKey()));
            for (V b : targets) {
                if (PATH_EVER && !graph.isKnown(b)) continue;
                L stored = closure.label(a, b);
                L found = searched.get(b);
                if (stored != null && isImplicit(stored)) stored = null;
                if (found != null && isImplicit(found)) found = null;
                if (stored == null && found == null) continue;
                String kind = stored == null ? "extra " + found : found == null ? "missing " + stored
                        : stored.equals(found) ? "same" : "differs " + stored + " searched " + found;
                if (!kind.equals("same")) {
                    String cause;
                    if (stored == null) {
                        cause = closure.label(a, b) != null ? "pair is implicit in the closure" : "pair absent";
                    } else {
                        Witness<V, L> w = witnessIndex.get(new Fact<>(a, b, stored));
                        String wk = w == null ? "no witness"
                                : w instanceof Witness.DirectWitness<V, L> d ? ("mat".equals(d.statementIndex())
                                ? "materialised" : "direct") : "composite";
                        boolean edge = graph.edges(a).containsKey(b) || graph.edges(b).containsKey(a);
                        if (found == null) {
                            cause = wk + (edge ? ", raw edge" : ", no raw edge") + (pathConnected(a, b) ? ", connected"
                                    : ", not connected");
                        } else {
                            L both = best.apply(stored, found);
                            cause = wk + (edge ? ", raw edge" : ", no raw edge") + (both.equals(found) ? ", search stronger"
                                    : both.equals(stored) ? ", stored stronger" : ", incomparable");
                        }
                    }
                    kind = kind + " | " + cause;
                    if (stored != null && sets.getOrDefault(a, Map.of()).getOrDefault(b, Set.of()).contains(stored)) {
                        kind = "among the labels: stored " + stored + " best " + found;
                    }
                    if (PATH_DUMP != null && (vertexPrinter.apply(a) + " -> " + vertexPrinter.apply(b)).equals(PATH_DUMP)) {
                        StringBuilder sb = new StringBuilder("PATHDUMP " + kind + "\n");
                        if (stored != null) sb.append("  witness ").append(witnessIndex.print(vertexPrinter, new Fact<>(a, b, stored))).append('\n');
                        for (V v : graph.vertices()) {
                            for (Map.Entry<V, L> e : graph.successors(v)) {
                                sb.append("  raw ").append(vertexPrinter.apply(v)).append(' ').append(e.getValue()).append(' ')
                                        .append(vertexPrinter.apply(e.getKey())).append('\n');
                            }
                        }
                        for (V v : graph.vertices()) {
                            mirrored.getOrDefault(v, Map.of()).forEach((t, l) -> sb.append("  fix ").append(vertexPrinter.apply(v))
                                    .append(' ').append(l).append(' ').append(vertexPrinter.apply(t)).append(" stored ")
                                    .append(closure.label(v, t)).append("   ")
                                    .append(pathWhy.getOrDefault(new Fact<>(v, t, l), List.of())).append('\n'));
                        }
                        System.out.println(sb);
                    }
                    if (PATH_CONTEXT != null) {
                        // per method, the smallest graph in which a pair differs, and that pair
                        int size = graph.vertices().size();
                        String where = vertexPrinter.apply(a) + " -> " + vertexPrinter.apply(b);
                        String k = kind;
                        PATH_SMALLEST.merge(String.valueOf(PATH_CONTEXT.get()), new Object[]{size, k, where},
                                (x, y) -> (int) x[0] <= (int) y[0] ? x : y);
                    }
                    List<String> ex = PATH_EXAMPLES.computeIfAbsent(kind, _ -> Collections.synchronizedList(new ArrayList<>()));
                    if (ex.size() < 3) {
                        ex.add(vertexPrinter.apply(a) + " -> " + vertexPrinter.apply(b)
                               + (stored == null ? "" : "   " + witnessIndex.print(vertexPrinter, new Fact<>(a, b, stored))));
                    }
                }
                // 'unit:' for a check outside the link computer's methods: the engine's own tests, with other labels
                boolean inMethod = PATH_CONTEXT != null && !"?".equals(PATH_CONTEXT.get());
                PATH_STATS.merge(inMethod ? kind : "unit: " + kind, 1L, Long::sum);
                if (PATH_STRICT && inMethod && !kind.equals("same")) {
                    throw new AssertionError("The closure is not the fixpoint of its raw edges in " + PATH_CONTEXT.get()
                                             + ": " + vertexPrinter.apply(a) + " -> " + vertexPrinter.apply(b) + ", " + kind);
                }
            }
        }
    }

    public static volatile java.util.function.Supplier<String> PATH_CONTEXT;
    public static final Map<String, Object[]> PATH_SMALLEST = new java.util.concurrent.ConcurrentHashMap<>();
    public static final Map<String, Long> PATH_SETS = new java.util.concurrent.ConcurrentHashMap<>();
    public static final Map<String, String> PATH_SET_EXAMPLES = new java.util.concurrent.ConcurrentHashMap<>();
    public static final Map<String, List<String>> PATH_EXAMPLES = new java.util.concurrent.ConcurrentHashMap<>();

    private boolean pathConnected(V a, V b) {
        Set<V> seen = new HashSet<>(Set.of(a));
        Deque<V> todo = new ArrayDeque<>(List.of(a));
        while (!todo.isEmpty()) {
            V v = todo.poll();
            for (Map.Entry<V, L> e : graph.successors(v)) {
                if (e.getKey().equals(b)) return true;
                if (seen.add(e.getKey())) todo.add(e.getKey());
            }
        }
        return false;
    }

    private void checkReach() {
        computeReach();
        L down = reachDown;
        Map<V, Set<V>> ge = reachGe;
        REACH_CHECKS.incrementAndGet();
        List<String> missing = new ArrayList<>();
        List<String> extra = new ArrayList<>();
        for (V a : closure.sources()) {
            for (Map.Entry<V, L> e : closure.successors(a)) {
                if (!e.getValue().equals(down)) continue;
                REACH_STORED.incrementAndGet();
                if (!ge.getOrDefault(a, Set.of()).contains(e.getKey())) {
                    REACH_MISSING.incrementAndGet();
                    if (missing.size() < 3) missing.add(vertexPrinter.apply(a) + " " + down + " " + vertexPrinter.apply(e.getKey())
                            + "   " + witnessIndex.print(vertexPrinter, new Fact<>(a, e.getKey(), down)));
                }
            }
        }
        ge.forEach((a, bs) -> {
            for (V b : bs) {
                if (closure.label(a, b) == null) {
                    REACH_EXTRA.incrementAndGet();
                    if (extra.size() < 3) extra.add(vertexPrinter.apply(a) + " " + down + " " + vertexPrinter.apply(b));
                }
            }
        });
        if (!missing.isEmpty() || !extra.isEmpty()) {
            System.out.println("REACHCHECK missing " + missing + " extra " + extra);
        }
    }

    public void refreshImplicit() {
        clean();
        if (tap == null) {
            refreshImplicit0();
            return;
        }
        tap.refreshImplicit();
        refreshImplicit0();
        tap.done(null);
    }

    private void refreshImplicit0() {
        if (WORK_OPS) op = "refreshImplicit";
        if (implicit == null) return;
        // nothing changed since the last refresh
        if (currentOverlap != null && refreshedAt == closure.modCount() && ghostRows.isEmpty()
            && pendingDead.isEmpty()) return;
        Set<V> alive0 = graph.vertices();
        if (REBORN_DEAD && !pendingDead.isEmpty()) {
            // #175: a vertex removed since the last refresh and present again is a new variable of the same name (a
            // reassigned local: 'r = of(elements[0]); r = construct(other)'): it survives nothing of the old one, or
            // the old value's class froze into a group with it ('0:elements[0] ∩ r')
            Set<V> live = new HashSet<>(alive0);
            live.removeAll(pendingDead);
            alive0 = live;
        }
        Set<V> alive = alive0;
        reversedRows = null;
        if (reachImplicit()) refreshReach();
        // with the frozen groups as they are: a group of a removed vertex still joins what that vertex linked
        ImplicitOverlap<V, L> before = ghostRows.isEmpty() ? null : buildOverlap(ghostRows);
        if (!pendingDead.isEmpty()) {
            List<List<V>> kept = new ArrayList<>();
            for (List<V> g : frozenGroups) {
                List<V> live = g.stream().filter(alive::contains).toList();
                if (live.size() >= 2) kept.add(live);
            }
            frozenGroups = kept;
        }
        ImplicitOverlap<V, L> now = buildOverlap(Map.of());
        if (before != null) {
            Set<V> ghosts = ghostRows.keySet();
            List<List<V>> newGroups = new ArrayList<>();
            for (Set<V> cls : before.classes()) {
                if (Collections.disjoint(cls, ghosts)) continue;
                List<V> survivors = cls.stream().filter(alive::contains).sorted(vertexComparator).toList();
                if (survivors.size() < 2) continue;
                V first = survivors.getFirst();
                if (!survivors.stream().allMatch(v -> v.equals(first) || now.overlap(first, v))) {
                    newGroups.add(survivors);
                }
            }
            before.leafPairs().forEach((l1, others) -> {
                if (!alive.contains(l1)) return;
                for (V l2 : others) {
                    if (alive.contains(l2) && vertexComparator.compare(l1, l2) < 0 && !now.overlap(l1, l2)) {
                        newGroups.add(List.of(l1, l2));
                    }
                }
            });
            if (!newGroups.isEmpty()) {
                newGroups.sort(Comparator.comparing((List<V> g) -> g.stream().map(vertexPrinter)
                        .collect(Collectors.joining(","))));
                frozenGroups = new ArrayList<>(frozenGroups);
                frozenGroups.addAll(newGroups);
                newGroups.forEach(touched::addAll);
                currentOverlap = buildOverlap(Map.of());
            } else {
                currentOverlap = now;
            }
        } else {
            currentOverlap = now;
        }
        pendingDead = new HashSet<>();
        ghostRows = new HashMap<>();
        refreshedAt = closure.modCount();
        implicitCache.clear();
        implicitCacheVersion = closure.modCount();
        if (reachDown != null && !REACH_IMPLICIT) checkReach();
        if (PATH_CHECK) checkPaths();
    }

    /*
     Combination labels (gate COMBOLABELS of the link computer): a label can be the combination of several, 'split'
     gives its members and 'best' joins them. A composite is filtered member by member, a pair is composed with the
     whole label its closure holds, the raw edge of a pair holds the join of what was submitted, and a reader
     outside the engine sees 'outward' of a label.
     */
    private Function<L, List<L>> split;
    private UnaryOperator<L> outward;

    // all a label says: its members and what they imply (what 'restrict' asks the filters about)
    private Function<L, List<L>> implied;

    /*
     Self-edges (notes section 35; gate NOSELFEDGES, and SELFEDGES=raw for the raw edges' loops only). When variables collapse into one, the raw edge between two of
     them would go from the shared variable to itself. What it says beyond the assignment ('rv ←∈ sv': the returned
     object may also be an element of the selector's content) stays, as the vertex's loop: a raw edge that is no
     pair of the closure. A fact that ends at the vertex composes with the loop, and so does one that starts there.
     Every path before the rename is then a path after it, and the closure is the fixpoint of the raw edges and the
     loops.
     */
    private final Map<V, L> loops = new HashMap<>();
    // the part of a raw label that stays on a loop, null when none
    private UnaryOperator<L> loopLabel;

    private boolean loopsFromClosure;

    public void setLoopLabel(UnaryOperator<L> loopLabel, boolean fromClosure) {
        this.loopLabel = loopLabel;
        this.loopsFromClosure = fromClosure;
    }

    public Map<V, L> loops() {
        return loops;
    }

    /*
     An edge that arrives when its two ends are one vertex already (two members of one group): what a rename makes
     of an edge that came before the group. The same loop whichever came first (notes section 37).
     */
    public boolean addSelfEdge(V v, L label) {
        boolean added = addVertex(v);
        if (loopLabel == null) return added;
        L now = loops.get(v);
        addLoop(v, label);
        addLoop(v, reverse.apply(label));
        L after = loops.get(v);
        if (after == null || after.equals(now)) return added;
        if (!stale) {
            exact("loop", () -> saturate(closure.factStream().filter(x -> x.source().equals(v) || x.target().equals(v)).toList()));
        } else if (staleAround != null) {
            // stale around a part: the vertex is of what is recomputed, or its new loop is never composed with
            staleAround.add(v);
        }
        return true;
    }

    /*
     DERIVEDLOOPS (experiment, notes section 37): a path from a vertex back to itself is a loop of that vertex, as
     the raw edge between two members of a group is. Without it, what two variables hold between them before they
     become one is on the loop, and what would have been derived between them after is nowhere: the closure
     depends on whether an edge came before the group or after.
     */
    private static final boolean DERIVED_LOOPS = Gate.isSet("DERIVEDLOOPS");

    private void derivedLoop(V v, L label, Deque<Fact<V, L>> queue) {
        L now = loops.get(v);
        addLoop(v, label);
        L after = loops.get(v);
        if (after == null || after.equals(now)) return;
        countWork();
        List<Fact<V, L>> at = new ArrayList<>();
        for (Map.Entry<V, L> e : closure.successors(v)) at.add(new Fact<>(v, e.getKey(), e.getValue()));
        for (Map.Entry<V, L> e : predecessors(v)) at.add(new Fact<>(e.getKey(), v, e.getValue()));
        for (Fact<V, L> f : at) throughLoops(f, queue);
    }

    private void addLoop(V v, L label) {
        if (loopLabel == null) return;
        L l = loopLabel.apply(label);
        if (l != null) loops.merge(v, l, best::apply);
    }

    // 'fact' through the loop of its target, and through that of its source
    private void throughLoops(Fact<V, L> fact, Deque<Fact<V, L>> queue) {
        if (loops.isEmpty() || isImplicit(fact.label())) return;
        V s = fact.source(), t = fact.target();
        if (!acceptForComposite.test(t)) return;
        L next = null;
        L atTarget = loops.get(t);
        if (atTarget != null) {
            L n = restrict(combine.apply(fact.label(), atTarget), s, t, t);
            if (n != null && derivable(n)) next = n;
        }
        L atSource = loops.get(s);
        if (atSource != null) {
            L n = restrict(combine.apply(atSource, fact.label()), s, t, s);
            if (n != null && derivable(n)) next = next == null ? n : best.apply(next, n);
        }
        if (next == null) return;
        countWork();
        if (closure.add(s, t, next)) {
            touch(fact);
            queue.addLast(fact);
        }
        V middle = atTarget != null ? t : s;
        L back = restrict(reverse.apply(next), t, s, middle);
        if (back == null || !derivable(back) || !acceptForComposite.test(s)) return;
        Fact<V, L> mirror = new Fact<>(t, s, back);
        if (closure.add(t, s, back)) {
            touch(mirror);
            // a pair needs a witness to be composed; a direct one names its own pair
            Witness<V, L> w = witnessIndex.get(fact);
            if (w != null && witnessIndex.get(mirror) == null) {
                witnessIndex.putIfBetter(mirror, w instanceof Witness.DirectWitness<V, L> dw
                        ? new Witness.DirectWitness<>(mirror, dw.statementIndex()) : w);
            }
            queue.addLast(mirror);
        }
    }

    public void setCombination(Function<L, List<L>> split, Function<L, List<L>> implied, UnaryOperator<L> outward) {
        this.split = split;
        this.implied = implied;
        this.outward = outward;
    }

    // the members of the label that a composite from 'a' to 'c' over 'middle' may hold, joined; null when none
    private L restrict(L label, V a, V c, V middle) {
        if (split == null || a.equals(c)) return label;
        L res = null;
        for (L m : implied.apply(label)) {
            if (derivable(m) && acceptComposite.test(new Fact<>(a, c, m), middle)) res = res == null ? m : best.apply(res, m);
        }
        return res;
    }

    private Iterable<Map.Entry<V, L>> out(Iterable<Map.Entry<V, L>> entries) {
        if (outward == null) return entries;
        List<Map.Entry<V, L>> list = new ArrayList<>();
        entries.forEach(e -> list.add(Map.entry(e.getKey(), outward.apply(e.getValue()))));
        return list;
    }

    private boolean derivable(L label) {
        return valid.test(label) && (implicit == null || !implicit.equals(label))
               && !(reachImplicit() && (label.equals(reachDown) || label.equals(reverse.apply(reachDown))));
    }

    /*
     CodeLaser/maddi-mod#285, opt-in gate FRUITLESSFREE: two labels whose composition gives nothing ('≤ ∘ ≥'), or the implicit
     '∩', are skipped before the step is counted. Half the steps of the methods that are over the work ceiling were of this
     kind. No fact depends on it: without combination labels the outcome is a function of the two labels, and both loops
     drop it. What changes is which methods stay under the ceiling. Settable for tests.
     */
    public static volatile boolean fruitlessFree = Gate.isSet("FRUITLESSFREE");

    /*
     CodeLaser/maddi-mod#285, opt-in QUEUECHANGED: a derived link is composed with its neighbours when it is new or has a better
     label, not each time only its witness is replaced. What it composes to, and the cost of those witnesses, depends on the
     labels; its own witness is asked for in the check against cycles only. In the methods over the work ceiling a witness was
     replaced 2 to 4 times per link that changed. Settable for tests.
     */
    public static volatile boolean QUEUE_CHANGED = Gate.isSet("QUEUECHANGED");

    private boolean fruitless(L first, L second) {
        if (split != null || DERIVED_LOOPS && loopLabel != null) return false;
        L combined = combine.apply(first, second);
        return combined == null || !derivable(combined);
    }

    private boolean isImplicit(L label) {
        return implicit != null && implicit.equals(label);
    }

    private void touch(Fact<V, L> fact) {
        touched.add(fact.source());
        touched.add(fact.target());
    }

    /** Vertices whose closure content changed since the previous drain. Returns a fresh mutable set. */
    public Set<V> drainTouched() {
        clean();
        Set<V> copy = new HashSet<>(touched);
        touched.clear();
        if (tap != null) tap.drained(copy);
        return copy;
    }

    // LINKTRACEONLY=<regex>: of the trace, only the events in which the regex is found
    private static final java.util.regex.Pattern TRACE_ONLY = System.getenv("LINKTRACEONLY") == null ? null
            : java.util.regex.Pattern.compile(System.getenv("LINKTRACEONLY"));

    public static void lt(String message) {
        if (TRACE_ONLY != null && !TRACE_ONLY.matcher(message).find()) return;
        System.out.println("LT " + message);
    }

    /*
     DIAGNOSTIC: WORKOPS=<fqn substring> (read by LinkComputerImpl): the work of a matching method per public operation
     of the engine (the last one entered: an operation called from another one is charged to itself).
     */
    public static final boolean WORK_OPS = System.getenv("WORKOPS") != null;
    private String op = "other";
    private Map<String, Long> workPerOp = new java.util.TreeMap<>();

    // with WORKOPS: every visit of a propagation by phase (inference, optimization), direction and outcome
    private Map<String, Long> workDetail = new java.util.TreeMap<>();

    public Map<String, Long> workDetail() {
        return workDetail;
    }

    private void detail(boolean optimize, char direction, String outcome, L label) {
        if (WORK_OPS) {
            workDetail.merge((optimize ? "opt-" : "inf-") + direction + " " + outcome + (label == null ? "" : " " + label),
                    1L, Long::sum);
        }
    }

    public Map<String, Long> workPerOp() {
        return workPerOp;
    }

    private void countWork() {
        if (WORK_OPS) workPerOp.merge(op, 1L, Long::sum);
        if (!NO_WORK_CEILING && ++work > WORK_CEILING) {
            throw new DegradedAnalysisException(DegradedAnalysisException.Reason.WORK_CEILING);
        }
    }

    public IncrementalFixpointEngine(BinaryOperator<L> combine,
                                     BinaryOperator<L> best,
                                     Predicate<L> valid,
                                     Function<L, Integer> scoreFunction,
                                     UnaryOperator<L> reverse,
                                     Function<V, String> vertexPrinter,
                                     Comparator<V> vertexComparator,
                                     Predicate<V> acceptForComposite) {
        this(combine, best, valid, scoreFunction, reverse, vertexPrinter, vertexComparator, acceptForComposite,
                (_, _) -> true);
    }

    public IncrementalFixpointEngine(BinaryOperator<L> combine,
                                     BinaryOperator<L> best,
                                     Predicate<L> valid,
                                     Function<L, Integer> scoreFunction,
                                     UnaryOperator<L> reverse,
                                     Function<V, String> vertexPrinter,
                                     Comparator<V> vertexComparator,
                                     Predicate<V> acceptForComposite,
                                     BiPredicate<Fact<V, L>, V> acceptComposite) {
        this(new LabeledGraph<>(), new Closure<>(best), new WitnessIndex<>(scoreFunction, direction(vertexComparator)),
                combine, best, valid, reverse, vertexPrinter, direction(vertexComparator), acceptForComposite,
                acceptComposite);
        EngineTap.Factory factory = EngineTap.Install.factory();
        if (factory != null) {
            tap = factory.created(this, combine, best, valid, scoreFunction, reverse, vertexPrinter,
                    vertexComparator, acceptForComposite, acceptComposite);
        }
    }

    private IncrementalFixpointEngine(LabeledGraph<V, L> graph,
                                      Closure<V, L> closure,
                                      WitnessIndex<V, L> witnessIndex,
                                      BinaryOperator<L> combine,
                                      BinaryOperator<L> best,
                                      Predicate<L> valid,
                                      UnaryOperator<L> reverse,
                                      Function<V, String> vertexPrinter,
                                      Comparator<V> vertexComparator,
                                      Predicate<V> acceptForComposite,
                                      BiPredicate<Fact<V, L>, V> acceptComposite) {
        this.graph = graph;
        this.closure = closure;
        this.witnessIndex = witnessIndex;
        this.combine = Objects.requireNonNull(combine);
        this.valid = Objects.requireNonNull(valid);
        this.best = Objects.requireNonNull(best);
        this.reverse = Objects.requireNonNull(reverse);
        this.vertexPrinter = vertexPrinter;
        this.vertexComparator = vertexComparator;
        this.acceptForComposite = acceptForComposite;
        this.acceptComposite = Objects.requireNonNull(acceptComposite);
    }

    /*
     An independent copy of the state: base edges, closure, witnesses, the work count and the touched set. The
     copy has no vertex listener; its owner registers one (and rebuilds whatever index the listener maintains).
     */
    public IncrementalFixpointEngine<V, L> copy() {
        clean();
        IncrementalFixpointEngine<V, L> copy = new IncrementalFixpointEngine<>(graph.copy(), closure.copy(),
                witnessIndex.copy(), combine, best, valid, reverse, vertexPrinter, vertexComparator,
                acceptForComposite, acceptComposite);
        copy.work = work;
        copy.twins = twins;
        copy.twinJoined = twinJoined;
        copy.split = split;
        copy.implied = implied;
        copy.outward = outward;
        everEdges.forEach((a, row) -> row.forEach((b, ls) -> copy.everEdges.computeIfAbsent(a, _ -> new HashMap<>())
                .put(b, new HashSet<>(ls))));
        if (WORK_OPS) copy.workPerOp = new java.util.TreeMap<>(workPerOp);
        if (WORK_OPS) copy.workDetail = new java.util.TreeMap<>(workDetail);
        copy.extractionWork = extractionWork;
        copy.extracted.putAll(extracted);
        copy.touched.addAll(touched);
        copy.implicit = implicit;
        copy.loopLabel = loopLabel;
        copy.loopsFromClosure = loopsFromClosure;
        copy.loops.putAll(loops);
        copy.reachDown = reachDown;
        copy.reachVersion = -1;
        if (copy.reachImplicit()) copy.closure.enableJournal();
        copy.implicitMiddleOk = implicitMiddleOk;
        copy.implicitPairOk = implicitPairOk;
        copy.frozenGroups = new ArrayList<>(frozenGroups);
        // the classes themselves are never changed, only replaced: share them
        copy.currentOverlap = currentOverlap;
        copy.refreshedAt = refreshedAt;
        copy.pendingDead = new HashSet<>(pendingDead);
        ghostRows.forEach((v, row) -> copy.ghostRows.put(v, new HashMap<>(row)));
        if (tap != null) copy.tap = tap.copied(copy);
        return copy;
    }

    /*
     The JOIN of two alternatives: base edges, closure facts and witnesses of 'other' added to this engine, without
     propagation. Both engines are closed; their union is deliberately NOT re-closed, because a composition of a
     fact of one alternative with a fact of another describes no execution. A pair present in both gets the best
     label, which is also what linking the alternatives one after the other into one engine produced.
     The implicit '∩' is computed on the union, and therefore does compose a fact of one alternative with a fact of
     another (TestImplicitSnapshotJoin, test5; measured on four corpora, one verdict depends on it).
     */
    public void unionWith(IncrementalFixpointEngine<V, L> other) {
        if (split == null || !LAZY) {
            clean();
            other.clean();
        }
        if (tap != null) tap.unionWith(other);
        unionWith0(other);
        if (tap != null) tap.done(null);
    }

    private void unionWith0(IncrementalFixpointEngine<V, L> other) {
        if (WORK_OPS) op = "union";
        twinJoined = true;
        graph.unionWith(other.graph, best);
        // the pairs this side gets or sees raised: with both sides closed, only they can compose into anything new
        List<Fact<V, L>> raised = new ArrayList<>();
        boolean saturateNow = split != null && LAZY && EAGER_JOIN && !stale && !other.stale;
        if (saturateNow) {
            other.closure.factStream().toList().forEach(x -> {
                if (closure.add(x.source(), x.target(), x.label())) raised.add(x);
            });
        } else closure.unionWith(other.closure);
        witnessIndex.unionWith(other.witnessIndex);
        for (List<V> g : other.frozenGroups) if (!frozenGroups.contains(g)) frozenGroups.add(g);
        pendingDead.addAll(other.pendingDead);
        refreshedAt = -1;
        other.ghostRows.forEach((v, row) -> row.forEach((to, label) -> addGhost(v, to, label)));
        implicitCache.clear();
        touched.addAll(other.touched);
        touched.addAll(other.graph.vertices());
        // with combination labels the join is the closure of the union: a function of the edges, where the union
        // of the closures depends on whether an edge came before or after the join (notes, section 24)
        Set<V> loopRaised = new HashSet<>();
        other.loops.forEach((v, l) -> {
            L now = loops.get(v);
            L merged = now == null ? l : best.apply(now, l);
            if (!merged.equals(now)) {
                loops.put(v, merged);
                loopRaised.add(v);
            }
        });
        // a join is read at once: deferring it only pays when a recomputation is pending anyway (section 35)
        if (saturateNow) {
            if (!loopRaised.isEmpty()) {
                closure.factStream().filter(x -> loopRaised.contains(x.source()) || loopRaised.contains(x.target()))
                        .forEach(raised::add);
            }
            exact("join", () -> saturate(raised));
        } else if (split != null && LAZY) staleAll();
        else if (split != null || DIAG_JOIN) exact("join", this::saturate);
    }

    /*
     EXACTSTAT: how often, how long and how much work the exact steps of the combination labels take, by kind:
     the closure rebuilt from the raw edges after a weakening ('recompute'), a removal or a rename, and the union of
     two alternatives closed again ('join'). They are what is to be made incremental (notes, section 32).
     */
    public static final Map<String, long[]> EXACT_STATS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final boolean EXACT_STAT = Gate.isSet("EXACTSTAT");

    private void exact(String kind, Runnable step) {
        if (!EXACT_STAT) {
            step.run();
            return;
        }
        long t0 = System.nanoTime();
        long w0 = work;
        int facts = closure.countFacts();
        step.run();
        long[] a = EXACT_STATS.computeIfAbsent(kind, _ -> new long[4]);
        synchronized (a) {
            a[0]++;
            a[1] += System.nanoTime() - t0;
            a[2] += work - w0;
            a[3] += facts;
        }
    }

    // COMBODIAG=join: the union of two alternatives is closed again, every fact composed with every other
    private void saturate() {
        saturate(closure.factStream().toList());
    }

    private void saturate(Collection<Fact<V, L>> from) {
        Deque<Fact<V, L>> queue = new ArrayDeque<>(from);
        Map<Fact<V, L>, L> composed = new HashMap<>();
        while (!queue.isEmpty()) {
            countWork();
            Fact<V, L> fact = queue.removeFirst();
            L now = closure.label(fact.source(), fact.target());
            if (now == null || now.equals(composed.put(fact, now))) continue;
            fact = new Fact<>(fact.source(), fact.target(), now);
            propagateForward(fact, queue, false, null);
            propagateBackward(fact, queue, false, null);
            throughLoops(fact, queue);
        }
    }

    // register BEFORE the first edge/vertex enters the engine: the listener only sees mutations from
    // that point on (Graph does so in its constructor, when the graph is still empty)
    public void setVertexListener(LabeledGraph.VertexListener<V> listener) {
        graph.setListener(listener);
    }

    public Iterable<Map.Entry<V, L>> edges(V v) {
        return out(graph.successors(v));
    }

    public boolean isKnown(V from) {
        return graph.isKnown(from);
    }

    /*
     #92: with the implicit '∩' the engine does not pay for the overlap facts, the extraction does: a class of n
     vertices is n links for each of its members, at every statement. Each extracted link is charged to the work
     count; without that, a method with a class of hundreds of vertices is ground through to the ceiling on edge
     visits alone, at ten times the cost (elasticsearch's DesiredBalanceComputer.compute: 21s per analysis, degraded
     either way). The weight is the measured time of a link against that of an edge visit.
     */
    private static final int EXTRACTION_WORK = 10;

    // the part of 'work' charged by the extraction (diagnostic: the LINKWORK line)
    private long extractionWork;

    public long extractionWork() {
        return extractionWork;
    }

    // WORKOPS: links written by the extraction, per label and kind of ends
    private final Map<String, Long> extracted = new java.util.TreeMap<>();

    public void countExtracted(String key) {
        extracted.merge(key, 1L, Long::sum);
    }

    public Map<String, Long> extracted() {
        return extracted;
    }

    public void chargeExtraction(int links) {
        if (tap == null) {
            chargeExtraction0(links);
            return;
        }
        tap.chargeExtraction(links);
        chargeExtraction0(links);
        tap.done(null);
    }

    private void chargeExtraction0(int links) {
        if (implicit == null || NO_WORK_CEILING) return;
        work += (long) EXTRACTION_WORK * links;
        extractionWork += (long) EXTRACTION_WORK * links;
        if (work > WORK_CEILING) throw new DegradedAnalysisException(DegradedAnalysisException.Reason.WORK_CEILING);
    }

    /** Edge visits spent on this method so far, against {@link #workCeiling()}. Read for diagnostics only. */
    public long work() {
        return work;
    }

    /** The ceiling {@link #work()} is measured against; {@code Long.MAX_VALUE} when opted out. */
    public static long workCeiling() {
        return NO_WORK_CEILING ? Long.MAX_VALUE : WORK_CEILING;
    }

    public int sizeOfClosure() {
        clean();
        return closure.countFacts();
    }

    public int sizeOfWitnesses() {
        clean();
        return witnessIndex.size();
    }

    public Stream<Map.Entry<V, L>> successorStream(V variable) {
        clean();
        if (outward != null) return closure.successorStream(variable).map(e -> Map.entry(e.getKey(), outward.apply(e.getValue())));
        return closure.successorStream(variable);
    }

    public Iterable<Map.Entry<V, L>> successors(V variable) {
        clean();
        return out(closure.successors(variable));
    }

    public Iterable<Map.Entry<V, Map<V, L>>> edges() {
        if (outward != null) {
            List<Map.Entry<V, Map<V, L>>> list = new ArrayList<>();
            for (Map.Entry<V, Map<V, L>> e : graph.edges()) {
                Map<V, L> row = new java.util.LinkedHashMap<>();
                e.getValue().forEach((k, l) -> row.put(k, outward.apply(l)));
                list.add(Map.entry(e.getKey(), row));
            }
            return list;
        }
        return graph.edges();
    }

    public String print() {
        clean();
        return graph.print(vertexPrinter, direction(vertexComparator));
    }

    public String print(Function<V, String> vertexPrinter, Comparator<V> comparator) {
        clean();
        return graph.print(vertexPrinter, comparator);
    }

    public String printEdges() {
        return graph.printEdges(direction(vertexComparator));
    }

    public List<String> closureLines() {
        return closureLines(UnaryOperator.identity());
    }

    public List<String> closureLines(UnaryOperator<String> names) {
        return closureLines(vertexPrinter, names);
    }

    // with a printer of the caller's: the digest's, which writes a slice by its vertex and not by its first name
    public List<String> closureLines(Function<V, String> vertexPrinter, UnaryOperator<String> names) {
        clean();
        return closure.factStream()
                .map(f -> names.apply(vertexPrinter.apply(f.source())) + " " + f.label() + " "
                          + names.apply(vertexPrinter.apply(f.target())))
                .sorted().toList();
    }

    /** The pairs of the closure with their labels, sorted, as one hash: equal closures, equal digest. */
    public String closureDigest() {
        return closureDigest(UnaryOperator.identity());
    }

    public String closureDigest(UnaryOperator<String> names) {
        return closureDigest(vertexPrinter, names);
    }

    public String closureDigest(Function<V, String> vertexPrinter, UnaryOperator<String> names) {
        List<String> lines = closureLines(vertexPrinter, names);
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-1");
            for (String line : lines) {
                md.update(line.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                md.update((byte) '\n');
            }
            return java.util.HexFormat.of().formatHex(md.digest(), 0, 8);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public String printClosure() {
        clean();
        if (implicit == null) return closure.print(vertexPrinter, direction(vertexComparator), witnessIndex);
        // the stored facts and the implicit ones (#92), in one order; an implicit fact prints 'implicit' as witness
        List<V> sources = new ArrayList<>(graph.vertices());
        sources.sort(direction(vertexComparator));
        StringBuilder sb = new StringBuilder();
        for (V from : sources) {
            Map<V, L> row = new TreeMap<>(direction(vertexComparator));
            closure.successors(from).forEach(e -> row.put(e.getKey(), e.getValue()));
            Map<V, L> implicitRow = implicitSuccessors(from);
            row.putAll(implicitRow);
            row.forEach((to, label) -> sb.append(vertexPrinter.apply(from)).append(' ').append(label).append(' ')
                    .append(vertexPrinter.apply(to)).append("   ")
                    .append(implicitRow.containsKey(to) ? "implicit"
                            : witnessIndex.print(vertexPrinter, new Fact<>(from, to, label)))
                    .append('\n'));
        }
        return sb.toString();
    }

    public boolean addVertex(V v) {
        if (tap == null) return graph.addVertex(v);
        tap.addVertex(v);
        boolean added = graph.addVertex(v);
        tap.done(added);
        return added;
    }

    /** An observer of this engine's mutations from now on (the factory's taps are attached at construction). */
    /** The witness index, key and witness, in no particular order: for a recorder ({@code EngineLog}). */
    public void forEachWitness(java.util.function.BiConsumer<Fact<V, L>, Witness<V, L>> consumer) {
        witnessIndex.forEach(consumer);
    }

    public void setTap(EngineTap<V, L> tap) {
        this.tap = tap;
    }

    // dirty tracking: what overlapped a removed vertex implicitly loses that link, without a stored fact for the
    // column sweep of removeVertices to find
    private void touchImplicitPartners(Set<V> dead) {
        for (V d : dead) touched.addAll(implicitSuccessors(d).keySet());
    }

    /*
     Combination labels: vertices take another name (variables collapse into their shared variable). The raw edges
     are renamed, each direction by itself and joined where two meet, and the closure is the fixpoint of the result.
     Nothing goes, so nothing has to be kept: a rename and an added edge commute, where removing the member and
     adding its strongest labels again did not. Not seen by the tap.
     */
    public void renameVertices(Map<V, V> rename, String statementIndex) {
        assert split != null;
        // CHEAPRENAME: the closure of the vertices that stay is kept, so it has to be up to date
        boolean keeping = CHEAP_RENAME && loopLabel != null;
        if (keeping) clean();
        List<Fact<V, L>> moved = new ArrayList<>();
        for (V v : List.copyOf(graph.vertices())) {
            for (Map.Entry<V, L> e : graph.successors(v)) {
                if (!rename.containsKey(v) && !rename.containsKey(e.getKey())) continue;
                V a = rename.getOrDefault(v, v);
                V b = rename.getOrDefault(e.getKey(), e.getKey());
                if (!a.equals(b)) moved.add(new Fact<>(a, b, e.getValue()));
                else if (!v.equals(e.getKey())) addLoop(a, e.getValue());
            }
        }
        if (loopsFromClosure && loopLabel != null && !stale) {
            // SELFEDGES=closure: also what the closure derived between two that become one
            for (V v : rename.keySet()) {
                for (Map.Entry<V, L> e : closure.successors(v)) {
                    V w = e.getKey();
                    if (!v.equals(w) && rename.get(v).equals(rename.getOrDefault(w, w))) addLoop(rename.get(v), e.getValue());
                }
            }
            for (V w : rename.keySet()) {
                V t = rename.get(w);
                if (rename.containsKey(t) || t.equals(w)) continue;
                L l = closure.label(t, w);
                if (l != null) addLoop(t, l);
            }
        }
        moved.sort(factOrder()
                .thenComparing(f -> String.valueOf(f.label())));
        Set<V> old = new HashSet<>(rename.keySet());
        old.removeIf(v -> v.equals(rename.get(v)));
        for (V v : old) {
            L l = loops.remove(v);
            if (l != null) loops.merge(rename.get(v), l, best::apply);
        }
        boolean trace = INCR_TRACE && !stale;
        List<String> rawBefore = new ArrayList<>();
        List<String> closureBefore = new ArrayList<>();
        if (trace) {
            for (V v : graph.vertices()) {
                for (Map.Entry<V, L> e : graph.successors(v)) {
                    if (rename.containsKey(v) || rename.containsKey(e.getKey())) {
                        rawBefore.add(vertexPrinter.apply(v) + " " + e.getValue() + " " + vertexPrinter.apply(e.getKey()));
                    }
                }
            }
            closure.factStream().filter(x -> rename.containsKey(x.source()) || rename.containsKey(x.target()))
                    .forEach(x -> closureBefore.add(vertexPrinter.apply(x.source()) + " " + x.label() + " "
                                                    + vertexPrinter.apply(x.target())));
        }
        touched.addAll(closure.removeVertices(old));
        touched.addAll(old);
        graph.removeVertices(old);
        for (V target : rename.values()) graph.addVertex(target);
        for (Fact<V, L> f : moved) {
            L now = graph.edges(f.source()).get(f.target());
            graph.addOneWayEdge(f.source(), f.target(), now == null ? f.label() : best.apply(now, f.label()));
            if (PATH_EVER) ever(f.source(), f.target(), f.label());
            if (now == null) witnessIndex.putIfBetter(f, new Witness.DirectWitness<>(f, statementIndex));
        }
        reachVersion = -1;
        if (keeping && !trace) {
            exact("rename, kept", () -> renameKeeping(moved, rename, statementIndex));
            return;
        }
        if (trace) {
            // the cheap rename, compared with the exact one; the exact one stays
            renameKeeping(moved, rename, statementIndex);
            // by vertex, not by printed name: two vertices can print alike
            Map<List<V>, L> cheap = new HashMap<>();
            closure.factStream().forEach(x -> cheap.put(List.of(x.source(), x.target()), x.label()));
            rebuildFromRaw();
            Map<List<V>, L> exact = new HashMap<>();
            closure.factStream().forEach(x -> exact.put(List.of(x.source(), x.target()), x.label()));
            Map<String, List<V>> sameName = new java.util.TreeMap<>();
            for (V v : graph.vertices()) sameName.computeIfAbsent(vertexPrinter.apply(v), _ -> new ArrayList<>()).add(v);
            sameName.forEach((name, list) -> {
                if (list.size() > 1 && (!INCR_BRIEF || INCR_DUP_SEEN.add(name))) {
                    System.err.println("INCRDUP " + list.size() + " vertices print "
                                       + (INCR_BRIEF && name.length() > 150 ? name.substring(0, 150) + "..." : name));
                }
            });
            if (INCR_BRIEF && !cheap.equals(exact)) {
                // corpus runs: one line per rename that differs
                int pairs = 0, cheapOnly = 0, exactOnly = 0, cheapMore = 0, exactMore = 0, other = 0;
                String sample = null;
                Set<List<V>> keys = new HashSet<>(cheap.keySet());
                keys.addAll(exact.keySet());
                for (List<V> k : keys) {
                    L c = cheap.get(k), e = exact.get(k);
                    if (Objects.equals(c, e)) continue;
                    pairs++;
                    if (e == null) cheapOnly++;
                    else if (c == null) exactOnly++;
                    else if (best.apply(c, e).equals(c)) cheapMore++;
                    else if (best.apply(c, e).equals(e)) exactMore++;
                    else other++;
                    String line = c + " | " + e;
                    if (sample == null || line.compareTo(sample) < 0) sample = line;
                }
                System.err.println("INCRDIFF\trenamed=" + old.size() + "\tvertices=" + graph.vertices().size()
                                   + "\tfacts=" + exact.size() + "\tpairs=" + pairs + "\tcheapOnly=" + cheapOnly
                                   + "\texactOnly=" + exactOnly + "\tcheapMore=" + cheapMore + "\texactMore=" + exactMore
                                   + "\tother=" + other + "\tsample=" + sample);
            } else if (!cheap.equals(exact)) {
                StringBuilder sb = new StringBuilder("INCRDIFF rename at " + statementIndex + ": ");
                rename.forEach((k, v) -> sb.append(vertexPrinter.apply(k)).append(" => ").append(vertexPrinter.apply(v)).append("; "));
                sb.append("\n  raw before: ").append(rawBefore);
                sb.append("\n  closure before: ").append(closureBefore);
                Set<List<V>> keys = new HashSet<>(cheap.keySet());
                keys.addAll(exact.keySet());
                List<String> lines = new ArrayList<>();
                for (List<V> k : keys) {
                    if (!Objects.equals(cheap.get(k), exact.get(k))) {
                        L raw = graph.isKnown(k.getFirst()) ? graph.edges(k.getFirst()).get(k.getLast()) : null;
                        lines.add("\n  INCRPAIR " + vertexPrinter.apply(k.getFirst()) + " -> " + vertexPrinter.apply(k.getLast())
                                  + " cheap " + cheap.get(k) + " exact " + exact.get(k) + " raw " + raw);
                    }
                }
                lines.stream().sorted().forEach(sb::append);
                System.err.println(sb);
            } else System.err.println("INCRSAME");
            return;
        }
        if (LAZY) {
            Set<V> around = new HashSet<>(rename.values());
            for (Fact<V, L> f : moved) {
                around.add(f.source());
                around.add(f.target());
            }
            staleAround(around);
        } else exact("rename", this::rebuildFromRaw);
    }

    /*
     Combination labels: after a rename, a weakening or a join the closure is the fixpoint of the raw edges as they
     are then. It is not recomputed at once but when it is next read, or changed by anything other than one of those
     three or a new raw edge: what comes between costs one recomputation (section 32: the rename alone was 80% of
     the exact steps' work on langchain4j). The closure every reader sees is the same. Gate EAGEREXACT: at once.
     */
    private static final boolean LAZY = !Gate.isSet("EAGEREXACT");
    private static final boolean EAGER_JOIN = !Gate.isSet("DEFERJOIN");
    /*
     With loops (section 35; gate EXACTRENAME for the recomputation): the rename keeps the closure of the vertices that stay. The renamed
     raw edges enter as new edges do, and the facts of a vertex that got a loop pass through it.
     */
    private static final boolean CHEAP_RENAME = !Gate.isSet("EXACTRENAME");

    private void renameKeeping(List<Fact<V, L>> moved, Map<V, V> rename, String statementIndex) {
        Map<V, Map<V, L>> now = new LinkedHashMap<>();
        for (Fact<V, L> f : moved) {
            now.computeIfAbsent(f.source(), _ -> new LinkedHashMap<>())
                    .put(f.target(), graph.edges(f.source()).get(f.target()));
        }
        List<Fact<V, L>> seeds = new ArrayList<>();
        now.forEach((from, map) -> map.forEach((to, label) -> seeds.add(new Fact<>(from, to, label))));
        rebuilding = true; // consistent only once the loops are applied
        try {
            incrementalUpdate(seeds, statementIndex);
        } finally {
            rebuilding = false;
        }
        Set<V> looped = new HashSet<>(rename.values());
        looped.retainAll(loops.keySet());
        if (!looped.isEmpty()) {
            saturate(closure.factStream().filter(x -> looped.contains(x.source()) || looped.contains(x.target())).toList());
        }
    }

    // INCRTRACE (diagnostic, section 32): at every rename, the cheap rename against the exact one
    private static final boolean INCR_TRACE = Gate.isSet("INCRTRACE");
    private static final boolean INCR_BRIEF = "brief".equals(Gate.get("INCRTRACE"));
    private static final Set<String> INCR_DUP_SEEN = java.util.concurrent.ConcurrentHashMap.newKeySet();
    public static final java.util.concurrent.atomic.AtomicLong INCR_RENAMES = new java.util.concurrent.atomic.AtomicLong();
    private boolean stale;
    /*
     What the recomputation is around, null for everything. A fact is a path of raw edges, so only the vertices
     connected to a changed one, by raw edges in either direction, can hold a different closure: the others keep
     theirs. Gate WHOLEEXACT: always everything.
     */
    private Set<V> staleAround;
    private static final boolean PARTIAL = !Gate.isSet("WHOLEEXACT");

    private void staleAll() {
        stale = true;
        staleAround = null;
    }

    private void staleAround(Collection<V> vertices) {
        if (!PARTIAL) {
            staleAll();
        } else if (!stale) {
            stale = true;
            staleAround = new HashSet<>(vertices);
        } else if (staleAround != null) {
            staleAround.addAll(vertices);
        }
    }

    /*
     CodeLaser/maddi-mod#285, on by default since 2026-12-27, opt-out NOBATCHUPDATE: between startBatch and endBatch, edges and renames change the raw edges only,
     and the closure follows once per round of the expansion, or earlier when something reads it. After a join, whose alternatives each named the same
     fields their own way, the next statement renames a hundred vertices one by one, and each rename repaired a closure
     that the next one changed again: 97% of the work of guava's LinkedListMultimap.addNode. Only without
     combination labels (they have LAZY) and without a tap.
     */
    private boolean batching;
    private final Map<Fact<V, L>, String> batchEdges = new LinkedHashMap<>();
    private final Map<V, V> batchRenamed = new LinkedHashMap<>();
    private String batchStatement;
    // what was reported as a change in this batch: a rename takes a link away that the next round of the expansion adds again
    private final Set<List<Object>> batchReported = new HashSet<>();

    public void startBatch() {
        batching = split == null && tap == null;
    }

    public void endBatch() {
        flushBatch();
        batchReported.clear();
        batching = false;
    }

    public boolean batching() {
        return batching;
    }

    private int addInBatch(V from, V to, L label, String statementIndex) {
        L rawNow = graph.isKnown(from) ? graph.edges(from).get(to) : null;
        L merged = BATCH_LAST || rawNow == null ? label : best.apply(rawNow, label);
        if (merged.equals(rawNow)) return 0;
        graph.addSymmetricEdge(from, to, merged, reverse.apply(merged));
        Fact<V, L> f = new Fact<>(from, to, merged);
        batchEdges.remove(f); // equality is on the ends: the last label
        batchEdges.put(f, statementIndex);
        // as without a batch: news is what the derived links, up to date at the start of the round, do not say
        L stored = closure.label(from, to);
        if (stored != null && best.apply(stored, merged).equals(stored)) return 0;
        return batchReported.add(List.of(from, to, merged)) ? 1 : 0;
    }

    /** Vertices take another name, in a batch: their raw edges move, joined where two meet. */
    public void renameInBatch(Map<V, V> rename, String statementIndex) {
        batchStatement = statementIndex;
        List<Fact<V, L>> moved = new ArrayList<>();
        Set<V> old = new HashSet<>();
        for (Map.Entry<V, V> e : rename.entrySet()) {
            if (e.getKey().equals(e.getValue()) || !graph.isKnown(e.getKey())) continue;
            old.add(e.getKey());
            for (Map.Entry<V, L> edge : graph.successors(e.getKey())) {
                V to = rename.getOrDefault(edge.getKey(), edge.getKey());
                if (!e.getValue().equals(to)) moved.add(new Fact<>(e.getValue(), to, edge.getValue()));
            }
        }
        graph.removeVertices(old);
        batchEdges.keySet().removeIf(f -> old.contains(f.source()) || old.contains(f.target()));
        for (V target : rename.values()) graph.addVertex(target);
        for (V v : old) {
            V target = rename.get(v);
            batchRenamed.replaceAll((_, now) -> now.equals(v) ? target : now);
            // a name that came back and goes again: the derived links are those of the first time
            batchRenamed.putIfAbsent(v, target);
        }
        batchRenamed.entrySet().removeIf(e -> e.getKey().equals(e.getValue()));
        for (Fact<V, L> f : moved) addInBatch(f.source(), f.target(), f.label(), statementIndex);
    }

    private static final boolean BATCH_RECOMPUTE = "recompute".equals(Gate.get("BATCHUPDATE"));

    /*
     BATCHUPDATE=recompute: what removeVertices, the edges under the new name and the recomputation around it do for one rename
     (IdGraph.transformToSharedVariable), once for all of them.
     */
    private void recomputeRenamed(Map<V, V> renamed, Map<Fact<V, L>, String> edges) {
        Set<V> old = renamed.keySet();
        Map<V, V> reborn = new LinkedHashMap<>(renamed);
        reborn.keySet().retainAll(pendingDead);
        if (implicit != null) {
            touchImplicitPartners(old);
            recordGhostRows(old);
        }
        // a name that came back in this batch: the derived links under it are those of the vertex that was renamed
        materializeWitnessOrphans(old);
        touched.addAll(closure.removeVertices(old));
        touched.addAll(old);
        List<Fact<V, L>> seeds = new ArrayList<>();
        edges.forEach((f, at) -> {
            Fact<V, L> r = new Fact<>(f.target(), f.source(), reverse.apply(f.label()));
            witnessIndex.putIfBetter(f, new Witness.DirectWitness<>(f, at));
            witnessIndex.putIfBetter(r, new Witness.DirectWitness<>(r, at));
            seeds.add(f);
            seeds.add(r);
        });
        Set<V> affected = new HashSet<>(renamed.values());
        affected.retainAll(graph.vertices());
        Set<V> remove = new HashSet<>(affected);
        while (true) {
            List<Fact<V, L>> removedFacts = closure.removeFacts(remove, _ -> true);
            removedFacts.forEach(this::touch);
            Set<V> extra = witnessIndex.removeFacts(remove, removedFacts);
            if (!remove.addAll(extra)) break;
        }
        for (V u : remove) {
            for (var edge : graph.successors(u)) {
                Fact<V, L> f = new Fact<>(u, edge.getKey(), edge.getValue());
                Fact<V, L> r = new Fact<>(edge.getKey(), u, reverse.apply(edge.getValue()));
                witnessIndex.putIfBetter(f, new Witness.DirectWitness<>(f, batchStatement));
                witnessIndex.putIfBetter(r, new Witness.DirectWitness<>(r, batchStatement));
                seeds.add(f);
                seeds.add(r);
            }
        }
        incrementalUpdate(seeds, batchStatement);
        reborn.forEach(this::ghostOfNewValue);
    }

    private static final boolean BATCH_LAST = "last".equals(Gate.get("BATCHUPDATE"));

    /** The derived links follow what the batch changed until now. */
    public void flushBatch() {
        if (batchEdges.isEmpty() && batchRenamed.isEmpty()) return;
        Map<Fact<V, L>, String> edges = new LinkedHashMap<>(batchEdges);
        Map<V, V> renamed = new LinkedHashMap<>(batchRenamed);
        batchEdges.clear();
        batchRenamed.clear();
        if (WORK_OPS) op = renamed.isEmpty() ? "batch" : "batch, renamed";
        if (BATCH_RECOMPUTE && !renamed.isEmpty()) {
            recomputeRenamed(renamed, edges);
            return;
        }
        List<Fact<V, L>> moved = renamed.isEmpty() ? List.of() : renameClosure(renamed);
        List<Fact<V, L>> seeds = new ArrayList<>();
        edges.forEach((f, at) -> {
            Fact<V, L> r = new Fact<>(f.target(), f.source(), reverse.apply(f.label()));
            witnessIndex.putIfBetter(f, new Witness.DirectWitness<>(f, at));
            witnessIndex.putIfBetter(r, new Witness.DirectWitness<>(r, at));
            seeds.add(f);
            seeds.add(r);
        });
        // '~' loses to the statement each edge has by now (WitnessIndex.putIfBetter)
        incrementalUpdate(seeds, "~", moved);
        renamed.forEach((v, now) -> {
            if (pendingDead.contains(v)) ghostOfNewValue(v, now);
        });
    }

    // the removed 'v' has the links of its new value 'now' too, and with 'now' what two vertices with the same links have
    private void ghostOfNewValue(V v, V now) {
        for (Map.Entry<V, L> e : List.copyOf(closure.successors(now) instanceof Collection<Map.Entry<V, L>> c ? c : List.of())) {
            L back = reverse.apply(e.getValue());
            addGhost(v, e.getKey(), e.getValue());
            addGhost(e.getKey(), v, back);
            L both = combine.apply(e.getValue(), back);
            if (both != null && derivable(both)) {
                addGhost(now, v, both);
                addGhost(v, now, reverse.apply(both));
            }
        }
    }

    /*
     What the implicit '∩' remembers of removed vertices goes along. Not when the name itself is that of a removed vertex, a
     reassigned variable: the two values overlap through it. 's = s.finish(x)', where 'finish' returns 'this', overlaps with
     what the old s was an element of (TestCastElementReassigned), and no link says so any more. The name stays with the removed
     ones, and gets the links of the new value as well.
     */
    private void renameOverlaps(Map<V, V> allRenamed) {
        Map<V, V> renamed = new HashMap<>(allRenamed);
        renamed.keySet().removeAll(pendingDead);
        if (!ghostRows.isEmpty()) {
            Map<V, Map<V, L>> before = ghostRows;
            ghostRows = new HashMap<>();
            before.forEach((v, row) -> row.forEach((to, label) -> {
                V from = renamed.getOrDefault(v, v);
                V now = renamed.getOrDefault(to, to);
                if (!from.equals(now)) addGhost(from, now, label);
            }));
        }
        if (frozenGroups.stream().anyMatch(g -> !Collections.disjoint(g, renamed.keySet()))) {
            List<List<V>> groups = new ArrayList<>();
            for (List<V> g : frozenGroups) {
                List<V> now = g.stream().map(v -> renamed.getOrDefault(v, v)).distinct().sorted(vertexComparator).toList();
                if (now.size() >= 2 && !groups.contains(now)) groups.add(now);
            }
            frozenGroups = groups;
        }
        refreshedAt = -1;
    }

    /*
     The derived links and their witnesses take the new names; what two names held of the same pair is joined. The links that
     are new or better for a pair are returned: only they can compose into something new.
     */
    private List<Fact<V, L>> renameClosure(Map<V, V> renamed) {
        List<Fact<V, L>> moving = closure.factStream()
                .filter(f -> renamed.containsKey(f.source()) || renamed.containsKey(f.target())).toList();
        touched.addAll(closure.removeVertices(renamed.keySet()));
        touched.addAll(renamed.keySet());
        witnessIndex.rename(renamed, batchStatement);
        renameOverlaps(renamed);
        List<Fact<V, L>> changed = new ArrayList<>();
        for (Fact<V, L> f : moving) {
            Fact<V, L> now = f.rename(renamed);
            if (now.source().equals(now.target()) || witnessIndex.get(now) == null) continue;
            if (closure.add(now.source(), now.target(), now.label())) {
                touch(now);
                changed.add(new Fact<>(now.source(), now.target(), closure.label(now.source(), now.target())));
            }
        }
        changed.sort(factOrder().thenComparing(f -> String.valueOf(f.label())));
        return changed;
    }

    private void clean() {
        if (batching) flushBatch();
        if (!stale) return;
        stale = false;
        Set<V> around = staleAround;
        staleAround = null;
        if (around == null) {
            exact("deferred", () -> rebuildFromRaw(null));
        } else {
            Set<V> connected = connected(around);
            exact(connected.size() == graph.vertices().size() ? "deferred" : "deferred, part",
                    () -> rebuildFromRaw(connected));
        }
    }

    private Set<V> connected(Set<V> around) {
        Map<V, List<V>> neighbours = new HashMap<>();
        for (V u : graph.vertices()) {
            for (var edge : graph.successors(u)) {
                neighbours.computeIfAbsent(u, _ -> new ArrayList<>()).add(edge.getKey());
                neighbours.computeIfAbsent(edge.getKey(), _ -> new ArrayList<>()).add(u);
            }
        }
        Set<V> seen = new HashSet<>();
        Deque<V> todo = new ArrayDeque<>();
        for (V v : around) if (graph.isKnown(v) && seen.add(v)) todo.add(v);
        while (!todo.isEmpty()) {
            for (V n : neighbours.getOrDefault(todo.removeFirst(), List.of())) if (seen.add(n)) todo.add(n);
        }
        return seen;
    }

    public boolean removeVertices(Set<V> vertices) {
        boolean removed = removeVertices0(vertices);
        if (tap != null) tap.done(removed);
        return removed;
    }

    private boolean removeVertices0(Set<V> vertices) {
        clean();
        loops.keySet().removeAll(vertices);
        if (tap != null) tap.removeVertices(vertices);
        if (WORK_OPS) op = "removeVertices";
        if (!Gate.isSet("NOMAT")) {
            if (implicit != null) {
                touchImplicitPartners(vertices);
                recordGhostRows(vertices);
            }
            if (split == null) materializeWitnessOrphans(vertices);
        }
        // combination labels: what the survivors hold among themselves, before the removal
        List<Fact<V, L>> survivorFacts = split == null || !EXACT_REMOVE ? null : closure.factStream()
                .filter(f -> !vertices.contains(f.source()) && !vertices.contains(f.target())).toList();
        List<Fact<V, L>> through = split == null || EXACT_REMOVE ? null : new ArrayList<>();
        if (through != null) exact("remove", () -> through.addAll(throughRemoved(vertices)));
        // dirty tracking: the removed vertices' knowledge vanishes, and surviving rows that lost a
        // fact to the column sweep changed content too
        List<Fact<V, L>> reachBefore = null;
        if (reachImplicit()) {
            refreshReach();
            reachBefore = new ArrayList<>();
            for (Map.Entry<V, Set<V>> e : reachGe.entrySet()) {
                if (vertices.contains(e.getKey())) continue;
                for (V b : e.getValue()) {
                    if (!vertices.contains(b) && closure.label(e.getKey(), b) == null) {
                        reachBefore.add(new Fact<>(e.getKey(), b, reachDown));
                    }
                }
            }
        }
        touched.addAll(closure.removeVertices(vertices));
        touched.addAll(vertices);
        boolean removed = graph.removeVertices(vertices);
        if (reachBefore != null && !reachBefore.isEmpty()) {
            computeReach();
            reachPendingRaw.clear();
            L up = reverse.apply(reachDown);
            List<Fact<V, L>> lost = new ArrayList<>();
            for (Fact<V, L> f : reachBefore) {
                if (!reachGe.getOrDefault(f.source(), Set.of()).contains(f.target())) lost.add(f);
            }
            lost.sort(factOrder());
            for (Fact<V, L> f : lost) {
                if (closure.label(f.source(), f.target()) != null || closure.label(f.target(), f.source()) != null) continue;
                graph.addSymmetricEdge(f.source(), f.target(), reachDown, up);
                closure.add(f.source(), f.target(), reachDown);
                closure.add(f.target(), f.source(), up);
                touch(f);
                witnessIndex.putIfBetter(f, new Witness.DirectWitness<>(f, "mat"));
                Fact<V, L> r = new Fact<>(f.target(), f.source(), up);
                witnessIndex.putIfBetter(r, new Witness.DirectWitness<>(r, "mat"));
                reachPendingRaw.add(f);
            }
        }
        if (survivorFacts != null && removed) exact("remove", () -> keepSurvivorFacts(survivorFacts));
        if (through != null && removed) exact("remove", () -> keepThroughRemoved(through));
        return removed;
    }

    /*
     Combination labels, the removal of a vertex without a recomputation (notes, section 32). The closure is closed:
     whatever a derivation through a removed vertex r gave a pair of survivors, 'a -> r' and 'r -> b' of the closure
     compose to it. Those compositions become raw edges, each in its own direction; the closure among the survivors
     stays as it is. A function of the closure, so of no order. It keeps more as raw edges than the recomputation
     does: also what the survivors' own edges would have given again.
     Gate THROUGHREMOVE, off: it left 4 pairs of TestAdapterChainGrowth off the fixpoint of their raw edges, not
     traced, and the removal is 6% of the exact steps' work, not the 80% a mislabelled count had said (section 32).
     */
    private static final boolean EXACT_REMOVE = !Gate.isSet("THROUGHREMOVE");

    private List<Fact<V, L>> throughRemoved(Set<V> vertices) {
        Map<Fact<V, L>, L> through = new HashMap<>();
        for (V r : vertices) {
            List<Map.Entry<V, L>> in = new ArrayList<>();
            for (Map.Entry<V, L> e : predecessors(r)) {
                if (!vertices.contains(e.getKey()) && !isImplicit(e.getValue())) in.add(e);
            }
            if (in.isEmpty()) continue;
            for (Map.Entry<V, L> out : closure.successors(r)) {
                V b = out.getKey();
                if (vertices.contains(b) || isImplicit(out.getValue()) || !acceptForComposite.test(b)) continue;
                for (Map.Entry<V, L> e : in) {
                    V a = e.getKey();
                    if (a.equals(b)) continue;
                    countWork();
                    L l = restrict(combine.apply(e.getValue(), out.getValue()), a, b, r);
                    if (l != null && derivable(l)) through.merge(new Fact<>(a, b, l), l, best);
                }
            }
        }
        List<Fact<V, L>> list = new ArrayList<>();
        through.forEach((f, l) -> list.add(new Fact<>(f.source(), f.target(), l)));
        list.sort(factOrder());
        return list;
    }

    private void keepThroughRemoved(List<Fact<V, L>> through) {
        for (Fact<V, L> f : through) {
            assert closure.label(f.source(), f.target()) != null
                   && best.apply(closure.label(f.source(), f.target()), f.label()).equals(closure.label(f.source(), f.target()))
                    : "not in the closure: " + f.print(vertexPrinter);
            L raw = graph.edges(f.source()).get(f.target());
            L joined = raw == null ? f.label() : best.apply(raw, f.label());
            if (joined.equals(raw)) continue;
            graph.addOneWayEdge(f.source(), f.target(), joined);
            if (PATH_EVER) ever(f.source(), f.target(), joined);
            // a direct witness: the walk of a weakening stops here, at a raw edge
            witnessIndex.putIfBetter(f, new Witness.DirectWitness<>(f, "mat"));
        }
        reachVersion = -1;
    }

    /*
     Combination labels: a fact between two surviving vertices stays true when a vertex it was derived through goes
     (see materializeWitnessOrphans). A witness covers a pair, not a member of its label, so it cannot tell which
     members went through the removed vertices. Exact instead: the closure is recomputed from the raw edges that
     are left, and what a surviving pair held and the recomputation does not give becomes a raw edge.
     */
    private void keepSurvivorFacts(List<Fact<V, L>> survivorFacts) {
        rebuildFromRaw();
        List<Fact<V, L>> lost = new ArrayList<>();
        for (Fact<V, L> f : survivorFacts) {
            L now = closure.label(f.source(), f.target());
            if (now == null || !best.apply(now, f.label()).equals(now)) lost.add(f);
        }
        if (lost.isEmpty()) return;
        lost.sort(factOrder());
        List<Fact<V, L>> seeds = new ArrayList<>();
        for (Fact<V, L> f : lost) {
            L raw = graph.isKnown(f.source()) ? graph.edges(f.source()).get(f.target()) : null;
            L joined = raw == null ? f.label() : best.apply(raw, f.label());
            // one direction: the closure is not symmetric (no composite targets a return variable), and the
            // other direction, where the pair held it, is a lost fact of its own
            graph.addOneWayEdge(f.source(), f.target(), joined);
            if (PATH_EVER) ever(f.source(), f.target(), joined);
            seeds.add(f);
        }
        incrementalUpdate(seeds, "mat");
    }

    /*
    A closure fact between two SURVIVING vertices whose (transitive) witness support touches a vertex being
    removed would die in the next recompute cascade — and whether it dies depends on WHICH witness the
    derivation happened to record among equally-valid paths (order-dependent: nondeterministic output).
    Link facts describe object-graph relationships that outlive the local variable that established them
    ('target.§is ∩ collections.§iss' remains true after the loop variable goes out of scope). So before removal,
    promote such facts to raw graph edges with a direct witness, making them self-supporting. (The old engine
    achieved the same by re-materializing derived links into each statement's graph via VariableData.)
    Deliberate fact-removal flows (replaceReturnAffected: ⊆→~ after modification) do not pass through
    removeVertices, so they are unaffected.
     */
    private void materializeWitnessOrphans(Set<V> dead) {
        List<Fact<V, L>> orphans = new ArrayList<>();
        closure.factStream().forEach(fact -> {
            if (dead.contains(fact.source()) || dead.contains(fact.target())) return;
            Witness<V, L> w = witnessIndex.get(fact);
            if (!(w instanceof Witness.CompositeWitness<V, L>)) return;
            boolean orphaned = w.support().stream().anyMatch(f ->
                    dead.contains(f.source()) || dead.contains(f.target()));
            if (orphaned) orphans.add(fact);
        });
        // SORTEDSUCC: each orphan reads the reverse label an earlier one may have upgraded; a canonical order
        if (CANONICAL) {
            orphans.sort(factOrder());
        }
        for (Fact<V, L> fact : orphans) {
            // The closure's two directions derive independently (feature #1: rev(combined) != combine(reversed))
            // and may hold different-strength labels (∩ one way, ~ the other). The consistency invariant demands
            // symmetric coherence of graph edges: closure(v,u) >= reverse(graph(u,v)). Facts are semantically
            // symmetric-by-reverse (features #2/3), so upgrade both directions to the strongest coherent label.
            L liveReverse = closure.label(fact.target(), fact.source());
            L strongest = liveReverse == null ? fact.label() : best.apply(fact.label(), reverse.apply(liveReverse));
            L strongestReverse = reverse.apply(strongest);
            graph.addSymmetricEdge(fact.source(), fact.target(), strongest, strongestReverse);
            if (PATH_EVER) ever(fact.source(), fact.target(), strongest);
            closure.add(fact.source(), fact.target(), strongest);
            closure.add(fact.target(), fact.source(), strongestReverse);
            touch(fact);
            witnessIndex.putIfBetter(new Fact<>(fact.source(), fact.target(), strongest),
                    new Witness.DirectWitness<>(new Fact<>(fact.source(), fact.target(), strongest), "mat"));
            witnessIndex.putIfBetter(new Fact<>(fact.target(), fact.source(), strongestReverse),
                    new Witness.DirectWitness<>(new Fact<>(fact.target(), fact.source(), strongestReverse), "mat"));
        }
    }

    /*
     The implicit facts from 'a' (ImplicitOverlap): the class partners of 'a', minus the pairs the closure holds with
     a label of their own, minus the targets no composite takes (acceptForComposite), minus the pairs the endpoint
     filter rejects, minus the vertices removed since the last refresh.
     */
    public Map<V, L> implicitSuccessors(V a) {
        clean();
        if (implicit == null || currentOverlap == null) return Map.of();
        if (implicitCacheVersion != closure.modCount()) {
            implicitCache.clear();
            implicitCacheVersion = closure.modCount();
        }
        Map<V, L> cached = implicitCache.get(a);
        if (cached != null) return cached;
        Map<V, L> reach = Map.of();
        if (reachImplicit()) {
            refreshReach();
            reach = reachRow(a);
        }
        List<V> targets = new ArrayList<>();
        for (V b : currentOverlap.partners(a)) {
            if (acceptForComposite.test(b) && closure.label(a, b) == null && implicitPairOk.test(a, b)
                && graph.vertices().contains(b) && !reach.containsKey(b)) {
                targets.add(b);
            }
        }
        for (V b : reach.keySet()) if (graph.vertices().contains(b)) targets.add(b);
        targets.sort(vertexComparator);
        Map<V, L> result = new LinkedHashMap<>();
        for (V v : targets) result.put(v, reach.getOrDefault(v, implicit));
        Map<V, L> frozen = Collections.unmodifiableMap(result);
        implicitCache.put(a, frozen);
        return frozen;
    }

    // 'ghosts': rows of vertices that left the graph, read as if they were still in the closure
    private ImplicitOverlap<V, L> buildOverlap(Map<V, Map<V, L>> ghosts) {
        if (reversedRows == null) {
            reversedRows = new HashMap<>();
            for (V r : closure.sources()) {
                if (acceptForComposite.test(r)) continue;
                for (Map.Entry<V, L> e : closure.successors(r)) {
                    if (closure.label(e.getKey(), r) == null) {
                        reversedRows.computeIfAbsent(e.getKey(), _ -> new HashMap<>()).put(r, reverse.apply(e.getValue()));
                    }
                }
            }
        }
        Set<V> vertexSet = new HashSet<>(graph.vertices());
        ghosts.forEach((v, row) -> {
            vertexSet.add(v);
            vertexSet.addAll(row.keySet());
        });
        List<V> vertices = new ArrayList<>(vertexSet);
        vertices.sort(vertexComparator);
        return new ImplicitOverlap<>(new ImplicitOverlap.Source<>() {
            @Override
            public List<V> vertices() {
                return vertices;
            }

            @Override
            public Iterable<Map.Entry<V, L>> edges(V v) {
                Map<V, L> ghost = ghosts.get(v);
                if (ghost == null) return searchEdges(v);
                List<Map.Entry<V, L>> all = new ArrayList<>(ghost.entrySet());
                searchEdges(v).forEach(all::add);
                return all;
            }

            @Override
            public L stored(V from, V to) {
                L label = closure.label(from, to);
                if (label == null && reachImplicit()) label = reachLabel(from, to);
                return label != null ? label : ghosts.getOrDefault(from, Map.of()).get(to);
            }

            @Override
            public L combine(L l1, L l2) {
                return combine.apply(l1, l2);
            }

            @Override
            public L reverse(L l) {
                return reverse.apply(l);
            }

            @Override
            public boolean isImplicit(L l) {
                return IncrementalFixpointEngine.this.isImplicit(l);
            }

            @Override
            public List<List<V>> frozenGroups() {
                return frozenGroups;
            }
        }, implicit, implicitMiddleOk, vertexComparator);
    }

    // closure rows, plus the reversed rows of vertices no composite targets: propagateBackward composes through them
    private Iterable<Map.Entry<V, L>> searchEdges(V v) {
        Map<V, L> extra = reversedRows.get(v);
        Map<V, L> reach = reachImplicit() ? reachRow(v) : Map.of();
        if (extra == null && reach.isEmpty()) return closure.successors(v);
        List<Map.Entry<V, L>> all = new ArrayList<>(reach.entrySet());
        if (extra != null) all.addAll(extra.entrySet());
        closure.successors(v).forEach(all::add);
        return all;
    }

    public boolean isValid(L label) {
        return valid.test(label);
    }

    // WORKOPS_EDGES=<threshold>: with WORKOPS, every edge whose propagation costs at least that many visits
    private static final long WORK_OPS_EDGES = System.getenv("WORKOPS_EDGES") == null ? -1
            : Long.parseLong(System.getenv("WORKOPS_EDGES"));
    private final List<String> expensiveEdges = new ArrayList<>();

    /** With TWINSTATS its line comes along, as the first. */
    public List<String> expensiveEdges() {
        if (twins != null) return Stream.concat(Stream.of("TWINS " + twins), expensiveEdges.stream()).toList();
        return expensiveEdges;
    }

    public int addSymmetricEdge(V from, V to, L label, String statementIndex) {
        if (tap != null) {
            int added = addSymmetricEdge1(from, to, label, statementIndex);
            tap.done(added);
            return added;
        }
        return addSymmetricEdge1(from, to, label, statementIndex);
    }

    private int addSymmetricEdge1(V from, V to, L label, String statementIndex) {
        if (!WORK_OPS || WORK_OPS_EDGES < 0) return addSymmetricEdge0(from, to, label, statementIndex);
        long before = work;
        try {
            return addSymmetricEdge0(from, to, label, statementIndex);
        } finally {
            if (work - before >= WORK_OPS_EDGES) {
                expensiveEdges.add(statementIndex + " " + (work - before) + " " + vertexPrinter.apply(from) + " "
                                   + label + " " + vertexPrinter.apply(to));
            }
        }
    }

    private int addSymmetricEdge0(V from, V to, L label, String statementIndex) {
        if (tap != null) tap.addSymmetricEdge(from, to, label, statementIndex);
        if (batching) return addInBatch(from, to, label, statementIndex);
        if (WORK_OPS) op = "addEdge@" + statementIndex;
        assert valid.test(label) : "invalid label " + label + " on edge " + from + " -> " + to
                                   + " at statement " + statementIndex;
        L reverseLabel = reverse.apply(label);
        // STRONGFIRST: the raw edge keeps the best label submitted for its pair, as the closure does; without it
        // the raw edge holds the last one submitted
        L rawNow = (STRONG_FIRST || split != null) && graph.isKnown(from) ? graph.edges(from).get(to) : null;
        if (split != null) {
            // each direction joins what it holds itself: a raw edge can be one way (keepSurvivorFacts)
            L back = graph.isKnown(to) ? graph.edges(to).get(from) : null;
            graph.addSymmetricEdge(from, to, rawNow == null ? label : best.apply(rawNow, label),
                    back == null ? reverseLabel : best.apply(back, reverseLabel));
        } else if (rawNow == null || rawNow.equals(label) || !best.apply(rawNow, label).equals(rawNow)) {
            graph.addSymmetricEdge(from, to, label, reverseLabel);
        }
        if (PATH_EVER) ever(from, to, label);
        if (stale) {
            // the recomputation to come takes the edge from the raw graph; its statement stays with its witness
            Fact<V, L> f = new Fact<>(from, to, label);
            Fact<V, L> r = new Fact<>(to, from, reverseLabel);
            boolean changed = rawNow == null || !best.apply(rawNow, label).equals(rawNow);
            witnessIndex.putIfBetter(f, new Witness.DirectWitness<>(f, statementIndex));
            witnessIndex.putIfBetter(r, new Witness.DirectWitness<>(r, statementIndex));
            if (staleAround != null) staleAround.add(from);
            return changed ? 1 : 0;
        }
        // List.of, NOT Set.of: the two seeds enter the FIFO derivation queue in this order, and a
        // 2-element Set.of iterates in per-JVM SALTED order (java.util.ImmutableCollections) — the
        // natural-orientation-first order here was literally a coin flip per run. Seed order decides
        // which derivation paths fire first, and derived-fact survival is order-sensitive (see
        // completeSymmetrically's history), so this flip was a run-to-run bistability seed
        // (docs/design/eventual-info-hierarchy.md §"The seed-order round").
        return incrementalUpdate(List.of(new Fact<>(from, to, label), new Fact<>(to, from, reverseLabel)),
                statementIndex);
    }

    /*
     STRONGFIRST: within one update, facts are processed by label, strongest first (≡, then ← and →, ...), and
     in order of arrival within one label. Without it the order is that of arrival alone, and a fact weaker than
     what its pair holds by then is still composed: the result depends on the order.
     */
    private static final boolean STRONG_FIRST = Gate.isSet("STRONGFIRST");

    private int strongerFirst(Fact<V, L> x, Fact<V, L> y) {
        if (x.label().equals(y.label())) return 0;
        return before(x.label(), y.label()) ? -1 : 1;
    }

    // equivalence first, then by strength. Experiment: the engine does not know its labels, so by symbol.
    private boolean before(L x, L y) {
        if (x.equals(y)) return false;
        boolean xe = "≡".equals(x.toString());
        boolean ye = "≡".equals(y.toString());
        if (xe != ye) return xe;
        return best.apply(x, y).equals(x);
    }

    private class StrongFirstQueue extends ArrayDeque<Fact<V, L>> {
        private final Map<L, ArrayDeque<Fact<V, L>>> perLabel = new HashMap<>();
        private int size;

        @Override
        public boolean add(Fact<V, L> f) {
            perLabel.computeIfAbsent(f.label(), _ -> new ArrayDeque<>()).addLast(f);
            size++;
            return true;
        }

        @Override
        public void addLast(Fact<V, L> f) {
            add(f);
        }

        @Override
        public boolean isEmpty() {
            return size == 0;
        }

        @Override
        public Fact<V, L> removeFirst() {
            L strongest = null;
            for (Map.Entry<L, ArrayDeque<Fact<V, L>>> e : perLabel.entrySet()) {
                if (e.getValue().isEmpty()) continue;
                if (strongest == null || before(e.getKey(), strongest)) strongest = e.getKey();
            }
            size--;
            return perLabel.get(strongest).removeFirst();
        }
    }

    /*
     DIAGNOSTIC (#285): TWINSTATS. Two vertices with the same label to every other vertex are twins. If one of them, the
     leader, did the work for its class, which visits would be left? The classes are determined before each update; the ends
     of the new edges are taken out, as they get something of their own. No result changes.
     */
    private static final boolean TWIN_STATS = Gate.isSet("TWINSTATS");
    // TWINSTATS=sym: only twins that are not linked to each other, or by a label that is its own reverse
    private static final boolean TWIN_SYMMETRIC = "sym".equals(Gate.get("TWINSTATS"));
    private static final int TWIN_MIN_VERTICES = 10;

    /** Shared by the copies an engine makes of itself, for the branches of a method. */
    public static final class TwinCounts {
        // visits, and those that yield a label; 'kept': left when only leaders work, 'inside': of those, within a class
        public long visits, kept, inside, yielding, yieldingKept;
        // over all updates: updates looked at, vertices, followers at the start, taken out by an edge, wrong at the end
        public long updates, vertices, followers, takenOut, wrong, explained;
        public long classNanos, updateNanos;
        public final Map<String, Long> why = new java.util.TreeMap<>();

        @Override
        public String toString() {
            return "visits=" + visits + " kept=" + kept + " inside=" + inside + " yielding=" + yielding + " yieldingKept="
                   + yieldingKept + " updates=" + updates + " vertices=" + vertices + " followers=" + followers + " takenOut="
                   + takenOut + " wrong=" + wrong + " explained=" + explained + " classMs=" + classNanos / 1_000_000 + " updateMs="
                   + updateNanos / 1_000_000 + why.entrySet().stream().sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                           .limit(12).map(e -> " WHY " + e.getValue() + " " + e.getKey()).collect(java.util.stream.Collectors.joining());
        }
    }

    private TwinCounts twins = TWIN_STATS ? new TwinCounts() : null;
    // of the update under way: the leader of each follower, and the rank of each member in its class (leader 0)
    private Map<V, V> twinLeader = Map.of();
    private Map<V, Integer> twinRank = Map.of();

    private static long twinHash(Object v, Object label) {
        long h = v.hashCode() * 0x9E3779B97F4A7C15L + label.hashCode() * 0xC2B2AE3D27D4EB4FL + 0x165667B19E3779F9L;
        h = (h ^ (h >>> 30)) * 0xBF58476D1CE4E5B9L;
        h = (h ^ (h >>> 27)) * 0x94D049BB133111EBL;
        return h ^ (h >>> 31);
    }

    private long twinRow(V v) {
        long sum = 0;
        for (Map.Entry<V, L> e : closure.successors(v)) sum += twinHash(e.getKey(), e.getValue());
        return sum;
    }

    // the same row, but for the entries of the two for each other
    private boolean twinRows(V a, long rowA, V b, long rowB) {
        L ab = closure.label(a, b);
        L ba = closure.label(b, a);
        if (TWIN_SYMMETRIC && ab != null && !ab.equals(reverse.apply(ab))) return false;
        return acceptForComposite.test(a) == acceptForComposite.test(b)
               && rowA - (ab == null ? 0 : twinHash(b, ab)) == rowB - (ba == null ? 0 : twinHash(a, ba));
    }

    private static <W> W twinFind(Map<W, W> parent, W v) {
        W w = v;
        while (true) {
            W up = parent.get(w);
            if (up == null || up.equals(w)) return w;
            w = up;
        }
    }

    private void twinClasses(Collection<Fact<V, L>> seeds) {
        twinLeader = new HashMap<>();
        twinRank = new HashMap<>();
        Map<V, Long> rows = new java.util.LinkedHashMap<>();
        for (V v : closure.sources()) rows.put(v, twinRow(v));
        twins.updates++;
        twins.vertices += rows.size();
        if (rows.size() < TWIN_MIN_VERTICES) return;
        Map<V, V> parent = new HashMap<>();
        Map<Long, V> byRow = new HashMap<>();
        for (Map.Entry<V, Long> e : rows.entrySet()) {
            V a = e.getKey();
            V same = byRow.putIfAbsent(e.getValue(), a);
            if (same != null && closure.label(a, same) == null && twinRows(a, e.getValue(), same, e.getValue())) {
                V x = twinFind(parent, a), y = twinFind(parent, same);
                if (!x.equals(y)) parent.put(x, y);
            }
            for (Map.Entry<V, L> s : closure.successors(a)) {
                Long rowB = rows.get(s.getKey());
                if (rowB != null && twinRows(a, e.getValue(), s.getKey(), rowB)) {
                    V x = twinFind(parent, a), y = twinFind(parent, s.getKey());
                    if (!x.equals(y)) parent.put(x, y);
                }
            }
        }
        Set<V> ends = new HashSet<>();
        for (Fact<V, L> f : seeds) {
            ends.add(f.source());
            ends.add(f.target());
        }
        twinEnds = ends;
        Map<V, List<V>> classes = new java.util.LinkedHashMap<>();
        for (V v : rows.keySet()) classes.computeIfAbsent(twinFind(parent, v), _ -> new ArrayList<>()).add(v);
        for (List<V> members : classes.values()) {
            twins.followers += members.size() - 1;
            if (members.size() == 1) continue;
            List<V> stay = members.stream().filter(v -> !ends.contains(v)).toList();
            twins.takenOut += members.size() - Math.max(1, stay.size());
            for (int i = 0; i < stay.size(); i++) {
                twinRank.put(stay.get(i), i);
                if (i > 0) twinLeader.put(stay.get(i), stay.getFirst());
            }
        }
    }

    private void twinCheck() {
        Map<V, Long> rows = new HashMap<>();
        twinLeader.forEach((v, leader) -> {
            long a = rows.computeIfAbsent(v, this::twinRow);
            long b = rows.computeIfAbsent(leader, this::twinRow);
            if (!twinRows(v, a, leader, b)) {
                twins.wrong++;
                if (twinExplained(v, leader)) twins.explained++;
                twins.why.merge(twinWhy(v, leader), 1L, Long::sum);
            }
        });
    }

    // whether every difference is what the link between the two makes of the other's label
    private boolean twinExplained(V v, V leader) {
        L between = closure.label(v, leader);
        if (between == null) return false;
        for (V t : closure.sources()) {
            if (t.equals(v) || t.equals(leader)) continue;
            L a = closure.label(v, t), b = closure.label(leader, t);
            if (Objects.equals(a, b)) continue;
            if (!twinThrough(a, between, b) && !twinThrough(b, reverse.apply(between), a)) return false;
        }
        return true;
    }

    // 'a' is the best of the other's label and that label seen through the link to the other
    private boolean twinThrough(L a, L toOther, L other) {
        if (a == null || other == null) return false;
        L through = combine.apply(toOther, other);
        return through != null && valid.test(through) && a.equals(best.apply(other, through));
    }

    // the first difference between two that were twins: the link between them, what each has, whether a rule about the
    // names of the ends refuses the leader's label for the other, and whether alternatives were joined before
    private String twinWhy(V v, V leader) {
        String between = "between:" + closure.label(v, leader);
        String joined = twinJoined ? " joined" : "";
        for (V t : closure.sources()) {
            if (t.equals(v) || t.equals(leader)) continue;
            L a = closure.label(v, t), b = closure.label(leader, t);
            if (Objects.equals(a, b)) continue;
            boolean less = a == null || b != null && best.apply(a, b).equals(b);
            V from = less ? v : leader;
            L missing = less ? b : a;
            boolean refused = !acceptForComposite.test(t) || !acceptForComposite.test(from)
                              || !acceptComposite.test(new Fact<>(from, t, missing), from)
                              || !acceptComposite.test(new Fact<>(t, from, reverse.apply(missing)), t);
            String at = twinLeader.containsKey(t) ? " atFollower" : twinEnds.contains(t) ? " atEnd" : " atOther";
            return between + (a == null || b == null ? " missing:" : " weaker:") + missing + (refused ? " refused" : "") + at
                   + joined;
        }
        return between + " row only" + joined;
    }

    private boolean twinJoined;
    private Set<V> twinEnds = Set.of();

    // left when only leaders work: every class of the three is there with its first members only
    private boolean twinKept(V a, V b, V c) {
        int ra = twinRank.getOrDefault(a, 0), rb = twinRank.getOrDefault(b, 0), rc = twinRank.getOrDefault(c, 0);
        if (ra + rb + rc == 0) return true;
        V la = twinLeader.getOrDefault(a, a), lb = twinLeader.getOrDefault(b, b), lc = twinLeader.getOrDefault(c, c);
        return twinFirst(a, ra, la, b, rb, lb, c, rc, lc) && twinFirst(b, rb, lb, a, ra, la, c, rc, lc)
               && twinFirst(c, rc, lc, a, ra, la, b, rb, lb);
    }

    // every member with a lower rank than 'x' is one of the other two
    private static <W> boolean twinFirst(W x, int rank, W leader, W y, int rankY, W leaderY, W z, int rankZ, W leaderZ) {
        if (rank == 0) return true;
        if (rank > 2) return false;
        for (int i = 0; i < rank; i++) {
            if (!(leaderY.equals(leader) && rankY == i || leaderZ.equals(leader) && rankZ == i)) return false;
        }
        return true;
    }

    private void twinVisit(V source, V middle, V target, L result) {
        boolean kept = twinKept(source, middle, target);
        twins.visits++;
        if (kept) {
            twins.kept++;
            if (twinLeader.containsKey(source) || twinLeader.containsKey(middle) || twinLeader.containsKey(target)) {
                twins.inside++;
            }
        }
        if (result != null && derivable(result) && acceptForComposite.test(target) && !source.equals(target)) {
            twins.yielding++;
            if (kept) twins.yieldingKept++;
        }
    }

    private int incrementalUpdate(Collection<Fact<V, L>> seeds, String statementIndex) {
        return incrementalUpdate(seeds, statementIndex, List.of());
    }

    // 'moved': links that are in the closure already, with a witness, and still have to be composed (renameClosure)
    private int incrementalUpdate(Collection<Fact<V, L>> seeds, String statementIndex, List<Fact<V, L>> moved) {
        if (twins == null) return incrementalUpdate0(seeds, statementIndex, moved);
        long start = System.nanoTime();
        twinClasses(seeds);
        long middle = System.nanoTime();
        twins.classNanos += middle - start;
        try {
            int added = incrementalUpdate0(seeds, statementIndex, moved);
            twins.updateNanos += System.nanoTime() - middle;
            twinCheck();
            return added;
        } finally {
            twinLeader = Map.of();
            twinRank = Map.of();
        }
    }

    private int incrementalUpdate0(Collection<Fact<V, L>> seeds, String statementIndex, List<Fact<V, L>> moved) {
        // canonical seed order at THE single entry point: derivation follows the FIFO queue, and
        // derived-fact survival is order-sensitive, so iteration order of the caller's collection
        // (several were per-JVM salted: Set.of pairs, toUnmodifiableSet re-adds) must not leak into
        // the closure. Sorting here makes every update a function of the seed SET.
        List<Fact<V, L>> sortedSeeds = new ArrayList<>(seeds);
        sortedSeeds.sort(printedOrder().thenComparing(f -> String.valueOf(f.label())));
        // SORTEDSUCC: two distinct vertices can print the same name ('oc:112-35.§$$s[-2]'); break that tie too
        if (CANONICAL && vertexComparator != null) {
            sortedSeeds.sort(factOrder()
                    .thenComparing(f -> String.valueOf(f.label())));
        }
        if (PRINT_DUP_LIVE) printDupLive(sortedSeeds);
        if (STRONG_FIRST) sortedSeeds.sort(this::strongerFirst); // stable: the name order stays within one label
        int newFacts = 0;
        Deque<Fact<V, L>> queue = STRONG_FIRST ? new StrongFirstQueue() : new ArrayDeque<>();
        Deque<Fact<V, L>> queueCopy = new ArrayDeque<>();
        queue.addAll(moved);
        queueCopy.addAll(moved);
        for (Fact<V, L> fact : sortedSeeds) {
            boolean added = closure.add(fact.source(), fact.target(), fact.label());
            if (reachImplicit() && (fact.label().equals(reachDown) || fact.label().equals(reverse.apply(reachDown)))) {
                reachPendingRaw.add(fact);
            }
            // a seed IS a graph edge: register its direct witness even when the fact was already derived
            // (closure.add false). A direct witness beats any composite (putIfBetter), makes the fact robust
            // against removal of the intermediates the composite depended on, and makes witness choice
            // independent of whether the direct edge arrived before or after the derivation.
            boolean replaced = witnessIndex.putIfBetter(fact, new Witness.DirectWitness<>(fact, statementIndex));
            if (TRACE) lt("seed@" + statementIndex + " " + fact.print(vertexPrinter)
                          + " added=" + added + " witnessReplaced=" + replaced);
            if (added) {
                newFacts++;
                queue.add(fact);
                queueCopy.add(fact);
                touch(fact);
            }
        }
        if (queue.isEmpty()) {
            return 0;
        }
        LOGGER.debug("New information, statement {}", statementIndex);
        Map<Fact<V, L>, L> composed = split == null ? null : new HashMap<>();

        while (!queue.isEmpty()) {
            countWork();
            Fact<V, L> fact = queue.removeFirst();
            if (split != null) {
                // the pair is composed with all it holds by now, once per label it has held
                L now = closure.label(fact.source(), fact.target());
                if (now == null || now.equals(composed.put(fact, now))) continue;
                fact = new Fact<>(fact.source(), fact.target(), now);
            }
            // STRONGFIRST: a fact whose pair holds another label by now says nothing new, and is not composed
            if (STRONG_FIRST && !fact.label().equals(closure.label(fact.source(), fact.target()))) continue;
            if (LOGGER.isDebugEnabled()) LOGGER.debug("-- inference phase: process {}", fact.print(vertexPrinter));
            propagateForward(fact, queue, false, null);
            propagateBackward(fact, queue, false, null);
            throughLoops(fact, queue);
        }
        // see e.g. TestDependent,2,3 -- they need this optimization phase
        Set<Fact<V, L>> history = new HashSet<>();
        while (!queueCopy.isEmpty()) {
            countWork();
            Fact<V, L> fact = queueCopy.removeFirst();
            if (split != null) {
                L now = closure.label(fact.source(), fact.target());
                if (now == null) continue;
                fact = new Fact<>(fact.source(), fact.target(), now);
            }
            if (history.add(fact)) {
                if (LOGGER.isDebugEnabled()) LOGGER.debug("-- optimization phase: process {}", fact.print(vertexPrinter));
                propagateForward(fact, queueCopy, true, history);
                propagateBackward(fact, queueCopy, true, history);
            }
        }
        LOGGER.debug("End of update, statement {}", statementIndex);
        assert rebuilding || consistencyCheckSucceeds();
        return newFacts;
    }

    private void propagateForward(Fact<V, L> fact, Deque<Fact<V, L>> queue, boolean optimize, Set<Fact<V, L>> history) {
        if (isImplicit(fact.label())) return;
        Iterable<Map.Entry<V, L>> successors = ordered(optimize || DIAG_FULL || split != null
                ? closure.successors(fact.target())
                : graph.successors(fact.target()));
        for (Map.Entry<V, L> edge : successors) {
            if (isImplicit(edge.getValue())) continue;
            if (fruitlessFree && fruitless(fact.label(), edge.getValue())) continue;
            countWork();
            V source = fact.source();
            V target = edge.getKey();
            if (twins != null) twinVisit(source, fact.target(), target, combine.apply(fact.label(), edge.getValue()));
            L nextLabel = restrict(combine.apply(fact.label(), edge.getValue()), source, target, fact.target());
            if (nextLabel == null) continue;
            if (DERIVED_LOOPS && loopLabel != null && source.equals(target)) {
                derivedLoop(source, nextLabel, queue);
                continue;
            }
            if (!WORK_OPS) {
            } else if (!acceptForComposite.test(target) || source.equals(target)) detail(optimize, 'f', "target", null);
            else if (!derivable(nextLabel)) {
                detail(optimize, 'f', "label " + fact.label() + " . " + edge.getValue() + " =", nextLabel);
            }
            if (acceptForComposite.test(target) && !source.equals(target) && derivable(nextLabel)) {
                Fact<V, L> next = new Fact<>(source, target, nextLabel);
                if (split == null && !acceptComposite.test(next, fact.target())) {
                    detail(optimize, 'f', "filter", null);
                    continue;
                }
                if (history != null && history.contains(next)) detail(optimize, 'f', "history", null);
                if (history == null || addToHistory(history, next)) {
                    Fact<V, L> newFact = new Fact<>(fact.target(), target, edge.getValue());
                    Witness<V, L> leftW = witnessIndex.get(fact);
                    Witness<V, L> rightW = witnessIndex.get(newFact);
                    if (WORK_OPS && !(leftW != null && rightW != null && doesNotCreateCycle(next, leftW, rightW))) {
                        detail(optimize, 'f', "witness", null);
                    }
                    if (leftW != null && rightW != null && doesNotCreateCycle(next, leftW, rightW)) {
                        if (weakerThanStored(next)) {
                            detail(optimize, 'f', "weaker", next.label());
                            continue;
                        }
                        Witness.CompositeWitness<V, L> candidate = Witness.CompositeWitness.of(leftW, rightW, fact,
                                newFact, !optimize);
                        boolean improved = witnessIndex.putIfBetter(next, candidate);
                        boolean added = closure.add(next.source(), next.target(), next.label());
                        detail(optimize, 'f', added ? "added" : improved ? "improved" : "same", next.label());
                        if (added) touch(next);
                        if (TRACE && (added || improved)) lt((optimize ? "opt-fwd " : "fwd ")
                                + next.print(vertexPrinter) + " added=" + added + " improved=" + improved
                                + " via " + fact.print(vertexPrinter) + " + " + newFact.print(vertexPrinter));
                        if (added || improved) {
                            if (LOGGER.isDebugEnabled()) LOGGER.debug(" -- -- forward, {} {} {} witness {}",
                                    next.print(vertexPrinter),
                                    added ? "added" : "",
                                    improved ? "improved" : "",
                                    candidate.print(vertexPrinter));
                            if (added || !QUEUE_CHANGED) queue.addLast(next);
                            if (added) completeSymmetrically(next, fact.target(), fact, newFact, candidate, queue, optimize);
                        }
                    }
                }
            }
        }
    }

    /*
    Facts are semantically symmetric-by-reverse (features #2/3; materializeWitnessOrphans already upgrades both
    directions on removal). But the closure's two directions DERIVE independently, so whether the mirror of a
    derived fact exists depended on whether the insertion order happened to enable its own derivation path — a
    fact-level order dependence (the m∩copy flake: 'copy ∩ list' derivable in one order only). Complete the
    mirror immediately. Its witness is the naturally-oriented reversed composition (rev(f∘g) = rev(g)∘rev(f)),
    whose sub-facts exist because edges and mirrors are themselves symmetric — so witness choice stays canonical
    across insertion orders (the diamond pin). acceptForComposite guards feature #9 (no composites TARGETING a
    return variable or a someValue marker).
     */
    private void completeSymmetrically(Fact<V, L> next, V middle, Fact<V, L> left, Fact<V, L> right,
                                       Witness<V, L> fallback, Deque<Fact<V, L>> queue, boolean optimize) {
        L revLabel = restrict(reverse.apply(next.label()), next.target(), next.source(), middle);
        if (revLabel == null || !derivable(revLabel) || !acceptForComposite.test(next.source())) return;
        Fact<V, L> mirror = new Fact<>(next.target(), next.source(), revLabel);
        // (with combination labels 'restrict' has asked this of every member)
        if (split == null && !acceptComposite.test(mirror, middle)) return;
        boolean added = closure.add(mirror.source(), mirror.target(), mirror.label());
        if (added) {
            touch(mirror);
            Fact<V, L> revRight = new Fact<>(right.target(), right.source(), reverse.apply(right.label()));
            Fact<V, L> revLeft = new Fact<>(left.target(), left.source(), reverse.apply(left.label()));
            Witness<V, L> leftW = witnessIndex.get(revRight);
            Witness<V, L> rightW = witnessIndex.get(revLeft);
            Witness<V, L> witness = leftW != null && rightW != null
                    ? Witness.CompositeWitness.of(leftW, rightW, revRight, revLeft, !optimize)
                    : fallback;
            witnessIndex.putIfBetter(mirror, witness);
            if (TRACE) lt("mirror " + mirror.print(vertexPrinter) + " of " + next.print(vertexPrinter));
            if (LOGGER.isDebugEnabled()) LOGGER.debug(" -- -- symmetric completion, {}", mirror.print(vertexPrinter));
            queue.addLast(mirror);
        }
    }

    private boolean addToHistory(Set<Fact<V, L>> history, Fact<V, L> fact) {
        return history.add(fact) && (!reverse.apply(fact.label()).equals(fact.label())
                                     || history.add(new Fact<>(fact.target(), fact.source(), fact.label())));
    }

    // diagnostics for combination labels: COMBODIAG=cycle drops the witness cycle check, =full composes a new
    // fact with the closure's pairs of its target where the engine uses the raw edges, =both; =join those two and
    // the union of two alternatives closed again
    private static final String COMBO_DIAG = String.valueOf(Gate.get("COMBODIAG"));
    private static final boolean DIAG_JOIN = COMBO_DIAG.equals("join") || COMBO_DIAG.equals("all");
    private static final boolean DIAG_CYCLE = COMBO_DIAG.equals("cycle") || COMBO_DIAG.equals("both") || DIAG_JOIN;
    private static final boolean DIAG_FULL = COMBO_DIAG.equals("full") || COMBO_DIAG.equals("both") || DIAG_JOIN;

    private boolean doesNotCreateCycle(Fact<V, L> target, Witness<V, L> left, Witness<V, L> right) {
        if (DIAG_CYCLE || split != null) return true;
        return !left.support().contains(target) && !right.support().contains(target);
    }

    /*
     Combination labels: every vertex that holds a label towards 'v', with that label. The two directions of a pair
     differ where a composite is refused in one of them (none targets a return variable), so the successors of 'v'
     are not its predecessors: 'return m → a' has no 'a ← return m' to find it by. A scan, exact; speed comes after.
     */
    private Iterable<Map.Entry<V, L>> predecessors(V v) {
        List<Map.Entry<V, L>> list = new ArrayList<>();
        for (V p : closure.sources()) {
            L l = closure.label(p, v);
            if (l != null) list.add(Map.entry(p, l));
        }
        return list;
    }

    private static final boolean NO_BWD_ORDER = Gate.isSet("NOBWDORDER");

    private void propagateBackward(Fact<V, L> fact, Deque<Fact<V, L>> queue, boolean optimize, Set<Fact<V, L>> history) {
        if (isImplicit(fact.label())) return;
        V source = fact.source();
        // the fact's own witness, and the closure lookup for a stronger stored label before the other witness and
        // the cycle check: pure tests, reordered (optimization 3; gate NOBWDORDER keeps the old order)
        Witness<V, L> factWitness = NO_BWD_ORDER ? null : witnessIndex.get(fact);
        for (Map.Entry<V, L> edge : ordered(split != null ? predecessors(source) : closure.successors(source))) {
            if (isImplicit(edge.getValue())) continue;
            if (fruitlessFree && fruitless(reverse.apply(edge.getValue()), fact.label())) continue;
            countWork();
            V p = edge.getKey();
            V target = fact.target();
            if (twins != null) twinVisit(p, source, target, combine.apply(reverse.apply(edge.getValue()), fact.label()));
            if (WORK_OPS && !(acceptForComposite.test(target) && !p.equals(source) && !p.equals(target))) {
                detail(optimize, 'b', "target", null);
            }
            if (acceptForComposite.test(target) && !p.equals(source) && !p.equals(target)) {
                L label = edge.getValue();
                L predLabel = reverse.apply(label); // because we're following the successors!
                if (split != null) predLabel = label; // 'predecessors' gives the label of 'p -> source' itself
                L combined = restrict(combine.apply(predLabel, fact.label()), p, target, source);
                if (combined == null) continue;
                if (WORK_OPS && !derivable(combined)) detail(optimize, 'b', "label " + predLabel + " . " + fact.label() + " =", combined);
                if (derivable(combined)) {
                    Fact<V, L> next = new Fact<>(p, target, combined);
                    if (split == null && !acceptComposite.test(next, source)) {
                        detail(optimize, 'b', "filter", null);
                        continue;
                    }
                    if (history != null && history.contains(next)) detail(optimize, 'b', "history", null);
                    if (history == null || addToHistory(history, next)) {
                        if (!NO_BWD_ORDER && (factWitness == null || weakerThanStored(next))) {
                            detail(optimize, 'b', factWitness == null ? "witness" : "weaker", next.label());
                            continue;
                        }
                        Fact<V, L> newFact = new Fact<>(p, source, predLabel);
                        Witness<V, L> leftW = witnessIndex.get(newFact);
                        Witness<V, L> rightW = NO_BWD_ORDER ? witnessIndex.get(fact) : factWitness;
                        if (WORK_OPS && !(leftW != null && rightW != null && doesNotCreateCycle(next, leftW, rightW))) {
                            detail(optimize, 'b', "witness", null);
                        }
                        if (leftW != null && rightW != null && doesNotCreateCycle(next, leftW, rightW)) {
                            if (weakerThanStored(next)) {
                                detail(optimize, 'b', "weaker", next.label());
                                continue;
                            }
                            Witness.CompositeWitness<V, L> candidate = Witness.CompositeWitness.of(leftW, rightW, newFact,
                                    fact, !optimize);
                            // (the doesNotCreateCycle check above IS 'candidate.support() does not contain next';
                            // asserting it again would materialize every candidate's lazy support)
                            boolean added = closure.add(next.source(), next.target(), next.label());
                            if (added) touch(next);
                            boolean improved = witnessIndex.putIfBetter(next, candidate);
                            detail(optimize, 'b', added ? "added" : improved ? "improved" : "same", next.label());
                            if (TRACE && (added || improved)) lt((optimize ? "opt-bwd " : "bwd ")
                                    + next.print(vertexPrinter) + " added=" + added + " improved=" + improved
                                    + " via " + newFact.print(vertexPrinter) + " + " + fact.print(vertexPrinter));
                            if (added || improved) {
                                if (LOGGER.isDebugEnabled()) LOGGER.debug(" -- -- backward, {} {} {} witness {}",
                                        added ? "added" : "",
                                        improved ? "improved" : "",
                                        next.print(vertexPrinter), candidate.print(vertexPrinter));
                                if (added || !QUEUE_CHANGED) queue.addLast(next);
                                if (added) completeSymmetrically(next, source, newFact, fact, candidate, queue, optimize);
                            }
                        }
                    }
                }
            }
        }
    }

    // meant for assertions only!
    boolean consistencyCheckSucceeds() {
        boolean success = true;
        for (Map.Entry<V, Map<V, L>> entry : graph.edges()) {
            for (Map.Entry<V, L> entry2 : entry.getValue().entrySet()) {
                if (singleEdgeConsistencyCheckFails(entry.getKey(), entry2.getKey(), entry2.getValue())) {
                    success = false;
                    // keep going to produce more error messages
                }
                // a raw edge can be one way, or hold another label the other way: each direction is its own entry
                if (split != null) continue;
                if (singleEdgeConsistencyCheckFails(entry2.getKey(), entry.getKey(), reverse.apply(entry2.getValue()))) {
                    success = false;
                }
            }
        }
        return success;
    }

    private boolean singleEdgeConsistencyCheckFails(V from, V to, L label) {
        L inClosure = closure.label(from, to);
        if (inClosure == null) {
            LOGGER.error("Not in closure: {} {} {}", from, label, to);
            return true;
        }
        if (!betterThanOrEqual(inClosure, label)) {
            LOGGER.error("Worse! {} {} {} but have {} in closure", from, label, to, inClosure);
            return true;
        }
        Fact<V, L> fact = new Fact<>(from, to, label);
        Witness<V, L> witness = witnessIndex.get(fact);
        // edges of the label graph must be witnessed as such
        if (witness instanceof Witness.DirectWitness<V, L> dw) {
            boolean different = !(dw.fact().equals(fact));
            if (different) {
                LOGGER.error("Direct witness different! {} vs {} {} {}", dw, from, label, to);
            }
            return different;
        }
        return false;
    }

    private boolean betterThanOrEqual(L l1, L l2) {
        assert l1 != null;
        assert l2 != null;
        return l1.equals(best.apply(l1, l2));
    }

    public Set<V> replaceReturnAffected(V from, V to, L currentLabel, L newLabel, String skipStatementIndex,
                                        Predicate<Fact<V, L>> acceptRaw) {
        clean();
        if (tap != null) tap.replaceReturnAffected(from, to, currentLabel, newLabel, skipStatementIndex, acceptRaw);
        if (WORK_OPS) op = "replaceReturnAffected";
        EngineTap<V, L> t = tap;
        Predicate<Fact<V, L>> ask = t == null ? acceptRaw : f -> {
            boolean a = acceptRaw.test(f);
            t.rawAnswer(f.source(), f.target(), a);
            return a;
        };
        Set<V> affected = replaceReturnAffected(new Fact<>(from, to, currentLabel), newLabel, reverse.apply(newLabel),
                skipStatementIndex, ask, new HashSet<>());
        if (tap != null) tap.done(affected);
        return affected;
    }

    private Set<V> replaceReturnAffected(Fact<V, L> fact, L newLabel, L reverseNewLabel, String skipStatementIndex,
                                         Predicate<Fact<V, L>> acceptRaw, Set<Fact<V, L>> visited) {
        // the witness DAG is meant to be acyclic, but on deeply self-referential structures it can contain a cycle
        // (io.codelaser...parseq); guard against re-entering a fact to avoid unbounded recursion. Fact equality is
        // on source+target, and graph.replace is idempotent, so skipping an already-visited fact is safe.
        if (!visited.add(fact)) return Set.of();
        Witness<V, L> witness = witnessIndex.get(fact);
        if (witness instanceof Witness.DirectWitness<V, L> dw) {
            // a raw edge inserted at skipStatementIndex is the POST-STATE of the very evaluation whose
            // modification triggered this replacement ('1:rr.§$s ⊇ 0:in.§$s' established by the modifying
            // 'rr.embed(in)' itself) — not invalidated knowledge; leave it in place. acceptRaw restricts the
            // rewrite to raw edges the modification actually owns (a composite entailed by intact edges of
            // OTHER variables is not invalidated; see WriteLinksAndModification, gate NOFLIPOWN).
            if (skipStatementIndex != null && skipStatementIndex.equals(dw.statementIndex())) return Set.of();
            if (!acceptRaw.test(fact)) return Set.of();
            // WITNESSCHECK (diagnostic, from review 2026-12-10): a direct witness says the pair is a raw edge. The
            // index is not purged at a removal or a rename, so for a vertex that came back a pair that is now only
            // derived could still have one, and the replacement below would then MAKE the raw edge.
            if (WITNESS_CHECK && !graph.edges(fact.source()).containsKey(fact.target())) {
                System.out.println("WITNESSCHECK direct witness without a raw edge: " + fact.source() + " "
                                   + fact.label() + " " + fact.target() + " at " + dw.statementIndex()
                                   + ", reverse raw edge: " + graph.edges(fact.target()).containsKey(fact.source()));
            }
            if (split != null) {
                // only the member that is replaced goes, the other members of the raw edge stay
                L raw = graph.edges(fact.source()).get(fact.target());
                if (raw != null) {
                    for (L m : split.apply(raw)) if (!m.equals(fact.label())) newLabel = best.apply(newLabel, m);
                    reverseNewLabel = reverse.apply(newLabel);
                }
            }
            boolean replaced;
            if (split != null && !graph.edges(fact.target()).containsKey(fact.source())) {
                replaced = !newLabel.equals(graph.addOneWayEdge(fact.source(), fact.target(), newLabel)); // one way
            } else {
                replaced = graph.replace(fact.source(), fact.target(), newLabel, reverseNewLabel);
            }
            reachVersion = -1;
            if (PATH_EVER && replaced) ever(fact.source(), fact.target(), newLabel);
            if (replaced) touch(fact);
            return replaced ? Set.of(fact.source(), fact.target()) : Set.of();
        }
        if (witness instanceof Witness.CompositeWitness<V, L> cw) {
            Fact<V, L> left = cw.left();
            Fact<V, L> right = cw.right();
            Set<V> set1 = sameOutward(left.label(), fact.label()) ? replaceReturnAffected(left, newLabel, reverseNewLabel, skipStatementIndex, acceptRaw, visited) : Set.of();
            Set<V> set2 = sameOutward(right.label(), fact.label()) ? replaceReturnAffected(right, newLabel, reverseNewLabel, skipStatementIndex, acceptRaw, visited) : Set.of();
            return Stream.concat(Stream.concat(Stream.of(fact.source(), fact.target()), set1.stream()), set2.stream())
                    .collect(Collectors.toUnmodifiableSet());
        }
        return Set.of();
    }

    private boolean sameOutward(L x, L y) {
        return outward == null ? x.equals(y) : outward.apply(x).equals(outward.apply(y));
    }

    /*
     A raw edge that no longer holds, in both directions; the facts derived through it go with it (no materialization:
     unlike a vertex leaving scope, what the edge said is false now). Graph.clear, a field leaving its shared group.
     */
    public void removeSymmetricEdge(V from, V to, String statementIndex) {
        clean();
        if (tap != null) tap.removeSymmetricEdge(from, to, statementIndex);
        boolean removed = graph.removeEdge(from, to);
        if (removed) {
            if (TRACE) lt("removeEdge@" + statementIndex + " " + vertexPrinter.apply(from) + " " + vertexPrinter.apply(to));
            recompute(Set.of(from, to), statementIndex, _ -> true);
        }
        if (tap != null) tap.done(removed);
    }

    public void recompute(Set<V> affected, String statementIndex, Predicate<Fact<V, L>> acceptRemoval) {
        if (split != null && LAZY) {
            staleAround(affected);
            return;
        }
        clean();
        if (tap == null) {
            recompute0(affected, statementIndex, acceptRemoval);
            return;
        }
        tap.recompute(affected, statementIndex, acceptRemoval);
        recompute0(affected, statementIndex, acceptRemoval);
        tap.done(null);
    }

    private void recompute0(Set<V> affected, String statementIndex, Predicate<Fact<V, L>> acceptRemoval) {
        if (WORK_OPS) op = "recompute@" + statementIndex;
        if (TRACE) lt("recompute@" + statementIndex + " affected="
                      + affected.stream().map(vertexPrinter).sorted().collect(Collectors.joining(",")));
        if (split != null) {
            exact("recompute", this::rebuildFromRaw);
            return;
        }
        // remove affected region
        Set<V> remove = new HashSet<>(affected);
        while (true) {
            List<Fact<V, L>> removedFacts = closure.removeFacts(remove, acceptRemoval);
            removedFacts.forEach(this::touch);
            Set<V> extra = witnessIndex.removeFacts(remove, removedFacts);
            if (!remove.addAll(extra)) break;
        }
        // rebuild it. NOTE: seed from the full 'remove' set, not just 'affected': removeFacts above grows 'remove'
        // to include vertices ('extra') whose facts were removed because their witnesses depended on removed facts.
        // Re-seeding only 'affected' left those extra vertices' base edges out of the closure (a base edge present
        // in the graph but missing from the closure -- consistencyCheck failure on '$__sv_ ⊇ $__rv.§ts').
        List<Fact<V, L>> seeds = new ArrayList<>();
        for (V u : remove) {
            for (var edge : graph.successors(u)) {
                seeds.add(new Fact<>(u, edge.getKey(), edge.getValue()));
                seeds.add(new Fact<>(edge.getKey(), u, reverse.apply(edge.getValue())));
            }
        }
        incrementalUpdate(seeds, statementIndex);
    }

    /*
     Combination labels: after a raw edge is weakened or replaced, the closure is the fixpoint of the raw edges as
     they are now, computed from nothing. Exact, and not incremental: speed comes after (notes, section 22).
     Every raw edge keeps the statement of its direct witness.
     */
    private void rebuildFromRaw() {
        rebuildFromRaw(null);
    }

    // 'part': null, or vertices closed under the raw edges in both directions
    private void rebuildFromRaw(Set<V> part) {
        Map<String, List<Fact<V, L>>> seeds = new java.util.TreeMap<>();
        Set<V> all = new HashSet<>(part == null ? graph.vertices() : part);
        for (V u : all) {
            for (var edge : graph.successors(u)) {
                if (u.equals(edge.getKey())) continue;
                Fact<V, L> f = new Fact<>(u, edge.getKey(), edge.getValue());
                String at = witnessIndex.get(f) instanceof Witness.DirectWitness<V, L> dw ? dw.statementIndex() : "mat";
                seeds.computeIfAbsent(at, _ -> new ArrayList<>()).add(f);
            }
        }
        if (part == null) all.addAll(closure.sources());
        List<Fact<V, L>> removed = closure.removeFacts(all, _ -> true);
        witnessIndex.removeFacts(all, removed);
        touched.addAll(all);
        rebuilding = true; // the raw edges enter per statement, the closure holds them all only at the end
        try {
            seeds.forEach((at, list) -> incrementalUpdate(list, at));
        } finally {
            rebuilding = false;
        }
        assert consistencyCheckSucceeds();
    }

    private boolean rebuilding;

    public Set<V> vertices() {
        return graph.vertices();
    }
}