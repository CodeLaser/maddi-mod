package io.codelaser.maddi.modification.link.impl.linkgraph;

import static io.codelaser.maddi.modification.link.impl.LinkNatureImpl.CONTAINS_AS_FIELD;

import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import io.codelaser.maddi.modification.link.vf.CanonicalVirtuals;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.variable.DependentVariable;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.This;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.LinkNatureImpl;
import io.codelaser.maddi.modification.link.impl.graph.DegradedAnalysisException;
import io.codelaser.maddi.modification.link.impl.graph.Fact;
import io.codelaser.maddi.modification.link.impl.graph.IncrementalFixpointEngine;
import io.codelaser.maddi.modification.link.impl.graph.LabeledGraph;
import io.codelaser.maddi.modification.link.impl.localvar.IntermediateVariable;
import io.codelaser.maddi.modification.link.impl.localvar.MarkerVariable;
import io.codelaser.maddi.modification.link.impl.localvar.SharedVariable;
import io.codelaser.maddi.modification.link.impl.translate.VariableTranslationMap;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.variable.Link;
import io.codelaser.maddi.modification.prepwork.variable.LinkNature;
import io.codelaser.maddi.modification.prepwork.variable.ObjectCreationVariable;
import io.codelaser.maddi.modification.prepwork.variable.ReturnVariable;
import io.codelaser.maddi.modification.prepwork.variable.impl.LinksImpl;

public class Graph {
    private final Runtime runtime;
    private IncrementalFixpointEngine<Variable, LinkNature> engine;
    private VirtualModificationIdenticals virtualModificationIdenticals = new VirtualModificationIdenticals();
    private final SharedVariables sharedVariables;
    // GraphTap: an optional observer of the calls from outside, set by LinkGraph when GraphTap.Install has a factory
    GraphTap tap;
    // VERTEXDEBUG=<printed name>: who adds that vertex (diagnostic)
    private static final String VERTEX_DEBUG = System.getenv("VERTEXDEBUG");
    private final LabeledGraph.VertexListener<Variable> vertexListener = new LabeledGraph.VertexListener<>() {
        @Override
        public void vertexAdded(Variable v) {
            if (VERTEX_DEBUG != null && v.toString().equals(VERTEX_DEBUG)) {
                StackTraceElement[] st = new Throwable().getStackTrace();
                StringBuilder sb = new StringBuilder("VERTEXDEBUG added " + v + ":");
                for (int i = 1; i < Math.min(st.length, 16); i++) sb.append(' ').append(st[i].getFileName().replace(".java", "")).append(':').append(st[i].getLineNumber());
                System.out.println(sb);
            }
            indexVertex(v);
        }

        @Override
        public void vertexRemoved(Variable v) {
            unindexVertex(v);
        }
    };

    public Graph(Runtime runtime, IncrementalFixpointEngine<Variable, LinkNature> engine) {
        this.engine = engine;
        this.sharedVariables = new SharedVariables(runtime);
        this.runtime = runtime;
        // the engine's graph is still empty here, so the index sees every vertex from the start
        engine.setVertexListener(vertexListener);
    }

    /** For {@link IdBackedGraph}, which keeps everything elsewhere. */
    Graph(Runtime runtime) {
        this.sharedVariables = new SharedVariables(runtime);
        this.runtime = runtime;
    }

    /*
     Everything the graph knows at one point of the method, detached from this object. A statement with
     alternative sub-blocks (if/else, switch cases, a loop body that may not run) links each alternative from its
     own copy of the state before the statement, so that one alternative's strong update (an assignment erases
     what was known about its target) cannot destroy what a sibling alternative established. The Graph object
     itself stays: FollowGraph, MakeGraph and LinkGraph hold it, so a state is installed in place (restore).
     Caches and dirt tracking are not part of a state; restore drops the former and declares the latter global.
     */
    public interface State {
        State copy();
    }

    private static EngineState own(State state) {
        return (EngineState) state;
    }

    record EngineState(IncrementalFixpointEngine<Variable, LinkNature> engine,
                        VirtualModificationIdenticals virtualModificationIdenticals,
                        SharedVariables.State sharedVariables,
                        Map<Variable, Set<Variable>> verticesByScopePart,
                        Set<Variable> verticesWithRepInScope,
                        Set<Variable> verticesWithReturnPrimary,
                        Set<Variable> freshObjectReturns,
                        Map<Variable, Set<Variable>> patternBindings,
                        Set<Set<Variable>> mediatedPairs,
                        Map<List<Object>, LinkNature> directEdges) implements State {
        @Override
        public State copy() {
            State copy = copyWith(sharedVariables.copy());
            GraphTap.Factory factory = GraphTap.Install.factory();
            if (factory != null) factory.stateCopied(this, copy);
            return copy;
        }

        // a copy of everything but the groups, which the caller has copied already
        private State copyWith(SharedVariables.State sharedVariablesCopy) {
            Map<Variable, Set<Variable>> byScopePart = new HashMap<>();
            verticesByScopePart.forEach((k, v) -> byScopePart.put(k, new LinkedHashSet<>(v)));
            Map<Variable, Set<Variable>> bindings = new HashMap<>();
            patternBindings.forEach((k, v) -> bindings.put(k, new HashSet<>(v)));
            return new EngineState(engine.copy(), virtualModificationIdenticals.copy(), sharedVariablesCopy, byScopePart, new LinkedHashSet<>(verticesWithRepInScope),
                    new LinkedHashSet<>(verticesWithReturnPrimary), new HashSet<>(freshObjectReturns), bindings,
                    new HashSet<>(mediatedPairs), new HashMap<>(directEdges));
        }
    }

    /** An independent copy of the current state. */
    public State snapshot() {
        State result = new EngineState(engine, virtualModificationIdenticals, null, verticesByScopePart, verticesWithRepInScope,
                verticesWithReturnPrimary, freshObjectReturns, patternBindings, mediatedPairs, directEdges)
                .copyWith(sharedVariables.snapshot());
        if (tap != null) tap.snapshot(result);
        return result;
    }

    /**
     * The current state itself, not a copy, for a join: this graph must not be used again before the next
     * restore or join.
     */
    public State detach() {
        State result = detachState();
        if (tap != null) tap.detach(result);
        return result;
    }

    private State detachState() {
        return new EngineState(engine, virtualModificationIdenticals, sharedVariables.detach(), verticesByScopePart,
                verticesWithRepInScope, verticesWithReturnPrimary, freshObjectReturns, patternBindings,
                mediatedPairs, directEdges);
    }

    /** Install a state; it is owned by this graph from now on (pass a copy to keep using it). */
    public void restore(State state) {
        if (tap != null) tap.restore(state);
        restoreState(state);
    }

    private void restoreState(State anyState) {
        EngineState state = own(anyState);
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
     keep only the memberships all alternatives agree on (SharedVariables.joinAll), and an evicted member is
     linked to each alternative's rep by a plain edge. The alternatives are owned by this graph from now on.
     */
    public void join(List<State> alternatives, String statementIndex) {
        if (tap != null) tap.join(alternatives, statementIndex);
        SharedVariables.JoinPlan plan = sharedVariables.planJoin(alternatives.stream()
                .map(s -> own(s).sharedVariables()).toList());
        List<State> linked = new ArrayList<>(alternatives.size());
        for (int i = 0; i < alternatives.size(); i++) {
            List<SharedVariables.JoinEdge> edges = plan.edgesPerAlternative().get(i);
            // JOINRENAME (experiment): a member the join keeps in its group (a pure source, grouped in another
            // alternative) is a vertex of its own in an alternative that never grouped it; after the join its
            // name stands for the group's vertex, and that vertex of its own is one the name no longer reaches
            Map<Variable, SharedVariable> strays = new LinkedHashMap<>();
            if (JOIN_RENAME) {
                Map<Variable, SharedVariable> here = own(alternatives.get(i)).sharedVariables().memberToGroup();
                plan.joined().memberToGroup().forEach((member, rep) -> {
                    if (!here.containsKey(member)) strays.put(member, rep);
                });
            }
            if (edges.isEmpty() && strays.isEmpty()) {
                linked.add(alternatives.get(i));
            } else {
                restoreState(alternatives.get(i));
                strays.forEach((member, rep) -> {
                    Set<Variable> inGraph = isKnownInGraph(member);
                    if (!inGraph.isEmpty()) transformToSharedVariable(member, inGraph, rep, statementIndex);
                });
                for (SharedVariables.JoinEdge edge : edges) {
                    engine.addSymmetricEdge(edge.from(), edge.to(), LinkNatureImpl.IS_ASSIGNED_FROM, statementIndex);
                    mirrorFaces(edge.from(), edge.to(), statementIndex);
                }
                linked.add(detachState());
            }
        }
        restoreState(linked.getFirst());
        for (State otherState : linked.subList(1, linked.size())) {
            EngineState other = own(otherState);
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
        // SLOTCONGRUENCE=canon: the join took members away and united the alternatives' vertices; the slots of
        // what is left are closed again
        if (SharedVariables.slotCanon() && sharedVariables.anyGroup() != null) {
            mergeSplitSlots(sharedVariables.anyGroup(), statementIndex);
        }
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
    private void mirrorFaces(Variable from, Variable to, String statementIndex) {
        if (from instanceof SharedVariable) mirrorFacesOf(to, from, statementIndex);
        else if (to instanceof SharedVariable) mirrorFacesOf(from, to, statementIndex);
    }

    // for each face 'owner.f' (a vertex, or a group member), add 'other.f ← vertex of owner.f'
    private void mirrorFacesOf(Variable owner, Variable other, String statementIndex) {
        Set<Variable> faces = new LinkedHashSet<>();
        Set<Variable> vertices = verticesByScopePart.get(owner);
        if (vertices != null) faces.addAll(vertices);
        faces.addAll(sharedVariables.membersRootedAt(owner));
        if (faces.isEmpty()) return;
        VariableTranslationMap vtm = new VariableTranslationMap(runtime).put(owner, other);
        for (Variable face : List.copyOf(faces)) {
            if (face.equals(owner)) continue;
            Variable mirrored = vtm.translateVariableRecursively(face);
            if (mirrored == null || mirrored.equals(face)) continue;
            Variable vertex = sharedVariables.translateForward(face);
            if (vertex == null || vertex.equals(mirrored)) continue;
            engine.addSymmetricEdge(mirrored, vertex, LinkNatureImpl.IS_ASSIGNED_FROM, statementIndex);
        }
    }

    public Set<SharedVariable> detachedReps(Variable variable) {
        return sharedVariables.detachedReps(variable);
    }

    /*
     Gate OVERLAPONDEMAND (FollowGraph, WriteLinksAndModification): which '∩' links between two real variables the extraction writes. The engine keeps the
     overlap as classes (IncrementalFixpointEngine.refreshImplicit); written out, a class of n variables is n links
     for each member at every statement, most of what a long method writes (56% of the facts of a 770-line
     closed-core method). Within a statement the one reader of such a link is the modification cascade, which asks
     about the variables modified in that statement: the predicate says which variables those are. Null: all of
     them, as for the last statement, whose links are the method's summary. A link with a hidden-content end is
     always written.
     */
    private java.util.function.Predicate<Variable> overlapWanted;

    public void setOverlapWanted(java.util.function.Predicate<Variable> overlapWanted) {
        this.overlapWanted = overlapWanted;
    }

    java.util.function.Predicate<Variable> overlapWanted() {
        return overlapWanted;
    }

    // see SharedVariables.detachedAliases
    public Set<Variable> detachedAliases(Variable variable) {
        return sharedVariables.detachedAliases(variable);
    }

    // the variables a statement assigns: see SharedVariables.dropDetached
    public void dropDetached(Set<Variable> assigned) {
        assigned.forEach(sharedVariables::dropDetached);
    }

    /*
     The variables a statement assigns that are a source of their group leave it BEFORE any of the statement's links
     go in (CodeLaser/maddi-mod#77, see mergeEdgeBi). Done at the assignment link alone, the store
     'hashTable[b] = newEntry' first added 'hashTable[b] ∈ hashTable' onto the OLD group (bucketHead's), and the new
     entry never became an element: 'entries ~ table' was lost.
     */
    public void evictReassignedSources(Set<Variable> assigned, String statementIndex) {
        if (NO_SRC_EVICT) return;
        for (Variable v : assigned) {
            if (sharedVariables.isKnown(v) && sharedVariables.isSourceAtOtherStatement(v, statementIndex)
                && !sharedVariables.isReassignment(v, statementIndex)
                && !(v instanceof ParameterInfo)
                && !sharedVariables.groupHoldsReturnValue(v)) {
                clearRepExpansionCache();
                touchVariable(v);
                Variable rep = sharedVariables.translateForward(v);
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
     statement is evicted, its records stay; any other face leaves its group. Gate NOFACEDROP.
     */
    private static final boolean NO_FACE_DROP = Gate.isSet("NOFACEDROP");

    public void dropReassignedFaces(Set<Variable> assigned, String statementIndex) {
        if (NO_FACE_DROP) return;
        for (Variable v : assigned) {
            for (Variable face : List.copyOf(sharedVariables.membersRootedAt(v))) {
                if (face.equals(v)) continue;
                clearRepExpansionCache();
                touchVariable(face);
                Variable rep = sharedVariables.translateForward(face);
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
        if (tap != null) tap.enterAlternatives();
        sharedVariables.enterAlternatives();
    }

    public void leaveAlternatives() {
        if (tap != null) tap.leaveAlternatives();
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
    private Map<Variable, Set<Variable>> verticesByScopePart = new HashMap<>();
    private Set<Variable> verticesWithRepInScope = new LinkedHashSet<>();
    private Set<Variable> verticesWithReturnPrimary = new LinkedHashSet<>();

    private void indexVertex(Variable v) {
        boolean[] rep = {false};
        Util.variableAndScopes(v).forEach(part -> {
            verticesByScopePart.computeIfAbsent(part, _ -> new LinkedHashSet<>()).add(v);
            if (part instanceof SharedVariable) rep[0] = true;
        });
        if (rep[0]) verticesWithRepInScope.add(v);
        if (Util.primary(v) instanceof ReturnVariable) verticesWithReturnPrimary.add(v);
    }

    private void unindexVertex(Variable v) {
        Util.variableAndScopes(v).forEach(part -> {
            Set<Variable> set = verticesByScopePart.get(part);
            if (set != null) {
                set.remove(v);
                if (set.isEmpty()) verticesByScopePart.remove(part);
            }
        });
        verticesWithRepInScope.remove(v);
        verticesWithReturnPrimary.remove(v);
    }

    // vertices v with base ∈ variableAndScopes(v), equivalently Util.isPartOf(base, v). Unmodifiable VIEW:
    // do not hold across graph mutations (isKnownInGraph copies for exactly that reason)
    public Set<Variable> verticesPartOf(Variable base) {
        Set<Variable> set = verticesByScopePart.get(base);
        Set<Variable> result = set == null ? Set.of() : Collections.unmodifiableSet(set);
        assert indexMatchesScan(base, result);
        return result;
    }

    public Set<Variable> verticesWithRepInScope() {
        return Collections.unmodifiableSet(verticesWithRepInScope);
    }

    public Set<Variable> verticesWithReturnPrimary() {
        return Collections.unmodifiableSet(verticesWithReturnPrimary);
    }

    /*
    Extraction-reuse dirty tracking, graph side (remedy A, review 2026-08-05). The engine tracks closure
    changes itself; everything ELSE an extraction reads — shared-variable groups, VMI groups, mediation
    pairs, pattern bindings — is recorded here, EAGERLY at the mutation site: a membership query at drain
    time sees post-mutation state, which no longer knows the old siblings.
     */
    private final Set<Variable> touchedVariables = new HashSet<>();

    // per-statement walk budget for drainDirtyVariables; exhaustion degrades to dirty-all, never wrong
    private static final long REUSE_BUDGET = Long.getLong("maddi.reuseBudget", 200_000L);

    /*
    Memo for expandRepToMembers: rebuilding the member spellings allocates fresh FieldReferences and
    DependentVariables per member per node, and dense methods re-walk the same component EVERY statement —
    66% of the remaining drain CPU after the prefix-table fix (asprof 2026-08-05, round 2). An expansion
    depends only on the vertex's structure and the rep memberships in its chain, so the memo is invalidated
    wholesale at every shared-group mutation (rare) — see clearRepExpansionCache callers, and the membership
    version below.

    CodeLaser/maddi-mod#188: it served the drain's top-level call only, while the extraction (FollowGraph,
    WriteLinksAndModification) expanded the same vertices again, and every level of a nested access was
    rebuilt each time. A container that sets its item's back-link ('children[count++] = item; item.parent =
    this') nests one level deeper per call ('$__sv_children[$__sv_children[..].parent.count++]'): 64% of the
    CPU of a six-call method went to these rebuilds, outside the work ceiling. Now every level is memoized,
    for as long as SharedVariables' membership version holds (a check that does not depend on every mutation
    site remembering to clear). A level reached while a rep's faces are being expanded depends on which reps
    are (SharedVariables.expandFaces): its key carries them. The key holds the variable by IDENTITY: two equal
    variables can differ in type ('leaf2.kids.§$s'), the expansion keeps the type it is given, and an equal-keyed
    memo handed the extraction the other one's (TestRecursiveCaseOne lost 'leaf2.kids.§$s∋0:n'). Gate NOREPMEMO:
    the drain-only memo of before.
     */
    private static final boolean NO_REP_MEMO = io.codelaser.maddi.modification.link.impl.Gate.isSet("NOREPMEMO");
    private final Map<Object, List<Variable>> repExpansionCache = new HashMap<>();
    private long repExpansionVersion = -1;
    // members held by the memo: past REP_MEMO_BOUND it starts again. Keyed by identity, every fresh spelling of a
    // vertex adds an entry, and a caller's graph keeps its memo while its callees are linked: on the C# corpus behind
    // #188 the unbounded memo ran out of a 2 GB heap four times sooner than the plain rebuild did
    private static final int REP_MEMO_BOUND = Integer.getInteger("maddi.repMemoBound", 200_000);
    private int repExpansionCacheSize;

    private void clearRepExpansionCache() {
        repExpansionCache.clear();
        repExpansionCacheSize = 0;
    }

    // the variable by identity: two equal variables can differ in type, and the expansion keeps the type
    private record RepExpansionKey(Variable variable, Set<SharedVariable> busy) {
        @Override
        public boolean equals(Object o) {
            return o instanceof RepExpansionKey k && k.variable == variable && k.busy.equals(busy);
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(variable) * 31 + busy.hashCode();
        }
    }

    private List<Variable> cachedRepExpansion(Variable variable) {
        long version = SharedVariables.membershipVersion();
        if (version != repExpansionVersion) {
            clearRepExpansionCache();
            repExpansionVersion = version;
        }
        Set<SharedVariable> busy = SharedVariables.expandingFaces();
        Object key = new RepExpansionKey(variable, busy.isEmpty() ? Set.of() : Set.copyOf(busy));
        List<Variable> cached = repExpansionCache.get(key);
        if (cached != null) return cached;
        // not computeIfAbsent: the computation recurses into this map
        List<Variable> computed = computeRepExpansion(variable).toList();
        int cost = 1 + computed.size();
        if (repExpansionCacheSize + cost > REP_MEMO_BOUND) clearRepExpansionCache();
        repExpansionCache.put(key, computed);
        repExpansionCacheSize += cost;
        return computed;
    }

    private void touchVariable(Variable v) {
        touchedVariables.add(v);
    }

    private void touchAll(Collection<Variable> vs) {
        touchedVariables.addAll(vs);
    }

    /*
    The set of variables whose NEXT extraction may differ from their previous one, i.e. the union of the
    "link webs" touched since the last drain — or null when the dirt is global (a return-primary vertex
    changed: the reverse-return block in FollowGraph feeds every primary from return rows).

    The BFS closes the raw dirt over every mechanism that can carry knowledge between variables during
    extraction: closure facts (rows), structural containment (a vertex change affects all its scope
    prefixes; a variable change affects vertices spelled through it — the C index), shared-variable groups
    (reconstruction + faceKeyed/derivedFaceKeyed rehoming, reached via group co-members and the
    members-rooted-at-prefix table), and VMI groups (§m folds). Closure of the dirt over this web is what
    makes per-variable reuse sound: RedundantLinks' cross-variable guard edges come from links, links stay
    within a web, so every web is either entirely reused or entirely recomputed.
     */
    // cheap drain for the NOREUSE opt-out: empty the tracking sets without computing the closure
    public void drainRaw() {
        if (tap != null) tap.drainRaw();
        engine.drainTouched();
        touchedVariables.clear();
        dirtyEverything = false;
    }

    public Set<Variable> drainDirtyVariables() {
        if (tap != null) tap.drainDirtyVariables();
        Set<Variable> seeds = engine.drainTouched();
        seeds.addAll(touchedVariables);
        touchedVariables.clear();
        if (dirtyEverything) {
            dirtyEverything = false;
            return null;
        }
        if (seeds.isEmpty()) return Set.of();
        // dedup at PUSH time: the queue stays bounded by the dirty set — a dense closure component
        // otherwise queues O(k^2) duplicate entries (heap blow-up on the bench shapes)
        Set<Variable> dirty = new HashSet<>();
        Deque<Variable> work = new ArrayDeque<>();
        // budgeted: on a saturated closure the walk is Θ(k^2) per statement and the dirty web is the
        // whole graph — reuse cannot pay off there, so bail to dirty-all (the pre-reuse behavior)
        // instead of grinding memory and CPU (the 512m test-worker OOM). Per-statement budget.
        long[] budget = {REUSE_BUDGET};
        Consumer<Variable> push = v -> {
            budget[0]--;
            if (dirty.add(v)) work.push(v);
        };
        seeds.forEach(push);
        while (!work.isEmpty()) {
            if (budget[0] < 0) return null; // dirty-all
            Variable d = work.pop();
            if (d instanceof ReturnVariable || Util.primary(d) instanceof ReturnVariable) {
                return null; // global dirt
            }
            // with the implicit '∩' (#92): the members of a frozen group share no stored fact, and a class that
            // gains a member changes the links of all of them
            closureStream(d).forEach(e -> push.accept(e.getKey()));
            verticesByScopePart.getOrDefault(d, Set.of()).forEach(push);
            // prefix web: rep-expansion only when a rep actually sits in the chain — the stream-and-
            // rebuild machinery, run unconditionally, was 37% of the drain's CPU (asprof 2026-08-05);
            // the common case is a plain iterative scope walk, allocation-free
            if (hasRepInChain(d)) {
                for (Variable m : NO_REP_MEMO ? repExpansionCache.computeIfAbsent(d, _ -> expandRepToMembers(d).toList())
                        : cachedRepExpansion(d)) {
                    push.accept(m);
                    Util.scopeVariables(m).forEach(push);
                }
            } else {
                Util.scopeVariables(d).forEach(push);
            }
            sharedVariables.allShared(d).forEach(push);
            // persistent prefix indexes, maintained at group-mutation time (SharedVariables/VMI); the
            // per-statement table rebuild they replace was 46% of the drain's CPU
            sharedVariables.membersRootedAt(d).forEach(push);
            for (Variable f : virtualModificationIdenticals.membersRootedAt(d)) {
                virtualModificationIdenticals.groupsOfMember(f).forEach(g -> g.members().forEach(push));
            }
        }
        return dirty;
    }

    private static boolean hasRepInChain(Variable v) {
        Variable x = v;
        while (x != null) {
            if (x instanceof SharedVariable) return true;
            x = x instanceof FieldReference fr ? fr.scopeVariable()
                    : x instanceof DependentVariable dv ? dv.arrayVariable() : null;
        }
        return false;
    }

    // assertion-only: the index must agree with the scan it replaced
    private boolean indexMatchesScan(Variable base, Set<Variable> fromIndex) {
        Set<Variable> scanned = engine.vertices().stream()
                .filter(v -> Util.variableAndScopes(v).anyMatch(base::equals))
                .collect(Collectors.toUnmodifiableSet());
        assert scanned.equals(fromIndex) : "vertex index out of sync for " + base
                                           + ": index " + fromIndex + " vs scan " + scanned;
        return true;
    }

    public Collection<Variable> allShared(Variable variable) {
        return sharedVariables.allShared(variable);
    }

    public Set<Variable> derivedShared(Variable variable) {
        return sharedVariables.derivedShared(variable);
    }

    public Set<Variable> assignmentSources(Variable variable) {
        return sharedVariables.assignmentSources(variable);
    }

    // return variables that were assigned a fresh, unanalyzable object ('return new URL(...)') whose
    // reduced intermediate never entered the graph; handleReturnVariable adds the '← $_v' marker for them
    private Set<Variable> freshObjectReturns = new HashSet<>();

    // side-band, like freshObjectReturns: record-pattern bindings ('i instanceof R(Object o)' ⟹ o is a
    // genuine component of i). The containment filter (isInvalidFieldContainment) cannot distinguish a
    // pattern binding from an accessor-copy expansion — the distinction is made HERE, at the binding site.
    private Map<Variable, Set<Variable>> patternBindings = new HashMap<>();

    public void markPatternBinding(Variable container, Variable binding) {
        if (tap != null) tap.markPatternBinding(container, binding);
        patternBindings.computeIfAbsent(container, _ -> new HashSet<>()).add(binding);
        touchVariable(container);
        touchVariable(binding);
    }

    // 'part' (or any of its whole-object group aliases — the cast 'set' of a bound 'o') is a marked
    // pattern binding of 'container'
    public boolean isPatternBindingOrAlias(Variable container, Variable part) {
        Set<Variable> bindings = patternBindings.get(container);
        if (bindings == null) return false;
        if (bindings.contains(part)) return true;
        for (Variable alias : sharedVariables.allShared(part)) {
            if (bindings.contains(alias)) return true;
        }
        return false;
    }

    // a type-pattern alias of an existing binding ('o instanceof Set set' where o is a bound component of i):
    // the alias is the same object, so it is a component of every container o is bound in
    public void markPatternBindingAlias(Variable original, Variable alias) {
        if (tap != null) tap.markPatternBindingAlias(original, alias);
        markPatternBindingAliasInternal(original, alias);
    }

    void markPatternBindingAliasInternal(Variable original, Variable alias) {
        for (Map.Entry<Variable, Set<Variable>> entry : patternBindings.entrySet()) {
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
    private Set<Set<Variable>> mediatedPairs = new HashSet<>();

    public void markMediated(Variable a, Variable b) {
        if (!a.equals(b)) {
            mediatedPairs.add(Set.of(a, b));
            touchVariable(a);
            touchVariable(b);
        }
    }

    public boolean isMediatedPair(Variable a, Variable b) {
        return !a.equals(b) && mediatedPairs.contains(Set.of(a, b));
    }

    // the edges a statement's own evaluation inserted (LinkGraph.compute), in both orientations, keyed on the
    // nature's rank: the ☷ pass-variant of ≡ is the same edge. Consulted at extraction, as mediatedPairs is, to
    // set Link.derived() on what the closure and the shared-variable reconstruction emit: a fact that was never
    // inserted is a composition. A cleared (reassigned) or removed variable's edges go with it, as its mediation
    // does; the fork/join of a statement unites the alternatives' edges, as it unites their facts.
    // An intermediate ('$__rvN', the value of a switch expression whose block arms are statements of their own, so
    // the reduction within one statement cannot remove it) is a carrier of the statement: the composition
    // across it ('r ← $__rv' + '$__rv ← s' = 'r ← s') is what the reduction would have inserted, and is direct.
    private Map<List<Object>, LinkNature> directEdges = new HashMap<>();

    private static List<Object> directKey(Variable from, LinkNature linkNature, Variable to) {
        return List.of(from, linkNature.rank(), to);
    }

    /*
     trino (2026-12-06): composing through intermediates recursed once per composed edge, and each step scanned
     every direct edge for the ones leaving 'via': hundreds of StackOverflowErrors, then all eight threads in here
     on io.trino.testing.PlanTester.<init>. A worklist replaces the recursion, and 'directOut' indexes the edges by
     their source. The index belongs to the map it was built for; one replaced (restore) or resized behind its
     back (join, forgetDirect) is indexed again. Gate NODIRECTINDEX: the recursion and the scan.
     */
    private static final boolean NO_DIRECT_INDEX = Gate.isSet("NODIRECTINDEX");
    private Map<Variable, List<List<Object>>> directOut;
    private Map<List<Object>, LinkNature> directOutFor;
    private int directOutSize;

    private Map<Variable, List<List<Object>>> directOut() {
        if (directOut == null || directOutFor != directEdges || directOutSize != directEdges.size()) {
            directOut = new HashMap<>();
            for (List<Object> key : directEdges.keySet()) {
                directOut.computeIfAbsent((Variable) key.getFirst(), _ -> new ArrayList<>()).add(key);
            }
            directOutFor = directEdges;
            directOutSize = directEdges.size();
        }
        return directOut;
    }

    private void putDirect(List<Object> key, LinkNature linkNature) {
        Map<Variable, List<List<Object>>> index = directOut();
        if (directEdges.put(key, linkNature) == null) {
            index.computeIfAbsent((Variable) key.getFirst(), _ -> new ArrayList<>()).add(key);
            directOutSize = directEdges.size();
        }
    }

    public void markDirect(Variable from, LinkNature linkNature, Variable to) {
        if (NO_DIRECT_INDEX) {
            markDirectRecursively(from, linkNature, to);
            return;
        }
        Deque<Object[]> work = new ArrayDeque<>();
        work.add(new Object[]{from, linkNature, to});
        while (!work.isEmpty()) {
            Object[] w = work.poll();
            Variable f = (Variable) w[0];
            LinkNature ln = (LinkNature) w[1];
            Variable t = (Variable) w[2];
            if (f.equals(t) || directEdges.containsKey(directKey(f, ln, t))) continue;
            putDirect(directKey(f, ln, t), ln);
            putDirect(directKey(t, ln.reverse(), f), ln.reverse());
            if (t instanceof IntermediateVariable) composeDirect(f, ln, t, work);
            if (f instanceof IntermediateVariable) composeDirect(t, ln.reverse(), f, work);
        }
    }

    // every direct edge leaving the intermediate 'via' continues the edge 'from -ln-> via'
    private void composeDirect(Variable from, LinkNature linkNature, Variable via, Deque<Object[]> work) {
        List<List<Object>> onward = directOut().get(via);
        if (onward == null) return;
        for (List<Object> key : List.copyOf(onward)) {
            Variable target = (Variable) key.get(2);
            LinkNature combined = linkNature.combine(directEdges.get(key));
            if (combined != null && combined.valid() && engine.isValid(combined) && !target.equals(from)) {
                work.add(new Object[]{from, combined, target});
            }
        }
    }

    private void markDirectRecursively(Variable from, LinkNature linkNature, Variable to) {
        if (from.equals(to) || directEdges.containsKey(directKey(from, linkNature, to))) return;
        directEdges.put(directKey(from, linkNature, to), linkNature);
        directEdges.put(directKey(to, linkNature.reverse(), from), linkNature.reverse());
        if (to instanceof IntermediateVariable) composeDirectRecursively(from, linkNature, to);
        if (from instanceof IntermediateVariable) composeDirectRecursively(to, linkNature.reverse(), from);
    }

    private void composeDirectRecursively(Variable from, LinkNature linkNature, Variable via) {
        List<Map.Entry<List<Object>, LinkNature>> onward = directEdges.entrySet().stream()
                .filter(e -> via.equals(e.getKey().getFirst())).toList();
        for (Map.Entry<List<Object>, LinkNature> e : onward) {
            Variable target = (Variable) e.getKey().get(2);
            LinkNature combined = linkNature.combine(e.getValue());
            if (combined != null && combined.valid() && engine.isValid(combined) && !target.equals(from)) {
                markDirectRecursively(from, combined, target);
            }
        }
    }

    public boolean isDirect(Variable from, LinkNature linkNature, Variable to) {
        return directEdges.containsKey(directKey(from, linkNature, to));
    }

    /*
     What a vertex about to go carried between two survivors stays direct, as the engine materializes the
     compositions it orphans (IncrementalFixpointEngine.materializeWitnessOrphans): 'r ← s' when the block local
     's' of 'r = switch (k) { case 1 -> { String s = null; yield s; } ... }' goes out of scope, and 'y ← a' from
     'y = x' when 'x = a' is overwritten.
     */
    private void forgetDirect(Set<Variable> gone) {
        for (Variable g : gone) {
            List<Map.Entry<List<Object>, LinkNature>> into = directEdges.entrySet().stream()
                    .filter(e -> g.equals(e.getKey().get(2)) && !gone.contains((Variable) e.getKey().getFirst()))
                    .toList();
            List<Map.Entry<List<Object>, LinkNature>> outOf = directEdges.entrySet().stream()
                    .filter(e -> g.equals(e.getKey().getFirst()) && !gone.contains((Variable) e.getKey().get(2)))
                    .toList();
            for (Map.Entry<List<Object>, LinkNature> in : into) {
                for (Map.Entry<List<Object>, LinkNature> out : outOf) {
                    Variable a = (Variable) in.getKey().getFirst();
                    Variable b = (Variable) out.getKey().get(2);
                    if (a.equals(b)) continue;
                    LinkNature combined = in.getValue().combine(out.getValue());
                    if (combined != null && combined.valid() && engine.isValid(combined)) markDirect(a, combined, b);
                }
            }
        }
        directEdges.keySet().removeIf(key -> gone.contains((Variable) key.get(0))
                                             || gone.contains((Variable) key.get(2)));
    }

    public void markFreshObjectReturn(Variable returnVariable) {
        freshObjectReturns.add(returnVariable);
        touchVariable(returnVariable);
    }

    public boolean isFreshObjectReturn(Variable returnVariable) {
        return freshObjectReturns.contains(returnVariable);
    }

    public IncrementalFixpointEngine<Variable, LinkNature> engine() {
        return engine;
    }

    /** The engine that does the work, for its counters and prints: on ids its vertices are no Variables. */
    public IncrementalFixpointEngine<?, LinkNature> workEngine() {
        return engine;
    }

    /** The closure's pairs, printed and sorted; canonical: names that do not follow the order of the edges. */
    public List<String> closureLines(boolean canonical) {
        return canonical ? engine.closureLines(LinkGraph::canonicalVertexPrinter, canonicalGroupNames())
                : engine.closureLines();
    }

    public String closureDigest(boolean canonical) {
        return canonical ? engine.closureDigest(LinkGraph::canonicalVertexPrinter, canonicalGroupNames())
                : engine.closureDigest();
    }

    /** The members of the group of this representative. */
    public Set<Variable> groupMembers(SharedVariable rep) {
        return rep.variables();
    }

    /** Is {@code source} among {@link #assignmentSources} of {@code recipient}? */
    public boolean isAssignmentSource(Variable recipient, Variable source) {
        return assignmentSources(recipient).contains(source);
    }

    public boolean containsVariable(Variable primary) {
        return engine.vertices().contains(primary);
    }

    public Iterable<Map.Entry<Variable, Map<Variable, LinkNature>>> edges() {
        return engine.edges();
    }

    public Iterable<Map.Entry<Variable, Map<Variable, LinkNature>>> edgesWithEquivalence() {
        List<Map.Entry<Variable, Map<Variable, LinkNature>>> res = new LinkedList<>();
        engine.edges().forEach(res::add);
        virtualModificationIdenticals.edges().forEach(res::add);
        return res;
    }

    public Stream<Variable> eqVariables() {
        return virtualModificationIdenticals.variables();
    }

    public Stream<Variable> eqVariables(Variable variable) {
      return  virtualModificationIdenticals.equivalentStream(variable);
    }

    public Stream<VirtualModificationIdenticals.Group> eqGroups(Variable variable) {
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
    public List<Link> vmiDirectionalFacts(Variable owner) {
        List<Link> result = new ArrayList<>();
        virtualModificationIdenticals.groupsOf(owner).forEach(group -> {
            if (!group.linkNature().pass().isEmpty()) return;
            Variable face = group.members().stream()
                    .filter(v -> owner.equals(Util.firstRealVariable(v)))
                    // a stacked face (x.§m.§m, legal inside VMI bookkeeping) cannot be represented as a Link:
                    // skip it rather than trip the LinkImpl constructor assert (timefold constraint streams)
                    .filter(LinksImpl.LinkImpl::doNotStackMOnTopOfVirtualField)
                    .findFirst().orElse(null);
            if (face == null) return;
            for (Variable sib : group.members()) {
                if (!sib.equals(face) && containsVariable(sib)) {
                    closureStream(sib).forEach(entry -> {
                        if (Util.isVirtualModification(entry.getKey())
                            && !entry.getKey().equals(face)
                            && !group.members().contains(entry.getKey())
                            && LinksImpl.LinkImpl.doNotStackMOnTopOfVirtualField(entry.getKey())) {
                            result.add(new LinksImpl.LinkImpl(face, entry.getValue(), entry.getKey()));
                        }
                    });
                }
            }
        });
        return result;
    }

    public void removeEquivalence(Set<Variable> allToRemove2) {
        // eager: after remove() the groups no longer know these members' old siblings
        for (Variable v : allToRemove2) {
            touchVariable(v);
            virtualModificationIdenticals.groupsOfMember(v).forEach(g -> touchAll(g.members()));
        }
        virtualModificationIdenticals.remove(allToRemove2);
    }

    private static final boolean NO_OG_REAL_VIRTUAL = Gate.isSet("NOOGRV");
    private static final boolean NO_COULD_MEMBER = Gate.isSet("NOCOULDMEMBER");
    private static final boolean NO_ARRAY_SHARE = Gate.isSet("NOARRAYSHARE");


    private boolean invalidEdge(Variable from, LinkNature label, Variable to) {
        if (Util.isVirtualModification(from) != Util.isVirtualModification(to)) return true;
        if (Util.virtual(from) == Util.virtual(to)) return false;
        // an edge between a real variable and a virtual (hidden-content) field is legitimate for element/membership
        // (∈ ∋), for assignment of the content itself (← →): a value read out of a container's hidden content is
        // assigned from it, e.g. 'X x = optional.orElseGet(...)' yields 'x ← optional.§x' — and for content
        // subset/superset against a single value (⊆ ⊇, gate NORVSUB): 'Stream.generate(() -> alt)' yields
        // 'genParam.§xs ⊆ 0:alt' (all the stream's content IS repetitions of alt).
        if (label == LinkNatureImpl.CONTAINS_AS_MEMBER
            || label == LinkNatureImpl.IS_ELEMENT_OF
            || label == LinkNatureImpl.IS_ASSIGNED_FROM
            || label == LinkNatureImpl.IS_ASSIGNED_TO) return false;
        // likewise the weaker membership (∈? ∋?): a callee that takes an argument out of a local container before
        // adding it exports '0:root ∈? 1:lst.§$s'; refused, the caller's list held nothing (fernflower's
        // Statement.getReversePostOrderList, an iterative walk over a LinkedList stack; the dynamic check's 2c).
        // Gate NOCOULDMEMBER.
        if (!NO_COULD_MEMBER
            && (label == LinkNatureImpl.COULD_BE_ELEMENT_OF || label == LinkNatureImpl.COULD_CONTAIN_AS_MEMBER)) {
            return false;
        }
        if (!Gate.isSet("NORVSUB")
            && (label == LinkNatureImpl.IS_SUBSET_OF || label == LinkNatureImpl.IS_SUPERSET_OF)) return false;
        // and for a value inside a hidden content's object graph (≤ ≥): within a method this is derived ('0:e ∈
        // rv.§$s', 'rv ∈ this.succ.§$$s[-2]'), but a callee's summary exports it composed ('0:e ≤ this.succ.§$$s',
        // the list in between summarized away), and at the call site it is a seed. Refused, an argument stored
        // through 'map.computeIfAbsent(k, ..).add(e)' or wrapped in a record in a list read independent of the
        // receiver (fernflower's Statement.addSuccessor, AssignmentExprent.checkExprTypeBounds; the dynamic check's
        // 2c). Gate NOOGRV.
        if (!NO_OG_REAL_VIRTUAL
            && (label == LinkNatureImpl.IS_IN_OBJECT_GRAPH || label == LinkNatureImpl.OBJECT_GRAPH_CONTAINS)) {
            return false;
        }
        // and for shared elements (~) between an array and a hidden content: an array stands for its elements, and a
        // callee's summary says so ('copy(Object[] dst) { for (E e : this) dst[i++] = e; }' gives
        // '0:dst ~ this.§es'). Refused at the call site, the argument kept no link to the receiver's elements:
        // 'this.copy(other)' made 'toArray(other)' independent of what it copied (Guava's
        // ImmutableCollection.toArray, CodeLaser/maddi-mod#188). Gate NOARRAYSHARE.
        if (!NO_ARRAY_SHARE && label == LinkNatureImpl.SHARES_ELEMENTS
            && (Util.virtual(from) ? to : from).parameterizedType().arrays() > 0) {
            return false;
        }
        // The owner ≻ own-virtual-field spine (the old engine's AddEdge.addField added it unconditionally): a
        // variable genuinely contains its own hidden content. These edges are load-bearing: the varargs fan-out
        // 'target.§is ~ collection.§is ≺ collection ∈ collections.§iss' closes to 'target.§is ∩ collections.§iss'
        // only through them. The general real↔virtual ≺/≻ ban (a graph-size reduction) stays for CROSS-variable
        // containment, which is malformed.
        if (Gate.isSet("NOSPINE")) return true;
        if (label == LinkNatureImpl.CONTAINS_AS_FIELD && Util.virtual(to) && from.equals(fieldScopeRoot(to))) {
            return false;
        }
        if (label == LinkNatureImpl.IS_FIELD_OF && Util.virtual(from) && to.equals(fieldScopeRoot(from))) {
            return false;
        }
        return true;
    }

    /*
     Diagnostic (CodeLaser/maddi-mod#209): what one sharedAssignmentEdgeStream produced, per rule, before the caller's
     filters: [0] the assignment chains, [1] sibling recipients (NOSIBR), [2] co-recipient identity (NOSIBEQ), [3] the
     field mirrors, [4] member fields of the source and their sources; [5] the links of the stream that repeat one
     already seen, [6] the distinct links returned. Read by the LARGELINKS line; per thread.
     */
    public static final ThreadLocal<long[]> GROUP_EDGE_COUNTS = ThreadLocal.withInitial(() -> new long[7]);

    /*
     CodeLaser/maddi-mod#209. Keyed on equal endpoints, the skip lost about 11,000 of 198,000 distinct links on trino's
     QueryInfo getters (equal variables of different types make different mirrors, see RepeatKey). Keyed on the
     endpoint objects, MIRRORDEDUPCHECK found no repeat whose mirrors differ, and those writes are byte for byte the
     size they were; the mirrors made there fell from 1.27M to 195,000. Gate NOMIRRORDEDUP.
     */
    private static final boolean NO_MIRROR_DEDUP = Gate.isSet("NOMIRRORDEDUP");

    // GROUPEDGESTATS (presence-only): run-wide totals of sharedAssignmentEdgeStream, printed at exit
    private static final AtomicLong GE_LINKS = new AtomicLong(), GE_REPEATS = new AtomicLong(),
            GE_MIRRORS = new AtomicLong(), GE_MIRRORS_SAVED = new AtomicLong(), GE_CALLS = new AtomicLong(),
            GE_CALLS_WITH_REPEATS = new AtomicLong();

    static {
        if (System.getenv("GROUPEDGESTATS") != null) {
            java.lang.Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("GROUPEDGESTATS calls="
                    + GE_CALLS + " callsWithRepeats=" + GE_CALLS_WITH_REPEATS + " streamLinks=" + GE_LINKS
                    + " repeatsSkipped=" + GE_REPEATS + " mirrorsMade=" + GE_MIRRORS
                    + " mirrorsSavedEstimate=" + GE_MIRRORS_SAVED)));
        }
    }

    private record Mirror(Link link, boolean markDirect, int kind) {
    }

    /*
     A repeat is the same 'from' and 'to' OBJECTS with an equal nature. Equal variables are not enough: equality is by
     name, and the mirrors are built from the endpoints' types ('unwrapped' as an Iterable and as a List gives
     'unwrapped.§t‹java.lang.Iterable›s' and 'unwrapped.§es'), which is how the skip by equality lost links on trino.
     */
    private record RepeatKey(Variable from, LinkNature linkNature, Variable to) {
        @Override
        public boolean equals(Object o) {
            return o instanceof RepeatKey k && k.from == from && k.to == to && k.linkNature.equals(linkNature);
        }

        @Override
        public int hashCode() {
            return (System.identityHashCode(from) * 31 + linkNature.hashCode()) * 31 + System.identityHashCode(to);
        }
    }

    private static final boolean MIRROR_DEDUP_CHECK = Gate.isSet("MIRRORDEDUPCHECK");
    private static final AtomicLong MIRROR_DEDUP_CHECK_REPORTS = new AtomicLong();

    private static Set<List<Object>> mirrorKeys(List<Mirror> mirrors) {
        Set<List<Object>> keys = new LinkedHashSet<>();
        for (Mirror m : mirrors) keys.add(List.of(m.link().from(), m.link().linkNature(), m.link().to()));
        return keys;
    }

    // MIRRORDEDUPCHECK: a repeated link's mirrors against its first occurrence's; the first 50 differences printed
    private void checkRepeat(Variable primary, Link link, Set<List<Object>> first) {
        if (first == null) return;
        Set<List<Object>> now = mirrorKeys(mirrorsOf(link));
        if (now.equals(first)) return;
        if (MIRROR_DEDUP_CHECK_REPORTS.incrementAndGet() > 50) return;
        Set<List<Object>> onlyNow = new LinkedHashSet<>(now);
        onlyNow.removeAll(first);
        Set<List<Object>> onlyFirst = new LinkedHashSet<>(first);
        onlyFirst.removeAll(now);
        System.out.println("MIRRORDEDUPCHECK primary=" + primary + " link=" + link + " rep="
                           + sharedVariables.translateForward(link.from()) + " first=" + first.size() + " now="
                           + now.size() + " onlyNow=" + onlyNow.stream().limit(3).toList() + " onlyFirst="
                           + onlyFirst.stream().limit(3).toList());
    }

    /*
     Field-level mirrors of a reconstructed whole-object assignment: the collapse hides the ← edge from the engine, so
     the field projections the old engine's sub-propagation derived (combine.§is ← target.§is for 'return target';
     setI.i ← this.i for a fluent setter) never arise. The group's field vertices live re-keyed on the rep; project
     each onto both endpoints of the intra-group link. Then the member fields of the source (see below). No side
     effects: the caller marks the 'markDirect' ones direct when the link is.
     */
    private List<Mirror> mirrorsOf(Link link) {
        List<Mirror> out = new ArrayList<>();
        Variable from = link.from(), to = link.to();
        Variable repFrom = sharedVariables.translateForward(from);
        if (Gate.isSet("NOMIRROR")
            || !(repFrom instanceof SharedVariable) || !repFrom.equals(sharedVariables.translateForward(to))) {
            return out;
        }
        for (Variable v : verticesPartOf(repFrom)) {
            if (!v.equals(repFrom)) {
                Variable fromSub = rehome(v, repFrom, from);
                Variable toSub = rehome(v, repFrom, to);
                // rehoming a §m member onto an endpoint that is itself x.§m stacks §m.§m — not representable as a
                // Link; skip (same policy as vmiDirectionalFacts)
                if (LinksImpl.LinkImpl.doNotStackMOnTopOfVirtualField(fromSub)
                    && LinksImpl.LinkImpl.doNotStackMOnTopOfVirtualField(toSub)) {
                    // a field-level mirror of a mediated whole-object link inherits the provenance; of a statement's
                    // own link, its directness ('return out' gives 'ret.§$s ⊆ out.§$s', the content copied, see
                    // Link.derived())
                    out.add(new Mirror(new LinksImpl.LinkImpl(fromSub, link.linkNature(), toSub, link.mediated()),
                            true, 3));
                }
            }
        }
        // A field of the SOURCE face may itself be collapsed into a DIFFERENT group ('this.i' lives in {this.i, 0:i}),
        // so its vertex sits under that group's rep and is invisible above. Project such member-fields of the source
        // onto the recipient: 'setI ← this' mirrors to 'setI.i ← this.i' (source knowledge transfers to the
        // recipient, techniques §1.2; never the reverse).
        if (link.linkNature().isAssignedFrom()) {
            sharedVariables.memberFieldsOf(to).forEach(m -> {
                Variable rehomed = rehome(m, to, from);
                if (LinksImpl.LinkImpl.doNotStackMOnTopOfVirtualField(rehomed)
                    && LinksImpl.LinkImpl.doNotStackMOnTopOfVirtualField(m)) {
                    out.add(new Mirror(new LinksImpl.LinkImpl(rehomed, link.linkNature(), m, link.mediated()), true, 4));
                    // SLOTCONGRUENCE=canon: the recipient's field is that same slot, so it has no vertices of its
                    // own: the parts of the member's representative ('$__sv_kids.§es') are the parts of both, and
                    // without this the link between the fields has no link between their faces beside it
                    if (SharedVariables.slotCanon() && !Gate.isSet("NOSLOTMIRROR")
                        && sharedVariables.translateForward(m) instanceof SharedVariable repM) {
                        for (Variable v : verticesPartOf(repM)) {
                            if (v.equals(repM)) continue;
                            Variable fromSub = rehome(v, repM, rehomed);
                            Variable toSub = rehome(v, repM, m);
                            if (LinksImpl.LinkImpl.doNotStackMOnTopOfVirtualField(fromSub)
                                && LinksImpl.LinkImpl.doNotStackMOnTopOfVirtualField(toSub)) {
                                out.add(new Mirror(new LinksImpl.LinkImpl(fromSub, link.linkNature(), toSub,
                                        link.mediated()), true, 4));
                            }
                        }
                    }
                    // ... and what that member-field was itself assigned from in its own group: 'h.first ← $__rv1'
                    // with '$__rv1.id ← 0:x.relocationId' collapsed into {$__rv1.id, 0:x.relocationId, ..} gives
                    // 'h.first.id ← 0:x.relocationId'. The mirror alone stops at the intermediate, which the summary
                    // drops: elasticsearch's ShardRouting lost 'ret.allocationId.id ← this.allocationId.relocationId'
                    // exactly when a richer input collapsed the field into a group, and the cycle swung between the
                    // two summaries (CodeLaser/maddi-mod#23).
                    if (!MIRROR_SOURCES_OFF && link.linkNature() == LinkNatureImpl.IS_ASSIGNED_FROM) {
                        for (Variable s : sharedVariables.assignmentSources(m)) {
                            if (s.equals(m) || s.equals(rehomed)) continue;
                            if (LinksImpl.LinkImpl.doNotStackMOnTopOfVirtualField(s)) {
                                out.add(new Mirror(new LinksImpl.LinkImpl(rehomed, link.linkNature(), s,
                                        link.mediated()), false, 4));
                            }
                        }
                    }
                }
            });
        }
        return out;
    }

    public Stream<Link> sharedAssignmentEdgeStream(Variable primary) {
        List<Link> result = new ArrayList<>();
        long[] counts = GROUP_EDGE_COUNTS.get();
        Arrays.fill(counts, 0);
        // a link of the stream seen before ('from', nature, 'to') adds nothing: the caller keeps the first of equal
        // links, and its mirrors and member fields are the first one's. Unless it became direct in between (a
        // mirror's markDirect composed through an intermediate onto it): then its mirrors are marked direct now, as
        // they were when every repeat was processed (gate NOMIRRORDEDUP)
        Map<RepeatKey, Boolean> seenDirect = new HashMap<>();
        Map<RepeatKey, Set<List<Object>>> firstMirrors = MIRROR_DEDUP_CHECK ? new HashMap<>() : null;
        sharedVariables.assignmentEdgeStream(primary, this::isMediatedPair).forEach(link -> {
            counts[0]++;
            RepeatKey key = new RepeatKey(link.from(), link.linkNature(), link.to());
            if (!NO_MIRROR_DEDUP || MIRROR_DEDUP_CHECK) {
                boolean directNow = isDirect(link.from(), link.linkNature(), link.to());
                Boolean before = seenDirect.put(key, directNow);
                if (before != null && (before || !directNow)) {
                    if (MIRROR_DEDUP_CHECK) checkRepeat(primary, link, firstMirrors.get(key));
                    if (!NO_MIRROR_DEDUP) {
                        counts[5]++;
                        Variable rep = sharedVariables.translateForward(link.from());
                        if (rep instanceof SharedVariable && rep.equals(sharedVariables.translateForward(link.to()))) {
                            GE_MIRRORS_SAVED.addAndGet(verticesPartOf(rep).size() - 1);
                        }
                        return;
                    }
                }
            }
            result.add(link);
            boolean direct = isDirect(link.from(), link.linkNature(), link.to());
            List<Mirror> mirrors = mirrorsOf(link);
            for (Mirror m : mirrors) {
                if (direct && m.markDirect()) markDirect(m.link().from(), m.link().linkNature(), m.link().to());
                result.add(m.link());
                counts[m.kind()]++;
            }
            if (firstMirrors != null) {
                firstMirrors.putIfAbsent(key, mirrorKeys(mirrors));
            }
        });
        counts[0] -= counts[1] + counts[2] + counts[5]; // the chain: what is not a sibling, co-recipient or repeat
        counts[6] = result.size() < 20_000 ? -1 // the count costs a set: only for a write LARGELINKS reports
                : new HashSet<>(result.stream().map(l -> List.of(l.from(), l.linkNature(), l.to())).toList()).size();
        GE_CALLS.incrementAndGet();
        if (counts[5] > 0) GE_CALLS_WITH_REPEATS.incrementAndGet();
        GE_LINKS.addAndGet(counts[0] + counts[1] + counts[2] + counts[5]);
        GE_REPEATS.addAndGet(counts[5]);
        GE_MIRRORS.addAndGet(counts[3]);
        // LINKTRACE (#158): the reconstructed links, and for each the group and the sources of its recipient;
        // then, once per group, its recorded assignments (the reconstruction walks records, not memberships)
        if (IncrementalFixpointEngine.TRACE) {
            Set<Variable> reps = new LinkedHashSet<>();
            for (Link link : result) {
                Variable rep = sharedVariables.translateForward(link.from());
                reps.add(rep);
                IncrementalFixpointEngine.lt("shared primary=" + primary + " " + link.from() + " " + link.linkNature()
                        + " " + link.to() + " ; rep=" + rep
                        + " sources=" + sharedVariables.assignmentSources(link.from()));
            }
            for (Variable rep : reps) {
                if (rep instanceof SharedVariable sv) {
                    IncrementalFixpointEngine.lt("records primary=" + primary + " rep=" + rep + " members="
                            + sv.variables() + " records=" + sv.assignments().stream()
                            .map(a -> a.from() + " ← " + a.to() + " @" + a.statementIndex()).toList());
                }
            }
        }
        return result.stream();
    }

    // another member of 'variable's shared group: it survives clearing 'variable' (a reassignment) and stands for
    // the same object until then. Null when 'variable' is in no group, or alone in it.
    public Variable survivingAlias(Variable variable) {
        return sharedVariables.allShared(variable).stream()
                .filter(v -> !v.equals(variable) && !(v instanceof IntermediateVariable))
                .min(Variable::compareTo).orElse(null);
    }

    public boolean isPureAssignmentSource(Variable variable) {
        return sharedVariables.isPureAssignmentSource(variable);
    }

    public Stream<Link> virtualModificationEdgeStream(Variable primary) {
        Set<Variable> variables = virtualModificationIdenticals.variablesPartOf(primary);
        Stream<Link> own = variables.stream()
                .flatMap(v -> virtualModificationIdenticals.groupsOfMember(v).flatMap(g -> g.expand(v)));
        // §m knowledge of an assignment SOURCE transfers to the recipient: 'return zs' collapses {return, zs}, and
        // zs.§m ≡ 0:in.§m (subList returns a view) must surface as return.§m ≡ 0:in.§m on the return's summary.
        // The VMI members are keyed on the source (primary(zs.§m) = zs), so variablesPartOf(primary) misses them;
        // rehome each source-face member onto the primary. Only the SOURCE direction transfers (see
        // isPureAssignmentSource for why the reverse must not).
        List<Link> inherited = new ArrayList<>();
        for (Variable face : sharedVariables.assignmentSources(primary)) {
            for (Variable v : virtualModificationIdenticals.variablesPartOf(face)) {
                Variable rehomed = rehome(v, face, primary);
                // not onto itself: the source's group can hold the recipient's own face ('rv.§m ≡ 0:in.§m' when an
                // earlier return gave 'rv ← in', #127), and rehomed, that member is 'rv.§m ≡ rv.§m'
                virtualModificationIdenticals.groupsOfMember(v)
                        .flatMap(g -> g.expand(rehomed)).filter(l -> !l.from().equals(l.to()))
                        .forEach(inherited::add);
            }
        }
        return Stream.concat(own, inherited.stream());
    }


    /** {@link #clear} of a field a call certainly reassigns (#224, DefinitelyAssigned): the one clear from outside */
    public void clearByCall(Variable variable, String statementIndex) {
        if (tap != null) tap.clearByCall(variable, statementIndex);
        clear(variable, statementIndex);
    }

    public void clear(Variable variable, String statementIndex) {
        // eager: capture the group siblings AND the group's rep before the membership is severed — the
        // group's facts live on the REP vertex, so only the rep connects the BFS to the variables whose
        // rep-expansion is about to shrink (TestSimpleSharedVariable test4: this.field ∈ $__sv_copy.§$s)
        touchVariable(variable);
        Variable rep = sharedVariables.translateForward(variable);
        if (rep != variable) touchVariable(rep);
        touchAll(sharedVariables.allShared(variable));
        clearRepExpansionCache();
        sharedVariables.remove(variable);
        if (!NO_CLEAR_MEMBER_SPINE && rep != variable) dropOwnerContainment(variable, rep, statementIndex);
        // remove the variable AND every graph vertex whose scope chain contains it (its virtual fields 'v.§f',
        // array accesses 'v.f[i]', ...): with the owner≻own-virtual-field spine each variable owns such vertices,
        // and leaving them orphaned (scope pointing at a removed variable) pollutes the graph and later closures.
        // materializeWitnessOrphans (inside removeVertices) first preserves knowledge between SURVIVORS whose
        // witnesses routed through any of these.
        Set<Variable> set;
        if (Gate.isSet("NODESC")) {
            set = Set.of(variable);
        } else {
            set = new HashSet<>(isKnownInGraph(variable));
            set.add(variable);
        }
        if (engine.removeVertices(set)) {
            engine.recompute(set, statementIndex, _ -> true);
        }
        // a cleared (reassigned) variable's mediation provenance is stale: the pair described the OLD value
        mediatedPairs.removeIf(pair -> {
            boolean remove = pair.stream().anyMatch(set::contains);
            if (remove) touchAll(pair); // the surviving partner's emissions change too
            return remove;
        });
        forgetDirect(set);
    }

    /*
     #224, gate NOCLEARMEMBERSPINE. 'b = box.copy(); b.l = new ArrayList<>()'. 'b.l ← this.box.l' put the two fields in
     one group, and their owners' containment edges went onto its rep ('$__sv_l ≺ b', '$__sv_l ≺ this.box'). When b.l
     is reassigned it leaves the group, but the rep's edge to b stayed: the old list still looked held by b, and
     'this.box ≈ b' was derived from it, so that b's modification (it has a new l) reached this.box. The edge goes
     with the member, unless another member of the group is a field of the same owner. What the rep says of the old
     object itself stays.
     */
    private static final boolean NO_CLEAR_MEMBER_SPINE = Gate.isSet("NOCLEARMEMBERSPINE");

    private void dropOwnerContainment(Variable member, Variable rep, String statementIndex) {
        if (!(member instanceof FieldReference fr) || fr.scopeVariable() == null) return;
        Variable owner = fr.scopeVariable();
        SharedVariable group = sharedVariables.groupOf(rep) == null && rep instanceof SharedVariable sv ? sv
                : sharedVariables.groupOf(rep);
        if (group != null && group.variables().stream().anyMatch(v -> !v.equals(member)
                && v instanceof FieldReference f && owner.equals(f.scopeVariable()))) {
            return;
        }
        Variable ownerNow = sharedVariables.translateForward(owner);
        for (Variable o : ownerNow.equals(owner) ? List.of(owner) : List.of(owner, ownerNow)) {
            LinkNature l = null;
            if (engine.isKnown(rep)) {
                for (Map.Entry<Variable, LinkNature> e : engine.edges(rep)) if (e.getKey().equals(o)) l = e.getValue();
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
    // CodeLaser/maddi-mod#77: gate NOSRCEVICT restores the rep edge for a reassigned source
    private static final boolean NO_SRC_EVICT = Gate.isSet("NOSRCEVICT");
    // gate NOMIRRORSOURCES: the member-field mirror of a whole-object assignment stops at the member-field (#23)
    private static final boolean MIRROR_SOURCES_OFF = Gate.isSet("NOMIRRORSOURCES");

    /*
     Alternatives are not aliases. A recipient assigned several values in one statement ('m = c ? a : b'; a call
     result whose summary returns one of two arguments, 'newType ← 0:ownerType, newType ← 1:rawType') may hold either
     value, but the values are not each other. Collapsing them into one group claimed they were: expanding the rep for
     one source handed it the other's edges, and guava's TypeResolver.resolveParameterizedType read the conditional's
     null on resolvedRawType ('(owner?.let { resolveType(it) })!!', CodeLaser/maddi-mod#72). The join of a statement's
     alternatives already evicts such members (SharedVariables.planJoin); within one statement the recipient now
     keeps its sources as plain edges onto their reps, and forms no group with them. Marked per statement by
     LinkGraph.compute, from the statement's own links. Gate NOALTSOURCES.
     */
    private static final boolean NO_ALT_SOURCES = Gate.isSet("NOALTSOURCES");
    private static final boolean ALT_CENSUS = Gate.isSet("ALTCENSUS");
    private static final boolean ALT_CHAIN = Gate.isSet("ALTCHAIN");
    private static final boolean IMPORT_NO_GROUP = Gate.isSet("IMPORTNOGROUP");
    // opt-in since 2026-12-14: on guava it turned 22 parameters modified and 21 methods modifying, took 2.4x the time,
    // and gave back 1 of the 60 #245 lines it was for (A/B ab15, laser3)
    private static final boolean NO_PARTIAL_ALT = !Gate.isSet("PARTIALALT");

    // a whole variable (not a call result), or a path from 'this' or a static field
    private static boolean anchoredSource(Variable v) {
        Variable primary = Util.primary(v);
        if (primary == null || primary instanceof IntermediateVariable) return false;
        if (v.equals(primary) || primary instanceof This) return true;
        Variable w = v;
        while (w instanceof FieldReference fr && fr.scopeVariable() != null) {
            if (fr.fieldInfo().isStatic()) return true;
            w = fr.scopeVariable();
        }
        return w instanceof FieldReference fr && fr.fieldInfo().isStatic();
    }
    private final Set<Variable> multiValued = new HashSet<>();
    // #246: per recipient of values with parts, the primaries at the other end of that statement's facts
    private final Map<Variable, Set<Variable>> batchEnds = new HashMap<>();

    public static boolean partialAlternatives() {
        return !NO_PARTIAL_ALT;
    }

    // the recipients of this statement that are in batchEnds: the assignments the expansion derives for their parts
    // ('asList1.array[0] ← 0:elements[0]' from 'asList1.array ← 0:elements') are plain edges too
    private final Set<Variable> batchRecipients = new HashSet<>();

    private boolean takesValuesAsAlternatives(Variable from) {
        if (multiValued.contains(from)) return true;
        if (batchRecipients.isEmpty()) return false;
        Variable primary = Util.primary(from);
        return primary != null && batchRecipients.contains(primary);
    }

    // and in the statements after: an assignment between a recipient of alternatives (or a part of it) and one of the
    // ends of its facts stays a plain edge. The expansion of 'return r.array' mirrors 'r.array ← X.EMPTY.array' again,
    // and as a group it made 'r.array' the same as both EMPTY's array and the argument.
    private boolean takesValuesAsAlternatives(Variable from, Variable to) {
        return takesValuesAsAlternatives(from) || !batchEnds.isEmpty() && isAlternativePair(from, to);
    }

    // a fact between two ends of one statement's facts about a recipient, composed through that recipient: see
    // markMultiValuedRecipients
    public boolean composesBetweenBatchEnds(Variable a, Variable c, Variable middle) {
        if (batchEnds.isEmpty()) return false;
        Set<Variable> ends = null;
        for (Variable primary : primaries(middle)) {
            ends = batchEnds.get(primary);
            if (ends != null) break;
        }
        if (ends == null) return false;
        return primaries(a).stream().anyMatch(ends::contains) && primaries(c).stream().anyMatch(ends::contains);
    }

    // the computed overlap ('x ∩ y': both reach a common vertex) does not go through a recipient of alternatives,
    // nor through a part of one: 'asList1.element ≺ asList1' and 'X.EMPTY → asList1' made the element overlap with
    // EMPTY; '0:elements[0] → asList1.element ∈ X.EMPTY.array' (the mirror) the argument's element with EMPTY's
    public boolean isAlternativesRecipient(Variable v) {
        if (batchEnds.isEmpty()) return false;
        return primaries(v).stream().anyMatch(batchEnds::containsKey);
    }

    // #246: two §m faces, one rooted at a recipient of alternatives, the other at an end of that recipient's facts:
    // a pair of one of several values, kept out of the §m groups (VirtualModificationIdenticals.addPair)
    private boolean isAlternativePair(Variable a, Variable b) {
        if (batchEnds.isEmpty()) return false;
        Collection<Variable> pa = primaries(Util.firstRealVariable(a));
        Collection<Variable> pb = primaries(Util.firstRealVariable(b));
        for (Variable r : pa) {
            Set<Variable> ends = batchEnds.get(r);
            if (ends != null && !pb.contains(r) && pb.stream().anyMatch(ends::contains)) return true;
        }
        for (Variable r : pb) {
            Set<Variable> ends = batchEnds.get(r);
            if (ends != null && !pa.contains(r) && pa.stream().anyMatch(ends::contains)) return true;
        }
        return false;
    }

    // the primary of a variable; of a group, or a path on one, the primaries of its members
    // (a member of a group stands for the group: 'r ← $rv' grouped the local with the call result that took the
    // alternatives)
    private Collection<Variable> primaries(Variable v) {
        Variable p = Util.primary(v);
        if (p == null) return List.of();
        Variable rep = p instanceof SharedVariable ? p : sharedVariables.translateForward(p);
        if (!(rep instanceof SharedVariable sv)) return List.of(p);
        Set<Variable> set = new HashSet<>();
        set.add(p);
        for (Variable m : sv.variables()) {
            Variable q = Util.primary(m);
            if (q != null) set.add(q);
        }
        return set;
    }

    /*
    Plain edges cost more than a group, and some shapes cost more than the work ceiling allows (guava's
    ImmutableMapTest.testEquals, fernflower's StructClass.create). LinkComputerImpl.doMethod then computes the method
    once more with alternatives off, as before this change, rather than degrading it: per thread, because one method's
    links are computed on one thread, and saved and restored per method, because a method's computation computes its
    callees'. ALT_SOURCES_USED says whether an attempt marked any alternatives, i.e. whether a retry differs.
     */
    private static final ThreadLocal<Boolean> ALT_SOURCES_OFF = ThreadLocal.withInitial(() -> false);
    private static final ThreadLocal<Boolean> ALT_SOURCES_USED = ThreadLocal.withInitial(() -> false);
    // the work ceiling, as soon as a statement marks alternatives: TestAlternativeSources' retry test
    public static volatile boolean DEGRADE_ON_ALT_SOURCES_FOR_TESTING;
    // recipients marked as alternatives, over the whole run: what the tests read (TestAlternativeSources)
    public static final AtomicLong ALT_MARKS = new AtomicLong();

    public static boolean altSourcesOff() {
        return ALT_SOURCES_OFF.get();
    }

    public static boolean altSourcesUsed() {
        return ALT_SOURCES_USED.get();
    }

    public static void setAltSources(boolean off, boolean used) {
        ALT_SOURCES_OFF.set(off);
        ALT_SOURCES_USED.set(used);
    }

    // ALTCENSUS: the return variable's group holds several values (the row of returns, notes section 38)
    public void censusReturnGroups(String methodFqn) {
        if (!ALT_CENSUS) return;
        sharedVariables.returnGroupsForCensus().forEach((sv, values) ->
                System.out.println("ALTCENSUS\tgroup: return variable\treturn\t" + values.size() + "\t" + methodFqn
                                   + " " + values));
    }

    void markMultiValuedRecipients(List<Link> statementLinks, Set<Variable> assigned) {
        multiValued.clear();
        batchRecipients.clear();
        if (NO_ALT_SOURCES || ALT_SOURCES_OFF.get()) return;
        // the whole-object sources of each recipient in this statement, as the collapse sees them. A source that is
        // part of the recipient ('node ← node.parent', a loop's updater) is the chain's next value, not an
        // alternative: the loop reconstruction needs the group ('child.parent → node'). Only a whole variable (a local,
        // a call result, a field of this) is a recipient of alternatives: the parts of a call result take what the
        // callee's summary composes for them ('$rv.array[0] ← $rv9.array, ← $rv9.element, ← 4[0], ..', guava's
        // FluentIterableTest.testFrom), shapes the group absorbs and plain edges expand path by path without end.
        // An element of an array without a variable ('requireElements()[i] = value') has no primary: not whole either.
        Map<Variable, Set<Variable>> sources = new LinkedHashMap<>();
        Set<Variable> fieldRecipients = new HashSet<>();
        for (Link link : statementLinks) {
            if (link.linkNature().isAssignedFrom() && !(link.to() instanceof MarkerVariable)
                && !Util.virtual(link.from()) && !Util.virtual(link.to()) && !Util.isPartOf(link.from(), link.to())) {
                boolean whole = link.from().equals(Util.primary(link.from()));
                if (whole || ALT_CHAIN && link.from() instanceof FieldReference) {
                    sources.computeIfAbsent(link.from(), _ -> new LinkedHashSet<>()).add(link.to());
                    if (!whole) fieldRecipients.add(link.from());
                }
            }
        }
        /*
         ALTCHAIN, fields (#158): a callee summary composes alternatives onto a field of its result too
         ('ret.delegate ← ACL.SYSTEM, ret.delegate ← ACL.SYSTEM.delegate.delegate', Jenkins' authenticate2), and the
         caller's 'a.delegate' then grouped them: 'ACL.SYSTEM ≡ ACL.SYSTEM.delegate.delegate'. A field is a recipient of
         alternatives only when every source is anchored outside the statement's call results: a whole variable, or a
         path from 'this' or a static field. A source on a call result ('$rv9.array', guava's FluentIterableTest) keeps
         the group, as before: those shapes compose path by path without end as plain edges.
         */
        fieldRecipients.forEach(r -> {
            if (!sources.get(r).stream().allMatch(Graph::anchoredSource)) sources.remove(r);
        });
        // two sources are one value when they are already grouped ('r.i ← $_ce1, r.i ← b.j' after 'b.setJ(3)'), or
        // when this statement's own single-source assignments connect them ('copyD.a ← 1:a, copyD.a ← 0:d.a' with
        // the default '1:a ← 0:d.a'): union-find over the reps, along the single-source assignments
        Map<Variable, Variable> parent = new HashMap<>();
        Function<Variable, Variable> find = new Function<>() {
            @Override
            public Variable apply(Variable v) {
                Variable rep = sharedVariables.translateForward(v);
                Variable p = parent.getOrDefault(rep, rep);
                while (!p.equals(parent.getOrDefault(p, p))) p = parent.get(p);
                parent.put(rep, p);
                return p;
            }
        };
        sources.forEach((recipient, set) -> {
            if (set.size() == 1) {
                Variable a = find.apply(recipient);
                Variable b = find.apply(set.iterator().next());
                if (!a.equals(b)) parent.put(a, b);
            }
        });
        Map<Variable, Set<Variable>> candidates = new LinkedHashMap<>();
        sources.forEach((recipient, set) -> {
            Set<Variable> values = set.stream().map(find).collect(Collectors.toCollection(LinkedHashSet::new));
            if (values.size() > 1 && !aliasingIsMoot(recipient, set)) candidates.put(recipient, values);
        });
        // recipients sharing an alternative keep their group: the values a callee's summary composes are the same
        // variables at every call ('$rv3 ← RegularImmutableMap.EMPTY, ← oc:170, ← oc:87' for each of the 28 maps of
        // guava's ImmutableMapTest.testEquals); as plain edges every pair of results connects through them, and the
        // closure grows past the work ceiling. The group aliases those results, as before.
        Map<Variable, Integer> uses = new HashMap<>();
        if (ALT_CHAIN) {
            /*
             Experiment ALTCHAIN (#158): recipients that are assigned from each other in this statement are one
             recipient. 'return a != null ? fromSpring(a) : null' links 'ret ← $rv3' and both to fromSpring's
             alternatives ('← ACL.SYSTEM', '← a.delegate'): a chain of one value, not two results that happen to share
             an alternative. Counted twice, the shared-alternative exception kept the group and claimed
             'ACL.SYSTEM ≡ a.delegate ≡ ret'; that identity went round Jenkins' BasicHeaderAuthenticator and
             QueueItemAuthenticator call cycles and switched the guard back the next lap (a ring under LATESTWINSCOUNTS).
             */
            Map<Variable, Variable> chainRoot = new HashMap<>();
            Function<Variable, Variable> root = r -> {
                Variable p = r;
                while (chainRoot.containsKey(p)) p = chainRoot.get(p);
                return p;
            };
            candidates.forEach((recipient, values) -> {
                for (Variable source : sources.get(recipient)) {
                    if (!source.equals(recipient) && candidates.containsKey(source)) {
                        Variable a = root.apply(recipient), b = root.apply(source);
                        if (!a.equals(b)) chainRoot.put(a, b);
                    }
                }
            });
            Map<Variable, Set<Variable>> perChain = new LinkedHashMap<>();
            candidates.forEach((recipient, values) -> perChain.computeIfAbsent(root.apply(recipient),
                    _ -> new HashSet<>()).addAll(values));
            perChain.values().forEach(values -> values.forEach(v -> uses.merge(v, 1, Integer::sum)));
        } else {
            candidates.values().forEach(values -> values.forEach(v -> uses.merge(v, 1, Integer::sum)));
        }
        candidates.forEach((recipient, values) -> {
            if (values.stream().allMatch(v -> uses.get(v) == 1)) multiValued.add(recipient);
        });
        /*
         CodeLaser/maddi-mod#246: a recipient that takes parts along with its values. 'return asList2(elements, n)' with
         the summary 'asList2 ← X.EMPTY, asList2.array ← 0:elements': the callee returns EMPTY, or a new object that
         holds the argument. Both facts hold, each for one return; composed through the result they made a link
         between the argument and EMPTY ('0:elements.§$s ≺ X.EMPTY', '0:elements.§m ≡ X.EMPTY.array.§m'), which no
         execution makes. The caller keeps them side by side, in four places:
         1. the recipient takes its whole sources as plain edges (no group), and so do its parts, when a part takes
            a value that is not part of any source.
         2. the ends of the statement's facts about the recipient are recorded (batchEnds), until the recipient is
            assigned again. No fact between two ends is composed through the recipient or a part of it
            (composesBetweenBatchEnds, the engine's composite filter), and the computed overlap does not go through
            them (isAlternativesRecipient).
         3. in later statements an assignment between the recipient (or a part) and an end stays a plain edge: the
            expansion of 'return r.array' mirrors 'r.array ← X.EMPTY.array' again (takesValuesAsAlternatives(from, to)).
         4. a §m identity between the two is a pair of its own, not merged into the §m groups
            (VirtualModificationIdenticals.addPair): 'r.array.§m ≡ X.EMPTY.array.§m' and 'r.array.§m ≡ 0:e.§m' both
            hold, 'e.§m ≡ X.EMPTY.array.§m' does not.
         What stays: 'r.array ← X.EMPTY.array' (the mirror; a read of r.array may be EMPTY's array) and a store into
         'r.array[0]' reaches both EMPTY's array and the argument. Not covered: a recipient with a value made in the
         same statement ('r = c ? EMPTY : new Reg(e)', a constructor or call result among the sources), and a part
         also linked to the source's own part ('return box' after 'box.t = x' is one object). TestAlternativeResultFields,
         TestAlternativeResultWriteThrough. Opt-in gate PARTIALALT; PATRACE prints where it applies.
         */
        if (!NO_PARTIAL_ALT) {
            sources.forEach((recipient, set) -> {
                if (!recipient.equals(Util.primary(recipient))) return;
                batchEnds.remove(recipient);
                // A single created object is the object its parts are assigned in ('s = new Sorter(new ArrayList<>())':
                // 's ← oc:15-20, s.keys ← oc:15-31'); among several sources (a callee's 'return EMPTY' and
                // 'return new Regular(e)', 'r ← X.EMPTY, r ← oc:13-20, r.array ← 0:e') it is one of the values.
                if (set.size() == 1 && set.iterator().next() instanceof ObjectCreationVariable) return;
                // nor with a value made in this statement (a constructor or call result): its parts are the ones
                // assigned ('newEntry = c ? (ImmutableEntry) entry : new ImmutableEntry(element, count)' gives
                // 'newEntry.element ← element'; TestNullGraph countedFillGuava)
                if (set.stream().anyMatch(v -> v instanceof IntermediateVariable)) return;
                Set<Variable> sourcesOf = set;
                List<Variable> parts = new ArrayList<>();
                boolean fromElsewhere = false;
                Set<Variable> ends = new HashSet<>();
                for (Link link : statementLinks) {
                    Variable from = link.from();
                    Variable to = link.to();
                    if (to instanceof MarkerVariable || !Util.isPartOf(recipient, Util.primary(from) == null ? from
                            : Util.primary(from)) || !recipient.equals(Util.primary(from))) continue;
                    Variable toPrimary = Util.primary(to);
                    if (toPrimary == null || recipient.equals(toPrimary)) continue;
                    ends.add(toPrimary);
                    if (!from.equals(recipient) && link.linkNature().isAssignedFrom()
                        && !Util.virtual(from) && !Util.virtual(to)) {
                        parts.add(from);
                        if (sourcesOf.stream().noneMatch(src -> Util.isPartOf(src, to))) fromElsewhere = true;
                    }
                }
                if (!fromElsewhere) return;
                // a part linked to the source's own part as well is the source's: 'return box' after 'box.t = x'
                // gives 'rv ← 0:box, rv.t ← 1:x, rv.t ← 0:box.t', one object (TestLinkMethodCall writeReturn)
                {
                    for (Variable part : parts) {
                        boolean linkedToSourcePart = false;
                        for (Link link : statementLinks) {
                            if (link.from().equals(part) && !sourcesOf.contains(link.to())
                                && sourcesOf.stream().anyMatch(src -> Util.isPartOf(src, link.to()))) {
                                linkedToSourcePart = true;
                                break;
                            }
                        }
                        if (linkedToSourcePart) return;
                    }
                }
                if (Gate.isSet("PATRACE")) {
                    var inMethod = io.codelaser.maddi.modification.link.impl.LinkComputerImpl.currentMethod();
                    System.out.println("PATRACE " + (inMethod == null ? "?" : inMethod.fullyQualifiedName()) + " "
                                       + recipient + " <- " + set + " parts " + parts + " ends " + ends
                                       + " mv " + multiValued.contains(recipient));
                }
                multiValued.add(recipient);
                multiValued.addAll(parts);
                batchEnds.put(recipient, ends);
                batchRecipients.add(recipient);
            });
        }
        /*
         Experiment IMPORTNOGROUP (#158): a callee summary's '←' says what MAY be assigned, the union over the callee's
         branches; an alias group says what MUST be the same object. A recipient the statement does not assign itself
         (a call result '$rv', a path from it, or a field the statement's code does not write -- 'a.delegate' after
         'a = authenticate2(..)') received its sources from a summary or a composition, so it takes them as plain edges
         and joins no group. Jenkins' authenticate2 exported 'ret.delegate ← ACL.SYSTEM' with its other alternative on
         another path; the caller grouped 'a.delegate ≡ ACL.SYSTEM', and the BasicHeaderAuthenticator and
         QueueItemAuthenticator call cycles rang under LATESTWINSCOUNTS. Whole locals, the return value and the targets
         of the statement's own assignments keep their groups. Retried with alternatives off over the work ceiling.
         */
        if (IMPORT_NO_GROUP) {
            for (Link link : statementLinks) {
                Variable r = link.from();
                if (link.linkNature().isAssignedFrom() && !(link.to() instanceof MarkerVariable)
                    && !Util.virtual(r) && !Util.virtual(link.to()) && !Util.isPartOf(r, link.to())) {
                    Variable primary = Util.primary(r);
                    boolean imported = primary instanceof IntermediateVariable
                                       || !r.equals(primary) && !assigned.contains(r);
                    if (imported) multiValued.add(r);
                }
            }
        }
        // ALTCENSUS (notes, decisions 29 to 31): every recipient of several values in one statement, and whether it
        // took them as alternatives or kept a group, and why. One line each; a script counts the distinct lines.
        if (ALT_CENSUS) {
            Map<Variable, Set<Variable>> all = new LinkedHashMap<>();
            for (Link link : statementLinks) {
                if (link.linkNature().isAssignedFrom() && !(link.to() instanceof MarkerVariable)
                    && !Util.virtual(link.from()) && !Util.virtual(link.to())
                    && !Util.isPartOf(link.from(), link.to())) {
                    all.computeIfAbsent(link.from(), _ -> new LinkedHashSet<>()).add(link.to());
                }
            }
            all.forEach((recipient, set) -> {
                Set<Variable> values = set.stream().map(find).collect(Collectors.toCollection(LinkedHashSet::new));
                if (values.size() < 2) return;
                boolean whole = recipient.equals(Util.primary(recipient));
                String verdict = multiValued.contains(recipient) ? "alternatives"
                        : !whole && !sources.containsKey(recipient) ? "group: a field"
                        : recipient.parameterizedType() != null
                          && recipient.parameterizedType().isPrimitiveStringClass() ? "group: primitive or string"
                        : set.stream().allMatch(v -> v instanceof ObjectCreationVariable) ? "group: all created"
                        : "group: shared alternative";
                String kind = Util.primary(recipient) instanceof ReturnVariable ? "return"
                        : Util.primary(recipient) instanceof IntermediateVariable ? "call result" : "other";
                System.out.println("ALTCENSUS\t" + verdict + "\t" + kind + "\t" + values.size() + "\t"
                                   + recipient + " <- " + set);
            });
        }
        // LINKTRACE (#158): every recipient of several sources, and what the guard decided for it
        if (IncrementalFixpointEngine.TRACE) {
            sources.forEach((recipient, set) -> {
                if (set.size() < 2) {
                    IncrementalFixpointEngine.lt("altsources " + recipient + " ← " + set + " : single");
                    return;
                }
                Set<Variable> values = set.stream().map(find).collect(Collectors.toCollection(LinkedHashSet::new));
                String verdict = multiValued.contains(recipient) ? "alternatives"
                        : values.size() < 2 ? "one value " + values
                        : !candidates.containsKey(recipient) ? "moot"
                        : "shared alternative " + values.stream().filter(v -> uses.get(v) > 1).toList();
                IncrementalFixpointEngine.lt("altsources " + recipient + " ← " + set + " : " + verdict);
            });
        }
        if (!multiValued.isEmpty()) alternativesMarked(multiValued.size());
    }

    static void alternativesMarked(int recipients) {
        ALT_MARKS.addAndGet(recipients);
        ALT_SOURCES_USED.set(true);
        if (DEGRADE_ON_ALT_SOURCES_FOR_TESTING) {
            throw new DegradedAnalysisException(DegradedAnalysisException.Reason.WORK_CEILING);
        }
    }

    /*
     Alternatives whose grouping claims nothing the method can observe keep their group (CodeLaser/maddi-mod#89):
     - a value without identity: 'type = getType(c)', one of CodeConstants' ints; 'wildcard = switch (..) { case '*' ->
       WILDCARD_UNBOUND; .. }'. As plain edges each constant became a source of its own, and the summaries of
       fernflower's VarType.getType and getMinTypeInFamily changed for nothing. Gate NOALTPRIMITIVE.
     - sources that are all objects created by a callee: 'descriptor.superclass = GenericType.parse(superCl)', whose
       summary returns one of four 'new GenericType(..)' (oc:122, oc:126, oc:129, oc:133). No variable of this method is
       among them, so the group aliases nothing here; as plain edges the result's fields went from '≺ oc' (field of)
       to '≈ oc' (shares fields with), both ways, and StructClass.create, two calls up, grew past the work ceiling.
       Gate NOALTFRESH.
     Public for TestAlternativeSources.
     */
    public static boolean aliasingIsMoot(Variable recipient, Set<Variable> sources) {
        if (!NO_ALT_PRIMITIVE && !PRIMITIVE_LEAF && isValueWithoutIdentity(recipient)) return true;
        return !NO_ALT_FRESH && sources.stream().allMatch(v -> v instanceof ObjectCreationVariable);
    }

    private static final boolean NO_ALT_PRIMITIVE = Gate.isSet("NOALTPRIMITIVE");

    /*
     Experiment PRIMITIVELEAF: a value without identity (a primitive, a String, a Class) is never the middle of a
     composition, and in exchange the first exception of aliasingIsMoot goes: 'int k = c ? index : from' is two plain
     edges, as for any other type. The group the exception kept depends on which of the two assignments is entered
     first (TestPrimitiveAlternativesEdgeOrder, from fernflower's MethodDescriptor.parseDescriptor), and it claims
     'k ≡ from'. Plain edges alone are order independent but compose: every constant and every local that reached
     'index' or 'from' reaches 'k' (4 pairs become 18). With the value as a leaf the closure stays the edges that
     were written: 'k ← index' holds, 'k ← $_ce1' through 'index' is not derived.
     PRIMITIVELEAF=primitive restricts the rule to true primitives.
     */
    public static final boolean PRIMITIVE_LEAF = Gate.isSet("PRIMITIVELEAF");
    private static final boolean PRIMITIVE_LEAF_STRICT = "primitive".equals(Gate.get("PRIMITIVELEAF"));

    public static boolean isValueWithoutIdentity(Variable v) {
        ParameterizedType pt = v.parameterizedType();
        if (pt == null) return false;
        if (PRIMITIVE_LEAF_STRICT) return pt.isPrimitiveExcludingVoid();
        return pt.isPrimitiveStringClass();
    }
    private static final boolean NO_ALT_FRESH = Gate.isSet("NOALTFRESH");

    /*
     CodeLaser/maddi-mod#158, on by default since 2026-12-01 (opt-out KEEPCONSTFACES; it was the experiment gate
     CONSTNOFACES): no edge with an end that is a face of a
     constant marker ('$_ce0.§$s', '$_ce2.names') enters the graph. A constant (null, a string, a number) has no fields
     the analysis tracks, and one marker stands for the constant at every place it reaches. Such faces are made where
     a callee's summary is applied with a literal argument ('copyInto(dst, null)' gives 'dst.§$s ~ $_ce0.§$s') and
     by the expansion mirroring a variable's fields onto the constant it was assigned; every variable that touched the
     constant then links to them (guava SubtypeTester.isSubtype: 571 of the 1,254 links of 'returnType', the method
     over the work ceiling). The edge to the bare marker stays.
     */
    // settable for tests
    public static boolean CONST_NO_FACES = !Gate.isSet("KEEPCONSTFACES");

    public static boolean isFaceOfConstant(Variable v) {
        Variable primary = Util.primary(v);
        return primary instanceof MarkerVariable mv && mv.isConstant() && !primary.equals(v);
    }

    private static final boolean NO_SELF_REKEY = Gate.isSet("NOSELFREKEY");

    // SVTRACE=<part of a method's name>: what each assignment does to the groups of shared variables
    private static final String SV_TRACE = Gate.get("SVTRACE");
    public static final boolean RV_PLAIN = Gate.isSet("RVPLAIN");
    private static final boolean JOIN_RENAME = Gate.isSet("JOINRENAME");

    // RVPLAIN: the members of the groups of 'rep's members that are spelled through such a member ('s.keys' in a
    // group of its own, 's' a member of 'rep'), each with the member it goes through
    List<Variable[]> groupedFieldsOf(Variable rep) {
        List<Variable[]> result = new ArrayList<>();
        for (Variable m : rep instanceof SharedVariable sv ? sv.variables() : Set.of(rep)) {
            for (Variable g : sharedVariables.membersRootedAt(m)) {
                if (!g.equals(m)) result.add(new Variable[]{m, g});
            }
        }
        return result;
    }

    private void svTrace(String what, Variable from, Variable to) {
        if (SV_TRACE == null || SV_TRACE.isEmpty()) return;
        var m = io.codelaser.maddi.modification.link.impl.LinkComputerImpl.currentMethod();
        if (m != null && m.fullyQualifiedName().contains(SV_TRACE)) {
            System.out.println("SVTRACE " + from + " <- " + to + ": " + what);
        }
    }

    boolean mergeEdgeBi(Variable from, LinkNature linkNature, Variable to, String statementIndex) {
        boolean change = mergeEdgeBi0(from, linkNature, to, statementIndex);
        if (SharedVariables.SLOT_CONGRUENCE && !NOSV && linkNature.isAssignedFrom()) {
            SharedVariable group = sharedVariables.groupOf(from);
            if (group == null) group = sharedVariables.groupOf(to);
            if (group != null) change |= mergeSplitSlots(group, statementIndex);
        }
        return change;
    }

    // SLOTCONGRUENCE, see SharedVariables.mergeSplitSlot: until no slot of the group, or of a group that a merge
    // made, is spelled in two groups. Ends: every round takes one group away.
    private boolean mergeSplitSlots(SharedVariable start, String statementIndex) {
        java.util.ArrayDeque<SharedVariable> todo = new java.util.ArrayDeque<>();
        todo.add(start);
        boolean change = false;
        while (!todo.isEmpty()) {
            SharedVariable group = todo.peek();
            SharedVariable stays = sharedVariables.mergeSplitSlot(group);
            if (stays == null) {
                todo.poll();
                continue;
            }
            SharedVariable goes = sharedVariables.consumeLastMergedAway();
            change = true;
            clearRepExpansionCache();
            touchVariable(stays);
            touchAll(stays.variables());
            touchVariable(goes);
            Set<Variable> inGraph = isKnownInGraph(goes);
            if (!inGraph.isEmpty()) transformToSharedVariable(goes, inGraph, stays, statementIndex);
            todo.remove(goes);
            if (!todo.contains(stays)) todo.add(stays);
        }
        if (SharedVariables.slotCanon()) {
            // a vertex spelled through a representative ('$__sv_x.f') whose slot is a member of a group: onto
            // that group's representative, as a member's vertex is
            for (int round = 0; round < 10_000; round++) {
                Map<Variable, SharedVariable> index = sharedVariables.slotIndex();
                Variable stale = null;
                SharedVariable group = null;
                for (Variable v : engine.vertices().stream()
                        .sorted(Comparator.comparing(Variable::fullyQualifiedName)).toList()) {
                    group = sharedVariables.groupOfVertexSlot(v, index);
                    if (group != null) {
                        stale = v;
                        break;
                    }
                }
                if (stale == null) break;
                clearRepExpansionCache();
                touchVariable(group);
                transformToSharedVariable(stale, isKnownInGraph(stale), group, statementIndex);
                change = true;
            }
        }
        return change;
    }

    private boolean mergeEdgeBi0(Variable from, LinkNature linkNature, Variable to, String statementIndex) {
        if (CONST_NO_FACES && (isFaceOfConstant(from) || isFaceOfConstant(to))) return false;
        if (Gate.isSet("TRACEVAR")
            && (from.toString().contains(Gate.get("TRACEVAR")) || to.toString().contains(Gate.get("TRACEVAR")))) {
            var inMethod = io.codelaser.maddi.modification.link.impl.LinkComputerImpl.currentMethod();
            System.out.println("TRACE mergeEdgeBi " + statementIndex + ": " + from + " " + linkNature + " " + to
                               + "   in " + (inMethod == null ? "?" : inMethod.fullyQualifiedName()));
        }
        // boundary filter for the Options.objectGraphLinks label cut: PRODUCTION excludes ∩/≤/≥ from the
        // engine entirely, but some emitters produce them unconditionally (MakeGraph's slice ≤ base edge,
        // 'mapRight.§tts[-1] ≤ mapRight.§tts') — drop them here instead of tripping the engine's assert
        if (!engine.isValid(linkNature)) {
            return false;
        }
        if (from.equals(to)) {
            if (linkNature.isAssignedFrom()) svTrace("both ends the same variable", from, to);
            // 'x ← x' says nothing, and adds no vertex: one added here under the variable's own name stayed beside
            // the group the variable was already in, and one under the name it is written as stayed when that name
            // changed (a field of a group that joins a group of its own). Which, by the order of the edges (notes
            // section 38). Gate SELFVERTEX: the vertex, as before.
            return SELF_VERTEX && engine.addVertex(from);
        }
        if (invalidEdge(from, linkNature, to)) {
            if (linkNature.isAssignedFrom()) svTrace("invalid edge", from, to);
            return false;
        }
        if (linkNature.isIdenticalTo() && Util.isVirtualModification(from)) {
            boolean change = isAlternativePair(from, to)
                    ? virtualModificationIdenticals.addPair(from, linkNature, to)
                    : virtualModificationIdenticals.add(from, linkNature, to);
            // a VMI change never touches the engine, so record it here; the merged group's members all
            // gain each other's §m knowledge
            touchVariable(from);
            touchVariable(to);
            virtualModificationIdenticals.groupsOfMember(from).forEach(g -> touchAll(g.members()));
            virtualModificationIdenticals.groupsOfMember(to).forEach(g -> touchAll(g.members()));
            return change;
        }
        // only collapse whole-object assignment aliases; a hidden-content virtual field ('x ← optional.§x' — x is a
        // copy of the content, not an alias of the container) stays a first-class edge so 'x ← optional.§x' survives.
        if (!NOSV && linkNature.isAssignedFrom() && !(to instanceof MarkerVariable)
            && !Util.virtual(from) && !Util.virtual(to)) {
            // eager: capture both sides' current groups AND reps before any membership mutation below
            // (the rep vertex carries the group's facts; see clear())
            clearRepExpansionCache();
            touchVariable(from);
            touchVariable(to);
            Variable oldRepFrom = sharedVariables.translateForward(from);
            if (oldRepFrom != from) touchVariable(oldRepFrom);
            Variable oldRepTo = sharedVariables.translateForward(to);
            if (oldRepTo != to) touchVariable(oldRepTo);
            touchAll(sharedVariables.allShared(from));
            touchAll(sharedVariables.allShared(to));
            boolean fromInGroups = sharedVariables.isKnown(from);
            if (RV_PLAIN && Util.primary(from) instanceof ReturnVariable) {
                // experiment RVPLAIN (notes section 38): a return variable holds one of the values of the
                // method's returns, it is none of them. In a group with each ('return new A(c)' .. 'return new
                // B(c)': one group [oc:1, oc:2, rv]) the group says two created objects are one.
                svTrace("return value: plain edge", from, to);
                Variable tFromR = sharedVariables.translateForward(from);
                Variable tToR = sharedVariables.translateForward(to);
                if (tFromR.equals(tToR)) return engine.addVertex(tFromR);
                return engine.addSymmetricEdge(tFromR, tToR, linkNature, statementIndex) > 0;
            }
            if (decidedThisBatch.contains(from)) {
                // decided for the whole batch (beforeGroupForming)
                if (plainThisBatch.contains(from)) {
                    svTrace("source assigned anew: plain edge (batch)", from, to);
                    Variable tFromR = sharedVariables.translateForward(from);
                    Variable tToR = sharedVariables.translateForward(to);
                    if (tFromR.equals(tToR)) return engine.addVertex(tFromR);
                    return engine.addSymmetricEdge(tFromR, tToR, linkNature, statementIndex) > 0;
                }
            } else if (fromInGroups && !(from instanceof ReturnVariable)
                && sharedVariables.isReassignment(from, statementIndex)) {
                // genuine reassignment ('from' was assigned at an earlier statement, now assigned again): drop its
                // old group membership. A second value assigned in the SAME statement (multi-valued 'm = cond ? a : b'
                // -> 'm ← a' and 'm ← b') is NOT a reassignment; keep 'from' so both sources join one group.
                // A ReturnVariable is exempt: a second 'return' statement is a merge over paths, not a
                // reassignment — removing it abandons the group rep carrying the first path's knowledge.
                svTrace("reassignment: leaves its group", from, to);
                sharedVariables.remove(from);
                // TODO what with fromInGraph?
            } else if (!NO_SRC_EVICT && fromInGroups && sharedVariables.isSourceAtOtherStatement(from, statementIndex)
                       && !(from instanceof ParameterInfo)
                       && !sharedVariables.groupHoldsReturnValue(from)) {
                // a source is assigned a new value: the group keeps the old one. The rep edge below made every
                // other member hold the new value as well ('x = h.next; h.next = y; return x' read '← 1:y', and
                // guava's 'bucketHead = hashTable[b]; .. hashTable[b] = newEntry' made bucketHead the new entry,
                // CodeLaser/maddi-mod#77). Only a return value accumulates: it is assigned on several paths. A
                // parameter keeps the rep edge for now: evicted, its new value ('0:p ← 1:y') would read as the
                // caller's.
                svTrace("source assigned anew: evicted", from, to);
                sharedVariables.evictSource(from);
            } else if (!Gate.isSet("NORSRC")
                       && fromInGroups && sharedVariables.isSourceAtOtherStatement(from, statementIndex)) {
                // 'from' was a pure SOURCE in its group ('method ← 1:num' at an earlier statement) and is now
                // being assigned ('num = amb'): its past source-participation stays valid for the OLD value, but
                // the new value must not join the group as an alias. Keep the edge as a plain graph edge onto the
                // rep: extraction then yields both 'method ← 1:num' (intra-group) and 'method ← 0:amb' (rep edge).
                svTrace("source assigned anew: plain edge", from, to);
                Variable tFromR = sharedVariables.translateForward(from);
                Variable tToR = sharedVariables.translateForward(to);
                if (tFromR.equals(tToR)) return engine.addVertex(tFromR);
                return engine.addSymmetricEdge(tFromR, tToR, linkNature, statementIndex) > 0;
            }
            if (takesValuesAsAlternatives(from, to)) {
                svTrace("multi-valued: plain edge", from, to);
                // one of several values assigned in this statement: a plain edge onto the source's rep, no group
                // (see markMultiValuedRecipients)
                Variable tFromR = sharedVariables.translateForward(from);
                Variable tToR = sharedVariables.translateForward(to);
                if (tFromR.equals(tToR)) return engine.addVertex(tFromR);
                return engine.addSymmetricEdge(tFromR, tToR, linkNature, statementIndex) > 0;
            }
            if (sharedVariables.wouldHoldOwnElement(from, to)) {
                svTrace("own element: plain edge", from, to);
                // an object and its own element in one group: a plain edge onto the reps, no group (see there)
                Variable tFromR = sharedVariables.translateForward(from);
                Variable tToR = sharedVariables.translateForward(to);
                if (tFromR.equals(tToR)) return engine.addVertex(tFromR);
                return engine.addSymmetricEdge(tFromR, tToR, linkNature, statementIndex) > 0;
            }
            SharedVariable sv = sharedVariables.isAssignedFrom(from, to, statementIndex);
            SharedVariable mergedAway = sharedVariables.consumeLastMergedAway();
            svTrace(sv == null ? "same group already" : mergedAway != null ? "two groups merge into " + sv.simpleName()
                    + ", away " + mergedAway.simpleName() : "group " + sv.simpleName() + " " + sv.variables().stream()
                    .map(Variable::simpleName).sorted().toList(), from, to);
            if (sv != null) {
                touchVariable(sv);
                touchAll(sv.variables());
            }
            if (mergedAway != null) {
                touchVariable(mergedAway);
                touchAll(mergedAway.variables());
            }
            rekeyFaces(statementIndex);
            if (mergedAway != null && sv != null) {
                // two existing groups were bridged: re-key the discarded rep's graph vertices onto the survivor
                Set<Variable> inGraph = isKnownInGraph(mergedAway);
                if (!inGraph.isEmpty()) {
                    transformToSharedVariable(mergedAway, inGraph, sv, statementIndex);
                }
                // GROUPTYPEMIN: a variable joined and took the group under a representative of its own type; its
                // own vertices are re-keyed below, as for any joining variable
                if (!sharedVariables.consumeMemberStillToRekey()) return true;
            }
            Set<Variable> fromInGraph = isKnownInGraph(from);
            Set<Variable> toInGraph = isKnownInGraph(to);
            if (sv == null) {
                // both sides are already direct members of the same group. Residual vertices spelled through a
                // member (faces added by statements AFTER it joined — e.g. the summary import of a later
                // 'v = wrap(v)' call in a reassignment-through-wrapper chain, timefold
                // ValueSelectorFactory.buildValueSelector) are legal on real code; re-key them onto the rep,
                // exactly as the sv != null path below does. (Historically an assert: "should already have been
                // removed" — the no-residue assumption only holds on the suite's simpler shapes.)
                SharedVariable group = sharedVariables.groupOf(from) != null
                        ? sharedVariables.groupOf(from) : sharedVariables.groupOf(to);
                if (group == null) return false;
                boolean change = false;
                // a side that IS the rep ('$__sv_a[0]', the rep made for 'a[0]', is also element 0 of the rep of
                // 'a': a member of its own group) is no residue: re-keying it onto itself changes nothing, and
                // reporting a change made the expansion mirror the same edge every round until its guard
                // (Guava ImmutableList.copyOf, Maps.indexMap; #175). Gate NOSELFREKEY: the change of before.
                if (!fromInGraph.isEmpty() && (NO_SELF_REKEY || !from.equals(group))) {
                    transformToSharedVariable(from, fromInGraph, group, statementIndex);
                    change = true;
                }
                Set<Variable> toResidue = isKnownInGraph(to);
                if (!toResidue.isEmpty() && (NO_SELF_REKEY || !to.equals(group))) {
                    transformToSharedVariable(to, toResidue, group, statementIndex);
                    change = true;
                }
                return change;
            }
            if (!fromInGraph.isEmpty()) {
                transformToSharedVariable(from, fromInGraph, sv, statementIndex);
            }
            // re-key the to-side as well (recomputed: the from-pass may already have consumed shared vertices).
            // Removing just the bare 'to' vertex instead left its scope-descendants ('to.§$$s' with its edges)
            // orphaned in the graph — the next edge on the same pair then hit the sv==null assert — and silently
            // deleted the to-side knowledge instead of re-keying it onto the rep.
            Set<Variable> toInGraphAfter = isKnownInGraph(to);
            if (!toInGraphAfter.isEmpty()) {
                transformToSharedVariable(to, toInGraphAfter, sv, statementIndex);
            }
            return true;
        }
        Variable tFrom = sharedVariables.translateForward(from);
        Variable tTo = sharedVariables.translateForward(to);
        if (tFrom.equals(tTo)) {
            // distinct 'from' and 'to' both translate to the same shared-variable representative (they are in one
            // assignment group): the edge would be a self-loop, which the engine forbids (Fact asserts
            // source != target). Nothing to link; just make sure the vertex exists. Mirrors the from.equals(to)
            // guard at the top of this method, now applied after translateForward.
            // With loops (section 35) what the edge says beyond the assignment stays, on the vertex.
            return engine.addSelfEdge(tFrom, linkNature);
        }
        return engine.addSymmetricEdge(tFrom, tTo, linkNature, statementIndex) > 0;
    }

    // see SharedVariables.consumeFacesToRekey
    private void rekeyFaces(String statementIndex) {
        for (Variable face : sharedVariables.consumeFacesToRekey()) {
            SharedVariable group = sharedVariables.groupOf(face);
            if (group == null || face.equals(group)) continue;
            Set<Variable> inGraph = isKnownInGraph(face);
            if (inGraph.isEmpty()) continue;
            touchVariable(face);
            touchVariable(group);
            transformToSharedVariable(face, inGraph, group, statementIndex);
        }
    }

    private Set<Variable> isKnownInGraph(Variable variable) {
        // COPY, not view: every caller removes these vertices from the engine (clear,
        // transformToSharedVariable), which mutates the underlying index set via the listener.
        // LinkedHashSet keeps engine-insertion order (deterministic), like the view.
        return Collections.unmodifiableSet(new LinkedHashSet<>(verticesPartOf(variable)));
    }


    /*
     CodeLaser/maddi-mod#228: the engine's edges are a view, and the vertices are removed before their edges are added
     again under the representative. An edge between two of the removed vertices was gone from the view by then: the
     owner and its own face ('$__c0 ≻ $__c0.§es') came back as a representative without its face's spine, and
     'es.§es ⊇ $__sv.§es' reached nothing the representative is an element of ('byKey.put(k, new ArrayList<>(es))'
     with object creations tracked: the parameter independent of the map). A copy, taken before the removal.
     Gate NOREKEYCOPY: the view.
     */
    private static final boolean NO_REKEY_COPY = Gate.isSet("NOREKEYCOPY");

    private Iterable<Map.Entry<Variable, LinkNature>> edgesNow(Variable v) {
        Iterable<Map.Entry<Variable, LinkNature>> view = engine.edges(v);
        if (NO_REKEY_COPY) return view;
        List<Map.Entry<Variable, LinkNature>> copy = new ArrayList<>();
        for (Map.Entry<Variable, LinkNature> e : view) copy.add(Map.entry(e.getKey(), e.getValue()));
        return copy;
    }

    private void transformToSharedVariable(Variable variable,
                                           Set<Variable> variablesInGraph,
                                           SharedVariable sharedVariable,
                                           String statementIndex) {
        // FQN-sorted, NOT set-iteration order: variablesInGraph is an unmodifiable set (per-JVM SALTED
        // iteration), and the loop below re-adds each member's edges to the engine in this order — seed
        // order decides which derivation paths fire first (see IncrementalFixpointEngine.addSymmetricEdge)
        var forwardLinksList = variablesInGraph
                .stream()
                .sorted(Comparator.comparing(Variable::fullyQualifiedName).thenComparing(CanonicalVirtuals.TIE_BREAK))
                .map(v -> new AbstractMap.SimpleEntry<>(v, edgesNow(v)))
                .toList();
        if (io.codelaser.maddi.modification.link.impl.LinkNatureImpl.COMBO_LABELS) {
            // a rename of the vertices, see IncrementalFixpointEngine.renameVertices
            Map<Variable, Variable> rename = new LinkedHashMap<>();
            for (var entry : forwardLinksList) {
                VariableTranslationMap vtm = new VariableTranslationMap(runtime);
                vtm.put(variable, sharedVariable);
                rename.put(entry.getKey(), vtm.translateVariableRecursively(entry.getKey()));
            }
            engine.renameVertices(rename, statementIndex);
            engine.addVertex(sharedVariable);
            return;
        }
        engine.removeVertices(variablesInGraph);
        engine.addVertex(sharedVariable);
        for (Map.Entry<Variable, Iterable<Map.Entry<Variable, LinkNature>>> forwardLinks : forwardLinksList) {
            VariableTranslationMap vtm = new VariableTranslationMap(runtime);
            vtm.put(variable, sharedVariable);
            Variable newFrom = vtm.translateVariableRecursively(forwardLinks.getKey());
            for (Map.Entry<Variable, LinkNature> link : forwardLinks.getValue()) {
                // translate BOTH endpoints: an edge between two members of the group (e.g. the owner ≻ own-virtual-
                // field spine 'target ≻ target.§is') must be re-keyed on both sides ('$__sv ≻ $__sv.§is'); leaving
                // the to-side untranslated resurrects the removed member vertex and produces a half-translated edge
                // ('$__sv ≻ target.§is') that invalidEdge then rightly drops — severing the spine at every collapse.
                Variable newTo = Gate.isSet("NOBOTH") ? link.getKey()
                        : vtm.translateVariableRecursively(link.getKey());
                // re-homing a member's edges onto the shared representative can make the source coincide with the
                // target (the edge pointed at another member of the same group); skip the resulting self-loop,
                // which the engine forbids (Fact asserts source != target).
                if (newFrom.equals(newTo)) continue;
                if (Gate.isSet("TRACEVAR")
                    && (newFrom.toString().contains(Gate.get("TRACEVAR"))
                        || newTo.toString().contains(Gate.get("TRACEVAR")))) {
                    System.out.println("TRACE transform " + variable + "->" + sharedVariable + " re-add: "
                                       + newFrom + " " + link.getValue() + " " + newTo);
                }
                engine.addSymmetricEdge(newFrom, newTo, link.getValue(), statementIndex);
            }
        }
        engine.recompute(Set.of(sharedVariable), statementIndex, _ -> true);
    }

    public Variable translateForward(Variable variable) {
        return sharedVariables.translateForward(variable);
    }

    // The inverse of translateForward for extraction: expand a graph vertex whose scope chain contains a
    // shared-variable rep back to its member forms (a rep as the whole vertex, or nested in a field scope such
    // as '$__sv_list1.§$s'). Mirrors WriteLinksAndModification.iterateOverShared. A vertex with no rep maps to
    // itself.
    public Stream<Variable> expandRepToMembers(Variable variable) {
        if (NO_REP_MEMO) return computeRepExpansion(variable);
        return cachedRepExpansion(variable).stream();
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
    private static final String EXPAND_OWNER = io.codelaser.maddi.modification.link.impl.Gate.get("EXPANDOWNER");

    private io.codelaser.maddi.cst.api.info.FieldInfo expandedField(io.codelaser.maddi.cst.api.info.FieldInfo field, Variable scope) {
        if ("none".equals(EXPAND_OWNER)) return field;
        if (!"all".equals(EXPAND_OWNER) && Util.virtual(field)) return field;
        return CanonicalVirtuals.reowned(runtime, field, VariableTranslationMap.owner(runtime, scope.parameterizedType()));
    }

    private Variable expandedReference(FieldReference fr, Variable scope) {
        var ownContent = CanonicalVirtuals.ownContent(runtime, fr.fieldInfo(), scope.parameterizedType());
        if (ownContent != null) {
            return runtime.newFieldReference(ownContent, runtime.newVariableExpression(scope), ownContent.type());
        }
        return runtime.newFieldReference(expandedField(fr.fieldInfo(), scope),
                runtime.newVariableExpression(scope), fr.parameterizedType());
    }

    private Stream<Variable> computeRepExpansion(Variable variable) {
        if (variable instanceof SharedVariable sv) {
            return SharedVariables.expandFaces(sv, this::expandRepToMembers);
        }
        if (variable instanceof FieldReference fr && fr.scopeVariable() != null) {
            return expandRepToMembers(fr.scopeVariable())
                    .map(scope -> scope.equals(fr.scopeVariable())
                            ? fr
                            : expandedReference(fr, scope));
        }
        if (variable instanceof DependentVariable dv && dv.arrayVariable() != null) {
            // an array-indexed rep, e.g. '$__sv_g[0]' -> 'g[0]'; rebuild the access on the expanded array member.
            // keep the original element type: a member may be statically Object-typed (a downcast slot such as
            // 'ld.variables[1]' grouped with 'float[][] matrix'), where recomputing via copyWithOneFewerArrays fails.
            return expandDependent(runtime, dv, this::expandRepToMembers);
        }
        return Stream.of(variable);
    }

    /*
     A dependent variable with a rep in its array base ('$__sv_g[0]') or in its INDEX ('this.names[$__sv_i]'): rebuilt
     on every member of each. The index case was missing: an index grouped with another variable (a loop counter
     read from 'ld.variables[2]' in a jfocus loop body) kept the rep, which reached a field's stored links and was
     refused by the writer (hibernate-core: 19 fields, 'ComponentType.propertyNullability[$__sv_i]'). Shared with
     WriteLinksAndModification.iterateOverShared.
     */
    // gate NOEXPANSIONBOUND: the unbounded expansion of before
    private static final long MAX_DEPENDENT_EXPANSION = io.codelaser.maddi.modification.link.impl.Gate
            .isSet("NOEXPANSIONBOUND") ? Long.MAX_VALUE : 1024;
    private static final java.util.concurrent.atomic.AtomicInteger EXPANSION_WARNINGS =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(Graph.class);

    public static Stream<Variable> expandDependent(Runtime runtime, DependentVariable dv,
                                                   Function<Variable, Stream<Variable>> expandBase) {
        // the index expanded as the base is: a rep as the whole index ('[$__sv_i]'), or deeper in it, at the root of a
        // field chain ('[$__sv_target.mapping.spaces]') or as the base of another access ('[$__sv_indexes[i]]')
        Variable index = dv.indexVariable();
        List<Variable> indices = null;
        if (index != null) {
            List<Variable> expandedIndex = expandBase.apply(index).toList();
            if (!expandedIndex.isEmpty() && !(expandedIndex.size() == 1 && expandedIndex.getFirst().equals(index))) {
                indices = expandedIndex;
            }
        }
        List<Variable> finalIndices = indices;
        List<Variable> arrays = expandBase.apply(dv.arrayVariable()).toList();
        long size = (long) arrays.size() * (finalIndices == null ? 1 : finalIndices.size());
        if (size > MAX_DEPENDENT_EXPANSION) {
            // every member of the base times every member of the index, again at each level of a nested access:
            // closed-core grew past 28 GB in one method. Keep the access unexpanded, as before the index case.
            if (EXPANSION_WARNINGS.getAndIncrement() < 20) {
                String s = dv.toString();
                LOGGER.warn("Dependent variable expansion bounded: {} array member(s) x {} index member(s) for {}",
                        arrays.size(), finalIndices == null ? 1 : finalIndices.size(),
                        s.length() > 200 ? s.substring(0, 200) + "..." : s);
            }
            return Stream.of(dv);
        }
        return arrays.stream().flatMap(arr -> {
            if (finalIndices == null) {
                return Stream.of(arr.equals(dv.arrayVariable()) ? dv
                        : runtime.newDependentVariable(runtime.newVariableExpression(arr), dv.indexExpression(),
                        dv.parameterizedType()));
            }
            return finalIndices.stream().map(ix -> runtime.newDependentVariable(runtime.newVariableExpression(arr),
                    runtime.newVariableExpression(ix), dv.parameterizedType()));
        });
    }

    // rebuild 'variable' with every occurrence of 'from' in its scope chain replaced by 'to'
    // (e.g. rehome(a.list1.§$s, a, $__sv_return) = $__sv_return.list1.§$s).
    public Variable rehome(Variable variable, Variable from, Variable to) {
        VariableTranslationMap vtm = new VariableTranslationMap(runtime);
        vtm.put(from, to);
        return vtm.translateVariableRecursively(variable);
    }

    public String printEquivalence(Function<Variable, String> variablePrinter) {
        return virtualModificationIdenticals.print(variablePrinter);
    }

    public String printShared(Function<Variable, String> variablePrinter) {
        return sharedVariables.print(variablePrinter);
    }


    /*
     STATEMENTORDER: the links of one statement enter the graph by label: equivalence first, then by strength
     (← and →, ...), and in the order they had within one label. Without it they enter by variable, and a weaker
     label of a pair can be composed before the stronger one of the same statement replaces it.
     */
    /*
     EDGEORDER=reverse: the links of one statement, and the mirrors of one expansion round, enter the graph in the
     reverse of their usual order. The closure must not depend on it (the order ratchet, notes section 29).
     */
    // EDGEORDER=links, =mirrors: one of the two only
    static final boolean EDGE_ORDER_LINKS = "reverse".equals(Gate.get("EDGEORDER")) || "links".equals(Gate.get("EDGEORDER"));
    static final boolean EDGE_ORDER_MIRRORS = "reverse".equals(Gate.get("EDGEORDER")) || "mirrors".equals(Gate.get("EDGEORDER"));

    // GROUPSFIRST (experiment, section 37): see LinkGraph.compute
    // decision 21: the default with COMBOLABELS; gate NOGROUPSFIRST to go back
    static final boolean GROUPS_FIRST = Gate.isSet("GROUPSFIRST")
                                        || io.codelaser.maddi.modification.link.impl.LinkNatureImpl.COMBO_LABELS
                                           && !Gate.isSet("NOGROUPSFIRST");
    private static final boolean SELF_VERTEX = Gate.isSet("SELFVERTEX");
    static final boolean GROUPS_SORTED = "sorted".equals(Gate.get("GROUPSFIRST"));
    /*
     GROUPSFIRST=depth, =batch: among the group-forming assignments, those between shallower variables first
     ('array ← other' before 'array[0] ← other[0]'): a field or an element is written through the group of what
     it is a field or an element of, so that group has to be there first. Not an order by name.
     */
    static final boolean GROUPS_DEPTH = "depth".equals(Gate.get("GROUPSFIRST")) || "batch".equals(Gate.get("GROUPSFIRST"))
                                        || !Gate.isSet("GROUPSFIRST") && GROUPS_FIRST;

    // GONELOCALS: a local that has left scope is no member of a group any more, nor is a field of it; a member
    // that stays comes back as a vertex at the next join, where the alternatives do not agree on its group
    void forgetMembers(Set<Variable> locals) {
        for (Variable local : locals) {
            Set<Variable> members = new LinkedHashSet<>(sharedVariables.membersRootedAt(local));
            members.add(local);
            for (Variable m : members) {
                if (sharedVariables.isKnown(m)) {
                    touchAll(sharedVariables.allShared(m));
                    sharedVariables.remove(m);
                }
            }
        }
        clearRepExpansionCache();
    }

    static Variable root(Variable v) {
        Variable c = v;
        while (true) {
            Variable up = c instanceof DependentVariable dv ? dv.arrayVariable()
                    : c instanceof FieldReference fr ? fr.scopeVariable() : null;
            if (up == null) return c;
            c = up;
        }
    }

    static int depth(Variable v) {
        int d = 0;
        for (Variable c = v; c != null; d++) {
            c = c instanceof DependentVariable dv ? dv.arrayVariable()
                    : c instanceof FieldReference fr ? fr.scopeVariable() : null;
        }
        return d;
    }

    static <T> void shallowFirst(List<T> grouping, java.util.function.Function<T, Variable> from,
                                 java.util.function.Function<T, Variable> to) {
        grouping.sort(java.util.Comparator.comparingInt((T l) -> Math.max(depth(from.apply(l)), depth(to.apply(l)))));
    }

    // GROUPSFIRST=batch: and what an assigned variable does to its group decided once per batch
    // decision 22: the default with the rest; GROUPSFIRST=depth to go without
    static final boolean GROUPS_BATCH = "batch".equals(Gate.get("GROUPSFIRST")) || !Gate.isSet("GROUPSFIRST") && GROUPS_FIRST;

    /*
     GROUPSFIRST, step 2 (section 37): what an assigned variable does to the group it is in, read once for the
     whole batch against the groups as they are before it: it leaves (a reassignment), its group lets it go (a
     source assigned anew), or its assignments of this batch stay plain edges. mergeEdgeBi asked this of every
     assignment in turn, against what the one before had left.
     */
    private final Set<Variable> plainThisBatch = new HashSet<>();
    private final Set<Variable> decidedThisBatch = new HashSet<>();

    void beforeGroupForming(Collection<Variable> assigned, String statementIndex) {
        plainThisBatch.clear();
        decidedThisBatch.clear();
        for (Variable from : assigned) {
            if (!decidedThisBatch.add(from)) continue;
            boolean fromInGroups = sharedVariables.isKnown(from);
            if (!fromInGroups) continue;
            boolean leaves = !(from instanceof ReturnVariable) && sharedVariables.isReassignment(from, statementIndex);
            boolean source = sharedVariables.isSourceAtOtherStatement(from, statementIndex);
            boolean evicted = !leaves && !NO_SRC_EVICT && source && !(from instanceof ParameterInfo)
                              && !sharedVariables.groupHoldsReturnValue(from);
            if (leaves || evicted) {
                clearRepExpansionCache();
                touchVariable(from);
                Variable oldRep = sharedVariables.translateForward(from);
                if (oldRep != from) touchVariable(oldRep);
                touchAll(sharedVariables.allShared(from));
                svTrace(leaves ? "before the batch: leaves its group" : "before the batch: evicted", from, from);
                if (leaves) sharedVariables.remove(from);
                else sharedVariables.evictSource(from);
            } else if (!Gate.isSet("NORSRC") && source) {
                plainThisBatch.add(from);
            }
        }
    }

    void afterGroupForming() {
        plainThisBatch.clear();
        decidedThisBatch.clear();
    }

    // the test of mergeEdgeBi for an assignment that may collapse into a group, without the state of the groups
    boolean formsGroup(Variable from, LinkNature linkNature, Variable to) {
        return !NOSV && linkNature.isAssignedFrom() && !(to instanceof MarkerVariable)
               && !Util.virtual(from) && !Util.virtual(to) && !takesValuesAsAlternatives(from, to)
               && !(CONST_NO_FACES && (isFaceOfConstant(from) || isFaceOfConstant(to)));
    }

    static final boolean STATEMENT_ORDER = Gate.isSet("STATEMENTORDER");
    static final java.util.Comparator<LinkNature> STRONGEST_FIRST = java.util.Comparator
            .comparing((LinkNature ln) -> !ln.isIdenticalTo())
            .thenComparing(java.util.Comparator.reverseOrder());

    // STATEMENTORDER=pair: the order of the pairs stays; the links of one pair, in either direction, come
    // together at the pair's first link, strongest first. The order of the variables decides which one stands
    // for a group of shared variables, so it is not ours to change here.
    static final boolean STATEMENT_ORDER_PAIR = "pair".equals(Gate.get("STATEMENTORDER"));

    static <T> void statementOrder(List<T> links, java.util.function.Function<T, Variable> from,
                                   java.util.function.Function<T, Variable> to,
                                   java.util.function.Function<T, LinkNature> nature) {
        if (!STATEMENT_ORDER_PAIR) {
            links.sort(java.util.Comparator.comparing(nature, STRONGEST_FIRST));
            return;
        }
        Map<Set<Variable>, Integer> first = new HashMap<>();
        Map<Set<Variable>, Variable> firstFrom = new HashMap<>();
        Map<T, Integer> position = new java.util.IdentityHashMap<>();
        Map<T, LinkNature> oriented = new java.util.IdentityHashMap<>();
        for (T link : links) {
            Set<Variable> pair = Set.copyOf(List.of(from.apply(link), to.apply(link)));
            first.putIfAbsent(pair, first.size());
            firstFrom.putIfAbsent(pair, from.apply(link));
            position.put(link, first.get(pair));
            LinkNature ln = nature.apply(link);
            oriented.put(link, firstFrom.get(pair).equals(from.apply(link)) ? ln : ln.reverse());
        }
        links.sort(java.util.Comparator.comparing((T l) -> position.get(l))
                .thenComparing(oriented::get, STRONGEST_FIRST));
    }

    boolean simpleAddToGraph(Variable from, LinkNature linkNature, Variable to, String statementIndex) {
        return simpleAddToGraph(from, linkNature, to, statementIndex, false);
    }

    // a link of the statement's own evaluation (LinkGraph.compute): recorded as direct, see Link.derived()
    boolean addStatementLink(Variable from, LinkNature linkNature, Variable to, String statementIndex,
                             boolean mediated) {
        if (engine.isValid(linkNature) && !from.equals(to)) markDirect(from, linkNature, to);
        return simpleAddToGraph(from, linkNature, to, statementIndex, mediated);
    }

    boolean simpleAddToGraph(Variable from, LinkNature linkNature, Variable to, String statementIndex,
                             boolean mediated) {
        if (CONST_NO_FACES && (isFaceOfConstant(from) || isFaceOfConstant(to))) return false;
        if (mediated) markMediated(from, to);
        boolean change = mergeEdgeBi(from, linkNature, to, statementIndex);
        change |= addField(from, Util.primary(from), statementIndex);
        change |= addField(to, Util.primary(to), statementIndex);
        return change;
    }

    static Variable fieldScopeRoot(Variable v) {
        if (v instanceof FieldReference fr) {
            if (fr.scopeVariable() instanceof This) return v;
            if (fr.scopeVariable() != null) return fieldScopeRoot(fr.scopeVariable());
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
     Gate NOPRIMITIVESPINE (presence): the edge, as before.
     */
    private static final boolean NO_PRIMITIVE_SPINE = Gate.isSet("NOPRIMITIVESPINE");

    // experiment STRINGSPINEOFF (off; #189): a String field as a primitive one. It solves #189 at the source, and
    // loses links the suite asserts ('forIdx∩0:in.§es', an array of copies sharing the input's strings): not adopted
    private static final boolean STRING_SPINE_OFF = Gate.isSet("STRINGSPINEOFF");
    private static final boolean NO_SLICE_SPINE = Gate.isSet("NOSLICESPINE");

    private static boolean primitiveField(Variable v) {
        return !NO_PRIMITIVE_SPINE && v instanceof FieldReference fr && !Util.virtual(fr.fieldInfo())
               && fr.parameterizedType() != null && (fr.parameterizedType().isPrimitiveExcludingVoid()
                                                     || STRING_SPINE_OFF && fr.parameterizedType().arrays() == 0
                                                        && fr.parameterizedType().isJavaLangString());
    }

    boolean addField(Variable from, Variable primary, String statementIndex) {
        if (primary == null) return false; // defensive: 'f()[i]' is its own primary since #197
        if (primitiveField(from)) return false;
        // a slice of an own face ('inner.§<$$>s[-2]', a map's values): the face it is a slice of gets its spine,
        // 'inner ≻ inner.§<$$>s', as a list's face 'inner.§es' does. Without it, '1:v ∈ inner.§<$$>s[-2]' with
        // 'inner ∈ this.me.§<$$>s[-2]' never reached this.me: a value put into a map inside a map, or a list of maps,
        // kept no link to the field holding it, and the parameter read @Independent. Only a face directly on the
        // owner: one at the end of a chain of real fields ('method.varproc.names.§$$s[-1]') would join the owner to
        // the deep face past those fields, and the owner's own link to where it lives was lost to the face's
        // (TestCallResultElementModification). Gate NOSLICESPINE
        if (!NO_SLICE_SPINE && from instanceof DependentVariable dv && Util.isSlice(dv)
            && dv.arrayVariable() instanceof FieldReference face && Util.virtual(face.fieldInfo())
            && primary.equals(face.scopeVariable())) {
            return addField(face, primary, statementIndex);
        }
        if (!from.equals(primary) && !(primary instanceof This)
            && from instanceof FieldReference fr && primary.equals(fieldScopeRoot(from))) {
            // intermediate spine (gate NOSPINEI): a DEEP face 'entry.§xy.§x' also materializes the mid-level
            // chain 'entry ≻ entry.§xy ≻ entry.§xy.§x' — without the intermediate vertex the closure cannot
            // key facts on the mid-level face ('entry.§xy ≺ 0:optional', TestSupplier test7). The direct
            // 'entry ≻ entry.§xy.§x' fact still derives by ≻∘≻ composition.
            if (!Gate.isSet("NOSPINEI") && fr.scopeVariable() instanceof FieldReference parent
                && Util.virtual(from) && Util.virtual(parent.fieldInfo())) {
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

    public void recompute(Set<Variable> affected,
                          String statementIndex,
                          Predicate<Fact<Variable, LinkNature>> acceptRemoval) {
        if (tap != null) tap.recompute(affected, statementIndex, acceptRemoval);
        engine.recompute(affected, statementIndex, acceptRemoval);
    }

    /*
     An element at an index that goes out of scope ('for (int i = 0; ..; i++) a[i] = new Entry(in.get(i)); return a;')
     is dropped with its index, and so are its links: the returned array exported nothing about 'in'. Before the
     removal, each link of such an element to a variable that stays is lifted to the array through 'a[i] ∈ a', as the
     summary does for an element at a local index (LinkComputerImpl.liftLocallyIndexed). CodeLaser/maddi-mod#79.
     Gate NOSCOPELIFT.
     */
    private static final boolean NO_SCOPE_LIFT = Gate.isSet("NOSCOPELIFT");

    public void liftElementsLeavingScope(Set<Variable> toRemove, String statementIndex) {
        if (tap != null) tap.liftElementsLeavingScope(toRemove, statementIndex);
        if (NO_SCOPE_LIFT || toRemove.isEmpty()) return;
        List<Link> lifted = new ArrayList<>();
        Set<Variable> vertices = variables();
        for (Variable removed : toRemove) {
            if (!(removed instanceof DependentVariable dv) || dv.arrayVariable() == null || dv.indexVariable() == null
                || !toRemove.contains(dv.indexVariable()) || toRemove.contains(dv.arrayVariable())
                || !vertices.contains(removed)) {
                continue;
            }
            Variable array = dv.arrayVariable();
            // the links lifted below include '∩', and the closure changed since the statement's refresh
            if (lifted.isEmpty()) engine.refreshImplicit();
            // the element and what holds the same object: its shared group's rep ('a[i] ← $__sv_a[i]')
            Set<Variable> same = new HashSet<>();
            same.add(removed);
            closureStream(removed).filter(e -> e.getValue().isIdenticalToOrAssignedFromTo())
                    .forEach(e -> same.add(e.getKey()));
            for (Variable vertex : vertices) {
                // up the vertex's field chain to the object ('$__sv_a[i].e ≺ $__sv_a[i]'), then into the array
                LinkNature fieldUp = null;
                Variable cur = vertex;
                while (!same.contains(cur) && cur instanceof FieldReference fr && fr.scopeVariable() != null) {
                    fieldUp = fieldUp == null ? LinkNatureImpl.IS_FIELD_OF.reverse()
                            : LinkNatureImpl.IS_FIELD_OF.reverse().combine(fieldUp);
                    cur = fr.scopeVariable();
                }
                if (!same.contains(cur)) continue;
                LinkNature up = fieldUp == null ? LinkNatureImpl.IS_ELEMENT_OF.reverse()
                        : LinkNatureImpl.IS_ELEMENT_OF.reverse().combine(fieldUp);
                if (!engine.isValid(up)) continue;
                closureStream(vertex).forEach(e -> {
                    Variable to = e.getKey();
                    // nor to a modification face ('mapping[index] = toStringArray(classNames)', 'classNames.§m'): the
                    // array is no §m, the link would mix the two (hibernate-orm's JoinedSubclassEntityPersister
                    // .associateSubclassNamesToSubclassTableIndex)
                    if (same.contains(to) || to.equals(array) || Util.isPartOf(array, to)
                        || Util.isVirtualModification(to)
                        || expandRepToMembers(to).allMatch(m -> leavesScope(m, toRemove))) {
                        return;
                    }
                    LinkNature nature = up.combine(e.getValue());
                    if (engine.isValid(nature)) lifted.add(new LinksImpl.LinkImpl(array, nature, to, false, true));
                });
            }
        }
        // the graph has no ∩ between a real variable and hidden content ('a ∩ in.§$s', invalidEdge): of the rest, the
        // finer link speaks for the coarser
        lifted.removeIf(l -> invalidEdge(l.from(), l.linkNature(), l.to()));
        lifted.removeIf(l -> lifted.stream().anyMatch(f -> f.from().equals(l.from()) && !f.to().equals(l.to())
                                                          && Util.isPartOf(l.to(), f.to())));
        lifted.forEach(l -> simpleAddToGraph(l.from(), l.linkNature(), l.to(), statementIndex, false));
    }

    // the variable, or a scope or index on its chain, is being removed
    private static boolean leavesScope(Variable v, Set<Variable> toRemove) {
        for (Variable cur = v; cur != null; ) {
            if (toRemove.contains(cur)) return true;
            if (cur instanceof FieldReference fr) cur = fr.scopeVariable();
            else if (cur instanceof DependentVariable dv) {
                if (dv.indexVariable() != null && toRemove.contains(dv.indexVariable())) return true;
                cur = dv.arrayVariable();
            } else cur = null;
        }
        return false;
    }

    public void remove(Set<Variable> toRemove) {
        if (tap != null) tap.remove(toRemove);
        removeInternal(toRemove);
    }

    void removeInternal(Set<Variable> toRemove) {
        engine.removeVertices(toRemove);
        mediatedPairs.removeIf(pair -> {
            boolean remove = pair.stream().anyMatch(toRemove::contains);
            if (remove) touchAll(pair);
            return remove;
        });
        forgetDirect(toRemove);
    }

    public Set<Variable> replaceReturnAffected(Variable from, Variable to,
                                               LinkNature currentLinkNature,
                                               LinkNature newLinkNature,
                                               String skipStatementIndex,
                                               Predicate<Fact<Variable, LinkNature>> acceptRaw) {
        if (tap != null) {
            tap.replaceReturnAffected(from, to, currentLinkNature, newLinkNature, skipStatementIndex, acceptRaw);
        }
        return engine.replaceReturnAffected(from, to, currentLinkNature, newLinkNature, skipStatementIndex,
                acceptRaw);
    }

    public int size() {
        return variables().size();
    }

    public java.util.function.UnaryOperator<String> canonicalGroupNames() {
        return sharedVariables.canonicalNames();
    }

    public int sizeOfClosure() {
        return engine.sizeOfClosure();
    }

    public int sizeOfWitnesses() {
        return engine.sizeOfWitnesses();
    }

    public Set<Variable> variables() {
        return engine.vertices();
    }

    // #92: compute the implicit '∩' of the closure as it is now (see IncrementalFixpointEngine)
    public void refreshImplicit() {
        if (tap != null) tap.refreshImplicit();
        engine.refreshImplicit();
    }

    // the closure row plus the implicit '∩' facts (#92), which the engine computes instead of storing
    Stream<Map.Entry<Variable, LinkNature>> closureStream(Variable variable) {
        Map<Variable, LinkNature> implicit = engine.implicitSuccessors(variable);
        if (implicit.isEmpty()) return engine.successorStream(variable);
        return Stream.concat(engine.successorStream(variable), implicit.entrySet().stream());
    }

    // the stored facts only: ExpandSlice, the one reader, looks at '∈', '~' and assignments, never at '∩'
    public Iterable<Map.Entry<Variable, LinkNature>> closure(Variable variable) {
        return engine.successors(variable);
    }
}
