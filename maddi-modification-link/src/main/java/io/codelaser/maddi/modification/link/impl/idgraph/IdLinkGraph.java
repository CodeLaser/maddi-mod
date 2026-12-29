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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BinaryOperator;
import java.util.function.IntUnaryOperator;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import io.codelaser.maddi.modification.link.impl.core.CoreTable.Kind;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.LinkNatureImpl;
import io.codelaser.maddi.modification.link.impl.graph.IncrementalFixpointEngine;
import io.codelaser.maddi.modification.prepwork.variable.LinkNature;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTable;

/** One statement's links into the graph, then the expansion to a fixpoint. */
public class IdLinkGraph {
    private final VertexTable t;
    private final IdGraph graph;
    private final IdMakeGraph makeGraph;

    /**
     * A method's link graph, with its engine. Everything the engine is made of is the core's own: the labels'
     * algebra, the table's order and printer, the composite filters; the caller hands in only facts.
     *
     * @param objectGraphLinks {@code Options.objectGraphLinks}: the closure keeps '∩', '≤' and '≥' (otherwise
     *                         PRODUCTION drops them, as linking's applications do not consume them and they are
     *                         quadratic on deep structures), and '∩' is computed per statement (#92)
     * @param nullTerminal     {@code Options.nullConstantReturns}, see {@link IdComposite}
     * @param altSourcesOff    no alternatives: the retry after a work ceiling, see {@link IdGraph#alternativesMarked}
     */
    public static IdLinkGraph create(VertexTable table, boolean objectGraphLinks, boolean nullTerminal,
                                     boolean altSourcesOff) {
        BinaryOperator<LinkNature> best = LinkNatureImpl.COMBO_LABELS ? LinkNatureImpl::join : LinkNature::best;
        Predicate<LinkNature> valid = objectGraphLinks ? LinkNature::valid
                : ln -> ln.valid() && ln != LinkNatureImpl.OBJECT_GRAPH_OVERLAPS
                        && ln != LinkNatureImpl.IS_IN_OBJECT_GRAPH && ln != LinkNatureImpl.OBJECT_GRAPH_CONTAINS;
        IdComposite composite = new IdComposite(table, nullTerminal);
        IncrementalFixpointEngine<Integer, LinkNature> engine = new IncrementalFixpointEngine<>(LinkNature::combine,
                best, valid, LinkNature::score, LinkNature::reverse, table::printed, table::compare,
                composite.acceptForComposite(), composite.acceptComposite());
        // diagnostic ENGINELOG=<dir>: the engine's mutations, for a replay elsewhere
        if (EngineLog.DIR != null) EngineLog.attach(engine, table, objectGraphLinks, nullTerminal);
        if (LinkNatureImpl.COMBO_LABELS) {
            engine.setCombination(LinkNatureImpl::split, LinkNatureImpl::implied, LinkNatureImpl::outward);
            if (!Gate.isSet("NOSELFEDGES")) {
                engine.setLoopLabel(LinkNatureImpl::loop, !"raw".equals(Gate.get("SELFEDGES")));
            }
        }
        if (objectGraphLinks && (Gate.isSet("REACHCHECK") || Gate.isSet("REACHIMPLICIT"))) {
            engine.setReachCheck(LinkNatureImpl.OBJECT_GRAPH_CONTAINS);
        }
        // CodeLaser/maddi-mod#92: '∩' is computed once per statement from the rest of the closure, not derived and stored
        if (objectGraphLinks) {
            engine.setImplicitLabel(LinkNatureImpl.OBJECT_GRAPH_OVERLAPS, composite.implicitMiddleOk(),
                    composite.implicitPairOk());
        }
        return new IdLinkGraph(table, new IdGraph(table, engine, altSourcesOff));
    }

    public IdLinkGraph(VertexTable t, IdGraph graph) {
        this.t = t;
        this.graph = graph;
        this.makeGraph = new IdMakeGraph(t, graph);
    }

    public IdGraph graph() {
        return graph;
    }

    /** The expansion did not settle in 30 rounds: {@code LinkGraph} makes it a {@code DegradedAnalysisException(EXPANSION_ROUNDS)}. */
    public static final class ExpansionRounds extends RuntimeException {
        public final int[] ends;

        public ExpansionRounds(String lastChanges, int[] ends) {
            super(lastChanges, null, false, false);
            this.ends = ends;
        }
    }

    /**
     * {@code LinkGraph.compute}, first half: removes what the statement ends, reduces and respells its links, and
     * returns them per recipient, in the order the second half adds them. {@code newLinks} in the caller's iteration
     * order (the original iterates a map of Variables, and the first reducible intermediate found is the one
     * reduced). The caller translates the result through the statement's constant map, which is Java's (CST
     * expressions: an index or a scope expression that holds a constant), and hands it to {@link #computeFinish}.
     */
    public List<IdLinks> computeStart(String statementIndex, Map<Integer, IdLinks> newLinks, Set<Integer> assigned,
                                      Set<Integer> computed) {
        graph.newStatement();
        Set<Integer> toRemove = graph.withIndexSpellings(assigned);
        oldValues.clear();
        if (IdGraph.OLD_VALUES) {
            for (int v : assigned) {
                List<Integer> values = graph.valuesOf(v);
                if (!values.isEmpty()) oldValues.put(v, values);
            }
        }
        if (IdGraph.KEEP_STORES) graph.keepStores(assigned, statementIndex);
        graph.dropDetached(toRemove);
        graph.evictReassignedSources(toRemove, statementIndex);
        graph.dropReassignedFaces(toRemove, statementIndex);
        if (toRemove != assigned) graph.dropOtherSpellings(toRemove, assigned);
        graph.dropOldValue(computed, statementIndex);
        Set<Integer> allToRemove = graph.variables().stream()
                .filter(v -> toRemove.contains(t.firstRealVariable(v)))
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (!allToRemove.isEmpty()) {
            graph.remove(allToRemove);
        }
        Set<Integer> allToRemove2 = graph.eqVariables()
                .filter(v -> toRemove.contains(t.firstRealVariable(v)))
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (!allToRemove2.isEmpty()) {
            graph.removeEquivalence(allToRemove2);
        }

        Reduce r = reduceLinks(newLinks);
        IdLinks carried = carriedReturn;
        carriedReturn = null;
        if (r != null && r.clear != VertexTable.NONE) {
            graph.clear(r.clear, statementIndex);
        }
        Map<Integer, IdLinks> newLinks2 = r == null ? respellSelfReassignment(newLinks) : r.newLinks;
        if (r != null && t.kind(r.clear) == Kind.RETURN && carried != null) {
            // see carryReturn: the earlier returns' values, next to this statement's
            IdLinks now = newLinks2.get(r.clear);
            newLinks2 = new LinkedHashMap<>(newLinks2);
            newLinks2.put(r.clear, now == null ? carried : now.merge(carried));
        }
        return newLinks2.entrySet()
                .stream()
                .filter(e -> t.kind(e.getKey()) != Kind.THIS)
                .filter(e -> e.getValue().primary() != VertexTable.NONE)
                .sorted((e1, e2) -> t.compare(e1.getKey(), e2.getKey()))
                .map(Map.Entry::getValue)
                .toList();
    }

    /** {@code LinkGraph.compute}, second half: {@code statementLinks} is {@link #computeStart}'s result, translated. */
    public void computeFinish(String statementIndex, List<IdLinks> statementLinksPerRecipient,
                              Set<Integer> modifiedInThisEvaluation) {
        List<IdLink> statementLinks = new ArrayList<>();
        statementLinksPerRecipient.forEach(links -> statementLinks.addAll(links.links()));
        // a recipient of several values in this statement forms no group with them
        graph.markMultiValuedRecipients(statementLinks);
        if (Gate.get("TRACEVAR") != null) {
            String tv = Gate.get("TRACEVAR");
            for (IdLink link : statementLinks) {
                if (t.printed(link.from()).contains(tv) || t.printed(link.to()).contains(tv)) {
                    System.out.println("CTRACE stmtlink " + statementIndex + " " + t.printed(link.from()) + " "
                                       + link.linkNature() + " " + t.printed(link.to()) + "   in " + t.methodName());
                }
            }
        }
        graph.startUpdate();
        for (IdLink link : graph.inBatchOrder(statementLinks, IdGraph.EDGE_ORDER_LINKS, IdLink::from,
                IdLink::linkNature, IdLink::to, statementIndex)) {
            graph.addStatementLink(link.from(), link.linkNature(), link.to(), statementIndex, link.mediated());
        }
        graph.afterBatch();

        boolean change = true;
        int cycleProtection = 0;
        while (change) {
            ++cycleProtection;
            if (cycleProtection > 30) {
                String last = String.join("; ", makeGraph.changes());
                int[] ends = makeGraph.changedEnds().stream().mapToInt(Integer::intValue).toArray();
                makeGraph.changes().clear();
                makeGraph.changedEnds().clear();
                throw new ExpansionRounds(last, ends);
            }
            // the last round's changes, for the report of a non-converging expansion
            makeGraph.changes().clear();
            makeGraph.changedEnds().clear();
            makeGraph.recording()[0] = cycleProtection == 30;
            change = makeGraph.expandGraph(statementIndex, modifiedInThisEvaluation);
            graph.endRound();
        }
        graph.endUpdate();
    }

    /*
     Links that hold before a block inside an expression is linked: the pattern binding of a switch expression's
     arm (ExpressionVisitor.evaluateSwitchEntry). The statement's own compute comes after the block.
     */
    public void addBeforeBlock(String statementIndex, IdLinks links) {
        if (links.isEmpty()) return;
        for (IdLink link : links.links()) {
            graph.addStatementLink(link.from(), link.linkNature(), link.to(), statementIndex, link.mediated());
        }
        int rounds = 0;
        while (makeGraph.expandGraph(statementIndex, Set.of())) {
            if (++rounds > 30) throw new ExpansionRounds("", new int[0]);
        }
    }

    private final Set<Integer> intermediateVariablesRemoved = new HashSet<>();

    /*
     The direct form of reduceLinks' old-value respelling: 'n = n.next' arrives as 'n ← n.next' (no intermediate to
     reduce), and mergeEdgeBi takes 'n' out of its group before it looks at 'n.next'. Every spelling of n's faces
     on a right-hand side, and every other entry about them, is the OLD value: respell those on a sibling of n's
     group. n's own left-hand faces ('n.§m' as a from) are the NEW value and stay.
     */
    // see IdGraph.valuesOf
    private final Map<Integer, List<Integer>> oldValues = new java.util.HashMap<>();

    private List<Integer> oldValuesOf(int target) {
        int alias = graph.survivingAlias(target);
        return alias == VertexTable.NONE ? oldValues.getOrDefault(target, List.of()) : List.of(alias);
    }

    // the links with 'target', in what they say about its old value, replaced by each of the values it can have been
    private IdLinks respell(IdLinks links, int target, List<Integer> values, boolean toOnly) {
        IdLinks.Builder builder = new IdLinks.Builder(t, links.primary());
        Set<List<Object>> seen = new HashSet<>();
        for (IdLink l : links.links()) {
            for (int value : values) {
                int from = !toOnly && t.isPartOf(target, l.from()) ? t.rehome(l.from(), target, value) : l.from();
                int to = t.isPartOf(target, l.to()) ? t.rehome(l.to(), target, value) : l.to();
                if (from != to && seen.add(List.of(from, l.linkNature(), to))) builder.add(from, l.linkNature(), to, l.mediated());
            }
        }
        return builder.build();
    }

    // the same for all entries: an entry of the old value becomes one of each value; 'own' is about the new value
    private Map<Integer, IdLinks> respellAll(Map<Integer, IdLinks> newLinks, int target, List<Integer> values, int own) {
        Map<Integer, IdLinks> res = new LinkedHashMap<>();
        for (Map.Entry<Integer, IdLinks> e : newLinks.entrySet()) {
            int key = e.getKey();
            if (key == own) {
                res.put(key, respell(e.getValue(), target, values, own == target));
            } else if (!t.isPartOf(target, key)) {
                res.merge(key, respell(e.getValue(), target, values, false), IdLinks::merge);
            } else {
                for (int value : values) {
                    int primary = t.isPartOf(target, e.getValue().primary())
                            ? t.rehome(e.getValue().primary(), target, value) : e.getValue().primary();
                    IdLinks links = respell(e.getValue(), target, List.of(value), false);
                    res.merge(t.rehome(key, target, value), new IdLinks(primary, links.links()), IdLinks::merge);
                }
            }
        }
        return res;
    }

    private Map<Integer, IdLinks> respellSelfReassignment(Map<Integer, IdLinks> newLinks) {
        if (Gate.isSet("NOOLDVALUE")) return newLinks;
        Map<Integer, IdLinks> res = newLinks;
        for (Map.Entry<Integer, IdLinks> entry : newLinks.entrySet()) {
            int target = entry.getKey();
            boolean selfAssigned = false;
            for (IdLink l : entry.getValue().links()) {
                selfAssigned |= l.linkNature() == LinkNatureImpl.IS_ASSIGNED_FROM && l.from() == target
                                && l.to() != target && t.isPartOf(target, l.to());
            }
            if (!selfAssigned) continue;
            int alias = graph.survivingAlias(target);
            if (alias == VertexTable.NONE) {
                List<Integer> values = oldValuesOf(target);
                if (!values.isEmpty()) res = respellAll(res, target, values, target);
                continue;
            }
            IntUnaryOperator oldValue = v -> t.rehome(v, target, alias);
            Map<Integer, IdLinks> next = new LinkedHashMap<>();
            for (Map.Entry<Integer, IdLinks> e : res.entrySet()) {
                if (e.getKey() == target) {
                    IdLinks.Builder builder = new IdLinks.Builder(t, target);
                    for (IdLink l : e.getValue().links()) {
                        int to = t.isPartOf(target, l.to()) ? oldValue.applyAsInt(l.to()) : l.to();
                        builder.add(l.from(), l.linkNature(), to, l.mediated());
                    }
                    next.put(target, builder.build());
                } else {
                    int key = t.isPartOf(target, e.getKey()) ? oldValue.applyAsInt(e.getKey()) : e.getKey();
                    next.put(key, e.getValue().translate(oldValue));
                }
            }
            res = next;
        }
        return res;
    }

    /*
     A return statement whose value arrives through an intermediate (a ternary, an object creation) is reduced, and
     the reduction clears its target: right for a local, which is reassigned, and how the alternatives of one return
     stay apart from an earlier return's alias group (TestAdapterChainGrowth). But a return variable is a merge over
     paths, and the clear took the earlier returns' values with it: 'if (c) return n; return new Node();' had the
     summary '-', 'if (..) return null; return new X();' lost its null, and fernflower's Statements.findFirstData
     ('if (..) return stat; return c ? null : findFirstData(stat.getFirst())') linked nothing
     (CodeLaser/maddi-mod#127). The link computer hands over what the return variable held before this statement;
     after the clear it goes back in, as further values of this statement (several values: plain edges, no group).
     Gate NOCARRYRETURN: nothing is carried, as before.
     */
    private static final boolean NO_CARRY_RETURN = Gate.isSet("NOCARRYRETURN");
    private IdLinks carriedReturn;

    public void carryReturn(IdLinks linksBeforeThisStatement) {
        if (NO_CARRY_RETURN || linksBeforeThisStatement == null
            || linksBeforeThisStatement.primary() == VertexTable.NONE) return;
        int rv = linksBeforeThisStatement.primary();
        IdLinks.Builder builder = new IdLinks.Builder(t, rv);
        for (IdLink l : linksBeforeThisStatement.links()) {
            int toPrimary = t.primary(l.to());
            if (l.from() == rv && l.linkNature() == LinkNatureImpl.IS_ASSIGNED_FROM
                && !(toPrimary != VertexTable.NONE && t.kind(toPrimary) == Kind.INTERMEDIATE) && rv != toPrimary) {
                builder.add(l.from(), l.linkNature(), l.to(), l.mediated());
            }
        }
        IdLinks kept = builder.build();
        carriedReturn = kept.isEmpty() ? null : kept;
    }

    private record Reduce(Map<Integer, IdLinks> newLinks, int clear) {
    }

    private Reduce reduceLinks(Map<Integer, IdLinks> newLinks) {
        int source = VertexTable.NONE; // iis ← $__c0  == target ← source
        int target = VertexTable.NONE;
        IdLinks skip = null;
        for (Map.Entry<Integer, IdLinks> entry : newLinks.entrySet()) {
            IdLinks links = entry.getValue();
            if (links.size() == 1) {
                IdLink link = links.link(0);
                if (link.linkNature() == LinkNatureImpl.IS_ASSIGNED_FROM
                    && t.kind(link.to()) == Kind.INTERMEDIATE
                    && intermediateVariablesRemoved.add(link.to())) {
                    source = link.to();
                    target = link.from();
                    skip = links;
                    break;
                }
            }
        }
        if (source == VertexTable.NONE) return null;
        int src = source, tgt = target;
        IntUnaryOperator vtm = v -> t.rehome(v, src, tgt);
        // the intermediate's links become target's: so does a containment marked genuine on it (#80)
        graph.markPatternBindingAlias(source, target);
        // 'node = node.next': respell the old value on a sibling of target's group (#72, 4a)
        int oldValueAlias = Gate.isSet("NOOLDVALUE") ? VertexTable.NONE : graph.survivingAlias(target);
        IntUnaryOperator oldValue = oldValueAlias == VertexTable.NONE ? null : v -> t.rehome(v, tgt, oldValueAlias);
        if (oldValue == null && !Gate.isSet("NOOLDVALUE")) {
            List<Integer> values = oldValuesOf(target);
            IdLinks assignment = skip;
            if (!values.isEmpty() && newLinks.values().stream().filter(links -> links != assignment).flatMap(IdLinks::stream)
                    .anyMatch(l -> t.isPartOf(tgt, l.from()) || t.isPartOf(tgt, l.to()))) {
                Map<Integer, IdLinks> others = new LinkedHashMap<>(newLinks);
                others.values().remove(skip);
                newLinks = respellAll(others, target, values, source);
            }
        }
        Map<Integer, IdLinks> res = new LinkedHashMap<>();
        for (Map.Entry<Integer, IdLinks> entry : newLinks.entrySet()) {
            if (skip != entry.getValue()) {
                int key = entry.getKey();
                IdLinks old = entry.getValue();
                if (oldValue != null && key != source && t.isPartOf(target, key)) {
                    key = oldValue.applyAsInt(key);
                }
                if (oldValue != null) old = old.translate(oldValue);
                int v = key == source ? target : key;
                res.put(v, old.translate(vtm));
            } else if (t.flag(source, VertexTable.NEW_OBJECT) && t.primary(target) != VertexTable.NONE
                       && t.kind(t.primary(target)) == Kind.RETURN) {
                // the fresh-object fact of 'method ← $__c(new URL(...))', side-band
                graph.markFreshObjectReturn(t.primary(target));
            }
        }
        return new Reduce(res, target);
    }
}
