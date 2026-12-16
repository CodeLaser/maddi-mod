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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import io.codelaser.maddi.modification.link.impl.vertex.VertexTable.Kind;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.LinkNatureImpl;
import io.codelaser.maddi.modification.prepwork.variable.LinkNature;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTable;

/** {@code MakeGraph} on ids: the expansion of a statement's edges onto the faces (subs) of their ends. */
public record IdMakeGraph(VertexTable t, IdGraph graph, List<String> changes, boolean[] recording,
                         java.util.Set<Integer> changedEnds) {

    public IdMakeGraph(VertexTable t, IdGraph graph) {
        this(t, graph, new ArrayList<>(), new boolean[1], new java.util.LinkedHashSet<>());
    }

    // with 'record' on, the edges that changed the graph in this round, printed (to see what does not converge)
    // the other vertices with this vertex's key (a name collision when not empty)
    private String sameKey(int v) {
        StringBuilder sb = new StringBuilder();
        String k = t.key(v);
        for (int i = 0; i < t.size(); i++) {
            if (i != v && t.key(i).equals(k)) sb.append(t.kind(i)).append('#').append(i).append(' ');
        }
        return sb.toString().trim();
    }

    private void record(boolean changed, IdEdge edge) {
        if (changed && recording[0] && changes.size() < 12) {
            changedEnds.add(edge.from());
            changedEnds.add(edge.to());
            changes.add(t.printed(edge.from()) + " " + edge.linkNature() + " " + t.printed(edge.to())
                        + " [" + t.kind(edge.from()) + "#" + edge.from() + " " + t.key(edge.from()) + " | "
                        + t.kind(edge.to()) + "#" + edge.to() + " " + t.key(edge.to())
                        + " sameKey=" + sameKey(edge.from()) + "/" + sameKey(edge.to()) + "]");
        }
    }

    private int makeComparableSub(int base, int sub, int target) {
        int translated = t.rehome(sub, base, target);
        // no duplicate fields in cyclic class references: the real types along the chain must be distinct
        List<Integer> types = t.realTypes(translated);
        return types.size() == types.stream().distinct().count() ? translated : VertexTable.NONE;
    }

    private Map<Integer, Set<Integer>> computeSubs(Set<Integer> modifiedInThisEvaluation) {
        Map<Integer, Set<Integer>> subs = new LinkedHashMap<>();
        for (Map.Entry<Integer, Map<Integer, LinkNature>> entry : graph.edgesWithEquivalence()) {
            int from = entry.getKey();
            for (int scopeVariableFrom : t.scopeVariables(from)) {
                subs.computeIfAbsent(scopeVariableFrom, _ -> new LinkedHashSet<>()).add(from);
            }
            for (Map.Entry<Integer, LinkNature> entry2 : entry.getValue().entrySet()) {
                int vTo = entry2.getKey();
                for (int scopeVariableTo : t.scopeVariables(vTo)) {
                    subs.computeIfAbsent(scopeVariableTo, _ -> new LinkedHashSet<>()).add(vTo);
                }
            }
            if (modifiedInThisEvaluation.contains(from)
                && t.firstRealVariable(from) == from
                && t.flag(from, VertexTable.HAS_VIRTUAL_FIELDS)) {
                if (t.typeFlag(t.type(from), VertexTable.T_MUTABLE)) {
                    // add the mutation field
                    int vf = t.mFieldForType(t.type(from));
                    int mutationFr = t.field(from, vf, t.atomicBooleanType());
                    subs.computeIfAbsent(from, _ -> new LinkedHashSet<>()).add(mutationFr);
                }
            }
        }
        return subs;
    }

    // sufficient array capabilities on the target side when the sub is indexing (TestVarious,9; TestVarious2,5)
    private boolean ensureArraysWhenSubIsIndex(int from, int sub, int target) {
        if (sub == target) return false;
        if (t.kind(from) == Kind.FUNCTIONAL || t.kind(target) == Kind.FUNCTIONAL) return false;
        if (t.kind(sub) == Kind.ELEMENT && t.scopeVariables(sub).contains(from)) {
            Long c = t.indexConstantOrNull(sub);
            if (c == null || c >= 0) {
                return t.arrays(t.type(target)) == t.arrays(t.type(from));
            }
        }
        // cycle protection, Test1, Test2
        Set<Integer> subFields = Set.copyOf(t.fieldsOf(sub));
        Set<Integer> targetFields = Set.copyOf(t.fieldsOf(target));
        return Collections.disjoint(subFields, targetFields);
    }

    private boolean isNotNullConstant(int v) {
        // a someValue marker is an opaque fresh value, like the null constant: it takes no subs
        if (t.flag(v, VertexTable.SOME_VALUE)) return false;
        return !t.flag(v, VertexTable.NULL_CONSTANT);
    }

    boolean expandGraph(String statementIndex, Set<Integer> modifiedInThisEvaluation) {
        t.derivingIn(v -> !graph.engine().vertices().contains(v));
        try {
            return expandGraph0(statementIndex, modifiedInThisEvaluation);
        } finally {
            t.derivingIn(null);
        }
    }

    private boolean expandGraph0(String statementIndex, Set<Integer> modifiedInThisEvaluation) {
        Map<Integer, Set<Integer>> subs = computeSubs(modifiedInThisEvaluation);
        List<IdEdge> newLinks = new ArrayList<>();
        List<IdEdge> directMirrors = new ArrayList<>();
        for (Map.Entry<Integer, Map<Integer, LinkNature>> entry : graph.edges()) {
            int vFrom = entry.getKey();
            for (Map.Entry<Integer, LinkNature> entry2 : entry.getValue().entrySet()) {
                int vTo = entry2.getKey();
                LinkNature linkNature = entry2.getValue();
                if (linkNature.isIdenticalToOrAssignedFromTo()) {
                    boolean direct = graph.isDirect(vFrom, linkNature, vTo);
                    Set<Integer> subsOfFrom = subs.get(vFrom);
                    if (subsOfFrom != null && vTo == t.firstRealVariable(vTo) && isNotNullConstant(vTo)) {
                        for (int s : subsOfFrom) {
                            if (ensureArraysWhenSubIsIndex(vFrom, s, vTo)) {
                                int sub = makeComparableSub(vFrom, s, vTo);
                                if (sub != VertexTable.NONE) {
                                    assert sub != s;
                                    LinkNature ln = t.isVirtualModification(s) ? LinkNatureImpl.makeIdenticalTo(null)
                                            : linkNature;
                                    newLinks.add(new IdEdge(s, ln, sub));
                                    traceMirror(s, ln, sub, vFrom, linkNature, vTo);
                                    if (direct) directMirrors.add(new IdEdge(s, ln, sub));
                                }
                            }
                        }
                    }
                    Set<Integer> subsOfTo = subs.get(vTo);
                    if (subsOfTo != null && vFrom == t.firstRealVariable(vFrom) && isNotNullConstant(vFrom)) {
                        for (int s : subsOfTo) {
                            if (ensureArraysWhenSubIsIndex(vTo, s, vFrom)) {
                                int sub = makeComparableSub(vTo, s, vFrom);
                                if (sub != VertexTable.NONE) {
                                    assert sub != s;
                                    LinkNature ln = t.isVirtualModification(s) ? LinkNatureImpl.makeIdenticalTo(null)
                                            : linkNature;
                                    newLinks.add(new IdEdge(sub, ln, s));
                                    traceMirror(sub, ln, s, vFrom, linkNature, vTo);
                                    if (direct) directMirrors.add(new IdEdge(sub, ln, s));
                                }
                            }
                        }
                    }
                }
            }
            if (t.isSlice(vFrom)) {
                // TestConsumers,2: the connection between filtered and streamed
                newLinks.add(new IdEdge(vFrom, LinkNatureImpl.IS_IN_OBJECT_GRAPH, t.parent(vFrom)));
            }
        }
        boolean change = false;
        for (IdEdge edge : directMirrors) graph.markDirect(edge.from(), edge.linkNature(), edge.to());
        for (IdEdge edge : newLinks) {
            boolean c = graph.mergeEdgeBi(edge.from(), edge.linkNature(), edge.to(), statementIndex);
            record(c, edge);
            change |= c;
        }
        List<IdEdge> extra = new IdExpandSlice(graph).completeSliceInformation();
        for (IdEdge edge : extra) {
            boolean c = graph.simpleAddToGraph(edge.from(), edge.linkNature(), edge.to(), statementIndex);
            record(c, edge);
            change |= c;
        }
        return change;
    }

    // TRACEVAR: a mirror the expansion makes, and the edge it mirrors
    private void traceMirror(int f, LinkNature ln, int to, int vFrom, LinkNature l0, int vTo) {
        String tv = Gate.get("TRACEVAR");
        if (tv != null && (t.printed(f).contains(tv) || t.printed(to).contains(tv))) {
            System.out.println("CTRACE mirror " + t.printed(f) + " " + ln + " " + t.printed(to) + " <- " + t.printed(vFrom)
                               + " " + l0 + " " + t.printed(vTo) + "   in " + IdGraph.methodName());
        }
    }
}
