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
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntPredicate;
import java.util.stream.Stream;

import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.LinkNatureImpl;
import io.codelaser.maddi.modification.link.impl.graph.IncrementalFixpointEngine;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTable;
import io.codelaser.maddi.modification.link.impl.core.CoreTable.Kind;
import io.codelaser.maddi.modification.prepwork.variable.LinkNature;

/**
 * {@code linkgraph.FollowGraph} on ids: the links of one primary, read from the closure. The first piece of the
 * extraction moved into the core (cut B in the rust repository's {@code boundary/maddi-engine.md}); see
 * {@code FollowGraph} for the reasons of each step, which this class repeats in the same order.
 */
public record IdFollowGraph(VertexTable t, IdGraph graph) {

    private static final boolean RETURN_FIELD_FACE = !Gate.isSet("NORETURNFIELDFACE");
    private static final boolean NO_DFP = Gate.isSet("NODFP");
    private static final boolean NO_RV_REV = Gate.isSet("NORVREV");

    // ownName: found under a name that only the parameter's own expansion gives (FIELDFACEEXPAND=from)
    private record FromPair(int queryFrom, int emitFrom, boolean ownName) {
        FromPair(int queryFrom, int emitFrom) {
            this(queryFrom, emitFrom, false);
        }
    }

    private record Edge(int from, LinkNature linkNature, int to) {
    }

    /**
     * @param overlapWanted see {@code Graph.setOverlapWanted}; null: every '∩' is written
     * @param mEquivalence  whether a '§m' equivalence comes with an identity or assignment between real variables
     *                      (FollowGraph's virtualFieldComputer != null)
     */
    public IdLinks followGraph(int primary, IntPredicate overlapWanted, boolean mEquivalence) {
        IdLinksBuilder builder = new IdLinksBuilder(t, primary);
        boolean primaryIsShared = t.kind(primary) == Kind.SHARED;
        List<FromPair> fromList = new ArrayList<>();
        if (t.kind(primary) == Kind.THIS) {
            if (graph.containsVariable(primary)) fromList.add(new FromPair(primary, primary));
        } else {
            List<Integer> faces = primaryIsShared
                    ? List.copyOf(graph.sharedVariables().groupVariables(primary)) : List.of(primary);
            for (int v : graph.verticesPartOf(primary)) {
                fromList.add(new FromPair(v, v));
            }
            // FIELDFACEEXPAND=from: a parameter's own parts under all their names; for a return variable these are many
            // (vavr's LinkedHashMap.wrapNonUnique), and its links name them already
            boolean ownNames = t.kind(primary) == Kind.PARAMETER;
            for (int v : graph.verticesWithRepInScope()) {
                if (t.isPartOf(primary, v)) continue;
                List<Integer> names = graph.expandRepToMembers(v).toList();
                (ownNames ? graph.expandRepToOwnNames(v) : names.stream()).filter(e -> e != v).forEach(e -> {
                    boolean ownName = ownNames && !names.contains(e);
                    if (primaryIsShared && t.isPartOf(primary, e)) {
                        fromList.add(new FromPair(v, e));
                        return;
                    }
                    for (int face : faces) {
                        if (t.isPartOf(face, e)) {
                            int emit = face == primary ? e : graph.rehome(e, face, primary);
                            fromList.add(new FromPair(v, emit, ownName));
                            return;
                        }
                    }
                    if (!NO_DFP) {
                        for (int sibling : assignmentRecipients(e)) {
                            for (int face : faces) {
                                if (t.isPartOf(face, sibling)) {
                                    int emit = face == primary ? sibling : graph.rehome(sibling, face, primary);
                                    fromList.add(new FromPair(v, emit));
                                    return;
                                }
                            }
                        }
                    }
                });
            }
        }
        fromList.sort(Comparator
                .comparing((FromPair p) -> t.name(p.emitFrom()))
                .thenComparing(p -> p.emitFrom(), this::tieBreak)
                .thenComparing(p -> t.name(p.queryFrom()))
                .thenComparing(p -> p.queryFrom(), this::tieBreak));
        insertionSortPartsFirst(fromList);

        List<IdLink> reverseReturnFacts = new ArrayList<>();
        if (t.kind(primary) != Kind.RETURN && !NO_RV_REV) {
            for (int v : graph.verticesWithReturnPrimary()) {
                List<Integer> faces = primaryIsShared
                        ? List.copyOf(graph.sharedVariables().groupVariables(primary)) : List.of(primary);
                graph.closureStream(v).forEach(entry -> {
                    int to = entry.getKey();
                    int emit = VertexTable.NONE;
                    if (t.isPartOf(primary, to)) {
                        emit = to;
                    } else {
                        for (int e : graph.expandRepToMembers(to).filter(e -> e != to).toList()) {
                            for (int face : faces) {
                                if (t.isPartOf(face, e)) {
                                    emit = face == primary ? e : graph.rehome(e, face, primary);
                                    break;
                                }
                            }
                            if (emit != VertexTable.NONE) break;
                        }
                    }
                    LinkNature reversed = entry.getValue().reverse();
                    if (emit != VertexTable.NONE && reversed.valid() && t.acceptModificationLink(emit, v)) {
                        reverseReturnFacts.add(new IdLink(emit, reversed, v));
                    }
                });
            }
        }

        Set<Edge> block = new HashSet<>();
        int emitted = 0;
        for (FromPair fromPair : fromList) {
            int from = fromPair.emitFrom();
            Stream<Map.Entry<Integer, LinkNature>> all = graph.closureStream(fromPair.queryFrom());
            if (overlapWanted != null && !t.virtual(from)) {
                boolean fromWanted = overlapWanted.test(from);
                if (!fromWanted) {
                    all = all.filter(e -> e.getValue() != LinkNatureImpl.OBJECT_GRAPH_OVERLAPS
                                          || t.virtual(e.getKey()) || overlapWanted.test(e.getKey()));
                }
            }
            List<Map.Entry<Integer, LinkNature>> entries = all
                    .sorted((e1, e2) -> {
                        int c = e2.getValue().rank() - e1.getValue().rank();
                        if (c != 0) return c;
                        boolean p1 = t.isPrimary(e1.getKey());
                        boolean p2 = t.isPrimary(e2.getKey());
                        if (p1 && !p2) return 1;
                        if (p2 && !p1) return -1;
                        c = t.name(e1.getKey()).compareTo(t.name(e2.getKey()));
                        return c != 0 ? c : tieBreak(e1.getKey(), e2.getKey());
                    })
                    .toList();

            int primaryFrom = t.primary(from);
            int firstRealFrom = t.firstRealVariable(from);
            for (Map.Entry<Integer, LinkNature> entry : entries) {
                LinkNature linkNature = entry.getValue();
                int to = entry.getKey();
                int primaryTo = t.primary(to);
                int firstRealTo = t.firstRealVariable(to);
                if (IncrementalFixpointEngine.TRACE) {
                    boolean internal = primaryTo == primaryFrom
                                       && !(firstRealFrom != primaryFrom && firstRealTo != primaryTo
                                            && firstRealFrom != firstRealTo);
                    String verdict = !linkNature.valid() ? "invalid" : internal ? "internal"
                            : !t.acceptModificationLink(from, to) ? "not accepted"
                            : block.contains(new Edge(from, linkNature, to)) ? "blocked" : "emitted";
                    IncrementalFixpointEngine.lt("follow primary=" + t.printed(primary) + " " + t.printed(from) + " "
                                                 + linkNature + " " + t.printed(to) + " query="
                                                 + t.printed(fromPair.queryFrom()) + " : " + verdict);
                }
                if (linkNature.valid()
                    // a part of the parameter with another part of it: read as the parameter stored in a field
                    // ('selector.instance.left.§m ≡ selector.instance.§m', fernflower's EcjStringRecognizer.recognize)
                    && !(fromPair.ownName() && primaryTo == primaryFrom)
                    && (primaryTo != primaryFrom ||
                        firstRealFrom != primaryFrom &&
                        firstRealTo != primaryTo &&
                        firstRealFrom != firstRealTo)
                    && t.acceptModificationLink(from, to)
                    && block.add(new Edge(from, linkNature, to))) {
                    builder.add(from, linkNature, to);
                    ++emitted;
                    if (IncrementalFixpointEngine.WORK_OPS) {
                        graph.engine().countExtracted(linkNature + " " + (t.virtual(from) ? 'v' : 'r')
                                                      + (t.virtual(to) ? 'v' : 'r'));
                    }
                    if (linkNature.isIdenticalToOrAssignedFromTo()
                        && (RETURN_FIELD_FACE ? t.kind(to) != Kind.RETURN && t.kind(from) != Kind.RETURN
                            : t.kind(primaryTo) != Kind.RETURN && t.kind(primaryFrom) != Kind.RETURN)
                        && !t.virtual(from)
                        && !t.virtual(to)
                        && !(t.kind(primaryTo) == Kind.MARKER && t.flag(primaryTo, VertexTable.SOME_VALUE))
                        && mEquivalence) {
                        int[] m2 = t.modificationFieldEquivalence(from, to);
                        LinkNature id = LinkNatureImpl.makeIdenticalTo(null);
                        if (m2 != null && !builder.contains(m2[0], id, m2[1])) {
                            builder.add(m2[0], id, m2[1]);
                        }
                    }
                    block.add(new Edge(to, linkNature.reverse(), from));
                    Set<Integer> scopeFrom = t.scopeVariables(from);
                    for (LinkNature lnUp : linkNature.redundantFromUp()) {
                        for (int sv : scopeFrom) {
                            block.add(new Edge(sv, lnUp, to));
                        }
                    }
                    Set<Integer> scopeTo = t.scopeVariables(to);
                    for (LinkNature lnUp : linkNature.redundantToUp()) {
                        for (int sv : scopeTo) {
                            block.add(new Edge(from, lnUp, sv));
                        }
                    }
                    for (LinkNature lnBoth : linkNature.redundantUp()) {
                        for (int fromUp : scopeFrom) {
                            for (int toUp : scopeTo) {
                                block.add(new Edge(fromUp, lnBoth, toUp));
                            }
                        }
                    }
                }
            }
        }
        graph.engine().chargeExtraction(emitted);
        reverseReturnFacts.sort(Comparator
                .comparing((IdLink l) -> t.name(l.from()))
                .thenComparing(IdLink::from, this::tieBreak)
                .thenComparing(l -> l.linkNature().rank())
                .thenComparing(l -> t.name(l.to()))
                .thenComparing(IdLink::to, this::tieBreak));
        for (IdLink link : reverseReturnFacts) {
            if (block.add(new Edge(link.from(), link.linkNature(), link.to()))) {
                builder.add(link.from(), link.linkNature(), link.to());
                block.add(new Edge(link.to(), link.linkNature().reverse(), link.from()));
            }
        }
        return builder.build();
    }

    // Graph.assignmentRecipients: the siblings in source's groups that source was assigned to
    private List<Integer> assignmentRecipients(int source) {
        List<Integer> result = null;
        for (int sibling : graph.allShared(source)) {
            if (sibling == source || !graph.assignmentSources(sibling).contains(source)) continue;
            if (result == null) result = new ArrayList<>();
            result.add(sibling);
        }
        return result == null ? List.of() : result;
    }

    // CanonicalVirtuals.TIE_BREAK: one vertex is one variable; two of one name by their identities
    private int tieBreak(int a, int b) {
        if (a == b) return 0;
        return t.chainToken(a).compareTo(t.chainToken(b));
    }

    private void insertionSortPartsFirst(List<FromPair> fromList) {
        for (int i = 1; i < fromList.size(); i++) {
            FromPair p = fromList.get(i);
            int j = i - 1;
            while (j >= 0 && partsFirst(fromList.get(j), p) > 0) {
                fromList.set(j + 1, fromList.get(j));
                j--;
            }
            fromList.set(j + 1, p);
        }
    }

    private int partsFirst(FromPair p1, FromPair p2) {
        int v1 = p1.emitFrom();
        int v2 = p2.emitFrom();
        if (v1 == v2) return 0;
        if (t.isPartOf(v1, v2)) return 1;
        if (t.isPartOf(v2, v1)) return -1;
        return t.isPartOfComparator(v1, v2);
    }
}
