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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import io.codelaser.maddi.modification.link.impl.vertex.VertexTable.Kind;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.LinkNatureImpl;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTable;

import static io.codelaser.maddi.modification.link.impl.vertex.VertexTable.NONE;

/**
 * {@code linkgraph.SharedVariables} on the ids of a {@link VertexTable}: a variant on EquivalenceGroup,
 * for the groups of variables that hold one object, each with a representative (a {@link IdSharedVariable}, whose
 * {@link IdSharedVariable#rep()} is the graph's vertex for the group).
 * <p>
 * The original's {@code VariableTranslationMap} (member -> rep) is a {@code Map<Integer, Integer>}, applied with
 * {@link VertexTable#translate}.
 */
public class IdSharedVariables {

    /**
     * {@code assignmentEdgeStream}'s {@code BiPredicate<Variable, Variable> mediatedHop} on ids: true when the
     * assignment hop {@code from ← to} is mediated.
     */
    @FunctionalInterface
    public interface IntBiPredicate {
        boolean test(int from, int to);
    }

    private final VertexTable t;
    // LinkedHashMaps: derivedFaceKeyed/faceKeyed take the FIRST match while iterating — insertion order
    // (statement-deterministic) must decide, not hash order (TestModificationBasics m∩copy flickered)
    private Map<String, IdSharedVariable> sharedVariablesByName = new LinkedHashMap<>();
    private Map<Integer, IdSharedVariable> memberToGroup = new LinkedHashMap<>();
    // the VariableTranslationMap: member -> its rep's vertex; only looked up
    private Map<Integer, Integer> variableTranslationMap = new HashMap<>();

    public IdSharedVariables(VertexTable t) {
        this.t = t;
    }

    /*
     The groups as they stand at one point of the method, detached from this object: a branch of an if/else (or
     a switch case, a loop body) is linked from a copy of the state before the statement, so that one branch's
     reassignment cannot evict what a sibling branch recorded. The reps are shared by every copy; each copy owns
     its own Data, which restore() points the reps at.
     */
    public record State(Map<String, IdSharedVariable> sharedVariablesByName,
                        Map<Integer, IdSharedVariable> memberToGroup,
                        Map<Integer, Integer> variableTranslationMap,
                        Map<Integer, Set<Integer>> membersByPrefix,
                        Map<IdSharedVariable, IdSharedVariable.Data> data,
                        Map<Integer, Set<IdSharedVariable>> detachedIn,
                        Map<Integer, Set<IdSharedVariable>> evictedFrom) {
        public State copy() {
            Map<Integer, Set<IdSharedVariable>> detached = new LinkedHashMap<>(); // PORT: order (HashMap over Variables in the original)
            detachedIn.forEach((k, v) -> detached.put(k, new LinkedHashSet<>(v)));
            Map<Integer, Set<IdSharedVariable>> evicted = new LinkedHashMap<>(); // PORT: order (HashMap over Variables in the original)
            evictedFrom.forEach((k, v) -> evicted.put(k, new LinkedHashSet<>(v)));
            Map<Integer, Set<Integer>> prefixes = new HashMap<>();
            membersByPrefix.forEach((k, v) -> prefixes.put(k, new LinkedHashSet<>(v)));
            Map<IdSharedVariable, IdSharedVariable.Data> dataCopy = new LinkedHashMap<>();
            data.forEach((sv, d) -> dataCopy.put(sv, d.copy()));
            return new State(new LinkedHashMap<>(sharedVariablesByName), new LinkedHashMap<>(memberToGroup),
                    new HashMap<>(variableTranslationMap), prefixes, dataCopy, detached, evicted);
        }
    }

    /** An independent copy of the current groups. */
    public State snapshot() {
        Map<IdSharedVariable, IdSharedVariable.Data> data = new LinkedHashMap<>();
        sharedVariablesByName.values().forEach(sv -> data.put(sv, sv.data()));
        return new State(sharedVariablesByName, memberToGroup, variableTranslationMap, membersByPrefix, data,
                detachedIn, evictedFrom).copy();
    }

    /** The current state itself, not a copy: this object must not be used again before the next restore. */
    public State detach() {
        Map<IdSharedVariable, IdSharedVariable.Data> data = new LinkedHashMap<>();
        sharedVariablesByName.values().forEach(sv -> data.put(sv, sv.data()));
        return new State(sharedVariablesByName, memberToGroup, variableTranslationMap, membersByPrefix, data,
                detachedIn, evictedFrom);
    }

    /** Install a state; it is owned by this object from now on (pass a copy to keep using it). */
    public void restore(State state) {
        assert lastMergedAway == null;
        sharedVariablesByName = state.sharedVariablesByName();
        memberToGroup = state.memberToGroup();
        variableTranslationMap = state.variableTranslationMap();
        membersByPrefix = state.membersByPrefix();
        detachedIn = state.detachedIn();
        evictedFrom = state.evictedFrom();
        state.data().forEach(IdSharedVariable::setData);
    }

    /*
     DETACHED records: a member evicted by a join (planJoin) is no member of any group any more, but the
     assignments it received in an alternative stay in that group's records, so that its own extraction still
     reconstructs them (assignmentEdgeStream). Indexed per variable: its next reassignment (remove) drops them.
     */
    private Map<Integer, Set<IdSharedVariable>> detachedIn = new LinkedHashMap<>(); // PORT: order (HashMap over Variables in the original)

    /*
     EVICTED members, recipients and sources alike, with the groups they were members of in some alternative of a
     join: they may still hold that group's object, so a modification of one reaches the others
     (detachedAliases). Unlike detachedIn, nothing is extracted from it. Dropped at the variable's next assignment.
     */
    private Map<Integer, Set<IdSharedVariable>> evictedFrom = new LinkedHashMap<>(); // PORT: order (HashMap over Variables in the original)

    // #158, see isAssignedFrom
    private static final boolean NO_RECORD_SAME_GROUP = Gate.isSet("NORECORDSAMEGROUP");

    // #77, see evictSource and Graph.mergeEdgeBi
    private static final boolean NO_SRC_EVICT = Gate.isSet("NOSRCEVICT");

    public Collection<Integer> allShared(int variable) {
        IdSharedVariable sv = memberToGroup.get(variable);
        if (sv == null) return List.of(variable);
        return sv.variables();
    }

    /*
     Gate NOELEMSIB, as SharedVariables: the element face of an array's rep and the group of the array's element are one
     slot. Every part is the original's, under its name: see there for the reasons.
     */
    private static final boolean ELEMSIB = !Gate.isSet("NOELEMSIB");

    // would joining 'from' and 'to' make one group hold both an object and an element of it?
    boolean wouldHoldOwnElement(int from, int to) {
        if (!ELEMSIB) return false;
        IdSharedVariable g1 = memberToGroup.get(from);
        if (g1 == null) g1 = groupOfSibling(from);
        IdSharedVariable g2 = memberToGroup.get(to);
        if (g2 == null) g2 = groupOfSibling(to);
        if (g2 == null) g2 = groupOfReadElement(to);
        if (g1 != null && g1 == g2) return false;
        Set<Integer> members = new LinkedHashSet<>();
        members.add(from);
        members.add(to);
        if (g1 != null) members.addAll(g1.variables());
        if (g2 != null) members.addAll(g2.variables());
        Set<Integer> spellings = new HashSet<>();
        for (int m : members) spellings.add(translateForward(m));
        for (int m : members) {
            boolean belowElement = false;
            for (int c = m; ; ) {
                if (t.kind(c) == Kind.ELEMENT) belowElement = true;
                int next = t.kind(c) == Kind.ELEMENT || t.kind(c) == Kind.FIELD ? t.parent(c) : NONE;
                if (next == NONE) break;
                if (belowElement && (members.contains(next) || spellings.contains(translateForward(next)))) {
                    return true;
                }
                c = next;
            }
        }
        return false;
    }

    private boolean isElementOfVariable(int v) {
        return t.kind(v) == Kind.ELEMENT && t.parent(v) != NONE;
    }

    // the group of an element read through another name of the array
    private IdSharedVariable groupOfReadElement(int v) {
        if (!ELEMSIB || !isElementOfVariable(v)) return null;
        IdSharedVariable arrayGroup = memberToGroup.get(t.parent(v));
        return arrayGroup == null ? null : memberToGroup.get(t.rehome(v, t.parent(v), arrayGroup.rep()));
    }

    private void takeSourcesOfSlot(IdSharedVariable group, int from, int read) {
        IdSharedVariable arrayGroup = memberToGroup.get(t.parent(read));
        for (IdSharedVariable.Assignment a : List.copyOf(group.assignments())) {
            if (isElementOfVariable(a.from()) && memberToGroup.get(t.parent(a.from())) == arrayGroup
                && t.sameIndex(a.from(), read) && a.to() != read && a.to() != from) {
                group.addAssignment(read, a.to(), a.statementIndex());
                group.addAssignment(from, a.to(), a.statementIndex());
            }
        }
    }

    private void addElementFaces(IdSharedVariable joined, int member) {
        if (isElementOfVariable(member)) {
            IdSharedVariable arrayGroup = memberToGroup.get(t.parent(member));
            if (arrayGroup != null && arrayGroup != joined) addFace(joined, member, arrayGroup);
        }
        for (int e : List.copyOf(membersByPrefix.getOrDefault(member, Set.of()))) {
            if (t.kind(e) == Kind.ELEMENT && t.parent(e) == member) {
                IdSharedVariable elementGroup = memberToGroup.get(e);
                if (elementGroup != null && elementGroup != joined) addFace(elementGroup, e, joined);
            }
        }
    }

    private void addFace(IdSharedVariable group, int element, IdSharedVariable arrayGroup) {
        int face = t.rehome(element, t.parent(element), arrayGroup.rep());
        if (face == element || memberToGroup.containsKey(face)) return;
        group.add(face);
        memberToGroup.put(face, group);
        indexMember(face);
        variableTranslationMap.put(face, group.rep());
        facesToRekey.add(face);
    }

    // the faces added since the last call: one that is a vertex already moves onto its group's rep
    private final List<Integer> facesToRekey = new ArrayList<>();

    List<Integer> consumeFacesToRekey() {
        if (facesToRekey.isEmpty()) return List.of();
        List<Integer> list = List.copyOf(facesToRekey);
        facesToRekey.clear();
        return list;
    }

    private void dropOwnFaces(IdSharedVariable sv1, IdSharedVariable sv2) {
        for (IdSharedVariable group : List.of(sv1, sv2)) {
            for (int v : List.copyOf(group.variables())) {
                if (t.kind(v) == Kind.ELEMENT && (t.parent(v) == sv1.rep() || t.parent(v) == sv2.rep())) {
                    group.removeMemberKeepSourceRecords(v);
                    if (memberToGroup.remove(v) != null) unindexMember(v);
                    variableTranslationMap.remove(v);
                }
            }
        }
    }

    private boolean isElementFaceOfRep(int v) {
        if (t.kind(v) != Kind.ELEMENT) return false;
        for (int a = t.parent(v); a != NONE; ) {
            if (t.kind(a) == Kind.SHARED) return true;
            a = t.kind(a) == Kind.ELEMENT || t.kind(a) == Kind.FIELD ? t.parent(a) : NONE;
        }
        return false;
    }

    // the reps whose faces are being expanded: two groups can hold each other's element faces
    private final Set<Integer> expanding = new HashSet<>();
    private final long[] membershipVersion = new long[1];

    /** The expansion of a rep depends on the memberships, and on the reps whose faces are being expanded. */
    long membershipVersion() {
        return membershipVersion[0];
    }

    boolean isExpanding() {
        return !expanding.isEmpty();
    }

    /** The members of the group of {@code rep}, with the element faces of other reps as their members' spellings. */
    Stream<Integer> expandFaces(int rep, Function<Integer, Stream<Integer>> expand) {
        Set<Integer> members = groupVariables(rep);
        if (!ELEMSIB) return members.stream();
        if (!expanding.add(rep)) return members.stream().filter(m -> !isElementFaceOfRep(m));
        try {
            return members.stream().flatMap(m -> isElementFaceOfRep(m) ? expand.apply(m) : Stream.of(m))
                    .distinct().toList().stream();
        } finally {
            expanding.remove(rep);
        }
    }

    // assignmentSources along the whole chain of assignments, for every member
    private Set<Integer> assignmentSourcesDeep(int variable) {
        IdSharedVariable sv = memberToGroup.get(variable);
        if (sv == null) return Set.of();
        Set<Integer> result = new LinkedHashSet<>(reachable(variable, sv.forwardAssignments(), true));
        result.retainAll(sv.variables());
        return result;
    }

    public IdSharedVariable isAssignedFrom(int from, int to, String statementIndex) {
        joinedBySpelling = false;
        IdSharedVariable sv1 = groupOfWithSiblingSpelling(from);
        boolean joined1 = joinedBySpelling;
        joinedBySpelling = false;
        IdSharedVariable sv2 = groupOfWithSiblingSpelling(to);
        if (sv2 == null && (sv2 = groupOfReadElement(to)) != null) {
            takeSourcesOfSlot(sv2, from, to);
            add(sv2, to);
            joinedBySpelling = true;
        }
        boolean joined2 = joinedBySpelling;
        if (sv1 == null && sv2 == null) {
            IdSharedVariable sv = IdGraph.GROUPS_DEPTH && t.typeOrder(t.type(to), t.type(from)) < 0
                    ? create(to, from) : create(from, to);
            sv.addAssignment(from, to, statementIndex);
            return sv;
        }
        if (sv1 == sv2) {
            if (joined1 || joined2) {
                // one side entered the group as a sibling spelling of a member: the assignment hop must still be
                // recorded — reachable() walks these records. Returning the group also re-keys both sides' graph
                // vertices onto the rep.
                sv1.addAssignment(from, to, statementIndex);
                return sv1;
            }
            /*
             Already in the same group: no change of membership, but the assignment is recorded all the same. The
             reconstruction walks records, not memberships (assignmentEdgeStream); #158. Gate
             NORECORDSAMEGROUP restores the old behaviour.
             */
            if (!NO_RECORD_SAME_GROUP) {
                IdSharedVariable.Assignment a = new IdSharedVariable.Assignment(from, to, statementIndex);
                if (!sv1.assignments().contains(a)) sv1.addAssignment(from, to, statementIndex);
            }
            return null; // already in the same group
        }
        if (sv1 == null) {
            if (GROUP_TYPE_MIN && t.typeOrder(t.type(from), t.type(sv2.rep())) < 0) {
                return joinUnderItsType(from, sv2, from, to, statementIndex);
            }
            add(sv2, from);
            sv2.addAssignment(from, to, statementIndex);
            return sv2;
        }
        if (sv2 == null) {
            if (GROUP_TYPE_MIN && t.typeOrder(t.type(to), t.type(sv1.rep())) < 0) {
                return joinUnderItsType(to, sv1, from, to, statementIndex);
            }
            add(sv1, to);
            sv1.addAssignment(from, to, statementIndex);
            return sv1;
        }
        // merge 2 groups: sv2 folds into sv1; the caller must re-key sv2's graph vertices onto sv1
        // (Graph.mergeEdgeBi does, via lastMergedAway)
        int byType = IdGraph.GROUPS_DEPTH ? t.typeOrder(t.type(sv2.rep()), t.type(sv1.rep())) : 0;
        if (byType < 0 || byType == 0 && MERGE_OLDEST && olderThan(sv2, sv1)) {
            // the group that stays is the one whose type comes first, not the one on the assigned side
            merge(sv2, sv1, from, to, statementIndex);
            return sv2;
        }
        merge(sv1, sv2, from, to, statementIndex);
        return sv1;
    }

    /*
     As SharedVariables (decision 28: both the default; gates NOGROUPTYPEMIN, NOMERGEOLDEST). A joining
     variable whose type comes first gets a representative of its own type, and the group merges into it; of two
     groups that merge, the one made first stays. Under IdGraph.GROUPS_DEPTH the order by type also decides at the
     making of a group and at the merge of two; without it the two types compare equal there.
     */
    private static final boolean GROUP_TYPE_MIN = !Gate.isSet("NOGROUPTYPEMIN");
    private static final boolean MERGE_OLDEST = !Gate.isSet("NOMERGEOLDEST");

    private boolean olderThan(IdSharedVariable a, IdSharedVariable b) {
        for (IdSharedVariable sv : sharedVariablesByName.values()) {
            if (sv == a) return true;
            if (sv == b) return false;
        }
        return false;
    }

    private boolean memberStillToRekey;

    private IdSharedVariable joinUnderItsType(int joining, IdSharedVariable group, int from, int to,
                                             String statementIndex) {
        String newName = makeName(IdSharedVariable.PREFIX + t.simpleName(joining));
        IdSharedVariable sv = new IdSharedVariable(t.addShared(newName, t.type(joining)), membershipVersion);
        sharedVariablesByName.put(t.key(sv.rep()), sv);
        reps.put(sv.rep(), sv);
        add(sv, joining);
        merge(sv, group, from, to, statementIndex);
        memberStillToRekey = true;
        return sv;
    }

    // after a merge made by joinUnderItsType: the joining variable's own vertices are still to be re-keyed
    boolean consumeMemberStillToRekey() {
        boolean b = memberStillToRekey;
        memberStillToRekey = false;
        return b;
    }

    /*
    One runtime slot must be ONE group (gate NOSIBFACE). When a field face has no direct group, try the same field
    spelled through each whole-object group sibling of its scope; on a hit, the face JOINS that group (one slot, one
    group) and the hit is returned.
     */
    // set by groupOfWithSiblingSpelling when the lookup joined the variable into a group via a sibling
    // spelling (consumed per-lookup by isAssignedFrom, cf. the lastMergedAway pattern)
    private boolean joinedBySpelling;

    private IdSharedVariable groupOfWithSiblingSpelling(int v) {
        IdSharedVariable direct = memberToGroup.get(v);
        if (direct != null) return direct;
        IdSharedVariable g = groupOfSibling(v);
        if (g != null) {
            add(g, v);
            joinedBySpelling = true;
        }
        return g;
    }

    // the lookup by sibling spelling, without the join
    private IdSharedVariable groupOfSibling(int v) {
        if (Gate.isSet("NOSIBFACE")) return null;
        if (t.kind(v) == Kind.FIELD && t.parent(v) != NONE) {
            int scope = t.parent(v);
            IdSharedVariable scopeGroup = memberToGroup.get(scope);
            if (scopeGroup != null) {
                for (int sib : scopeGroup.variables()) {
                    if (sib == scope) continue;
                    int spelled = t.rehome(v, scope, sib);
                    IdSharedVariable g = memberToGroup.get(spelled);
                    if (g != null) return g;
                }
            }
        }
        return null;
    }

    // the group representative that was discarded by the most recent isAssignedFrom-triggered merge; the caller
    // (Graph.mergeEdgeBi) consumes it to re-key that rep's graph vertices onto the surviving group's rep
    private IdSharedVariable lastMergedAway;

    public IdSharedVariable consumeLastMergedAway() {
        IdSharedVariable sv = lastMergedAway;
        lastMergedAway = null;
        return sv;
    }

    // true when 'from' is being reassigned (it already recipient-participates in an assignment at a different
    // statement), as opposed to a multi-valued assignment where 'from' is assigned several values in one statement.
    public boolean isReassignment(int from, String statementIndex) {
        IdSharedVariable sv = memberToGroup.get(from);
        return sv != null && sv.recipientAtOtherStatement(from, statementIndex);
    }

    // true when 'from' participated in its group only as a SOURCE and is now being assigned at a different
    // statement: the new value must not join the group as an alias (@Identity verdicts).
    public boolean isSourceAtOtherStatement(int from, String statementIndex) {
        IdSharedVariable sv = memberToGroup.get(from);
        return sv != null && sv.assignments().stream()
                .anyMatch(a -> a.to() == from && !a.statementIndex().equals(statementIndex));
    }

    /*
     Reconstruct the intra-group assignment relations that touch 'primary'. The group stores each 'from ← to'
     once (the collapse's whole point); here we hand back, keyed on the member that is part of 'primary', the
     directed link (reversed when 'primary' owns the to-side, so a parameter reads as '→' and a field as '←').
     Mirrors Graph.virtualModificationEdgeStream for the ≡ groups.
     */
    public Stream<IdLink> assignmentEdgeStream(int primary, IntBiPredicate mediatedHop) {
        Stream.Builder<IdLink> builder = Stream.builder();
        // The primary's faces: the primary plus its whole-object shared-group siblings. A collapsed 'return p'
        // groups the return with 'p', so a field assignment keyed on the sibling ('p.f ← 0:x') belongs to the
        // return, rehomed onto the return's face ('create2.f ← 0:x').
        Collection<Integer> primaryFaces = allShared(primary);
        for (IdSharedVariable sv : new LinkedHashSet<>(memberToGroup.values())) {
            // The group's recorded 'a ← b' assignments form a directed chain; follow it transitively: emit 'm ← t'
            // for every t reachable from m along ←, and its reverse.
            Map<Integer, List<Integer>> fwd = new HashMap<>();
            Map<Integer, List<Integer>> bwd = new HashMap<>();
            // unmediated-only adjacency for the chain-taint rule (task #39): a chain target is emitted
            // MEDIATED only when NO unmediated path reaches it
            Map<Integer, List<Integer>> fwdU = new HashMap<>();
            Map<Integer, List<Integer>> bwdU = new HashMap<>();
            for (IdSharedVariable.Assignment a : sv.assignments()) {
                fwd.computeIfAbsent(a.from(), k -> new ArrayList<>()).add(a.to());
                bwd.computeIfAbsent(a.to(), k -> new ArrayList<>()).add(a.from());
                if (!mediatedHop.test(a.from(), a.to())) {
                    fwdU.computeIfAbsent(a.from(), k -> new ArrayList<>()).add(a.to());
                    bwdU.computeIfAbsent(a.to(), k -> new ArrayList<>()).add(a.from());
                }
            }
            Collection<Integer> emitters = sv.variables();
            Set<Integer> detachedHere = detachedFroms(sv, primary);
            if (!detachedHere.isEmpty()) {
                emitters = new LinkedHashSet<>(sv.variables());
                emitters.addAll(detachedHere);
            }
            for (int m : emitters) {
                // emitM is 'm' keyed onto the primary: 'm' itself when part of the primary, or the sibling-rehomed
                // form ('p.f' -> 'create2.f') when 'm' is a proper field/element of a sibling face.
                int faceM = faceKeyed(m, primary, primaryFaces);
                boolean derivedFace = faceM == NONE;
                // every derived spelling of 'm', not the first: see derivedFacesKeyed
                for (int emitM : faceM != NONE ? Set.of(faceM) : derivedFacesKeyed(m, primary)) {
                // Chain through method-internal locals only when reconstructing the return value (the whole
                // return, or one of its faces) or a parameter (gate NOPDEEP); for a plain local stay shallow.
                int emitPrimary = t.primary(emitM);
                boolean deep = isKind(emitPrimary, Kind.RETURN)
                               || !Gate.isSet("NOPDEEP")
                                  && isKind(emitPrimary, Kind.PARAMETER);
                Set<Integer> fwdReachU = reachable(m, fwdU, deep);
                for (int target : reachable(m, fwd, deep)) {
                    if (emitM != target) {
                        boolean mediatedT = !fwdReachU.contains(target);
                        builder.add(new IdLink(emitM, LinkNatureImpl.IS_ASSIGNED_FROM, target, mediatedT));
                        // alias a to-side ELEMENT face onto its base's assignment sources: 'm ← r[0]' with the
                        // for-each row 'r ← g[0]' equally holds as 'm ← 0:g[0][0]'. Sources only.
                        if (t.kind(target) == Kind.ELEMENT && t.parent(target) != NONE) {
                            int array = t.parent(target);
                            for (int src : ELEMSIB ? assignmentSourcesDeep(array) : assignmentSources(array)) {
                                int tAlt = t.rehome(target, array, src);
                                if (tAlt != target && emitM != tAlt) {
                                    builder.add(new IdLink(emitM, LinkNatureImpl.IS_ASSIGNED_FROM, tAlt, mediatedT));
                                }
                            }
                        }
                        // containment companions, ONLY for a derived slot face: td.variables[0] ∈ td.variables,
                        // td.variables ∋ someSet.
                        if (derivedFace
                            && t.kind(emitM) == Kind.ELEMENT
                            && t.parent(emitM) != NONE && !t.virtual(target)) {
                            builder.add(new IdLink(emitM, LinkNatureImpl.IS_ELEMENT_OF, t.parent(emitM)));
                            builder.add(new IdLink(t.parent(emitM), LinkNatureImpl.CONTAINS_AS_MEMBER, target));
                        }
                    }
                }
                Set<Integer> bwdReachU = reachable(m, bwdU, deep);
                for (int target : reachable(m, bwd, deep)) {
                    if (emitM != target) {
                        boolean mediatedT = !bwdReachU.contains(target);
                        builder.add(new IdLink(emitM, LinkNatureImpl.IS_ASSIGNED_TO, target, mediatedT));
                        // ELEMSIB: the element face aliasing of the forward side, for a recipient element
                        if (ELEMSIB && isElementOfVariable(target)) {
                            for (int src : assignmentSourcesDeep(t.parent(target))) {
                                int tAlt = t.rehome(target, t.parent(target), src);
                                if (tAlt != target && emitM != tAlt) {
                                    builder.add(new IdLink(emitM, LinkNatureImpl.IS_ASSIGNED_TO, tAlt, mediatedT));
                                }
                            }
                        }
                        // RETURN-SPELLING SIBLINGS (gate NORVSP): when the recipient is a RETURN's FIELD FACE, the
                        // same slot's non-return spellings hold the same fact. FIELD FACES only.
                        if (!Gate.isSet("NORVSP")
                            && t.kind(target) == Kind.FIELD
                            && isKind(t.primary(target), Kind.RETURN)) {
                            for (int sib : allShared(target)) {
                                if (sib != target && sib != m && emitM != sib
                                    && !isKind(t.primary(sib), Kind.RETURN)
                                    && !isKind(t.firstRealVariable(sib), Kind.INTERMEDIATE)
                                    && t.kind(sib) == Kind.FIELD) {
                                    builder.add(new IdLink(emitM, LinkNatureImpl.IS_ASSIGNED_TO, sib, mediatedT));
                                }
                            }
                        }
                    }
                }
                if (deep) {
                    // SIBLING RECIPIENTS, one hop (gate NOSIBR): 'method ← y' and 'this.ys[1] ← y' ⟹
                    // 'method → this.ys[1]'.
                    if (!Gate.isSet("NOSIBR")) {
                        Set<Integer> sources = reachable(m, fwd, deep);
                        for (int src : sources) {
                            for (int sib : bwd.getOrDefault(src, List.of())) {
                                if (sib != m && emitM != sib && !sources.contains(sib)
                                    // two index-SPELLINGS of the same slot are not sibling recipients
                                    && !sameArray(sib, m)) {
                                    builder.add(new IdLink(emitM, LinkNatureImpl.IS_ASSIGNED_TO, sib));
                                }
                            }
                        }
                    }
                } else if (!Gate.isSet("NOSIBEQ")) {
                    // CO-RECIPIENT IDENTITY (gate NOSIBEQ), per-statement views: two members DIRECTLY assigned
                    // the same source's value hold the same object. Direct records only; same-base element pairs
                    // excluded.
                    for (int src : fwd.getOrDefault(m, List.of())) {
                        for (int sib : bwd.getOrDefault(src, List.of())) {
                            if (sib != m && emitM != sib && !sameArray(sib, m)) {
                                builder.add(new IdLink(emitM, LinkNatureImpl.makeIdenticalTo(null), sib));
                            }
                        }
                    }
                }
                }
            }
        }
        return builder.build();
    }

    // 'sib instanceof DependentVariable dvS && m instanceof DependentVariable dvM && dvS.arrayVariable() != null
    // && dvS.arrayVariable().equals(dvM.arrayVariable())'
    private boolean sameArray(int sib, int m) {
        return t.kind(sib) == Kind.ELEMENT && t.kind(m) == Kind.ELEMENT
               && t.parent(sib) != NONE && t.parent(sib) == t.parent(m);
    }

    // the detached recipients of 'sv' (see detachedIn) that are part of 'primary'
    private Set<Integer> detachedFroms(IdSharedVariable sv, int primary) {
        Set<Integer> result = new LinkedHashSet<>();
        detachedIn.forEach((v, reps) -> {
            if (reps.contains(sv) && t.isPartOf(primary, v)) result.add(v);
        });
        return result;
    }

    // variables reachable from 'start' along the adjacency map (excluding 'start'). Recurse THROUGH a node that is
    // a pass-through intermediate ($__rv) OR (deep) a plain scalar local variable; never through an array element
    // or any field/parameter/this face (canChainThrough).
    private Set<Integer> reachable(int start, Map<Integer, List<Integer>> adj, boolean deep) {
        Set<Integer> seen = new LinkedHashSet<>();
        Deque<Integer> stack = new ArrayDeque<>(adj.getOrDefault(start, List.of()));
        while (!stack.isEmpty()) {
            int v = stack.pop();
            if (seen.add(v) && canChainThrough(v, deep)) {
                stack.addAll(adj.getOrDefault(v, List.of()));
            }
        }
        return seen;
    }

    // 'm' keyed onto the primary: 'm' itself when it is part of the primary; the sibling-rehomed form when 'm' is a
    // proper field/element of a shared-group sibling of the primary (create2 ≡ p ⇒ 'p.f' -> 'create2.f'); NONE when
    // 'm' belongs to neither. The whole sibling ('p' itself) is skipped.
    private int faceKeyed(int m, int primary, Collection<Integer> faces) {
        if (t.isPartOf(primary, m)) return m;
        for (int face : faces) {
            if (face != primary && m != face && t.isPartOf(face, m)) {
                return t.rehome(m, face, primary);
            }
        }
        return NONE;
    }

    // Fallback for members invisible to faceKeyed: a collapsed construction chain (builder pattern). A member
    // recorded on a sibling's counterpart of a source face 's' of the primary's field 'pf' denotes the same slot as
    // pf's element: rehome it onto pf. Only the SOURCE direction transfers (pf ← s; assignmentSources).
    // Every spelling, not the first, which followed the order in which the members joined (gate FIRSTDERIVEDFACE).
    private static final boolean FIRST_DERIVED_FACE = Gate.isSet("FIRSTDERIVEDFACE");

    private Set<Integer> derivedFacesKeyed(int m, int primary) {
        if (Gate.isSet("NODF")) return Set.of();
        Set<Integer> result = new LinkedHashSet<>();
        derivedFaceKeyed(m, primary, result);
        return result;
    }

    private void derivedFaceKeyed(int m, int primary, Set<Integer> result) {
        // the candidates are the members that are PARTS of the primary, in first-membership order (membersByPrefix)
        for (int pf : membersRootedAt(primary)) {
            if (pf == primary) continue;
            for (int s : assignmentSources(pf)) {
                int root = t.primary(s);
                // an array access on an EXPRESSION base has no primary variable — nothing to rehome the slot onto
                if (root == NONE) continue;
                List<Integer> sourceFaces;
                if (root == s) {
                    // whole-object source: its own faces rehome directly onto pf
                    sourceFaces = List.of(s);
                } else {
                    sourceFaces = new ArrayList<>();
                    for (int sibling : allShared(root)) {
                        sourceFaces.add(t.rehome(s, root, sibling));
                    }
                }
                for (int sFace : sourceFaces) {
                    // m may BE the face itself — the emit loop's emitM != t guard prevents self-links
                    if (t.isPartOf(sFace, m)) {
                        result.add(t.rehome(m, sFace, pf));
                        if (FIRST_DERIVED_FACE) return;
                    }
                }
            }
        }
    }

    // The inverse of derivedFaceKeyed, for modification expansion: 'key' is not itself a group member; its base pf
    // IS a member; rehome the key onto the source-chain sibling faces and return THEIR groups' members.
    public Set<Integer> derivedShared(int key) {
        if (Gate.isSet("NODF")) return Set.of();
        if (memberToGroup.containsKey(key)) return Set.of(); // allShared covers group members
        Set<Integer> result = new LinkedHashSet<>();
        for (int pf : memberToGroup.keySet()) {
            if (pf == key || !t.isPartOf(pf, key)) continue;
            for (int s : assignmentSources(pf)) {
                int root = t.primary(s);
                if (root == NONE || root == s) continue;
                for (int sibling : allShared(root)) {
                    int sFace = t.rehome(s, root, sibling);
                    int candidate = t.rehome(key, pf, sFace);
                    IdSharedVariable sv = memberToGroup.get(candidate);
                    if (sv != null) result.addAll(sv.variables());
                }
            }
        }
        return result;
    }

    // a node we may transitively chain through: a pass-through intermediate ($__rv) always, or (only when 'deep')
    // a bare scalar local variable — never an array element / parameter / this.
    private boolean canChainThrough(int v, boolean deep) {
        if (isKind(lvPrimaryOrNull(v), Kind.INTERMEDIATE)) return true;
        if (!deep) return false;
        if (isLocalVariable(v)) return true;
        // a FOREIGN method's return face in the group is a value pass-through, like a dying local
        if (t.kind(v) == Kind.RETURN) return true;
        // the field face of a DYING LOCAL does not survive into the summary either: bridge it. Plain field only, and
        // only on a real local (not a synthetic LinkVariable).
        if (t.kind(v) == Kind.FIELD) {
            int pr = t.primary(v);
            return isLocalVariable(pr) && !isLinkVariable(pr);
        }
        return false;
    }

    // Util.lvPrimaryOrNull
    private int lvPrimaryOrNull(int v) {
        if (isLocalVariable(v)) return v;
        int p = t.primary(v);
        if (isLocalVariable(p)) return p;
        return NONE;
    }

    // 'instanceof LocalVariable': a plain local, and the LocalVariableImpl subclasses of it (rep, marker,
    // intermediate, functional, applied functional)
    private boolean isLocalVariable(int v) {
        if (v == NONE) return false;
        return switch (t.kind(v)) {
            case LOCAL, SHARED, MARKER, INTERMEDIATE, FUNCTIONAL, APPLIED_FUNCTIONAL -> true;
            default -> false;
        };
    }

    // 'instanceof LinkVariable'
    private boolean isLinkVariable(int v) {
        if (v == NONE) return false;
        return switch (t.kind(v)) {
            case SHARED, MARKER, INTERMEDIATE, FUNCTIONAL, APPLIED_FUNCTIONAL -> true;
            default -> false;
        };
    }

    // 'v instanceof K' for a vertex that may be NONE (null)
    private boolean isKind(int v, Kind kind) {
        return v != NONE && t.kind(v) == kind;
    }

    public boolean isKnown(int from) {
        return memberToGroup.containsKey(from);
    }

    /*
    Persistent prefix index over the group members: scope-chain variable -> members spelled through it. Maintained
    in add() (first-time membership only — a member's prefixes never change) and remove(). Only looked up.
     */
    private Map<Integer, Set<Integer>> membersByPrefix = new HashMap<>();

    public Set<Integer> membersRootedAt(int prefix) {
        return membersByPrefix.getOrDefault(prefix, Set.of());
    }

    private void indexMember(int member) {
        membersByPrefix.computeIfAbsent(member, _ -> new LinkedHashSet<>()).add(member);
        for (int p : t.scopeVariables(member)) {
            membersByPrefix.computeIfAbsent(p, _ -> new LinkedHashSet<>()).add(member);
        }
    }

    private void unindexMember(int member) {
        BiConsumer<Integer, Integer> rm = (p, m) -> {
            Set<Integer> set = membersByPrefix.get(p);
            if (set != null) {
                set.remove(m);
                if (set.isEmpty()) membersByPrefix.remove(p);
            }
        };
        rm.accept(member, member);
        for (int p : t.scopeVariables(member)) rm.accept(p, member);
    }

    public IdSharedVariable groupOf(int variable) {
        return memberToGroup.get(variable);
    }

    /** the group whose representative this is, or null */
    public IdSharedVariable groupWithRep(int rep) {
        return sharedVariablesByName.get(t.key(rep));
    }

    // group members (of ANY group) that are proper fields/elements of 'owner': for the fluent setter, 'this.i'
    // is a member of the {this.i, 0:i} group and therefore invisible under the {return, this} group's rep — but
    // it is a field of the face 'this' and must be discoverable for the field-level mirror (setI.i ← this.i).
    public Stream<Integer> memberFieldsOf(int owner) {
        // membersRootedAt(owner) IS {m : isPartOf(owner, m)}, in first-membership order like the key set
        return membersRootedAt(owner).stream().filter(m -> m != owner);
    }

    // the whole-object group members that 'variable' was (transitively) assigned FROM: for 'return zs' with group
    // {return, zs}, assignmentSources(return) = {zs}. Memoized on the group (task #22); the memo is dropped by every
    // mutator of IdSharedVariable.
    public Set<Integer> assignmentSources(int variable) {
        IdSharedVariable sv = memberToGroup.get(variable);
        if (sv == null) return Set.of();
        return sv.assignmentSources(variable, v -> {
            boolean deep = t.kind(v) == Kind.RETURN;
            Set<Integer> result = new LinkedHashSet<>(reachable(v, sv.forwardAssignments(), deep));
            result.retainAll(sv.variables());
            return result;
        });
    }

    // A member that only appears on the 'to' (upstream) side of its group's assignments is a PURE SOURCE: a pure
    // source must not inherit the rep's incoming edges. Returns false for non-collapsed variables.
    public boolean isPureAssignmentSource(int variable) {
        IdSharedVariable sv = memberToGroup.get(variable);
        if (sv == null) return false;
        boolean appearsAsFrom = sv.assignments().stream().anyMatch(a -> a.from() == variable);
        boolean appearsAsTo = sv.assignments().stream().anyMatch(a -> a.to() == variable);
        return appearsAsTo && !appearsAsFrom;
    }

    public int translateForward(int variable) {
        int translated = t.translate(variable, x -> variableTranslationMap.getOrDefault(x, x));
        // ELEMSIB: the element of an array's rep, when it is a member of the element's group (addElementFaces)
        if (ELEMSIB && t.kind(translated) == Kind.ELEMENT) {
            IdSharedVariable group = memberToGroup.get(translated);
            if (group != null) return group.rep();
        }
        return translated;
    }

    public String print() {
        return sharedVariablesByName.entrySet().stream()
                .map(e -> e.getKey() + ": "
                          + e.getValue().variables().stream().sorted(t::compare)
                                  .map(t::printed)
                                  .collect(Collectors.joining(", ")))
                .collect(Collectors.joining("\n"));
    }

    // the reps of the groups 'variable' was evicted from by a join (empty when none): see detachedIn
    public Set<IdSharedVariable> detachedReps(int variable) {
        return detachedIn.getOrDefault(variable, Set.of());
    }

    /*
     The variables that hold the same object as 'variable' in SOME alternative of an earlier join, but are no
     member of its group any more (see detachedIn): the members detached from 'variable''s group, and when
     'variable' was itself detached, the members of the groups it was detached from.
     */
    public Set<Integer> detachedAliases(int variable) {
        if (evictedFrom.isEmpty()) return Set.of();
        // the groups 'variable' belongs to, now or in some alternative
        Set<IdSharedVariable> groups = new LinkedHashSet<>(evictedFrom.getOrDefault(variable, Set.of())); // PORT: order (HashSet over SharedVariables in the original)
        IdSharedVariable sv = memberToGroup.get(variable);
        if (sv != null) groups.add(sv);
        if (groups.isEmpty()) return Set.of();
        Set<Integer> result = new LinkedHashSet<>();
        for (IdSharedVariable group : groups) {
            if (group != sv) result.addAll(group.variables());
        }
        // and every variable evicted from one of those groups
        evictedFrom.forEach((v, reps) -> {
            for (IdSharedVariable rep : reps) {
                if (groups.contains(rep)) {
                    result.add(v);
                    break;
                }
            }
        });
        result.remove(variable);
        return result;
    }

    // 'variable' is (re)assigned: the assignments it received in earlier alternatives no longer describe it
    public void dropDetached(int variable) {
        if (!evictedFrom.isEmpty()) {
            Set<IdSharedVariable> reps = evictedFrom.get(variable);
            // a group the variable is still the recorded source of holds its OLD object, which a further
            // reassignment does not change (evictSource): only the others go
            if (reps != null && (NO_SRC_EVICT || reps.removeIf(rep -> rep.assignments().stream()
                    .noneMatch(a -> variable == a.to())) && reps.isEmpty())) {
                evictedFrom.remove(variable);
            }
        }
        if (detachedIn.isEmpty()) return;
        Set<IdSharedVariable> detached = detachedIn.remove(variable);
        if (detached != null) {
            for (IdSharedVariable sv : detached) {
                if (sv.assignments().removeIf(a -> variable == a.from())) sv.invalidateMemos();
            }
        }
    }

    /*
     A SOURCE of its group is assigned a new value ('x = p; p = y'): it leaves the group, which keeps holding the
     OLD value. Unlike remove, the records in which it is the source stay: they are how the others still read
     'x ← 0:p'. As a non-member its own extraction no longer sees them.
     */
    public void evictSource(int variable) {
        dropDetached(variable);
        IdSharedVariable sv = memberToGroup.remove(variable);
        if (sv != null) {
            unindexMember(variable);
            sv.removeMemberKeepSourceRecords(variable);
            boolean removed = variableTranslationMap.remove(variable) != null;
            assert removed;
            // the group still holds the object the variable held (detachedAliases)
            evictedFrom.computeIfAbsent(variable, _ -> new LinkedHashSet<>()).add(sv);
        }
    }

    // whether 'variable''s group holds a return value: a return assigned on several paths keeps every value
    public boolean groupHoldsReturnValue(int variable) {
        IdSharedVariable sv = memberToGroup.get(variable);
        return sv != null && sv.variables().stream().anyMatch(v -> isKind(t.primary(v), Kind.RETURN));
    }

    public void remove(int variable) {
        dropDetached(variable);
        if (memberToGroup.remove(variable) != null) {
            unindexMember(variable);
            sharedVariablesByName.values().forEach(g -> g.remove(variable));
            boolean removed = variableTranslationMap.remove(variable) != null;
            assert removed;
        }
    }

    /*
     The JOIN of the groups the alternatives of a statement end with. A group is an identity claim: a member keeps
     its group only when it is in that same group at the end of EVERY alternative (a pure source also when it sits
     in one group wherever it is grouped at all). Any other member is EVICTED from its groups, keeping what each
     alternative knew through a plain graph edge to that alternative's rep: 'x ← rep' where it was assigned from
     the group, 'rep ← x' where it was a source. Pure: the caller adds each alternative's edges to THAT
     alternative's graph and then installs the joined groups (restore).
     */
    public record JoinEdge(int from, int to) { // from ← to
    }

    public record JoinPlan(List<List<JoinEdge>> edgesPerAlternative, State joined) {
    }

    public JoinPlan planJoin(List<State> alternatives) {
        int n = alternatives.size();
        Map<Integer, IdSharedVariable[]> repsOf = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            int ii = i;
            alternatives.get(i).memberToGroup().forEach((member, rep) ->
                    repsOf.computeIfAbsent(member, _ -> new IdSharedVariable[n])[ii] = rep);
        }
        List<List<JoinEdge>> edges = new ArrayList<>();
        for (int i = 0; i < n; i++) edges.add(new ArrayList<>());
        Map<Integer, IdSharedVariable> kept = new LinkedHashMap<>();
        Set<Integer> evicted = new HashSet<>();
        repsOf.forEach((member, reps) -> {
            Set<IdSharedVariable> distinct = new LinkedHashSet<>();
            boolean everywhere = true;
            boolean pureSource = true;
            for (int i = 0; i < n; i++) {
                if (reps[i] == null) {
                    everywhere = false;
                } else {
                    distinct.add(reps[i]);
                    if (isRecipient(alternatives.get(i), reps[i], member)) pureSource = false;
                }
            }
            if (distinct.size() == 1 && (everywhere || pureSource)) {
                kept.put(member, distinct.iterator().next());
            } else {
                evicted.add(member);
                for (int i = 0; i < n; i++) {
                    if (reps[i] == null) continue;
                    // a face of a shared variable is named like the group made for it, so the face reads as its
                    // own rep: an edge from it to itself says nothing
                    if (reps[i].rep() == member) continue;
                    edges.get(i).add(isRecipient(alternatives.get(i), reps[i], member)
                            ? new JoinEdge(member, reps[i].rep()) : new JoinEdge(reps[i].rep(), member));
                }
            }
        });
        // the joined groups: every rep of any alternative (an emptied rep stays known), the kept members, and the
        // records that mention no evicted member
        Map<String, IdSharedVariable> byName = new LinkedHashMap<>();
        Map<IdSharedVariable, IdSharedVariable.Data> data = new LinkedHashMap<>();
        Map<Integer, Set<IdSharedVariable>> detached = new LinkedHashMap<>(); // PORT: order (HashMap over Variables in the original)
        // detached records the alternatives already carried stay detached (their variable is no member)
        Map<Integer, Set<IdSharedVariable>> evictedFrom = new LinkedHashMap<>(); // PORT: order (HashMap over Variables in the original)
        for (State alternative : alternatives) {
            alternative.detachedIn().forEach((v, reps) -> {
                if (!kept.containsKey(v)) detached.computeIfAbsent(v, _ -> new LinkedHashSet<>()).addAll(reps);
            });
            alternative.evictedFrom().forEach((v, reps) ->
                    evictedFrom.computeIfAbsent(v, _ -> new LinkedHashSet<>()).addAll(reps));
        }
        repsOf.forEach((member, reps) -> {
            if (!evicted.contains(member)) return;
            for (IdSharedVariable rep : reps) {
                if (rep != null) evictedFrom.computeIfAbsent(member, _ -> new LinkedHashSet<>()).add(rep);
            }
        });
        for (State alternative : alternatives) {
            alternative.sharedVariablesByName().forEach((name, rep) -> {
                byName.putIfAbsent(name, rep);
                IdSharedVariable.Data joined = data.computeIfAbsent(rep, _ -> new IdSharedVariable.Data());
                IdSharedVariable.Data d = alternative.data().get(rep);
                if (d == null) return;
                for (int v : d.variables()) {
                    if (kept.get(v) == rep) joined.variables().add(v);
                }
                for (IdSharedVariable.Assignment a : d.assignments()) {
                    if (!joined.assignments().contains(a)) joined.assignments().add(a);
                    if (evicted.contains(a.from())) {
                        detached.computeIfAbsent(a.from(), _ -> new LinkedHashSet<>()).add(rep);
                    }
                }
            });
        }
        Map<Integer, Integer> vtm = new HashMap<>();
        Map<Integer, Set<Integer>> prefixes = new HashMap<>();
        kept.forEach((member, rep) -> {
            vtm.put(member, rep.rep());
            prefixes.computeIfAbsent(member, _ -> new LinkedHashSet<>()).add(member);
            for (int pv : t.scopeVariables(member)) {
                prefixes.computeIfAbsent(pv, _ -> new LinkedHashSet<>()).add(member);
            }
        });
        return new JoinPlan(edges, new State(byName, new LinkedHashMap<>(kept), vtm, prefixes, data, detached,
                evictedFrom));
    }

    private static boolean isRecipient(State state, IdSharedVariable rep, int member) {
        IdSharedVariable.Data d = state.data().get(rep);
        return d != null && d.assignments().stream().anyMatch(a -> a.from() == member);
    }

    /*
     Names of reps created while an alternative was linked. Not part of a State: two alternatives start from the
     same state and would otherwise pick the same fresh name for two different groups, which a join (whose graph
     vertices are keyed by name) would then confuse.
     */
    private final Set<String> reservedNames = new HashSet<>();

    /*
     Every rep this object made, by vertex: in the original the rep IS the vertex and carries its group's data (restore
     points it at the state's), so a graph vertex that is a rep answers 'variables()' even after its group was merged
     away. On ids the vertex is a number; this registry gives it back its object.
     */
    private final Map<Integer, IdSharedVariable> reps = new HashMap<>();

    /** The members of the group whose rep is the vertex {@code rep} ({@code SharedVariable.variables()}). */
    public Set<Integer> groupVariables(int rep) {
        IdSharedVariable sv = reps.get(rep);
        return sv == null ? Set.of() : sv.variables();
    }

    /** The names of the groups with their representatives' vertices, for the canonical digest. */
    public Map<String, Integer> groupsByName() {
        Map<String, Integer> result = new LinkedHashMap<>();
        sharedVariablesByName.forEach((name, sv) -> result.put(name, sv.rep()));
        return result;
    }

    private int alternativeDepth;

    public void enterAlternatives() {
        alternativeDepth++;
    }

    public void leaveAlternatives() {
        alternativeDepth--;
    }

    private IdSharedVariable create(int referenceVariable, int firstAssignedTo) {
        String newName = makeName(IdSharedVariable.PREFIX + t.simpleName(referenceVariable));
        // PORT: the table interns by name; when a vertex named newName exists already (a rep of an earlier,
        // merged-away group of that name, or a face spelled like a rep), addShared returns it with its own type,
        // where the original made a new rep, equal by name, with the reference variable's type.
        IdSharedVariable sv = new IdSharedVariable(t.addShared(newName, t.type(referenceVariable)), membershipVersion);
        sharedVariablesByName.put(t.key(sv.rep()), sv);
        reps.put(sv.rep(), sv);
        add(sv, referenceVariable);
        add(sv, firstAssignedTo);
        return sv;
    }

    // REPNAMES, as SharedVariables.makeName
    private static final boolean REP_NAMES = Gate.isSet("REPNAMES") || !Gate.isSet("NOELEMSIB");

    private String makeName(String s) {
        if (REP_NAMES) s = s.replace("[", "⟦").replace("]", "⟧").replace(".", "·");
        int i = 0;
        while (sharedVariablesByName.containsKey(name(s, i)) || reservedNames.contains(name(s, i))) {
            ++i;
        }
        String name = name(s, i);
        if (alternativeDepth > 0) reservedNames.add(name);
        return name;
    }

    private static String name(String s, int i) {
        return s + (i > 0 ? "" + i : "");
    }

    private void add(IdSharedVariable sharedVariable, int variable) {
        sharedVariable.add(variable);
        if (memberToGroup.put(variable, sharedVariable) == null) {
            indexMember(variable); // first-time membership; a member's prefixes never change
        }
        variableTranslationMap.put(variable, sharedVariable.rep());
        if (ELEMSIB) addElementFaces(sharedVariable, variable);
    }

    // 'x = y; ...; x = z' style bridging of two existing groups: fold sv2 into sv1. Members, assignments and
    // member->group/translation entries move; the bridging assignment is recorded on the survivor. sv2's rep is
    // remembered in lastMergedAway so the caller can re-key its graph vertices onto sv1.
    private void merge(IdSharedVariable sv1, IdSharedVariable sv2, int from, int to, String statementIndex) {
        for (int v : sv2.variables()) {
            sv1.add(v);
            memberToGroup.put(v, sv1);
            variableTranslationMap.put(v, sv1.rep());
        }
        if (ELEMSIB) {
            dropOwnFaces(sv1, sv2);
            for (int v : List.copyOf(sv2.variables())) addElementFaces(sv1, v);
        }
        sv1.addAssignments(sv2.assignments());
        sv1.addAssignment(from, to, statementIndex);
        sharedVariablesByName.remove(t.key(sv2.rep()));
        lastMergedAway = sv2;
    }

}
