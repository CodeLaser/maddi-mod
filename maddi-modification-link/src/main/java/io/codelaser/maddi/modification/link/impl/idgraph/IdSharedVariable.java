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
 * {@code localvar.SharedVariable} on ids: a group representative. The rep itself is a vertex of the
 * {@link VertexTable} ({@link #rep()}, kind {@code SHARED}, made by {@code IdSharedVariables.create}); this object
 * carries the group's content, a {@link Data} that {@code IdSharedVariables.restore} swaps, as the original's.
 * <p>
 * As the original (a {@code Variable}, equal by name), two objects are equal when their reps are; the original's
 * identity comparisons ({@code ==}) stay identity comparisons in the port, because one object stands for a rep in
 * every copy of the state, as there.
 * <p>
 * PORT: {@code rewire} and {@code acceptForLinkedVariables} are left out: CST rewiring has no id form, and the
 * output filter reads the vertex kind.
 */
public final class IdSharedVariable {
    public static final String PREFIX = "$__sv_";

    // the core-loop counters for TestBuilderChainBench: misses on the assignmentSources memo and rebuilds of the
    // forward adjacency (see SharedVariable). Static, and therefore JVM-global, as the original's.
    private static final LongAdder ASSIGNMENT_SOURCE_COMPUTATIONS = new LongAdder();
    private static final LongAdder FORWARD_ASSIGNMENT_REBUILDS = new LongAdder();

    public static void resetCoreLoopCounters() {
        ASSIGNMENT_SOURCE_COMPUTATIONS.reset();
        FORWARD_ASSIGNMENT_REBUILDS.reset();
    }

    /** Cache misses on {@code assignmentSources}. */
    public static long assignmentSourceComputations() {
        return ASSIGNMENT_SOURCE_COMPUTATIONS.sum();
    }

    /** Rebuilds of the forward adjacency map. */
    public static long forwardAssignmentRebuilds() {
        return FORWARD_ASSIGNMENT_REBUILDS.sum();
    }

    // a directed assignment 'from ← to' (from IS_ASSIGNED_FROM to) that folded these two members into the group.
    // statementIndex records where the assignment happened, so a genuine reassignment (a later statement) can be
    // told apart from a multi-valued assignment (two arms of one statement, 'm = cond ? a : b').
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
     * The memoized {@code IdSharedVariables.assignmentSources}. {@code compute} must be a pure function of this
     * group's assignments and members; it never re-enters this method, so the plain get/put below is safe (and
     * allocates nothing on a hit: not computeIfAbsent with a capturing wrapper, see the original).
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
    }

    public boolean add(int variable) {
        boolean added = data.variables.add(variable);
        if (added) {
            membershipVersion[0]++;
            invalidate();
        }
        return added;
    }

    public void addAssignment(int from, int to, String statementIndex) {
        data.assignments.add(new Assignment(from, to, statementIndex));
        invalidate();
    }

    /** Fold another group's assignments in; goes through here so the memo is dropped. */
    public void addAssignments(List<Assignment> toAdd) {
        if (toAdd.isEmpty()) return;
        data.assignments.addAll(toAdd);
        invalidate();
    }

    // 'from' is the recipient of an assignment recorded at a statement OTHER than 'statementIndex': a genuine
    // reassignment, as opposed to a second arm of the same (multi-valued) assignment.
    public boolean recipientAtOtherStatement(int from, String statementIndex) {
        return data.assignments.stream().anyMatch(a -> a.from() == from && !a.statementIndex().equals(statementIndex));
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
     and root together. Their relation was recorded through the leaving member ('r ← n', 'n ← root'); so bridge it:
     every 'x ← variable' and 'variable ← y' leave 'x ← y', at the index where x was assigned
     (#72, 4a). Gate NOBRIDGE: drop the assignments, as before.
     */
    private static final boolean NO_BRIDGE = Gate.isSet("NOBRIDGE");

    public void remove(int variable) {
        membershipVersion[0]++;
        data.variables.remove(variable);
        List<Assignment> bridges = new ArrayList<>();
        if (!NO_BRIDGE) {
            for (Assignment into : data.assignments) {
                if (variable != into.to() || variable == into.from()) continue;
                for (Assignment outOf : data.assignments) {
                    if (variable == outOf.from() && variable != outOf.to()
                        && outOf.to() != into.from()) {
                        bridges.add(new Assignment(into.from(), outOf.to(), into.statementIndex()));
                    }
                }
            }
        }
        data.assignments.removeIf(a -> variable == a.from() || variable == a.to());
        for (Assignment bridge : bridges) {
            if (!data.assignments.contains(bridge)) data.assignments.add(bridge);
        }
        invalidate();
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
