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

import java.util.List;
import java.util.function.IntPredicate;

import io.codelaser.maddi.modification.link.impl.LinkNatureImpl;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTable;
import io.codelaser.maddi.modification.link.impl.core.CoreTable.Kind;
import io.codelaser.maddi.modification.prepwork.variable.LinkNature;

/**
 * The graph-reading half of {@code WriteLinksAndModification.doVariableReturnRecompute} on ids (cut B in the rust
 * repository's {@code boundary/maddi-engine.md}): a variable's links followed through its shared variable, the
 * detached reps' facts, the expansion of reps into their members, and the reconstructed intra-group assignment
 * edges with their '§m' equivalences. The comments in the Java original give the reasons of each step; this class
 * repeats them in the same order. What follows (the modification faces, scope aliases, the verdict) stays Java's.
 */
public record IdAssembly(VertexTable t, IdGraph graph) {

    /**
     * @param followed       the links before the expansion (the Java original's builder2)
     * @param links          the links after the reconstructed group edges
     * @param afterExpansion the size of {@code links} after the expansion
     */
    public record Assembled(IdLinks followed, IdLinks links, int afterExpansion) {
    }

    /** The expansion passed the link-volume ceiling; the caller degrades the method. */
    public static final class LinkVolumeExceeded extends RuntimeException {
        public final int size;
        public final int followed;

        LinkVolumeExceeded(int size, int followed) {
            super("link volume " + size + ", followed " + followed, null, false, false);
            this.size = size;
            this.followed = followed;
        }
    }

    public Assembled assemble(int variable, IntPredicate overlapWanted, boolean mEquivalence, int volumeCeiling) {
        IdFollowGraph follow = new IdFollowGraph(t, graph);
        // step one, multiple real variables map onto a single shared variable
        int toFollow = graph.translateForward(variable);
        IdLinks links1 = follow.followGraph(toFollow, overlapWanted, mEquivalence);
        IdLinksBuilder builder2;
        if (toFollow != variable) {
            builder2 = new IdLinksBuilder(t, variable);
            boolean pureSource = graph.isPureAssignmentSource(variable);
            for (IdLink link : links1.links()) {
                if (pureSource && link.linkNature().isAssignedFrom() && link.from() == toFollow) continue;
                builder2.add(t.rehome(link.from(), toFollow, variable), link.linkNature(), link.to(),
                        link.mediated(), false);
            }
        } else {
            builder2 = new IdLinksBuilder(t, toFollow);
            for (IdLink link : links1.links()) {
                builder2.add(link.from(), link.linkNature(), link.to(), link.mediated(), link.derived());
            }
        }
        for (int r : graph.detachedReps(variable)) {
            for (IdLink link : follow.followGraph(r, overlapWanted, mEquivalence).links()) {
                int from = t.rehome(link.from(), r, variable);
                int to = link.to();
                if (to == variable || to == from) continue;
                if (isInternalSelfFieldLink(from, to)) continue;
                if (!builder2.contains(from, link.linkNature(), to)) {
                    builder2.add(from, link.linkNature(), to, link.mediated(), false);
                }
            }
        }

        IdLinksBuilder builder = new IdLinksBuilder(t, builder2.primary());
        int followed = builder2.size();
        for (IdLink link : builder2.links()) {
            boolean fromRecipient = link.linkNature().isAssignedFrom();
            boolean toRecipient = link.linkNature() == LinkNatureImpl.IS_ASSIGNED_TO;
            List<Integer> froms = expandShared(link.from(), fromRecipient);
            for (int from : froms) {
                for (int to : expandShared(link.to(), toRecipient)) {
                    if (!isInternalSelfFieldLink(from, to)
                        && !isInvalidFieldContainment(from, link.linkNature(), to)) {
                        builder.add(from, link.linkNature(), to,
                                link.mediated() || graph.isMediatedPair(from, to),
                                !graph.isDirect(from, link.linkNature(), to));
                        if (builder.size() > volumeCeiling) throw new LinkVolumeExceeded(builder.size(), followed);
                    }
                }
            }
        }
        int afterExpansion = builder.size();
        // rank-desc, a stable sort; each edge is checked against what the ones before it added
        List<IdLink> groupEdges = graph.sharedAssignmentEdgeStream(variable)
                .sorted((l1, l2) -> l2.linkNature().rank() - l1.linkNature().rank())
                .toList();
        GROUP_VISITS.addAndGet(groupEdges.size());
        for (IdLink link : groupEdges) {
            int f = link.from();
            int to = link.to();
            if (builder.contains(f, link.linkNature(), to)
                || builder.contains(to, link.linkNature().reverse(), f)
                || isInternalSelfFieldLink(f, to)) continue;
            builder.add(f, link.linkNature(), to,
                    link.mediated() || graph.isMediatedPair(f, to),
                    !graph.isDirect(f, link.linkNature(), to));
            if (t.kind(f) != Kind.RETURN && t.kind(to) != Kind.RETURN
                && !t.virtual(f) && !t.virtual(to) && mEquivalence) {
                int[] m2 = t.modificationFieldEquivalence(f, to);
                LinkNature id = LinkNatureImpl.makeIdenticalTo(null);
                if (m2 != null && !builder.contains(m2[0], id, m2[1])) {
                    builder.add(m2[0], id, m2[1]);
                }
            }
        }
        return new Assembled(builder2.build(), builder.build(), afterExpansion);
    }

    // CodeLaser/maddi-mod#286: the group edges looked at, as WriteLinksAndModification.GROUP_VISITS counts them on the
    // Java route; for TestBuilderChainBench
    private static final java.util.concurrent.atomic.AtomicLong GROUP_VISITS =
            new java.util.concurrent.atomic.AtomicLong();

    public static long groupVisits() {
        return GROUP_VISITS.get();
    }

    /** The visits of a core that does not count here itself ({@code CoreCounts}). */
    public static void addGroupVisits(long visits) {
        GROUP_VISITS.addAndGet(visits);
    }

    private List<Integer> expandShared(int variable, boolean recipientSide) {
        if (!recipientSide) return graph.expandRepToMembers(variable).toList();
        return graph.expandRepToMembers(variable).filter(m -> !graph.isPureAssignmentSource(m)).toList();
    }

    private boolean isInternalSelfFieldLink(int from, int to) {
        int primaryFrom = t.primary(from);
        int primaryTo = t.primary(to);
        if (primaryFrom == VertexTable.NONE || primaryFrom != primaryTo) return false;
        int firstRealFrom = t.firstRealVariable(from);
        int firstRealTo = t.firstRealVariable(to);
        boolean crossField = firstRealFrom != primaryFrom && firstRealTo != primaryTo && firstRealFrom != firstRealTo;
        return !crossField;
    }

    private boolean isInvalidFieldContainment(int from, LinkNature linkNature, int to) {
        if (linkNature == LinkNatureImpl.CONTAINS_AS_FIELD) {
            return !t.virtual(to) && !t.isPartOf(from, to) && !t.expressionScoped(to)
                   && !graph.isPatternBindingOrAlias(from, to);
        }
        if (linkNature == LinkNatureImpl.IS_FIELD_OF) {
            return !t.virtual(from) && t.kind(t.primary(from)) != Kind.RETURN && !t.isPartOf(to, from)
                   && !t.expressionScoped(from) && !graph.isPatternBindingOrAlias(to, from);
        }
        return false;
    }
}
