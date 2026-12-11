package io.codelaser.maddi.modification.link.impl.linkgraph;

import java.util.*;
import java.util.stream.Collectors;

import org.jetbrains.annotations.NotNull;

import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.expression.IntConstant;
import io.codelaser.maddi.cst.api.expression.NullConstant;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.translate.TranslationMap;
import io.codelaser.maddi.cst.api.variable.DependentVariable;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.inspection.api.integration.JavaInspector;
import io.codelaser.maddi.modification.common.AnalysisHelper;
import io.codelaser.maddi.modification.link.impl.LinkNatureImpl;
import io.codelaser.maddi.modification.link.impl.localvar.FunctionalInterfaceVariable;
import io.codelaser.maddi.modification.link.impl.localvar.MarkerVariable;
import io.codelaser.maddi.modification.link.impl.translate.VariableTranslationMap;
import io.codelaser.maddi.modification.link.vf.VirtualFieldComputer;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.variable.LinkNature;

public record MakeGraph(JavaInspector javaInspector, Runtime runtime, Graph graph) {

    private Variable makeComparableSub(Variable base, Variable sub, Variable target) {
        TranslationMap tm = new VariableTranslationMap(runtime).put(base, target);
        Variable translated = tm.translateVariableRecursively(sub);

        // we definitely want to avoid duplicate fields in cyclic class references
        // mapping the field to the owner also avoids sibling-fields, as would occur when we analyze the
        // Eval code in maddi, which refers to Runtime, and RuntimeImpl refers to EvalImpl which then goes to all
        // EvalXX children (we would have runtime.evalOr.runtime.evalAnd.runtime.evalInline and all sorts of
        // permutations.
        return Util.realTypeStream(translated).count() == Util.realTypeStream(translated).distinct().count()
                ? translated : null;
    }

    private @NotNull Map<Variable, Set<Variable>> computeSubs(Set<Variable> modifiedInThisEvaluation) {
        Map<Variable, Set<Variable>> subs = new LinkedHashMap<>();
        for (Map.Entry<Variable, Map<Variable, LinkNature>> entry : graph.edgesWithEquivalence()) {
            Variable from = entry.getKey();
            Set<Variable> scopeVariablesFrom = Util.scopeVariables(from);
            for (Variable scopeVariableFrom : scopeVariablesFrom) {
                subs.computeIfAbsent(scopeVariableFrom, _ -> new LinkedHashSet<>()).add(from);
            }
            for (Map.Entry<Variable, LinkNature> entry2 : entry.getValue().entrySet()) {
                Variable vTo = entry2.getKey();
                Set<Variable> scopeVariablesTo = Util.scopeVariables(vTo);
                for (Variable scopeVariableTo : scopeVariablesTo) {
                    subs.computeIfAbsent(scopeVariableTo, _ -> new LinkedHashSet<>()).add(vTo);
                }
            }
            if (modifiedInThisEvaluation.contains(from)
                && Util.firstRealVariable(from).equals(from)
                && Util.hasVirtualFields(from)) {
                // FIXME we should add the current type!
                Value.Immutable immutable = new AnalysisHelper().typeImmutable(from.parameterizedType());
                if (immutable.isMutable()) {
                    // add the mutation field
                    FieldInfo vf = new VirtualFieldComputer(javaInspector)
                            .newMField(VariableTranslationMap.owner(runtime, from.parameterizedType()));
                    FieldReference mutationFr = runtime().newFieldReference(vf, runtime.newVariableExpression(from),
                            vf.type());
                    subs.computeIfAbsent(from, _ -> new LinkedHashSet<>()).add(mutationFr);
                }
            }
        }
        return subs;
    }

    // see TestVarious,9; TestVarious2,5
    // must ensure that there are sufficient array capabilities on the target side when the sub is indexing
    private static boolean ensureArraysWhenSubIsIndex(Variable from, Variable sub, Variable target) {
        if (sub.equals(target)) return false;
        if (from instanceof FunctionalInterfaceVariable || target instanceof FunctionalInterfaceVariable) return false;
        if (sub instanceof DependentVariable dv && Util.scopeVariables(dv).contains(from)
            && (!(dv.indexExpression() instanceof IntConstant ic) || ic.constant() >= 0)) {
            return target.parameterizedType().arrays() == from.parameterizedType().arrays();
        }
        // cycle protection, Test1, Test2
        Set<FieldInfo> subFields = Util.fieldsOf(sub).collect(Collectors.toUnmodifiableSet());
        Set<FieldInfo> targetFields = Util.fieldsOf(target).collect(Collectors.toUnmodifiableSet());
        return Collections.disjoint(subFields, targetFields);
    }

    private static boolean isNotNullConstant(Variable v) {
        // a someValue marker ($_v) is an opaque fresh value: mirroring §-content/sub faces onto it
        // ('add.§$ ← $_v.§$', 'add[0] ∈ $_v') is noise — like the null constant, it takes no subs
        if (v instanceof MarkerVariable m && m.isSomeValue()) return false;
        return !(v instanceof MarkerVariable mv)
               || !mv.isConstant()
               || !(mv.assignmentExpression() instanceof NullConstant);
    }

    /*
     Gate ALIASFIELDSONDEMAND (off by default; notes/alias-faces-design.md section 4): an alias has no fields of its
     own until the code names one. For 'a ← b' with 'a' a local variable, a real field 'b.f' is not copied onto 'a'
     unless 'a.f' is a vertex already. Virtual fields are copied as before.
     */
    private static final boolean ALIAS_FIELDS_ON_DEMAND = Gate.isSet("ALIASFIELDSONDEMAND");

    private boolean fieldOnDemand(boolean targetIsRecipient, Variable recipient, Variable sourceField, Variable newField) {
        if (!ALIAS_FIELDS_ON_DEMAND || !targetIsRecipient) return false;
        if (Util.virtual(sourceField)) return false;
        if (!(Util.primary(recipient) instanceof io.codelaser.maddi.cst.api.variable.LocalVariable)) return false;
        return !graph.engine().vertices().contains(graph.translateForward(newField));
    }

    boolean expandGraph(String statementIndex, Set<Variable> modifiedInThisEvaluation) {
        Map<Variable, Set<Variable>> subs = computeSubs(modifiedInThisEvaluation);
        List<Edge> newLinks = new ArrayList<>();
        List<Edge> directMirrors = new ArrayList<>();
        // TODO should we use graph.edges() here, or graph.edgesWithEquivalence() ? if so, we'll need to cache the result
        for (Map.Entry<Variable, Map<Variable, LinkNature>> entry : graph.edges()) {
            Variable vFrom = entry.getKey();
            for (Map.Entry<Variable, LinkNature> entry2 : entry.getValue().entrySet()) {
                Variable vTo = entry2.getKey();
                LinkNature linkNature = entry2.getValue();
                if (linkNature.isIdenticalToOrAssignedFromTo()) {
                    // the field-level mirrors of a statement's own edge are the statement's too ('r ← out' gives
                    // 'r.§$s ⊆ out.§$s', what the nullability pass reads as the content copied), see Link.derived()
                    boolean direct = graph.isDirect(vFrom, linkNature, vTo);
                    Set<Variable> subsOfFrom = subs.get(vFrom);
                    if (subsOfFrom != null && vTo.equals(Util.firstRealVariable(vTo)) && isNotNullConstant(vTo)) {
                        for (Variable s : subsOfFrom) {
                            if (ensureArraysWhenSubIsIndex(vFrom, s, vTo)) {
                                Variable sub = makeComparableSub(vFrom, s, vTo);
                                if (sub != null && fieldOnDemand(linkNature == LinkNatureImpl.IS_ASSIGNED_TO, vTo, s, sub)) {
                                    sub = null;
                                }
                                if (sub != null) {
                                    assert !sub.equals(s);
                                    LinkNature ln;
                                    if (s instanceof FieldReference fr && Util.isVirtualModificationField(fr.fieldInfo())) {
                                        ln = LinkNatureImpl.makeIdenticalTo(null);
                                    } else {
                                        ln = linkNature;
                                    }
                                    newLinks.add(new Edge(s, ln, sub));
                                    traceMirror(s, ln, sub, vFrom, linkNature, vTo);
                                    if (direct) directMirrors.add(new Edge(s, ln, sub));
                                }
                            }
                        }
                    }
                    if (Graph.RV_PLAIN && linkNature == LinkNatureImpl.IS_ASSIGNED_FROM
                        && Util.primary(vFrom) instanceof io.codelaser.maddi.modification.prepwork.variable.ReturnVariable) {
                        // the return variable is in no group: the fields of the value that are in a group of their
                        // own ('s.keys', 's' in the group returned) are the return variable's by a link
                        for (Variable[] mg : graph.groupedFieldsOf(vTo)) {
                            if (ensureArraysWhenSubIsIndex(mg[0], mg[1], vFrom)) {
                                Variable sub = makeComparableSub(mg[0], mg[1], vFrom);
                                if (sub != null && !sub.equals(mg[1])) {
                                    LinkNature ln = mg[1] instanceof FieldReference fr
                                                    && Util.isVirtualModificationField(fr.fieldInfo())
                                            ? LinkNatureImpl.makeIdenticalTo(null) : linkNature;
                                    newLinks.add(new Edge(sub, ln, mg[1]));
                                    traceMirror(sub, ln, mg[1], vFrom, linkNature, vTo);
                                    if (direct) directMirrors.add(new Edge(sub, ln, mg[1]));
                                }
                            }
                        }
                    }
                    Set<Variable> subsOfTo = subs.get(vTo);
                    if (subsOfTo != null && vFrom.equals(Util.firstRealVariable(vFrom)) && isNotNullConstant(vFrom)) {
                        for (Variable s : subsOfTo) {
                            if (ensureArraysWhenSubIsIndex(vTo, s, vFrom)) {
                                Variable sub = makeComparableSub(vTo, s, vFrom);
                                if (sub != null && fieldOnDemand(linkNature == LinkNatureImpl.IS_ASSIGNED_FROM, vFrom, s, sub)) {
                                    sub = null;
                                }
                                if (sub != null) {
                                    assert !sub.equals(s);
                                    LinkNature ln;
                                    if (s instanceof FieldReference fr && Util.isVirtualModificationField(fr.fieldInfo())) {
                                        ln = LinkNatureImpl.makeIdenticalTo(null);
                                    } else {
                                        ln = linkNature;
                                    }
                                    newLinks.add(new Edge(sub, ln, s));
                                    traceMirror(sub, ln, s, vFrom, linkNature, vTo);
                                    if (direct) directMirrors.add(new Edge(sub, ln, s));
                                }
                            }
                        }
                    }
                }
            }
            if (Util.isSlice(vFrom)) {
                // see TestConsumers,2; necessary to make the connection between filtered and streamed
                newLinks.add(new Edge(vFrom, LinkNatureImpl.IS_IN_OBJECT_GRAPH,
                        ((DependentVariable) vFrom).arrayVariable()));
            }
        }
        boolean change = false;
        for (Edge edge : directMirrors) graph.markDirect(edge.from(), edge.linkNature(), edge.to());
        if (Graph.STATEMENT_ORDER) {
            List<Edge> sorted = new ArrayList<>(newLinks);
            Graph.statementOrder(sorted, Edge::from, Edge::to, Edge::linkNature);
            newLinks = sorted;
        }
        if (Graph.EDGE_ORDER_MIRRORS) {
            newLinks = new ArrayList<>(newLinks);
            Collections.reverse(newLinks);
        }
        if (Graph.GROUPS_FIRST) {
            // as for a statement's own links (LinkGraph.compute): the mirrors that make or join a group first
            List<Edge> grouping = new ArrayList<>();
            List<Edge> others = new ArrayList<>();
            for (Edge edge : newLinks) (graph.formsGroup(edge.from(), edge.linkNature(), edge.to()) ? grouping : others).add(edge);
            if (Graph.GROUPS_SORTED) {
                grouping.sort(java.util.Comparator.comparing((Edge e) -> e.from().fullyQualifiedName())
                        .thenComparing(e -> e.to().fullyQualifiedName()).thenComparing(e -> e.linkNature().toString()));
            }
            if (Graph.GROUPS_DEPTH) Graph.shallowFirst(grouping, Edge::from, Edge::to);
            if (Graph.GROUPS_BATCH) graph.beforeGroupForming(grouping.stream().map(Edge::from).toList(), statementIndex);
            grouping.addAll(others);
            newLinks = grouping;
        }
        for (Edge edge : newLinks) {
            change |= graph.mergeEdgeBi(edge.from(), edge.linkNature(), edge.to(), statementIndex);
        }
        if (Graph.GROUPS_BATCH) graph.afterGroupForming();
        List<Edge> extra = new ExpandSlice(graph).completeSliceInformation();
        for (Edge edge : extra) {
            change |= graph.simpleAddToGraph(edge.from(), edge.linkNature(), edge.to(), statementIndex);
        }
        return change;
    }

    // TRACEVAR: a mirror the expansion makes, and the edge it mirrors
    private static void traceMirror(Variable f, LinkNature ln, Variable t, Variable vFrom, LinkNature l0, Variable vTo) {
        String tv = io.codelaser.maddi.modification.link.impl.Gate.get("TRACEVAR");
        if (tv != null && (f.toString().contains(tv) || t.toString().contains(tv))) {
            var m = io.codelaser.maddi.modification.link.impl.LinkComputerImpl.currentMethod();
            System.out.println("TRACE mirror " + f + " " + ln + " " + t + " <- " + vFrom + " " + l0 + " " + vTo
                               + "   in " + (m == null ? "?" : m.fullyQualifiedName()));
        }
    }
}
