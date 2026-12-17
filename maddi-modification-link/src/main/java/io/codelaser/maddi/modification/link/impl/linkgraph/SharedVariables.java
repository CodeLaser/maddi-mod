package io.codelaser.maddi.modification.link.impl.linkgraph;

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
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.variable.DependentVariable;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.modification.common.AnalysisHelper;
import io.codelaser.maddi.cst.api.variable.LocalVariable;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.LinkNatureImpl;
import io.codelaser.maddi.modification.link.impl.LinkVariable;
import io.codelaser.maddi.modification.link.impl.localvar.IntermediateVariable;
import io.codelaser.maddi.modification.link.impl.localvar.SharedVariable;
import io.codelaser.maddi.modification.link.impl.translate.VariableTranslationMap;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.variable.Link;
import io.codelaser.maddi.modification.prepwork.variable.ReturnVariable;
import io.codelaser.maddi.modification.prepwork.variable.impl.LinksImpl;

// variant on EquivalenceGroup, to be used for equivalent SharedVariable objects
public class SharedVariables {
    private final Runtime runtime;
    // LinkedHashMaps: derivedFaceKeyed/faceKeyed take the FIRST match while iterating — insertion order
    // (statement-deterministic) must decide, not hash order (TestModificationBasics m∩copy flickered)
    private Map<String, SharedVariable> sharedVariablesByName = new LinkedHashMap<>();
    private Map<Variable, SharedVariable> memberToGroup = new LinkedHashMap<>();
    private VariableTranslationMap variableTranslationMap;

    /*
     Bumped whenever a member joins or leaves a group, or a state is installed: what a rep expands to
     (expandFaces, Graph.expandRepToMembers) depends on the memberships only, so a memo of expansions is valid
     while this does not move (CodeLaser/maddi-mod#188). Every membership change goes through this class. One
     counter per THREAD, not per object: the reps are shared by every copy of a graph (a branch, the state before
     a statement), and installing another copy's state re-points them at that copy's members (restore). The
     copies of one method's graph are all on the thread that links the method.
     */
    private static final ThreadLocal<long[]> MEMBERSHIP_VERSION = ThreadLocal.withInitial(() -> new long[1]);

    public static long membershipVersion() {
        return MEMBERSHIP_VERSION.get()[0];
    }

    private static void bumpMembershipVersion() {
        MEMBERSHIP_VERSION.get()[0]++;
    }

    public SharedVariables(Runtime runtime) {
        this.runtime = runtime;
        variableTranslationMap = new VariableTranslationMap(runtime);
    }

    /*
     The groups as they stand at one point of the method, detached from this object: a branch of an if/else (or
     a switch case, a loop body) is linked from a copy of the state before the statement, so that one branch's
     reassignment cannot evict what a sibling branch recorded. The reps are shared by every copy (a rep is a
     name: a graph vertex, equal by name); each copy owns its own Data, which restore() points the reps at.
     */
    public record State(Map<String, SharedVariable> sharedVariablesByName,
                        Map<Variable, SharedVariable> memberToGroup,
                        VariableTranslationMap variableTranslationMap,
                        Map<Variable, Set<Variable>> membersByPrefix,
                        Map<SharedVariable, SharedVariable.Data> data,
                        Map<Variable, Set<SharedVariable>> detachedIn,
                        Map<Variable, Set<SharedVariable>> evictedFrom) {
        public State copy() {
            Map<Variable, Set<SharedVariable>> detached = new HashMap<>();
            detachedIn.forEach((k, v) -> detached.put(k, new LinkedHashSet<>(v)));
            Map<Variable, Set<SharedVariable>> evicted = new HashMap<>();
            evictedFrom.forEach((k, v) -> evicted.put(k, new LinkedHashSet<>(v)));
            Map<Variable, Set<Variable>> prefixes = new HashMap<>();
            membersByPrefix.forEach((k, v) -> prefixes.put(k, new LinkedHashSet<>(v)));
            Map<SharedVariable, SharedVariable.Data> dataCopy = new LinkedHashMap<>();
            data.forEach((sv, d) -> dataCopy.put(sv, d.copy()));
            return new State(new LinkedHashMap<>(sharedVariablesByName), new LinkedHashMap<>(memberToGroup),
                    variableTranslationMap.copy(), prefixes, dataCopy, detached, evicted);
        }
    }

    /** An independent copy of the current groups. */
    public State snapshot() {
        Map<SharedVariable, SharedVariable.Data> data = new LinkedHashMap<>();
        sharedVariablesByName.values().forEach(sv -> data.put(sv, sv.data()));
        return new State(sharedVariablesByName, memberToGroup, variableTranslationMap, membersByPrefix, data,
                detachedIn, evictedFrom).copy();
    }

    /** The current state itself, not a copy: this object must not be used again before the next restore. */
    public State detach() {
        Map<SharedVariable, SharedVariable.Data> data = new LinkedHashMap<>();
        sharedVariablesByName.values().forEach(sv -> data.put(sv, sv.data()));
        return new State(sharedVariablesByName, memberToGroup, variableTranslationMap, membersByPrefix, data,
                detachedIn, evictedFrom);
    }

    /** Install a state; it is owned by this object from now on (pass a copy to keep using it). */
    public void restore(State state) {
        assert lastMergedAway == null;
        bumpMembershipVersion();
        sharedVariablesByName = state.sharedVariablesByName();
        memberToGroup = state.memberToGroup();
        variableTranslationMap = state.variableTranslationMap();
        membersByPrefix = state.membersByPrefix();
        detachedIn = state.detachedIn();
        evictedFrom = state.evictedFrom();
        state.data().forEach(SharedVariable::setData);
    }

    /*
     DETACHED records: a member evicted by a join (planJoin) is no member of any group any more -- it holds no
     identity with the group -- but the assignments it received in an alternative stay in that group's records,
     so that its own extraction still reconstructs them ('0:p ← 0:p.impliedBy' after 'p = p.impliedBy' in a loop
     body; assignmentEdgeStream). Indexed per variable: its next reassignment (remove) drops them.
     */
    private Map<Variable, Set<SharedVariable>> detachedIn = new HashMap<>();

    /*
     EVICTED members, recipients and sources alike, with the groups they were members of in some alternative of a
     join: they may still hold that group's object, so a modification of one reaches the others
     (detachedAliases). Unlike detachedIn, nothing is extracted from it. Dropped at the variable's next assignment.
     */
    private Map<Variable, Set<SharedVariable>> evictedFrom = new HashMap<>();

    // CodeLaser/maddi-mod#158, see isAssignedFrom
    private static final boolean NO_RECORD_SAME_GROUP = Gate.isSet("NORECORDSAMEGROUP");

    // CodeLaser/maddi-mod#77, see evictSource and Graph.mergeEdgeBi
    private static final boolean NO_SRC_EVICT = Gate.isSet("NOSRCEVICT");

    /*
     SVCANONDIGEST (diagnostic, notes section 37): a group written by its members, not by its name, which is that
     of the first assignment to arrive. '$__sv_x' becomes '$__SV{<first member by name>}'.
     */
    public java.util.function.UnaryOperator<String> canonicalNames() {
        List<String> names = new ArrayList<>(sharedVariablesByName.keySet());
        names.sort(java.util.Comparator.<String>comparingInt(String::length).reversed().thenComparing(java.util.Comparator.<String>naturalOrder()));
        Map<String, String> canonical = new LinkedHashMap<>();
        for (String name : names) {
            SharedVariable sv = sharedVariablesByName.get(name);
            // a member spelled through no representative first: a name through another group's name follows the
            // order again, and in a group that holds its own face it never ends
            List<String> printed = sv.variables().stream().map(LinkGraph::canonicalVertexPrinter).sorted().toList();
            String first = printed.stream().filter(p -> !p.contains(SharedVariable.PREFIX)).findFirst()
                    .orElse(printed.isEmpty() ? "" : printed.getFirst());
            canonical.put(sv.simpleName(), "$__SV{" + first + "}");
        }
        List<Map.Entry<java.util.regex.Pattern, String>> patterns = new ArrayList<>();
        canonical.forEach((name, to) -> patterns.add(Map.entry(
                java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(name) + "(?![A-Za-z0-9_])"),
                java.util.regex.Matcher.quoteReplacement(to))));
        return s -> {
            if (!s.contains(SharedVariable.PREFIX)) return s;
            String now = s;
            for (int round = 0; round < 4 && now.contains(SharedVariable.PREFIX); round++) {
                for (Map.Entry<java.util.regex.Pattern, String> p : patterns) {
                    now = p.getKey().matcher(now).replaceAll(p.getValue());
                }
            }
            return now;
        };
    }

    public Collection<Variable> allShared(Variable variable) {
        SharedVariable sv = memberToGroup.get(variable);
        if(sv == null) return List.of(variable);
        return sv.variables();
    }

    /*
     Gate NOELEMSIB: would joining 'from' and 'to' make one group hold both an object and an element of it ('x' and
     'x[0]', or 'x.array[0][0]', also when the element is spelled through another member or another group's rep)?
     Such a group says the array is its own element. Every expansion round then mirrors its facts one element deeper
     ('$__sv_a[0]...[0].§m'), until the guard degrades the method to a shallow summary (guava
     IterablesTest.testMergeSorted_single, #175, where ImmutableList.of(ImmutableList.of(1, 2, 3)) grouped the
     backing array with its elements). An array that really holds itself ('a[0] = a') loses only that identity:
     the caller keeps the assignment as a plain edge.
     */
    public boolean wouldHoldOwnElement(Variable from, Variable to) {
        if (!ELEMSIB) return false;
        // the groups isAssignedFrom will find, a sibling spelling included ('iterables.element.array' is in the
        // group of 'iterable0.array' when 'iterables.element' and 'iterable0' are one object)
        SharedVariable g1 = groupOf(from, true);
        SharedVariable g2 = groupOf(to, true);
        if (g2 == null) g2 = groupOfReadElement(to);
        if (g1 != null && g1 == g2) return false;
        Set<Variable> members = new HashSet<>();
        members.add(from);
        members.add(to);
        if (g1 != null) members.addAll(g1.variables());
        if (g2 != null) members.addAll(g2.variables());
        Set<Variable> spellings = new HashSet<>();
        for (Variable m : members) spellings.add(translateForward(m));
        for (Variable m : members) {
            boolean belowElement = false;
            for (Variable c = m; ; ) {
                if (c instanceof DependentVariable) belowElement = true;
                Variable next = c instanceof DependentVariable dv ? dv.arrayVariable()
                        : c instanceof FieldReference fr ? fr.scopeVariable() : null;
                if (next == null) break;
                if (belowElement && (members.contains(next) || spellings.contains(translateForward(next)))) {
                    return true;
                }
                c = next;
            }
        }
        return false;
    }

    /*
     GROUPSFIRST=depth (section 37): a group has the type of one of its members, and its virtual fields follow
     that type ('§<$$>' or '§s<$$>'). Which member must not follow the order of arrival: the type that comes first
     in one fixed order of types.
     */
    private int typeOrder(io.codelaser.maddi.cst.api.type.ParameterizedType a,
                          io.codelaser.maddi.cst.api.type.ParameterizedType b) {
        if (a == null || b == null) return a == b ? 0 : a == null ? 1 : -1;
        if (a.equals(b)) return 0;
        // the more specific of the two first ('II' before 'Object' for 'ii = (II) o'): the object is at least that
        boolean aTakesB, bTakesA;
        try {
            aTakesB = a.isAssignableFrom(runtime, b);
            bTakesA = b.isAssignableFrom(runtime, a);
        } catch (RuntimeException e) {
            aTakesB = bTakesA = false;
        }
        if (aTakesB != bTakesA) return aTakesB ? 1 : -1;
        return a.detailedString().compareTo(b.detailedString());
    }

    // GROUPTRACE=<part of a variable's name>[;<part>]: what an assignment between two variables does to the groups (diagnostic)
    private static final String GROUP_TRACE = Gate.get("GROUPTRACE");

    public SharedVariable isAssignedFrom(Variable from, Variable to, String statementIndex) {
        String ff = from.fullyQualifiedName(), tf = to.fullyQualifiedName();
        if (GROUP_TRACE == null || GROUP_TRACE.isEmpty() || java.util.Arrays.stream(GROUP_TRACE.split(";"))
                .noneMatch(part -> ff.contains(part) || tf.contains(part))) {
            return isAssignedFrom0(from, to, statementIndex);
        }
        SharedVariable g1 = groupOf(from), g2 = groupOf(to);
        SharedVariable r = isAssignedFrom0(from, to, statementIndex);
        System.out.println("GROUPTRACE\t" + statementIndex + "\t" + from + " : " + from.parameterizedType()
                           + "\t-> " + to + " : " + to.parameterizedType()
                           + "\twas " + (g1 == null ? "-" : g1 + " : " + g1.parameterizedType())
                           + " | " + (g2 == null ? "-" : g2 + " : " + g2.parameterizedType())
                           + "\tnow " + (r == null ? "-" : r + " : " + r.parameterizedType() + " " + r.variables()));
        return r;
    }

    private SharedVariable isAssignedFrom0(Variable from, Variable to, String statementIndex) {
        joinedBySpelling = false;
        SharedVariable sv1 = groupOfWithSiblingSpelling(from);
        boolean joined1 = joinedBySpelling;
        joinedBySpelling = false;
        SharedVariable sv2 = groupOfWithSiblingSpelling(to);
        if (sv2 == null && (sv2 = groupOfReadElement(to)) != null) {
            takeSourcesOfSlot(sv2, from, (DependentVariable) to);
            add(sv2, to);
            joinedBySpelling = true;
        }
        boolean joined2 = joinedBySpelling;
        if (sv1 == null && sv2 == null) {
            SharedVariable sv = Graph.GROUPS_DEPTH && typeOrder(to.parameterizedType(), from.parameterizedType()) < 0
                    ? create(to, from) : create(from, to);
            sv.addAssignment(from, to, statementIndex);
            return sv;
        }
        if (sv1 == sv2) {
            if (joined1 || joined2) {
                // one side entered the group as a sibling spelling of a member ('b.stringSet' joining
                // {$__rv6.stringSet, 0:in} because b ≡ $__rv6): the assignment hop must still be recorded —
                // reachable() walks these records, and without it the chain to the group's true sources
                // (0:in) breaks at the joined spelling. Returning the group also re-keys both sides' graph
                // vertices onto the rep (the sv==null path asserts there are none).
                sv1.addAssignment(from, to, statementIndex);
                return sv1;
            }
            /*
             Already in the same group: no change of membership, but the assignment is recorded all the same. The
             reconstruction walks records, not memberships (assignmentEdgeStream). Without the record, of a
             callee's 'rv ← oc', 'rv.f ← oc', 'rv.f.g ← oc' the first to arrive made oc a member and was recorded,
             and the others, their ends now in one group, left no trace: which link the summary kept depended on
             what else was in the group, and a larger group gave fewer links (CodeLaser/maddi-mod#158, guava's
             TypeResolver alternating between two summaries with MONOTABLE=sim). Two spellings of one slot now read
             both ways ('writeReturn.t ← 0:box.t' and '→'). Gate NORECORDSAMEGROUP restores the old behaviour.
             */
            if (!NO_RECORD_SAME_GROUP) {
                SharedVariable.Assignment a = new SharedVariable.Assignment(from, to, statementIndex);
                if (!sv1.assignments().contains(a)) sv1.addAssignment(from, to, statementIndex);
            }
            return null; // already in the same group
        }
        if (sv1 == null) {
            if (GROUP_TYPE_MIN && typeOrder(from.parameterizedType(), sv2.parameterizedType()) < 0) {
                return joinUnderItsType(from, sv2, from, to, statementIndex);
            }
            add(sv2, from);
            sv2.addAssignment(from, to, statementIndex);
            return sv2;
        }
        if (sv2 == null) {
            if (GROUP_TYPE_MIN && typeOrder(to.parameterizedType(), sv1.parameterizedType()) < 0) {
                return joinUnderItsType(to, sv1, from, to, statementIndex);
            }
            add(sv1, to);
            sv1.addAssignment(from, to, statementIndex);
            return sv1;
        }
        // merge 2 groups: sv2 folds into sv1; the caller must re-key sv2's graph vertices onto sv1
        // (Graph.mergeEdgeBi does, via lastMergedAway)
        int byType = Graph.GROUPS_DEPTH ? typeOrder(sv2.parameterizedType(), sv1.parameterizedType()) : 0;
        if (byType < 0 || byType == 0 && MERGE_OLDEST && olderThan(sv2, sv1)) {
            // the group that stays is the one whose type comes first, not the one on the assigned side
            merge(sv2, sv1, from, to, statementIndex);
            return sv2;
        }
        merge(sv1, sv2, from, to, statementIndex);
        return sv1;
    }

    /*
    One runtime slot must be ONE group (gate NOSIBFACE). In a collapsed builder chain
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

    private SharedVariable groupOfWithSiblingSpelling(Variable v) {
        SharedVariable direct = memberToGroup.get(v);
        if (direct != null) return direct;
        SharedVariable g = groupOfSibling(v);
        if (g != null) {
            add(g, v);
            joinedBySpelling = true;
        }
        return g;
    }

    // the lookup of groupOfWithSiblingSpelling without its join: the group 'v' would be found in
    private SharedVariable groupOf(Variable v, boolean viaSibling) {
        SharedVariable direct = memberToGroup.get(v);
        return direct != null || !viaSibling ? direct : groupOfSibling(v);
    }

    /*
     Gate NOELEMSIB: the group of an element read through another name of the array. 'b.variables[1] = t', then
     'r.variables = b.variables' and 'return r.variables[1]': the rep's element, a member of the group of
     'b.variables[1]' (addElementFaces), leads to it. Only for what is read: an element written through another name
     gets a new value, which must not join the group of the old one.
     */
    private SharedVariable groupOfReadElement(Variable v) {
        if (!ELEMSIB || !(v instanceof DependentVariable dv) || dv.arrayVariable() == null) return null;
        SharedVariable arrayGroup = memberToGroup.get(dv.arrayVariable());
        if (arrayGroup == null) return null;
        Variable face = new VariableTranslationMap(runtime).put(dv.arrayVariable(), arrayGroup)
                .translateVariableRecursively(dv);
        return memberToGroup.get(face);
    }

    /*
     'from ← r[0]', where the slot has its value under another name, 'b[0] ← s': the reconstruction walks records, and
     'r[0]' has none. What the slot holds is what 'r[0]' and 'from' hold, so both take its sources.
     */
    private void takeSourcesOfSlot(SharedVariable group, Variable from, DependentVariable read) {
        SharedVariable arrayGroup = memberToGroup.get(read.arrayVariable());
        for (SharedVariable.Assignment a : List.copyOf(group.assignments())) {
            if (a.from() instanceof DependentVariable dv && dv.arrayVariable() != null
                && memberToGroup.get(dv.arrayVariable()) == arrayGroup
                && dv.indexExpression().equals(read.indexExpression())
                && !a.to().equals(read) && !a.to().equals(from)) {
                group.addAssignment(read, a.to(), a.statementIndex());
                group.addAssignment(from, a.to(), a.statementIndex());
            }
        }
    }

    private SharedVariable groupOfSibling(Variable v) {
        if (Gate.isSet("NOSIBFACE")) return null;
        if (SLOT_CONGRUENCE && !slotTakesPart(v)) return null;
        if (SLOT_CANON) return groupOfSlot(v);
        if (v instanceof FieldReference fr && fr.scopeVariable() != null) {
            SharedVariable scopeGroup = memberToGroup.get(fr.scopeVariable());
            if (scopeGroup != null) {
                for (Variable sib : scopeGroup.variables()) {
                    if (sib.equals(fr.scopeVariable())) continue;
                    VariableTranslationMap vtm = new VariableTranslationMap(runtime);
                    vtm.put(fr.scopeVariable(), sib);
                    Variable spelled = vtm.translateVariableRecursively(v);
                    if (SLOT_CONGRUENCE && !slotTakesPart(spelled)) continue;
                    SharedVariable g = memberToGroup.get(spelled);
                    if (g != null) return g;
                }
            }
        }
        return null;
    }

    // the group representative that was discarded by the most recent isAssignedFrom-triggered merge; the caller
    // (Graph.mergeEdgeBi) consumes it to re-key that rep's graph vertices onto the surviving group's rep
    private SharedVariable lastMergedAway;

    public SharedVariable consumeLastMergedAway() {
        SharedVariable sv = lastMergedAway;
        lastMergedAway = null;
        return sv;
    }

    // true when 'from' is being reassigned (it already recipient-participates in an assignment at a different
    // statement), as opposed to a multi-valued assignment where 'from' is assigned several values in one statement.
    public boolean isReassignment(Variable from, String statementIndex) {
        SharedVariable sv = memberToGroup.get(from);
        return sv != null && sv.recipientAtOtherStatement(from, statementIndex);
    }

    // true when 'from' participated in its group only as a SOURCE ('method ← from' at an earlier statement) and
    // is now being assigned at a different statement: the group's past knowledge stays valid for the OLD value,
    // but the new value must not join the group as an alias (a re-assigned parameter must not make
    // 'method ← 0:amb' collapse into an identity pool with the parameter's original value; @Identity verdicts).
    public boolean isSourceAtOtherStatement(Variable from, String statementIndex) {
        SharedVariable sv = memberToGroup.get(from);
        return sv != null && sv.assignments().stream()
                .anyMatch(a -> a.to().equals(from) && !a.statementIndex().equals(statementIndex));
    }

    /*
     Reconstruct the intra-group assignment relations that touch 'primary'. The group stores each 'from ← to'
     once (the collapse's whole point); here we hand back, keyed on the member that is part of 'primary', the
     directed link (reversed when 'primary' owns the to-side, so a parameter reads as '→' and a field as '←').
     Mirrors Graph.virtualModificationEdgeStream for the ≡ groups.
     */
    public Stream<Link> assignmentEdgeStream(Variable primary,
                                             BiPredicate<Variable, Variable> mediatedHop) {
        Stream.Builder<Link> builder = Stream.builder();
        // The primary's faces: the primary plus its whole-object shared-group siblings. A collapsed 'return p'
        // groups the return with 'p', so a field assignment keyed on the sibling ('p.f ← 0:x') belongs to the
        // return, rehomed onto the return's face ('create2.f ← 0:x').
        Collection<Variable> primaryFaces = allShared(primary);
        for (SharedVariable sv : new LinkedHashSet<>(memberToGroup.values())) {
            // The group's recorded 'a ← b' assignments form a directed chain; an intermediate ($__rv) merged in
            // the middle (makeFromGet.t ← $__rv ← box.t) breaks a direct pair once it is filtered out downstream.
            // So follow the chain transitively: emit 'm ← t' for every t reachable from m along ←, and its reverse.
            Map<Variable, List<Variable>> fwd = new HashMap<>();
            Map<Variable, List<Variable>> bwd = new HashMap<>();
            // unmediated-only adjacency for the chain-taint rule (task #39): a chain target is emitted
            // MEDIATED only when NO unmediated path reaches it — an unmediated path is genuine declared-type
            // coupling, and coupling (the consumer's conservative side) must win over provenance
            Map<Variable, List<Variable>> fwdU = new HashMap<>();
            Map<Variable, List<Variable>> bwdU = new HashMap<>();
            for (SharedVariable.Assignment a : sv.assignments()) {
                fwd.computeIfAbsent(a.from(), k -> new ArrayList<>()).add(a.to());
                bwd.computeIfAbsent(a.to(), k -> new ArrayList<>()).add(a.from());
                if (!mediatedHop.test(a.from(), a.to())) {
                    fwdU.computeIfAbsent(a.from(), k -> new ArrayList<>()).add(a.to());
                    bwdU.computeIfAbsent(a.to(), k -> new ArrayList<>()).add(a.from());
                }
            }
            Collection<Variable> emitters = sv.variables();
            Set<Variable> detachedHere = detachedFroms(sv, primary);
            if (!detachedHere.isEmpty()) {
                emitters = new LinkedHashSet<>(sv.variables());
                emitters.addAll(detachedHere);
            }
            for (Variable m : emitters) {
                // emitM is 'm' keyed onto the primary: 'm' itself when part of the primary, or the sibling-rehomed
                // form ('p.f' -> 'create2.f') when 'm' is a proper field/element of a sibling face.
                Variable faceM = faceKeyed(m, primary, primaryFaces);
                boolean derivedFace = faceM == null;
                // every derived spelling of 'm', not the first: see derivedFacesKeyed
                for (Variable emitM : faceM != null ? List.of(faceM) : derivedFacesKeyed(m, primary)) {
                // Chain through method-internal locals only when reconstructing the return value (the whole
                // return, or one of its faces — 'justJ.j'): there a chain of assignments
                // (return ← ttt ← tt ← 0:t; justJ.j ← b.j ← 0:jp) must collapse to the summary form
                // ('method ← 0:t', 'justJ.j ← 0:jp'). For field/parameter endpoints the field-precise link
                // already arrives via the always-chained pass-through intermediates ($__rv), and bridging locals
                // there would add a spurious primary-level shortcut (makeFromGet ≈ 0:box). For a plain local 'm'
                // (per-statement view) we also stay shallow, preserving the collapse's dedup ('ttt ← tt', not
                // the transitive 'ttt ← 0:t').
                boolean deep = Util.primary(emitM)
                        instanceof ReturnVariable
                        // parameters are summary endpoints too: '0:in → v → this.f' must reach the
                        // field for the parameter's summary (var-transparency). Gate NOPDEEP.
                        || !Gate.isSet("NOPDEEP")
                           && Util.primary(emitM) instanceof ParameterInfo;
                Set<Variable> fwdReachU = reachable(m, fwdU, deep);
                for (Variable t : reachable(m, fwd, deep)) {
                    if (!emitM.equals(t)) {
                        boolean mediatedT = !fwdReachU.contains(t);
                        builder.add(new LinksImpl.LinkImpl(emitM, LinkNatureImpl.IS_ASSIGNED_FROM, t, mediatedT));
                        // alias a to-side ELEMENT face onto its base's assignment sources: 'm ← r[0]' with the
                        // for-each row 'r ← g[0]' equally holds as 'm ← 0:g[0][0]' — the local face (r) dies at
                        // summary time, the parameter face survives. Sources only: a recipient sibling of the
                        // base may be reassigned later and must not be aliased.
                        if (t instanceof DependentVariable dvT
                            && dvT.arrayVariable() != null) {
                            // gate NOELEMSIB: along the whole chain ('a ← b ← 0:in' gives 'm ← 0:in[0]', not only
                            // the local 'b[0]'), as a return's sources are
                            for (Variable src : ELEMSIB ? assignmentSourcesDeep(dvT.arrayVariable())
                                    : assignmentSources(dvT.arrayVariable())) {
                                VariableTranslationMap aliasTm = new VariableTranslationMap(runtime);
                                aliasTm.put(dvT.arrayVariable(), src);
                                Variable tAlt = aliasTm.translateVariableRecursively(t);
                                if (!tAlt.equals(t) && !emitM.equals(tAlt)) {
                                    builder.add(new LinksImpl.LinkImpl(emitM, LinkNatureImpl.IS_ASSIGNED_FROM, tAlt,
                                            mediatedT));
                                }
                            }
                        }
                        // containment companions, ONLY for a derived slot face (a real slot vertex gets
                        // 'slot ∈ container' from the graph and 'container ∋ value' from sub-propagation;
                        // a derived face — td.variables[0] ← someSet, rehomed across the collapsed builder
                        // chain — bypasses both): td.variables[0] ∈ td.variables, td.variables ∋ someSet.
                        if (derivedFace
                            && emitM instanceof DependentVariable dv
                            && dv.arrayVariable() != null && !Util.virtual(t)) {
                            builder.add(new LinksImpl.LinkImpl(dv, LinkNatureImpl.IS_ELEMENT_OF, dv.arrayVariable()));
                            builder.add(new LinksImpl.LinkImpl(dv.arrayVariable(), LinkNatureImpl.CONTAINS_AS_MEMBER, t));
                        }
                    }
                }
                Set<Variable> bwdReachU = reachable(m, bwdU, deep);
                for (Variable t : reachable(m, bwd, deep)) {
                    if (!emitM.equals(t)) {
                        boolean mediatedT = !bwdReachU.contains(t);
                        builder.add(new LinksImpl.LinkImpl(emitM, LinkNatureImpl.IS_ASSIGNED_TO, t, mediatedT));
                        // gate NOELEMSIB: the element face aliasing of the forward side, for a recipient element
                        // ('x → a[0]' with 'a ← b ← 0:in' also holds as 'x → 0:in[0]')
                        if (ELEMSIB && t instanceof DependentVariable dvT && dvT.arrayVariable() != null) {
                            for (Variable src : assignmentSourcesDeep(dvT.arrayVariable())) {
                                Variable tAlt = new VariableTranslationMap(runtime).put(dvT.arrayVariable(), src)
                                        .translateVariableRecursively(t);
                                if (!tAlt.equals(t) && !emitM.equals(tAlt)) {
                                    builder.add(new LinksImpl.LinkImpl(emitM, LinkNatureImpl.IS_ASSIGNED_TO, tAlt,
                                            mediatedT));
                                }
                            }
                        }
                        // RETURN-SPELLING SIBLINGS (gate NORVSP): when the recipient is a RETURN's FIELD FACE
                        // ('x → writeReturn.t' for a fluent mutator), the same slot's non-return spellings hold
                        // the same fact ('x → 0:box.t' — slot group {writeReturn.t, box.t, x}). The return
                        // spelling alone is useless on a parameter's summary face: filteredPi strips return-links
                        // from params mentioned in the return value; the old engine printed the box spelling.
                        // FIELD FACES only — for the WHOLE return, group siblings are multi-source could-be
                        // aliases (switch arms yielding list1/list2/list3: no flow between co-sources).
                        if (!Gate.isSet("NORVSP")
                            && t instanceof FieldReference
                            && Util.primary(t) instanceof ReturnVariable) {
                            for (Variable sib : allShared(t)) {
                                if (!sib.equals(t) && !sib.equals(m) && !emitM.equals(sib)
                                    && !(Util.primary(sib) instanceof ReturnVariable)
                                    && !(Util.firstRealVariable(sib) instanceof IntermediateVariable)
                                    && sib instanceof FieldReference) {
                                    builder.add(new LinksImpl.LinkImpl(emitM, LinkNatureImpl.IS_ASSIGNED_TO, sib,
                                            mediatedT));
                                }
                            }
                        }
                    }
                }
                if (deep) {
                    // SIBLING RECIPIENTS, one hop (gate NOSIBR): the summary endpoint and another face both
                    // received the same source's value ('method ← y' and 'this.ys[1] ← y' ⟹
                    // 'method → this.ys[1]': the returned value was also stored in the slot). Dying faces
                    // among the siblings are filtered downstream as usual.
                    if (!Gate.isSet("NOSIBR")) {
                        Set<Variable> sources = reachable(m, fwd, deep);
                        for (Variable src : sources) {
                            for (Variable sib : bwd.getOrDefault(src, List.of())) {
                                if (!sib.equals(m) && !emitM.equals(sib) && !sources.contains(sib)
                                    // two index-SPELLINGS of the same slot (0:b[off++] / 0:b[1:off]) are not
                                    // sibling recipients — the pair carries no information and its direction
                                    // is arbitrary (flipped between class-run and full-suite contexts)
                                    && !(sib instanceof DependentVariable dvS
                                         && m instanceof DependentVariable dvM
                                         && dvS.arrayVariable() != null
                                         && dvS.arrayVariable().equals(dvM.arrayVariable()))) {
                                    builder.add(new LinksImpl.LinkImpl(emitM, LinkNatureImpl.IS_ASSIGNED_TO, sib));
                                    Graph.GROUP_EDGE_COUNTS.get()[1]++;
                                }
                            }
                        }
                    }
                } else if (!Gate.isSet("NOSIBEQ")) {
                    // CO-RECIPIENT IDENTITY (gate NOSIBEQ), per-statement views: two members DIRECTLY assigned
                    // the same source's value hold the same object — 'ii = (II)o' + 'ii2 = (II)o' ⟹ 'ii2 ≡ ii'
                    // (the §m companion follows in the fold). Direct records only (no chaining: a transitive
                    // source does not guarantee identity); reassignment of the source evicts it from the group,
                    // so both records still see the same value. Same-base DependentVariable pairs excluded
                    // (spelling aliases, cf. the sibling-recipient rule above).
                    for (Variable src : fwd.getOrDefault(m, List.of())) {
                        for (Variable sib : bwd.getOrDefault(src, List.of())) {
                            if (!sib.equals(m) && !emitM.equals(sib)
                                && !(sib instanceof DependentVariable dvS
                                     && m instanceof DependentVariable dvM
                                     && dvS.arrayVariable() != null
                                     && dvS.arrayVariable().equals(dvM.arrayVariable()))) {
                                // with '≡?' (decision 15): what the table gives for 'm ← src → sib'
                                builder.add(new LinksImpl.LinkImpl(emitM, LinkNatureImpl.SAME
                                        ? LinkNatureImpl.MAY_BE_SAME : LinkNatureImpl.makeIdenticalTo(null), sib));
                                Graph.GROUP_EDGE_COUNTS.get()[2]++;
                            }
                        }
                    }
                }
                }
            }
        }
        return builder.build();
    }

    // the detached recipients of 'sv' (see detachedIn) that are part of 'primary'
    private Set<Variable> detachedFroms(SharedVariable sv, Variable primary) {
        Set<Variable> result = new LinkedHashSet<>();
        detachedIn.forEach((v, reps) -> {
            if (reps.contains(sv) && Util.isPartOf(primary, v)) result.add(v);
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
    private static Set<Variable> reachable(Variable start,
                                                     Map<Variable, List<Variable>> adj,
                                                     boolean deep) {
        Set<Variable> seen = new LinkedHashSet<>();
        Deque<Variable> stack = new ArrayDeque<>(adj.getOrDefault(start, List.of()));
        while (!stack.isEmpty()) {
            Variable v = stack.pop();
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
    private Variable faceKeyed(Variable m, Variable primary, Collection<Variable> faces) {
        if (Util.isPartOf(primary, m)) return m;
        for (Variable face : faces) {
            if (!face.equals(primary) && !m.equals(face) && Util.isPartOf(face, m)) {
                VariableTranslationMap vtm = new VariableTranslationMap(runtime);
                vtm.put(face, primary);
                return vtm.translateVariableRecursively(m);
            }
        }
        return null;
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

    private List<Variable> derivedFacesKeyed(Variable m, Variable primary) {
        if (Gate.isSet("NODF")) return List.of();
        Set<Variable> result = new LinkedHashSet<>();
        derivedFaceKeyed(m, primary, result);
        return List.copyOf(result);
    }

    private void derivedFaceKeyed(Variable m, Variable primary, Set<Variable> result) {
        /*
         The candidates are the members that are PARTS of the primary, and membersByPrefix answers that
         directly. Scanning the whole key set with isPartOf here was 40% of the analysis of a transformed
         loop body (asprof-style sampling, 2026-09-15): the transform packs thirty locals into
         `ld.variables[i]` slots, every slot is a group member, and this ran for every member of every
         group, for every variable, at every sub-block merge -- the quadratic the design notes name.
         Same order as the key set: both are first-membership order (LinkedHashMap put on an existing key
         keeps its place, so does the LinkedHashSet in the index).
        */
        for (Variable pf : membersRootedAt(primary)) {
            if (pf.equals(primary)) continue;
            for (Variable s : assignmentSources(pf)) {
                Variable root = Util.primary(s);
                // defensive: an array access on an expression base ('f()[i]', clone-bench shapes) is its own
                // primary since #197, as 'f().x' is, and takes the whole-object branch below
                if (root == null) continue;
                List<Variable> sourceFaces;
                if (root.equals(s)) {
                    // whole-object source ('withException.exit ← $__c_a'): its own faces
                    // ($__c_a.exception ← 0:e) rehome directly onto pf (withException.exit.exception).
                    // (faceKeyed's sibling faces only cover this when the PRIMARY itself is in the
                    // whole-object group; here only its field pf is.)
                    sourceFaces = List.of(s);
                } else {
                    sourceFaces = new ArrayList<>();
                    for (Variable sibling : allShared(root)) {
                        VariableTranslationMap toSibling = new VariableTranslationMap(runtime);
                        toSibling.put(root, sibling);
                        sourceFaces.add(toSibling.translateVariableRecursively(s));
                    }
                }
                for (Variable sFace : sourceFaces) {
                    // m may BE the face itself (fluent chain 'new Builder().setJ(jp).setK(kp)':
                    // m = $__rv9.j, the setJ face, sibling of b's source) — the emit loop's
                    // !emitM.equals(t) guard prevents self-links
                    if (Util.isPartOf(sFace, m)) {
                        VariableTranslationMap vtm = new VariableTranslationMap(runtime);
                        vtm.put(sFace, pf);
                        result.add(vtm.translateVariableRecursively(m));
                        if (FIRST_DERIVED_FACE) return;
                    }
                }
            }
        }
    }

    // The inverse of derivedFaceKeyed, for modification expansion: 'key' (ldIn.variables[1], modified through a
    // functional-interface call) is not itself a group member — the DV on the recipient never existed as a graph
    // vertex. Its base pf (ldIn.variables) IS a member; rehome the key onto the source-chain sibling faces
    // ($__rv124.variables[1]) and return THEIR groups' members ({matrix, 0:ld.variables[1], ...}): they denote the
    // same runtime slot, so a modification of the key is a modification of each of them.
    public Set<Variable> derivedShared(Variable key) {
        if (Gate.isSet("NODF")) return Set.of();
        if (memberToGroup.containsKey(key)) return Set.of(); // allShared covers group members
        Set<Variable> result = new LinkedHashSet<>();
        for (Variable pf : memberToGroup.keySet()) {
            if (pf.equals(key) || !Util.isPartOf(pf, key)) continue;
            for (Variable s : assignmentSources(pf)) {
                Variable root = Util.primary(s);
                // 'arr()[i]' (no array variable) is its own root since #197, as 'f().x' is: nothing to rehome
                // onto (root.equals(s)). Null is defensive only (it was the closed-core NPE in a loop body)
                if (root == null || root.equals(s)) continue;
                for (Variable sibling : allShared(root)) {
                    VariableTranslationMap toSibling = new VariableTranslationMap(runtime);
                    toSibling.put(root, sibling);
                    Variable sFace = toSibling.translateVariableRecursively(s);
                    VariableTranslationMap vtm = new VariableTranslationMap(runtime);
                    vtm.put(pf, sFace);
                    Variable candidate = vtm.translateVariableRecursively(key);
                    SharedVariable sv = memberToGroup.get(candidate);
                    if (sv != null) result.addAll(sv.variables());
                }
            }
        }
        return result;
    }

    // a node we may transitively chain through: a pass-through intermediate ($__rv) always, or (only when 'deep',
    // i.e. reconstructing a summary endpoint) a bare scalar local variable — never an array element (dimension
    // guard) / parameter / this, which are summary endpoints themselves.
    private static boolean canChainThrough(Variable v, boolean deep) {
        if (Util.lvPrimaryOrNull(v) instanceof IntermediateVariable) return true;
        if (!deep) return false;
        if (v instanceof LocalVariable) return true;
        // a FOREIGN method's return face in the group (the SAM's 'get' rv when an anonymous class
        // captures a variable: m ← get ← 0:x) is a value pass-through, like a dying local; the
        // primary's own rv is never a chain node in its own extraction (it is the emitM)
        if (v instanceof ReturnVariable) return true;
        // the field face of a DYING LOCAL ('b.j' of builder 'b') does not survive into the summary either:
        // bridge it (justJ.j ← b.j ← 0:jp → justJ.j ← 0:jp). Plain FieldReference only (never a
        // DependentVariable — dimensions), and only on a real local (not a synthetic LinkVariable).
        if (v instanceof FieldReference fr) {
            Variable pr = Util.primary(fr);
            return pr instanceof LocalVariable
                   && !(pr instanceof LinkVariable);
        }
        return false;
    }

    public boolean isKnown(Variable from) {
        return memberToGroup.containsKey(from);
    }

    /*
    Persistent prefix index over the group members: scope-chain variable -> members spelled through it.
    Rebuilding this per statement inside drainDirtyVariables was 46% of the drain's CPU on fernflower
    (asprof 2026-08-05); membership mutations are rare, per-statement drains are not. Maintained in
    add() (first-time membership only — a member's prefixes never change) and remove().
     */
    private Map<Variable, Set<Variable>> membersByPrefix = new HashMap<>();

    public Set<Variable> membersRootedAt(Variable prefix) {
        return membersByPrefix.getOrDefault(prefix, Set.of());
    }

    private void indexMember(Variable member) {
        membersByPrefix.computeIfAbsent(member, _ -> new LinkedHashSet<>()).add(member);
        for (Variable p : Util.scopeVariables(member)) {
            membersByPrefix.computeIfAbsent(p, _ -> new LinkedHashSet<>()).add(member);
        }
    }

    private void unindexMember(Variable member) {
        BiConsumer<Variable, Variable> rm = (p, m) -> {
            Set<Variable> set = membersByPrefix.get(p);
            if (set != null) {
                set.remove(m);
                if (set.isEmpty()) membersByPrefix.remove(p);
            }
        };
        rm.accept(member, member);
        for (Variable p : Util.scopeVariables(member)) rm.accept(p, member);
    }

    public SharedVariable groupOf(Variable variable) {
        return memberToGroup.get(variable);
    }

    // group members (of ANY group) that are proper fields/elements of 'owner': for the fluent setter, 'this.i'
    // is a member of the {this.i, 0:i} group and therefore invisible under the {return, this} group's rep — but
    // it is a field of the face 'this' and must be discoverable for the field-level mirror (setI.i ← this.i).
    public Stream<Variable> memberFieldsOf(Variable owner) {
        // membersRootedAt(owner) IS {m : isPartOf(owner, m)}, in first-membership order like the key set
        return membersRootedAt(owner).stream().filter(m -> !m.equals(owner));
    }

    // the whole-object group members that 'variable' was (transitively) assigned FROM: for 'return zs' with group
    // {return, zs}, assignmentSources(return) = {zs}. Knowledge attached to a source (its §m equivalences, its
    // field-precise links) legitimately transfers to the recipient; the reverse direction does not (a pure source
    // must not inherit the recipient's links, see isPureAssignmentSource).
    public Set<Variable> assignmentSources(Variable variable) {
        SharedVariable sv = memberToGroup.get(variable);
        if (sv == null) return Set.of();
        // memoized on the group: FollowGraph asks this once per sibling, per rep expansion, per graph vertex, and
        // that walk runs per method call in a statement -- so recomputing it is cubic in the length of a
        // straight-line method (task #22). The memo is dropped by every mutator of SharedVariable.
        return sv.assignmentSources(variable, v -> {
            boolean deep = v instanceof ReturnVariable;
            Set<Variable> result =
                    new LinkedHashSet<>(reachable(v, sv.forwardAssignments(), deep));
            result.retainAll(sv.variables());
            return result;
        });
    }

    // assignmentSources along the whole chain of assignments, for every member (not memoized: element aliasing only)
    private Set<Variable> assignmentSourcesDeep(Variable variable) {
        SharedVariable sv = memberToGroup.get(variable);
        if (sv == null) return Set.of();
        Set<Variable> result = new LinkedHashSet<>(reachable(variable, sv.forwardAssignments(), true));
        result.retainAll(sv.variables());
        return result;
    }

    // A member that only appears on the 'to' (upstream) side of its group's assignments is a PURE SOURCE: a value
    // that flows into the collapsed variable, not a recipient of it. When 'x ← alternative' collapses {x, alternative}
    // and x also has 'x ← optional.§x', the rep carries 'rep ← optional.§x' — an edge that belongs to the recipient
    // (x, and whatever x flows into, e.g. the return), NOT to the source 'alternative'. So a pure source must not
    // inherit the rep's incoming edges; its own extraction stays empty. Returns false for non-collapsed variables.
    public boolean isPureAssignmentSource(Variable variable) {
        SharedVariable sv = memberToGroup.get(variable);
        if (sv == null) return false;
        boolean appearsAsFrom = sv.assignments().stream().anyMatch(a -> a.from().equals(variable));
        boolean appearsAsTo = sv.assignments().stream().anyMatch(a -> a.to().equals(variable));
        return appearsAsTo && !appearsAsFrom;
    }

    public Variable translateForward(Variable variable) {
        Variable translated = variableTranslationMap.translateVariableRecursively(variable);
        // SLOTCONGRUENCE=canon: the vertex of a slot is its one spelling, a group's representative when it has one
        if (SLOT_CANON && translated instanceof FieldReference && !memberToGroup.isEmpty()) {
            return slotKey(translated, slotIndex());
        }
        // ELEMSIB: the element of an array's rep, when it is a member of the element's group (addElementFaces)
        if (ELEMSIB && translated instanceof DependentVariable) {
            SharedVariable group = memberToGroup.get(translated);
            if (group != null) return group;
        }
        return translated;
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
     The members of a group, with the element faces of other groups' reps ('$__sv_b[0]', see addElementFaces)
     expanded into their members' spellings ('b[0]', 'a[0]', '0:in[0]'): a rep never surfaces, and the face is how
     the slot's other spellings reach this group's extraction.
     */
    /*
     CodeLaser/maddi-mod#169: a member can be a field read through another group's rep ('$__sv_return basic.first',
     the group of 'this.first' once the return variable shares a group with 'this'). Left as it is, the expansion
     handed out a rep, which the summary's writer refuses: 'return first.basic()' after 'return this' lost
     'basic ← this.first' and the method read @Independent. Such a member is expanded as well, as the element faces
     are under ELEMSIB. Opt-in REPFIELDFACE: the statements' links get the members too, in the place of the leaked
     rep ('this.queue ∋ $__sv_changes.replaced' becomes 'this.queue[0:index] → changes.replaced'), and the nullability
     pass, which keeps an array's slots in one node, then takes the null of another slot into the MoveDesc of
     TestWholeObjectNull (#88). On by default once that rule tells the slots apart.
     */
    private static final boolean NO_REP_FIELD_FACE = !Gate.isSet("REPFIELDFACE");

    private static boolean nestedRep(Variable m) {
        return ELEMSIB && m instanceof DependentVariable dv && hasRepInArray(dv)
               || !NO_REP_FIELD_FACE && m instanceof FieldReference fr && hasRepInScope(fr);
    }

    public static Stream<Variable> expandFaces(SharedVariable sv, Function<Variable, Stream<Variable>> expand) {
        if (!ELEMSIB && NO_REP_FIELD_FACE) return sv.variables().stream();
        // two groups can hold each other's element faces (nested arrays: guava IterablesTest.testMergeSorted_single
        // overflowed the stack): a rep whose faces are being expanded yields its members without faces
        Set<SharedVariable> busy = EXPANDING.get();
        if (!busy.add(sv)) {
            return sv.variables().stream().filter(m -> !nestedRep(m));
        }
        try {
            return sv.variables().stream().flatMap(m -> !nestedRep(m) ? Stream.of(m)
                            : m instanceof FieldReference ? expand.apply(m).filter(x -> !onReturnVariable(x))
                            : expand.apply(m))
                    .distinct().toList().stream();
        } finally {
            busy.remove(sv);
        }
    }

    /*
     Two kinds of member carry no such link. The return variable's own faces are what its links describe, not where
     they go: expanded, '$__sv_r.delegate' gave 'wrapList.delegate → wrapList.delegate.delegate', and each
     recomputation one level more (TestAdapterChainGrowth). A face of an object created in the method is anonymous to
     every caller (CodeLaser/maddi#91): the export collapsed 'removeAt.replaced ← oc:24-35.replaced' into
     'removeAt.replaced ≤ oc:24-35', in the place of the '≺' it had, and a null in the array the object's fields came
     from reached the MoveDesc constructor's parameter (TestWholeObjectNull). The other members carry the link
     ('this.first' for #169).
     */
    private static boolean onReturnVariable(Variable x) {
        Variable primary = Util.primary(x);
        return primary instanceof ReturnVariable
               || primary instanceof io.codelaser.maddi.modification.prepwork.variable.ObjectCreationVariable;
    }

    private static boolean hasRepInScope(FieldReference fr) {
        for (Variable a = fr.scopeVariable(); a != null; ) {
            if (a instanceof SharedVariable) return true;
            a = a instanceof DependentVariable d ? d.arrayVariable() : a instanceof FieldReference f ? f.scopeVariable() : null;
        }
        return false;
    }

    private static final ThreadLocal<Set<SharedVariable>> EXPANDING = ThreadLocal.withInitial(HashSet::new);

    // the reps whose faces are being expanded on this thread: what expandFaces returns depends on it
    static Set<SharedVariable> expandingFaces() {
        return EXPANDING.get();
    }

    private static boolean hasRepInArray(DependentVariable dv) {
        for (Variable a = dv.arrayVariable(); a != null; ) {
            if (a instanceof SharedVariable) return true;
            a = a instanceof DependentVariable d ? d.arrayVariable() : a instanceof FieldReference fr ? fr.scopeVariable() : null;
        }
        return false;
    }

    public String print(Function<Variable, String> variablePrinter) {
        return sharedVariablesByName.entrySet().stream()
                .map(e -> e.getKey() + ": "
                          + e.getValue().variables().stream().sorted(Variable::compareTo)
                                  .map(variablePrinter)
                                  .collect(Collectors.joining(", ")))
                .collect(Collectors.joining("\n"));
    }

    // the reps of the groups 'variable' was evicted from by a join (empty when none): see detachedIn
    public Set<SharedVariable> detachedReps(Variable variable) {
        return detachedIn.getOrDefault(variable, Set.of());
    }

    /*
     The variables that hold the same object as 'variable' in SOME alternative of an earlier join, but are no
     member of its group any more (see detachedIn): the members detached from 'variable''s group, and when
     'variable' was itself detached, the members of the groups it was detached from. A modification of 'variable'
     may be a modification of each of them: 'if (pred == null) first = succ; ... succ.pred = pred;' modifies the
     object 'first' holds on the path through the then-block (guava's LinkedHashMultimap.MultimapIterationChain).
     */
    public Set<Variable> detachedAliases(Variable variable) {
        if (evictedFrom.isEmpty()) return Set.of();
        // the groups 'variable' belongs to, now or in some alternative
        Set<SharedVariable> groups = new HashSet<>(evictedFrom.getOrDefault(variable, Set.of()));
        SharedVariable sv = memberToGroup.get(variable);
        if (sv != null) groups.add(sv);
        if (groups.isEmpty()) return Set.of();
        Set<Variable> result = new LinkedHashSet<>();
        for (SharedVariable group : groups) {
            if (group != sv) result.addAll(group.variables());
        }
        // and every variable evicted from one of those groups ('first' and 'succ' both left {first, succ} when
        // the else-block put 'succ' in another group)
        evictedFrom.forEach((v, reps) -> {
            for (SharedVariable rep : reps) {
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
    public void dropDetached(Variable variable) {
        if (!evictedFrom.isEmpty()) {
            Set<SharedVariable> reps = evictedFrom.get(variable);
            // a group the variable is still the recorded source of holds its OLD object, which a further
            // reassignment does not change (evictSource): only the others go
            if (reps != null && (NO_SRC_EVICT || reps.removeIf(rep -> rep.assignments().stream()
                    .noneMatch(a -> variable.equals(a.to()))) && reps.isEmpty())) {
                evictedFrom.remove(variable);
            }
        }
        if (detachedIn.isEmpty()) return;
        Set<SharedVariable> detached = detachedIn.remove(variable);
        if (detached != null) {
            for (SharedVariable sv : detached) {
                if (sv.assignments().removeIf(a -> variable.equals(a.from()))) sv.invalidateMemos();
            }
        }
    }

    /*
     A SOURCE of its group is assigned a new value ('x = p; p = y', 'x = h.next; h.next = y', 'x = a[i]; a[i] = y'):
     it leaves the group, which keeps holding the OLD value. Unlike remove, the records in which it is the source
     stay: they are how the others still read 'x ← 0:p' (assignmentEdgeStream walks records, not memberships). As a
     non-member its own extraction no longer sees them, and its new value no longer reaches the group's rep.
     */
    public void evictSource(Variable variable) {
        dropDetached(variable);
        SharedVariable sv = memberToGroup.remove(variable);
        if (sv != null) {
            bumpMembershipVersion();
            unindexMember(variable);
            sv.removeMemberKeepSourceRecords(variable);
            boolean removed = variableTranslationMap.remove(variable);
            assert removed;
            // the group still holds the object the variable held: 'x = p; p = y; x.next = null' modifies the
            // caller's p (detachedAliases, WriteLinksAndModification.expand)
            evictedFrom.computeIfAbsent(variable, _ -> new LinkedHashSet<>()).add(sv);
        }
    }

    // whether 'variable''s group holds a return value: a return assigned on several paths keeps every value
    public boolean groupHoldsReturnValue(Variable variable) {
        SharedVariable sv = memberToGroup.get(variable);
        return sv != null && sv.variables().stream().anyMatch(v ->
                Util.primary(v) instanceof ReturnVariable);
    }

    public void remove(Variable variable) {
        dropDetached(variable);
        if (memberToGroup.remove(variable) != null) {
            bumpMembershipVersion();
            unindexMember(variable);
            sharedVariablesByName.values().forEach(g -> g.remove(variable));
            boolean removed = variableTranslationMap.remove(variable);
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
    public record JoinEdge(Variable from, Variable to) { // from ← to
    }

    public record JoinPlan(List<List<JoinEdge>> edgesPerAlternative, State joined) {
    }

    public JoinPlan planJoin(List<State> alternatives) {
        int n = alternatives.size();
        Map<Variable, SharedVariable[]> repsOf = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            int ii = i;
            alternatives.get(i).memberToGroup().forEach((member, rep) ->
                    repsOf.computeIfAbsent(member, _ -> new SharedVariable[n])[ii] = rep);
        }
        List<List<JoinEdge>> edges = new ArrayList<>();
        for (int i = 0; i < n; i++) edges.add(new ArrayList<>());
        Map<Variable, SharedVariable> kept = new LinkedHashMap<>();
        Set<Variable> evicted = new HashSet<>();
        repsOf.forEach((member, reps) -> {
            Set<SharedVariable> distinct = new LinkedHashSet<>();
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
                    // a face of a shared variable is named like the group made for it (`$__sv_return m[0]` is both
                    // the face `[0]` of the group `$__sv_return m` and the rep of the group of that face), so the
                    // face reads as its own rep: an edge from it to itself says nothing, and Fact refuses it
                    // (clone bench fors_pure_compiles shiftRight, the first clone-bench run with the fork, 2026-09-28)
                    if (reps[i].equals(member)) continue;
                    edges.get(i).add(isRecipient(alternatives.get(i), reps[i], member)
                            ? new JoinEdge(member, reps[i]) : new JoinEdge(reps[i], member));
                }
            }
        });
        if (JOIN_TRACE) {
            System.out.println("JOINTRACE kept " + kept + " evicted " + evicted + " edges " + edges);
        }
        // the joined groups: every rep of any alternative (an emptied rep stays known; its vertices still carry
        // what its members established), the kept members, and the records that mention no evicted member
        Map<String, SharedVariable> byName = new LinkedHashMap<>();
        Map<SharedVariable, SharedVariable.Data> data = new LinkedHashMap<>();
        Map<Variable, Set<SharedVariable>> detached = new HashMap<>();
        // detached records the alternatives already carried stay detached (their variable is no member)
        Map<Variable, Set<SharedVariable>> evictedFrom = new HashMap<>();
        for (State alternative : alternatives) {
            alternative.detachedIn().forEach((v, reps) -> {
                if (!kept.containsKey(v)) detached.computeIfAbsent(v, _ -> new LinkedHashSet<>()).addAll(reps);
            });
            alternative.evictedFrom().forEach((v, reps) ->
                    evictedFrom.computeIfAbsent(v, _ -> new LinkedHashSet<>()).addAll(reps));
        }
        repsOf.forEach((member, reps) -> {
            if (!evicted.contains(member)) return;
            for (SharedVariable rep : reps) {
                if (rep != null) evictedFrom.computeIfAbsent(member, _ -> new LinkedHashSet<>()).add(rep);
            }
        });
        for (State alternative : alternatives) {
            alternative.sharedVariablesByName().forEach((name, rep) -> {
                byName.putIfAbsent(name, rep);
                SharedVariable.Data joined = data.computeIfAbsent(rep, _ -> new SharedVariable.Data());
                SharedVariable.Data d = alternative.data().get(rep);
                if (d == null) return;
                for (Variable v : d.variables()) {
                    if (kept.get(v) == rep) joined.variables().add(v);
                }
                for (SharedVariable.Assignment a : d.assignments()) {
                    if (!joined.assignments().contains(a)) joined.assignments().add(a);
                    if (evicted.contains(a.from())) {
                        detached.computeIfAbsent(a.from(), _ -> new LinkedHashSet<>()).add(rep);
                    }
                }
            });
        }
        VariableTranslationMap vtm = new VariableTranslationMap(runtime);
        Map<Variable, Set<Variable>> prefixes = new HashMap<>();
        kept.forEach((member, rep) -> {
            vtm.put(member, rep);
            prefixes.computeIfAbsent(member, _ -> new LinkedHashSet<>()).add(member);
            for (Variable pv : Util.scopeVariables(member)) {
                prefixes.computeIfAbsent(pv, _ -> new LinkedHashSet<>()).add(member);
            }
        });
        return new JoinPlan(edges, new State(byName, new LinkedHashMap<>(kept), vtm, prefixes, data, detached,
                evictedFrom));
    }

    // JOINTRACE: what a join keeps, evicts and links (diagnostic)
    private static final boolean JOIN_TRACE = Gate.isSet("JOINTRACE");

    private static boolean isRecipient(State state, SharedVariable rep, Variable member) {
        SharedVariable.Data d = state.data().get(rep);
        return d != null && d.assignments().stream().anyMatch(a -> a.from().equals(member));
    }

    /*
     Names of reps created while an alternative was linked. Not part of a State: two alternatives start from the
     same state and would otherwise pick the same fresh name for two different groups, which a join (whose graph
     vertices are keyed by name) would then confuse.
     */
    private final Set<String> reservedNames = new HashSet<>();
    private int alternativeDepth;

    public void enterAlternatives() {
        alternativeDepth++;
    }

    public void leaveAlternatives() {
        alternativeDepth--;
    }

    private SharedVariable create(Variable referenceVariable, Variable firstAssignedTo) {
        String newName = makeName(SharedVariable.PREFIX + referenceVariable.simpleName());
        SharedVariable sv = new SharedVariable(newName, referenceVariable.parameterizedType(),
                runtime);
        sharedVariablesByName.put(sv.fullyQualifiedName(), sv);
        add(sv, referenceVariable);
        add(sv, firstAssignedTo);
        return sv;
    }

    /*
     GROUPTYPEMIN (the default since 2026-12-12, Bart; gate NOGROUPTYPEMIN; notes section 39, the second
     hypothesis of the theorem on groups). A group has the type of a member and its virtual fields follow that type. At the making of a group and at the merge of
     two, the type that comes first in the fixed order stays (GROUPSFIRST=depth); a variable that joined an
     existing group left the group's type as it was, so the type followed the order of arrival: {a, b} joined by
     c had the type of a or b, {c, a} joined by b that of c when c's comes first. With the gate a joining
     variable whose type comes first gets a representative of its own type, and the group merges into it.
     */
    private static final boolean GROUP_TYPE_MIN = !Gate.isSet("NOGROUPTYPEMIN");

    /*
     MERGEOLDEST (the default since 2026-12-12, Bart; gate NOMERGEOLDEST; notes section 39). Of two groups of one type that merge, the one on the assigned
     side stayed, so the representative that survives followed the order of the statement's edges. The join of
     alternatives (planJoin) keeps a member whose representative is the same object in every alternative, so it
     kept and evicted other members in another order (TestLoopLocalEdgeOrder, Guava's Stats.meanOf). With the gate
     the group that was made first stays.
     */
    private static final boolean MERGE_OLDEST = !Gate.isSet("NOMERGEOLDEST");

    private boolean olderThan(SharedVariable a, SharedVariable b) {
        for (SharedVariable sv : sharedVariablesByName.values()) {
            if (sv == a) return true;
            if (sv == b) return false;
        }
        return false;
    }
    private boolean memberStillToRekey;

    private SharedVariable joinUnderItsType(Variable joining, SharedVariable group, Variable from, Variable to,
                                            String statementIndex) {
        String newName = makeName(SharedVariable.PREFIX + joining.simpleName());
        SharedVariable sv = new SharedVariable(newName, joining.parameterizedType(), runtime);
        sharedVariablesByName.put(sv.fullyQualifiedName(), sv);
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

    private void add(SharedVariable sharedVariable, Variable variable) {
        bumpMembershipVersion();
        sharedVariable.add(variable);
        if (memberToGroup.put(variable, sharedVariable) == null) {
            indexMember(variable); // first-time membership; a member's prefixes never change
        }
        variableTranslationMap.put(variable, sharedVariable);
        if (ELEMSIB) addElementFaces(sharedVariable, variable);
    }

    /*
     Gate NOELEMSIB: the element 'R[i]' of a group's rep is a member of the group of 'm[i]', for every member 'm' of
     that group, so that the extraction reaches each spelling 'x[i]' of the slot through the rep (expandRepToMembers)
     and a lookup of 'x[i]' finds the group. Two triggers: 'm[i]' joins a group while 'm' is in one ('member' is the
     element), or 'm' joins a group while 'm[i]' is in one ('member' is the array).
     */
    private void addElementFaces(SharedVariable joined, Variable member) {
        if (member instanceof DependentVariable dv && dv.arrayVariable() != null) {
            SharedVariable arrayGroup = memberToGroup.get(dv.arrayVariable());
            if (arrayGroup != null && arrayGroup != joined) addFace(joined, dv, arrayGroup);
        }
        for (Variable e : List.copyOf(membersByPrefix.getOrDefault(member, Set.of()))) {
            if (e instanceof DependentVariable edv && member.equals(edv.arrayVariable())) {
                SharedVariable elementGroup = memberToGroup.get(e);
                if (elementGroup != null && elementGroup != joined) addFace(elementGroup, edv, joined);
            }
        }
    }

    // 'R[i]' into 'group', where R is the rep of the array's group: no further faces follow from it
    private void addFace(SharedVariable group, DependentVariable element, SharedVariable arrayGroup) {
        Variable face = new VariableTranslationMap(runtime).put(element.arrayVariable(), arrayGroup)
                .translateVariableRecursively(element);
        if (face.equals(element) || memberToGroup.containsKey(face)) return;
        bumpMembershipVersion();
        group.add(face);
        memberToGroup.put(face, group);
        indexMember(face);
        variableTranslationMap.put(face, group);
        facesToRekey.add(face);
    }

    /*
     The faces added since the last call. 'array ∋ a[count]' makes the vertex '$__sv_array[count]'; when 'a[count]'
     then gets a group, the vertex has to move onto the group's rep, as a joining variable's own vertices do. Left
     behind, the slot is two vertices: one is an element of the array, the other has the value's links, and nothing
     goes from one to the other (guava, Iterators.partitionImpl, with REPNAMES: the list lost the iterator's elements).
     */
    private final List<Variable> facesToRekey = new ArrayList<>();

    List<Variable> consumeFacesToRekey() {
        if (facesToRekey.isEmpty()) return List.of();
        List<Variable> list = List.copyOf(facesToRekey);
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
    private void dropOwnFaces(SharedVariable sv1, SharedVariable sv2) {
        for (SharedVariable group : List.of(sv1, sv2)) {
            for (Variable v : List.copyOf(group.variables())) {
                if (v instanceof DependentVariable dv && (sv1.equals(dv.arrayVariable()) || sv2.equals(dv.arrayVariable()))) {
                    bumpMembershipVersion();
                    group.removeMemberKeepSourceRecords(v);
                    if (memberToGroup.remove(v) != null) unindexMember(v);
                    variableTranslationMap.remove(v);
                }
            }
        }
    }

    // 'x = y; ...; x = z' style bridging of two existing groups: fold sv2 into sv1. Members, assignments and
    // member->group/translation entries move; the bridging assignment is recorded on the survivor. sv2's rep is
    // remembered in lastMergedAway so the caller can re-key its graph vertices onto sv1.
    /*
     One runtime slot is one group, also when the scope joins AFTER the face (gate SLOTCONGRUENCE). The lookup by
     sibling spelling (groupOfWithSiblingSpelling) only helps a face that has no group yet. Of a callee's
     'rv.left ← this' and 'rv ← this.right', with 'this.right.left' in a group already: when the second comes
     first, 'rv.left' is found as a spelling of 'this.right.left' and 'this' joins that group; when the first
     comes first, 'rv.left' and 'this' make a group of their own, and the later 'rv ≡ this.right' leaves the two
     spellings of one slot in two groups. Which partition a statement got followed the order of its edges
     (Guava, TreeMultiset.AvlNode.rebalance; notes section 39). Closing under 'a ≡ b gives a.f ≡ b.f', restricted
     to the faces that are members, has one answer whatever the order.

     Returns the group that stays after merging one such pair found among the faces of this group's members, or
     null when there is none. The group that goes is in lastMergedAway. No assignment is recorded: nothing was
     assigned, as for a face that joins by its spelling.
     */
    static final boolean SLOT_CONGRUENCE = Gate.isSet("SLOTCONGRUENCE");
    private static final boolean SLOT_CONGRUENCE_MEMBERS_ONLY = "members".equals(Gate.get("SLOTCONGRUENCE"));

    /*
     Which faces take part in 'one slot, one group': a property of the variable, never of when it came.
     SLOTVALUES=1 lets in the faces that cannot alias (a primitive, a deeply immutable type: a value, no shared
     object). SLOTDEPTH=<k> bounds the number of self-typed fields on the path ('this.right.left' has two for a
     node with 'left' and 'right' of its own type); default 1, 0 for no bound. The bound holds for the lookup by
     sibling spelling too, or the order would decide again.
     */
    private static final boolean SLOT_VALUES = Gate.isSet("SLOTVALUES");
    private static final int SLOT_DEPTH = Gate.isSet("SLOTDEPTH") ? Integer.parseInt(Gate.get("SLOTDEPTH"))
            : "canon".equals(Gate.get("SLOTCONGRUENCE")) ? 0 : 1;

    private static boolean slotTakesPart(Variable face) {
        if (!SLOT_VALUES) {
            ParameterizedType pt = face.parameterizedType();
            if (pt != null && (pt.isPrimitiveExcludingVoid()
                               || new AnalysisHelper().typeImmutable(pt).isImmutable())) return false;
        }
        return SLOT_DEPTH <= 0 || selfTypedDepth(face) <= SLOT_DEPTH;
    }

    static int selfTypedDepth(Variable v) {
        int n = 0;
        for (Variable c = v; c != null; ) {
            if (c instanceof FieldReference fr) {
                ParameterizedType t = fr.fieldInfo().type();
                if (t != null && t.typeInfo() != null && t.typeInfo().equals(fr.fieldInfo().owner())) ++n;
                c = fr.scopeVariable();
            } else if (c instanceof DependentVariable dv) {
                c = dv.arrayVariable();
            } else break;
        }
        return n;
    }

    /*
     SLOTCONGRUENCE=canon: one spelling per slot. A face is known by its slot key: itself with its scope replaced
     by the scope's key, and the key of a member is its group's representative. 'rv.left' with 'rv' in the group
     of 'this.right', 'this.right.left' and '$__sv_x.left' are one key, whatever the order they came in. Two
     groups with a member of one key are one group. The members keep their own spellings (the records and the
     reconstruction read those); the key is an index beside them.
     */
    private static final boolean SLOT_CANON = "canon".equals(Gate.get("SLOTCONGRUENCE"));
    private final Map<SharedVariable, SharedVariable> mergedInto = new HashMap<>();

    private SharedVariable liveRep(SharedVariable rep) {
        // a representative that is alive here stands for itself: the map also holds what another alternative
        // of a branch merged, and that says nothing about this one
        SharedVariable r = rep;
        while (sharedVariablesByName.get(r.fullyQualifiedName()) != r) {
            SharedVariable n = mergedInto.get(r);
            if (n == null) break;
            r = n;
        }
        return r;
    }

    // the key of a slot, given the keys known so far: a member's is its representative; a face's is itself with
    // its scope replaced by the scope's key, or the representative of the group that has a member of that spelling
    private Variable slotKey(Variable v, Map<Variable, SharedVariable> index) {
        if (v instanceof SharedVariable rep) return liveRep(rep);
        SharedVariable g = memberToGroup.get(v);
        if (g != null) return g;
        Variable spelling = slotSpelling(v, index);
        SharedVariable byIndex = index.get(spelling);
        return byIndex != null ? byIndex : spelling;
    }

    private Variable slotSpelling(Variable v, Map<Variable, SharedVariable> index) {
        if (v instanceof FieldReference fr && fr.scopeVariable() != null) {
            Variable scopeKey = slotKey(fr.scopeVariable(), index);
            if (scopeKey.equals(fr.scopeVariable())) return v;
            return new VariableTranslationMap(runtime).put(fr.scopeVariable(), scopeKey)
                    .translateVariableRecursively(v);
        }
        return v;
    }

    /*
     The spellings of the members that are faces, each with its group. Returns in 'split' the first two groups
     found with one spelling, if any. Built in rounds: a face's spelling reads the index for its scope.
     */
    private Map<Variable, SharedVariable> slotIndex(SharedVariable[] split) {
        Map<Variable, SharedVariable> index = new HashMap<>();
        for (int round = 0; round < 8; round++) {
            Map<Variable, SharedVariable> next = new HashMap<>();
            for (Map.Entry<Variable, SharedVariable> e : memberToGroup.entrySet()) {
                Variable m = e.getKey();
                if (!(m instanceof FieldReference) || !slotTakesPart(m)) continue;
                SharedVariable other = next.putIfAbsent(slotSpelling(m, index), e.getValue());
                if (other != null && other != e.getValue() && split != null && split[0] == null) {
                    split[0] = other;
                    split[1] = e.getValue();
                }
            }
            if (next.equals(index)) break;
            index = next;
        }
        return index;
    }

    private SharedVariable groupOfSlot(Variable v) {
        if (!(v instanceof FieldReference) || !slotTakesPart(v)) return null;
        Map<Variable, SharedVariable> index = slotIndex();
        return index.get(slotSpelling(v, index));
    }

    // SLOTCONGRUENCE=canon, for the graph: the group whose slot this vertex spells, when it is no member itself
    SharedVariable groupOfVertexSlot(Variable vertex, Map<Variable, SharedVariable> index) {
        if (vertex instanceof SharedVariable || memberToGroup.containsKey(vertex)) return null;
        if (!(vertex instanceof FieldReference) || !slotTakesPart(vertex)) return null;
        return index.get(slotSpelling(vertex, index));
    }

    private Map<Variable, SharedVariable> cachedSlotIndex;
    private long cachedSlotIndexVersion = -1;

    Map<Variable, SharedVariable> slotIndex() {
        long version = membershipVersion();
        if (cachedSlotIndex == null || cachedSlotIndexVersion != version) {
            cachedSlotIndex = slotIndex(null);
            cachedSlotIndexVersion = version;
        }
        return cachedSlotIndex;
    }

    // ALTCENSUS: the groups that hold a return variable, with the members that are no return variable and no
    // intermediate: the values of the method's returns that the group says are one object
    Map<SharedVariable, List<Variable>> returnGroupsForCensus() {
        Map<SharedVariable, List<Variable>> result = new LinkedHashMap<>();
        for (SharedVariable sv : sharedVariablesByName.values()) {
            if (sv.variables().stream().noneMatch(v -> v instanceof
                    io.codelaser.maddi.modification.prepwork.variable.ReturnVariable)) continue;
            List<Variable> values = sv.variables().stream()
                    .filter(v -> !(Util.primary(v) instanceof io.codelaser.maddi.modification.prepwork.variable.ReturnVariable)
                                 && !(Util.primary(v) instanceof IntermediateVariable)
                                 // a local is a name for one of the others ('map = new ..; return map')
                                 && !(v instanceof io.codelaser.maddi.cst.api.variable.LocalVariable
                                      && !(v instanceof io.codelaser.maddi.modification.prepwork.variable.ObjectCreationVariable)))
                    .sorted(java.util.Comparator.comparing(Variable::fullyQualifiedName)).toList();
            if (values.size() > 1) result.put(sv, values);
        }
        return result;
    }

    SharedVariable anyGroup() {
        return sharedVariablesByName.isEmpty() ? null : sharedVariablesByName.values().iterator().next();
    }

    static boolean slotCanon() {
        return SLOT_CANON;
    }

    private SharedVariable mergeSplitSlotCanon() {
        SharedVariable[] split = new SharedVariable[2];
        slotIndex(split);
        if (split[0] == null) return null;
        SharedVariable h2 = split[0], h1 = split[1];
        int byType = Graph.GROUPS_DEPTH ? typeOrder(h2.parameterizedType(), h1.parameterizedType()) : 0;
        boolean h2Stays = byType < 0 || byType == 0 && MERGE_OLDEST && olderThan(h2, h1);
        SharedVariable stays = h2Stays ? h2 : h1;
        mergeMembers(stays, h2Stays ? h1 : h2);
        return stays;
    }

    SharedVariable mergeSplitSlot(SharedVariable group) {
        if (SLOT_CANON) return mergeSplitSlotCanon();
        // the representative is one more spelling of the group: a face '$__sv_x.f' is the slot 'm.f' of a member
        List<Variable> spellings = new ArrayList<>(group.variables());
        if (!SLOT_CONGRUENCE_MEMBERS_ONLY) spellings.add(group);
        for (Variable m : spellings) {
            for (Variable face : List.copyOf(membersRootedAt(m))) {
                if (face.equals(m) || !slotTakesPart(face)) continue;
                SharedVariable h1 = memberToGroup.get(face);
                if (h1 == null) continue;
                for (Variable sibling : spellings) {
                    if (sibling.equals(m)) continue;
                    Variable spelled = new VariableTranslationMap(runtime).put(m, sibling)
                            .translateVariableRecursively(face);
                    if (!slotTakesPart(spelled)) continue;
                    SharedVariable h2 = memberToGroup.get(spelled);
                    if (h2 == null || h2 == h1) continue;
                    int byType = Graph.GROUPS_DEPTH ? typeOrder(h2.parameterizedType(), h1.parameterizedType()) : 0;
                    boolean h2Stays = byType < 0 || byType == 0 && MERGE_OLDEST && olderThan(h2, h1);
                    SharedVariable stays = h2Stays ? h2 : h1;
                    SharedVariable goes = h2Stays ? h1 : h2;
                    mergeMembers(stays, goes);
                    return stays;
                }
            }
        }
        return null;
    }

    private void mergeMembers(SharedVariable sv1, SharedVariable sv2) {
        bumpMembershipVersion();
        for (Variable v : sv2.variables()) {
            sv1.add(v);
            memberToGroup.put(v, sv1);
            variableTranslationMap.put(v, sv1);
        }
        if (ELEMSIB) {
            dropOwnFaces(sv1, sv2);
            for (Variable v : List.copyOf(sv2.variables())) addElementFaces(sv1, v);
        }
        sv1.addAssignments(sv2.assignments());
        sharedVariablesByName.remove(sv2.fullyQualifiedName());
        mergedInto.put(sv2, sv1);
        lastMergedAway = sv2;
    }

    private void merge(SharedVariable sv1, SharedVariable sv2, Variable from, Variable to, String statementIndex) {
        bumpMembershipVersion();
        for (Variable v : sv2.variables()) {
            sv1.add(v);
            memberToGroup.put(v, sv1);
            variableTranslationMap.put(v, sv1);
        }
        if (ELEMSIB) {
            dropOwnFaces(sv1, sv2);
            for (Variable v : List.copyOf(sv2.variables())) addElementFaces(sv1, v);
        }
        sv1.addAssignments(sv2.assignments());
        sv1.addAssignment(from, to, statementIndex);
        sharedVariablesByName.remove(sv2.fullyQualifiedName());
        mergedInto.put(sv2, sv1);
        lastMergedAway = sv2;
    }

}
