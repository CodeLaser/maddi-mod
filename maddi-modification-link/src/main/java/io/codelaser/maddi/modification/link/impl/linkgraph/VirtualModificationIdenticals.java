package io.codelaser.maddi.modification.link.impl.linkgraph;

import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.variable.Link;
import io.codelaser.maddi.modification.prepwork.variable.LinkNature;
import io.codelaser.maddi.modification.prepwork.variable.impl.LinksImpl;

public class VirtualModificationIdenticals {

    public record Group(LinkNature linkNature, Set<Variable> members) {
        public Stream<Link> expand(Variable v1) {
            // a §m face whose base is itself a virtual face (langchain4j: §m on a CONSTANT's §$ss face,
            // '"value".§$ss.§m') is not representable as a Link; skip instead of tripping the constructor assert
            if (!LinksImpl.LinkImpl.doNotStackMOnTopOfVirtualField(v1)) return Stream.of();
            Stream.Builder<Link> links = Stream.builder();
            for (Variable v2 : members) {
                if (v1 != v2 && LinksImpl.LinkImpl.doNotStackMOnTopOfVirtualField(v2)) {
                    links.accept(new LinksImpl.LinkImpl(v1, linkNature, v2));
                }
            }
            return links.build();
        }
    }

    private static final Group EMPTY = new Group(null, Set.of());

    // shared by every copy (see copy()): group ids stay unique across the branches of a statement
    private final AtomicInteger groupIdProvider;

    public VirtualModificationIdenticals() {
        this(new AtomicInteger());
    }

    private VirtualModificationIdenticals(AtomicInteger groupIdProvider) {
        this.groupIdProvider = groupIdProvider;
    }

    // the join of two alternatives: every group of the other joined in here (overlapping groups merge)
    public void unionWith(VirtualModificationIdenticals other) {
        other.pairIds.forEach(id -> {
            Group g = other.groups.get(id);
            if (g == null || g.members().size() != 2) return;
            Iterator<Variable> it = g.members().iterator();
            addPair(it.next(), g.linkNature(), it.next());
        });
        other.groups.forEach((id, g) -> {
            if (other.pairIds.contains(id)) return;
            Iterator<Variable> it = g.members().iterator();
            if (!it.hasNext()) return;
            Variable first = it.next();
            while (it.hasNext()) add(first, g.linkNature(), it.next());
        });
    }

    /** An independent copy, for linking one branch of a statement (see Graph.snapshot). */
    public VirtualModificationIdenticals copy() {
        VirtualModificationIdenticals copy = new VirtualModificationIdenticals(groupIdProvider);
        groups.forEach((id, g) -> copy.groups.put(id, new Group(g.linkNature(), new LinkedHashSet<>(g.members()))));
        memberToGroup.forEach((v, ids) -> copy.memberToGroup.put(v, new LinkedHashSet<>(ids)));
        membersByPrefix.forEach((v, ms) -> copy.membersByPrefix.put(v, new LinkedHashSet<>(ms)));
        copy.pairIds.addAll(pairIds);
        return copy;
    }
    private final Map<Integer, Group> groups = new HashMap<>();
    // a member can sit in SEVERAL groups, one per ≡-nature: the ☷ pass set is a property of the EDGE
    // ('identical except via remove()' between an iterator and its collection), and folding a pass-marked
    // pair into a strict group discarded the pass — iterating a collection (next()) then counted as a strict
    // modification of everything §m-equivalent to it (the TestMap reverse0 ⊆→~ flip).
    private final Map<Variable, Set<Integer>> memberToGroup = new HashMap<>();

    // persistent prefix index over member faces (scope-chain variable -> member faces spelled through
    // it), for the extraction-reuse dirty closure — rebuilding it per statement was a drain hot spot
    // (asprof 2026-08-05). Maintained in join() (first-time member) and remove().
    private final Map<Variable, Set<Variable>> membersByPrefix = new HashMap<>();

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

    public String print(Function<Variable, String> variablePrinter) {
        return groups.entrySet().stream()
                .map(e -> e.getKey() + ": "
                          + e.getValue().linkNature + " "
                          + e.getValue().members.stream().sorted(Variable::compareTo)
                                  .map(variablePrinter)
                                  .collect(Collectors.joining(", ")))
                .collect(Collectors.joining("\n"));
    }


    public void remove(Set<Variable> variables) {
        for (Variable v : variables) {
            if (memberToGroup.remove(v) != null) unindexMember(v);
        }
        groups.values().forEach(g -> g.members.removeAll(variables));
    }

    public Iterable<Map.Entry<Variable, Map<Variable, LinkNature>>> edges() {
        Map<Variable, Map<Variable, LinkNature>> map = new HashMap<>();
        for (Group group : groups.values()) {
            for (Variable v1 : group.members) {
                Map<Variable, LinkNature> sub = new HashMap<>();
                for (Variable v2 : group.members) {
                    if (v1 != v2) sub.put(v2, group.linkNature);
                }
                map.put(v1, sub);
            }
        }
        return map.entrySet();
    }

    // all groups the member sits in (one per ≡-nature)
    public Stream<Group> groupsOfMember(Variable variable) {
        return memberToGroup.getOrDefault(variable, Set.of()).stream()
                .map(g -> groups.getOrDefault(g, EMPTY));
    }

    /*
     CodeLaser/maddi-mod#103: in a fixed order. The summary expands each of these members' groups into 'v ≡ w' links
     (Graph.virtualModificationEdgeStream), so the order decides which way round a pair of the same primary comes
     first and survives, and the order of the summary. An unmodifiable set iterates in an order salted per JVM start:
     fernflower's MergeHelper.tryConvertForEach had 'firstDoExprent.right.instance.§m ≡ firstDoExprent.left.bytecode
     .§m' one way round in one JVM, the other in the next, identical in every analysis within one. By FQN, as
     Variable compares. Gate NOSORTVMI (presence): the unmodifiable set, as before.
     */
    private static final boolean NO_SORT = System.getenv("NOSORTVMI") != null;

    public Set<Variable> variablesPartOf(Variable primary) {
        Stream<Variable> stream = memberToGroup.keySet().stream().filter(v -> primary.equals(Util.primary(v)));
        if (NO_SORT) return stream.collect(Collectors.toUnmodifiableSet());
        return stream.sorted().collect(Collectors.toCollection(LinkedHashSet::new));
    }

    // pass semantics are per-EDGE: a strict ≡ and a pass-marked ☷ between the same members live in
    // DIFFERENT groups (matched on the pass set), never merged
    private static boolean sameNature(LinkNature a, LinkNature b) {
        return a.pass().equals(b.pass());
    }

    /*
     CodeLaser/maddi-mod#246: a pair of one of several values. 'r ← X.EMPTY' and 'r.array ← 0:e' (the callee returns
     EMPTY, or a new object holding e) give 'r.array.§m ≡ X.EMPTY.array.§m' by the mirror and 'r.array.§m ≡ 0:e.§m'
     by the summary. Both hold; in one group they made 'e.§m ≡ X.EMPTY.array.§m', which no execution does. Such a
     pair is a group of its own, of two, which no other group merges with: what asks for r.array's groups sees both
     pairs, what asks for e's sees only its own. Graph.mergeEdgeBi decides (PARTIALALT).
     */
    private final Set<Integer> pairIds = new java.util.HashSet<>();

    public boolean addPair(Variable v1, LinkNature linkNature, Variable v2) {
        for (Integer g : memberToGroup.getOrDefault(v1, Set.of())) {
            if (!pairIds.contains(g)) continue;
            Group group = groups.get(g);
            if (group != null && group.members().contains(v2) && sameNature(group.linkNature, linkNature)) return false;
        }
        int newGroupId = groupIdProvider.incrementAndGet();
        Set<Variable> set = new LinkedHashSet<>();
        set.add(v1);
        set.add(v2);
        groups.put(newGroupId, new Group(linkNature, set));
        pairIds.add(newGroupId);
        join(v1, newGroupId);
        join(v2, newGroupId);
        return true;
    }

    private Integer groupWithNature(Variable v, LinkNature linkNature) {
        for (Integer g : memberToGroup.getOrDefault(v, Set.of())) {
            if (pairIds.contains(g)) continue;
            Group group = groups.get(g);
            if (group != null && sameNature(group.linkNature, linkNature)) return g;
        }
        return null;
    }

    public boolean add(Variable v1, LinkNature linkNature, Variable v2) {
        Integer g1 = groupWithNature(v1, linkNature);
        Integer g2 = groupWithNature(v2, linkNature);
        if (g1 == null && g2 == null) {
            int newGroupId = groupIdProvider.incrementAndGet();
            Set<Variable> set = new LinkedHashSet<>();
            set.add(v1);
            set.add(v2);
            groups.put(newGroupId, new Group(linkNature, set));
            join(v1, newGroupId);
            join(v2, newGroupId);
            return true;
        }
        if (g1 == null) {
            groups.get(g2).members.add(v1);
            join(v1, g2);
            return true;
        }
        if (g2 == null) {
            groups.get(g1).members.add(v2);
            join(v2, g1);
            return true;
        }
        int g1i = g1;
        int g2i = g2;
        if (g1i == g2i) {
            return false;
        }
        // merge g2 into g1 (same nature by construction)
        Group group2 = groups.get(g2);
        groups.get(g1).members.addAll(group2.members);
        groups.remove(g2);
        for (Variable v : group2.members) {
            Set<Integer> set = memberToGroup.get(v);
            if (set != null) set.remove(g2i);
            join(v, g1i);
        }
        return true;
    }

    private void join(Variable v, int groupId) {
        // first-time member
        Set<Integer> set = memberToGroup.computeIfAbsent(v, _ -> {
            Set<Integer> newSet = new LinkedHashSet<>();
            indexMember(v);
            return newSet;
        });
        set.add(groupId);
    }

    public Stream<Variable> variables() {
        return memberToGroup.keySet().stream();
    }

    // given v, and v.§m ≡ w.§m ≡ x.§m, return v, w, x
    public Stream<Variable> equivalentStream(Variable variable) {
        Set<Integer> groups = memberToGroup.entrySet().stream()
                .filter(e -> variable.equals(Util.firstRealVariable(e.getKey())))
                .flatMap(e -> e.getValue().stream())
                .collect(Collectors.toUnmodifiableSet());
        return groups.stream().flatMap(g -> this.groups.getOrDefault(g, EMPTY).members.stream())
                .map(Util::firstRealVariable);
    }

    // the groups (with their nature, which carries the ☷ pass set) that 'variable' belongs to via its §m member.
    // Unlike equivalentStream, this keeps the group boundary so modification propagation can respect the pass
    // semantics ('identical except via remove()', see Iterable.iterator()).
    public Stream<Group> groupsOf(Variable variable) {
        return memberToGroup.entrySet().stream()
                .filter(e -> variable.equals(Util.firstRealVariable(e.getKey())))
                .flatMap(e -> e.getValue().stream())
                .distinct()
                .map(g -> groups.getOrDefault(g, EMPTY));
    }
}
