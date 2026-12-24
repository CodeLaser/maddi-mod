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

package io.codelaser.maddi.modification.link.impl;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;

import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.variable.Link;
import io.codelaser.maddi.modification.prepwork.variable.LinkNature;
import io.codelaser.maddi.modification.prepwork.variable.Links;
import io.codelaser.maddi.modification.prepwork.variable.ObjectCreationVariable;
import io.codelaser.maddi.modification.prepwork.variable.impl.LinksImpl;

/**
 * CodeLaser/maddi-mod#158, on by default since 2026-12-01 (gate {@code NOCOLLAPSEEXPORT}, presence, turns it off;
 * it was the experiment gate {@code COLLAPSEEXPORT}): the export of a summary collapses
 * the links it used to delete (convergence-in-call-cycles.adoc, design rule "abstraction collapses, it does not
 * delete").
 * <p>
 * Deleting a link with an end that is a face of a created object ({@code oc:N.f}) or that goes round a field cycle
 * is a negative edge: a richer input gives a poorer output, which is how the Jenkins parser ring and Guava's
 * {@code TypeResolver} ring keep alternating. Instead, the offending end is rewritten onto a name that stays: the
 * face onto its marker {@code oc:N}, the cycling path onto its longest prefix that does not go round. The set of names
 * is the one deletion leaves, so the summaries stay bounded; the fact survives as an over-approximation:
 * <ul>
 *     <li>{@code ≤} (or {@code ≥} the other way round) when the other end was the deleted end's object or a part of
 *     it: same object, field, element;</li>
 *     <li>{@code ∩} otherwise, and when both ends collapse.</li>
 * </ul>
 * A pair the summary already links keeps its own link; two collapsed links on one pair with other natures become
 * {@code ∩}. An end whose offending variable sits inside an index is dropped, as before. The modified and assigned
 * sets keep their deletion (COLLAPSEPROBE: at most a few dozen variables per corpus).
 */
final class ExportCollapse {
    // settable for tests
    static boolean ON = !Gate.isSet("NOCOLLAPSEEXPORT");

    private ExportCollapse() {
    }

    /**
     * @param links      a place of the summary (the return value, a parameter), before the export's deletions
     * @param ocFaces    whether faces of created objects are offending (not under KEEPOCFACES)
     * @param fieldCycle whether paths round a field cycle are offending (not under NOFIELDCYCLE)
     * @param nameable   the markers of created objects a caller can reach: see {@link #nameableMarkers}
     */
    static Links collapse(Links links, boolean ocFaces, boolean fieldCycle, Set<Variable> nameable) {
        if (links.primary() == null || links.isEmpty()) return links;
        Predicate<Variable> offending = offending(ocFaces, fieldCycle);
        List<Link> kept = new ArrayList<>(links.size());
        List<Link> toCollapse = new ArrayList<>();
        Set<List<Variable>> pairs = new HashSet<>();
        for (Link l : links) {
            if (Stream.concat(l.from().variableStreamDescend(), l.to().variableStreamDescend()).anyMatch(offending)) {
                toCollapse.add(l);
            } else {
                kept.add(l);
                pairs.add(List.of(l.from(), l.to()));
            }
        }
        if (toCollapse.isEmpty()) return links;
        Map<List<Variable>, LinkNature> collapsed = new HashMap<>();
        for (Link l : toCollapse) {
            Variable from = collapseEnd(l.from(), ocFaces, fieldCycle, offending);
            Variable to = collapseEnd(l.to(), ocFaces, fieldCycle, offending);
            if (from == null || to == null || from.equals(to)) continue;
            // a created object no kept link of the summary names is one the caller cannot reach (it stayed inside
            // the method, 'l.add(r)' on a local list): a fact about it says nothing to the caller
            if (from instanceof ObjectCreationVariable && !nameable.contains(from)
                || to instanceof ObjectCreationVariable && !nameable.contains(to)) continue;
            if (!links.primary().equals(Util.primary(from))) continue;
            // a §m link pairs two §m faces; its collapse onto an object is no §m link, and is dropped as before
            if (Util.isVirtualModification(from) != Util.isVirtualModification(to)) continue;
            List<Variable> pair = List.of(from, to);
            if (pairs.contains(pair)) continue;
            LinkNature nature = nature(l.linkNature(), !from.equals(l.from()), !to.equals(l.to()));
            collapsed.merge(pair, nature, (a, b) -> a.equals(b) ? a : LinkNatureImpl.OBJECT_GRAPH_OVERLAPS);
        }
        if (collapsed.isEmpty() && kept.size() == links.size()) return links;
        List<Link> added = new ArrayList<>(collapsed.size());
        collapsed.forEach((pair, nature) -> added.add(new LinksImpl.LinkImpl(pair.get(0), nature, pair.get(1))));
        added.sort(null);
        kept.addAll(added);
        return new LinksImpl(links.primary(), List.copyOf(kept));
    }

    /*
     CodeLaser/maddi-mod#285, opt-in CREATEDASSIGNEDONLY: of the links of a summary to an object created in the method, only
     those that say that a name is that object stay ('r ← oc:..'). The others ('expression.elements ∩ oc:..') say something
     of an object that the caller has under no other name. What it connects, a parameter and the result or two parameters, gets a
     link of its own when it has none: Guava's 'headSetImpl(toElement)', a Cut of toElement in a Range in the result, had
     'toElement ≤ oc:Cut' and 'result.range.upper ← oc:Cut' only. Not done: two parts of one parameter, or of the result. In the caller each such object was one more vertex through which all these names
     were linked again: 805 of the 1,260 links of trino's TranslationMap.translateExpression, a switch with 50 arms behind it.
     A fixed rule, not a maximum: with a maximum, a richer input gives another selection, and summaries do not settle.
     Settable for tests.
     */
    static boolean CREATED_ASSIGNED_ONLY = Gate.isSet("CREATEDASSIGNEDONLY");

    /**
     * @param places the links of the parameters, in order, and those of the return value last; as is the result
     */
    static List<Links> createdAssignedOnly(List<Links> places) {
        List<Links> result = new ArrayList<>(places.size());
        for (Links links : places) result.add(withoutCreated(links));
        Set<List<Variable>> direct = new HashSet<>();
        for (Links links : result) {
            if (links.primary() == null) continue;
            for (Link l : links) {
                direct.add(List.of(l.from(), l.to()));
                direct.add(List.of(l.to(), l.from()));
            }
        }
        // the return value first: a link between a parameter and the return value is written there
        for (int i = places.size() - 1; i > 0; i--) {
            Map<Variable, List<Link>> mine = toCreated(places.get(i));
            if (mine.isEmpty()) continue;
            Map<List<Variable>, LinkNature> through = new HashMap<>();
            for (int k = 0; k < i; k++) {
                toCreated(places.get(k)).forEach((created, others) -> {
                    for (Link m : mine.getOrDefault(created, List.of())) {
                        for (Link o : others) {
                            List<Variable> pair = List.of(m.from(), o.from());
                            if (direct.contains(pair)
                                || Util.isVirtualModification(m.from()) != Util.isVirtualModification(o.from())) continue;
                            // what the caller would find through the object
                            LinkNature nature = m.linkNature().combine(o.linkNature().reverse());
                            if (!nature.valid()) continue;
                            through.merge(pair, nature,
                                    (a, b) -> a.equals(b) ? a : LinkNatureImpl.OBJECT_GRAPH_OVERLAPS);
                        }
                    }
                });
            }
            if (through.isEmpty()) continue;
            List<Link> added = new ArrayList<>(through.size());
            through.forEach((pair, nature) -> added.add(new LinksImpl.LinkImpl(pair.get(0), nature, pair.get(1))));
            added.sort(null);
            List<Link> all = new ArrayList<>(result.get(i).stream().toList());
            all.addAll(added);
            result.set(i, new LinksImpl(places.get(i).primary(), List.copyOf(all)));
        }
        return result;
    }

    private static Links withoutCreated(Links links) {
        if (links.primary() == null || links.isEmpty()) return links;
        List<Link> kept = links.stream()
                .filter(l -> !(l.from() instanceof ObjectCreationVariable) && !(l.to() instanceof ObjectCreationVariable)
                             || l.linkNature().isIdenticalToOrAssignedFromTo()).toList();
        return kept.size() == links.size() ? links : new LinksImpl(links.primary(), kept);
    }

    private static Map<Variable, List<Link>> toCreated(Links links) {
        if (links.primary() == null || links.isEmpty()) return Map.of();
        Map<Variable, List<Link>> map = new HashMap<>();
        for (Link l : links) {
            if (l.to() instanceof ObjectCreationVariable) map.computeIfAbsent(l.to(), _ -> new ArrayList<>()).add(l);
        }
        return map;
    }

    private static Predicate<Variable> offending(boolean ocFaces, boolean fieldCycle) {
        return v -> ocFaces && LinkComputerImpl.isFaceOfObjectCreation(v)
                    || fieldCycle && LinkComputerImpl.goesRoundAFieldCycle(v);
    }

    /**
     * The markers of created objects that an end of a link the export keeps names, over every place of the summary:
     * the objects a caller can reach. Monotone: more kept links name more markers.
     */
    static Set<Variable> nameableMarkers(List<Links> places, boolean ocFaces, boolean fieldCycle) {
        Predicate<Variable> offending = offending(ocFaces, fieldCycle);
        Set<Variable> markers = new HashSet<>();
        for (Links links : places) {
            if (links == null || links.primary() == null) continue;
            for (Link l : links) {
                if (Stream.concat(l.from().variableStreamDescend(), l.to().variableStreamDescend())
                        .anyMatch(offending)) continue;
                Stream.concat(l.from().variableStreamDescend(), l.to().variableStreamDescend())
                        .filter(v -> v instanceof ObjectCreationVariable)
                        .forEach(markers::add);
            }
        }
        return markers;
    }

    // the face onto its marker, the cycling path onto its longest prefix that does not go round; null when the
    // offending variable is not on the end's own scope chain (an index)
    private static Variable collapseEnd(Variable v, boolean ocFaces, boolean fieldCycle, Predicate<Variable> offending) {
        Variable w = v;
        if (ocFaces && LinkComputerImpl.isFaceOfObjectCreation(w)) w = Util.primary(w);
        if (fieldCycle) {
            while (w != null && LinkComputerImpl.goesRoundAFieldCycle(w)) {
                w = w instanceof FieldReference fr ? fr.scopeVariable() : null;
            }
        }
        if (w == null || w.variableStreamDescend().anyMatch(offending)) return null;
        return w;
    }

    /*
     The collapsed end stands for an object of which the deleted end was a part. 'from n to' with 'to' collapsed:
     when 'from' was 'to' or a part of it (identity, assignment, field, element), it is in the collapsed object's
     graph (≤); any other nature says only that the two graphs meet (∩). Mirrored when 'from' collapsed.
     */
    private static LinkNature nature(LinkNature n, boolean fromCollapsed, boolean toCollapsed) {
        if (fromCollapsed && toCollapsed) return LinkNatureImpl.OBJECT_GRAPH_OVERLAPS;
        if (toCollapsed) {
            boolean partOf = n.isIdenticalToOrAssignedFromTo()
                             || n == LinkNatureImpl.IS_FIELD_OF || n == LinkNatureImpl.IS_ELEMENT_OF
                             || n == LinkNatureImpl.COULD_BE_ELEMENT_OF || n == LinkNatureImpl.IS_IN_OBJECT_GRAPH;
            return partOf ? LinkNatureImpl.IS_IN_OBJECT_GRAPH : LinkNatureImpl.OBJECT_GRAPH_OVERLAPS;
        }
        boolean contains = n.isIdenticalToOrAssignedFromTo()
                           || n == LinkNatureImpl.CONTAINS_AS_FIELD || n == LinkNatureImpl.CONTAINS_AS_MEMBER
                           || n == LinkNatureImpl.COULD_CONTAIN_AS_MEMBER || n == LinkNatureImpl.OBJECT_GRAPH_CONTAINS;
        return contains ? LinkNatureImpl.OBJECT_GRAPH_CONTAINS : LinkNatureImpl.OBJECT_GRAPH_OVERLAPS;
    }
}
