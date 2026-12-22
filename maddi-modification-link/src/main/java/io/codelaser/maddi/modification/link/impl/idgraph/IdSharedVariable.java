/*
 * maddi: a modification analyzer for duplication detection and immutability.
 * Copyright 2020-2026, CodeLaser BV, https://github.com/CodeLaser/maddi
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.codelaser.maddi.modification.link.impl.idgraph;

import java.util.HashSet;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.IntFunction;

import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTable;

/**
 * A group representative. The rep itself is a vertex of the
 * {@link VertexTable} ({@link #rep()}, kind {@code SHARED}, made by {@code IdSharedVariables.create}); this object
 * carries the group's content, a {@link Data} that {@code IdSharedVariables.restore} swaps.
 * <p>
 * Two objects are equal when their reps are; one object stands for a rep in every copy of the state, so they can be
 * compared with {@code ==}. Outside the graph the rep is a {@code localvar.SharedVariable}.
 */
public final class IdSharedVariable {
    public static final String PREFIX = "$__sv_";

    /**
     * ⭐ THE CORE-LOOP COUNTERS FOR {@code TestBuilderChainBench}, which used to assert a WALL-CLOCK growth ratio
     * and was flaky for it: at n=100 the work is ~50 ms, small enough that JIT warm-up and machine noise move the
     * ratio by 2x, and the guard failed at 31.7x against a threshold of 30 on a build where nothing had regressed.
     * <p>
     * These count the two computations the {@code n³ → n²} fix removed — a miss on {@link #assignmentSourcesCache}
     * and a rebuild of {@link #forwardAssignments} — so the same guard can be expressed as a COUNT, which is
     * deterministic and machine-independent. Measured: identical to the digit across forced re-runs AND inside the
     * 4-fork parallel suite, while the wall clock for the same work moved by a factor of six at the small sizes.
     * See {@code IdSharedVariables.assignmentSources} for why these are the right quantities.
     * <p>
     * Cost: both increments sit on paths that go on to walk the group's whole assignment list. A/B at n=400,
     * three runs each — with 1776/1782/1797 ms, without 1727/1756/1776 ms: overlapping ranges, i.e. at or below
     * the run-to-run noise.
     * <p>
     * ⚠ Static, and therefore JVM-global. That is sound for the one test that reads them because Gradle's
     * {@code maxParallelForks} gives each fork its own JVM and JUnit runs a fork's classes sequentially — but a
     * second concurrent reader in one JVM would need {@link #resetCoreLoopCounters()} to become per-analysis
     * state. {@link io.codelaser.maddi.modification.link.impl.LinkComputerImpl}'s VL2O tier counters are the
     * same idiom.
     */
    private static final LongAdder ASSIGNMENT_SOURCE_COMPUTATIONS = new LongAdder();
    private static final LongAdder FORWARD_ASSIGNMENT_REBUILDS = new LongAdder();

    public static void resetCoreLoopCounters() {
        ASSIGNMENT_SOURCE_COMPUTATIONS.reset();
        FORWARD_ASSIGNMENT_REBUILDS.reset();
    }

    /** The counts of a core that does not count here itself ({@code CoreCounts}). */
    public static void addCoreLoopCounts(long assignmentSourceComputations, long forwardAssignmentRebuilds) {
        ASSIGNMENT_SOURCE_COMPUTATIONS.add(assignmentSourceComputations);
        FORWARD_ASSIGNMENT_REBUILDS.add(forwardAssignmentRebuilds);
    }

    /** Cache misses on {@code assignmentSources}: the quantity that went cubic in a long straight-line method. */
    public static long assignmentSourceComputations() {
        return ASSIGNMENT_SOURCE_COMPUTATIONS.sum();
    }

    /** Rebuilds of the forward adjacency map: the second half of the same blow-up. */
    public static long forwardAssignmentRebuilds() {
        return FORWARD_ASSIGNMENT_REBUILDS.sum();
    }

    // a directed assignment 'from ← to' (from IS_ASSIGNED_FROM to) that folded these two members into the group.
    // Kept so the group's intra-member relation can be reconstructed at summary extraction (the collapse only
    // stores it once; cf. IdVirtualModificationIdenticals.Group for the ≡ analogue). statementIndex records where the
    // assignment happened, so a genuine reassignment (a later statement) can be told apart from a multi-valued
    // assignment (two arms of one statement, e.g. 'm = cond ? a : b' produces 'm ← a' and 'm ← b' at the same index).
    public record Assignment(int from, int to, String statementIndex) {
    }

    /*
     The group's CONTENT (members, recorded assignments and the memos derived from them). The rep is shared by
     every copy of the graph that a branch makes; each copy owns its own Data, and IdSharedVariables points the rep
     at the Data of the state it installs (snapshot/restore).
     */
    public static final class Data {
        private final Set<Integer> variables;
        private final List<Assignment> assignments;
        private final Map<Integer, Set<Integer>> assignmentSourcesCache = new HashMap<>();
        private Map<Integer, List<Integer>> forwardAssignments;
        // per member, the statement indices of the assignments it receives (asFrom) and gives (asTo), counted;
        // kept up to date on an addition, rebuilt after any other change (see statementIndex)
        private Map<Integer, Map<String, Integer>> asFrom;
        private Map<Integer, Map<String, Integer>> asTo;

        public Data() {
            this(new LinkedHashSet<>(), new ArrayList<>());
        }

        public Set<Integer> variables() {
            return variables;
        }

        public List<Assignment> assignments() {
            return assignments;
        }

        private Data(Set<Integer> variables, List<Assignment> assignments) {
            this.variables = variables;
            this.assignments = assignments;
        }

        // the memos are not copied: they are recomputed on demand
        public Data copy() {
            return new Data(new LinkedHashSet<>(variables), new ArrayList<>(assignments));
        }
    }

    private final int rep;
    private Data data = new Data();

    // moves whenever the members of any group of this graph do: see IdGraph.expandRepToMembers
    private final long[] membershipVersion;

    public IdSharedVariable(int rep, long[] membershipVersion) {
        this.rep = rep;
        this.membershipVersion = membershipVersion;
    }

    /** The rep's vertex. */
    public int rep() {
        return rep;
    }

    public Data data() {
        return data;
    }

    public void setData(Data data) {
        membershipVersion[0]++;
        this.data = data;
    }

    /**
     * The memoized {@code assignmentSources}. {@code compute} must be a pure function of this group's assignments
     * and members; it never re-enters this method, so the plain get/put below is safe.
     * <p>
     * ⛔ <b>NOT {@code computeIfAbsent(variable, v -> { COUNTER.increment(); return compute.apply(v); })}.</b> That
     * wrapper CAPTURES {@code compute}, so the JVM allocates it on every call — and calls outnumber misses by
     * ~265:1 here (21 M calls against 80 605 misses at n=400), because the whole point of the memo is that it
     * hits. Measured cost of that mistake on {@code TestBuilderChainBench}: n=400 went 1123 ms → 1372 ms, a 22%
     * tax on the hot path to count the cold one.
     * <p>
     * ⚠ It was nearly missed, because the A/B that cleared it deleted the {@code increment()} and LEFT the
     * wrapper — comparing a capturing lambda against a capturing lambda and reporting "at or below noise".
     * ▶ <b>AN A/B ONLY PRICES WHAT IT ACTUALLY REMOVES.</b> The get/put form allocates nothing on a hit.
     */
    public Set<Integer> assignmentSources(int variable, IntFunction<Set<Integer>> compute) {
        Set<Integer> cached = data.assignmentSourcesCache.get(variable);
        if (cached != null) return cached;
        ASSIGNMENT_SOURCE_COMPUTATIONS.increment();
        Set<Integer> computed = compute.apply(variable);
        data.assignmentSourcesCache.put(variable, computed);
        return computed;
    }

    /** The forward adjacency of {@link #assignments}, shared by every query against this group. */
    public Map<Integer, List<Integer>> forwardAssignments() {
        if (data.forwardAssignments == null) {
            FORWARD_ASSIGNMENT_REBUILDS.increment();
            Map<Integer, List<Integer>> fwd = new HashMap<>();
            for (Assignment a : data.assignments) {
                fwd.computeIfAbsent(a.from(), k -> new ArrayList<>()).add(a.to());
            }
            data.forwardAssignments = fwd;
        }
        return data.forwardAssignments;
    }

    // after a direct edit of assignments() (IdSharedVariables' detached records)
    public void invalidateMemos() {
        invalidate();
    }

    private void invalidate() {
        data.assignmentSourcesCache.clear();
        data.forwardAssignments = null;
        data.asFrom = null;
        data.asTo = null;
    }

    /*
     The statement-index questions below scanned every assignment of the group, for each edge a statement adds:
     quadratic in the size of a group that a long chain of inline conditionals builds (#268). An addition keeps the
     index; any other change drops it.
     */
    private void indexAssignments() {
        if (data.asFrom != null) return;
        data.asFrom = new HashMap<>();
        data.asTo = new HashMap<>();
        for (Assignment a : data.assignments) indexAssignment(a);
    }

    private void indexAssignment(Assignment a) {
        data.asFrom.computeIfAbsent(a.from(), _ -> new HashMap<>()).merge(a.statementIndex(), 1, Integer::sum);
        data.asTo.computeIfAbsent(a.to(), _ -> new HashMap<>()).merge(a.statementIndex(), 1, Integer::sum);
    }

    private void unindexAssignment(Assignment a) {
        decrement(data.asFrom, a.from(), a.statementIndex());
        decrement(data.asTo, a.to(), a.statementIndex());
    }

    private static void decrement(Map<Integer, Map<String, Integer>> index, int variable, String statementIndex) {
        Map<String, Integer> counts = index.get(variable);
        if (counts.merge(statementIndex, -1, Integer::sum) == 0) counts.remove(statementIndex);
        if (counts.isEmpty()) index.remove(variable);
    }

    private static boolean atOtherStatement(Map<String, Integer> indices, String statementIndex) {
        return indices != null && (indices.size() > 1 || !indices.containsKey(statementIndex));
    }

    // 'variable' is the source of an assignment recorded at a statement other than 'statementIndex'
    public boolean sourceAtOtherStatement(int variable, String statementIndex) {
        indexAssignments();
        return atOtherStatement(data.asTo.get(variable), statementIndex);
    }

    public boolean add(int variable) {
        boolean added = data.variables.add(variable);
        if (added) {
            membershipVersion[0]++;
            keepIndexInvalidateRest(List.of()); // a member, no assignment: the statement index stays
        }
        return added;
    }

    public void addAssignment(int from, int to, String statementIndex) {
        Assignment a = new Assignment(from, to, statementIndex);
        data.assignments.add(a);
        keepIndexInvalidateRest(List.of(a));
    }

    private void keepIndexInvalidateRest(List<Assignment> added) {
        Map<Integer, Map<String, Integer>> asFrom = data.asFrom;
        Map<Integer, Map<String, Integer>> asTo = data.asTo;
        invalidate();
        if (asFrom != null) {
            data.asFrom = asFrom;
            data.asTo = asTo;
            added.forEach(this::indexAssignment);
        }
    }

    /** Fold another group's assignments in; goes through here so the memo is dropped. */
    public void addAssignments(List<Assignment> toAdd) {
        if (toAdd.isEmpty()) return;
        data.assignments.addAll(toAdd);
        keepIndexInvalidateRest(toAdd);
    }

    // 'from' is the recipient of an assignment recorded at a statement OTHER than 'statementIndex': a genuine
    // reassignment, as opposed to a second arm of the same (multi-valued) assignment.
    public boolean recipientAtOtherStatement(int from, String statementIndex) {
        indexAssignments();
        return atOtherStatement(data.asFrom.get(from), statementIndex);
    }

    public List<Assignment> assignments() {
        return data.assignments;
    }

    public Set<Integer> variables() {
        return data.variables;
    }

    public void removeAll(Set<Integer> variables) {
        membershipVersion[0]++;
        data.variables.removeAll(variables);
        data.assignments.removeIf(a -> variables.contains(a.from()) || variables.contains(a.to()));
        invalidate();
    }

    /*
     A reassigned member leaves the group, but the others still hold the one object: 'r = n; n = n.next' keeps r
     and root together. Their relation was recorded through the leaving member ('r ← n', 'n ← root'), and summary
     extraction reconstructs it by following the chain; cut out the middle and 'r ← root' is gone
     (CodeLaser/maddi-mod#72, 4a). So bridge it: every 'x ← variable' and 'variable ← y' leave 'x ← y', at the
     index where x was assigned. Gate NOBRIDGE: drop the assignments, as before.
     */
    private static final boolean NO_BRIDGE = Gate.isSet("NOBRIDGE");

    public void remove(int variable) {
        // neither a member nor in an assignment: nothing changes (IdSharedVariables.remove asks every group)
        indexAssignments();
        if (!data.variables.contains(variable) && !data.asFrom.containsKey(variable)
            && !data.asTo.containsKey(variable)) {
            return;
        }
        membershipVersion[0]++;
        data.variables.remove(variable);
        List<Assignment> bridges = new ArrayList<>();
        if (!NO_BRIDGE) {
            // one pass, in the list's order (a nested scan was quadratic in a large group, #268)
            List<Assignment> intos = new ArrayList<>();
            List<Assignment> outOfs = new ArrayList<>();
            for (Assignment a : data.assignments) {
                if (variable == a.to() && variable != a.from()) intos.add(a);
                if (variable == a.from() && variable != a.to()) outOfs.add(a);
            }
            for (Assignment into : intos) {
                for (Assignment outOf : outOfs) {
                    if (outOf.to() != into.from()) {
                        bridges.add(new Assignment(into.from(), outOf.to(), into.statementIndex()));
                    }
                }
            }
        }
        List<Assignment> removed = new ArrayList<>();
        data.assignments.removeIf(a -> {
            boolean r = variable == a.from() || variable == a.to();
            if (r) removed.add(a);
            return r;
        });
        List<Assignment> added = new ArrayList<>();
        if (!bridges.isEmpty()) {
            Set<Assignment> present = new HashSet<>(data.assignments);
            for (Assignment bridge : bridges) {
                if (present.add(bridge)) {
                    data.assignments.add(bridge);
                    added.add(bridge);
                }
            }
        }
        // the statement index stays, updated; the other memos go
        removed.forEach(this::unindexAssignment);
        keepIndexInvalidateRest(added);
    }

    // see IdSharedVariables.evictSource: the records it received go, those it was the source of stay
    public void removeMemberKeepSourceRecords(int variable) {
        membershipVersion[0]++;
        data.variables.remove(variable);
        data.assignments.removeIf(a -> variable == a.from());
        invalidate();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof IdSharedVariable sv && sv.rep == rep;
    }

    @Override
    public int hashCode() {
        return Integer.hashCode(rep);
    }

    @Override
    public String toString() {
        return "rep#" + rep;
    }
}
