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

import static io.codelaser.maddi.modification.link.impl.LinkNatureImpl.CONTAINS_AS_FIELD;

import java.util.AbstractMap;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.TreeSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import io.codelaser.maddi.modification.link.impl.core.CoreTable.Kind;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.LinkNatureImpl;
import io.codelaser.maddi.modification.link.impl.graph.DegradedAnalysisException;
import io.codelaser.maddi.modification.link.impl.graph.Fact;
import io.codelaser.maddi.modification.link.impl.graph.IncrementalFixpointEngine;
import io.codelaser.maddi.modification.link.impl.graph.LabeledGraph;
import io.codelaser.maddi.modification.prepwork.variable.LinkNature;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTable;

/**
 * A method's link graph, on the integer vertices of a {@link VertexTable}: the engine plus the side structures (assignment groups, '≡' groups of
 * modification faces, provenance of direct and mediated edges) that make up a method's link graph. See id-graph.md.
 */
public class IdGraph {
    private final VertexTable t;
    private IncrementalFixpointEngine<Integer, LinkNature> engine;
    private IdVirtualModificationIdenticals virtualModificationIdenticals;
    private final IdSharedVariables sharedVariables;
    // this attempt at the method computes without alternatives: the retry after a work ceiling (LinkComputerImpl)
    private final boolean altSourcesOff;
    // recipients this graph marked as alternatives: whether a retry without them makes sense
    private int alternativesMarked;
    // the work ceiling, as soon as a statement marks alternatives: TestAlternativeSources' retry test
    public static volatile boolean DEGRADE_ON_ALT_SOURCES_FOR_TESTING;
    // recipients marked as alternatives, over the whole run: what the tests read (TestAlternativeSources)
    public static final AtomicLong ALT_MARKS = new AtomicLong();
    private final LabeledGraph.VertexListener<Integer> vertexListener = new LabeledGraph.VertexListener<>() {
        @Override
        public void vertexAdded(Integer v) {
            indexVertex(v);
        }

        @Override
        public void vertexRemoved(Integer v) {
            unindexVertex(v);
        }
    };

    public IdGraph(VertexTable t, IncrementalFixpointEngine<Integer, LinkNature> engine, boolean altSourcesOff) {
        this.t = t;
        this.engine = engine;
        this.altSourcesOff = altSourcesOff;
        this.virtualModificationIdenticals = new IdVirtualModificationIdenticals(t);
        // engine(): a restore and a join replace it
        t.derivingIn(v -> !engine().vertices().contains(v));
        this.sharedVariables = new IdSharedVariables(t);
        engine.setVertexListener(vertexListener);
    }

    /** recipients this graph marked as alternatives, over all its statements */
    public int alternativesMarked() {
        return alternativesMarked;
    }

    public VertexTable table() {
        return t;
    }

    private record DirectKey(int from, int rank, int to) {
        @Override
        public int hashCode() {
            return 31 * Fact.mix(from, to) + rank;
        }
    }

    /** Two variables, in either order. */
    private record Pair(int low, int high) {
        static Pair of(int a, int b) {
            return a < b ? new Pair(a, b) : new Pair(b, a);
        }

        boolean anyIn(Set<Integer> set) {
            return set.contains(low) || set.contains(high);
        }

        @Override
        public int hashCode() {
            return Fact.mix(low, high);
        }
    }

    public record State(IncrementalFixpointEngine<Integer, LinkNature> engine,
                        IdVirtualModificationIdenticals virtualModificationIdenticals,
                        IdSharedVariables.State sharedVariables,
                        Map<Integer, Set<Integer>> verticesByScopePart,
                        Set<Integer> verticesWithRepInScope,
                        Set<Integer> verticesWithReturnPrimary,
                        Set<Integer> freshObjectReturns,
                        Map<Integer, Set<Integer>> patternBindings,
                        Set<Pair> mediatedPairs,
                        Map<DirectKey, LinkNature> directEdges) implements io.codelaser.maddi.modification.link.impl.core.CoreGraph.State {
        public State copy() {
            return copyWith(sharedVariables.copy());
        }

        private State copyWith(IdSharedVariables.State sharedVariablesCopy) {
            Map<Integer, Set<Integer>> byScopePart = new HashMap<>();
            verticesByScopePart.forEach((k, v) -> byScopePart.put(k, new LinkedHashSet<>(v)));
            Map<Integer, Set<Integer>> bindings = new HashMap<>();
            patternBindings.forEach((k, v) -> bindings.put(k, new HashSet<>(v)));
            return new State(engine.copy(), virtualModificationIdenticals.copy(), sharedVariablesCopy, byScopePart,
                    new LinkedHashSet<>(verticesWithRepInScope), new LinkedHashSet<>(verticesWithReturnPrimary),
                    new HashSet<>(freshObjectReturns), bindings, new HashSet<>(mediatedPairs),
                    new HashMap<>(directEdges));
        }
    }

    /** An independent copy of the current state. */
    /** {@code state.copy()}, as a call on this graph: so that a recorder ({@code GRAPHLOG}) sees it. */
    public State copyState(State state) {
        return state.copy();
    }

    /** The extraction's work, charged to the engine ({@code FollowGraph}). */
    public void chargeExtraction(int links) {
        engine.chargeExtraction(links);
    }

    /** The members of the group whose rep is {@code rep}. */
    public Set<Integer> groupVariables(int rep) {
        return sharedVariables.groupVariables(rep);
    }

    /** The groups' names with their reps' vertices, for the canonical digest. */
    public Map<String, Integer> groupsByName() {
        return sharedVariables.groupsByName();
    }

    // the engine's work and its diagnostics, for Java's side (which does not hold the engine)

    /** The engine's work so far, as the work ceiling counts it. */
    public long work() {
        return engine.work();
    }

    public long extractionWork() {
        return engine.extractionWork();
    }

    public void countExtracted(String key) {
        engine.countExtracted(key);
    }

    public Map<String, Long> extracted() {
        return engine.extracted();
    }

    public Map<String, Long> workPerOp() {
        return engine.workPerOp();
    }

    public Map<String, Long> workDetail() {
        return engine.workDetail();
    }

    public List<String> expensiveEdges() {
        return engine.expensiveEdges();
    }

    public Map<Integer, LinkNature> loops() {
        return engine.loops();
    }

    public String printEdges() {
        return engine.printEdges();
    }

    public List<String> closureLines() {
        return engine.closureLines();
    }

    public List<String> closureLines(Function<Integer, String> vertexPrinter, UnaryOperator<String> names) {
        return engine.closureLines(vertexPrinter, names);
    }

    public String closureDigest() {
        return engine.closureDigest();
    }

    public String closureDigest(Function<Integer, String> vertexPrinter, UnaryOperator<String> names) {
        return engine.closureDigest(vertexPrinter, names);
    }

    public State snapshot() {
        return new State(engine, virtualModificationIdenticals, null, verticesByScopePart, verticesWithRepInScope,
                verticesWithReturnPrimary, freshObjectReturns, patternBindings, mediatedPairs, directEdges)
                .copyWith(sharedVariables.snapshot());
    }

    /**
     * The current state itself, not a copy, for a join: this graph must not be used again before the next
     * restore or join.
     */
    public State detach() {
        return new State(engine, virtualModificationIdenticals, sharedVariables.detach(), verticesByScopePart,
                verticesWithRepInScope, verticesWithReturnPrimary, freshObjectReturns, patternBindings,
                mediatedPairs, directEdges);
    }

    /** Install a state; it is owned by this graph from now on (pass a copy to keep using it). */
    public void restore(State state) {
        engine = state.engine();
        engine.setVertexListener(vertexListener);
        virtualModificationIdenticals = state.virtualModificationIdenticals();
        sharedVariables.restore(state.sharedVariables());
        verticesByScopePart = state.verticesByScopePart();
        verticesWithRepInScope = state.verticesWithRepInScope();
        verticesWithReturnPrimary = state.verticesWithReturnPrimary();
        freshObjectReturns = state.freshObjectReturns();
        patternBindings = state.patternBindings();
        mediatedPairs = state.mediatedPairs();
        directEdges = state.directEdges();
        clearRepExpansionCache();
        touchedVariables.clear();
        dirtyEverything = true;
    }

    /*
     The JOIN of the alternatives of a statement (each linked from its own copy of the state before it): their
     union. The engines are united without re-closing (IncrementalFixpointEngine.unionWith); the assignment groups
     keep only the memberships all alternatives agree on (IdSharedVariables.joinAll), and an evicted member is
     linked to each alternative's rep by a plain edge. The alternatives are owned by this graph from now on.
     */
    public void join(List<State> alternatives, String statementIndex) {
        IdSharedVariables.JoinPlan plan = sharedVariables.planJoin(alternatives.stream()
                .map(State::sharedVariables).toList());
        List<State> linked = new ArrayList<>(alternatives.size());
        for (int i = 0; i < alternatives.size(); i++) {
            List<IdSharedVariables.JoinEdge> edges = plan.edgesPerAlternative().get(i);
            if (edges.isEmpty()) {
                linked.add(alternatives.get(i));
            } else {
                restore(alternatives.get(i));
                for (IdSharedVariables.JoinEdge edge : edges) {
                    engine.addSymmetricEdge(edge.from(), edge.to(), LinkNatureImpl.IS_ASSIGNED_FROM, statementIndex);
                    mirrorFaces(edge.from(), edge.to(), statementIndex);
                }
                linked.add(detach());
            }
        }
        restore(linked.getFirst());
        for (State other : linked.subList(1, linked.size())) {
            engine.unionWith(other.engine());
            virtualModificationIdenticals.unionWith(other.virtualModificationIdenticals());
            freshObjectReturns.addAll(other.freshObjectReturns());
            other.patternBindings().forEach((k, v) -> patternBindings.computeIfAbsent(k, _ -> new HashSet<>())
                    .addAll(v));
            mediatedPairs.addAll(other.mediatedPairs());
            directEdges.putAll(other.directEdges());
        }
        sharedVariables.restore(plan.joined());
        clearRepExpansionCache();
        dirtyEverything = true;
    }

    /*
     A member of a group shares the group's field faces ('h.value' IS the rep's 'value'); the join edge that replaces
     an evicted membership ('h ← rep', or 'rep ← h') does not carry them. So, inside the alternative, the member's
     faces -- graph vertices, or members of their own group -- are copied edge by edge onto the rep ('rep.f ← h.f').
     Without them, 'h = new H(v)' in one branch and 'return h' after the statement lost 'add.value ← 0:v' (timefold's
     ToMapPerKeyCounter.add). Not the other way round: after the join the member's name also stands for what it held
     in the other alternatives -- for a reassigned parameter, the caller's object -- so the rep's faces copied onto
     it ('broker.b ← rep.b') read as facts about THAT object's fields (activemq's BrokerService.addInterceptors,
     where 'plugins' then lost its modification).
     */
    private void mirrorFaces(int from, int to, String statementIndex) {
        if (t.kind(from) == Kind.SHARED) mirrorFacesOf(to, from, statementIndex);
        else if (t.kind(to) == Kind.SHARED) mirrorFacesOf(from, to, statementIndex);
    }

    // for each face 'owner.f' (a vertex, or a group member), add 'other.f ← vertex of owner.f'
    private void mirrorFacesOf(int owner, int other, String statementIndex) {
        Set<Integer> faces = new LinkedHashSet<>();
        Set<Integer> vertices = verticesByScopePart.get(owner);
        if (vertices != null) faces.addAll(vertices);
        faces.addAll(sharedVariables.membersRootedAt(owner));
        if (faces.isEmpty()) return;
        for (int face : List.copyOf(faces)) {
            if (face == owner) continue;
            int mirrored = t.rehome(face, owner, other);
            if (mirrored == VertexTable.NONE || mirrored == face) continue;
            int vertex = sharedVariables.translateForward(face);
            if (vertex == VertexTable.NONE || vertex == mirrored) continue;
            engine.addSymmetricEdge(mirrored, vertex, LinkNatureImpl.IS_ASSIGNED_FROM, statementIndex);
        }
    }

    /** The reps (their vertices) of the groups {@code variable} was evicted from by a join, in that set's order. */
    public Set<Integer> detachedReps(int variable) {
        Set<IdSharedVariable> reps = sharedVariables.detachedReps(variable);
        if (reps.isEmpty()) return Set.of();
        Set<Integer> result = new LinkedHashSet<>();
        for (IdSharedVariable rep : reps) result.add(rep.rep());
        return result;
    }

    // see IdSharedVariables.detachedAliases
    public Set<Integer> detachedAliases(int variable) {
        return sharedVariables.detachedAliases(variable);
    }

    /*
     An assigned element has a name for every variable that holds its index: after 'int k = key', 'arr[k]' is 'arr[key]',
     and the graph has it at the index's rep. All of them are the element that is assigned. With the old links of the
     other names still there, 'old = arr[k]; arr[k] = x' put x in old's group, and x never became an element of the
     array (CodeLaser/maddi-mod#289; as #77 below). Gate NOINDEXSPELLINGS.
     */
    private static final boolean NO_INDEX_SPELLINGS = Gate.isSet("NOINDEXSPELLINGS");

    public Set<Integer> withIndexSpellings(Set<Integer> assigned) {
        if (NO_INDEX_SPELLINGS) return assigned;
        Set<Integer> result = null;
        for (int v : assigned) {
            int index = t.kind(v) == Kind.ELEMENT ? t.indexVertex(v) : VertexTable.NONE;
            if (index == VertexTable.NONE || t.parent(v) == VertexTable.NONE || !sharedVariables.isKnown(index)) continue;
            if (result == null) result = new LinkedHashSet<>(assigned);
            result.add(t.element(t.parent(v), sharedVariables.translateForward(index), t.type(v)));
            int array = sharedVariables.isKnown(t.parent(v)) ? sharedVariables.translateForward(t.parent(v)) : t.parent(v);
            result.add(t.element(array, sharedVariables.translateForward(index), t.type(v)));
            for (int same : sharedVariables.allShared(index)) result.add(t.element(t.parent(v), same, t.type(v)));
        }
        return result == null ? assigned : result;
    }

    // the names that withIndexSpellings added leave their groups; the statement's own links do so for the name it uses
    public void dropOtherSpellings(Set<Integer> spellings, Set<Integer> assigned) {
        for (int v : spellings) {
            if (assigned.contains(v) || !sharedVariables.isKnown(v)) continue;
            clearRepExpansionCache();
            touchVariable(v);
            int rep = sharedVariables.translateForward(v);
            if (rep != v) touchVariable(rep);
            touchAll(sharedVariables.allShared(v));
            sharedVariables.remove(v);
        }
    }

    /*
     A variable that gets a computed value ('k = k + 1') leaves its group: no link of the statement does it, as nothing is
     assigned to it as is. It stayed equal to its old value, so after 'int k = key', 'l[k]' was still 'l[key]'
     (CodeLaser/maddi-mod#289). Gate NODROPOLDVALUE.
     */
    private static final boolean NO_DROP_OLD_VALUE = Gate.isSet("NODROPOLDVALUE");

    public void dropOldValue(Set<Integer> computed, String statementIndex) {
        if (NO_DROP_OLD_VALUE) return;
        for (int v : computed) {
            if (!sharedVariables.isKnown(v)) continue;
            clearRepExpansionCache();
            touchVariable(v);
            int rep = sharedVariables.translateForward(v);
            if (rep != v) touchVariable(rep);
            touchAll(sharedVariables.allShared(v));
            // assigned from something itself, it leaves by 'remove', which links the others past it: 'y = s; z = y;
            // y = make()' keeps 'z ← s' (#290)
            if (sharedVariables.isSourceAtOtherStatement(v, statementIndex)
                && !sharedVariables.isReassignment(v, statementIndex)
                && !sharedVariables.groupHoldsReturnValue(v)) {
                sharedVariables.evictSource(v);
            } else {
                sharedVariables.remove(v);
            }
        }
    }

    /*
     A variable gets another value: the elements that have it as their index are named by it no longer
     (CodeLaser/maddi-mod#295). The group keeps the slot's value, under the names that are left.
     */
    public void indexAssigned(Set<Integer> variables, String statementIndex) {
        for (int index : variables) {
            for (int element : sharedVariables.elementsAtIndex(index)) {
                if (sharedVariables.groupHoldsNestedElement(element)) continue;
                clearRepExpansionCache();
                touchVariable(element);
                int rep = sharedVariables.translateForward(element);
                if (rep != element) touchVariable(rep);
                touchAll(sharedVariables.allShared(element));
                sharedVariables.keepNameOfSlot(element, index);
                if (sharedVariables.isSourceAtOtherStatement(element, statementIndex)
                    && !sharedVariables.isReassignment(element, statementIndex)
                    && !sharedVariables.groupHoldsReturnValue(element)) {
                    sharedVariables.evictSource(element);
                } else {
                    sharedVariables.remove(element);
                }
            }
        }
    }

    /*
     On by default since 2026-12-29, opt-out NOKEEPSTORES (CodeLaser/maddi-mod#343): 'r = e; r.value = q; r = f'. The store is known as 'r.value ← q', and goes
     with everything that is named by r when r gets another value; but q is in e. Before that happens, what r's fields and
     elements were assigned is said of another name of r's object: 'e.value ← q'. Settable for tests.
     Not when that name has a value already ('e.value = p; r.value = q'): the two are values of one slot in two groups, and
     one group would make p and q the same object. Not when r can be one of several objects ('r = b ? e : f'): after
     'if (c) { r = new N(); r.next = e; }' nothing says that the store was in the new object only. And not what a statement
     that assigns r says of it: 'r = take(n).appendAll(that)' is that, or a new array with this array's elements.
     */
    public static boolean KEEP_STORES = !Gate.isSet("NOKEEPSTORES");

    // the statements that assign a local
    private final Map<Integer, Set<String>> assignedAt = new HashMap<>();

    void keepStores(Set<Integer> assigned, String statementIndex) {
        for (int v : assigned) {
            if (t.kind(v) != Kind.LOCAL) continue;
            Set<String> before = assignedAt.computeIfAbsent(v, _ -> new HashSet<>());
            Set<String> assignments = new HashSet<>(before);
            before.add(statementIndex);
            Set<Integer> faces = sharedVariables.membersRootedAt(v);
            if (faces.isEmpty() || faces.size() == 1 && faces.contains(v)) continue;
            int name = survivingAlias(v);
            if (name == VertexTable.NONE || assigned.contains(name) || t.kind(name) == Kind.RETURN) continue;
            // a declaration, 'N r = e', is not among the assigned
            for (IdSharedVariable.Assignment a : sharedVariables.groupOf(v).assignments()) {
                if (a.from() == v) assignments.add(a.statementIndex());
            }
            for (int face : List.copyOf(faces)) {
                if (face != v && !t.virtual(face)) {
                    keepStore(face, rehome(face, v, name), v, assignments, statementIndex);
                }
            }
        }
    }

    private void keepStore(int face, int other, int variable, Set<String> assignments, String statementIndex) {
        IdSharedVariable group = sharedVariables.groupOf(face);
        if (group == null || sharedVariables.isKnown(other) || engine.isKnown(other)) return;
        for (IdSharedVariable.Assignment a : List.copyOf(group.assignments())) {
            if (a.from() == face && !t.isPartOf(variable, a.to()) && !assignments.contains(a.statementIndex())) {
                addStatementLink(other, LinkNatureImpl.IS_ASSIGNED_FROM, a.to(), statementIndex, false);
            }
        }
    }

    // the variables a statement assigns: see IdSharedVariables.dropDetached
    public void dropDetached(Set<Integer> assigned) {
        assigned.forEach(sharedVariables::dropDetached);
    }

    /*
     The variables a statement assigns that are a source of their group leave it BEFORE any of the statement's links
     go in (CodeLaser/maddi-mod#77, see mergeEdgeBi). Done at the assignment link alone, the store
     'hashTable[b] = newEntry' first added 'hashTable[b] ∈ hashTable' onto the OLD group (bucketHead's), and the new
     entry never became an element: 'entries ~ table' was lost.
     */
    public void evictReassignedSources(Set<Integer> assigned, String statementIndex) {
        for (int v : assigned) {
            if (sharedVariables.isKnown(v) && sharedVariables.isSourceAtOtherStatement(v, statementIndex)
                && !sharedVariables.isReassignment(v, statementIndex)
                && t.kind(v) != Kind.PARAMETER
                && !sharedVariables.groupHoldsReturnValue(v)) {
                clearRepExpansionCache();
                touchVariable(v);
                int rep = sharedVariables.translateForward(v);
                if (rep != v) touchVariable(rep);
                touchAll(sharedVariables.allShared(v));
                sharedVariables.evictSource(v);
            }
        }
    }

    /*
     An assigned variable's faces (its fields and elements, 'r.element') that are members of a group describe its OLD
     object. They are no graph vertices, so the removal of every vertex rooted at the variable (LinkGraph.compute)
     missed them, and 'r = new Singleton<>(a[0]); r = new Regular<>(b); return r' read 'return.element ← 0:a[0]'.
     guava's ImmutableList.copyOf(E[]) switches between of(elements[0]) and construct(..): its summary had the
     list's element flow INTO the argument's, and Invokable.getParameters' annotations elements turned nullable
     (CodeLaser/maddi-mod#72 4a). As for the variable itself (mergeEdgeBi): a face that is a source at another
     statement is evicted, its records stay; any other face leaves its group.
     */

    public void dropReassignedFaces(Set<Integer> assigned, String statementIndex) {
        for (int v : assigned) {
            for (int face : List.copyOf(sharedVariables.membersRootedAt(v))) {
                if (face == v) continue;
                clearRepExpansionCache();
                touchVariable(face);
                int rep = sharedVariables.translateForward(face);
                if (rep != face) touchVariable(rep);
                touchAll(sharedVariables.allShared(face));
                if (sharedVariables.isSourceAtOtherStatement(face, statementIndex)
                    && !sharedVariables.groupHoldsReturnValue(face)) {
                    sharedVariables.evictSource(face);
                } else {
                    sharedVariables.remove(face);
                }
            }
        }
    }

    public void enterAlternatives() {
        sharedVariables.enterAlternatives();
    }

    public void leaveAlternatives() {
        sharedVariables.leaveAlternatives();
    }

    // set by restore: every variable's next extraction may differ from its previous one
    private boolean dirtyEverything;

    /*
    Vertex indexes, maintained through the engine's vertex listener. They replace full vertex scans that ran
    inside per-statement/per-variable loops — the dominant cost on long straight-line methods (review
    2026-08-05, remedy C):
    - verticesByScopePart: scope-chain member -> vertices whose variableAndScopes contain it. Answers
      isKnownInGraph (mergeEdgeBi's collapse, clear's descendant sweep), FollowGraph's fromList "part of
      primary" scan, and sharedAssignmentEdgeStream's field-mirror scan.
    - verticesWithRepInScope: vertices with a SharedVariable rep in their scope chain — exactly those for
      which expandRepToMembers is non-trivial (FollowGraph's rep-expansion branch).
    - verticesWithReturnPrimary: vertices whose primary is a ReturnVariable (FollowGraph's reverse-return
      block).
    LinkedHashSets: the sets' iteration order is the vertices' engine insertion order, i.e. the same
    relative order the replaced graph.variables() scans produced for the matching subset — emission order
    feeds rank-stable sorts downstream.
     */
    private Map<Integer, Set<Integer>> verticesByScopePart = new HashMap<>();
    private Set<Integer> verticesWithRepInScope = new LinkedHashSet<>();
    private Set<Integer> verticesWithReturnPrimary = new LinkedHashSet<>();

    private void indexVertex(int v) {
        boolean rep = false;
        for (int part : t.variableAndScopes(v)) {
            verticesByScopePart.computeIfAbsent(part, _ -> new LinkedHashSet<>()).add(v);
            if (t.kind(part) == Kind.SHARED) rep = true;
        }
        if (rep) verticesWithRepInScope.add(v);
        if (isReturn(t.primary(v))) verticesWithReturnPrimary.add(v);
    }

    private void unindexVertex(int v) {
        for (int part : t.variableAndScopes(v)) {
            Set<Integer> set = verticesByScopePart.get(part);
            if (set != null) {
                set.remove(v);
                if (set.isEmpty()) verticesByScopePart.remove(part);
            }
        }
        verticesWithRepInScope.remove(v);
        verticesWithReturnPrimary.remove(v);
    }

    private boolean isReturn(int v) {
        return v != VertexTable.NONE && t.kind(v) == Kind.RETURN;
    }

    // instanceof MarkerVariable: the functional-interface variables are markers too
    private boolean isMarker(int v) {
        Kind k = t.kind(v);
        return k == Kind.MARKER || k == Kind.FUNCTIONAL || k == Kind.APPLIED_FUNCTIONAL;
    }

    // vertices v with base ∈ variableAndScopes(v), equivalently Util.isPartOf(base, v). Unmodifiable VIEW:
    // do not hold across graph mutations (isKnownInGraph copies for exactly that reason)
    public Set<Integer> verticesPartOf(int base) {
        Set<Integer> set = verticesByScopePart.get(base);
        return set == null ? Set.of() : Collections.unmodifiableSet(set);
    }

    public Set<Integer> verticesWithRepInScope() {
        return Collections.unmodifiableSet(verticesWithRepInScope);
    }

    public Set<Integer> verticesWithReturnPrimary() {
        return Collections.unmodifiableSet(verticesWithReturnPrimary);
    }

    /*
    Extraction-reuse dirty tracking, graph side (remedy A, review 2026-08-05). The engine tracks closure
    changes itself; everything ELSE an extraction reads — shared-variable groups, VMI groups, mediation
    pairs, pattern bindings — is recorded here, EAGERLY at the mutation site: a membership query at drain
    time sees post-mutation state, which no longer knows the old siblings.
     */
    private final Set<Integer> touchedVariables = new HashSet<>();

    // per-statement walk budget for drainDirtyVariables; exhaustion degrades to dirty-all, never wrong
    private static final long REUSE_BUDGET = Long.getLong("maddi.reuseBudget", 200_000L);

    private final Map<Integer, List<Integer>> repExpansionCache = new HashMap<>();

    private long repExpansionVersion = -1;

    private void clearRepExpansionCache() {
        repExpansionCache.clear();
        ownNamesCache.clear();
    }

    private void touchVariable(int v) {
        touchedVariables.add(v);
    }

    private void touchAll(Collection<Integer> vs) {
        touchedVariables.addAll(vs);
    }

    /*
    The set of variables whose NEXT extraction may differ from their previous one, i.e. the union of the
    "link webs" touched since the last drain — or null when the dirt is global (a return-primary vertex
    changed: the reverse-return block in FollowGraph feeds every primary from return rows).

    The BFS closes the raw dirt over every mechanism that can carry knowledge between variables during
    extraction: closure facts (rows), structural containment (a vertex change affects all its scope
    prefixes; a variable change affects vertices spelled through it — the C index), shared-variable groups
    (reconstruction + faceKeyed/derivedFacesKeyed rehoming, reached via group co-members and the
    members-rooted-at-prefix table), and VMI groups (§m folds). Closure of the dirt over this web is what
    makes per-variable reuse sound: RedundantLinks' cross-variable guard edges come from links, links stay
    within a web, so every web is either entirely reused or entirely recomputed.
     */
    // cheap drain: empties the tracking sets without computing the closure. No caller now, but part of CoreGraph
    public void drainRaw() {
        engine.drainTouched();
        touchedVariables.clear();
        dirtyEverything = false;
    }

    // REUSESTATS: why a drain made everything dirty -- [0] dirtyEverything, [1] budget, [2] a return in the web
    public static final java.util.concurrent.atomic.AtomicLong[] DRAIN_STATS = {
            new java.util.concurrent.atomic.AtomicLong(), new java.util.concurrent.atomic.AtomicLong(),
            new java.util.concurrent.atomic.AtomicLong()};

    /** The variables whose next extraction may differ from their previous one; null when the dirt is global. */
    public Set<Integer> drainDirtyVariables() {
        Set<Integer> seeds = engine.drainTouched();
        seeds.addAll(touchedVariables);
        touchedVariables.clear();
        if (dirtyEverything) {
            dirtyEverything = false;
            DRAIN_STATS[0].incrementAndGet();
            return null;
        }
        if (seeds.isEmpty()) return Set.of();
        Set<Integer> dirty = new HashSet<>();
        Deque<Integer> work = new ArrayDeque<>();
        long[] budget = {REUSE_BUDGET};
        Consumer<Integer> push = v -> {
            budget[0]--;
            if (dirty.add(v)) work.push(v);
        };
        /*
         In id order: the walk expands reps on its way, which makes vertices in the table, and stops at the first return
         it meets, so its order decides which vertices exist afterwards. A HashSet's order depends on its history (its
         capacity, what went in first), which a port of the graph cannot follow (link-core's graph replay).
         */
        seeds.stream().sorted().forEach(push);
        while (!work.isEmpty()) {
            if (budget[0] < 0) {
                DRAIN_STATS[1].incrementAndGet();
                return null; // dirty-all
            }
            int d = work.pop();
            if (isReturn(d) || isReturn(t.primary(d))) {
                DRAIN_STATS[2].incrementAndGet();
                return null; // global dirt
            }
            closureStream(d).forEach(e -> push.accept(e.getKey()));
            verticesByScopePart.getOrDefault(d, Set.of()).forEach(push);
            // an element indexed through d names another slot once d changes ('this.queue[this.size]' after
            // 'size--'): it and what is spelled through it are dirty too (CodeLaser/maddi-mod#262; gate NOINDEXDIRT)
            if (!NO_INDEX_DIRT) {
                for (int element : t.elementsIndexedThrough(d)) {
                    verticesByScopePart.getOrDefault(element, Set.of()).forEach(push);
                }
            }
            if (hasRepInChain(d)) {
                for (int m : cachedRepExpansion(d)) {
                    push.accept(m);
                    t.scopeVariables(m).forEach(push);
                }
            } else {
                t.scopeVariables(d).forEach(push);
            }
            sharedVariables.allShared(d).forEach(push);
            sharedVariables.membersRootedAt(d).forEach(push);
            for (int f : virtualModificationIdenticals.membersRootedAt(d)) {
                virtualModificationIdenticals.groupsOfMember(f).forEach(g -> g.members().forEach(push));
            }
        }
        return dirty;
    }

    private boolean hasRepInChain(int v) {
        for (int x = v; x != VertexTable.NONE; ) {
            if (t.kind(x) == Kind.SHARED) return true;
            Kind k = t.kind(x);
            x = k == Kind.FIELD || k == Kind.ELEMENT ? t.parent(x) : VertexTable.NONE;
        }
        return false;
    }

    public Collection<Integer> allShared(int variable) {
        return sharedVariables.allShared(variable);
    }

    public Set<Integer> derivedShared(int variable) {
        return sharedVariables.derivedShared(variable);
    }

    public Set<Integer> assignmentSources(int variable) {
        return sharedVariables.assignmentSources(variable);
    }

    // return variables that were assigned a fresh, unanalyzable object ('return new URL(...)') whose
    // reduced intermediate never entered the graph; handleReturnVariable adds the '← $_v' marker for them
    private Set<Integer> freshObjectReturns = new HashSet<>();

    // side-band, like freshObjectReturns: record-pattern bindings ('i instanceof R(Object o)' ⟹ o is a
    // genuine component of i). The containment filter (isInvalidFieldContainment) cannot distinguish a
    // pattern binding from an accessor-copy expansion — the distinction is made HERE, at the binding site.
    private Map<Integer, Set<Integer>> patternBindings = new HashMap<>();

    public void markPatternBinding(int container, int binding) {
        patternBindings.computeIfAbsent(container, _ -> new HashSet<>()).add(binding);
        touchVariable(container);
        touchVariable(binding);
    }

    // 'part' (or any of its whole-object group aliases — the cast 'set' of a bound 'o') is a marked
    // pattern binding of 'container'
    public boolean isPatternBindingOrAlias(int container, int part) {
        Set<Integer> bindings = patternBindings.get(container);
        if (bindings == null) return false;
        if (bindings.contains(part)) return true;
        for (int alias : sharedVariables.allShared(part)) {
            if (bindings.contains(alias)) return true;
        }
        return false;
    }

    // a type-pattern alias of an existing binding ('o instanceof Set set' where o is a bound component of i):
    // the alias is the same object, so it is a component of every container o is bound in
    public void markPatternBindingAlias(int original, int alias) {
        for (Map.Entry<Integer, Set<Integer>> entry : patternBindings.entrySet()) {
            if (entry.getValue().contains(original)) {
                entry.getValue().add(alias);
                touchVariable(entry.getKey());
            }
        }
        touchVariable(original);
        touchVariable(alias);
    }

    // side-band mediation provenance (task #39): variable pairs whose direct link was produced through a
    // syntactic mediation (pattern binding, cast). Populated at insertion (simpleAddToGraph) from
    // Link.mediated(); consulted at extraction (WriteLinksAndModification) when statement-level links are
    // rebuilt — both the engine's facts and the shared-variable collapse erase the flag. Unordered pairs:
    // the engine stores both orientations of an edge. Direct pairs only; a chain composed ACROSS a
    // mediated hop is not (yet) tainted — record before consuming this for declared-type decisions.
    private Set<Pair> mediatedPairs = new HashSet<>();

    public void markMediated(int a, int b) {
        if (a != b) {
            mediatedPairs.add(Pair.of(a, b));
            touchVariable(a);
            touchVariable(b);
        }
    }

    public boolean isMediatedPair(int a, int b) {
        return a != b && mediatedPairs.contains(Pair.of(a, b));
    }

    // the edges a statement's own evaluation inserted (LinkGraph.compute), in both orientations, keyed on the
    // nature's rank: the ☷ pass-variant of ≡ is the same edge. Consulted at extraction, as mediatedPairs is, to
    // set Link.derived() on what the closure and the shared-variable reconstruction emit: a fact that was never
    // inserted is a composition. A cleared (reassigned) or removed variable's edges go with it, as its mediation
    // does; the fork/join of a statement unites the alternatives' edges, as it unites their facts.
    // An intermediate ('$__rvN', the value of a switch expression whose block arms are statements of their own, so
    // the reduction within one statement cannot remove it) is a carrier of the statement: the composition
    // across it ('r ← $__rv' + '$__rv ← s' = 'r ← s') is what the reduction would have inserted, and is direct.
    private Map<DirectKey, LinkNature> directEdges = new HashMap<>();

    private static DirectKey directKey(int from, LinkNature linkNature, int to) {
        return new DirectKey(from, linkNature.rank(), to);
    }

    // the direct edges by their source, for the map it was built for (see Graph.directOut)
    private Map<Integer, List<DirectKey>> directOut;
    private Map<DirectKey, LinkNature> directOutFor;
    private int directOutSize;

    private Map<Integer, List<DirectKey>> directOut() {
        if (directOut == null || directOutFor != directEdges || directOutSize != directEdges.size()) {
            directOut = new HashMap<>();
            for (DirectKey key : directEdges.keySet()) {
                directOut.computeIfAbsent(key.from, _ -> new ArrayList<>()).add(key);
            }
            directOutFor = directEdges;
            directOutSize = directEdges.size();
        }
        return directOut;
    }

    private void putDirect(DirectKey key, LinkNature linkNature) {
        Map<Integer, List<DirectKey>> index = directOut();
        if (directEdges.put(key, linkNature) == null) {
            if (MIRROR_UPDATE) {
                touchVariable(key.from());
                touchVariable(key.to());
            }
            if (directLog != null) directLog.add(key);
            index.computeIfAbsent(key.from, _ -> new ArrayList<>()).add(key);
            directOutSize = directEdges.size();
        }
    }

    public void markDirect(int from, LinkNature linkNature, int to) {
        Deque<IdEdge> work = new ArrayDeque<>();
        work.add(new IdEdge(from, linkNature, to));
        while (!work.isEmpty()) {
            IdEdge e = work.poll();
            DirectKey key = directKey(e.from(), e.linkNature(), e.to());
            if (e.from() == e.to() || directEdges.containsKey(key)) continue;
            LinkNature reverse = e.linkNature().reverse();
            putDirect(key, e.linkNature());
            putDirect(directKey(e.to(), reverse, e.from()), reverse);
            if (t.kind(e.to()) == Kind.INTERMEDIATE) composeDirect(e.from(), e.linkNature(), e.to(), work);
            if (t.kind(e.from()) == Kind.INTERMEDIATE) composeDirect(e.to(), reverse, e.from(), work);
        }
    }

    // every direct edge leaving the intermediate 'via' continues the edge 'from -ln-> via'
    private void composeDirect(int from, LinkNature linkNature, int via, Deque<IdEdge> work) {
        List<DirectKey> onward = directOut().get(via);
        if (onward == null) return;
        for (DirectKey key : List.copyOf(onward)) {
            LinkNature combined = linkNature.combine(directEdges.get(key));
            if (combined != null && combined.valid() && engine.isValid(combined) && key.to != from) {
                work.add(new IdEdge(from, combined, key.to));
            }
        }
    }

    public boolean isDirect(int from, LinkNature linkNature, int to) {
        DirectKey key = directKey(from, linkNature, to);
        boolean direct = directEdges.containsKey(key);
        if (MIRROR_MARK_STATS && !direct) {
            if (answeredIndirect == null) answeredIndirect = new java.util.HashSet<>();
            answeredIndirect.add(key);
        }
        return direct;
    }

    /*
     MIRRORMARKSTATS: what the group-edge read's marks do. 'new' counts the mirrors it marks direct that were not;
     'late' those of them that isDirect had answered 'not direct' before in this graph, i.e. links flagged derived
     that an earlier read would have flagged direct. The first 30 late ones are printed.
     */
    public static final boolean MIRROR_MARK_STATS = Gate.isSet("MIRRORMARKSTATS");
    private static final java.util.concurrent.atomic.AtomicLong MIRROR_NEW = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong MIRROR_LATE = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.ConcurrentHashMap<String, Boolean> MIRROR_LATE_METHODS =
            new java.util.concurrent.ConcurrentHashMap<>();
    private java.util.Set<DirectKey> answeredIndirect;

    /** MIRRORMARKSTATS: a mark made in a later statement is no late one. */
    public void newStatement() {
        answeredIndirect = null;
    }

    static {
        if (MIRROR_MARK_STATS) {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("MIRRORMARKSTATS new "
                    + MIRROR_NEW.get() + " late " + MIRROR_LATE.get() + " in " + MIRROR_LATE_METHODS.size()
                    + " methods; rounds capped " + IdGraph.MIRROR_ROUNDS_CAPPED.get())));
        }
    }

    private void markMirrorDirect(int from, LinkNature linkNature, int to) {
        if (!MIRROR_MARK_STATS) {
            markDirect(from, linkNature, to);
            return;
        }
        DirectKey key = directKey(from, linkNature, to);
        DirectKey reverse = directKey(to, linkNature.reverse(), from);
        boolean known = directEdges.containsKey(key);
        markDirect(from, linkNature, to);
        if (known) return;
        MIRROR_NEW.incrementAndGet();
        if (answeredIndirect != null && (answeredIndirect.contains(key) || answeredIndirect.contains(reverse))) {
            long n = MIRROR_LATE.incrementAndGet();
            MIRROR_LATE_METHODS.put(t.methodName(), true);
            if (n <= 30) {
                System.out.println("MIRRORMARKSTATS late " + t.printed(from) + " " + linkNature + " "
                                   + t.printed(to) + " in " + t.methodName());
            }
        }
    }

    /*
     What a vertex about to go carried between two survivors stays direct, as the engine materializes the
     compositions it orphans (IncrementalFixpointEngine.materializeWitnessOrphans): 'r ← s' when the block local
     's' of 'r = switch (k) { case 1 -> { String s = null; yield s; } ... }' goes out of scope, and 'y ← a' from
     'y = x' when 'x = a' is overwritten.
     */
    private void forgetDirect(Set<Integer> gone) {
        if (directEdges.isEmpty()) return;
        /*
         One pass over the edges, indexed by the vanishing end, in the map's order, plus what the compositions add
         while they run (directLog): what one scan of the whole map per vanishing vertex saw, without being quadratic
         when a statement's temporaries leave (#268).
         */
        Map<Integer, List<Map.Entry<DirectKey, LinkNature>>> intoByGone = new HashMap<>();
        Map<Integer, List<Map.Entry<DirectKey, LinkNature>>> outOfByGone = new HashMap<>();
        for (Map.Entry<DirectKey, LinkNature> e : directEdges.entrySet()) {
            DirectKey k = e.getKey();
            if (gone.contains(k.to()) && !gone.contains(k.from())) {
                intoByGone.computeIfAbsent(k.to(), _ -> new ArrayList<>()).add(Map.entry(k, e.getValue()));
            }
            if (gone.contains(k.from()) && !gone.contains(k.to())) {
                outOfByGone.computeIfAbsent(k.from(), _ -> new ArrayList<>()).add(Map.entry(k, e.getValue()));
            }
        }
        // markDirect composes through a surviving intermediate, possibly onto a vanishing vertex: those edges, added
        // while the loop runs, count as well
        directLog = new ArrayList<>();
        try {
            forgetDirect(gone, intoByGone, outOfByGone);
        } finally {
            directLog = null;
        }
        directEdges.keySet().removeIf(key -> gone.contains(key.from()) || gone.contains(key.to()));
    }

    private List<DirectKey> directLog;

    private void forgetDirect(Set<Integer> gone, Map<Integer, List<Map.Entry<DirectKey, LinkNature>>> intoByGone,
                              Map<Integer, List<Map.Entry<DirectKey, LinkNature>>> outOfByGone) {
        for (int g : gone) {
            List<Map.Entry<DirectKey, LinkNature>> into = withLogged(intoByGone.get(g), gone, g, true);
            List<Map.Entry<DirectKey, LinkNature>> outOf = withLogged(outOfByGone.get(g), gone, g, false);
            for (Map.Entry<DirectKey, LinkNature> in : into) {
                for (Map.Entry<DirectKey, LinkNature> out : outOf) {
                    int a = in.getKey().from();
                    int b = out.getKey().to();
                    if (a == b) continue;
                    LinkNature combined = in.getValue().combine(out.getValue());
                    if (combined != null && combined.valid() && engine.isValid(combined)) markDirect(a, combined, b);
                }
            }
        }
    }

    private List<Map.Entry<DirectKey, LinkNature>> withLogged(List<Map.Entry<DirectKey, LinkNature>> indexed,
                                                              Set<Integer> gone, int g, boolean into) {
        List<Map.Entry<DirectKey, LinkNature>> result = indexed == null ? List.of() : indexed;
        for (DirectKey k : directLog) {
            int here = into ? k.to() : k.from();
            int there = into ? k.from() : k.to();
            if (here != g || gone.contains(there)) continue;
            if (result == indexed || result.isEmpty()) result = new ArrayList<>(result);
            result.add(Map.entry(k, directEdges.get(k)));
        }
        return result;
    }

    public void markFreshObjectReturn(int returnVariable) {
        freshObjectReturns.add(returnVariable);
        touchVariable(returnVariable);
    }

    public boolean isFreshObjectReturn(int returnVariable) {
        return freshObjectReturns.contains(returnVariable);
    }

    public IncrementalFixpointEngine<Integer, LinkNature> engine() {
        return engine;
    }

    public boolean containsVariable(int primary) {
        return engine.vertices().contains(primary);
    }

    public Iterable<Map.Entry<Integer, Map<Integer, LinkNature>>> edges() {
        return engine.edges();
    }

    public Iterable<Map.Entry<Integer, Map<Integer, LinkNature>>> edgesWithEquivalence() {
        List<Map.Entry<Integer, Map<Integer, LinkNature>>> res = new LinkedList<>();
        engine.edges().forEach(res::add);
        virtualModificationIdenticals.edges().forEach(res::add);
        return res;
    }

    public Stream<Integer> eqVariables() {
        return virtualModificationIdenticals.variables();
    }

    public Stream<Integer> eqVariables(int variable) {
        return virtualModificationIdenticals.equivalentStream(variable);
    }

    public Stream<IdVirtualModificationIdenticals.Group> eqGroups(int variable) {
        return virtualModificationIdenticals.groupsOf(variable);
    }

    /*
    §m-directional inheritance (consumption-aware; see catalogue): §m ≡ facts are routed into VMI, never the
    graph, so the closure cannot compose 'r.§m ≡ rr.§m' with the graph edge 'rr.§m → 0:in.§m'. For the strict-≡
    (no ☷ pass) groups of 'owner', read each sibling's closure and return the §m-to-§m facts rehomed onto
    owner's face. The CALLER decides when these enter a builder: they must be added AFTER the modification
    decision and the ⊇→~ rewrite collection — emitted earlier, they leak into verdicts (the reverted VMIFP
    experiment: ⊇→~ fired, 'newly created cannot be modified' nearly flipped).
     */
    public List<IdLink> vmiDirectionalFacts(int owner) {
        List<IdLink> result = new ArrayList<>();
        virtualModificationIdenticals.groupsOf(owner).forEach(group -> {
            if (LinkNatureImpl.hasPass(group.linkNature())) return;
            Integer face = group.members().stream()
                    .filter(v -> owner == t.firstRealVariable(v))
                    .filter(t::doNotStackMOnTopOfVirtualField)
                    .findFirst().orElse(null);
            if (face == null) return;
            for (int sib : group.members()) {
                if (sib != face && containsVariable(sib)) {
                    closureStream(sib).forEach(entry -> {
                        int key = entry.getKey();
                        if (t.isVirtualModification(key)
                            && key != face
                            && !group.members().contains(key)
                            && t.doNotStackMOnTopOfVirtualField(key)) {
                            result.add(new IdLink(face, entry.getValue(), key));
                        }
                    });
                }
            }
        });
        return result;
    }

    public void removeEquivalence(Set<Integer> allToRemove2) {
        for (int v : allToRemove2) {
            touchVariable(v);
            virtualModificationIdenticals.groupsOfMember(v).forEach(g -> touchAll(g.members()));
        }
        virtualModificationIdenticals.remove(allToRemove2);
    }

    private static final boolean NO_COULD_MEMBER = Gate.isSet("NOCOULDMEMBER");

    boolean invalidEdge(int from, LinkNature label, int to) {
        if (t.isVirtualModification(from) != t.isVirtualModification(to)) return true;
        if (t.virtual(from) == t.virtual(to)) return false;
        if (label == LinkNatureImpl.CONTAINS_AS_MEMBER
            || label == LinkNatureImpl.IS_ELEMENT_OF
            || label == LinkNatureImpl.IS_ASSIGNED_FROM
            || label == LinkNatureImpl.IS_ASSIGNED_TO) return false;
        if (!NO_COULD_MEMBER
            && (label == LinkNatureImpl.COULD_BE_ELEMENT_OF || label == LinkNatureImpl.COULD_CONTAIN_AS_MEMBER)) {
            return false;
        }
        if (label == LinkNatureImpl.IS_SUBSET_OF || label == LinkNatureImpl.IS_SUPERSET_OF) return false;
        if (label == LinkNatureImpl.IS_IN_OBJECT_GRAPH || label == LinkNatureImpl.OBJECT_GRAPH_CONTAINS) {
            return false;
        }
        // shared elements between an array and a hidden content (#188)
        if (label == LinkNatureImpl.SHARES_ELEMENTS
            && t.arrays(t.type(t.virtual(from) ? to : from)) > 0) {
            return false;
        }
        // the owner ≻ own-virtual-field spine
        if (label == LinkNatureImpl.CONTAINS_AS_FIELD && t.virtual(to) && from == fieldScopeRoot(to)) {
            return false;
        }
        if (label == LinkNatureImpl.IS_FIELD_OF && t.virtual(from) && to == fieldScopeRoot(from)) {
            return false;
        }
        return true;
    }

    /*
     MIRRORMARK: when the field-level mirrors of a direct whole-object assignment are marked direct. The default,
     'update' (below), marks them for all the statement's variables before the write-out. The alternatives, kept for
     comparison (CodeLaser/maddi-mod#284): MIRRORMARK=read, the reading of the group edges marks them, so a link's
     derived flag depends on which variables' group edges were read before (the behaviour until 2026-12-21);
     MIRRORMARK=off: nothing marks them; MIRRORMARK=eager: as 'read', but WriteLinksAndModification reads every
     variable's group edges of the statement before writing out the first one (markMirrors).
     */
    public static final String MIRROR_MARK = mirrorMark(Gate.isSet("MIRRORMARK") ? Gate.get("MIRRORMARK") : "update");

    private static String mirrorMark(String value) {
        if (!List.of("update", "read", "off", "eager").contains(value)) {
            throw new IllegalArgumentException("MIRRORMARK=" + value + ": not one of update, read, off, eager");
        }
        return value;
    }
    private static final boolean MIRROR_MARK_OFF = "off".equals(MIRROR_MARK);

    /** MIRRORMARK=eager: the marks the read of the variable's group edges makes, without the edges. */
    public void markMirrors(int primary) {
        groupEdges(primary, !MIRROR_MARK_OFF);
    }

    public Stream<IdLink> sharedAssignmentEdgeStream(int primary) {
        return groupEdges(primary, !MIRROR_MARK_OFF && !MIRROR_UPDATE).stream();
    }

    /*
     MIRRORMARK=update, the default (CodeLaser/maddi-mod#284): the mirrors are marked direct when the graph is updated, for all the
     statement's variables before their write-out (markGroupMirrors, to a fixpoint: a mirror marked for one variable
     can be the whole-object edge of another's group), and the read marks nothing; every new direct edge dirties its
     ends for the reuse of the next extractions (putDirect).
     */
    public static final boolean MIRROR_UPDATE = "update".equals(MIRROR_MARK);

    /** MIRRORMARK=update: statements whose marking stopped at the round cap with marks still being added. */
    public static final AtomicLong MIRROR_ROUNDS_CAPPED = new AtomicLong();
    private static final int MIRROR_ROUNDS = 5;

    /**
     MIRRORMARK=update: mark the group mirrors of these variables, until no new mark; the number of rounds. Stopping at
     the cap leaves the fixpoint unfinished, and with it the order dependence of #284: it is counted and said.
     */
    public int markGroupMirrors(Collection<Integer> primaries) {
        for (int round = 1; ; round++) {
            int before = directEdges.size();
            for (int p : primaries) groupEdges(p, true);
            if (directEdges.size() == before) return round;
            if (round == MIRROR_ROUNDS) {
                MIRROR_ROUNDS_CAPPED.incrementAndGet();
                System.err.println("MIRRORMARK=update: the mirror marks of " + t.methodName() + " did not settle in "
                                   + MIRROR_ROUNDS + " rounds (" + (directEdges.size() - before)
                                   + " new in the last); the marks may depend on order");
                return round;
            }
        }
    }

    // IdLink's equality is on the pair only, as Link's
    private record GroupEdge(int from, LinkNature linkNature, int to, boolean mediated, boolean direct) {
    }

    private List<IdLink> groupEdges(int primary, boolean mark) {
        List<IdLink> result = new ArrayList<>();
        /*
         CodeLaser/maddi-mod#286: a group of faces repeats its edges, once per member that is spelled on the primary:
         80,201 links between 601 pairs, for a chain of 200 calls. A repeat adds the same links again, which every
         reader drops, unless a mark made since the first time turned the edge into a direct one.
         */
        Set<GroupEdge> seen = new HashSet<>();
        sharedVariables.assignmentEdgeStream(primary, this::isMediatedPair).forEach(link -> {
            int from = link.from(), to = link.to();
            boolean direct = mark && isDirect(from, link.linkNature(), to);
            if (!seen.add(new GroupEdge(from, link.linkNature(), to, link.mediated(), direct))) return;
            result.add(link);
            // field-level mirrors of a reconstructed whole-object assignment
            int repFrom = sharedVariables.translateForward(from);
            if (t.kind(repFrom) == Kind.SHARED && repFrom == sharedVariables.translateForward(to)) {
                for (int v : List.copyOf(verticesPartOf(repFrom))) {
                    if (v != repFrom) {
                        int fromSub = rehome(v, repFrom, from);
                        int toSub = rehome(v, repFrom, to);
                        if (t.doNotStackMOnTopOfVirtualField(fromSub) && t.doNotStackMOnTopOfVirtualField(toSub)) {
                            if (direct) markMirrorDirect(fromSub, link.linkNature(), toSub);
                            result.add(new IdLink(fromSub, link.linkNature(), toSub, link.mediated()));
                        }
                    }
                }
                // a field of the SOURCE face collapsed into a DIFFERENT group: project it onto the recipient
                if (link.linkNature().isAssignedFrom()) {
                    sharedVariables.memberFieldsOf(to).forEach(m -> {
                        int rehomed = rehome(m, to, from);
                        if (t.doNotStackMOnTopOfVirtualField(rehomed) && t.doNotStackMOnTopOfVirtualField(m)) {
                            if (direct) markMirrorDirect(rehomed, link.linkNature(), m);
                            result.add(new IdLink(rehomed, link.linkNature(), m, link.mediated()));
                            // ... and what that member-field was itself assigned from in its own group (#23)
                            if (link.linkNature() == LinkNatureImpl.IS_ASSIGNED_FROM) {
                                for (int s : sharedVariables.assignmentSources(m)) {
                                    if (s == m || s == rehomed) continue;
                                    if (t.doNotStackMOnTopOfVirtualField(s)) {
                                        result.add(new IdLink(rehomed, link.linkNature(), s, link.mediated()));
                                    }
                                }
                            }
                        }
                    });
                }
            }
        });
        return result;
    }

    // another member of 'variable's shared group: it survives clearing 'variable' (a reassignment) and stands for
    // the same object until then. Null when 'variable' is in no group, or alone in it.
    /*
     CodeLaser/maddi-mod#325: what a variable that is about to be reassigned can hold, when no other member of
     its group can stand for it: 'c = b ? r : s' has its two values as plain edges and is in no group (markMultiValuedRecipients), and
     'c = c.self()' became 'c ← c'. Asked before the statement removes the edges of what it assigns.
     On by default since 2026-12-27, opt-out NOOLDVALUES. Settable for tests.
     */
    public static boolean OLD_VALUES = !Gate.isSet("NOOLDVALUES");

    List<Integer> valuesOf(int variable) {
        if (survivingAlias(variable) != VertexTable.NONE) return List.of();
        Set<Integer> values = new java.util.TreeSet<>(t::compare);
        for (Map.Entry<Integer, LinkNature> e : engine.edges(sharedVariables.translateForward(variable))) {
            int to = e.getKey();
            if (!e.getValue().isAssignedFrom() || t.virtual(to) || isMarker(to)) continue;
            // any name of the value will do, but not that of a group, nor one that goes with this statement
            expandRepToMembers(to).filter(m -> t.kind(m) != Kind.SHARED && t.kind(m) != Kind.INTERMEDIATE
                                               && t.kind(m) != Kind.RETURN && !t.isPartOf(variable, m))
                    .min(t::compare).ifPresent(values::add);
        }
        return List.copyOf(values);
    }

    public int survivingAlias(int variable) {
        return sharedVariables.allShared(variable).stream()
                .filter(v -> v != variable && t.kind(v) != Kind.INTERMEDIATE)
                .min(t::compare).orElse(VertexTable.NONE);
    }

    public boolean isPureAssignmentSource(int variable) {
        return sharedVariables.isPureAssignmentSource(variable);
    }

    public Stream<IdLink> virtualModificationEdgeStream(int primary) {
        Set<Integer> variables = virtualModificationIdenticals.variablesPartOf(primary);
        Stream<IdLink> own = variables.stream()
                .flatMap(v -> virtualModificationIdenticals.groupsOfMember(v).flatMap(g -> g.expand(t, v)));
        // §m knowledge of an assignment SOURCE transfers to the recipient
        List<IdLink> inherited = new ArrayList<>();
        for (int face : sharedVariables.assignmentSources(primary)) {
            for (int v : virtualModificationIdenticals.variablesPartOf(face)) {
                int rehomed = rehome(v, face, primary);
                virtualModificationIdenticals.groupsOfMember(v)
                        .flatMap(g -> g.expand(t, rehomed)).filter(l -> l.from() != l.to())
                        .forEach(inherited::add);
            }
        }
        return Stream.concat(own, inherited.stream());
    }

    public void clear(int variable, String statementIndex) {
        touchVariable(variable);
        int rep = sharedVariables.translateForward(variable);
        if (rep != variable) touchVariable(rep);
        touchAll(sharedVariables.allShared(variable));
        clearRepExpansionCache();
        sharedVariables.remove(variable);
        if (rep != variable) dropOwnerContainment(variable, rep, statementIndex);
        Set<Integer> set = new HashSet<>(isKnownInGraph(variable));
        set.add(variable);
        if (engine.removeVertices(set)) {
            engine.recompute(set, statementIndex, _ -> true);
        }
        mediatedPairs.removeIf(pair -> {
            boolean remove = pair.anyIn(set);
            if (remove) touchAll(List.of(pair.low, pair.high));
            return remove;
        });
        forgetDirect(set);
    }

    /*
     #224. 'b = box.copy(); b.l = new ArrayList<>()'. 'b.l ← this.box.l' put the two fields in
     one group, and their owners' containment edges went onto its rep ('$__sv_l ≺ b', '$__sv_l ≺ this.box'). When b.l
     is reassigned it leaves the group, but the rep's edge to b stayed: the old list still looked held by b, and
     'this.box ≈ b' was derived from it, so that b's modification (it has a new l) reached this.box. The edge goes
     with the member, unless another member of the group is a field of the same owner. What the rep says of the old
     object itself stays.
     */

    private void dropOwnerContainment(int member, int rep, String statementIndex) {
        if (t.kind(member) != Kind.FIELD || t.parent(member) == VertexTable.NONE) return;
        int owner = t.parent(member);
        IdSharedVariable group = sharedVariables.groupOf(rep) == null && t.kind(rep) == Kind.SHARED
                ? sharedVariables.groupWithRep(rep) : sharedVariables.groupOf(rep);
        if (group != null && group.variables().stream().anyMatch(v -> v != member
                && t.kind(v) == Kind.FIELD && t.parent(v) == owner)) {
            return;
        }
        int ownerNow = sharedVariables.translateForward(owner);
        for (int o : ownerNow == owner ? List.of(owner) : List.of(owner, ownerNow)) {
            LinkNature l = null;
            if (engine.isKnown(rep)) {
                for (Map.Entry<Integer, LinkNature> e : engine.edges(rep)) if (e.getKey() == o) l = e.getValue();
            }
            if (l == LinkNatureImpl.IS_FIELD_OF) {
                touchVariable(o);
                engine.removeSymmetricEdge(rep, o, statementIndex);
            }
        }
    }

    // diagnostic: NOSV=1 in the environment disables the shared-variable collapse (assignments stay first-class
    // edges), so the O(N^2) part-of link explosion is not bounded. Used to demonstrate what sv prevents.
    private static final boolean NOSV = Gate.isSet("NOSV");

    /*
     Alternatives are not aliases. A recipient assigned several values in one statement ('m = c ? a : b'; a call
     result whose summary returns one of two arguments, 'newType ← 0:ownerType, newType ← 1:rawType') may hold either
     value, but the values are not each other. Collapsing them into one group claimed they were: expanding the rep for
     one source handed it the other's edges, and guava's TypeResolver.resolveParameterizedType read the conditional's
     null on resolvedRawType ('(owner?.let { resolveType(it) })!!', CodeLaser/maddi-mod#72). The join of a statement's
     alternatives already evicts such members (IdSharedVariables.planJoin); within one statement the recipient now
     keeps its sources as plain edges onto their reps, and forms no group with them. Marked per statement by
     LinkGraph.compute, from the statement's own links.
     */
    private final Set<Integer> multiValued = new HashSet<>();

    void markMultiValuedRecipients(List<IdLink> statementLinks) {
        multiValued.clear();
        if (altSourcesOff) return;
        Map<Integer, Set<Integer>> sources = new LinkedHashMap<>();
        for (IdLink link : statementLinks) {
            if (link.linkNature().isAssignedFrom() && !isMarker(link.to())
                && link.from() == t.primary(link.from())
                && !t.virtual(link.from()) && !t.virtual(link.to()) && !t.isPartOf(link.from(), link.to())) {
                sources.computeIfAbsent(link.from(), _ -> new LinkedHashSet<>()).add(link.to());
            }
        }
        Map<Integer, Integer> parent = new HashMap<>();
        Function<Integer, Integer> find = new Function<>() {
            @Override
            public Integer apply(Integer v) {
                int rep = sharedVariables.translateForward(v);
                int p = parent.getOrDefault(rep, rep);
                while (p != parent.getOrDefault(p, p)) p = parent.get(p);
                parent.put(rep, p);
                return p;
            }
        };
        sources.forEach((recipient, set) -> {
            if (set.size() == 1) {
                int a = find.apply(recipient);
                int b = find.apply(set.iterator().next());
                if (a != b) parent.put(a, b);
            }
        });
        Map<Integer, Set<Integer>> candidates = new LinkedHashMap<>();
        sources.forEach((recipient, set) -> {
            Set<Integer> values = set.stream().map(find).collect(Collectors.toCollection(LinkedHashSet::new));
            if (values.size() > 1 && !aliasingIsMoot(recipient, set)) candidates.put(recipient, values);
        });
        Map<Integer, Integer> uses = new HashMap<>();
        candidates.values().forEach(values -> values.forEach(v -> uses.merge(v, 1, Integer::sum)));
        candidates.forEach((recipient, values) -> {
            if (values.stream().allMatch(v -> uses.get(v) == 1)) multiValued.add(recipient);
        });
        if (!multiValued.isEmpty()) {
            alternativesMarked += multiValued.size();
            ALT_MARKS.addAndGet(multiValued.size());
            if (DEGRADE_ON_ALT_SOURCES_FOR_TESTING) {
                throw new DegradedAnalysisException(DegradedAnalysisException.Reason.WORK_CEILING);
            }
        }
    }

    /*
     Alternatives whose grouping claims nothing the method can observe keep their group (CodeLaser/maddi-mod#89):
     - a value without identity: 'type = getType(c)', one of CodeConstants' ints; 'wildcard = switch (..) { case '*' ->
       WILDCARD_UNBOUND; .. }'. As plain edges each constant became a source of its own, and the summaries of
       fernflower's VarType.getType and getMinTypeInFamily changed for nothing.
     - sources that are all objects created by a callee: 'descriptor.superclass = GenericType.parse(superCl)', whose
       summary returns one of four 'new GenericType(..)' (oc:122, oc:126, oc:129, oc:133). No variable of this method is
       among them, so the group aliases nothing here; as plain edges the result's fields went from '≺ oc' (field of)
       to '≈ oc' (shares fields with), both ways, and StructClass.create, two calls up, grew past the work ceiling.
     Public for TestAlternativeSources.
     */
    public boolean aliasingIsMoot(int recipient, Set<Integer> sources) {
        if (t.typeFlag(t.type(recipient), VertexTable.T_PRIMITIVE_STRING_CLASS)) {
            return true;
        }
        return sources.stream().allMatch(v -> t.kind(v) == Kind.OBJECT_CREATION);
    }

    /*
     EDGEORDER=reverse: the links of one statement, and the mirrors of one expansion round, enter the graph in the
     reverse of their usual order; =links, =mirrors: one of the two only. The closure must not depend on it (the order
     ratchet, notes/alias-faces-design.md section 29, scripts/link-ratchets.sh).
     */
    private static final String EDGE_ORDER = Gate.get("EDGEORDER");
    // EDGEORDER=links, =mirrors: one of the two only
    static final boolean EDGE_ORDER_LINKS = "reverse".equals(EDGE_ORDER) || "links".equals(EDGE_ORDER);
    static final boolean EDGE_ORDER_MIRRORS = "reverse".equals(EDGE_ORDER) || "mirrors".equals(EDGE_ORDER);

    /*
     Decisions 21 and 22 (notes, section 37), the default with COMBOLABELS: the assignments of a batch that can make
     or join a group enter before every other link, so that a link names a variable by the group it ends the statement
     in; among them, those between shallower variables first, as a field is written through the group of what it is a
     field of, and a group has the more specific type of its members (GROUPS_DEPTH); and what an assigned variable does
     to its group is decided once per batch (GROUPS_BATCH). NOGROUPSFIRST: without; GROUPSFIRST=1, =depth, =batch: up
     to that step, also without COMBOLABELS.
     */
    private static final String GROUPS_FIRST_GATE = Gate.get("GROUPSFIRST");
    // GROUPSFIRST (experiment, section 37): see LinkGraph.compute
    // decision 21: the default with COMBOLABELS; gate NOGROUPSFIRST to go back
    static final boolean GROUPS_FIRST = GROUPS_FIRST_GATE != null
                                        || LinkNatureImpl.COMBO_LABELS && !Gate.isSet("NOGROUPSFIRST");
    // GROUPSFIRST=batch: and what an assigned variable does to its group decided once per batch
    // decision 22: the default with the rest; GROUPSFIRST=depth to go without
    static final boolean GROUPS_BATCH = "batch".equals(GROUPS_FIRST_GATE) || GROUPS_FIRST_GATE == null && GROUPS_FIRST;
    /*
     GROUPSFIRST=depth, =batch: among the group-forming assignments, those between shallower variables first
     ('array ← other' before 'array[0] ← other[0]'): a field or an element is written through the group of what
     it is a field or an element of, so that group has to be there first. Not an order by name.
     */
    static final boolean GROUPS_DEPTH = "depth".equals(GROUPS_FIRST_GATE) || GROUPS_BATCH;

    /** {@code batch} in the order in which it enters the graph, see EDGEORDER and GROUPS_FIRST. */
    <T> List<T> inBatchOrder(List<T> batch, boolean reversed, ToIntFunction<T> from, Function<T, LinkNature> nature,
                             ToIntFunction<T> to, String statementIndex) {
        List<T> result = batch;
        if (reversed) {
            result = new ArrayList<>(result);
            Collections.reverse(result);
        }
        if (!GROUPS_FIRST) return result;
        List<T> grouping = new ArrayList<>();
        List<T> others = new ArrayList<>();
        for (T link : result) {
            (formsGroup(from.applyAsInt(link), nature.apply(link), to.applyAsInt(link)) ? grouping : others).add(link);
        }
        if (GROUPS_DEPTH) {
            grouping.sort(Comparator.comparingInt(l -> Math.max(depth(from.applyAsInt(l)), depth(to.applyAsInt(l)))));
        }
        if (GROUPS_BATCH) beforeGroupForming(grouping.stream().mapToInt(from).toArray(), statementIndex);
        grouping.addAll(others);
        return grouping;
    }

    private int depth(int v) {
        int d = 0;
        for (int c = v; c != VertexTable.NONE; d++) {
            c = t.kind(c) == Kind.ELEMENT || t.kind(c) == Kind.FIELD ? t.parent(c) : VertexTable.NONE;
        }
        return d;
    }

    // the test of mergeEdgeBi for an assignment that may collapse into a group, without the state of the groups
    private boolean formsGroup(int from, LinkNature linkNature, int to) {
        return !NOSV && linkNature.isAssignedFrom() && !isMarker(to) && !t.virtual(from) && !t.virtual(to)
               && !multiValued.contains(from)
               && !(isFaceOfConstant(from) || isFaceOfConstant(to));
    }

    /*
     What an assigned variable does to the group it is in, read once for the whole batch against the groups as they are
     before it: it leaves (a reassignment), its group lets it go (a source assigned anew), or its assignments of this
     batch stay plain edges. mergeEdgeBi asked this of every assignment in turn, against what the one before had left.
     */
    private final Set<Integer> plainThisBatch = new HashSet<>();
    private final Set<Integer> decidedThisBatch = new HashSet<>();

    private void beforeGroupForming(int[] assigned, String statementIndex) {
        afterBatch();
        for (int from : assigned) {
            if (!decidedThisBatch.add(from) || !sharedVariables.isKnown(from)) continue;
            boolean leaves = t.kind(from) != Kind.RETURN && sharedVariables.isReassignment(from, statementIndex);
            boolean source = sharedVariables.isSourceAtOtherStatement(from, statementIndex);
            boolean evicted = !leaves && source && t.kind(from) != Kind.PARAMETER
                              && !sharedVariables.groupHoldsReturnValue(from);
            if (leaves || evicted) {
                clearRepExpansionCache();
                touchVariable(from);
                int oldRep = sharedVariables.translateForward(from);
                if (oldRep != from) touchVariable(oldRep);
                touchAll(sharedVariables.allShared(from));
                if (leaves) sharedVariables.remove(from);
                else sharedVariables.evictSource(from);
            } else if (source) {
                plainThisBatch.add(from);
            }
        }
    }

    // see IncrementalFixpointEngine.startBatch. BATCHUPDATE=recompute or last: variants, for comparison. Settable for tests
    public static boolean BATCH_UPDATE = !Gate.isSet("NOBATCHUPDATE");

    void startUpdate() {
        if (BATCH_UPDATE) engine.startBatch();
    }

    void endRound() {
        if (BATCH_UPDATE) engine.flushBatch();
    }

    void endUpdate() {
        if (BATCH_UPDATE) engine.endBatch();
    }

    /** After the batch given to {@link #inBatchOrder} has entered. */
    void afterBatch() {
        plainThisBatch.clear();
        decidedThisBatch.clear();
    }

    boolean mergeEdgeBi(int from, LinkNature linkNature, int to, String statementIndex) {
        boolean traced = Gate.isSet("TRACEVAR") && (t.printed(from).contains(Gate.get("TRACEVAR"))
                                                    || t.printed(to).contains(Gate.get("TRACEVAR")));
        if (traced) {
            System.out.println("CTRACE mergeEdgeBi " + statementIndex + ": " + t.printed(from) + " " + linkNature + " "
                               + t.printed(to) + "   [" + t.key(from) + " | " + t.key(to) + "]"
                               + " before: " + groupState(from) + " | " + groupState(to) + "   in " + inMethod());
        }
        boolean result = mergeEdgeBi0(from, linkNature, to, statementIndex);
        if (traced) {
            System.out.println("CTRACE   -> " + result + " after: " + groupState(from) + " | " + groupState(to));
        }
        return result;
    }

    // the method being linked, for traces
    private String inMethod() {
        return t.methodName();
    }

    public String groupState(int v) {
        IdSharedVariable g = sharedVariables.groupOf(v);
        return "tf=" + t.printed(sharedVariables.translateForward(v)) + " known=" + sharedVariables.isKnown(v)
               + " group=" + (g == null ? "-" : t.printed(g.rep()) + g.variables().stream().map(t::printed).toList())
               + " inGraph=" + isKnownInGraph(v).stream().map(t::printed).toList();
    }

    /*
     CodeLaser/maddi-mod#158, on by default since 2026-12-01; it was the experiment gate CONSTNOFACES: no edge with an end that is a face of a
     constant marker ('$_ce0.§$s', '$_ce2.names') enters the graph. A constant (null, a string, a number) has no fields
     the analysis tracks, and one marker stands for the constant at every place it reaches. Such faces are made where
     a callee's summary is applied with a literal argument ('copyInto(dst, null)' gives 'dst.§$s ~ $_ce0.§$s') and
     by the expansion mirroring a variable's fields onto the constant it was assigned; every variable that touched the
     constant then links to them (guava SubtypeTester.isSubtype: 571 of the 1,254 links of 'returnType', the method
     over the work ceiling). The edge to the bare marker stays.
     */
    // settable for tests

    boolean isFaceOfConstant(int v) {
        int primary = t.primary(v);
        return primary != VertexTable.NONE && primary != v && t.kind(primary) == Kind.MARKER && t.flag(primary, VertexTable.CONSTANT_MARKER);
    }

    private static final boolean SELF_VERTEX = Gate.isSet("SELFVERTEX");

    /*
     A variable reassigned from a marker (a constant: 'l = p; l = "x"; return l;') stayed in the group of its old
     value, so the method returned 'p' too. The group branch below only handles non-marker sources. Not inside an
     alternative: the join of a branch where the variable left its group with one where it did not loses the
     constant's edge (TestNullFlowProbe.locals), and keeping the old value there is what the join gives anyway.
     Opt-out NOMARKERREASSIGN.
     */
    public static final boolean MARKER_REASSIGN = !Gate.isSet("NOMARKERREASSIGN");

    private boolean mergeEdgeBi0(int from, LinkNature linkNature, int to, String statementIndex) {
        if (isFaceOfConstant(from) || isFaceOfConstant(to)) return false;
        if (!engine.isValid(linkNature)) {
            return false;
        }
        if (from == to) {
            // 'x ← x' says nothing, and adds no vertex (see Graph, gate SELFVERTEX)
            return SELF_VERTEX && engine.addVertex(from);
        }
        if (invalidEdge(from, linkNature, to)) return false;
        if (linkNature.isIdenticalTo() && t.isVirtualModification(from)) {
            boolean change = virtualModificationIdenticals.add(from, linkNature, to);
            touchVariable(from);
            touchVariable(to);
            virtualModificationIdenticals.groupsOfMember(from).forEach(g -> touchAll(g.members()));
            virtualModificationIdenticals.groupsOfMember(to).forEach(g -> touchAll(g.members()));
            return change;
        }
        if (MARKER_REASSIGN && !NOSV && !sharedVariables.inAlternatives()
            && linkNature.isAssignedFrom() && isMarker(to) && !t.virtual(from)
            && t.kind(from) != Kind.RETURN && sharedVariables.isKnown(from)
            && sharedVariables.isReassignment(from, statementIndex)) {
            // 'l = p; l = "x";': a constant (a marker) forms no group, but the target still leaves its old one
            clearRepExpansionCache();
            touchVariable(from);
            int oldRep = sharedVariables.translateForward(from);
            if (oldRep != from) touchVariable(oldRep);
            touchAll(sharedVariables.allShared(from));
            sharedVariables.remove(from);
        }
        // only collapse whole-object assignment aliases
        if (!NOSV && linkNature.isAssignedFrom() && !isMarker(to) && !t.virtual(from) && !t.virtual(to)) {
            clearRepExpansionCache();
            touchVariable(from);
            touchVariable(to);
            int oldRepFrom = sharedVariables.translateForward(from);
            if (oldRepFrom != from) touchVariable(oldRepFrom);
            int oldRepTo = sharedVariables.translateForward(to);
            if (oldRepTo != to) touchVariable(oldRepTo);
            touchAll(sharedVariables.allShared(from));
            touchAll(sharedVariables.allShared(to));
            boolean fromInGroups = sharedVariables.isKnown(from);
            if (decidedThisBatch.contains(from)) {
                // decided for the whole batch (beforeGroupForming)
                if (plainThisBatch.contains(from)) {
                    int tFromR = sharedVariables.translateForward(from);
                    int tToR = sharedVariables.translateForward(to);
                    if (tFromR == tToR) return engine.addVertex(tFromR);
                    return engine.addSymmetricEdge(tFromR, tToR, linkNature, statementIndex) > 0;
                }
            } else if (fromInGroups && t.kind(from) != Kind.RETURN
                       && sharedVariables.isReassignment(from, statementIndex)) {
                // genuine reassignment: drop its old group membership
                sharedVariables.remove(from);
            } else if (fromInGroups && sharedVariables.isSourceAtOtherStatement(from, statementIndex)
                       && t.kind(from) != Kind.PARAMETER
                       && !sharedVariables.groupHoldsReturnValue(from)) {
                // a source is assigned a new value: the group keeps the old one (#77)
                sharedVariables.evictSource(from);
            } else if (fromInGroups && sharedVariables.isSourceAtOtherStatement(from, statementIndex)) {
                // a pure source now assigned: a plain graph edge onto the rep
                int tFromR = sharedVariables.translateForward(from);
                int tToR = sharedVariables.translateForward(to);
                if (tFromR == tToR) return engine.addVertex(tFromR);
                return engine.addSymmetricEdge(tFromR, tToR, linkNature, statementIndex) > 0;
            }
            if (multiValued.contains(from)) {
                int tFromR = sharedVariables.translateForward(from);
                int tToR = sharedVariables.translateForward(to);
                if (tFromR == tToR) return engine.addVertex(tFromR);
                return engine.addSymmetricEdge(tFromR, tToR, linkNature, statementIndex) > 0;
            }
            if (sharedVariables.wouldHoldOwnElement(from, to)) {
                // ELEMSIB: an object and its own element in one group: a plain edge onto the reps, no group
                int tFromR = sharedVariables.translateForward(from);
                int tToR = sharedVariables.translateForward(to);
                if (tFromR == tToR) return engine.addVertex(tFromR);
                return engine.addSymmetricEdge(tFromR, tToR, linkNature, statementIndex) > 0;
            }
            IdSharedVariable sv = sharedVariables.isAssignedFrom(from, to, statementIndex);
            IdSharedVariable mergedAway = sharedVariables.consumeLastMergedAway();
            if (sv != null) {
                touchVariable(sv.rep());
                touchAll(sv.variables());
            }
            if (mergedAway != null) {
                touchVariable(mergedAway.rep());
                touchAll(mergedAway.variables());
            }
            rekeyFaces(statementIndex);
            if (mergedAway != null && sv != null) {
                // two existing groups were bridged: re-key the discarded rep's graph vertices onto the survivor
                Set<Integer> inGraph = toRekey(mergedAway.rep());
                if (!inGraph.isEmpty()) {
                    transformToSharedVariable(mergedAway.rep(), inGraph, sv.rep(), statementIndex);
                }
                // GROUPTYPEMIN: a variable joined and took the group under a representative of its own type; its
                // own vertices are re-keyed below, as for any joining variable
                if (!sharedVariables.consumeMemberStillToRekey()) return true;
            }
            Set<Integer> fromInGraph = toRekey(from);
            Set<Integer> toInGraph = toRekey(to);
            if (sv == null) {
                // both sides are already members of the same group: re-key residual vertices onto the rep
                IdSharedVariable group = sharedVariables.groupOf(from) != null
                        ? sharedVariables.groupOf(from) : sharedVariables.groupOf(to);
                if (group == null) return false;
                boolean change = false;
                // a side that IS the rep is no residue (see Graph)
                if (!fromInGraph.isEmpty() && from != group.rep()) {
                    transformToSharedVariable(from, fromInGraph, group.rep(), statementIndex);
                    change = true;
                }
                Set<Integer> toResidue = toRekey(to);
                if (!toResidue.isEmpty() && to != group.rep()) {
                    transformToSharedVariable(to, toResidue, group.rep(), statementIndex);
                    change = true;
                }
                return change;
            }
            if (!fromInGraph.isEmpty()) {
                transformToSharedVariable(from, fromInGraph, sv.rep(), statementIndex);
            }
            Set<Integer> toInGraphAfter = toRekey(to);
            if (!toInGraphAfter.isEmpty()) {
                transformToSharedVariable(to, toInGraphAfter, sv.rep(), statementIndex);
            }
            if (SLOT_NAMES) {
                linkNamesOfSlot(from, sv.rep(), statementIndex);
                linkNamesOfSlot(to, sv.rep(), statementIndex);
            }
            return true;
        }
        int tFrom = sharedVariables.translateForward(from);
        int tTo = sharedVariables.translateForward(to);
        if (tFrom == tTo) {
            // With loops (section 35) what the edge says beyond the assignment stays, on the vertex.
            return engine.addSelfEdge(tFrom, linkNature);
        }
        return engine.addSymmetricEdge(tFrom, tTo, linkNature, statementIndex) > 0;
    }

    /*
     CodeLaser/maddi-mod#285, opt-in SLOTNAMES: 'r.upper' joins a group while 'r' is in one already. What was said of
     'r.upper.§c' before is in the graph at the name of r's group, '$__sv_r.upper.§c'; from now on 'r.upper.§c' is
     '$__sv_cut.§c'. One slot, two vertices, and nothing went from one to the other: Guava's 'headSetImpl(toElement)' lost
     that toElement is in the range of the result. The other members of r's group still find the slot at the first name, so
     the vertices do not move: what they have flows to the new name (an identity would turn other links round). Settable for tests.
     */
    public static boolean SLOT_NAMES = Gate.isSet("SLOTNAMES");

    private void linkNamesOfSlot(int member, int rep, String statementIndex) {
        if (t.kind(member) != Kind.FIELD || t.parent(member) == VertexTable.NONE) return;
        int owner = sharedVariables.translateForward(t.parent(member));
        if (owner == t.parent(member) || owner == rep) return;
        int name = t.rehome(member, t.parent(member), owner);
        if (name == VertexTable.NONE || name == rep) return;
        for (int v : isKnownInGraph(name).stream().sorted(t::compare).toList()) {
            // the slot itself has its links through the group; what is left behind are the parts
            if (v == name || t.isVirtualModification(v)) continue;
            int atRep = t.rehome(v, name, rep);
            if (atRep == VertexTable.NONE || atRep == v) continue;
            touchVariable(v);
            touchVariable(atRep);
            engine.addSymmetricEdge(v, atRep, LinkNatureImpl.IS_ASSIGNED_TO, statementIndex);
        }
    }

    // see IdSharedVariables.consumeFacesToRekey
    private void rekeyFaces(String statementIndex) {
        for (int face : sharedVariables.consumeFacesToRekey()) {
            IdSharedVariable group = sharedVariables.groupOf(face);
            if (group == null || face == group.rep()) continue;
            Set<Integer> inGraph = toRekey(face);
            if (inGraph.isEmpty()) continue;
            touchVariable(face);
            touchVariable(group.rep());
            transformToSharedVariable(face, inGraph, group.rep(), statementIndex);
        }
    }

    private Set<Integer> isKnownInGraph(int variable) {
        // a copy, not the view: callers remove these vertices
        return Collections.unmodifiableSet(new LinkedHashSet<>(verticesPartOf(variable)));
    }

    /*
     What moves under the representative when 'variable' joins a group: the vertices spelled through it, in their
     scope chain and, CodeLaser/maddi-mod#262, in the index of an element on it. 'count = i' grouped 'i' with
     'this.count', translateForward then spelled 'array[i]' as 'array[$__sv_count]', but the graph kept the
     vertex 'array[i]': two names for one element, and the extraction of array[i] found none of its links.
     Gate NOINDEXREKEY: the scope chain only.
     */
    private static final boolean NO_INDEX_REKEY = Gate.isSet("NOINDEXREKEY");
    private static final boolean NO_INDEX_DIRT = Gate.isSet("NOINDEXDIRT");

    private Set<Integer> toRekey(int variable) {
        List<Integer> elements = NO_INDEX_REKEY ? List.of() : t.elementsIndexedThrough(variable);
        if (elements.isEmpty()) return isKnownInGraph(variable);
        Set<Integer> result = new LinkedHashSet<>(verticesPartOf(variable));
        for (int element : elements) result.addAll(verticesPartOf(element));
        return Collections.unmodifiableSet(result);
    }

    /*
     CodeLaser/maddi-mod#228: the engine's edges are a view, and the vertices are removed before their edges are added
     again under the representative. An edge between two of the removed vertices was gone from the view by then: the
     owner and its own face ('$__c0 ≻ $__c0.§es') came back as a representative without its face's spine, and
     'es.§es ⊇ $__sv.§es' reached nothing the representative is an element of ('byKey.put(k, new ArrayList<>(es))'
     with object creations tracked: the parameter independent of the map). A copy, taken before the removal.
     */

    private Iterable<Map.Entry<Integer, LinkNature>> edgesNow(int v) {
        Iterable<Map.Entry<Integer, LinkNature>> view = engine.edges(v);
        List<Map.Entry<Integer, LinkNature>> copy = new ArrayList<>();
        view.forEach(e -> copy.add(Map.entry(e.getKey(), e.getValue())));
        return copy;
    }

    private void transformToSharedVariable(int variable, Set<Integer> variablesInGraph, int sharedVariable,
                                           String statementIndex) {
        // sorted by name, not set order: the re-add order decides which derivations fire first
        var forwardLinksList = variablesInGraph.stream()
                .sorted(t::compare)
                .map(v -> new AbstractMap.SimpleEntry<>(v, edgesNow(v)))
                .toList();
        if (LinkNatureImpl.COMBO_LABELS) {
            // a rename of the vertices, see IncrementalFixpointEngine.renameVertices
            Map<Integer, Integer> rename = new LinkedHashMap<>();
            for (var entry : forwardLinksList) {
                rename.put(entry.getKey(), t.rehome(entry.getKey(), variable, sharedVariable));
            }
            engine.renameVertices(rename, statementIndex);
            engine.addVertex(sharedVariable);
            return;
        }
        if (engine.batching()) {
            Map<Integer, Integer> rename = new LinkedHashMap<>();
            for (var entry : forwardLinksList) {
                rename.put(entry.getKey(), t.rehome(entry.getKey(), variable, sharedVariable));
            }
            engine.renameInBatch(rename, statementIndex);
            engine.addVertex(sharedVariable);
            return;
        }
        engine.removeVertices(variablesInGraph);
        engine.addVertex(sharedVariable);
        for (Map.Entry<Integer, Iterable<Map.Entry<Integer, LinkNature>>> forwardLinks : forwardLinksList) {
            int newFrom = t.rehome(forwardLinks.getKey(), variable, sharedVariable);
            for (Map.Entry<Integer, LinkNature> link : forwardLinks.getValue()) {
                // translate BOTH endpoints (an edge between two members of the group)
                int newTo = t.rehome(link.getKey(), variable, sharedVariable);
                if (newFrom == newTo) continue;
                if (Gate.isSet("TRACEVAR") && (t.printed(newFrom).contains(Gate.get("TRACEVAR"))
                                               || t.printed(newTo).contains(Gate.get("TRACEVAR")))) {
                    System.out.println("CTRACE transform " + t.printed(variable) + "->" + t.printed(sharedVariable)
                                       + " re-add: " + t.printed(newFrom) + " " + link.getValue() + " "
                                       + t.printed(newTo) + "   [" + t.key(newFrom) + " | " + t.key(newTo) + "]");
                }
                engine.addSymmetricEdge(newFrom, newTo, link.getValue(), statementIndex);
            }
        }
        engine.recompute(Set.of(sharedVariable), statementIndex, _ -> true);
    }

    public int translateForward(int variable) {
        return sharedVariables.translateForward(variable);
    }

    // The inverse of translateForward for extraction: expand a graph vertex whose scope chain contains a
    // shared-variable rep back to its member forms (a rep as the whole vertex, or nested in a field scope such
    // as '$__sv_list1.§$s'). Mirrors WriteLinksAndModification.iterateOverShared. A vertex with no rep maps to
    // itself.
    public Stream<Integer> expandRepToMembers(int variable) {
        return hasRepInChainOrIndex(variable) ? cachedRepExpansion(variable).stream() : Stream.of(variable);
    }

    // the names under which a variable recognises a vertex as its own (#297); as above with gate NOOWNFIELDFACES
    private final Map<Integer, List<Integer>> ownNamesCache = new HashMap<>();
    private long ownNamesVersion = -1;

    Stream<Integer> expandRepToOwnNames(int variable) {
        if (!IdSharedVariables.FIELD_FACES_FROM) return expandRepToMembers(variable);
        if (!hasRepInChainOrIndex(variable)) return Stream.of(variable);
        long version = sharedVariables.membershipVersion();
        if (version != ownNamesVersion) {
            ownNamesCache.clear();
            ownNamesVersion = version;
        }
        List<Integer> cached = ownNamesCache.get(variable);
        if (cached != null) return cached.stream();
        // the nested expansions are not to be answered from, nor kept in, the other cache
        boolean before = sharedVariables.setFieldFaces(true);
        boolean outermost = !sharedVariables.isExpanding();
        if (outermost) sharedVariables.startOwnNames();
        List<Integer> computed;
        try {
            computed = computeRepExpansion(variable).toList();
        } catch (IdSharedVariables.TooManyOwnNames e) {
            if (!outermost) throw e;
            computed = null;
        } finally {
            sharedVariables.setFieldFaces(before);
        }
        if (computed == null) {
            computed = expandRepToMembers(variable).toList();
            String name = t.name(variable);
            org.slf4j.LoggerFactory.getLogger(IdGraph.class).info("OWNNAMES ceiling expanding {}: {} names without field faces",
                    name.substring(0, Math.min(200, name.length())), computed.size());
        }
        ownNamesCache.put(variable, computed);
        return computed.stream();
    }

    private boolean hasRepInChainOrIndex(int v) {
        for (int x = v; x != VertexTable.NONE; ) {
            Kind k = t.kind(x);
            if (k == Kind.SHARED) return true;
            if (k == Kind.ELEMENT && t.indexVertex(x) != VertexTable.NONE && hasRepInChainOrIndex(t.indexVertex(x))) {
                return true;
            }
            x = k == Kind.FIELD || k == Kind.ELEMENT ? t.parent(x) : VertexTable.NONE;
        }
        return false;
    }

    // as long as no group's members change (Graph.cachedRepExpansion); not while a rep's faces are being expanded,
    // when an expansion is cut short
    private List<Integer> cachedRepExpansion(int variable) {
        if (sharedVariables.isExpanding() || sharedVariables.fieldFacesForOwnNames()) return computeRepExpansion(variable).toList();
        long version = sharedVariables.membershipVersion();
        if (version != repExpansionVersion) {
            clearRepExpansionCache();
            repExpansionVersion = version;
        }
        List<Integer> cached = repExpansionCache.get(variable);
        if (cached != null) return cached;
        List<Integer> computed = computeRepExpansion(variable).toList();
        repExpansionCache.put(variable, computed);
        return computed;
    }

    /*
     A real field read through a group's representative was re-owned to the representative's declared type when
     its scope was translated onto it (VariableTranslationMap), and kept that owner when expanded onto a member:
     'this.delegate' was the field of the interface when the representative was a variable declared as the
     interface, and its declaration when the representative was 'this' -- the object followed the order in which
     the group formed (notes sections 38, 39; the theorem on groups asks that it does not). The member's type
     gives the owner, as a translation onto the member would. EXPANDOWNER=none: as before; =all: virtual fields
     too (fails TestCast).
     */
    private static final String EXPAND_OWNER = Gate.get("EXPANDOWNER");

    private int expandedField(int field, int scope) {
        if ("none".equals(EXPAND_OWNER)) return field;
        if (!"all".equals(EXPAND_OWNER) && t.fieldFlag(field, VertexTable.F_VIRTUAL)) return field;
        return t.reownedForType(field, t.type(scope));
    }

    private int expandedReference(int variable, int scope) {
        int ownContent = t.ownContent(t.fieldOf(variable), t.type(scope));
        if (ownContent != VertexTable.NONE) return t.field(scope, ownContent, t.type(scope));
        return t.field(scope, expandedField(t.fieldOf(variable), scope), t.type(variable));
    }

    private Stream<Integer> computeRepExpansion(int variable) {
        Kind k = t.kind(variable);
        if (k == Kind.SHARED) {
            return sharedVariables.expandFaces(variable, this::expandRepToMembers);
        }
        if (k == Kind.FIELD && t.parent(variable) != VertexTable.NONE) {
            int scope0 = t.parent(variable);
            return expandScope(scope0)
                    .map(scope -> scope == scope0 ? variable : expandedReference(variable, scope));
        }
        if (k == Kind.ELEMENT && t.parent(variable) != VertexTable.NONE) {
            return expandDependent(variable, v -> v == t.parent(variable) ? expandScope(v) : expandIndex(v));
        }
        return Stream.of(variable);
    }

    /*
     CodeLaser/maddi-mod#209, opt-in ACYCLICNAMES: the names of one object, to be used as the scope of a longer name. After
     'children[i] = child; child.parent = this' the names of 'this' include 'this.children[i].parent'; its fields need no
     names through that one, 'this.children[i].parent.children' is 'this.children'. Without this rule the names go round, and
     every store multiplies them, at both ends of every link. The link of 'children[i].parent' to 'this' stays.
     Settable for tests.
     */
    public static volatile boolean acyclicNames = Gate.isSet("ACYCLICNAMES");

    /*
     CodeLaser/maddi-mod#209, opt-out NOSHORTSCOPES: of the names that one object has through one variable, only the shortest are the
     scope of a longer name. With siblings and parents that point at each other 'child.parent', 'child.prev.parent' and
     'child.prev.next.parent' are one object; 'child.parent.first' says what 'child.prev.parent.first' says, as the link
     between the two parents stays. Names of another type are kept: they can have other content. SHORTSCOPES=respelled: only
     what IdSharedVariables.withoutRespelled does. Settable for tests.
     */
    public static volatile boolean shortScopes = !Gate.isSet("NOSHORTSCOPES");
    private static final boolean ONLY_RESPELLED = "respelled".equals(Gate.get("SHORTSCOPES"));

    private Stream<Integer> shortest(List<Integer> names) {
        Map<List<Integer>, Integer> lengths = new HashMap<>();
        for (int name : names) lengths.merge(List.of(t.primary(name), t.type(name)), length(name), Math::min);
        return names.stream().filter(name -> length(name) == lengths.get(List.of(t.primary(name), t.type(name))));
    }

    private int length(int name) {
        int count = 0;
        for (int x = name; x != VertexTable.NONE; x = t.parent(x)) {
            ++count;
            if (t.kind(x) == Kind.ELEMENT && t.indexVertex(x) != VertexTable.NONE) count += length(t.indexVertex(x));
        }
        return count;
    }

    private Stream<Integer> expandScope(int scope) {
        if (shortScopes && !ONLY_RESPELLED) {
            List<Integer> names = expandRepToMembers(scope).toList();
            return names.size() < 2 ? names.stream() : shortest(names);
        }
        if (!acyclicNames) return expandRepToMembers(scope);
        List<Integer> names = expandRepToMembers(scope).toList();
        if (names.size() < 2) return names.stream();
        Set<Integer> set = new HashSet<>(names);
        return names.stream().filter(name -> t.scopeVariables(name).stream().noneMatch(set::contains));
    }

    // an index is a number: of its names, those that read the fewest arrays say all there is to say. With 'row.count',
    // 'row.children[row.count].parent.count' adds nothing, and as an index of 'row.children' it doubles at every level
    private Stream<Integer> expandIndex(int index) {
        if (!acyclicNames) return expandRepToMembers(index);
        List<Integer> names = expandRepToMembers(index).toList();
        if (names.size() < 2) return names.stream();
        int fewest = names.stream().mapToInt(this::arraysRead).min().orElseThrow();
        return names.stream().filter(name -> arraysRead(name) == fewest);
    }

    // a representative that is still in the name counts as well: a member says it better
    private int arraysRead(int name) {
        int count = 0;
        for (int x = name; x != VertexTable.NONE; x = t.parent(x)) {
            Kind k = t.kind(x);
            if (k == Kind.SHARED) ++count;
            if (k == Kind.ELEMENT) {
                ++count;
                if (t.indexVertex(x) != VertexTable.NONE) count += arraysRead(t.indexVertex(x));
            }
        }
        return count;
    }

    /*
     A dependent variable with a rep in its array base ('$__sv_g[0]') or in its INDEX ('this.names[$__sv_i]'): rebuilt
     on every member of each. The index case was missing: an index grouped with another variable (a loop counter
     read from 'ld.variables[2]' in a jfocus loop body) kept the rep, which reached a field's stored links and was
     refused by the writer (hibernate-core: 19 fields, 'ComponentType.propertyNullability[$__sv_i]'). Shared with
     WriteLinksAndModification.iterateOverShared.
     */

    private static final long MAX_DEPENDENT_EXPANSION = 1024;

    // default since 12-20 (#275); opt-out NOELEMTYPEFROMARRAY
    private static final boolean ELEM_TYPE_FROM_ARRAY = !Gate.isSet("NOELEMTYPEFROMARRAY");

    // a dependent variable with a rep in its array base or in its index, rebuilt on every member of each
    public Stream<Integer> expandDependent(int dv, Function<Integer, Stream<Integer>> expandBase) {
        int index = t.indexVertex(dv);
        List<Integer> indices = null;
        if (index != VertexTable.NONE) {
            List<Integer> expandedIndex = expandBase.apply(index).toList();
            if (!expandedIndex.isEmpty() && !(expandedIndex.size() == 1 && expandedIndex.getFirst() == index)) {
                indices = expandedIndex;
            }
        }
        List<Integer> finalIndices = indices;
        int array0 = t.parent(dv);
        List<Integer> arrays = expandBase.apply(array0).toList();
        long size = (long) arrays.size() * (finalIndices == null ? 1 : finalIndices.size());
        if (size > MAX_DEPENDENT_EXPANSION) {
            return Stream.of(dv);
        }
        return arrays.stream().flatMap(arr -> {
            // #275 (opt-out NOELEMTYPEFROMARRAY): an element rebuilt on a member array takes what that array holds, as the
            // translation along an array does; with the element's own type ('Map.Entry' for '$__sv_e[0]' on an
            // Object[] 'array') the two derivations retyped 'array[0]' in turn, and its faces were spelled after
            // whichever came last
            int type = ELEM_TYPE_FROM_ARRAY ? t.elementTypeIn(arr, finalIndices == null ? dv : -1, t.type(dv)) : t.type(dv);
            if (finalIndices == null) {
                return Stream.of(arr == array0 ? dv : t.elementLike(arr, dv, type));
            }
            return finalIndices.stream().map(ix -> t.element(arr, ix, type));
        });
    }

    // rebuild 'variable' with every occurrence of 'from' in its scope chain replaced by 'to'
    // (e.g. rehome(a.list1.§$s, a, $__sv_return) = $__sv_return.list1.§$s).
    public int rehome(int variable, int from, int to) {
        return t.rehome(variable, from, to);
    }

    public String printEquivalence() {
        return virtualModificationIdenticals.print();
    }

    public String printShared() {
        return sharedVariables.print();
    }

    boolean simpleAddToGraph(int from, LinkNature linkNature, int to, String statementIndex) {
        return simpleAddToGraph(from, linkNature, to, statementIndex, false);
    }

    // a link of the statement's own evaluation (IdLinkGraph.compute): recorded as direct
    boolean addStatementLink(int from, LinkNature linkNature, int to, String statementIndex, boolean mediated) {
        if (engine.isValid(linkNature) && from != to) markDirect(from, linkNature, to);
        return simpleAddToGraph(from, linkNature, to, statementIndex, mediated);
    }

    boolean simpleAddToGraph(int from, LinkNature linkNature, int to, String statementIndex, boolean mediated) {
        if (isFaceOfConstant(from) || isFaceOfConstant(to)) return false;
        if (mediated) markMediated(from, to);
        boolean change = mergeEdgeBi(from, linkNature, to, statementIndex);
        change |= addField(from, t.primary(from), statementIndex);
        change |= addField(to, t.primary(to), statementIndex);
        return change;
    }

    int fieldScopeRoot(int v) {
        if (t.kind(v) == Kind.FIELD) {
            int p = t.parent(v);
            if (p != VertexTable.NONE && t.kind(p) == Kind.THIS) return v;
            if (p != VertexTable.NONE) return fieldScopeRoot(p);
        }
        return v;
    }

    /*
     CodeLaser/maddi-mod#174, the second shape. A real field of a primitive type gets no edge to the object it is a
     field of. The edge said the object holds what the field holds, and composed with the field's own links: two ints
     copied into two fields of one new object ('new Offset(line.position, start)') made 'line' and 'builder' share
     fields with it and, through it, with each other, and a modification of the builder reached 'this.lines'. An int
     is a value, copied: its links say where the value went, the objects that hold the copies share nothing through
     it. The field's own links stay ('line.position → offsets[0].position').
     */
    // experiment STRINGSPINEOFF (off; #189): a String field as a primitive one. It solves #189 at the source, and
    // loses links the suite asserts ('forIdx∩0:in.§es', an array of copies sharing the input's strings): not adopted
    private static final boolean STRING_SPINE_OFF = Gate.isSet("STRINGSPINEOFF");
    private static final boolean NO_SLICE_SPINE = Gate.isSet("NOSLICESPINE");

    // Graph.primitiveField: a real field of a primitive type (or a String, under STRINGSPINEOFF) has no spine (#174)
    private boolean primitiveField(int v) {
        if (t.kind(v) != Kind.FIELD || t.virtual(v)) return false;
        int type = t.type(v);
        if (type == VertexTable.NONE) return false;
        return t.typeFlag(type, VertexTable.T_PRIMITIVE)
               || STRING_SPINE_OFF && t.arrays(type) == 0 && t.typeFlag(type, VertexTable.T_STRING);
    }

    boolean addField(int from, int primary, String statementIndex) {
        if (primary == VertexTable.NONE) return false;
        if (primitiveField(from)) return false;
        // Graph.addField: a slice of a face directly on its owner gives that face its spine (gate NOSLICESPINE)
        if (!NO_SLICE_SPINE && t.isSlice(from)) {
            int face = t.parent(from);
            if (face != VertexTable.NONE && t.kind(face) == Kind.FIELD
                && t.fieldFlag(t.fieldOf(face), VertexTable.F_VIRTUAL) && primary == t.parent(face)) {
                return addField(face, primary, statementIndex);
            }
        }
        if (from != primary && t.kind(primary) != Kind.THIS
            && t.kind(from) == Kind.FIELD && primary == fieldScopeRoot(from)) {
            // intermediate spine
            int parent = t.parent(from);
            if (parent != VertexTable.NONE && t.kind(parent) == Kind.FIELD
                && t.virtual(from) && t.fieldFlag(t.fieldOf(parent), VertexTable.F_VIRTUAL)) {
                boolean change = addField(parent, primary, statementIndex);
                change |= mergeEdgeBi(parent, CONTAINS_AS_FIELD, from, statementIndex);
                return change;
            }
            return mergeEdgeBi(primary, CONTAINS_AS_FIELD, from, statementIndex);
        }
        return false;
    }

    public String print() {
        return engine.print();
    }

    public String printClosure() {
        return engine.printClosure();
    }

    /**
     * Re-derive the closure around {@code affected}; a derived fact may be removed only when its label is one of
     * {@code removable} (by identity: the labels are singletons).
     */
    public void recompute(Set<Integer> affected, String statementIndex, List<LinkNature> removable) {
        engine.recompute(affected, statementIndex, fact -> isOneOf(fact.label(), removable));
    }

    private static boolean isOneOf(LinkNature label, List<LinkNature> labels) {
        for (LinkNature l : labels) {
            if (l == label) return true;
        }
        return false;
    }

    /*
     An element at an index that goes out of scope ('for (int i = 0; ..; i++) a[i] = new Entry(in.get(i)); return a;')
     is dropped with its index, and so are its links: the returned array exported nothing about 'in'. Before the
     removal, each link of such an element to a variable that stays is lifted to the array through 'a[i] ∈ a', as the
     summary does for an element at a local index (LinkComputerImpl.liftLocallyIndexed). CodeLaser/maddi-mod#79.
     */

    public void liftElementsLeavingScope(Set<Integer> toRemove, String statementIndex) {
        if (toRemove.isEmpty()) return;
        List<IdLink> lifted = new ArrayList<>();
        Set<Integer> vertices = variables();
        for (int removed : toRemove) {
            int array = t.kind(removed) == Kind.ELEMENT ? t.parent(removed) : VertexTable.NONE;
            int index = t.kind(removed) == Kind.ELEMENT ? t.indexVertex(removed) : VertexTable.NONE;
            if (array == VertexTable.NONE || index == VertexTable.NONE
                || !toRemove.contains(index) || toRemove.contains(array) || !vertices.contains(removed)) {
                continue;
            }
            if (lifted.isEmpty()) engine.refreshImplicit();
            Set<Integer> same = new HashSet<>();
            same.add(removed);
            closureStream(removed).filter(e -> e.getValue().isIdenticalToOrAssignedFromTo())
                    .forEach(e -> same.add(e.getKey()));
            for (int vertex : vertices) {
                LinkNature fieldUp = null;
                int cur = vertex;
                while (!same.contains(cur) && t.kind(cur) == Kind.FIELD && t.parent(cur) != VertexTable.NONE) {
                    fieldUp = fieldUp == null ? LinkNatureImpl.IS_FIELD_OF.reverse()
                            : LinkNatureImpl.IS_FIELD_OF.reverse().combine(fieldUp);
                    cur = t.parent(cur);
                }
                if (!same.contains(cur)) continue;
                LinkNature up = fieldUp == null ? LinkNatureImpl.IS_ELEMENT_OF.reverse()
                        : LinkNatureImpl.IS_ELEMENT_OF.reverse().combine(fieldUp);
                if (!engine.isValid(up)) continue;
                closureStream(vertex).forEach(e -> {
                    int to = e.getKey();
                    if (same.contains(to) || to == array || t.isPartOf(array, to)
                        || t.isVirtualModification(to)
                        || expandRepToMembers(to).allMatch(m -> leavesScope(m, toRemove))) {
                        return;
                    }
                    LinkNature nature = up.combine(e.getValue());
                    if (engine.isValid(nature)) lifted.add(new IdLink(array, nature, to, false, true));
                });
            }
        }
        lifted.removeIf(l -> invalidEdge(l.from(), l.linkNature(), l.to()));
        lifted.removeIf(l -> lifted.stream().anyMatch(f -> f.from() == l.from() && f.to() != l.to()
                                                          && t.isPartOf(l.to(), f.to())));
        lifted.forEach(l -> simpleAddToGraph(l.from(), l.linkNature(), l.to(), statementIndex, false));
    }

    // the variable, or a scope or index on its chain, is being removed
    private boolean leavesScope(int v, Set<Integer> toRemove) {
        for (int cur = v; cur != VertexTable.NONE; ) {
            if (toRemove.contains(cur)) return true;
            Kind k = t.kind(cur);
            if (k == Kind.FIELD) cur = t.parent(cur);
            else if (k == Kind.ELEMENT) {
                int ix = t.indexVertex(cur);
                if (ix != VertexTable.NONE && toRemove.contains(ix)) return true;
                cur = t.parent(cur);
            } else cur = VertexTable.NONE;
        }
        return false;
    }

    /*
     The temporary of an inline conditional or a switch expression ('$__ic') is statement-local: no summary carries
     it (LinkComputerImpl). Left in the graph and in the groups,
     they piled up over the statements of a method, and a join turned each one's group membership back into an edge:
     nested inline conditionals in a loop took time cubic in their depth (CodeLaser/maddi-mod#268). At the end of
     its statement, each temporary that was not there when the statement began leaves its group and the graph; the
     removal keeps what the survivors held through it. Gate NOTEMPDROP.
     */
    public Set<Integer> temporaries() {
        Set<Integer> result = new HashSet<>();
        for (int v : variables()) if (isTemporary(v)) result.add(v);
        for (int m : sharedVariables.members()) if (isTemporary(m)) result.add(m);
        return result;
    }

    private boolean isTemporary(int v) {
        int primary = t.primary(v);
        return primary != VertexTable.NONE && t.flag(primary, VertexTable.INLINE_CONDITION);
    }

    public void dropTemporaries(Set<Integer> before) {
        Set<Integer> drop = temporaries();
        drop.removeAll(before);
        if (drop.isEmpty()) return;
        clearRepExpansionCache();
        for (int v : drop) {
            if (!sharedVariables.isKnown(v)) continue;
            touchVariable(v);
            int rep = sharedVariables.translateForward(v);
            if (rep != v) touchVariable(rep);
            touchAll(sharedVariables.allShared(v));
            sharedVariables.remove(v);
        }
        drop.retainAll(variables());
        if (!drop.isEmpty()) remove(drop);
    }

    /*
     #253 BLOCKENDGROUPS: the locals of a block leave the shared-variable groups at the block's end, as they leave the
     graph. The groups kept them, so a return value's group held the records of every branch's local of one name
     ('if (b) { Selector s = ...; return s; } Selector s = ...; return s;'), and a later same-named local met them.
     */
    public static final boolean BLOCK_END_GROUPS = !Gate.isSet("NOBLOCKENDGROUPS");

    // #123 LOCALLEFTOVER: what the graph and the groups still hold of the root 'root' (itself, its fields, elements)
    public List<String> leftoversOf(int root) {
        List<String> result = new ArrayList<>();
        for (int v : variables()) if (t.primary(v) == root) result.add(t.printed(v));
        for (int m : sharedVariables.members()) if (t.primary(m) == root) result.add("group:" + t.printed(m));
        for (int m : virtualModificationIdenticals.members()) if (t.primary(m) == root) result.add("§m-group:" + t.printed(m));
        return result;
    }

    // BLOCKENDTOTALS (with BLOCKENDGROUPS): time in leaveScope and in its pinning, calls, pinned edges, removed vertices
    public static final java.util.concurrent.atomic.AtomicLong LEAVE_NANOS = new java.util.concurrent.atomic.AtomicLong(),
            PIN_NANOS = new java.util.concurrent.atomic.AtomicLong(), LEAVE_CALLS = new java.util.concurrent.atomic.AtomicLong(),
            PINNED = new java.util.concurrent.atomic.AtomicLong(), REMOVED = new java.util.concurrent.atomic.AtomicLong();

    static {
        if (BLOCK_END_GROUPS) {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("BLOCKENDTOTALS calls="
                    + LEAVE_CALLS.get() + " leaveMs=" + LEAVE_NANOS.get() / 1_000_000 + " pinMs="
                    + PIN_NANOS.get() / 1_000_000 + " pinned=" + PINNED.get() + " removed=" + REMOVED.get())));
        }
    }

    public void leaveScope(Set<Integer> toRemoveIn, String statementIndex) {
        long start = BLOCK_END_GROUPS ? System.nanoTime() : 0;
        try {
            leaveScope0(toRemoveIn, statementIndex);
        } finally {
            if (BLOCK_END_GROUPS) {
                LEAVE_NANOS.addAndGet(System.nanoTime() - start);
                LEAVE_CALLS.incrementAndGet();
            }
        }
    }

    private void leaveScope0(Set<Integer> toRemoveIn, String statementIndex) {
        Set<Integer> toRemove = toRemoveIn;
        if (BLOCK_END_GROUPS && !toRemove.isEmpty()) {
            // and what is built on them: their fields, elements and contents ('findMethod.§$')
            toRemove = new HashSet<>(toRemoveIn);
            Set<Integer> derived = new HashSet<>();
            if (!Gate.isSet("NODERIVEDREMOVE")) {
                for (int v : variables()) {
                    if (!toRemoveIn.contains(v) && toRemoveIn.contains(t.primary(v))) derived.add(v);
                }
            }
            toRemove.addAll(derived);
            if (!Gate.isSet("NOPINTHROUGH")) pinThrough(derived, toRemove, statementIndex);
            // and the '§m' groups ('it.§m ≡ a.§m' of a loop's iterator)
            Set<Integer> inModGroups = new HashSet<>();
            for (int m : virtualModificationIdenticals.members()) {
                if (toRemoveIn.contains(t.primary(m))) inModGroups.add(m);
            }
            if (!inModGroups.isEmpty()) virtualModificationIdenticals.remove(inModGroups);
            boolean any = false;
            for (int m : List.copyOf(sharedVariables.members())) {
                if (!toRemove.contains(t.primary(m)) || !sharedVariables.isKnown(m)) continue;
                if (!any) {
                    clearRepExpansionCache();
                    any = true;
                }
                touchVariable(m);
                int rep = sharedVariables.translateForward(m);
                if (rep != m) touchVariable(rep);
                touchAll(sharedVariables.allShared(m));
                sharedVariables.remove(m);
            }
        }
        if (BLOCK_END_GROUPS) REMOVED.addAndGet(toRemove.size());
        remove(toRemove);
    }

    /*
     Before 'leaving' goes: a closure fact between two vertices that stay, both linked to one of 'leaving', is written
     down as an edge ('combine(target, cs...)': 'target.§es ∩ cs.§ess' was derived through the loop variable's
     'c.§es'). Nothing new is inferred: what the closure knew is written down. Only pairs that both reach 'leaving'
     can have a fact derived through it; pinning every fact of every touching vertex made Guava run out of memory.
     */
    // PINSTORED: pin the stored closure facts too (the engine's removal keeps a composite whose witness leaves)
    private static final boolean PIN_STORED = Gate.isSet("PINSTORED");

    private void pinThrough(Set<Integer> leaving, Set<Integer> toRemove, String statementIndex) {
        if (leaving.isEmpty()) return;
        long start = System.nanoTime();
        try {
            pinThrough0(leaving, toRemove, statementIndex);
        } finally {
            PIN_NANOS.addAndGet(System.nanoTime() - start);
        }
    }

    private void pinThrough0(Set<Integer> leaving, Set<Integer> toRemove, String statementIndex) {
        engine.refreshImplicit();
        Set<Integer> touching = new TreeSet<>();
        for (int x : leaving) {
            closureStream(x).forEach(e -> {
                if (!toRemove.contains(e.getKey())) touching.add(e.getKey());
            });
        }
        List<IdLink> pinned = new ArrayList<>();
        // the stored closure only: the implicit '∩' facts (#92) follow from the overlap classes of the stored facts,
        // which the pinned edges keep; writing them down one by one was 3,000 edges for one Guava loop
        for (int a : PIN_STORED ? touching : Set.<Integer>of()) {
            engine.successorStream(a).forEach(e -> {
                int b = e.getKey();
                if (b != a && touching.contains(b) && engine.isValid(e.getValue())) {
                    pinned.add(new IdLink(a, e.getValue(), b, false, true));
                }
            });
        }
        // the implicit '∩' facts (#92) are many (3,000 pairs for one Guava loop): only those between two vertices
        // that each hold a stored fact with a leaving one can have been derived through it
        Set<Integer> storedTouching = new HashSet<>();
        for (int x : leaving) {
            engine.successorStream(x).forEach(e -> {
                if (!toRemove.contains(e.getKey())) storedTouching.add(e.getKey());
            });
        }
        for (int a : storedTouching) {
            engine.implicitSuccessors(a).forEach((b, nature) -> {
                if (b != a && storedTouching.contains(b) && engine.isValid(nature)) {
                    pinned.add(new IdLink(a, nature, b, false, true));
                }
            });
        }
        if (System.getenv("PINDEBUG") != null) {
            System.out.println("PINDEBUG leaving " + leaving.stream().map(t::printed).toList() + " touching " + touching.stream().map(t::printed).toList());
            pinned.forEach(l -> System.out.println("PINDEBUG pin " + t.printed(l.from()) + " " + l.linkNature() + " " + t.printed(l.to()) + " invalid=" + invalidEdge(l.from(), l.linkNature(), l.to())));
        }
        pinned.removeIf(l -> invalidEdge(l.from(), l.linkNature(), l.to()));
        if (pinned.size() > 100) {
            System.out.println("PINTHROUGH pinned=" + pinned.size() + " touching=" + touching.size() + " @" + statementIndex
                               + " graph=" + variables().size() + " leaving=" + leaving.stream().limit(3).map(t::printed).toList()
                               + " natures=" + pinned.stream().collect(java.util.stream.Collectors.groupingBy(
                    l -> l.linkNature().toString(), java.util.stream.Collectors.counting())));
        }
        PINNED.addAndGet(pinned.size());
        pinned.forEach(l -> simpleAddToGraph(l.from(), l.linkNature(), l.to(), statementIndex, false));
    }

    public void remove(Set<Integer> toRemove) {
        engine.removeVertices(toRemove);
        mediatedPairs.removeIf(pair -> {
            boolean remove = pair.anyIn(toRemove);
            if (remove) touchAll(List.of(pair.low, pair.high));
            return remove;
        });
        forgetDirect(toRemove);
    }

    /**
     * @param flipOwner the variable whose modification invalidates the fact: only raw facts it owns are rewritten
     *                  (see {@link #ownsFact}); {@link VertexTable#NONE}: every raw fact
     */
    public Set<Integer> replaceReturnAffected(int from, int to, LinkNature currentLinkNature, LinkNature newLinkNature,
                                              String skipStatementIndex, int flipOwner) {
        Predicate<Fact<Integer, LinkNature>> acceptRaw = flipOwner == VertexTable.NONE ? _ -> true
                : fact -> ownsFact(flipOwner, fact);
        return engine.replaceReturnAffected(from, to, currentLinkNature, newLinkNature, skipStatementIndex,
                acceptRaw);
    }

    // the raw fact touches the flip owner: one endpoint's primary is the owner itself, or a shared-variable
    // rep whose members include a face of the owner
    private boolean ownsFact(int owner, Fact<Integer, LinkNature> fact) {
        return touches(owner, fact.source()) || touches(owner, fact.target());
    }

    private boolean touches(int owner, int v) {
        int p = t.primary(v);
        return owner == p || expandRepToMembers(p).anyMatch(m -> t.primary(m) == owner);
    }

    public int size() {
        return variables().size();
    }

    public int sizeOfClosure() {
        return engine.sizeOfClosure();
    }

    public int sizeOfWitnesses() {
        return engine.sizeOfWitnesses();
    }

    public Set<Integer> variables() {
        return engine.vertices();
    }

    // #92: compute the implicit '∩' of the closure as it is now (see IncrementalFixpointEngine)
    public void refreshImplicit() {
        engine.refreshImplicit();
    }

    // the closure row plus the implicit '∩' facts (#92), which the engine computes instead of storing
    public Stream<Map.Entry<Integer, LinkNature>> closureStream(int variable) {
        Map<Integer, LinkNature> implicit = engine.implicitSuccessors(variable);
        if (implicit.isEmpty()) return engine.successorStream(variable);
        return Stream.concat(engine.successorStream(variable), implicit.entrySet().stream());
    }

    // the stored facts only: IdExpandSlice, the one reader, looks at '∈', '~' and assignments, never at '∩'
    public Iterable<Map.Entry<Integer, LinkNature>> closure(int variable) {
        return engine.successors(variable);
    }

    // ---- for the shadow's comparison

    public IdSharedVariables sharedVariables() {
        return sharedVariables;
    }

    public IdVirtualModificationIdenticals virtualModificationIdenticals() {
        return virtualModificationIdenticals;
    }

    public Map<Integer, Set<Integer>> patternBindings() {
        return patternBindings;
    }

    public Set<Integer> freshObjectReturns() {
        return freshObjectReturns;
    }

    public Map<DirectKey, LinkNature> directEdges() {
        return directEdges;
    }
}
