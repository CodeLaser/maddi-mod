package io.codelaser.maddi.modification.link.impl.linkgraph;

import io.codelaser.maddi.modification.link.impl.core.CoreTable;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import io.codelaser.maddi.modification.link.vf.CanonicalVirtuals;
import io.codelaser.maddi.cst.api.variable.This;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.LinkNatureImpl;
import io.codelaser.maddi.modification.link.impl.localvar.MarkerVariable;
import io.codelaser.maddi.modification.link.impl.localvar.SharedVariable;
import io.codelaser.maddi.modification.link.vf.VirtualFieldComputer;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.variable.Link;
import io.codelaser.maddi.modification.prepwork.variable.LinkNature;
import io.codelaser.maddi.modification.prepwork.variable.Links;
import io.codelaser.maddi.modification.prepwork.variable.ReturnVariable;
import io.codelaser.maddi.modification.prepwork.variable.impl.LinksImpl;
import io.codelaser.maddi.modification.link.impl.graph.IncrementalFixpointEngine;
import io.codelaser.maddi.modification.link.impl.idgraph.IdLink;
import io.codelaser.maddi.modification.link.impl.idgraph.IdLinks;

public record FollowGraph(Graph graph) {

    private static final boolean RETURN_FIELD_FACE = !Gate.isSet("NORETURNFIELDFACE");
    // sorting is needed to consistently take the same direction for tests
    // queryFrom is the graph vertex we read the closure of; emitFrom is the variable the resulting link is keyed
    // on. They differ for a shared-variable rep: its field-precise member was collapsed out of the graph, so we
    // read the rep's closure but emit keyed on the member (which is what is part of the primary).
    private record FromPair(Variable queryFrom, Variable emitFrom) {
    }

    /*
     The extraction runs on ids, in the core (IdFollowGraph): default since 12-22, opt-out NOIDFOLLOW for the original
     below, on variables. FOLLOWCHECK: both, and every difference in the links or their order is printed (the first
     50, or CHECKPRINT=<n>, for ASSEMBLYCHECK too) and counted (at exit). The known differences are in spelling: the
     original names a field by the type of the instance it holds, the core by the type of the vertex.
     */
    private static final boolean ID_FOLLOW = !Gate.isSet("NOIDFOLLOW");
    private static final boolean FOLLOW_CHECK = Gate.isSet("FOLLOWCHECK");
    public static final int CHECK_PRINT = Gate.isSet("CHECKPRINT") ? Integer.parseInt(Gate.get("CHECKPRINT")) : 50;
    private static final java.util.concurrent.atomic.AtomicLong CHECKED = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong DIFFER = new java.util.concurrent.atomic.AtomicLong();

    static {
        if (FOLLOW_CHECK) {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println(
                    "FOLLOWCHECK extractions " + CHECKED.get() + ", differ " + DIFFER.get())));
        }
    }

    public Links.Builder followGraph(VirtualFieldComputer virtualFieldComputer, Variable primary) {
        if (Gate.isSet("SBDUMP") && Gate.get("SBDUMP").equals(primary.simpleName())) {
            System.out.println("SBDUMP closure with witnesses:");
            System.out.println(graph.printClosure());
        }
        if (ID_FOLLOW && !FOLLOW_CHECK) {
            return materialize(primary, graph.followOnIds(primary, graph.overlapWanted(), virtualFieldComputer != null));
        }
        Links.Builder builder = followGraphOnVariables(virtualFieldComputer, primary);
        if (FOLLOW_CHECK) {
            IdLinks onIds = graph.followOnIds(primary, graph.overlapWanted(), virtualFieldComputer != null);
            List<String> java = new ArrayList<>();
            for (Link l : builder.linkSet()) {
                java.add(graph.id(l.from()) + " " + l.linkNature() + " " + graph.id(l.to()));
            }
            List<String> core = onIds.links().stream().map(l -> l.from() + " " + l.linkNature() + " " + l.to()).toList();
            CHECKED.incrementAndGet();
            if (!java.equals(core) && DIFFER.incrementAndGet() <= CHECK_PRINT) {
                StringBuilder sb = new StringBuilder("FOLLOWCHECK " + primary + "\n  java " + builder.linkSet()
                                                     + "\n  core " + materialize(primary, onIds).linkSet());
                List<Link> javaLinks = new ArrayList<>();
                builder.linkSet().forEach(javaLinks::add);
                for (int i = 0; i < Math.max(javaLinks.size(), core.size()); i++) {
                    String j = i < java.size() ? java.get(i) : "-";
                    String c = i < core.size() ? core.get(i) : "-";
                    if (j.equals(c)) continue;
                    sb.append("\n  at ").append(i);
                    if (i < javaLinks.size()) {
                        Link l = javaLinks.get(i);
                        sb.append("\n    java ").append(describe(l.from())).append(" | ").append(describe(l.to()));
                    }
                    if (i < core.size()) {
                        IdLink l = onIds.links().get(i);
                        sb.append("\n    core ").append(describeId(l.from())).append(" | ").append(describeId(l.to()));
                    }
                }
                System.out.println(sb);
            }
            if (ID_FOLLOW) return materialize(primary, onIds);
        }
        return builder;
    }

    private String describe(Variable v) {
        // the 'this' the instance was reached through: one name, several types (VertexTable.reachedThrough)
        String through = "";
        for (Variable s = v; s instanceof FieldReference fr; s = fr.scopeVariable()) {
            if (fr.scopeVariable() instanceof This t) through = " through " + t.typeInfo().fullyQualifiedName() + ".this";
        }
        return v + " : " + v.parameterizedType() + through + " -> " + describeId(graph.id(v));
    }

    private String describeId(int id) {
        var t = graph.vertexIds().table();
        int f = t.kind(id) == CoreTable.Kind.FIELD ? t.fieldOf(id) : -1;
        return "#" + id + " " + t.printed(id) + " type " + t.typeName(t.type(id))
               + (f < 0 ? "" : " field " + f + " " + t.fieldKey(f));
    }

    private Links.Builder materialize(Variable primary, IdLinks links) {
        Links.Builder builder = new LinksImpl.Builder(primary);
        for (IdLink l : links.links()) {
            builder.add(graph.variable(l.from()), l.linkNature(), graph.variable(l.to()));
        }
        return builder;
    }

    private Links.Builder followGraphOnVariables(VirtualFieldComputer virtualFieldComputer, Variable primary) {
        Links.Builder builder = new LinksImpl.Builder(primary);
        // A vertex contributes when it, or one of its shared-variable-rep expansions (a rep as the whole vertex
        // or nested in a field scope, e.g. '$__sv_list1.§$s' -> 'a.list1.§$s'), is part of the primary. We read
        // the closure of the graph vertex (queryFrom) but key the emitted link on the member form (emitFrom).
        List<FromPair> fromList = new ArrayList<>();
        if (primary instanceof This) {
            if (graph.containsVariable(primary)) fromList.add(new FromPair(primary, primary));
        } else {
            // When 'primary' is itself a shared-variable rep (the extraction of a collapsed variable, e.g. a return
            // aliased by 'return a'), its group members are alternative "faces" of the same value. A vertex whose
            // rep-expansion is part of a face f (e.g. 'a.list1.§$s' part of the sibling 'a') belongs to the primary
            // too; we emit it keyed on the face->primary rehomed form ('$__sv_return.list1.§$s'), which the caller's
            // builder2 then rehomes to the real variable ('method1.list1.§$s').
            List<Variable> faces = primary instanceof SharedVariable sv
                    ? List.copyOf(graph.groupMembers(sv)) : List.of(primary);
            // index lookup replaces the full graph.variables() scan (this method runs per variable, per
            // statement); same subset, same engine-insertion order
            for (Variable v : graph.verticesPartOf(primary)) {
                fromList.add(new FromPair(v, v));
            }
            // rep-expansion branch: only vertices with a SharedVariable rep in their scope chain expand
            // non-trivially; those part of the primary were already handled (and skipped) above
            for (Variable v : graph.verticesWithRepInScope()) {
                if (Util.isPartOf(primary, v)) {
                    continue;
                }
                // a shared-variable rep somewhere in v's scope chain, standing for a member part of a face (a
                // whole-vertex rep '$__sv_list1', or one nested in a field scope '$__sv_list1.§$s' -> 'a.list1.§$s').
                // The !e.equals(v) guard keeps ordinary vertices on the fast path (expandRepToMembers rebuilds
                // equal-but-distinct FieldReferences, which must not replace the original).
                graph.expandRepToMembers(v).filter(e -> !e.equals(v)).forEach(e -> {
                    // a member spelled on the primary rep itself ('$__sv_return add.value', a face group formed
                    // after a join edge 'h ← $__sv_h' carried h's faces onto the rep)
                    if (primary instanceof SharedVariable && Util.isPartOf(primary, e)) {
                        fromList.add(new FromPair(v, e));
                        return;
                    }
                    for (Variable face : faces) {
                        if (Util.isPartOf(face, e)) {
                            Variable emit = face.equals(primary) ? e : graph.rehome(e, face, primary);
                            fromList.add(new FromPair(v, emit));
                            return;
                        }
                    }
                    // Derived from-pair (gate NODFP): 'e' (rv6.bodyThrowingFunction, a face of the collapsed
                    // builder chain) is not part of the primary, but a RECIPIENT group-sibling of it
                    // (td.throwingFunction ← rv6.bodyThrowingFunction) is. The vertex 'v'
                    // ($__sv_$__rv6.bodyThrowingFunction) then carries knowledge the collapse stranded on the
                    // chain rep's field face (the ←Λ$_fi method-reference edge): read v's closure, emit keyed
                    // on the recipient face. Only the source→recipient direction transfers (assignmentSources).
                    if (!Gate.isSet("NODFP")) {
                        for (Variable sibling : graph.assignmentRecipients(e)) {
                            for (Variable face : faces) {
                                if (Util.isPartOf(face, sibling)) {
                                    Variable emit = face.equals(primary) ? sibling
                                            : graph.rehome(sibling, face, primary);
                                    fromList.add(new FromPair(v, emit));
                                    return;
                                }
                            }
                        }
                    }
                });
            }
        }
        // canonical total pre-sort: the parts-first comparator below is a PARTIAL order (and intransitive
        // across its branches), so TimSort's result depends on the input order — which comes from unordered
        // graph.variables() and flickered run-to-run (the m∩copy determinism flake: emission order feeds the
        // block-set redundancy suppression). A stable sort on top of a canonical order is deterministic.
        fromList.sort(Comparator
                .comparing((FromPair p) -> p.emitFrom().fullyQualifiedName())
                .thenComparing(FromPair::emitFrom, CanonicalVirtuals.TIE_BREAK)
                .thenComparing(p -> p.queryFrom().fullyQualifiedName())
                .thenComparing(FromPair::queryFrom, CanonicalVirtuals.TIE_BREAK));
        // parts-first refinement: the comparator is a PARTIAL, intransitive order, and TimSort THROWS
        // ('Comparison method violates its general contract') on inputs where it detects the inconsistency
        // (first seen on the real parseq code, via the VL2O probe). A stable insertion sort tolerates the
        // partial order, is deterministic on top of the canonical pre-sort, and preserves the exact ordering
        // TimSort produced on the inputs it accepted. fromList is per-primary and small.
        insertionSortPartsFirst(fromList);

        List<LinksImpl.LinkImpl> reverseReturnFacts = new ArrayList<>();
        // Engine feature #9: composite facts TARGETING a return variable are never created
        // (acceptForComposite), so 'return run ↖ 1:r.function' exists keyed on the return vertex only.
        // For a non-return primary, read the return vertices' closures and emit the reverse
        // ('1:r.function ↗ run') keyed on the primary's face. Gate NORVREV.
        if (!(primary instanceof ReturnVariable) && !Gate.isSet("NORVREV")) {
            // index lookup replaces the full graph.variables() scan + primary filter
            for (Variable v : graph.verticesWithReturnPrimary()) {
                List<Variable> faces = primary instanceof SharedVariable sv
                        ? List.copyOf(graph.groupMembers(sv)) : List.of(primary);
                graph.closureStream(v).forEach(entry -> {
                    Variable to = entry.getKey();
                    Variable emit = null;
                    if (Util.isPartOf(primary, to)) {
                        emit = to;
                    } else {
                        for (Variable e : graph.expandRepToMembers(to).filter(e -> !e.equals(to)).toList()) {
                            for (Variable face : faces) {
                                if (Util.isPartOf(face, e)) {
                                    emit = face.equals(primary) ? e : graph.rehome(e, face, primary);
                                    break;
                                }
                            }
                            if (emit != null) break;
                        }
                    }
                    LinkNature reversed = entry.getValue().reverse();
                    if (emit != null && reversed.valid() && Util.acceptModificationLink(emit, v)) {
                        reverseReturnFacts.add(new LinksImpl.LinkImpl(emit, reversed, v));
                    }
                });
            }
        }

        // stream.§$s⊆0:in.§$s
        Set<Edge> block = new HashSet<>();
        int emitted = 0;
        for (FromPair fromPair : fromList) {
            Variable from = fromPair.emitFrom();
            Stream<Map.Entry<Variable, LinkNature>> all = graph.closureStream(fromPair.queryFrom());
            java.util.function.Predicate<Variable> overlapWanted = graph.overlapWanted();
            if (overlapWanted != null && !Util.virtual(from)) {
                boolean fromWanted = overlapWanted.test(from);
                if (!fromWanted) {
                    all = all.filter(e -> e.getValue() != LinkNatureImpl.OBJECT_GRAPH_OVERLAPS
                                          || Util.virtual(e.getKey()) || overlapWanted.test(e.getKey()));
                }
            }

            List<Map.Entry<Variable, LinkNature>> entries = all
                    .sorted((e1, e2) -> {
                        int c = e2.getValue().rank() - e1.getValue().rank();
                        if (c != 0) return c;
                        boolean p1 = Util.isPrimary(e1.getKey());
                        boolean p2 = Util.isPrimary(e2.getKey());
                        if (p1 && !p2) return 1;
                        if (p2 && !p1) return -1;
                        // subs first, best score first
                        c = e1.getKey().fullyQualifiedName().compareTo(e2.getKey().fullyQualifiedName());
                        return c != 0 ? c : CanonicalVirtuals.TIE_BREAK.compare(e1.getKey(), e2.getKey());
                    })
                    .toList();

            Variable primaryFrom = Util.primary(from);
            if (primaryFrom != null) {
                Variable firstRealFrom = Util.firstRealVariable(from);

                //LOGGER.debug("Entries of {}: {}", from, entries);

                for (Map.Entry<Variable, LinkNature> entry : entries) {
                    LinkNature linkNature = entry.getValue();
                    Variable to = entry.getKey();
                    Variable primaryTo = Util.primary(to);
                    if (primaryTo == null) continue; // defensive: 'f()[i]' is its own primary since #197
                    Variable firstRealTo = Util.firstRealVariable(to);
                    // LINKTRACE (#158): every candidate of the extraction, and why it is kept or dropped
                    if (IncrementalFixpointEngine.TRACE) {
                        boolean internal = primaryTo.equals(primaryFrom)
                                           && !(!firstRealFrom.equals(primaryFrom) && !firstRealTo.equals(primaryTo)
                                                && !firstRealFrom.equals(firstRealTo));
                        String verdict = !linkNature.valid() ? "invalid" : internal ? "internal"
                                : !Util.acceptModificationLink(from, to) ? "not accepted"
                                : block.contains(new Edge(from, linkNature, to)) ? "blocked" : "emitted";
                        IncrementalFixpointEngine.lt("follow primary=" + primary + " " + from + " " + linkNature + " "
                                + to + " query=" + fromPair.queryFrom() + " : " + verdict);
                    }
                    // remove internal references (field inside primary to primary or other field in primary)
                    // see TestStaticValues1,5 for an example where s.k ← s.r.i, which requires the 2nd clause
                    if (linkNature.valid()
                        && (!primaryTo.equals(primaryFrom) ||
                            !firstRealFrom.equals(primaryFrom) &&
                            !firstRealTo.equals(primaryTo) &&
                            !firstRealFrom.equals(firstRealTo))
                        && Util.acceptModificationLink(from, to)
                        && block.add(new Edge(from, linkNature, to))) {
                        builder.add(from, linkNature, to);
                        ++emitted;
                        if (IncrementalFixpointEngine.WORK_OPS) {
                            // WORKOPS: what the extraction writes, per label and kind of ends (r real, v hidden content)
                            graph.countExtracted(linkNature + " " + (Util.virtual(from) ? 'v' : 'r')
                                                          + (Util.virtual(to) ? 'v' : 'r'));
                        }
                        // A whole return value gets no §m companion; a real field of it does, as the write-out
                        // gives the reconstructed edge of a group ('rv.f ← 0:p' carries 'rv.f.§m ≡ 0:p.§m'). When
                        // the result is one of several created objects there is no group, the edge comes from here,
                        // and without the companion the summary lost the modification link to the argument (Guava's
                        // Sets.filter: its views came out independent of the set they wrap). Gate NORETURNFIELDFACE.
                        if (linkNature.isIdenticalToOrAssignedFromTo()
                            && (RETURN_FIELD_FACE ? !(to instanceof ReturnVariable) && !(from instanceof ReturnVariable)
                                : !(primaryTo instanceof ReturnVariable) && !(primaryFrom instanceof ReturnVariable))
                            && !Util.virtual(from)
                            && !Util.virtual(to)
                            // no §m equivalence with an opaque someValue marker ('method.§m ≡ $_v.§m' is noise)
                            && !(primaryTo instanceof MarkerVariable mv && mv.isSomeValue())
                            && virtualFieldComputer != null) {
                            VirtualFieldComputer.M2 m2 = virtualFieldComputer.addModificationFieldEquivalence(from, to);
                            LinkNature id = LinkNatureImpl.makeIdenticalTo(null);
                            if (m2 != null && !builder.contains(m2.m1(), id, m2.m2())) {
                                builder.add(m2.m1(), id, m2.m2());
                            }
                        }
                        // don't add if the reverse is already present in this builder
                        block.add(new Edge(to, linkNature.reverse(), from));
                        // when adding p.sub < q.sub, don't add p < q.sub, p.sub < q
                        Set<Variable> scopeFrom = Util.scopeVariables(from);
                        for (LinkNature lnUp : linkNature.redundantFromUp()) {
                            for (Variable sv : scopeFrom) {
                                block.add(new Edge(sv, lnUp, to));
                            }
                        }
                        Set<Variable> scopeTo = Util.scopeVariables(to);
                        for (LinkNature lnUp : linkNature.redundantToUp()) {
                            for (Variable sv : scopeTo) {
                                block.add(new Edge(from, lnUp, sv));
                            }
                        }
                        for (LinkNature lnBoth : linkNature.redundantUp()) {
                            for (Variable fromUp : scopeFrom) {
                                for (Variable toUp : scopeTo) {
                                    block.add(new Edge(fromUp, lnBoth, toUp));
                                }
                            }
                        }
                    }
                }
            }
        }
        graph.chargeExtraction(emitted);
        // append the reversed return-targeted facts in canonical order (they were collected iterating
        // unordered graph.variables()); the main loop registered both directions of every emitted link
        // in 'block', so a plain add-check dedups against it
        reverseReturnFacts.sort(Comparator
                .comparing((LinksImpl.LinkImpl l) -> l.from().fullyQualifiedName())
                .thenComparing(LinksImpl.LinkImpl::from, CanonicalVirtuals.TIE_BREAK)
                .thenComparing(l -> l.linkNature().rank())
                .thenComparing(l -> l.to().fullyQualifiedName())
                .thenComparing(LinksImpl.LinkImpl::to, CanonicalVirtuals.TIE_BREAK));
        for (LinksImpl.LinkImpl link : reverseReturnFacts) {
            if (block.add(new Edge(link.from(), link.linkNature(), link.to()))) {
                builder.add(link.from(), link.linkNature(), link.to());
                block.add(new Edge(link.to(), link.linkNature().reverse(), link.from()));
            }
        }
        return builder;
    }

    private static void insertionSortPartsFirst(List<FromPair> fromList) {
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

    private static int partsFirst(FromPair p1, FromPair p2) {
        Variable v1 = p1.emitFrom();
        Variable v2 = p2.emitFrom();
        if (v1.equals(v2)) return 0;
        if (Util.isPartOf(v1, v2)) return 1;
        if (Util.isPartOf(v2, v1)) return -1;
        return Util.isPartOfComparator(v1, v2);
    }
}
