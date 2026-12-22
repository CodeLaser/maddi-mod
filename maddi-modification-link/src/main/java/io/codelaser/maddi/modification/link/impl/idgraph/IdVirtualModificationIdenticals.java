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

import io.codelaser.maddi.modification.link.impl.LinkNatureImpl;

import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import io.codelaser.maddi.modification.prepwork.variable.LinkNature;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTable;

/** The '≡' groups of modification faces ('x.§m'). */
public class IdVirtualModificationIdenticals {

    public record Group(LinkNature linkNature, Set<Integer> members) {
        public Stream<IdLink> expand(VertexTable t, int v1) {
            // a §m face whose base is itself a virtual face is not representable as a link
            if (!t.doNotStackMOnTopOfVirtualField(v1)) return Stream.of();
            Stream.Builder<IdLink> links = Stream.builder();
            for (int v2 : members) {
                if (v1 != v2 && t.doNotStackMOnTopOfVirtualField(v2)) {
                    links.accept(new IdLink(v1, linkNature, v2));
                }
            }
            return links.build();
        }
    }

    private static final Group EMPTY = new Group(null, Set.of());

    private final VertexTable t;
    // shared by every copy (see copy()): group ids stay unique across the branches of a statement
    private final AtomicInteger groupIdProvider;

    public IdVirtualModificationIdenticals(VertexTable t) {
        this(t, new AtomicInteger());
    }

    private IdVirtualModificationIdenticals(VertexTable t, AtomicInteger groupIdProvider) {
        this.t = t;
        this.groupIdProvider = groupIdProvider;
    }

    // the join of two alternatives: every group of the other joined in here (overlapping groups merge)
    public void unionWith(IdVirtualModificationIdenticals other) {
        other.groups.values().forEach(g -> {
            Iterator<Integer> it = g.members().iterator();
            if (!it.hasNext()) return;
            int first = it.next();
            while (it.hasNext()) add(first, g.linkNature(), it.next());
        });
    }

    /** An independent copy, for linking one branch of a statement (see IdGraph.snapshot). */
    public IdVirtualModificationIdenticals copy() {
        IdVirtualModificationIdenticals copy = new IdVirtualModificationIdenticals(t, groupIdProvider);
        groups.forEach((id, g) -> copy.groups.put(id, new Group(g.linkNature(), new LinkedHashSet<>(g.members()))));
        memberToGroup.forEach((v, ids) -> copy.memberToGroup.put(v, new LinkedHashSet<>(ids)));
        membersByPrefix.forEach((v, ms) -> copy.membersByPrefix.put(v, new LinkedHashSet<>(ms)));
        return copy;
    }

    private final Map<Integer, Group> groups = new HashMap<>();
    // a member can sit in SEVERAL groups, one per ≡-nature: the ☷ pass set is a property of the EDGE
    // ('identical except via remove()' between an iterator and its collection), and folding a pass-marked
    // pair into a strict group discarded the pass — iterating a collection (next()) then counted as a strict
    // modification of everything §m-equivalent to it (the TestMap reverse0 ⊆→~ flip).
    private final Map<Integer, Set<Integer>> memberToGroup = new LinkedHashMap<>();

    // persistent prefix index over member faces (scope-chain variable -> member faces spelled through
    // it), for the extraction-reuse dirty closure — rebuilding it per statement was a drain hot spot
    // (asprof 2026-08-05). Maintained in join() (first-time member) and remove().
    private final Map<Integer, Set<Integer>> membersByPrefix = new HashMap<>();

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

    public String print() {
        return groups.entrySet().stream()
                .map(e -> e.getKey() + ": " + e.getValue().linkNature + " "
                          + e.getValue().members.stream().sorted(t::compare).map(t::printed)
                                  .collect(Collectors.joining(", ")))
                .collect(Collectors.joining("\n"));
    }

    public Set<Integer> members() {
        return memberToGroup.keySet();
    }

    public void remove(Set<Integer> variables) {
        for (int v : variables) {
            if (memberToGroup.remove(v) != null) unindexMember(v);
        }
        groups.values().forEach(g -> g.members.removeAll(variables));
    }

    public Iterable<Map.Entry<Integer, Map<Integer, LinkNature>>> edges() {
        Map<Integer, Map<Integer, LinkNature>> map = new LinkedHashMap<>();
        for (Group group : groups.values()) {
            for (int v1 : group.members) {
                Map<Integer, LinkNature> sub = new LinkedHashMap<>();
                for (int v2 : group.members) {
                    if (v1 != v2) sub.put(v2, group.linkNature);
                }
                map.put(v1, sub);
            }
        }
        return map.entrySet();
    }

    // all groups the member sits in (one per ≡-nature)
    public Stream<Group> groupsOfMember(int variable) {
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

    public Set<Integer> variablesPartOf(int primary) {
        Stream<Integer> stream = memberToGroup.keySet().stream().filter(v -> primary == t.primary(v));
        if (NO_SORT) return stream.collect(Collectors.toUnmodifiableSet());
        return stream.sorted(t::compare).collect(Collectors.toCollection(LinkedHashSet::new));
    }

    // pass semantics are per-EDGE: a strict ≡ and a pass-marked ☷ between the same members live in
    // DIFFERENT groups (matched on the pass set), never merged
    private static boolean sameNature(LinkNature a, LinkNature b) {
        return LinkNatureImpl.samePass(a, b);
    }

    private Integer groupWithNature(int v, LinkNature linkNature) {
        for (Integer g : memberToGroup.getOrDefault(v, Set.of())) {
            Group group = groups.get(g);
            if (group != null && sameNature(group.linkNature, linkNature)) return g;
        }
        return null;
    }

    public boolean add(int v1, LinkNature linkNature, int v2) {
        Integer g1 = groupWithNature(v1, linkNature);
        Integer g2 = groupWithNature(v2, linkNature);
        if (g1 == null && g2 == null) {
            int newGroupId = groupIdProvider.incrementAndGet();
            Set<Integer> set = new LinkedHashSet<>();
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
        for (int v : group2.members) {
            Set<Integer> set = memberToGroup.get(v);
            if (set != null) set.remove(g2i);
            join(v, g1i);
        }
        return true;
    }

    private void join(int v, int groupId) {
        Set<Integer> set = memberToGroup.get(v);
        if (set == null) {
            set = new LinkedHashSet<>();
            memberToGroup.put(v, set);
            indexMember(v); // first-time member
        }
        set.add(groupId);
    }

    public Stream<Integer> variables() {
        return memberToGroup.keySet().stream();
    }

    // the groups of the members whose first real variable this is: they are spelled through it, so the prefix index has
    // them, in the order of memberToGroup (both add a member on its first join). A scan of all members, per member of a
    // group, was quadratic per statement in a builder chain (CodeLaser/maddi-mod#286)
    private Stream<Integer> groupIdsOf(int variable) {
        return membersRootedAt(variable).stream()
                .filter(m -> variable == t.firstRealVariable(m))
                .flatMap(m -> memberToGroup.get(m).stream())
                .distinct();
    }

    // given v, and v.§m ≡ w.§m ≡ x.§m, return v, w, x
    public Stream<Integer> equivalentStream(int variable) {
        return groupIdsOf(variable).flatMap(g -> this.groups.getOrDefault(g, EMPTY).members.stream())
                .map(t::firstRealVariable);
    }

    // the groups (with their nature, which carries the ☷ pass set) that 'variable' belongs to via its §m member.
    // Unlike equivalentStream, this keeps the group boundary so modification propagation can respect the pass
    // semantics ('identical except via remove()', see Iterable.iterator()).
    public Stream<Group> groupsOf(int variable) {
        return groupIdsOf(variable)
                .map(g -> groups.getOrDefault(g, EMPTY));
    }
}
