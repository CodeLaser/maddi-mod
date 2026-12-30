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
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import io.codelaser.maddi.modification.link.impl.core.CoreTable.Kind;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.LinkNatureImpl;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTable;

import static io.codelaser.maddi.modification.link.impl.vertex.VertexTable.NONE;

/**
 * The assignment groups of a link graph, a variant on EquivalenceGroup: the groups of variables that hold one object, each with a representative (a {@link IdSharedVariable}, whose
 * {@link IdSharedVariable#rep()} is the graph's vertex for the group).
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
    // LinkedHashMaps: derivedFacesKeyed/faceKeyed take the FIRST match while iterating — insertion order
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
            Map<Integer, Set<IdSharedVariable>> detached = new LinkedHashMap<>();
            detachedIn.forEach((k, v) -> detached.put(k, new LinkedHashSet<>(v)));
            Map<Integer, Set<IdSharedVariable>> evicted = new LinkedHashMap<>();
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
     DETACHED records: a member evicted by a join (planJoin) is no member of any group any more -- it holds no
     identity with the group -- but the assignments it received in an alternative stay in that group's records,
     so that its own extraction still reconstructs them ('0:p ← 0:p.impliedBy' after 'p = p.impliedBy' in a loop
     body; assignmentEdgeStream). Indexed per variable: its next reassignment (remove) drops them.
     */
    private Map<Integer, Set<IdSharedVariable>> detachedIn = new LinkedHashMap<>();

    /*
     EVICTED members, recipients and sources alike, with the groups they were members of in some alternative of a
     join: they may still hold that group's object, so a modification of one reaches the others
     (detachedAliases). Unlike detachedIn, nothing is extracted from it. Dropped at the variable's next assignment.
     */
    private Map<Integer, Set<IdSharedVariable>> evictedFrom = new LinkedHashMap<>();

    // #158, see isAssignedFrom

    // #77, see evictSource and Graph.mergeEdgeBi

    public Collection<Integer> allShared(int variable) {
        IdSharedVariable sv = memberToGroup.get(variable);
        if (sv == null) return List.of(variable);
        return sv.variables();
    }

    /*
     CodeLaser/maddi-mod#175, the default since 2026-12-17; gate NOELEMSIB: as before it. The group made for an element 'm[i]' and the element face of the group
     of 'm' hold one object. Without this, maddi identified them only when the two reps' names coincided ('$__sv_a[0]',
     the rep made for 'a[0]', is also '$__sv_a' + '[0]'), i.e. when both groups were named after the same variable.
     With it: the rep's element is a member of the element's group (addElementFaces), and element aliasing follows
     the array's whole chain of sources (assignmentEdgeStream).
     */
    private static final boolean ELEMSIB = !Gate.isSet("NOELEMSIB");

    /*
     Gate NOELEMSIB: would joining 'from' and 'to' make one group hold both an object and an element of it ('x' and
     'x[0]', or 'x.array[0][0]', also when the element is spelled through another member or another group's rep)?
     Such a group says the array is its own element. Every expansion round then mirrors its facts one element deeper
     ('$__sv_a[0]...[0].§m'), until the guard degrades the method to a shallow summary (guava
     IterablesTest.testMergeSorted_single, #175, where ImmutableList.of(ImmutableList.of(1, 2, 3)) grouped the
     backing array with its elements). An array that really holds itself ('a[0] = a') loses only that identity:
     the caller keeps the assignment as a plain edge.
     */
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

    /*
     Gate NOELEMSIB: the group of an element read through another name of the array. 'b.variables[1] = t', then
     'r.variables = b.variables' and 'return r.variables[1]': the rep's element, a member of the group of
     'b.variables[1]' (addElementFaces), leads to it. Only for what is read: an element written through another name
     gets a new value, which must not join the group of the old one.
     */
    private IdSharedVariable groupOfReadElement(int v) {
        if (!ELEMSIB || !isElementOfVariable(v)) return null;
        IdSharedVariable arrayGroup = memberToGroup.get(t.parent(v));
        IdSharedVariable group = arrayGroup == null ? null
                : memberToGroup.get(t.rehome(v, t.parent(v), arrayGroup.rep()));
        if (group != null || NO_INDEX_READ) return group;
        IdSharedVariable indexGroup = groupOfIndex(v);
        if (indexGroup == null) return null;
        group = memberToGroup.get(t.element(t.parent(v), indexGroup.rep(), t.type(v)));
        if (group != null || arrayGroup == null) return group;
        return memberToGroup.get(t.element(arrayGroup.rep(), indexGroup.rep(), t.type(v)));
    }

    /*
     CodeLaser/maddi-mod#291, gate NOINDEXREAD: the same for another name of the index: 'int k = key; l[k] = x' and then
     'return l[key]'. The element at the index's rep, 'l[$__sv_k]', is a member of the slot's group (addIndexFace).
     */
    private static final boolean NO_INDEX_READ = Gate.isSet("NOINDEXREAD");

    private IdSharedVariable groupOfIndex(int element) {
        int index = t.indexVertex(element);
        return index == NONE ? null : memberToGroup.get(index);
    }

    /** The elements that are now a member of a group under a name whose index is this variable. */
    List<Integer> elementsAtIndex(int index) {
        return membersByIndex.getOrDefault(index, Set.of()).stream().filter(memberToGroup::containsKey).toList();
    }

    /*
     Whether the slot is one of an array in an array, 't[u][v] = b[u]'. Without its names all that is left is that t and b
     share something, t one level deeper: '∩', which is no dependence. So these keep their names (#295).
     */
    boolean groupHoldsNestedElement(int element) {
        IdSharedVariable group = memberToGroup.get(element);
        // the records too: one that has left the group, at the end of the inner loop, is still how the others are linked
        return group.variables().stream().anyMatch(this::isNestedElement)
               || group.assignments().stream().anyMatch(a -> isNestedElement(a.from()) || isNestedElement(a.to()));
    }

    private boolean isNestedElement(int v) {
        return t.kind(v) == Kind.ELEMENT && isKind(t.parent(v), Kind.ELEMENT);
    }

    /*
     CodeLaser/maddi-mod#295: 'index' is about to get another value, so 'l[index]' will name another slot. The slot is
     still 'l[j]' for every other variable j of the index's group: 'k = key; l[k] = x; k++; return l[key]'. It gets the
     name of one of them, a parameter if there is one, and what was assigned to it.
     */
    void keepNameOfSlot(int element, int index) {
        IdSharedVariable group = memberToGroup.get(element);
        IdSharedVariable indexGroup = memberToGroup.get(index);
        if (group == null || indexGroup == null || indexGroup == group || !isElementOfVariable(element)) return;
        int other = NONE;
        for (int v : indexGroup.variables()) {
            if (v == index || t.kind(v) != Kind.PARAMETER && t.kind(v) != Kind.LOCAL) continue;
            if (other == NONE || t.kind(v) == Kind.PARAMETER && t.kind(other) != Kind.PARAMETER) other = v;
        }
        if (other == NONE) return;
        int name = t.element(t.parent(element), other, t.type(element));
        addFace(group, element, name);
        if (memberToGroup.get(name) != group) return;
        Set<IdSharedVariable.Assignment> present = new HashSet<>(group.assignments());
        List<IdSharedVariable.Assignment> taken = new ArrayList<>();
        for (IdSharedVariable.Assignment a : group.assignments()) {
            if (a.from() != element || a.to() == name) continue;
            var record = new IdSharedVariable.Assignment(name, a.to(), a.statementIndex());
            if (present.add(record)) taken.add(record);
        }
        group.addAssignments(taken);
    }

    /** Two elements, each of an array variable, that are one slot: the array and the index are the same, or in one group. */
    private boolean sameSlot(int element1, int element2) {
        IdSharedVariable array1 = memberToGroup.get(t.parent(element1));
        IdSharedVariable array2 = memberToGroup.get(t.parent(element2));
        if (NO_INDEX_READ) return array1 == array2 && t.sameIndex(element1, element2);
        if (t.parent(element1) != t.parent(element2) && (array1 == null || array1 != array2)) return false;
        if (t.sameIndex(element1, element2)) return true;
        IdSharedVariable index1 = groupOfIndex(element1);
        return index1 != null && index1 == groupOfIndex(element2);
    }

    /*
     'from ← r[0]', where the slot has its value under another name, 'b[0] ← s': the reconstruction walks records, and
     'r[0]' has none. What the slot holds is what 'r[0]' and 'from' hold, so both take its sources. Each record once:
     'r[0]' is a spelling of the slot itself from here on, so the next name the slot is read through takes its records
     too, and they doubled with every name (TestSlotReadThroughManyNames).
     */
    private void takeSourcesOfSlot(IdSharedVariable group, int from, int read) {
        Set<IdSharedVariable.Assignment> present = new HashSet<>(group.assignments());
        List<IdSharedVariable.Assignment> taken = new ArrayList<>();
        for (IdSharedVariable.Assignment a : group.assignments()) {
            if (isElementOfVariable(a.from()) && sameSlot(a.from(), read) && a.to() != read && a.to() != from) {
                for (int recipient : new int[]{read, from}) {
                    var record = new IdSharedVariable.Assignment(recipient, a.to(), a.statementIndex());
                    if (present.add(record)) taken.add(record);
                }
            }
        }
        group.addAssignments(taken);
    }

    /*
     Gate NOELEMSIB: the element 'R[i]' of a group's rep is a member of the group of 'm[i]', for every member 'm' of
     that group, so that the extraction reaches each spelling 'x[i]' of the slot through the rep (expandRepToMembers)
     and a lookup of 'x[i]' finds the group. Two triggers: 'm[i]' joins a group while 'm' is in one ('member' is the
     element), or 'm' joins a group while 'm[i]' is in one ('member' is the array).
     */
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
        if (!NO_INDEX_FACES) addIndexFaces(joined, member);
    }

    /*
     CodeLaser/maddi-mod#289, gate NOINDEXFACES: the same for an index with several names. After 'int k = key' the graph
     has 'arr[k]' at the rep of k's group, 'arr[$__sv_k] ∈ arr', while the group that 'arr[k] = x' makes had 'arr[k]' and x
     only: the slot was two vertices, and x never became an element of the array. The same two triggers: 'm[i]' joins a
     group while 'i' is in one, or 'i' joins a group while 'm[i]' is in one.
     */
    private static final boolean NO_INDEX_FACES = Gate.isSet("NOINDEXFACES");

    private void addIndexFaces(IdSharedVariable joined, int member) {
        if (isElementOfVariable(member)) {
            addIndexFace(joined, member);
        }
        for (int e : List.copyOf(membersByIndex.getOrDefault(member, Set.of()))) {
            IdSharedVariable elementGroup = memberToGroup.get(e);
            if (elementGroup != null && elementGroup != joined) addIndexFace(elementGroup, e);
        }
        if (OUTER_INDEX_FACES) {
            addOuterIndexFace(joined, member);
            for (int m : List.copyOf(membersByOuterIndex.getOrDefault(member, Set.of()))) {
                IdSharedVariable group = memberToGroup.get(m);
                if (group != null && group != joined) addOuterIndexFace(group, m);
            }
        }
    }

    /*
     CodeLaser/maddi-mod#299, on by default since 2026-12-23, opt-out NOOUTERINDEXFACES: the same for an index further out on the path. After
     'int u = key' the graph has 'ms[u].next' at 'ms[$__sv_u].next' and 't[u][v]' at 't[$__sv_u][v]', while the group that
     'ms[u].next = x' makes had 'ms[u].next' and x only.
     */
    // settable for tests, with LinkGraph.LIFT_ASSIGNED
    public static boolean OUTER_INDEX_FACES = !Gate.isSet("NOOUTERINDEXFACES");

    // the members that have this variable as the index of an array further out on their path; as membersByIndex
    private final Map<Integer, Set<Integer>> membersByOuterIndex = new HashMap<>();

    private void addOuterIndexFace(IdSharedVariable group, int member) {
        int face = member;
        for (int scope : t.scopeVariables(member)) {
            int index = t.kind(scope) == Kind.ELEMENT ? t.indexVertex(scope) : NONE;
            IdSharedVariable indexGroup = index == NONE ? null : memberToGroup.get(index);
            if (indexGroup != null && indexGroup != group) face = t.rehome(face, index, indexGroup.rep());
        }
        if (face == member) return;
        int own = t.kind(face) == Kind.ELEMENT ? t.indexVertex(face) : NONE;
        IdSharedVariable ownGroup = own == NONE ? null : memberToGroup.get(own);
        addFace(group, member, face);
        if (ownGroup != null && ownGroup != group) addFace(group, member, t.rehome(face, own, ownGroup.rep()));
    }

    private void addIndexFace(IdSharedVariable group, int element) {
        if (!isElementOfVariable(element)) return; // 'entries()[k]': no array variable to name another element of
        int index = t.indexVertex(element);
        IdSharedVariable indexGroup = index == NONE ? null : memberToGroup.get(index);
        if (indexGroup == null || indexGroup == group) return;
        addFace(group, element, t.element(t.parent(element), indexGroup.rep(), t.type(element)));
        IdSharedVariable arrayGroup = memberToGroup.get(t.parent(element));
        if (arrayGroup != null && arrayGroup != group) {
            addFace(group, element, t.element(arrayGroup.rep(), indexGroup.rep(), t.type(element)));
        }
    }

    // 'R[i]' into 'group', where R is the rep of the array's group: no further faces follow from it
    private void addFace(IdSharedVariable group, int element, IdSharedVariable arrayGroup) {
        addFace(group, element, t.rehome(element, t.parent(element), arrayGroup.rep()));
    }

    private void addFace(IdSharedVariable group, int element, int face) {
        if (face == element || memberToGroup.containsKey(face)) return;
        group.add(face);
        memberToGroup.put(face, group);
        indexMember(face);
        variableTranslationMap.put(face, group.rep());
        facesToRekey.add(face);
    }

    /*
     The faces added since the last call. 'array ∋ a[count]' makes the vertex '$__sv_array[count]'; when 'a[count]'
     then gets a group, the vertex has to move onto the group's rep, as a joining variable's own vertices do. Left
     behind, the slot is two vertices: one is an element of the array, the other has the value's links, and nothing
     goes from one to the other (guava, Iterators.partitionImpl, with REPNAMES: the list lost the iterator's elements).
     */
    private final List<Integer> facesToRekey = new ArrayList<>();

    List<Integer> consumeFacesToRekey() {
        if (facesToRekey.isEmpty()) return List.of();
        List<Integer> list = List.copyOf(facesToRekey);
        facesToRekey.clear();
        return list;
    }

    /*
     A face of the rep of either side ('R1[i]' sitting in the element's group sv2, or 'R2[i]' in sv1) becomes, once the
     two merge, an element of the merged group inside that group: the array identified with its own element. The
     element's §m is then mirrored one level deeper every expansion round ('$__sv_a[0]...[0].§m'), until the guard
     (guava IterablesTest.testMergeSorted_single, #175). Such a face adds nothing the members do not already say:
     drop it.
     */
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

    /*
     CodeLaser/maddi-mod#195, opt-in gate FIELDFACEEXPAND (any value but 'from'): a member that is a FIELD face of another rep is expanded too,
     not only an element face. Guava's TypeTable.resolveInternal: the group of 'forDependants.map' had the members
     '$__sv_typeTable.map' and '$__c5.typeTable.map'; the first stayed unexpanded, both were refused by the return
     filter, and 'rawType ∈ 1:forDependants.map.§<$$>s[-2]' never reached the summary. It does not settle the
     TypeResolver cycle. Opt-in, as REPFIELDFACE was (#169): it makes TestReturnThisOrRecursiveField's 'basic'
     @Dependent, the right answer, but TestWholeObjectNull's '<init>(1:r)' becomes E? until the nullability pass
     tells an array's slots apart.
     */
    private static final boolean FIELD_FACES_EVERYWHERE = Gate.isSet("FIELDFACEEXPAND")
                                                         && !"from".equals(Gate.get("FIELDFACEEXPAND"));
    /*
     CodeLaser/maddi-mod#297, on by default since 2026-12-23, opt-out NOOWNFIELDFACES: only where a variable looks for the vertices that are its own
     (IdFollowGraph's from-side). On the far side of a link every name of the slot is another link, and vavr's
     LinkedHashMap.of(k1, v1, k2, v2) went from 0.3 M to over the work ceiling of 10 M.
     */
    public static final boolean FIELD_FACES_FROM = !FIELD_FACES_EVERYWHERE && !Gate.isSet("NOOWNFIELDFACES");

    private boolean fieldFaces = FIELD_FACES_EVERYWHERE;

    boolean fieldFacesForOwnNames() {
        return FIELD_FACES_FROM && fieldFaces;
    }

    // the expansion with or without the field faces of other reps; returns what it was
    boolean setFieldFaces(boolean on) {
        boolean before = fieldFaces;
        fieldFaces = on;
        return before;
    }

    private boolean isElementFaceOfRep(int v) {
        Kind kind = t.kind(v);
        if (kind != Kind.ELEMENT && !(fieldFaces && kind == Kind.FIELD)) return false;
        // or at a rep as its index (addIndexFaces), which a variable's links showed as 'b[$__sv_off]' (#289)
        if (hasRepIndex(v)) return true;
        for (int a = t.parent(v); a != NONE; ) {
            if (t.kind(a) == Kind.SHARED || hasRepIndex(a)) return true;
            a = t.kind(a) == Kind.ELEMENT || t.kind(a) == Kind.FIELD ? t.parent(a) : NONE;
        }
        return false;
    }

    private boolean hasRepIndex(int v) {
        int index = t.kind(v) == Kind.ELEMENT ? t.indexVertex(v) : NONE;
        return index != NONE && t.kind(index) == Kind.SHARED;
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
    /*
     The own names (#297) of a group whose members are faces of other groups are not cached while they are being expanded, so
     every path to a group expands it again, and each level compares its names pairwise. With groups of groups that has no
     bound: one analysis spent minutes in one call. Past this many steps the caller takes the names without the field faces,
     as before #297. -Dmaddi.ownNamesCeiling, 0 for none.
     */
    static final int OWN_NAMES_CEILING = Integer.getInteger("maddi.ownNamesCeiling", 1_000_000);
    private long ownNamesSteps;

    static final class TooManyOwnNames extends RuntimeException {
        TooManyOwnNames() {
            super("own names", null, false, false);
        }
    }

    void startOwnNames() {
        ownNamesSteps = 0;
    }

    private void countOwnNames(long steps) {
        ownNamesSteps += steps;
        if (OWN_NAMES_CEILING > 0 && ownNamesSteps > OWN_NAMES_CEILING) throw new TooManyOwnNames();
    }

    /*
     SHORTSCOPES (CodeLaser/maddi-mod#209): 'x.parent.first' next to '$__sv_p.first', where 'x.parent' is in the group of '$__sv_p', is the same
     slot a second time: what the second expands to includes the first.
     */
    private Set<Integer> withoutRespelled(Set<Integer> members) {
        Set<List<Integer>> fields = new HashSet<>();
        for (int m : members) {
            if (t.kind(m) == Kind.FIELD && t.parent(m) != NONE) fields.add(List.of(t.parent(m), t.fieldOf(m)));
        }
        Set<Integer> result = new LinkedHashSet<>();
        for (int m : members) {
            if (t.kind(m) == Kind.FIELD && !t.virtual(m) && t.parent(m) != NONE) {
                IdSharedVariable scope = memberToGroup.get(t.parent(m));
                if (scope != null && !expanding.contains(scope.rep())
                    && fields.contains(List.of(scope.rep(), t.fieldOf(m)))) continue;
            }
            result.add(m);
        }
        return result;
    }

    /*
     Groups whose members are faces of other groups were expanded again along every path to them. The answer depends on the
     memberships, and on which of the reps that the group can reach are being expanded: it is kept for those. It comes with the
     steps it took, which count again each time, so that the own names stop at the same point as without this memory.
     */
    private record FacesKey(int rep, boolean fieldFaces, Set<Integer> expanding) {
    }

    private record Faces(List<Integer> names, long steps) {
    }

    private final Map<FacesKey, Faces> facesMemory = new HashMap<>();
    private final Map<Integer, Set<Integer>> reachableReps = new HashMap<>();
    private long facesVersion = -1;
    /** Tests: without, every expansion is computed. */
    public static volatile boolean rememberFaces = true;

    Stream<Integer> expandFaces(int rep, Function<Integer, Stream<Integer>> expand) {
        if (!rememberFaces || !ELEMSIB || expanding.contains(rep)) return computeFaces(rep, expand);
        if (facesVersion != membershipVersion[0]) {
            facesMemory.clear();
            reachableReps.clear();
            facesVersion = membershipVersion[0];
        }
        Set<Integer> cutShort = Set.of();
        if (!expanding.isEmpty()) {
            cutShort = new HashSet<>(expanding);
            cutShort.retainAll(reachableReps(rep));
        }
        FacesKey key = new FacesKey(rep, fieldFaces, cutShort);
        Faces known = facesMemory.get(key);
        if (known != null) {
            if (known.steps > 0) countOwnNames(known.steps);
            return known.names.stream();
        }
        long before = ownNamesSteps;
        List<Integer> names = computeFaces(rep, expand).toList();
        facesMemory.put(key, new Faces(names, fieldFacesForOwnNames() ? ownNamesSteps - before : 0));
        return names.stream();
    }

    // the reps in the names of the members, in the names of the members of those, ...
    private Set<Integer> reachableReps(int rep) {
        Set<Integer> known = reachableReps.get(rep);
        if (known != null) return known;
        Set<Integer> reached = new HashSet<>();
        Deque<Integer> todo = new ArrayDeque<>();
        todo.add(rep);
        while (!todo.isEmpty()) {
            for (int member : groupVariables(todo.remove())) {
                addRepsIn(member, reached, todo);
                IdSharedVariable scope = t.parent(member) == NONE ? null : memberToGroup.get(t.parent(member));
                if (scope != null && reached.add(scope.rep())) todo.add(scope.rep());
            }
        }
        reachableReps.put(rep, reached);
        return reached;
    }

    private void addRepsIn(int name, Set<Integer> reached, Deque<Integer> todo) {
        for (int x = name; x != NONE; x = t.parent(x)) {
            if (t.kind(x) == Kind.SHARED && reached.add(x)) todo.add(x);
            if (t.kind(x) == Kind.ELEMENT && t.indexVertex(x) != NONE) addRepsIn(t.indexVertex(x), reached, todo);
        }
    }

    private Stream<Integer> computeFaces(int rep, Function<Integer, Stream<Integer>> expand) {
        Set<Integer> all = groupVariables(rep);
        if (!ELEMSIB) return all.stream();
        if (!expanding.add(rep)) return all.stream().filter(m -> !isElementFaceOfRep(m));
        Set<Integer> members = IdGraph.shortScopes ? withoutRespelled(all) : all;
        try {
            Set<Integer> alternatives = fieldFaces ? alternativesOfReturn(members) : Set.of();
            List<Integer> spelled = members.stream()
                    .flatMap(m -> !isElementFaceOfRep(m) ? Stream.of(m) : alternatives.isEmpty() ? expand.apply(m)
                            : expand.apply(m).filter(e -> alternatives.stream().noneMatch(a -> t.isPartOf(a, e))))
                    .distinct().toList();
            if (!fieldFaces) return spelled.stream();
            if (fieldFacesForOwnNames()) countOwnNames(1 + (long) spelled.size() * spelled.size());
            // an object is no part of itself: 'x.delegate' next to a member 'x.delegate.delegate' is the same slot named
            // through two alternatives, and naming it so again every round has no end (TestAdapterChainGrowth)
            return spelled.stream().filter(e -> all.contains(e)
                    || spelled.stream().noneMatch(o -> !o.equals(e) && (t.isPartOf(o, e) || t.isPartOf(e, o))))
                    .toList().stream();
        } finally {
            expanding.remove(rep);
        }
    }

    /*
     'if (c) return new V(in); return other;': 'list' of the return variable is that of the new object or that of
     'other', one group for each return statement, and the two faces are one slot of the return variable: they are in one
     group. A slot of one alternative does not get the name of another, or 'in' would be 'other.list'
     (TestFieldOfCallResultModified). So when faces in this group come from several alternatives of a return variable,
     what the variable was given is no scope for them; with only one ('basic' in TestReturnThisOrRecursiveField), it is.
     */
    private Set<Integer> alternativesOfReturn(Set<Integer> members) {
        Map<Integer, Set<Integer>> repsPerReturn = null;
        for (int face : members) {
            if (t.kind(face) != Kind.FIELD && t.kind(face) != Kind.ELEMENT) continue;
            int root = t.parent(face);
            while (root != NONE && (t.kind(root) == Kind.ELEMENT || t.kind(root) == Kind.FIELD)) root = t.parent(root);
            if (root == NONE || t.kind(root) != Kind.SHARED) continue;
            for (int member : groupVariables(root)) {
                if (t.kind(member) != Kind.RETURN) continue;
                if (repsPerReturn == null) repsPerReturn = new LinkedHashMap<>();
                repsPerReturn.computeIfAbsent(member, _ -> new LinkedHashSet<>()).add(root);
            }
            for (Map.Entry<Integer, Set<IdSharedVariable>> entry : detachedIn.entrySet()) {
                if (t.kind(entry.getKey()) != Kind.RETURN) continue;
                for (IdSharedVariable group : entry.getValue()) {
                    if (group.rep() != root) continue;
                    if (repsPerReturn == null) repsPerReturn = new LinkedHashMap<>();
                    repsPerReturn.computeIfAbsent(entry.getKey(), _ -> new LinkedHashSet<>()).add(root);
                }
            }
        }
        if (repsPerReturn == null) return Set.of();
        Set<Integer> alternatives = new LinkedHashSet<>();
        for (Set<Integer> reps : repsPerReturn.values()) {
            if (reps.size() < 2) continue;
            for (int rep : reps) {
                for (int member : groupVariables(rep)) if (t.kind(member) != Kind.RETURN) alternatives.add(member);
            }
        }
        return alternatives;
    }

    // assignmentSources along the whole chain of assignments, for every member (not memoized: element aliasing only)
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
             reconstruction walks records, not memberships (assignmentEdgeStream); #158.
             */
            IdSharedVariable.Assignment a = new IdSharedVariable.Assignment(from, to, statementIndex);
            if (!sv1.assignments().contains(a)) sv1.addAssignment(from, to, statementIndex);
            return null; // already in the same group
        }
        if (sv1 == null) {
            if (t.typeOrder(t.type(from), t.type(sv2.rep())) < 0) {
                return joinUnderItsType(from, sv2, from, to, statementIndex);
            }
            add(sv2, from);
            sv2.addAssignment(from, to, statementIndex);
            return sv2;
        }
        if (sv2 == null) {
            if (t.typeOrder(t.type(to), t.type(sv1.rep())) < 0) {
                return joinUnderItsType(to, sv1, from, to, statementIndex);
            }
            add(sv1, to);
            sv1.addAssignment(from, to, statementIndex);
            return sv1;
        }
        // merge 2 groups: sv2 folds into sv1; the caller must re-key sv2's graph vertices onto sv1
        // (Graph.mergeEdgeBi does, via lastMergedAway)
        int byType = IdGraph.GROUPS_DEPTH ? t.typeOrder(t.type(sv2.rep()), t.type(sv1.rep())) : 0;
        if (byType < 0 || byType == 0 && olderThan(sv2, sv1)) {
            // the group that stays is the one whose type comes first, not the one on the assigned side
            merge(sv2, sv1, from, to, statementIndex);
            return sv2;
        }
        merge(sv1, sv2, from, to, statementIndex);
        return sv1;
    }

    /*
     GROUPTYPEMIN (the default since 2026-12-12, Bart; notes section 39, the second
     hypothesis of the theorem on groups). A group has the type of a member and its virtual fields follow that type. At the making of a group and at the merge of
     two, the type that comes first in the fixed order stays (GROUPSFIRST=depth); a variable that joined an
     existing group left the group's type as it was, so the type followed the order of arrival: {a, b} joined by
     c had the type of a or b, {c, a} joined by b that of c when c's comes first. With the gate a joining
     variable whose type comes first gets a representative of its own type, and the group merges into it.
     */
    /*
     MERGEOLDEST (the default since 2026-12-12, Bart; notes section 39). Of two groups of one type that merge, the one on the assigned
     side stayed, so the representative that survives followed the order of the statement's edges. The join of
     alternatives (planJoin) keeps a member whose representative is the same object in every alternative, so it
     kept and evicted other members in another order (TestLoopLocalEdgeOrder, Guava's Stats.meanOf). With the gate
     the group that was made first stays.
     */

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
        IdSharedVariable sv = repObject(t.addShared(newName, t.type(joining)));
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
    One runtime slot must be ONE group. In a collapsed builder chain
    ({$__c0, $__rv2, $__rv6, b} whole-object-grouped), the setter calls group the slot under one spelling
    ($__sv_j: {$__c0.j, $__rv2.j}, carrying '← $_ce1') while a later build()/read spells the same slot through
    another sibling ('b.j'). A plain memberToGroup lookup misses, and a PARALLEL, disconnected group forms
    ({b.j, r.i}) — the slot's knowledge never reaches the reader (the builder-chain ce-constants loss;
    same disease as the ThrowingFunction rep-vs-face disconnection). Resolution: when a field face has no
    direct group, try the same field spelled through each whole-object group sibling of its scope; on a hit,
    the face JOINS that group (one slot, one group) and the hit is returned.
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

    // true when 'from' participated in its group only as a SOURCE ('method ← from' at an earlier statement) and
    // is now being assigned at a different statement: the group's past knowledge stays valid for the OLD value,
    // but the new value must not join the group as an alias (a re-assigned parameter must not make
    // 'method ← 0:amb' collapse into an identity pool with the parameter's original value; @Identity verdicts).
    public boolean isSourceAtOtherStatement(int from, String statementIndex) {
        IdSharedVariable sv = memberToGroup.get(from);
        return sv != null && sv.sourceAtOtherStatement(from, statementIndex);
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
        List<DerivedFace> derivedFaces = null;
        for (IdSharedVariable sv : new LinkedHashSet<>(memberToGroup.values())) {
            // the group's assignment maps, made for the first member that is spelled on the primary: most groups have none
            boolean mapsMade = false;
            // The group's recorded 'a ← b' assignments form a directed chain; follow it transitively: emit 'm ← t'
            // for every t reachable from m along ←, and its reverse.
            Map<Integer, List<Integer>> fwd = new HashMap<>();
            Map<Integer, List<Integer>> bwd = new HashMap<>();
            // unmediated-only adjacency for the chain-taint rule (task #39): a chain target is emitted
            // MEDIATED only when NO unmediated path reaches it
            Map<Integer, List<Integer>> fwdU = new HashMap<>();
            Map<Integer, List<Integer>> bwdU = new HashMap<>();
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
                if (derivedFace && derivedFaces == null) derivedFaces = derivedFacesOf(primary);
                Set<Integer> spellings = derivedFace ? derivedFacesKeyed(m, derivedFaces) : Set.of(faceM);
                if (spellings.isEmpty()) continue;
                if (!mapsMade) {
                    mapsMade = true;
                    for (IdSharedVariable.Assignment a : sv.assignments()) {
                        fwd.computeIfAbsent(a.from(), k -> new ArrayList<>()).add(a.to());
                        bwd.computeIfAbsent(a.to(), k -> new ArrayList<>()).add(a.from());
                        if (!mediatedHop.test(a.from(), a.to())) {
                            fwdU.computeIfAbsent(a.from(), k -> new ArrayList<>()).add(a.to());
                            bwdU.computeIfAbsent(a.to(), k -> new ArrayList<>()).add(a.from());
                        }
                    }
                }
                for (int emitM : spellings) {
                // Chain through method-internal locals only when reconstructing the return value (the whole
                // return, or one of its faces) or a parameter; for a plain local stay shallow.
                int emitPrimary = t.primary(emitM);
                boolean deep = isKind(emitPrimary, Kind.RETURN)
                               || isKind(emitPrimary, Kind.PARAMETER);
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
                        // RETURN-SPELLING SIBLINGS: when the recipient is a RETURN's FIELD FACE, the
                        // same slot's non-return spellings hold the same fact. FIELD FACES only.
                        if (t.kind(target) == Kind.FIELD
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
                    // SIBLING RECIPIENTS, one hop: 'method ← y' and 'this.ys[1] ← y' ⟹
                    // 'method → this.ys[1]'.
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
                } else {
                    // CO-RECIPIENT IDENTITY, per-statement views: two members DIRECTLY assigned
                    // the same source's value hold the same object. Direct records only; same-base element pairs
                    // excluded.
                    for (int src : fwd.getOrDefault(m, List.of())) {
                        for (int sib : bwd.getOrDefault(src, List.of())) {
                            if (sib != m && emitM != sib && !sameArray(sib, m)) {
                                // with '≡?' (decision 15): what the table gives for 'm ← src → sib'
                                builder.add(new IdLink(emitM, LinkNatureImpl.SAME ? LinkNatureImpl.MAY_BE_SAME
                                        : LinkNatureImpl.makeIdenticalTo(null), sib));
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
    // a pass-through intermediate ($__rv) — filtered downstream, and would otherwise break a chain
    // (makeFromGet.t ← $__rv ← box.t) — OR a plain scalar local variable, to bridge an assignment chain through
    // method-internal locals (return ← ttt ← tt ← 0:t collapses to method ← 0:t; the locals are filtered
    // downstream). The dimension guard is 'canChainThrough': never recurse through an array element
    // (DependentVariable) or any field/parameter/this face, which would link mismatched dimensions
    // (crashes on grid[0][0]/varargs).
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
    // proper field/element of a shared-group sibling of the primary (create2 ≡ p ⇒ 'p.f' -> 'create2.f'); null when
    // 'm' belongs to neither. The whole sibling ('p' itself, m.equals(face)) is skipped: its whole-object edge is
    // already emitted from the primary's own member, and rehoming it would produce a self-link.
    private int faceKeyed(int m, int primary, Collection<Integer> faces) {
        if (t.isPartOf(primary, m)) return m;
        for (int face : faces) {
            if (face != primary && m != face && t.isPartOf(face, m)) {
                return t.rehome(m, face, primary);
            }
        }
        return NONE;
    }

    // Fallback for members invisible to faceKeyed: a collapsed construction chain (builder pattern). The primary's
    // FIELD 'pf' (ldIn.variables) was assigned from a source face 's' ($__rv137.variables) whose scope root
    // ($__rv137, the build() result) is whole-object-grouped with the chain intermediates ($__c122 .. $__rv135).
    // A member recorded on a sibling's counterpart of 's' ($__rv124.variables[1], grouped with 'matrix' by the
    // fluent set(1, matrix)) denotes the same slot as pf's element: rehome it onto pf (ldIn.variables[1]), so the
    // slot links (ldIn.variables[1] ← matrix) survive the collapse. Only the SOURCE direction transfers
    // (pf ← s; assignmentSources), mirroring the memberFieldsOf projection: source knowledge flows to the
    // recipient, never the reverse.
    /*
     Every spelling, not the first (gate FIRSTDERIVEDFACE to go back). The first followed the order in which the
     members joined, so the order of a statement's edges: of 'rv.yIntercept ← this.x' and 'rv.inverse ← this',
     'this.x' was keyed 'rv.yIntercept' (on itself: no link) when that group came first and 'rv.inverse.x' when
     the other did, and only then the summary had 'rv.inverse.x → rv.yIntercept' (Guava,
     LinearTransformation's createInverse, notes section 39). All of them is also the monotone answer: one more
     member gives one more spelling and takes none away.
     */
    private static final boolean FIRST_DERIVED_FACE = Gate.isSet("FIRSTDERIVEDFACE");

    // 'part', a part of the primary, was assigned from 'source': what is part of the source has a spelling on the primary
    private record DerivedFace(int source, int part) {
    }

    // the same for all members of all groups: made once per primary
    private List<DerivedFace> derivedFacesOf(int primary) {
        Set<DerivedFace> result = new LinkedHashSet<>();
        // the candidates are the members that are PARTS of the primary, in first-membership order (membersByPrefix)
        for (int pf : membersRootedAt(primary)) {
            if (pf == primary) continue;
            for (int s : assignmentSources(pf)) {
                int root = t.primary(s);
                // an array access on an EXPRESSION base has no primary variable — nothing to rehome the slot onto
                if (root == NONE) continue;
                if (root == s) {
                    // whole-object source: its own faces rehome directly onto pf
                    result.add(new DerivedFace(s, pf));
                } else {
                    for (int sibling : allShared(root)) {
                        result.add(new DerivedFace(t.rehome(s, root, sibling), pf));
                    }
                }
            }
        }
        return List.copyOf(result);
    }

    private Set<Integer> derivedFacesKeyed(int m, List<DerivedFace> derivedFaces) {
        Set<Integer> result = new LinkedHashSet<>();
        for (DerivedFace face : derivedFaces) {
            // m may BE the face itself — the emit loop's emitM != t guard prevents self-links
            if (t.isPartOf(face.source, m)) {
                result.add(t.rehome(m, face.source, face.part));
                if (FIRST_DERIVED_FACE) break;
            }
        }
        return result;
    }

    // The inverse of derivedFacesKeyed, for modification expansion: 'key' (ldIn.variables[1], modified through a
    // functional-interface call) is not itself a group member — the DV on the recipient never existed as a graph
    // vertex. Its base pf (ldIn.variables) IS a member; rehome the key onto the source-chain sibling faces
    // ($__rv124.variables[1]) and return THEIR groups' members ({matrix, 0:ld.variables[1], ...}): they denote the
    // same runtime slot, so a modification of the key is a modification of each of them.
    public Set<Integer> derivedShared(int key) {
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

    // a node we may transitively chain through: a pass-through intermediate ($__rv) always, or (only when 'deep',
    // i.e. reconstructing a summary endpoint) a bare scalar local variable — never an array element (dimension
    // guard) / parameter / this, which are summary endpoints themselves.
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
        // and an element of a dying local array: 'a[0] = x; return a[0]' returns x (CodeLaser/maddi-mod#255)
        if (CHAIN_ELEMENT && t.kind(v) == Kind.ELEMENT) {
            int pr = t.primary(v);
            return isLocalVariable(pr) && !isLinkVariable(pr);
        }
        return false;
    }

    /** #255, the default since 2026-12-22; opt-out NOCHAINELEMENT. */
    private static final boolean CHAIN_ELEMENT = !Gate.isSet("NOCHAINELEMENT");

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
    Persistent prefix index over the group members: scope-chain variable -> members spelled through it.
    Rebuilding this per statement inside drainDirtyVariables was 46% of the drain's CPU on fernflower
    (asprof 2026-08-05); membership mutations are rare, per-statement drains are not. Maintained in
    add() (first-time membership only — a member's prefixes never change) and remove().
     */
    private Map<Integer, Set<Integer>> membersByPrefix = new HashMap<>();

    public Set<Integer> membersRootedAt(int prefix) {
        return membersByPrefix.getOrDefault(prefix, Set.of());
    }

    // the elements that were ever a member, by the variable that is their index: a cache over the whole method, not part
    // of the state that is saved and restored; memberToGroup says which of them are members now
    private final Map<Integer, Set<Integer>> membersByIndex = new HashMap<>();

    private void indexMember(int member) {
        int elementIndex = t.kind(member) == Kind.ELEMENT ? t.indexVertex(member) : NONE;
        if (elementIndex != NONE) membersByIndex.computeIfAbsent(elementIndex, _ -> new LinkedHashSet<>()).add(member);
        if (OUTER_INDEX_FACES) {
            for (int p : t.scopeVariables(member)) {
                int index = t.kind(p) == Kind.ELEMENT ? t.indexVertex(p) : NONE;
                if (index != NONE) membersByOuterIndex.computeIfAbsent(index, _ -> new LinkedHashSet<>()).add(member);
            }
        }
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

    // the lookup of groupOfWithSiblingSpelling without its join: the group 'v' would be found in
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
    // {return, zs}, assignmentSources(return) = {zs}. Knowledge attached to a source (its §m equivalences, its
    // field-precise links) legitimately transfers to the recipient; the reverse direction does not (a pure source
    // must not inherit the recipient's links, see isPureAssignmentSource).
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

    // A member that only appears on the 'to' (upstream) side of its group's assignments is a PURE SOURCE: a value
    // that flows into the collapsed variable, not a recipient of it. When 'x ← alternative' collapses {x, alternative}
    // and x also has 'x ← optional.§x', the rep carries 'rep ← optional.§x' — an edge that belongs to the recipient
    // (x, and whatever x flows into, e.g. the return), NOT to the source 'alternative'. So a pure source must not
    // inherit the rep's incoming edges; its own extraction stays empty. Returns false for non-collapsed variables.
    /*
     CodeLaser/maddi-mod#285, on by default since 2026-12-28, opt-out NOLEFTBEHIND: a source whose recipient was reassigned stays
     in the group, alone and without a record, and the group keeps the edges of the recipient that left: 'eff.lower ← 0:range.lower', 'eff.lower ← INSTANCE', then 'eff = ..', and
     '0:range.lower → group' was read as '0:range.lower → INSTANCE' (guava's ContiguousSet.create). A member is a recipient only
     when a record says so. Not for primitives: no modification travels through them, so the wrong direction does no harm, while leaving
     the link out can: the engine keeps one label per pair, and 'x → group' may have replaced a true 'x ← constant', which then comes
     and goes between the rounds of a recursive group (TestRecursiveGroupReproduces). For objects that can still happen in
     principle; the corpora have no such group. Settable for tests.
     */
    public static boolean LEFT_BEHIND = !Gate.isSet("NOLEFTBEHIND");

    public boolean isPureAssignmentSource(int variable) {
        IdSharedVariable sv = memberToGroup.get(variable);
        if (sv == null) return false;
        boolean appearsAsFrom = sv.assignments().stream().anyMatch(a -> a.from() == variable);
        boolean appearsAsTo = sv.assignments().stream().anyMatch(a -> a.to() == variable);
        return (appearsAsTo || LEFT_BEHIND && !isPrimitive(variable)) && !appearsAsFrom;
    }

    private boolean isPrimitive(int variable) {
        int type = t.type(variable);
        return type != VertexTable.NONE && t.arrays(type) == 0 && t.typeFlag(type, VertexTable.T_PRIMITIVE);
    }

    public int translateForward(int variable) {
        int translated = t.translate(variable, x -> variableTranslationMap.getOrDefault(x, x));
        // ELEMSIB: the element of an array's rep, when it is a member of the element's group (addElementFaces)
        if (ELEMSIB && (t.kind(translated) == Kind.ELEMENT || OUTER_INDEX_FACES && t.kind(translated) == Kind.FIELD)) {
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
     'variable' was itself detached, the members of the groups it was detached from. A modification of 'variable'
     may be a modification of each of them: 'if (pred == null) first = succ; ... succ.pred = pred;' modifies the
     object 'first' holds on the path through the then-block (guava's LinkedHashMultimap.MultimapIterationChain).
     */
    public Set<Integer> detachedAliases(int variable) {
        if (evictedFrom.isEmpty()) return Set.of();
        // the groups 'variable' belongs to, now or in some alternative
        Set<IdSharedVariable> groups = new LinkedHashSet<>(evictedFrom.getOrDefault(variable, Set.of()));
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
            if (reps != null && (reps.removeIf(rep -> rep.assignments().stream()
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
     A SOURCE of its group is assigned a new value ('x = p; p = y', 'x = h.next; h.next = y', 'x = a[i]; a[i] = y'):
     it leaves the group, which keeps holding the OLD value. Unlike remove, the records in which it is the source
     stay: they are how the others still read 'x ← 0:p' (assignmentEdgeStream walks records, not memberships). As a
     non-member its own extraction no longer sees them, and its new value no longer reaches the group's rep.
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

    public Set<Integer> members() {
        return memberToGroup.keySet();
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
     The JOIN of the groups the alternatives of a statement end with. A group is an identity claim: its members
     hold the same object. So a member keeps its group only when it is in that same group at the end of EVERY
     alternative (a pure source -- a member that was only ever assigned FROM -- also when it sits in one group
     wherever it is grouped at all: 'this.f = in' in one branch does not make 'in' anything else in another).
     Any other member is EVICTED from its groups: merging the groups instead ('m = c ? a : b' does that within
     one statement) claimed that the values of different alternatives are one object -- false identities that
     reach the callers through summaries (fernflower's SwitchHelper.JavacSwitchCandidate lost the constructor's
     own assignments to them). An evicted member keeps what each alternative knew through a plain graph edge to
     that alternative's rep: 'x ← rep' where it was assigned from the group, 'rep ← x' where it was a source (the
     shape mergeEdgeBi already uses for a source assigned at another statement). Pure: the caller adds each
     alternative's edges to THAT alternative's graph (composed with the other alternatives' facts, an edge would
     derive what no execution does) and then installs the joined groups (restore).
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
            if (distinct.size() == 1 && (everywhere || pureSource || onlyThere(alternatives, reps, member))) {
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
        Map<Integer, Set<IdSharedVariable>> detached = new LinkedHashMap<>();
        // detached records the alternatives already carried stay detached (their variable is no member)
        Map<Integer, Set<IdSharedVariable>> evictedFrom = new LinkedHashMap<>();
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
        // what each joined group holds already: a list scan per assignment was quadratic (#268)
        Map<IdSharedVariable.Data, Set<IdSharedVariable.Assignment>> joinedAssignments = new IdentityHashMap<>();
        for (State alternative : alternatives) {
            alternative.sharedVariablesByName().forEach((name, rep) -> {
                byName.putIfAbsent(name, rep);
                IdSharedVariable.Data joined = data.computeIfAbsent(rep, _ -> new IdSharedVariable.Data());
                IdSharedVariable.Data d = alternative.data().get(rep);
                if (d == null) return;
                for (int v : d.variables()) {
                    if (kept.get(v) == rep) joined.variables().add(v);
                }
                Set<IdSharedVariable.Assignment> present = joinedAssignments.computeIfAbsent(joined,
                        _ -> new HashSet<>(joined.assignments()));
                for (IdSharedVariable.Assignment a : d.assignments()) {
                    if (present.add(a)) joined.assignments().add(a);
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

    /*
     CodeLaser/maddi-mod#209, on by default, opt-out NOARMNAMES: a member that starts at a rep that was made in one alternative, or at
     a call result or a new object of it. The other alternatives do not know the name: they cannot disagree on what it holds, and its group
     is no false identity. Evicted, each of the names of one slot became a vertex, linked to all the others: where
     siblings and parents point at each other, '$__sv_prev.parent.first', '$__sv_next.prev.parent.first', ... Settable for tests.
     */
    public static volatile boolean armNames = !Gate.isSet("NOARMNAMES");

    private boolean onlyThere(List<State> alternatives, IdSharedVariable[] reps, int member) {
        if (!armNames) return false;
        int root = t.primary(member);
        if (root == NONE || root == member) return false;
        Kind kind = t.kind(root);
        if (kind != Kind.SHARED && kind != Kind.INTERMEDIATE) return false;
        for (int i = 0; i < reps.length; i++) {
            if (reps[i] != null) continue;
            State other = alternatives.get(i);
            if (kind == Kind.SHARED ? other.sharedVariablesByName().containsKey(t.key(root))
                    : other.memberToGroup().containsKey(root) || other.membersByPrefix().containsKey(root)) return false;
        }
        return true;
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
     Every rep this object made, by vertex, so that a graph vertex that is a rep can be asked for its members even after
     its group was merged away.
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

    public boolean inAlternatives() {
        return alternativeDepth > 0;
    }

    /*
     On by default since 2026-12-23, opt-out NOONEREPOBJECT: one object stands for a rep in every copy of the state (see IdSharedVariable), also when a
     name is used again and the table returns the vertex of an earlier rep. With a second object for that vertex, a join
     kept one Data for the two, and installed it in one of them: a detached record that pointed at the other one was
     dropped from a group nobody reads, and stayed in the live one (guava's PreconditionsTest.allSignatures; found by
     the rust workspace, whose core knows a group by its vertex).
     */
    private static final boolean ONE_REP_OBJECT = !Gate.isSet("NOONEREPOBJECT");

    private IdSharedVariable repObject(int vertex) {
        IdSharedVariable known = ONE_REP_OBJECT ? reps.get(vertex) : null;
        if (known == null) return new IdSharedVariable(vertex, membershipVersion);
        // the content of the earlier group is that of the states that hold it
        known.setData(new IdSharedVariable.Data());
        return known;
    }

    private IdSharedVariable create(int referenceVariable, int firstAssignedTo) {
        String newName = makeName(IdSharedVariable.PREFIX + t.simpleName(referenceVariable));
        // the table interns by name; when a vertex named newName exists already (a rep of an earlier,
        // merged-away group of that name, or a face spelled like a rep), addShared returns it with its own type,
        // not the reference variable's
        IdSharedVariable sv = repObject(t.addShared(newName, t.type(referenceVariable)));
        sharedVariablesByName.put(t.key(sv.rep()), sv);
        reps.put(sv.rep(), sv);
        add(sv, referenceVariable);
        add(sv, firstAssignedTo);
        return sv;
    }

    /*
     #175, gate REPNAMES, and part of ELEMSIB, which states the identity that the name coincidence stood for: a rep's name keeps no '[', ']' or '.', so that the rep made for 'a[0]' cannot be
     the spelling of element 0 of the rep of 'a' ('$__sv_a[0]'): variables of one name are one vertex.
     */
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
