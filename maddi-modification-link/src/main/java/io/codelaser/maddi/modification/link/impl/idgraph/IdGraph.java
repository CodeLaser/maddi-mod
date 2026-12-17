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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTable.Kind;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.LinkComputerImpl;
import io.codelaser.maddi.modification.link.impl.LinkNatureImpl;
import io.codelaser.maddi.modification.link.impl.graph.Fact;
import io.codelaser.maddi.modification.link.impl.graph.IncrementalFixpointEngine;
import io.codelaser.maddi.modification.link.impl.graph.LabeledGraph;
import io.codelaser.maddi.modification.prepwork.variable.LinkNature;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTable;

/**
 * {@code Graph} on ids: the engine plus the side structures (assignment groups, '≡' groups of
 * modification faces, provenance of direct and mediated edges) that make up a method's link graph. See id-graph.md.
 */
public class IdGraph {
    private final VertexTable t;
    private IncrementalFixpointEngine<Integer, LinkNature> engine;
    private IdVirtualModificationIdenticals virtualModificationIdenticals;
    private final IdSharedVariables sharedVariables;
    // Graph.altSourcesOff(), a thread-local of the analysis: the caller hands it in
    private final BooleanSupplier altSourcesOff;
    // Graph.alternativesMarked(n): whether a retry without them makes sense, and a test's count
    private final IntConsumer alternativesMarked;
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

    public IdGraph(VertexTable t, IncrementalFixpointEngine<Integer, LinkNature> engine, BooleanSupplier altSourcesOff,
                   IntConsumer alternativesMarked) {
        this.t = t;
        this.engine = engine;
        this.altSourcesOff = altSourcesOff;
        this.alternativesMarked = alternativesMarked;
        this.virtualModificationIdenticals = new IdVirtualModificationIdenticals(t);
        // engine(): a restore and a join replace it
        t.derivingIn(v -> !engine().vertices().contains(v));
        this.sharedVariables = new IdSharedVariables(t);
        engine.setVertexListener(vertexListener);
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
                        Map<DirectKey, LinkNature> directEdges) {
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
    public State snapshot() {
        return new State(engine, virtualModificationIdenticals, null, verticesByScopePart, verticesWithRepInScope,
                verticesWithReturnPrimary, freshObjectReturns, patternBindings, mediatedPairs, directEdges)
                .copyWith(sharedVariables.snapshot());
    }

    /** The current state itself, not a copy, for a join. */
    public State detach() {
        return new State(engine, virtualModificationIdenticals, sharedVariables.detach(), verticesByScopePart,
                verticesWithRepInScope, verticesWithReturnPrimary, freshObjectReturns, patternBindings,
                mediatedPairs, directEdges);
    }

    /** Install a state; it is owned by this graph from now on. */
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
     The JOIN of the alternatives of a statement: their union. The engines are united without re-closing; the
     assignment groups keep only the memberships all alternatives agree on, and an evicted member is linked to
     each alternative's rep by a plain edge.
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

    // a member of a group shares the group's field faces: copy the member's faces edge by edge onto the rep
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

    public Set<IdSharedVariable> detachedReps(int variable) {
        return sharedVariables.detachedReps(variable);
    }

    public Set<Integer> detachedAliases(int variable) {
        return sharedVariables.detachedAliases(variable);
    }

    public void dropDetached(Set<Integer> assigned) {
        assigned.forEach(sharedVariables::dropDetached);
    }

    // #77: the assigned sources leave their group before the statement's links go in
    public void evictReassignedSources(Set<Integer> assigned, String statementIndex) {
        if (NO_SRC_EVICT) return;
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

    // an assigned variable's faces that are members of a group describe its OLD object (#72 4a). Gate NOFACEDROP.
    private static final boolean NO_FACE_DROP = Gate.isSet("NOFACEDROP");

    public void dropReassignedFaces(Set<Integer> assigned, String statementIndex) {
        if (NO_FACE_DROP) return;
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

    // vertex indexes, maintained through the engine's vertex listener (see Graph)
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

    // vertices v with base ∈ variableAndScopes(v); an unmodifiable view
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

    // extraction-reuse dirty tracking, graph side (see Graph)
    private final Set<Integer> touchedVariables = new HashSet<>();

    private static final long REUSE_BUDGET = Long.getLong("maddi.reuseBudget", 200_000L);

    private final Map<Integer, List<Integer>> repExpansionCache = new HashMap<>();

    private long repExpansionVersion = -1;

    private void clearRepExpansionCache() {
        repExpansionCache.clear();
    }

    private void touchVariable(int v) {
        touchedVariables.add(v);
    }

    private void touchAll(Collection<Integer> vs) {
        touchedVariables.addAll(vs);
    }

    public void drainRaw() {
        engine.drainTouched();
        touchedVariables.clear();
        dirtyEverything = false;
    }

    /** The variables whose next extraction may differ from their previous one; null when the dirt is global. */
    public Set<Integer> drainDirtyVariables() {
        Set<Integer> seeds = engine.drainTouched();
        seeds.addAll(touchedVariables);
        touchedVariables.clear();
        if (dirtyEverything) {
            dirtyEverything = false;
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
        seeds.forEach(push);
        while (!work.isEmpty()) {
            if (budget[0] < 0) return null; // dirty-all
            int d = work.pop();
            if (isReturn(d) || isReturn(t.primary(d))) {
                return null; // global dirt
            }
            closureStream(d).forEach(e -> push.accept(e.getKey()));
            verticesByScopePart.getOrDefault(d, Set.of()).forEach(push);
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

    // return variables assigned a fresh, unanalyzable object whose reduced intermediate never entered the graph
    private Set<Integer> freshObjectReturns = new HashSet<>();

    // side-band record-pattern bindings ('i instanceof R(Object o)': o is a genuine component of i)
    private Map<Integer, Set<Integer>> patternBindings = new HashMap<>();

    public void markPatternBinding(int container, int binding) {
        patternBindings.computeIfAbsent(container, _ -> new HashSet<>()).add(binding);
        touchVariable(container);
        touchVariable(binding);
    }

    public boolean isPatternBindingOrAlias(int container, int part) {
        Set<Integer> bindings = patternBindings.get(container);
        if (bindings == null) return false;
        if (bindings.contains(part)) return true;
        for (int alias : sharedVariables.allShared(part)) {
            if (bindings.contains(alias)) return true;
        }
        return false;
    }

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

    // side-band mediation provenance (task #39): unordered pairs whose direct link came through a mediation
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

    // the edges a statement's own evaluation inserted, both orientations, keyed on the nature's rank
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
        return directEdges.containsKey(directKey(from, linkNature, to));
    }

    // what a vertex about to go carried between two survivors stays direct
    private void forgetDirect(Set<Integer> gone) {
        for (int g : gone) {
            List<Map.Entry<DirectKey, LinkNature>> into = directEdges.entrySet().stream()
                    .filter(e -> g == e.getKey().to() && !gone.contains(e.getKey().from())).toList();
            List<Map.Entry<DirectKey, LinkNature>> outOf = directEdges.entrySet().stream()
                    .filter(e -> g == e.getKey().from() && !gone.contains(e.getKey().to())).toList();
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
        directEdges.keySet().removeIf(key -> gone.contains(key.from()) || gone.contains(key.to()));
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

    // §m-directional inheritance: for the strict-≡ groups of 'owner', each sibling's §m facts rehomed onto owner's face
    public List<IdLink> vmiDirectionalFacts(int owner) {
        List<IdLink> result = new ArrayList<>();
        virtualModificationIdenticals.groupsOf(owner).forEach(group -> {
            if (!group.linkNature().pass().isEmpty()) return;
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

    private static final boolean NO_OG_REAL_VIRTUAL = Gate.isSet("NOOGRV");
    private static final boolean NO_ARRAY_SHARE = Gate.isSet("NOARRAYSHARE");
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
        if (!Gate.isSet("NORVSUB")
            && (label == LinkNatureImpl.IS_SUBSET_OF || label == LinkNatureImpl.IS_SUPERSET_OF)) return false;
        if (!NO_OG_REAL_VIRTUAL
            && (label == LinkNatureImpl.IS_IN_OBJECT_GRAPH || label == LinkNatureImpl.OBJECT_GRAPH_CONTAINS)) {
            return false;
        }
        // shared elements between an array and a hidden content (#188, gate NOARRAYSHARE)
        if (!NO_ARRAY_SHARE && label == LinkNatureImpl.SHARES_ELEMENTS
            && t.arrays(t.type(t.virtual(from) ? to : from)) > 0) {
            return false;
        }
        // the owner ≻ own-virtual-field spine
        if (Gate.isSet("NOSPINE")) return true;
        if (label == LinkNatureImpl.CONTAINS_AS_FIELD && t.virtual(to) && from == fieldScopeRoot(to)) {
            return false;
        }
        if (label == LinkNatureImpl.IS_FIELD_OF && t.virtual(from) && to == fieldScopeRoot(from)) {
            return false;
        }
        return true;
    }

    public Stream<IdLink> sharedAssignmentEdgeStream(int primary) {
        List<IdLink> result = new ArrayList<>();
        sharedVariables.assignmentEdgeStream(primary, this::isMediatedPair).forEach(link -> {
            result.add(link);
            // field-level mirrors of a reconstructed whole-object assignment
            int from = link.from(), to = link.to();
            boolean direct = isDirect(from, link.linkNature(), to);
            int repFrom = sharedVariables.translateForward(from);
            if (!Gate.isSet("NOMIRROR")
                && t.kind(repFrom) == Kind.SHARED && repFrom == sharedVariables.translateForward(to)) {
                for (int v : List.copyOf(verticesPartOf(repFrom))) {
                    if (v != repFrom) {
                        int fromSub = rehome(v, repFrom, from);
                        int toSub = rehome(v, repFrom, to);
                        if (t.doNotStackMOnTopOfVirtualField(fromSub) && t.doNotStackMOnTopOfVirtualField(toSub)) {
                            if (direct) markDirect(fromSub, link.linkNature(), toSub);
                            result.add(new IdLink(fromSub, link.linkNature(), toSub, link.mediated()));
                        }
                    }
                }
                // a field of the SOURCE face collapsed into a DIFFERENT group: project it onto the recipient
                if (link.linkNature().isAssignedFrom()) {
                    sharedVariables.memberFieldsOf(to).forEach(m -> {
                        int rehomed = rehome(m, to, from);
                        if (t.doNotStackMOnTopOfVirtualField(rehomed) && t.doNotStackMOnTopOfVirtualField(m)) {
                            if (direct) markDirect(rehomed, link.linkNature(), m);
                            result.add(new IdLink(rehomed, link.linkNature(), m, link.mediated()));
                            // ... and what that member-field was itself assigned from in its own group (#23)
                            if (!MIRROR_SOURCES_OFF && link.linkNature() == LinkNatureImpl.IS_ASSIGNED_FROM) {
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
        // PORT: the LINKTRACE output of the original is left out
        return result.stream();
    }

    // another member of 'variable's shared group, which survives clearing 'variable'; NONE when there is none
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
        if (!NO_CLEAR_MEMBER_SPINE && rep != variable) dropOwnerContainment(variable, rep, statementIndex);
        Set<Integer> set;
        if (Gate.isSet("NODESC")) {
            set = Set.of(variable);
        } else {
            set = new HashSet<>(isKnownInGraph(variable));
            set.add(variable);
        }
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

    // Graph.dropOwnerContainment (#224, gate NOCLEARMEMBERSPINE): a member leaving its group takes its owner's
    // containment edge off the rep, unless another member is a field of the same owner
    private static final boolean NO_CLEAR_MEMBER_SPINE = Gate.isSet("NOCLEARMEMBERSPINE");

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

    private static final boolean NOSV = Gate.isSet("NOSV");
    private static final boolean NO_SRC_EVICT = Gate.isSet("NOSRCEVICT");
    private static final boolean MIRROR_SOURCES_OFF = Gate.isSet("NOMIRRORSOURCES");

    // alternatives are not aliases (#72): see Graph.markMultiValuedRecipients. Gate NOALTSOURCES.
    private static final boolean NO_ALT_SOURCES = Gate.isSet("NOALTSOURCES");
    private final Set<Integer> multiValued = new HashSet<>();

    void markMultiValuedRecipients(List<IdLink> statementLinks) {
        multiValued.clear();
        if (NO_ALT_SOURCES || altSourcesOff.getAsBoolean()) return;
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
        if (!multiValued.isEmpty()) alternativesMarked.accept(multiValued.size());
    }

    // alternatives whose grouping claims nothing the method can observe keep their group (#89)
    boolean aliasingIsMoot(int recipient, Set<Integer> sources) {
        if (!NO_ALT_PRIMITIVE && t.typeFlag(t.type(recipient), VertexTable.T_PRIMITIVE_STRING_CLASS)) {
            return true;
        }
        return !NO_ALT_FRESH && sources.stream().allMatch(v -> t.kind(v) == Kind.OBJECT_CREATION);
    }

    private static final boolean NO_ALT_PRIMITIVE = Gate.isSet("NOALTPRIMITIVE");
    private static final boolean NO_ALT_FRESH = Gate.isSet("NOALTFRESH");

    /*
     EDGEORDER=reverse: the links of one statement, and the mirrors of one expansion round, enter the graph in the
     reverse of their usual order; =links, =mirrors: one of the two only. The closure must not depend on it (the order
     ratchet, notes/alias-faces-design.md section 29, scripts/link-ratchets.sh).
     */
    private static final String EDGE_ORDER = Gate.get("EDGEORDER");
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
    static final boolean GROUPS_FIRST = GROUPS_FIRST_GATE != null
                                        || LinkNatureImpl.COMBO_LABELS && !Gate.isSet("NOGROUPSFIRST");
    static final boolean GROUPS_BATCH = "batch".equals(GROUPS_FIRST_GATE) || GROUPS_FIRST_GATE == null && GROUPS_FIRST;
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
               && !(CONST_NO_FACES && (isFaceOfConstant(from) || isFaceOfConstant(to)));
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
            boolean evicted = !leaves && !NO_SRC_EVICT && source && t.kind(from) != Kind.PARAMETER
                              && !sharedVariables.groupHoldsReturnValue(from);
            if (leaves || evicted) {
                clearRepExpansionCache();
                touchVariable(from);
                int oldRep = sharedVariables.translateForward(from);
                if (oldRep != from) touchVariable(oldRep);
                touchAll(sharedVariables.allShared(from));
                if (leaves) sharedVariables.remove(from);
                else sharedVariables.evictSource(from);
            } else if (!Gate.isSet("NORSRC") && source) {
                plainThisBatch.add(from);
            }
        }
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

    // the method being linked, for traces: set by the side that knows it (GraphShadow)
    public static String methodName() {
        MethodInfo methodInfo = LinkComputerImpl.currentMethod();
        return methodInfo == null ? "?" : methodInfo.fullyQualifiedName();
    }

    private static String inMethod() {
        return methodName();
    }

    public String groupState(int v) {
        IdSharedVariable g = sharedVariables.groupOf(v);
        return "tf=" + t.printed(sharedVariables.translateForward(v)) + " known=" + sharedVariables.isKnown(v)
               + " group=" + (g == null ? "-" : t.printed(g.rep()) + g.variables().stream().map(t::printed).toList())
               + " inGraph=" + isKnownInGraph(v).stream().map(t::printed).toList();
    }

    private static final boolean NO_SELF_REKEY = Gate.isSet("NOSELFREKEY");

    /*
     #158 (Graph.CONST_NO_FACES, default; opt-out KEEPCONSTFACES): no face of a constant marker enters the
     graph, neither through a merge nor through simpleAddToGraph. The edge to the bare marker stays.
     */
    public static boolean CONST_NO_FACES = !Gate.isSet("KEEPCONSTFACES");

    boolean isFaceOfConstant(int v) {
        int primary = t.primary(v);
        return primary != VertexTable.NONE && primary != v && t.kind(primary) == Kind.MARKER && t.flag(primary, VertexTable.CONSTANT_MARKER);
    }

    private static final boolean SELF_VERTEX = Gate.isSet("SELFVERTEX");

    private boolean mergeEdgeBi0(int from, LinkNature linkNature, int to, String statementIndex) {
        if (CONST_NO_FACES && (isFaceOfConstant(from) || isFaceOfConstant(to))) return false;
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
            } else if (!NO_SRC_EVICT && fromInGroups && sharedVariables.isSourceAtOtherStatement(from, statementIndex)
                       && t.kind(from) != Kind.PARAMETER
                       && !sharedVariables.groupHoldsReturnValue(from)) {
                // a source is assigned a new value: the group keeps the old one (#77)
                sharedVariables.evictSource(from);
            } else if (!Gate.isSet("NORSRC")
                       && fromInGroups && sharedVariables.isSourceAtOtherStatement(from, statementIndex)) {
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
                Set<Integer> inGraph = isKnownInGraph(mergedAway.rep());
                if (!inGraph.isEmpty()) {
                    transformToSharedVariable(mergedAway.rep(), inGraph, sv.rep(), statementIndex);
                }
                // GROUPTYPEMIN: a variable joined and took the group under a representative of its own type; its
                // own vertices are re-keyed below, as for any joining variable
                if (!sharedVariables.consumeMemberStillToRekey()) return true;
            }
            Set<Integer> fromInGraph = isKnownInGraph(from);
            Set<Integer> toInGraph = isKnownInGraph(to);
            if (sv == null) {
                // both sides are already members of the same group: re-key residual vertices onto the rep
                IdSharedVariable group = sharedVariables.groupOf(from) != null
                        ? sharedVariables.groupOf(from) : sharedVariables.groupOf(to);
                if (group == null) return false;
                boolean change = false;
                // a side that IS the rep is no residue (see Graph, gate NOSELFREKEY)
                if (!fromInGraph.isEmpty() && (NO_SELF_REKEY || from != group.rep())) {
                    transformToSharedVariable(from, fromInGraph, group.rep(), statementIndex);
                    change = true;
                }
                Set<Integer> toResidue = isKnownInGraph(to);
                if (!toResidue.isEmpty() && (NO_SELF_REKEY || to != group.rep())) {
                    transformToSharedVariable(to, toResidue, group.rep(), statementIndex);
                    change = true;
                }
                return change;
            }
            if (!fromInGraph.isEmpty()) {
                transformToSharedVariable(from, fromInGraph, sv.rep(), statementIndex);
            }
            Set<Integer> toInGraphAfter = isKnownInGraph(to);
            if (!toInGraphAfter.isEmpty()) {
                transformToSharedVariable(to, toInGraphAfter, sv.rep(), statementIndex);
            }
            return true;
        }
        int tFrom = sharedVariables.translateForward(from);
        int tTo = sharedVariables.translateForward(to);
        if (tFrom == tTo) {
            return engine.addVertex(tFrom);
        }
        return engine.addSymmetricEdge(tFrom, tTo, linkNature, statementIndex) > 0;
    }

    // see IdSharedVariables.consumeFacesToRekey
    private void rekeyFaces(String statementIndex) {
        for (int face : sharedVariables.consumeFacesToRekey()) {
            IdSharedVariable group = sharedVariables.groupOf(face);
            if (group == null || face == group.rep()) continue;
            Set<Integer> inGraph = isKnownInGraph(face);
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

    // a copy, not the engine's view: the vertices go before their edges are added again, and an edge between two
    // of them (an object and its own face) is gone from the view by then. As Graph.edgesNow, gate NOREKEYCOPY.
    private static final boolean NO_REKEY_COPY = Gate.isSet("NOREKEYCOPY");

    private Iterable<Map.Entry<Integer, LinkNature>> edgesNow(int v) {
        Iterable<Map.Entry<Integer, LinkNature>> view = engine.edges(v);
        if (NO_REKEY_COPY) return view;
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
        engine.removeVertices(variablesInGraph);
        engine.addVertex(sharedVariable);
        for (Map.Entry<Integer, Iterable<Map.Entry<Integer, LinkNature>>> forwardLinks : forwardLinksList) {
            int newFrom = t.rehome(forwardLinks.getKey(), variable, sharedVariable);
            for (Map.Entry<Integer, LinkNature> link : forwardLinks.getValue()) {
                // translate BOTH endpoints (an edge between two members of the group)
                int newTo = Gate.isSet("NOBOTH") ? link.getKey() : t.rehome(link.getKey(), variable, sharedVariable);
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

    // the inverse of translateForward for extraction: a vertex with a rep in its scope chain, as its member forms
    public Stream<Integer> expandRepToMembers(int variable) {
        return hasRepInChainOrIndex(variable) ? cachedRepExpansion(variable).stream() : Stream.of(variable);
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
        if (sharedVariables.isExpanding()) return computeRepExpansion(variable).toList();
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

    // a real field of a group's representative is, on a member, the field its type gives (Graph.expandedField)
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
            return expandRepToMembers(scope0)
                    .map(scope -> scope == scope0 ? variable : expandedReference(variable, scope));
        }
        if (k == Kind.ELEMENT && t.parent(variable) != VertexTable.NONE) {
            return expandDependent(variable, this::expandRepToMembers);
        }
        return Stream.of(variable);
    }

    // gate NOEXPANSIONBOUND: the unbounded expansion of before
    private static final long MAX_DEPENDENT_EXPANSION = Gate.isSet("NOEXPANSIONBOUND") ? Long.MAX_VALUE : 1024;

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
            return Stream.of(dv); // PORT: the original also logs a warning
        }
        return arrays.stream().flatMap(arr -> {
            if (finalIndices == null) {
                return Stream.of(arr == array0 ? dv : t.elementLike(arr, dv, t.type(dv)));
            }
            return finalIndices.stream().map(ix -> t.element(arr, ix, t.type(dv)));
        });
    }

    // rebuild 'variable' with every occurrence of 'from' in its scope chain replaced by 'to'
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
        if (CONST_NO_FACES && (isFaceOfConstant(from) || isFaceOfConstant(to))) return false;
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

    private static final boolean NO_PRIMITIVE_SPINE = Gate.isSet("NOPRIMITIVESPINE");
    private static final boolean STRING_SPINE_OFF = Gate.isSet("STRINGSPINEOFF");
    private static final boolean NO_SLICE_SPINE = Gate.isSet("NOSLICESPINE");

    // Graph.primitiveField: a real field of a primitive type (or a String, under STRINGSPINEOFF) has no spine (#174)
    private boolean primitiveField(int v) {
        if (NO_PRIMITIVE_SPINE || t.kind(v) != Kind.FIELD || t.virtual(v)) return false;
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
            // intermediate spine (gate NOSPINEI)
            int parent = t.parent(from);
            if (!Gate.isSet("NOSPINEI") && parent != VertexTable.NONE && t.kind(parent) == Kind.FIELD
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

    public void recompute(Set<Integer> affected, String statementIndex,
                          Predicate<Fact<Integer, LinkNature>> acceptRemoval) {
        engine.recompute(affected, statementIndex, acceptRemoval);
    }

    // an element at an index that goes out of scope is lifted to its array first (#79). Gate NOSCOPELIFT.
    private static final boolean NO_SCOPE_LIFT = Gate.isSet("NOSCOPELIFT");

    public void liftElementsLeavingScope(Set<Integer> toRemove, String statementIndex) {
        if (NO_SCOPE_LIFT || toRemove.isEmpty()) return;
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

    public void remove(Set<Integer> toRemove) {
        engine.removeVertices(toRemove);
        mediatedPairs.removeIf(pair -> {
            boolean remove = pair.anyIn(toRemove);
            if (remove) touchAll(List.of(pair.low, pair.high));
            return remove;
        });
        forgetDirect(toRemove);
    }

    public Set<Integer> replaceReturnAffected(int from, int to, LinkNature currentLinkNature, LinkNature newLinkNature,
                                              String skipStatementIndex,
                                              Predicate<Fact<Integer, LinkNature>> acceptRaw) {
        return engine.replaceReturnAffected(from, to, currentLinkNature, newLinkNature, skipStatementIndex,
                acceptRaw);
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

    // #92: compute the implicit '∩' of the closure as it is now
    public void refreshImplicit() {
        engine.refreshImplicit();
    }

    // the closure row plus the implicit '∩' facts (#92)
    public Stream<Map.Entry<Integer, LinkNature>> closureStream(int variable) {
        Map<Integer, LinkNature> implicit = engine.implicitSuccessors(variable);
        if (implicit.isEmpty()) return engine.successorStream(variable);
        return Stream.concat(engine.successorStream(variable), implicit.entrySet().stream());
    }

    // the stored facts only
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
