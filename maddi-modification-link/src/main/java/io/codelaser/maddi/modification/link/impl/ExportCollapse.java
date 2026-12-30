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

import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.DependentVariable;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.This;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.modification.link.impl.translate.VariableTranslationMap;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.variable.Link;
import io.codelaser.maddi.modification.prepwork.variable.LinkNature;
import io.codelaser.maddi.modification.prepwork.variable.Links;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;
import io.codelaser.maddi.modification.prepwork.variable.ObjectCreationVariable;
import io.codelaser.maddi.modification.prepwork.variable.ReturnVariable;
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
     * @param ocFaces    whether faces of created objects are offending
     * @param fieldCycle whether paths round a field cycle are offending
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
     CodeLaser/maddi-mod#285, default since 2026-12-25, opt-out NOCREATEDASSIGNEDONLY: of the links of a summary to an object created in the method, only
     those that say that a name is that object stay ('r ← oc:..'). The others ('expression.elements ∩ oc:..') say something
     of an object that the caller has under no other name. But they stay where the object is all that connects a parameter and the
     result, or two parameters: Guava's 'headSetImpl(toElement)', a Cut of toElement in a Range in the result, has
     'toElement ≤ oc:Cut' and 'result.range.upper ← oc:Cut' only. (A direct link in their place made a copy of an existing object
     of a new one: TestLinkFacts, TestOwnershipFeed.) Not looked at: two parts of one parameter, or of the result. In the caller each such object was one more vertex through which all these names
     were linked again: 805 of the 1,260 links of trino's TranslationMap.translateExpression, a switch with 50 arms behind it.
     A fixed rule, not a maximum: with a maximum, a richer input gives another selection, and summaries do not settle.
     Settable for tests.
     */
    static boolean CREATED_ASSIGNED_ONLY = !Gate.isSet("NOCREATEDASSIGNEDONLY");

    /**
     * @param places the links of the parameters, in order, and those of the return value last; as is the result
     */
    static List<Links> createdAssignedOnly(List<Links> places) {
        Set<List<Variable>> direct = new HashSet<>();
        for (Links links : places) {
            if (links.primary() == null) continue;
            for (Link l : links) {
                direct.add(List.of(l.from(), l.to()));
                direct.add(List.of(l.to(), l.from()));
            }
        }
        List<Map<Variable, List<Link>>> toCreated = places.stream().map(ExportCollapse::toCreated).toList();
        Set<Link> only = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (int i = 1; i < places.size(); i++) {
            for (int k = 0; k < i; k++) {
                Map<Variable, List<Link>> others = toCreated.get(k);
                toCreated.get(i).forEach((created, mine) -> {
                    for (Link m : mine) {
                        for (Link o : others.getOrDefault(created, List.of())) {
                            // what the caller would find through the object
                            if (!direct.contains(List.of(m.from(), o.from()))
                                && m.linkNature().combine(o.linkNature().reverse()).valid()) {
                                only.add(m);
                                only.add(o);
                            }
                        }
                    }
                });
            }
        }
        return places.stream().map(links -> withoutCreated(links, only)).toList();
    }

    /*
     CodeLaser/maddi-mod#209, opt-in OWNERSFACTSONCE: 'children[count] = item; item.parent = this' links 'item.parent ← this' and,
     through it, 'item.parent.children ← this.children', 'item.parent.children ∋ this.children[this.count]', ... With 'this' written
     for 'item.parent' these are true by themselves, or repeat another link of the summary. Every caller that adds a second child
     got them again for each name of the first one. A caller finds them through the assignment. Not the links between §m faces, which
     carry modifications. Settable for tests.
     */
    static boolean OWNERS_FACTS_ONCE = Gate.isSet("OWNERSFACTSONCE");

    /**
     * @param places the links of the parameters, in order, and those of the return value last; as is the result
     */
    static List<Links> ownersFactsOnce(Runtime runtime, List<Links> places) {
        Set<List<Object>> present = null;
        List<Links> result = new ArrayList<>(places.size());
        for (Links links : places) {
            List<Link> assigned = links.primary() == null ? List.of()
                    : links.stream().filter(ExportCollapse::isOwnerInField).toList();
            if (assigned.isEmpty()) {
                result.add(links);
                continue;
            }
            if (present == null) {
                present = new HashSet<>();
                for (Links all : places) {
                    if (all.primary() == null) continue;
                    for (Link l : all) {
                        present.add(List.of(l.from(), l.linkNature(), l.to()));
                        present.add(List.of(l.to(), l.linkNature().reverse(), l.from()));
                    }
                }
            }
            Set<List<Object>> inSummary = present;
            List<Link> kept = links.stream().filter(l -> assigned.stream().noneMatch(a -> a != l
                    && followsFrom(runtime, a, l, inSummary))).toList();
            result.add(kept.size() == links.size() ? links : new LinksImpl(links.primary(), List.copyOf(kept)));
        }
        return result;
    }

    // 'item.parent ← this', 'item.parent ← 1:other': the field of a parameter is given an object that points back, or may. Only an
    // object that a caller has under a name of its own, and no field of it: 'setS.s ← this.s' does not replace 'setS.s ← 0:s'
    private static boolean isOwnerInField(Link l) {
        return l.linkNature() == LinkNatureImpl.IS_ASSIGNED_FROM && l.from() instanceof FieldReference
               && !Util.virtual(l.from()) && Util.primary(l.from()) instanceof ParameterInfo
               && (l.to() instanceof This || l.to() instanceof ParameterInfo)
               && !Util.primary(l.from()).equals(l.to());
    }

    private static boolean followsFrom(Runtime runtime, Link assigned, Link l, Set<List<Object>> present) {
        if (Util.isVirtualModification(l.from()) || Util.isVirtualModification(l.to())) return false;
        VariableTranslationMap toOwner = new VariableTranslationMap(runtime).put(assigned.from(), assigned.to());
        Variable from = toOwner.translateVariableRecursively(l.from());
        Variable to = toOwner.translateVariableRecursively(l.to());
        if (from.equals(l.from()) && to.equals(l.to())) return false;
        return trueOfItself(from, l.linkNature(), to) || present.contains(List.of(from, l.linkNature(), to));
    }

    // 'this.children ← this.children', 'this.children ∋ this.children[i]'. Not 'this.a ← this.b': it says something, and in
    // 'x.p = c ? y.a : y.b' each of the two assignments would make the other one look like that
    private static boolean trueOfItself(Variable from, LinkNature nature, Variable to) {
        if (from.equals(to)) return true;
        if (nature == LinkNatureImpl.CONTAINS_AS_MEMBER || nature == LinkNatureImpl.CONTAINS_AS_FIELD
            || nature == LinkNatureImpl.OBJECT_GRAPH_CONTAINS) return Util.scopeVariables(to).contains(from);
        if (nature == LinkNatureImpl.IS_ELEMENT_OF || nature == LinkNatureImpl.IS_FIELD_OF
            || nature == LinkNatureImpl.IS_IN_OBJECT_GRAPH) return Util.scopeVariables(from).contains(to);
        return nature == LinkNatureImpl.OBJECT_GRAPH_OVERLAPS
               && (Util.scopeVariables(to).contains(from) || Util.scopeVariables(from).contains(to));
    }

    /*
     CodeLaser/maddi-mod#285, with CREATED_ASSIGNED_ONLY: 'key → oc:Tuple._1' at the parameter and 'result.list ≻ oc:Tuple._1' at the
     return value say together that the result contains the key. The engine does not combine '≻' and '←' (in 'x.f ← key' the name
     'x.f' says it), and in the export both links collapse onto the Tuple, to a '≤' and a '∩' from which a caller concludes
     nothing. Before, links to other created objects happened to say it: vavr's LinkedHashMap.put, and through it 23 groupBy
     methods. So the link is made here, from the longest names of the result that contain the part.
     */
    static Links containedThroughPart(List<Links> parameters, Links returnValue) {
        if (returnValue.primary() == null) return returnValue;
        Map<Variable, Set<Variable>> containers = new HashMap<>();
        Set<List<Variable>> pairs = new HashSet<>();
        for (Link l : returnValue) {
            pairs.add(List.of(l.from(), l.to()));
            if (l.linkNature() == LinkNatureImpl.CONTAINS_AS_FIELD && LinkComputerImpl.isFaceOfObjectCreation(l.to())) {
                containers.computeIfAbsent(l.to(), _ -> new HashSet<>()).add(l.from());
            }
        }
        if (containers.isEmpty()) return returnValue;
        Set<Link> added = new HashSet<>();
        for (Links links : parameters) {
            if (links.primary() == null) continue;
            for (Link l : links) {
                if (l.linkNature() != LinkNatureImpl.IS_ASSIGNED_TO) continue;
                Set<Variable> names = containers.getOrDefault(l.to(), Set.of());
                for (Variable name : names) {
                    if (pairs.contains(List.of(name, l.from()))
                        || names.stream().anyMatch(n -> !n.equals(name) && isPartOf(n, name))) continue;
                    added.add(new LinksImpl.LinkImpl(name, LinkNatureImpl.OBJECT_GRAPH_CONTAINS, l.from()));
                }
            }
        }
        if (added.isEmpty()) return returnValue;
        return new LinksImpl(returnValue.primary(),
                Stream.concat(returnValue.stream(), added.stream().sorted()).toList());
    }

    private static boolean isPartOf(Variable part, Variable whole) {
        Variable v = part;
        while (v instanceof FieldReference fr && fr.scopeVariable() != null) {
            v = fr.scopeVariable();
            if (v.equals(whole)) return true;
        }
        return false;
    }

    private static Links withoutCreated(Links links, Set<Link> only) {
        if (links.primary() == null || links.isEmpty()) return links;
        List<Link> kept = links.stream()
                .filter(l -> !(l.from() instanceof ObjectCreationVariable) && !(l.to() instanceof ObjectCreationVariable)
                             || l.linkNature().isIdenticalToOrAssignedFromTo() || only.contains(l)).toList();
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

    /*
     CodeLaser/maddi-mod#285, opt-in COLLAPSETYPEPARAMETERFIELDS: 'extend.head.tail', with 'extend : Stream<T>' and 'head : T'. Of a T
     without a bound a method can read no field, except after a cast ('((Cons<?>) s.head).tail'), and the path does not
     always keep that cast. So the link stays, on the part that is certain: 'r ← s.head.tail' becomes 'r ≤ s.head'.
     vavr's Stream.extend had two thirds of its 2,829 links through such names, and each caller got them all.
     Virtual fields ('§m') are not judged. Settable for tests.
     */
    static boolean TYPE_PARAMETER_FIELDS = Gate.isSet("COLLAPSETYPEPARAMETERFIELDS");

    private static boolean readsFieldOfTypeParameter(Variable v) {
        Variable w = v;
        while (w instanceof FieldReference fr && fr.scopeVariable() != null) {
            ParameterizedType scope = fr.scopeVariable().parameterizedType();
            if (!Util.virtual(fr.fieldInfo()) && !fr.isStatic() && scope.arrays() == 0 && scope.typeParameter() != null
                && scope.typeParameter().typeBounds().stream().allMatch(ParameterizedType::isJavaLangObject)) {
                return true;
            }
            w = fr.scopeVariable();
        }
        return false;
    }

    /*
     CodeLaser/maddi-mod#285, opt-in COLLAPSERESULTFIELDS=k: a summary names at most k fields deep into the object it returns;
     what it says of a deeper part it says of the k-th field: 'r.a.b.c ← p' becomes 'r.a.b ≥ p' for k=2. Virtual fields do not
     count ('r.a.b.§es' stays), nor do names that start at a parameter or 'this'. The parts of a recursive structure are mostly each
     other's parts too, so that a result has a name per path and a link per pair of names, which every caller gets: vavr's
     Stream.extend has 319 names, up to eight fields deep. A fixed rule, not a maximum number of links: with that, a richer
     input gives another selection, and summaries do not settle. Settable for tests; 0 is off.
     */
    static int RESULT_FIELDS = Gate.isSet("COLLAPSERESULTFIELDS") ? Integer.parseInt(Gate.get("COLLAPSERESULTFIELDS")) : 0;

    private static boolean tooDeepInResult(Variable v) {
        int fields = 0;
        Variable w = v;
        while (w instanceof FieldReference fr && fr.scopeVariable() != null) {
            if (!Util.virtual(fr.fieldInfo())) ++fields;
            w = fr.scopeVariable();
        }
        return fields > RESULT_FIELDS && w instanceof ReturnVariable;
    }

    /*
     CodeLaser/maddi-mod#285, on with n=500 unless NOCOLLAPSETOOBJECT is set; COLLAPSETOOBJECT=n gives another maximum, and
     then the two settings below are off unless set, as when this was measured: when the details of a summary are too complicated, it speaks of objects.
     A summary with more than n links that say 'may share something' (∩, ~, ≈) names in those links the object itself in the place of
     its parts: 'expression.arguments ∩ this.analysis.types.§$s' and 'expression.elements ∩ this.analysis.coercions.§$s' become one
     'expression ∩ this.analysis'. With COLLAPSETOOBJECTALL, the links that say more count and move as well ('r.type ← p' becomes
     'r ≥ p'); those between §m faces never do. A method group that calls itself round (a visitor of expressions, the readers of
     nested columns) has a summary with a link per pair of parts that any of its methods touches, and every caller gets them all.
     With COLLAPSETOOBJECTCONTENT, an object keeps the names of its own content: '1:element ∈ this.§ts' and 'r.§$s ~ this.list.§es'
     stay, as the independence verdicts read them; only what is deeper moves, 'this.map.table.§es' to 'this.map'.
     The caller of this method makes sure that a method stays at object level once it got there: with a maximum alone, a richer
     input gives another selection, and summaries do not settle. Settable for tests; 0 is off.
     */
    private static final boolean OBJECT_LEVEL_SET = Gate.isSet("COLLAPSETOOBJECT");
    static int OBJECT_LEVEL = Gate.isSet("NOCOLLAPSETOOBJECT") ? 0
            : OBJECT_LEVEL_SET ? Integer.parseInt(Gate.get("COLLAPSETOOBJECT")) : 500;
    static boolean OBJECT_LEVEL_ALL = !OBJECT_LEVEL_SET || Gate.isSet("COLLAPSETOOBJECTALL");
    static boolean OBJECT_CONTENT = !OBJECT_LEVEL_SET || Gate.isSet("COLLAPSETOOBJECTCONTENT");
    // opt-in: such a method keeps the links with their details for the verdicts on itself, MethodLinkedVariablesImpl.forOwnVerdicts
    static boolean OBJECT_LEVEL_OWN_DETAILS = Gate.isSet("COLLAPSETOOBJECTOWNDETAILS");

    /*
     CodeLaser/maddi-mod#285: a method that runs into the work ceiling is computed once more, and then reads the summaries of its
     callees at object level, before it is given up. On by default since 2026-12-27, opt-out NOOBJECTSONTRIP; OBJECTSONTRIP=n: only
     the summaries with more than n links. Given up, all its parameters
     that it mentions are modified and dependent. OBJECTSONTRIPALL: every method reads them like that, tripped or not; only to
     measure what the coarser input hides. Settable for tests.
     */
    static boolean OBJECTS_ON_TRIP = !Gate.isSet("NOOBJECTSONTRIP");
    static int OBJECTS_ON_TRIP_LINKS = Gate.isSet("OBJECTSONTRIP") ? Integer.parseInt(Gate.get("OBJECTSONTRIP")) : 0;
    static boolean OBJECTS_ALWAYS = Gate.isSet("OBJECTSONTRIPALL");

    /** The summary of a callee, for a caller that is too expensive to compute with the details. */
    static MethodLinkedVariables calleeAtObjectLevel(MethodLinkedVariables mlv) {
        if (mlv == null || mlv.isDefault()) return mlv;
        List<Links> places = Stream.concat(mlv.ofParameters().stream(), Stream.of(mlv.ofReturnValue())).toList();
        if (!moreLinksThan(places, OBJECTS_ON_TRIP_LINKS)) return mlv;
        return new MethodLinkedVariablesImpl(toObjectLevel(mlv.ofReturnValue(), true),
                mlv.ofParameters().stream().map(links -> toObjectLevel(links, true)).toList(),
                mlv.modified(), mlv.assigned(), mlv.deepOnlyModified());
    }

    static boolean tooComplicated(List<Links> places) {
        return moreLinksThan(places, OBJECT_LEVEL);
    }

    private static boolean moreLinksThan(List<Links> places, int maximum) {
        return places.stream().filter(links -> links.primary() != null).flatMap(Links::stream)
                       .filter(ExportCollapse::movesToObjectLevel).count() > maximum;
    }

    private static boolean movesToObjectLevel(Link l) {
        LinkNature n = l.linkNature();
        if (n == LinkNatureImpl.OBJECT_GRAPH_OVERLAPS || n == LinkNatureImpl.SHARES_ELEMENTS
            || n == LinkNatureImpl.SHARES_FIELDS) return true;
        return OBJECT_LEVEL_ALL && n != LinkNatureImpl.IS_DECORATED_WITH && n != LinkNatureImpl.CONTAINS_DECORATION
               && !Util.isVirtualModification(l.from()) && !Util.isVirtualModification(l.to());
    }

    /*
     On by default since 2026-12-26, opt-out NOCOLLAPSETOOBJECTKEEPASSIGNED (always for the callees of a method that tripped): '←', '→' and '≡' between parts of two
     objects stay. They are what carries a modification: of 'listOf ← 0:p.in.list', object level makes 'listOf ≤ 0:p', and
     'l = listOf(p); l.add(x)' no longer modified p. They still count for the maximum. Settable for tests.
     */
    static boolean OBJECT_LEVEL_KEEP_ASSIGNED = !Gate.isSet("NOCOLLAPSETOOBJECTKEEPASSIGNED");

    /*
     On by default since 2026-12-27, opt-out NOCOLLAPSETOOBJECTKEEPELEMENTS: '∈' and '∋' stay as well, between an object and a container inside another object. The
     element is the object itself: of '0:f ∈ this.in.array', object level makes '0:f ≤ this.in', and what a method does to the
     elements of 'in' no longer reached f. With COLLAPSETOOBJECTKEEPELEMENTS=fields, '≺' and '≻' too. Settable for tests.
     */
    static boolean OBJECT_LEVEL_KEEP_ELEMENTS = !Gate.isSet("NOCOLLAPSETOOBJECTKEEPELEMENTS");
    static boolean OBJECT_LEVEL_KEEP_FIELDS = "fields".equals(Gate.get("COLLAPSETOOBJECTKEEPELEMENTS"));

    private static boolean sameObjectAcross(Link l) {
        LinkNature n = l.linkNature();
        boolean stays;
        if (n.isIdenticalToOrAssignedFromTo()) {
            stays = !Util.virtual(l.from()) && !Util.virtual(l.to());
        } else if (n == LinkNatureImpl.IS_ELEMENT_OF) {
            stays = OBJECT_LEVEL_KEEP_ELEMENTS && !Util.virtual(l.from());
        } else if (n == LinkNatureImpl.CONTAINS_AS_MEMBER) {
            stays = OBJECT_LEVEL_KEEP_ELEMENTS && !Util.virtual(l.to());
        } else {
            stays = OBJECT_LEVEL_KEEP_FIELDS && (n == LinkNatureImpl.IS_FIELD_OF || n == LinkNatureImpl.CONTAINS_AS_FIELD)
                    && !Util.virtual(l.from()) && !Util.virtual(l.to());
        }
        return stays && !wholeObjectOf(l.from()).equals(wholeObjectOf(l.to()));
    }

    static Links toObjectLevel(Links links) {
        return toObjectLevel(links, OBJECT_LEVEL_KEEP_ASSIGNED);
    }

    private static Links toObjectLevel(Links links, boolean keepAssigned) {
        if (links.primary() == null || links.isEmpty()) return links;
        List<Link> kept = new ArrayList<>(links.size());
        Set<List<Variable>> pairs = new HashSet<>();
        Map<List<Variable>, LinkNature> moved = new HashMap<>();
        boolean change = false;
        for (Link l : links) {
            boolean moves = movesToObjectLevel(l) && !(keepAssigned && sameObjectAcross(l));
            if (moves && !(objectOf(l.from()).equals(l.from()) && objectOf(l.to()).equals(l.to()))) {
                change = true;
            } else if (moves && l.linkNature() == LinkNatureImpl.OBJECT_GRAPH_OVERLAPS) {
                // may be replaced by a moved link that says more
                moved.put(List.of(l.from(), l.to()), l.linkNature());
            } else {
                kept.add(l);
                pairs.add(List.of(l.from(), l.to()));
            }
        }
        if (!change) return links;
        for (Link l : links) {
            Variable from = objectOf(l.from());
            Variable to = objectOf(l.to());
            if (!movesToObjectLevel(l) || keepAssigned && sameObjectAcross(l) || from.equals(to) || pairs.contains(List.of(from, to))) continue;
            LinkNature nature = nature(l.linkNature(), !from.equals(l.from()), !to.equals(l.to()));
            moved.merge(List.of(from, to), nature, ExportCollapse::bothAtObjectLevel);
        }
        moved.entrySet().stream()
                .map(e -> (Link) new LinksImpl.LinkImpl(e.getKey().get(0), e.getValue(), e.getKey().get(1)))
                .sorted().forEach(kept::add);
        return new LinksImpl(links.primary(), List.copyOf(kept));
    }

    // both hold: '∩' adds nothing to '≤' or '≥'. Guava's TypeResolver.resolveType returns one of the values of
    // this.typeTable.map, 'resolveType ≤ this.typeTable', which the independence verdict reads; a '∩' it does not
    private static LinkNature bothAtObjectLevel(LinkNature a, LinkNature b) {
        if (a.equals(b) || b == LinkNatureImpl.OBJECT_GRAPH_OVERLAPS) return a;
        return a == LinkNatureImpl.OBJECT_GRAPH_OVERLAPS ? b : LinkNatureImpl.OBJECT_GRAPH_OVERLAPS;
    }

    // the parameter, returned or created object, static field, or field of 'this' that the variable is a part of
    private static Variable objectOf(Variable v) {
        Variable object = wholeObjectOf(v);
        return OBJECT_CONTENT && isContentOf(v, object) ? v : object;
    }

    // 'object.§es', 'object.§$$s', or a slice of it: 'object.§$$s[-2]'
    private static boolean isContentOf(Variable v, Variable object) {
        Variable w = v;
        while (w instanceof DependentVariable dv) w = dv.arrayVariable();
        // of 'this' too: of 'this.§$$s[-2]', the values of a map, 'this.§$$s' would be left, and what put() stores values() does not have
        return w instanceof FieldReference fr && Util.virtual(fr.fieldInfo())
               && (object.equals(fr.scopeVariable()) || fr.scopeVariable() instanceof This);
    }

    private static Variable wholeObjectOf(Variable v) {
        Variable w = v;
        while (true) {
            Variable whole = w instanceof FieldReference fr ? fr.scopeVariable()
                    : w instanceof DependentVariable dv ? dv.arrayVariable() : null;
            if (whole == null || whole instanceof This) return w;
            w = whole;
        }
    }

    private static Predicate<Variable> offending(boolean ocFaces, boolean fieldCycle) {
        return v -> ocFaces && LinkComputerImpl.isFaceOfObjectCreation(v)
                    || fieldCycle && LinkComputerImpl.goesRoundAFieldCycle(v)
                    || TYPE_PARAMETER_FIELDS && readsFieldOfTypeParameter(v)
                    || RESULT_FIELDS > 0 && tooDeepInResult(v);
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
        if (TYPE_PARAMETER_FIELDS) {
            while (w instanceof FieldReference fr && readsFieldOfTypeParameter(w)) w = fr.scopeVariable();
        }
        if (RESULT_FIELDS > 0) {
            while (w instanceof FieldReference fr && tooDeepInResult(w)) w = fr.scopeVariable();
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
