package io.codelaser.maddi.modification.link.impl;

import static io.codelaser.maddi.modification.link.impl.LinkNatureImpl.*;
import static io.codelaser.maddi.modification.prepwork.variable.impl.VariableInfoImpl.STRUCTURALLY_UNMODIFIED_VARIABLE;
import static io.codelaser.maddi.modification.prepwork.variable.impl.VariableInfoImpl.UNMODIFIED_VARIABLE;

import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.jetbrains.annotations.NotNull;

import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.expression.VariableExpression;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.InfoOrder;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.statement.Statement;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.DependentVariable;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.This;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.inspection.api.integration.JavaInspector;
import io.codelaser.maddi.modification.common.AnalysisHelper;
import io.codelaser.maddi.modification.common.util.TolerantWrite;
import io.codelaser.maddi.modification.link.impl.idgraph.IdAssembly;
import io.codelaser.maddi.modification.link.impl.linkgraph.FollowGraph;
import io.codelaser.maddi.modification.link.impl.linkgraph.Graph;
import io.codelaser.maddi.modification.link.impl.linkgraph.RedundantLinks;
import io.codelaser.maddi.modification.link.impl.localvar.IntermediateVariable;
import io.codelaser.maddi.modification.link.impl.localvar.MarkerVariable;
import io.codelaser.maddi.modification.link.impl.localvar.SharedVariable;
import io.codelaser.maddi.modification.link.impl.translate.VariableTranslationMap;
import io.codelaser.maddi.modification.link.impl.graph.DegradedAnalysisException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.codelaser.maddi.modification.link.vf.VirtualFieldComputer;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.VariableCauses;
import io.codelaser.maddi.modification.prepwork.variable.*;
import io.codelaser.maddi.modification.prepwork.variable.impl.LinksImpl;

class WriteLinksAndModification {
    private static final Logger LOGGER = LoggerFactory.getLogger(WriteLinksAndModification.class);
    private final Runtime runtime;
    private final MethodInfo methodInfo; // for the log
    private final VirtualFieldComputer virtualFieldComputer;
    private final FollowGraph followGraph;
    private final StatementLookup statements;

    WriteLinksAndModification(JavaInspector javaInspector,
                              VirtualFieldComputer virtualFieldComputer,
                              FollowGraph followGraph,
                              MethodInfo methodInfo,
                              java.util.function.Consumer<String> reuseMismatchSink) {
        this.methodInfo = methodInfo;
        this.statements = new StatementLookup(methodInfo);
        this.reuseMismatchSink = reuseMismatchSink;
        this.checkReuse = REUSE_CHECK || reuseMismatchSink != null;
        this.runtime = javaInspector.runtime();
        this.virtualFieldComputer = virtualFieldComputer;
        this.followGraph = followGraph;
    }

    /** {@code modifiedOutsideDeepOnly}: the subset of {@code modifiedOutsideVariableData} that is deep-only (#25) */
    /**
     * {@code causes}: per variable this evaluation modifies, directly or through a link, the methods its modification
     * comes from (#224, Util.VARIABLE_CAUSES); empty under NOVARIABLECAUSES
     */
    record WriteResult(Map<Variable, Links> newLinks, Set<Variable> modifiedOutsideVariableData,
                       Set<Variable> modifiedOutsideDeepOnly, int newLinksSize,
                       Map<Variable, Set<MethodInfo>> causes) {
    }

    /*
    Extraction reuse (remedy A, review 2026-08-05). lastExtracted holds, per variable,
    the Links built by this variable's most recent extraction — the fresh-extraction baseline, NOT the
    per-statement VariableData (whose merge stage holds a sub-block UNION, not a fresh extraction). A
    variable outside this statement's dirty web (Graph.drainDirtyVariables) reuses its cached Links and
    skips the whole assembly: followGraph's closure walk, the shared-variable reconstruction, the VMI
    folds, dedup and redundancy suppression — all functions of graph state that did not change. The
    modification verdict and the ⊇→~ flip collection are statement-local and always run (verdictAndFlips).
    Soundness of skipping RedundantLinks: its guard edges come from links, links stay within one dirty
    web, and the drain closes over webs — so a web is either entirely reused (guard interactions replayed
    implicitly by both sides being unchanged) or entirely recomputed.
    Returns are excluded (handleReturnVariable's marker prepend is not idempotent, and return dirt is
    global anyway); parameters are excluded at the LAST statement (their cached links carry redundancy
    suppression, but the summary reads them complete there).
     */
    // CodeLaser/maddi-mod#292: opt-out, parameters complete in the last statement itself only
    private static final boolean NO_INNER_LAST = Gate.isSet("NOINNERLAST");
    private boolean parametersComplete;
    private final Map<Variable, Links> lastExtracted = new HashMap<>();
    /*
     CodeLaser/maddi-mod#262: the links as ASSEMBLED (followGraph to dedupReversePairs, all read off the graph), not
     as written. A reused variable starts from these and runs the statement-local rest like any other: the
     redundancy suppression prunes against the variables before it in THIS statement, which a reused final copy
     carried from another statement (with other variables, in another order), and it registers its links for the
     variables after it. Gate NOREUSETAIL: reuse the written links and skip the rest, as before.
     */
    private static final boolean NO_REUSE_TAIL = Gate.isSet("NOREUSETAIL");
    private final Map<Variable, Links> lastAssembled = new HashMap<>();

    private static boolean sameLinks(Links.Builder builder, Links links) {
        if (builder.size() != links.size()) return false;
        int i = 0;
        for (Link l : builder.linkSet()) {
            if (!l.equals(links.link(i++))) return false;
        }
        return true;
    }

    // REUSESTATS=1: per variable extraction, reused or why not; printed at shutdown
    static final boolean REUSE_STATS = Gate.isSet("REUSESTATS");
    static final String[] REUSE_STAT_NAMES = {"statements", "noReuseContext", "reused", "detachedReps", "return",
            "lastParam", "dirty", "noPrevious", "globalDirtVariables"};
    static final java.util.concurrent.atomic.AtomicLong[] REUSE_STAT = new java.util.concurrent.atomic.AtomicLong[9];

    static {
        for (int i = 0; i < REUSE_STAT.length; i++) REUSE_STAT[i] = new java.util.concurrent.atomic.AtomicLong();
        if (REUSE_STATS) {
            java.lang.Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                StringBuilder sb = new StringBuilder("REUSESTATS");
                for (int i = 0; i < REUSE_STAT.length; i++) {
                    sb.append(' ').append(REUSE_STAT_NAMES[i]).append('=').append(REUSE_STAT[i].get());
                }
                var d = io.codelaser.maddi.modification.link.impl.idgraph.IdGraph.DRAIN_STATS;
                sb.append(" drainEverything=").append(d[0].get()).append(" drainBudget=").append(d[1].get())
                        .append(" drainReturn=").append(d[2].get());
                System.out.println(sb);
            }));
        }
    }

    private static void reuseStat(int i) {
        if (REUSE_STATS) REUSE_STAT[i].incrementAndGet();
    }

    static class ReuseContext {
        final Set<Variable> dirty;
        // variables whose reused links survived this statement untouched: candidates for sharing the
        // previous Links INSTANCE (memory), invalidated by the flip's updateNewLinks
        final Map<Variable, Links> untouched = new HashMap<>();

        ReuseContext(Set<Variable> dirty) {
            this.dirty = dirty;
        }
    }

    private static final boolean OVERLAP_ON_DEMAND = Gate.isSet("OVERLAPONDEMAND");

    // see Graph.setOverlapWanted: the variable, or one that holds the same object, is modified in this statement
    private boolean overlapWanted(Variable v, Set<Variable> modified) {
        if (modified.isEmpty()) return false;
        Variable p = Util.primary(v);
        if (p == null || modified.contains(v) || modified.contains(p)) return true;
        return followGraph.graph().expandRepToMembers(p)
                .anyMatch(m -> modified.contains(m) || modified.contains(Util.primary(m)));
    }

    private ReuseContext prepareReuse() {
        Set<Variable> dirty = followGraph.graph().drainDirtyVariables();
        if (dirty == null) {
            // global dirt (return rows changed): every cached extraction is suspect
            lastExtracted.clear();
            lastAssembled.clear();
            return null;
        }
        lastExtracted.keySet().removeAll(dirty);
        lastAssembled.keySet().removeAll(dirty);
        return new ReuseContext(dirty);
    }

    /**
     * @param previouslyStructurallyModified the subset of {@code previouslyModified} modified structurally (#25)
     * @param deepOnlyDuringEvaluation       the subset of {@code modifiedDuringEvaluation}'s keys modified only in
     *                                       their hidden content (#25)
     */
    @NotNull WriteResult go(Statement statement,
                            boolean lastStatement,
                            boolean withinLastStatement,
                            VariableData vd,
                            Set<Variable> previouslyModified,
                            Set<Variable> previouslyStructurallyModified,
                            Map<Variable, Set<MethodInfo>> modifiedDuringEvaluation,
                            Set<Variable> deepOnlyDuringEvaluation,
                            Set<Variable> slotOnlyDuringEvaluation) {
        parametersComplete = lastStatement || withinLastStatement && !NO_INNER_LAST;
        Set<Variable> unmarkedModifications = new HashSet<>(modifiedDuringEvaluation.keySet());
        slotOnlyNow = slotOnlyDuringEvaluation;
        receiverStructurallyModified = new HashSet<>();
        respelledModified.clear();
        respelledStructural.clear();
        sameLastStep.clear();
        linkedCauses = new HashMap<>();
        modifiedNow = Map.of();
        structurallyModifiedNow = Map.of();
        Map<Variable, Links.Builder> newLinkedVariables = new HashMap<>();
        List<Link> toRemove = new ArrayList<>();
        if (io.codelaser.maddi.modification.link.impl.idgraph.IdGraph.MIRROR_UPDATE) {
            List<Variable> variables = new ArrayList<>();
            for (VariableInfo vi : vd.variableInfoIterable(Stage.EVALUATION)) variables.add(vi.variable());
            followGraph.graph().markGroupMirrors(variables);
        }
        ReuseContext prepared = prepareReuse();
        reuseStat(0);
        if (prepared == null) reuseStat(1);
        // OVERLAPONDEMAND: nothing is reused in the summary's statement, which has every link, nor where something is
        // modified: links reused from an earlier statement lack the overlap with what is modified in this one
        ReuseContext reuse = OVERLAP_ON_DEMAND && (lastStatement || !modifiedDuringEvaluation.isEmpty())
                ? null : prepared;
        if (Gate.isSet("SVDUMP")) {
            System.out.println("SVDUMP stmt " + statement.source().index() + "\n"
                               + followGraph.graph().printShared());
            System.out.println("SVDUMP-MOD stmt " + statement.source().index() + " "
                               + modifiedDuringEvaluation.keySet());
        }

        Map<Variable, Set<MethodInfo>> expandedModifiedDuringEvaluation = expand(modifiedDuringEvaluation, Set.of());
        if (OVERLAP_ON_DEMAND) {
            if (lastStatement) {
                followGraph.graph().setOverlapWanted(null);
            } else {
                // the cascade adds to this map while the variables are written: the live key set
                Set<Variable> modified = expandedModifiedDuringEvaluation.keySet();
                followGraph.graph().setOverlapWanted(v -> overlapWanted(v, modified));
            }
        }
        // #25: the structural view of the same evaluation, the deep-only keys left out. The expansion is over
        // variables holding the SAME object, so a key's kind is its expansion's kind. Always a map of its own: the
        // completion notLinkedToModified writes after a ∋-hit is a deep-only modification (#62), which the structural
        // view must not see; its ≡-hits, it derives itself.
        Map<Variable, Set<MethodInfo>> expandedStructurallyModifiedDuringEvaluation = deepOnlyDuringEvaluation.isEmpty()
                ? new HashMap<>(expandedModifiedDuringEvaluation)
                : expand(modifiedDuringEvaluation, deepOnlyDuringEvaluation);
        if (!NO_CONTAINED_ELEMENT_MOD && !modifiedDuringEvaluation.isEmpty()) {
            containedElements(modifiedDuringEvaluation, deepOnlyDuringEvaluation).forEach((element, cause) -> {
                expandedModifiedDuringEvaluation.putIfAbsent(element, cause);
                expandedStructurallyModifiedDuringEvaluation.putIfAbsent(element, cause);
            });
        }
        Set<Variable> modifiedItself = storedInField ? Set.copyOf(expandedModifiedDuringEvaluation.keySet()) : Set.of();
        closeOverModificationGroups(expandedModifiedDuringEvaluation);
        modifiedElementOf = modifiedElementOf(expandedModifiedDuringEvaluation);
        modifiedElementFields = modifiedElementFields(expandedModifiedDuringEvaluation);
        hiddenContentHolders = new HashMap<>();
        if (expandedStructurallyModifiedDuringEvaluation != expandedModifiedDuringEvaluation) {
            closeOverModificationGroups(expandedStructurallyModifiedDuringEvaluation);
        }
        structurallyModifiedElementOf = NO_STRUCTURAL_CO_ELEMENT ? Map.of()
                : modifiedElementOf(expandedStructurallyModifiedDuringEvaluation);

        if (storedInField) {
            storedBeforeThis(statement, vd, expandedModifiedDuringEvaluation,
                    expandedStructurallyModifiedDuringEvaluation.keySet(), modifiedItself);
        }

        RedundantLinks redundantLinks = new RedundantLinks();
        Map<Link, Variable> flipOwner = new HashMap<>();
        if ("eager".equals(io.codelaser.maddi.modification.link.impl.idgraph.IdGraph.MIRROR_MARK)) {
            for (VariableInfo vi : vd.variableInfoIterable(Stage.EVALUATION)) {
                followGraph.graph().markMirrors(vi.variable());
            }
        }
        for (VariableInfo vi : vd.variableInfoIterable(Stage.EVALUATION)) {
            List<Link> tr = doVariableReturnRecompute(statement, lastStatement, vi, unmarkedModifications,
                    previouslyModified, previouslyStructurallyModified, expandedModifiedDuringEvaluation,
                    expandedStructurallyModifiedDuringEvaluation, newLinkedVariables, redundantLinks, reuse, vd);
            for (Link l : tr) flipOwner.putIfAbsent(l, vi.variable());
            toRemove.addAll(tr);
        }
        /*
         toRemove now contains links that should change from ⊆, ⊇ to ~, see e.g. TestConstructor,1; TestDependent,1

         The complication is that we must update the graph, and some of the results, but not all, because some results
         are "before the modification", such as ∈ in a removeFirst() operation on a list (TestDependent,1),
         and the ⊆ to ~ is an "after the modification" operation.

         The solution here is to selectively remove the correct edges from the graph, and to rely
         on the 'best path' to solve the problem. TestDependent,2 shows the way. TestList2,2 shows a variant
         of the problem, with assignment order.
         */
        if (!toRemove.isEmpty()) {
            // raw edges inserted at THIS statement are the post-state of the modifying call itself and survive the
            // ⊇→~ rewrite (see replaceReturnAffected)
            String skipStatementIndex = statement.source().index();
            Set<Variable> affected = new HashSet<>();
            for (Link link : toRemove) {
                // a composite ⊆/⊇ entailed by intact raw edges is not invalidated by the
                // modification — only raw edges the MODIFIED variable itself owns are stale. Without this, the
                // iterator's modification (next()) flipped the raw 'entries.§kvs ⊆ this.map.§kvs' (both
                // unmodified) because the iterator's derived ⊆ descended to it (TestMap test2Reverse0).
                Variable owner = flipOwner.get(link);
                Set<Variable> set = followGraph.graph()
                        .replaceReturnAffected(link.from(), link.to(), link.linkNature(), SHARES_ELEMENTS,
                                skipStatementIndex, owner);
                affected.add(link.from());
                affected.add(link.to());
                updateNewLinks(newLinkedVariables, link);
                // a flipped builder no longer matches its reused instance
                if (reuse != null) reuse.untouched.remove(Util.primary(link.from()));
            }
            followGraph.graph().recompute(affected, statement.source().index(), REMOVABLE);
        }
        Map<Variable, Links> builtNewLinkedVariables = new HashMap<>();
        int sum = newLinkedVariables.entrySet().stream().mapToInt(e -> {
            Links links;
            Links prev = reuse == null ? null : reuse.untouched.get(e.getKey());
            if (prev != null && e.getValue().linkSet().size() == prev.size()) {
                links = prev; // share the instance: equal content, no rebuild
            } else {
                links = e.getValue().sort().build();
            }
            builtNewLinkedVariables.put(e.getKey(), links);
            lastExtracted.put(e.getKey(), links);
            return links.size();
        }).sum();
        Set<Variable> unmarkedDeepOnly = deepOnlyDuringEvaluation.isEmpty() ? Set.of()
                : unmarkedModifications.stream().filter(deepOnlyDuringEvaluation::contains)
                .collect(Collectors.toUnmodifiableSet());
        if (!respelledModified.isEmpty()) {
            Set<Variable> deep = new HashSet<>(unmarkedDeepOnly);
            for (Variable r : respelledModified) {
                if (unmarkedModifications.add(r) && !respelledStructural.contains(r)) deep.add(r);
            }
            unmarkedDeepOnly = Set.copyOf(deep);
        }
        // #159: the receiver, modified structurally through an element of one of its fields (holderElementModified)
        unmarkedModifications.addAll(receiverStructurallyModified);
        if (!fromNextRound.isEmpty() && !expandedModifiedDuringEvaluation.isEmpty()) {
            unmarkedDeepOnly = addNotYetKnown(vd, expandedModifiedDuringEvaluation.keySet(),
                    expandedStructurallyModifiedDuringEvaluation.keySet(), unmarkedModifications, unmarkedDeepOnly);
        }
        if (storedInField) rememberStores(statement, vd, builtNewLinkedVariables);
        Map<Variable, Set<MethodInfo>> causesOfStored = Map.of();
        if (storedInField && !expandedModifiedDuringEvaluation.isEmpty()) {
            causesOfStored = fieldsStoredIn(vd, expandedModifiedDuringEvaluation, builtNewLinkedVariables,
                    expandedStructurallyModifiedDuringEvaluation.keySet(), modifiedItself);
            if (!causesOfStored.isEmpty()) {
                Set<Variable> deep = new HashSet<>(unmarkedDeepOnly);
                for (Variable field : causesOfStored.keySet()) {
                    if (unmarkedModifications.add(field) && !storedStructurally.contains(field)) deep.add(field);
                }
                storedStructurally.clear();
                unmarkedDeepOnly = Set.copyOf(deep);
            }
        }
        Map<Variable, Set<MethodInfo>> causes;
        if (Util.NO_VARIABLE_CAUSES) {
            causes = Map.of();
        } else {
            causes = new HashMap<>();
            expandedModifiedDuringEvaluation.forEach((v, c) -> causes.put(v, c.isEmpty() ? Set.of(methodInfo) : c));
            linkedCauses.forEach((v, c) -> causes.merge(v, c, (a, b) -> {
                Set<MethodInfo> u = new HashSet<>(a);
                u.addAll(b);
                return u;
            }));
            causesOfStored.forEach((v, c) -> causes.putIfAbsent(v, c.isEmpty() ? Set.of(methodInfo) : c));
        }
        return new WriteResult(builtNewLinkedVariables, unmarkedModifications, unmarkedDeepOnly, sum, causes);
    }

    /*
    CodeLaser/maddi-mod#113 (#26's local half, narrowed): when this evaluation modifies an element of a container's
    hidden content ('s ∈ l.§$s', s modified), every other variable known to be an element of that same hidden content
    ('0:root ∈ l.§$s') may be the object modified: 'l.add(root); St s = l.get(0); s.clearTemp()' modifies root. The
    book's §080 "Propagating modifications" (useAddNewLine). Deep only: the element modified may be another one, so
    nothing is known about root itself. Only an element's modification triggers it, not any modification of the
    container's hidden content: an opaque consumer applied to the elements keeps its own channel
    (MODIFIED_THROUGH_PASSED_FUNCTION). Gate NOCOELEMENT=1 switches it off.
     */
    private static final boolean NO_CO_ELEMENT = Gate.isSet("NOCOELEMENT");
    private static final boolean NO_OBJECT_GRAPH_MOD = Gate.isSet("NOOBJECTGRAPHMOD");
    private static final boolean NO_TENTATIVE_ELEMENT_MOD = Gate.isSet("NOTENTATIVEELEMENTMOD");
    private static final boolean NO_VIEW_ELEMENT_MOD = Gate.isSet("NOVIEWELEMENTMOD");

    /* #117: see Util.hiddenAliasOwner. The container's own variable ('sequence.stats') is left alone: its element
       is modified, not it.
       #130: or the element, modified structurally, may be the primary's accessible content as well, by declared
       types at any depth (Util.mayBeAccessibleContent): 'edge.getDestination().addLabeledEdge(edge)' modifies a
       Statement, and Statements are accessible content of the Statement whose edge list held the edge. The element's
       own fields or something it holds: not exact. The shadow pass's accessibleReach, the same rule. */
    private static boolean mayAliasAccessibleField(Variable primary, Variable containerFace, Variable element) {
        Variable container = Util.firstRealVariable(containerFace);
        if (container == null) return false;
        if (!container.equals(primary) && Util.hiddenAliasOwner(containerFace, element) != null) return true;
        return Util.mayBeAccessibleContent(element.parameterizedType(), primary.parameterizedType(), false,
                pt -> new AnalysisHelper().typeImmutable(pt).isAtLeastImmutableHC());
    }
    /*
     #159, the holder's view: the type arguments a type writes on its fields are accessible types of that type
     (Util.accessibleTypes). An element modified, reached through a container ('x.items.§$s ∋ e', 'x.map.§$$s[-2] ≥ e',
     '∩ e'), is then a structural modification of the variable whose type wrote the container's type, when the element's
     type, or for an element modified only in what it holds its type arguments, is among that variable's accessible
     types. The structural pass asks it with the deep view of the statement: the element need not be modified
     structurally itself ('vlist.get(i).put(..)', vlist an element of 'Map<String, List<Map<String, String>>> versions').

     The receiver gap: the method's structural verdict is read off 'this' and its fields, and 'this' keeps only its
     direct links. A field of the receiver ('this.touched', a List) is judged with its own type, whose elements are
     hidden content of the list; the field stays structurally unmodified, and the question is asked with the
     receiver's type instead: when it holds, 'this' is modified structurally (receiverStructurallyModified, handed out
     with the statement's modifications). The reachability pass asks with the method's type as the owner
     (ShadowModificationPass.accessibleReach).
     */
    private Set<Variable> receiverStructurallyModified = new HashSet<>();
    // #212 RESPELLSCOPE: a modified field of a local or of a call's result, spelled through what that scope was assigned
    // from; those of this statement, and the ones among them that are modified in their hidden content only
    private final Set<Variable> respelledModified = new HashSet<>();
    private final Set<Variable> respelledStructural = new HashSet<>();
    // this statement's views, set per variable by verdictAndFlips
    private Map<Variable, Set<MethodInfo>> modifiedNow = Map.of();
    private Map<Variable, Set<MethodInfo>> structurallyModifiedNow = Map.of();

    /** @return the causes when the primary itself is modified structurally by the element the link reaches */
    private Set<MethodInfo> holderElementModified(Variable primary, Link link) {
        if (primary instanceof This) return null;
        LinkNature ln = link.linkNature();
        if (ln != CONTAINS_AS_MEMBER && ln != OBJECT_GRAPH_CONTAINS && ln != OBJECT_GRAPH_OVERLAPS) return null;
        Variable element = Util.firstRealVariable(link.to());
        if (element == null) return null;
        Set<MethodInfo> causes = modifiedNow.get(element);
        if (causes == null) return null;
        Variable owner = primary;
        if (primary instanceof FieldReference fr) {
            if (!fr.scopeIsRecursivelyThis()) return null; // a field of another object: asked for that object
            Variable v = fr;
            while (v instanceof FieldReference f) v = f.scopeVariable();
            if (!(v instanceof This) || receiverStructurallyModified.contains(v)) return null;
            owner = v;
        }
        if (!writesAccessibleContent(owner, element)) return null;
        if (owner != primary) {
            receiverStructurallyModified.add(owner);
            return null;
        }
        return causes;
    }

    private boolean writesAccessibleContent(Variable owner, Variable element) {
        ParameterizedType ot = owner.parameterizedType();
        ParameterizedType et = element.parameterizedType();
        if (ot == null || et == null) return false;
        // the element itself; or, modified in what it holds only, its type arguments (a container's elements)
        List<ParameterizedType> written = structurallyModifiedNow.containsKey(element) ? List.of(et)
                : et.arrays() > 0 ? List.of(et.copyWithoutArrays())
                : et.parameters();
        AnalysisHelper analysisHelper = new AnalysisHelper();
        for (ParameterizedType w : written) {
            // hidden content, of the holder as of anything: a type parameter, Object
            if (w.isTypeParameter() || w.arrays() == 0 && w.isJavaLangObject()) continue;
            if (Util.mayBeAccessibleContent(w, ot, false,
                    pt -> analysisHelper.typeImmutableClass(pt).isAtLeastImmutableHC())) {
                return true;
            }
        }
        return false;
    }

    private Map<Variable, Set<MethodInfo>> modifiedElementOf = Map.of();
    // container face -> field path below an element -> causes (modifiedElementFields)
    private Map<Variable, Map<List<FieldInfo>, Set<MethodInfo>>> modifiedElementFields = Map.of();

    /*
     #147: the variables modified in their hidden content because an object assigned into it was modified ('e.§$$.§$ ←
     set'), this evaluation. Only these may pass the modification on to what they may hold an element of (holdsElement):
     a variable modified itself ('r.element = x' rebinds r's field) holds nothing modified
     (TestKotlinLinkFunctions.varAssignedInLambda, '0:xs.§$s ∩ r').
     */
    private Map<Variable, Set<MethodInfo>> hiddenContentHolders = new HashMap<>();

    /*
     CodeLaser/maddi-mod#130: the co-element rule for the structural question. An element modified in its own state
     ('c.clear()' writing c.mark, structurally) may be the co-element itself ('list.add(input)'), and then that
     modification is input's own state, not its hidden content: input is structurally modified. Only an element's
     STRUCTURAL modification carries over; one in its hidden content stays deep for the co-element too. Fernflower's
     'lst = exprent.getAllExprents(true); lst.add(exprent); for (Exprent e : lst) ...setVersion(0)' (nine targets
     whose structural claim the run-time check contradicted). Gate NOSTRUCTURALCOELEMENT: deep only, as before.
     */
    private static final boolean NO_STRUCTURAL_CO_ELEMENT = Gate.isSet("NOSTRUCTURALCOELEMENT");
    private Map<Variable, Set<MethodInfo>> structurallyModifiedElementOf = Map.of();

    /*
     CodeLaser/maddi-mod#234, the call site: a container modified only in its content ('setAll(a)', whose parameter's
     elements are modified and whose array is not) modifies what was put into it: 'a[0] = c', 'Conn[] a = {c}',
     'list.add(c)'. The elements are the real variables the container, or its hidden content, holds as a member
     ('a ∋ c', 'a.§es ∋ c'). They count as modified themselves: the callee may have modified the element's own state.
     A container modified structurally ('cs.clear()') says nothing about its elements. An array has no hidden content:
     its elements' modification is its own, so a modification by a call of a method with a body counts. Not exact
     in either direction: such a callee may write slots only, and a library method may modify the elements.
     Gate NOCONTAINEDELEMENTMOD.
     */
    private static final boolean NO_CONTAINED_ELEMENT_MOD = Gate.isSet("NOCONTAINEDELEMENTMOD");

    private boolean analysedCallee(MethodInfo cause) {
        if (cause == methodInfo) return false;
        if (cause.methodBody() != null && !cause.methodBody().isEmpty()) return true;
        // a variable-arity parameter given as an array: 'm.invoke(null, new Object[]{c})' is 'm.invoke(null, c)'
        return !cause.parameters().isEmpty() && cause.parameters().getLast().isVarArgs();
    }

    /*
     #234, ruling (b) (Bart, 2026-12-13): assigning to a slot modifies the array, not the object that was in it. So a
     callee with a body modifies what the caller put into the array only when it modifies an object in a slot:
     'cs[0].set()', 'cs[0].n = 3', 'for (Conn c : cs) c.set()', 't = cs[0]; t.set()', or by handing the array on to a
     callee that does. 'fillNull(cs) { cs[0] = null; }' and a swap of two slots do not. Read off the callee's
     statements: a modified variable that is a slot of an array ('cs[0]'), an element of one ('c ∈ cs.§$s',
     't ∈ cs'), or assigned from a slot. Which array of the callee is not asked: any array content modified counts
     (conservative). A callee without statement data yet (a cycle) counts too. A method without a body is as before:
     only a variable-arity one. Gate NOARRAYCONTENTONLY (presence; the reachability pass reads the same one): any
     modification of the array by a method with a body, as before.
     */
    private static final boolean ARRAY_CONTENT_ONLY = !Gate.isSet("NOARRAYCONTENTONLY");
    private final Map<MethodInfo, Boolean> arrayContentModifiers = new HashMap<>();

    /*
     Walks the callees breadth first, each method's in the order of their names: the causes come in sets whose order
     differs per run, and the walk stops at the first hit, so the statements it read, which the link cache records, differed
     too (CodeLaser/maddi-mod#293). 'false' is known only of a walk that found nothing, and then of every method in it; a
     recursive walk kept 'false' for a method of a call cycle that was asked while its caller was still open.
     */
    private boolean modifiesArrayContent(MethodInfo start) {
        Set<MethodInfo> walked = new LinkedHashSet<>();
        ArrayDeque<MethodInfo> todo = new ArrayDeque<>(List.of(start));
        while (!todo.isEmpty()) {
            MethodInfo cause = todo.poll();
            if (cause == methodInfo || !walked.add(cause)) continue;
            Boolean known = arrayContentModifiers.get(cause);
            if (known != null && !known) continue;
            if (known != null || modifiesArrayContentItself(cause)) {
                arrayContentModifiers.put(cause, true);
                arrayContentModifiers.put(start, true);
                return true;
            }
            if (cause.methodBody() == null || cause.methodBody().isEmpty()) continue;
            // the callees it hands an array on to: the causes of its own modifications
            Set<MethodInfo> deeper = new HashSet<>();
            cause.analysis().getOrDefault(Util.MODIFICATION_CAUSES, ValueImpl.SetOfMethodInfoImpl.EMPTY)
                    .methodInfoSet().forEach(deeper::add);
            cause.analysis().getOrDefault(Util.VARIABLE_CAUSES, VariableCauses.EMPTY).map().values()
                    .forEach(deeper::addAll);
            deeper.stream().sorted(InfoOrder.INSTANCE).forEach(todo::add);
        }
        walked.forEach(m -> arrayContentModifiers.put(m, false));
        return false;
    }

    // by its own statements; or, without a body or without statement data yet, by assumption
    private boolean modifiesArrayContentItself(MethodInfo cause) {
        if (cause.methodBody() == null || cause.methodBody().isEmpty()) return analysedCallee(cause);
        boolean[] seen = new boolean[2]; // statement data seen; array content modified
        cause.methodBody().visit(e -> {
            if (seen[1]) return false;
            if (e instanceof Statement st) {
                VariableData vd = io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl.of(st);
                if (vd != null) {
                    seen[0] = true;
                    seen[1] = vd.variableInfoStream().anyMatch(vi -> {
                        Value.Bool unmodified = vi.analysis().getOrNull(UNMODIFIED_VARIABLE, ValueImpl.BoolImpl.class);
                        return unmodified != null && unmodified.isFalse() && inArray(vi);
                    });
                }
            }
            return true;
        });
        return !seen[0] || seen[1];
    }

    // a slot of an array, an element of one, or a variable assigned from a slot
    private static boolean inArray(VariableInfo vi) {
        Variable v = vi.variable();
        if (v instanceof DependentVariable) return true;
        Links links = vi.linkedVariables();
        if (links == null) return false;
        for (Link l : links) {
            if (!l.from().equals(v)) continue;
            Variable to = l.to();
            if (l.linkNature() == IS_ELEMENT_OF) {
                Variable container = Util.virtual(to) && to instanceof FieldReference fr ? fr.scopeVariable() : to;
                if (container != null && container.parameterizedType().arrays() > 0) return true;
            } else if (l.linkNature().isIdenticalToOrAssignedFromTo() && to instanceof DependentVariable) {
                return true;
            }
        }
        return false;
    }

    private Map<Variable, Set<MethodInfo>> containedElements(Map<Variable, Set<MethodInfo>> modified,
                                                             Set<Variable> deepOnly) {
        Map<Variable, Set<MethodInfo>> result = new HashMap<>();
        // in the order of the variables: the first cause of an element is the one kept, and what one array's walk reads
        // depends on the walks before it (#293)
        for (Variable key : modified.keySet().stream().sorted().toList()) {
            Set<MethodInfo> cause = modified.get(key);
            if (Util.virtual(key)) continue;
            // an array's elements are its accessible content: their modification is the array's, structurally. Only
            // through a call of a method with a body: a slot written here ('a[0] = c', its cause this method) modifies
            // no element, and the library's array methods write slots (Arrays.sort, fill, System.arraycopy)
            boolean array = key.parameterizedType().arrays() > 0 && cause.stream().sorted(InfoOrder.INSTANCE)
                    .anyMatch(ARRAY_CONTENT_ONLY ? this::modifiesArrayContent : this::analysedCallee);
            if (!array && !deepOnly.contains(key)) continue;
            Set<Variable> vertices = new LinkedHashSet<>();
            for (Variable v : followGraph.graph().allShared(key)) {
                vertices.add(v);
                Variable rep = followGraph.graph().translateForward(v);
                if (rep != null) vertices.add(rep);
            }
            Set<Variable> holders = new LinkedHashSet<>(vertices);
            for (Variable vertex : vertices) {
                for (Map.Entry<Variable, LinkNature> e : followGraph.graph().closure(vertex)) {
                    // the container's own hidden content, 'a.§es' of 'a'
                    if (Util.virtual(e.getKey()) && !Util.isVirtualModification(e.getKey())
                        && e.getKey() instanceof FieldReference fr && vertex.equals(fr.scopeVariable())) {
                        holders.add(e.getKey());
                    }
                }
            }
            for (Variable holder : holders) {
                for (Map.Entry<Variable, LinkNature> e : followGraph.graph().closure(holder)) {
                    if (e.getValue() != CONTAINS_AS_MEMBER || Util.virtual(e.getKey())) continue;
                    followGraph.graph().expandRepToMembers(e.getKey()).forEach(element -> {
                        if (!Util.virtual(element) && !vertices.contains(element) && canBeModified(element)) {
                            result.putIfAbsent(element, cause);
                        }
                    });
                }
            }
        }
        return result;
    }

    /*
     #218 plan (a) and CodeLaser/maddi-mod#26, the field of a co-element: 'l.add(new Box(a)); l.get(0).add("x")'. The
     call modifies '$__rv2.lines', a field of an element of 'l'. #113 (modifiedElementOf) marks the other known
     elements of 'l' modified, but not that field of theirs, and 'a' sits in the field: '0:a → $__c1.lines', the
     new Box an element of 'l' too. Here the field path below a modified element is recorded per container face, and
     the decision reads 'x.lines' as modified for every x that is an element of that face. Deep, as #113 is. Gate
     NOCOELEMENTFIELD.
     */
    private static final boolean NO_CO_ELEMENT_FIELD = Gate.isSet("NOCOELEMENTFIELD");

    private Map<Variable, Map<List<FieldInfo>, Set<MethodInfo>>> modifiedElementFields(
            Map<Variable, Set<MethodInfo>> modified) {
        if (NO_CO_ELEMENT_FIELD || modified.isEmpty()) return Map.of();
        Map<Variable, Map<List<FieldInfo>, Set<MethodInfo>>> result = new HashMap<>();
        for (Map.Entry<Variable, Set<MethodInfo>> entry : modified.entrySet()) {
            if (!(entry.getKey() instanceof FieldReference) || Util.virtual(entry.getKey())) continue;
            List<FieldInfo> path = new ArrayList<>();
            Variable root = fieldPathRoot(entry.getKey(), path);
            if (root == null || path.isEmpty()) continue;
            for (Variable container : elementContainers(root)) {
                result.computeIfAbsent(container, _ -> new HashMap<>()).merge(List.copyOf(path), entry.getValue(),
                        (x, y) -> {
                            Set<MethodInfo> union = new HashSet<>(x);
                            union.addAll(y);
                            return Set.copyOf(union);
                        });
            }
        }
        return result;
    }

    // 'x.f.g' -> x, with path [f, g]; null when the chain is not one of fields on a variable
    private static Variable fieldPathRoot(Variable v, List<FieldInfo> path) {
        Variable w = v;
        while (w instanceof FieldReference fr && fr.scopeVariable() != null) {
            if (Util.virtual(fr.fieldInfo())) return null;
            path.addFirst(fr.fieldInfo());
            w = fr.scopeVariable();
        }
        return w instanceof FieldReference || w instanceof DependentVariable ? null : w;
    }

    // the container faces ('l.§es') that x is an element of, in the graph
    private List<Variable> elementContainers(Variable x) {
        List<Variable> containers = new ArrayList<>();
        List<Variable> vertices = new ArrayList<>(2);
        vertices.add(x);
        Variable rep = followGraph.graph().translateForward(x);
        if (rep != null && !rep.equals(x)) vertices.add(rep);
        for (Variable vertex : vertices) {
            for (Map.Entry<Variable, LinkNature> e : followGraph.graph().closure(vertex)) {
                Variable container = e.getKey();
                if (e.getValue() == IS_ELEMENT_OF && Util.virtual(container) && !Util.isVirtualModification(container)) {
                    // a container on a group's rep ('$__sv_l.§es', the collapsed graph) is spelled on the members,
                    // as the links name it; a container on no rep expands to itself
                    followGraph.graph().expandRepToMembers(container).forEach(containers::add);
                }
            }
        }
        return containers;
    }

    private Set<MethodInfo> modifiedAsCoElementField(Variable v) {
        if (modifiedElementFields.isEmpty() || !(v instanceof FieldReference)) return null;
        List<FieldInfo> path = new ArrayList<>();
        Variable root = fieldPathRoot(v, path);
        if (root == null || path.isEmpty()) return null;
        for (Variable container : elementContainers(root)) {
            Map<List<FieldInfo>, Set<MethodInfo>> paths = modifiedElementFields.get(container);
            if (paths == null) continue;
            Set<MethodInfo> causes = paths.get(path);
            if (causes != null) return causes;
        }
        return null;
    }

    private Map<Variable, Set<MethodInfo>> modifiedElementOf(Map<Variable, Set<MethodInfo>> modified) {
        if (NO_CO_ELEMENT || modified.isEmpty()) return Map.of();
        Map<Variable, Set<MethodInfo>> result = new HashMap<>();
        for (Map.Entry<Variable, Set<MethodInfo>> entry : modified.entrySet()) {
            Variable m = entry.getKey();
            if (Util.virtual(m)) continue;
            List<Variable> vertices = new ArrayList<>(2);
            vertices.add(m);
            // #138: a member of a shared-variable group ('St parent = st;') has its facts on the group's rep
            Variable rep = followGraph.graph().translateForward(m);
            if (rep != null && !rep.equals(m)) vertices.add(rep);
            for (Variable vertex : vertices) {
                for (Map.Entry<Variable, LinkNature> e : followGraph.graph().closure(vertex)) {
                    Variable container = e.getKey();
                    if (e.getValue() == IS_ELEMENT_OF && Util.virtual(container)
                        && !Util.isVirtualModification(container)) {
                        Iterable<Variable> faces = vertex == m ? List.of(container)
                                : followGraph.graph().expandRepToMembers(container).toList();
                        for (Variable face : faces) {
                            result.merge(face, entry.getValue(), (a, b) -> {
                                Set<MethodInfo> union = new HashSet<>(a);
                                union.addAll(b);
                                return Set.copyOf(union);
                            });
                        }
                    }
                }
            }
        }
        return result;
    }

    /*
     CodeLaser/maddi-mod#351, opt out with NOSTOREDINFIELD: 'N n = add(); n.value = o', where add does 'head.next = n; return n;': n → this.head.next.
     The method does not mention head.next, so that its variable data do not have it, and the modification of n did not
     reach the field. Only a field that the object was stored in, not one that it may come from: 'r ← X.INSTANCE' says
     nothing of the object in INSTANCE when r is something else. Settable for tests.
     */
    static boolean storedInField = !Gate.isSet("NOSTOREDINFIELD");
    private final Set<Variable> storedStructurally = new HashSet<>();

    // the fields that are not in the variable data, with the causes
    private Map<Variable, Set<MethodInfo>> fieldsStoredIn(VariableData vd, Map<Variable, Set<MethodInfo>> modified,
                                                          Map<Variable, Links> links, Set<Variable> structurally,
                                                          Set<Variable> modifiedItself) {
        Map<Variable, Set<MethodInfo>> result = new HashMap<>();
        for (Map.Entry<Variable, Set<MethodInfo>> entry : modified.entrySet()) {
            Variable m = entry.getKey();
            if (!(m instanceof io.codelaser.maddi.cst.api.variable.LocalVariable) || Util.virtual(m)) continue;
            Links ofM = links.get(m);
            if (ofM == null) continue;
            for (Link link : ofM) {
                if (link.linkNature() == IS_ASSIGNED_TO && link.from().equals(m) && link.to() instanceof FieldReference fr
                    && !Util.virtual(fr) && ofObjectFromOutside(fr) && !vd.isKnown(fr.fullyQualifiedName())
                    && LinkVariable.acceptForLinkedVariables(fr) && ofThisPrimaryType(fr) && canBeModified(fr)
                    && !onlyThroughHolder(m, fr, modifiedItself)) {
                    result.merge(fr, entry.getValue(), WriteLinksAndModification::union);
                    if (structurally.contains(m)) storedStructurally.add(fr);
                }
            }
        }
        return result;
    }

    /*
     'p.inline.span.end = 3', after 'p.inline = new Pending(n)' in an alternative: the object in p.inline is modified, and its group
     of modification marks can reach n, through what p holds. Then n is modified because of the object that holds it, which
     says nothing of the field n was stored in.
     */
    private static boolean onlyThroughHolder(Variable stored, FieldReference field, Set<Variable> modifiedItself) {
        if (modifiedItself.contains(stored)) return false;
        for (Variable v = field.scopeVariable(); v != null; v = v instanceof FieldReference fr ? fr.scopeVariable() : null) {
            if (modifiedItself.contains(v)) return true;
        }
        return false;
    }

    private static Set<MethodInfo> union(Set<MethodInfo> a, Set<MethodInfo> b) {
        Set<MethodInfo> union = new HashSet<>(a);
        union.addAll(b);
        return union;
    }

    /*
     The same, 'tail.next = n; tail = n; n.value = o': after 'tail = n', tail.next is a field of another object, and n → tail.next is
     gone. What a local's object was stored in is remembered until the local gets another object. An alternative starts with
     what was remembered before it, and what it stored is forgotten when it leaves: 'if (n == 0) return new X(a); a[0] = o;'.
     */
    private Map<Variable, Set<Variable>> storedEarlier = new HashMap<>();

    /** What is remembered now; the caller may keep it, it does not change. */
    Map<Variable, Set<Variable>> stores() {
        if (storedEarlier.isEmpty()) return Map.of();
        Map<Variable, Set<Variable>> copy = new HashMap<>();
        storedEarlier.forEach((v, set) -> copy.put(v, Set.copyOf(set)));
        return copy;
    }

    /** Continue with what any of these alternatives remembers. */
    void continueWithStores(List<Map<Variable, Set<Variable>>> alternatives) {
        Map<Variable, Set<Variable>> union = new HashMap<>();
        for (Map<Variable, Set<Variable>> alternative : alternatives) {
            alternative.forEach((v, set) -> union.computeIfAbsent(v, _ -> new HashSet<>()).addAll(set));
        }
        storedEarlier = union;
    }
    // of this statement: the fields that hold, or held, an object that is modified now, with the causes
    private final Map<Variable, Set<MethodInfo>> storedBeforeNow = new HashMap<>();
    private final Set<Variable> storedBeforeStructurally = new HashSet<>();

    // this, a parameter or a static field: not a local, nor an object created here or returned, 'list.add(new X(n))',
    // 'return new X(a)', whose fields are named through a marker or the return variable
    private static boolean ofObjectFromOutside(FieldReference fr) {
        Variable primary = Util.primary(fr);
        // the primary of 'this.head.next' is this.head
        return primary instanceof ParameterInfo
               || primary instanceof FieldReference root && (root.fieldInfo().isStatic() || root.scopeIsRecursivelyThis());
    }

    // 'Builder.of().model(m).build(); m.change()' in another class: what others do to an object that they put in the field is
    // no modification by the field's own code; the reachability pass has the same limit
    private boolean ofThisPrimaryType(FieldReference fr) {
        return fr.fieldInfo().owner().primaryType() == methodInfo.typeInfo().primaryType();
    }

    private void storedBeforeThis(Statement statement, VariableData vd, Map<Variable, Set<MethodInfo>> modified,
                                  Set<Variable> structurally, Set<Variable> modifiedItself) {
        storedBeforeNow.clear();
        storedBeforeStructurally.clear();
        if (storedEarlier.isEmpty() || modified.isEmpty()) return;
        for (Map.Entry<Variable, Set<Variable>> entry : storedEarlier.entrySet()) {
            Variable local = entry.getKey();
            Set<MethodInfo> causes = modified.get(local);
            if (causes == null || !vd.isKnown(local.fullyQualifiedName())
                || assignedInThisStatement(statement, vd.variableInfo(local))) continue;
            for (Variable field : entry.getValue()) {
                if (field instanceof FieldReference fr && onlyThroughHolder(local, fr, modifiedItself)) continue;
                storedBeforeNow.merge(field, causes, WriteLinksAndModification::union);
                if (structurally.contains(local)) storedBeforeStructurally.add(field);
            }
        }
    }

    private void rememberStores(Statement statement, VariableData vd, Map<Variable, Links> links) {
        String index = statement.source().index();
        storedEarlier.keySet().removeIf(local -> vd.isKnown(local.fullyQualifiedName())
                                                 && vd.variableInfo(local).assignments().contains(index));
        links.forEach((v, ofV) -> {
            if (!(v instanceof io.codelaser.maddi.cst.api.variable.LocalVariable) || Util.virtual(v)) return;
            for (Link link : ofV) {
                if (link.linkNature() == IS_ASSIGNED_TO && link.from().equals(v) && link.to() instanceof FieldReference fr
                    && !Util.virtual(fr) && ofObjectFromOutside(fr) && ofThisPrimaryType(fr) && canBeModified(fr)) {
                    storedEarlier.computeIfAbsent(v, _ -> new HashSet<>()).add(fr);
                }
            }
        });
    }

    // CodeLaser/maddi-mod#342: 'r.value = null; r = e;' in a loop: r may be e, a parameter or a field that the variable data
    // of this statement does not have yet, as nothing before it mentions e
    // Only what LOOPOTHER linked before a body: the primaries of the values
    final Set<Variable> fromNextRound = new HashSet<>();

    private Set<Variable> addNotYetKnown(VariableData vd, Set<Variable> modified, Set<Variable> structurally,
                                                Set<Variable> unmarked, Set<Variable> deepOnly) {
        Set<Variable> deep = null;
        for (Variable modifiedNow : modified) {
            Variable root = Util.primary(modifiedNow);
            if (Util.virtual(modifiedNow) || !fromNextRound.contains(root)
                || !(root instanceof ParameterInfo || root instanceof FieldReference)) continue;
            // 'e.next', and e with it
            for (Variable v = modifiedNow; v instanceof ParameterInfo || v instanceof FieldReference;
                 v = v instanceof FieldReference fr ? fr.scopeVariable() : null) {
                if (!vd.isKnown(v.fullyQualifiedName()) && unmarked.add(v) && !structurally.contains(modifiedNow)) {
                    if (deep == null) deep = new HashSet<>(deepOnly);
                    deep.add(v);
                }
            }
        }
        return deep == null ? deepOnly : Set.copyOf(deep);
    }

    // the variables modified during the evaluation, expanded to every variable holding the same object
    private Map<Variable, Set<MethodInfo>> expand(Map<Variable, Set<MethodInfo>> modifiedDuringEvaluation,
                                                  Set<Variable> excludeKeys) {
        Map<Variable, Set<MethodInfo>> expanded = new HashMap<>();
        for (Map.Entry<Variable, Set<MethodInfo>> entry : modifiedDuringEvaluation.entrySet()) {
            if (excludeKeys.contains(entry.getKey())) continue;
            for (Variable v : followGraph.graph().allShared(entry.getKey())) {
                expanded.put(v, entry.getValue());
                // a join detached them from the group, but in one alternative they hold this very object
                for (Variable alias : followGraph.graph().detachedAliases(v)) {
                    expanded.putIfAbsent(alias, entry.getValue());
                }
            }
            // a modified key that never existed as a graph vertex (ldIn.variables[1], marked through a
            // functional-interface call) still denotes the same runtime slot as its source-chain group faces
            // ({matrix, 0:ld.variables[1]}); expand through the derived-face composition as well
            for (Variable v : followGraph.graph().derivedShared(entry.getKey())) {
                expanded.put(v, entry.getValue());
            }
        }
        return expanded;
    }

    /*
    CodeLaser/maddi-mod#54: a modification travels along a CHAIN of §m groups, not one hop. guava's
    Maps.FilteredEntryMap.removeAllKeys: 'entryItr = map.entrySet().iterator(); ... entryItr.remove()' links
    'entryItr.§m ☷{remove} $es.§m' and '$es.§m ≡ 0:map.§m'. The per-variable checks (notLinkedToModified*) look one
    group away, and only the ≡-branch records what it finds, so remove() reached the entry set but never the map:
    the parameter stayed @NotModified, structurally too. Close the modified set over the groups up front, to a
    fixpoint: a group whose member is modified by a cause it passes (any cause for ≡, a cause in the pass set for
    ☷, as notLinkedToModifiedVirtualModification decides) marks every member, with that cause.
     */
    private void closeOverModificationGroups(Map<Variable, Set<MethodInfo>> modified) {
        if (modified.isEmpty()) return;
        ArrayDeque<Variable> work = new ArrayDeque<>(modified.keySet());
        // a group that handed these causes to its members already has nothing to add: without this, each member of a
        // group walks all of them again, and a builder chain has one per statement (CodeLaser/maddi-mod#286)
        Map<Object, Graph.Group> known = new IdentityHashMap<>();
        Map<Graph.Group, Set<MethodInfo>> done = new IdentityHashMap<>();
        while (!work.isEmpty()) {
            Variable v = work.removeFirst();
            Set<MethodInfo> causes = modified.get(v);
            followGraph.graph().eqGroups(v, known).forEach(group -> {
                Set<MethodInfo> pass = group.linkNature().pass();
                if (!pass.isEmpty() && Collections.disjoint(pass, causes)) return;
                Set<MethodInfo> before = done.get(group);
                if (before != null && before.containsAll(causes)) return;
                done.put(group, causes);
                GROUP_VISITS.addAndGet(group.members().size());
                for (Variable member : group.members()) {
                    Variable real = Util.firstRealVariable(member);
                    if (real == null || real.equals(v)) continue;
                    Set<MethodInfo> existing = modified.get(real);
                    if (existing == null) {
                        modified.put(real, causes);
                        work.addLast(real);
                    } else if (!existing.containsAll(causes)) {
                        Set<MethodInfo> union = new HashSet<>(existing);
                        union.addAll(causes);
                        modified.put(real, Set.copyOf(union));
                        work.addLast(real);
                    }
                }
            });
        }
    }

    // the derived facts the recompute after a modification may remove
    // FIXME should be replaced by real code that goes as far as §m equivalence: anything @Dependent
    //  should be removed
    private static final List<LinkNature> REMOVABLE = List.of(IS_SUBSET_OF, IS_SUPERSET_OF);

    private void updateNewLinks(Map<Variable, Links.Builder> newLinkedVariables, Link toUpdate) {
        Variable primary = Util.primary(toUpdate.from());
        Links.Builder builder = newLinkedVariables.computeIfAbsent(primary, _ -> new LinksImpl.Builder(primary));
        builder.replace(toUpdate, SHARES_ELEMENTS);
    }

    /*
    It is possible that 2 real variables are represented by one shared variable.
    It is equally possible that one real variable refers is composed of multiple shared variables.

    On top of that, we add the relevant modification links kept in IdVirtualModificationIdenticals.
    */
    // 'rv.§m ≡ 0:p.§m' or 'rv.§m ≡ this.f.§m': both ends faces, the other end a parameter or a field (not a local or an
    // intermediate, which the summary drops anyway)
    private static boolean returnFaceToSummarised(Link link) {
        if (!link.linkNature().isIdenticalTo() || !Util.isVirtualModification(link.from())
            || !Util.isVirtualModification(link.to())) {
            return false;
        }
        Variable other = Util.firstRealVariable(link.to());
        return other instanceof ParameterInfo || other instanceof FieldReference;
    }

    // '0:in.§m ≡ this.§m' on a parameter, kept even when nothing else links the two: 'R(Reader in) { super(in); }'
    // with LineNumberReader's constructor summary '[0:in*.§m≡this*.§m]' gives exactly this identity and no other
    // link, so the builder of 'in' never contains 'this' and the face was dropped; R's summary read '[-]' and
    // 'new R(r).readLine()' left r unmodified (CodeLaser/maddi-mod#235). Only in a constructor, where it says that the
    // object built wraps the parameter: in 'append(Expression expr) { expr.toQueryBuilder(this); }' the same identity
    // carried the builder's modification to every expression (TestCycleThroughAbstractVisitor,
    // TestKotlinAnalyzerQueryBuilderCycle). Only the parameter's own face, and only against the object or a field of
    // it. Not a face of one of its fields, nor
    // another parameter, whose own write-out carries the pair ('0:d.a.§m ≡ 1:a.§m' repeated 'a's link,
    // TestKotlinLinkTypes.dataClassCopy; TestCycleThroughAbstractVisitor).
    private static boolean parameterFaceToObject(Variable parameter, Link link) {
        if (!link.linkNature().isIdenticalTo()
            || !(link.from() instanceof FieldReference from) || !Util.isVirtualModification(from)
            || !parameter.equals(from.scopeVariable())
            || !Util.isVirtualModification(link.to())) {
            return false;
        }
        Variable other = Util.firstRealVariable(link.to());
        return other instanceof This || other instanceof FieldReference fr && fr.scopeIsRecursivelyThis();
    }

    private List<Link> doVariableReturnRecompute(Statement statement,
                                                 boolean lastStatement,
                                                 VariableInfo vi,
                                                 Set<Variable> unmarkedModifications,
                                                 Set<Variable> previouslyModified,
                                                 Set<Variable> previouslyStructurallyModified,
                                                 Map<Variable, Set<MethodInfo>> modifiedInThisEvaluation,
                                                 Map<Variable, Set<MethodInfo>> structurallyModifiedInThisEvaluation,
                                                 Map<Variable, Links.Builder> newLinkedVariables,
                                                 RedundantLinks redundantLinks,
                                                 ReuseContext reuse,
                                                 VariableData vd) {
        Variable variable = vi.variable();
        unmarkedModifications.remove(variable);

        // fast path (remedy A): outside the dirty web, the assembly below reproduces the previous
        // extraction verbatim — reuse it and skip straight to the statement-local verdict. Returns always
        // recompute (handleReturnVariable's marker prepend is not idempotent; return dirt is global
        // anyway); parameters recompute at the LAST statement, where the summary needs them complete
        // while cached links carry the redundancy suppression (see below).
        Set<SharedVariable> detachedReps =
                followGraph.graph().detachedReps(variable);
        Links assembledPrev = null; // the links as assembled at the previous extraction, when reused
        Links finalPrev = null;
        if (REUSE_STATS) {
            reuseStat(reuse == null ? 8 : !detachedReps.isEmpty() ? 3 : variable instanceof ReturnVariable ? 4
                    : lastStatement && variable instanceof ParameterInfo ? 5 : reuse.dirty.contains(variable) ? 6
                    : (NO_REUSE_TAIL ? lastExtracted : lastAssembled).get(variable) == null ? 7 : 2);
        }
        if (reuse != null
            && detachedReps.isEmpty() // what they carry changes without touching the variable
            && !(variable instanceof ReturnVariable)
            && !(NO_REUSE_TAIL && parametersComplete && variable instanceof ParameterInfo)
            && !(lastStatement && variable instanceof ParameterInfo)
            && !reuse.dirty.contains(variable)) {
            Links prev = lastExtracted.get(variable);
            if (!NO_REUSE_TAIL) {
                assembledPrev = lastAssembled.get(variable);
                finalPrev = prev;
            } else if (prev != null && checkReuse) {
                reuseCheckPrev = prev; // compute in full, compare at the end
            } else if (prev != null) {
                Links.Builder fastBuilder = new LinksImpl.Builder(prev);
                List<Link> fastToRemove = new ArrayList<>();
                verdictAndFlips(statement, vi, variable, fastBuilder, previouslyModified,
                        previouslyStructurallyModified, modifiedInThisEvaluation,
                        structurallyModifiedInThisEvaluation, fastToRemove);
                if (newLinkedVariables.put(variable, fastBuilder) != null) {
                    throw new UnsupportedOperationException("Each real variable must be a primary");
                }
                reuse.untouched.put(variable, prev);
                return fastToRemove;
            }
        }

        Links.Builder builder;
        boolean rvTrace = false;
        boolean largeWrite = false;
        assembly:
        {
        if (assembledPrev != null && !checkReuse) {
            builder = new LinksImpl.Builder(assembledPrev);
            break assembly;
        }
        Assembly assembly = assemble(variable, detachedReps);
        Links.Builder builder1 = assembly.builder1();
        Links.Builder builder2 = assembly.builder2();
        builder = assembly.builder();
        int afterExpansion = assembly.afterExpansion();
        int afterGroupEdges = builder.size();
        // finally, modification edges
        // a pass-carrying ☷ edge is kept on its own: it IS the relation between the two objects (an inner-class
        // instance and its outer 'this', 'it.§m ☷{remove} this.§m'); nothing else links them
        // A return value's face identical to a parameter's or a field's is kept even when nothing else links the
        // two: a library method whose hints say dependentReturnValue may return its argument itself
        // ('toArray.§mT ≡ 0:t.§mT', Collection.toArray(T[]): the content comes from the receiver, so no other link
        // reaches 'a'), and the face is all the summary has to say so (CodeLaser/maddi#211).
        // WRITETRACE=<end of the variable's name> (diagnostic): what the write-out of that variable starts from
        if (WRITE_TRACE != null && variable.toString().endsWith(WRITE_TRACE)) {
            System.out.println("WRITETRACE " + statement.source().index() + " " + variable + " followed="
                               + builder2.linkSet() + " builder=" + builder.linkSet() + " faces="
                               + followGraph.graph().virtualModificationEdgeStream(variable)
                                       .map(l -> l + (builder.containsPrimaryOf(l.to()) ? "" : "(no primary)"))
                                       .toList());
            // an owner that prints as one of the builder's and is not equal to it: what the two are
            followGraph.graph().virtualModificationEdgeStream(variable)
                    .filter(l -> !builder.containsPrimaryOf(l.to())).forEach(l -> {
                        Variable p = Util.primary(l.to());
                        builder.linkSet().stream().map(x -> Util.primary(x.to()))
                                .filter(q -> q.toString().equals(p.toString())).distinct()
                                .forEach(q -> System.out.println("WRITETRACE same name, not equal: face "
                                                                 + describe(p) + " builder " + describe(q)));
                    });
        }
        followGraph.graph().virtualModificationEdgeStream(variable)
                .filter(link -> builder.containsPrimaryOf(link.to())
                                || !link.linkNature().pass().isEmpty()
                                   && !Util.firstRealVariable(link.from()).equals(Util.firstRealVariable(link.to()))
                                || variable instanceof ReturnVariable && returnFaceToSummarised(link)
                                || variable instanceof ParameterInfo
                                   && methodInfo != null && methodInfo.isConstructor()
                                   && parameterFaceToObject(variable, link))
                .filter(link -> !builder.contains(link.from(), link.linkNature(), link.to()))
                .forEach(link -> builder.add(link.from(), link.linkNature(), link.to()));

        // RVTRACE=1: every return variable; RVTRACE=<fqn substring>: those of the matching methods (#23)
        rvTrace = variable instanceof ReturnVariable rvt && rvTrace(rvt);
        if (rvTrace) {
            System.out.println("RVTRACE " + variable + " b1=" + builder1.linkSet() + " b2=" + builder2.linkSet()
                               + " b=" + builder.linkSet());
            System.out.println("RVTRACE groups " + followGraph.graph().printShared().replace("\n", " | "));
        }
        int beforeScopeAliases = builder.linkSet().size();
        addScopeAliases(variable, builder, vd);
        checkLinkVolume(builder, variable, "scope aliases", builder2.size());
        if (builder.linkSet().size() > LARGE_LINK_SET) {
            long intoIntermediate = builder.linkSet().stream()
                    .filter(l -> Util.lvPrimaryOrNull(l.to()) instanceof IntermediateVariable).count();
            LOGGER.info("LARGELINKS {} links writing {}: followed {}, expanded {}, group edges {}, before scope aliases"
                        + " {}; {} into an intermediate",
                    builder.linkSet().size(), nameForLog(variable), builder2.size(), afterExpansion, afterGroupEdges,
                    beforeScopeAliases, intoIntermediate);
            largeWrite = true;
        }
        dedupReversePairs(builder);
        if (assembledPrev != null) reuseCheck(statement, variable, assembledPrev, builder);
        }
        // everything above reads the graph, which the dirt tracks; everything below is statement-local (the
        // redundancy suppression against the variables before this one, the verdict) and runs for a reused variable
        // too (CodeLaser/maddi-mod#262)
        if (!NO_REUSE_TAIL && !(variable instanceof ReturnVariable)) {
            lastAssembled.put(variable, builder.build());
        }
        List<Link> toRemove = new ArrayList<>();
        if (variable instanceof ReturnVariable rv) {
            // A coarse scope-up link (copy ≈ 0:pair) is redundant once the finer link (copy.f ← 0:pair.f) exists.
            // FollowGraph suppresses such redundancy within its own builder, but the finer field links can arrive
            // from a different builder (the shared-variable reconstruct), which FollowGraph's block never sees. So
            // re-apply the redundancy suppression across the fully-assembled return builder.
            if (!RV_COMPLETE) suppressRedundantScopeUps(builder);
            // return variables will always be complete
            handleReturnVariable(rv, builder);
            if (largeWrite) LOGGER.info("LARGELINKS {} links kept for the return of {}", builder.size(), nameForLog(rv));
            returnSideModificationCompanions(rv, builder);
            if (rvTrace) System.out.println("RVTRACE " + variable + " final=" + builder.linkSet());
        } else {
            // cross-variable transitive-redundancy suppression, ported from the pre-sv engine: keep the nearest
            // hop, drop the origin ('stream1.§xs⊆stream.§xs' stays, the transitive 'stream1.§xs⊆0:in.§xs' goes,
            // because 'stream.§xs⊆0:in.§xs' was already emitted for an earlier variable of this statement).
            // Returns stay complete (handled above); in the last statement, parameters stay complete too — the
            // method summary reads them there.
            if (!lastStatement || !(variable instanceof ParameterInfo)) {
                if (parametersComplete && variable instanceof ParameterInfo) {
                    // CodeLaser/maddi-mod#292: in the sub-blocks of the last statement they stay complete as well: what
                    // is written there is merged into the last statement, and nothing recomputes it. They do take
                    // part, on a copy: the variables after this one are pruned against its links as elsewhere.
                    redundantLinks.redundantLinks(new LinksImpl.Builder(builder.build()));
                } else {
                    redundantLinks.redundantLinks(builder);
                }
            }
            List<Link> respelled = respellTemporaries(variable, builder);
            verdictAndFlips(statement, vi, variable, builder, previouslyModified, previouslyStructurallyModified,
                    modifiedInThisEvaluation, structurallyModifiedInThisEvaluation, toRemove);
            // the re-spellings serve the decision only: written out, they added links between parameters through
            // a temporary's group ('0:a.§m ≡ 1:b.§m', TestAlternativeSources) and changed builder records' links
            if (!respelled.isEmpty()) {
                Set<String> keys = new HashSet<>();
                for (Link l : respelled) keys.add(linkKey(l));
                builder.removeIf(l -> keys.contains(linkKey(l)));
            }
        }
        // §m-directional inheritance, consumption-aware: added AFTER the modification
        // decision and the ⊇→~ rewrite collection, so these facts are OUTPUT-ONLY — emitted earlier they
        // leak into verdicts (see Graph.vmiDirectionalFacts and the catalogue's VMIFP lesson).
        // Default ON. The 'context divergence' that had kept this opt-in was a measurement artifact: the
        // ⊇→~ flip at TestStaticValuesRecord test4b:357 was the previouslyModified re-flip destroying
        // same-statement containment in the persistent graph (fixed above), present in
        // every run context — not a class-vs-full-suite difference.
        // The facts are read off the graph, where a group is still its representative ('$__sv_buf.§m'): expanded
        // to the members here, as everywhere else. A return variable also gets the filter handleReturnVariable
        // applied above, which these facts arrive too late for: a rep or a local face reached the summary and
        // the writer refused it (guava ByteStreams.toByteArrayInternal, ImmutableSortedMultiset.of,
        // CodeLaser/maddi-mod#109).
        for (Link l : followGraph.graph().vmiDirectionalFacts(variable)) {
            List<Variable> tos = followGraph.graph().expandRepToMembers(l.to()).toList();
            for (Variable to : tos) {
                if (to.equals(l.from())
                    || variable instanceof ReturnVariable && !LinkVariable.acceptForLinkedVariables(to)) {
                    continue;
                }
                if (!builder.contains(l.from(), l.linkNature(), to)
                    && !builder.contains(to, l.linkNature().reverse(), l.from())) {
                    builder.add(l.from(), l.linkNature(), to);
                }
            }
        }
        // Return-face §m rehoming, output-only like the block above: an §m-≡ to a variable that
        // whole-object-shares with a RETURN ('l1.§m ≡ l3.§m', group {method, l3}) also holds against the
        // return's face ('l1.§m ≡ method.§m' — the view chain's §m reaches the summary endpoint). Inherently
        // statement-scoped: the return group only exists from the return statement on, and views are written
        // forward — the leak-to-earlier-views that killed the naive graph-side rehoming cannot occur here.
        if (!(variable instanceof ReturnVariable) && virtualFieldComputer != null) {
            List<Link> toAddRv = new ArrayList<>();
            for (Link l : builder.linkSet()) {
                if (l.linkNature().isIdenticalTo()
                    && l.from() instanceof FieldReference frF && Util.isVirtualModificationField(frF.fieldInfo())
                    && l.to() instanceof FieldReference frT && Util.isVirtualModificationField(frT.fieldInfo())) {
                    Variable realTo = Util.firstRealVariable(l.to());
                    for (Variable sib : followGraph.graph().allShared(realTo)) {
                        if (sib instanceof ReturnVariable rv) {
                            VirtualFieldComputer.M2 m2 = virtualFieldComputer
                                    .addModificationFieldEquivalence(Util.firstRealVariable(l.from()), rv);
                            if (m2 != null) toAddRv.add(new LinksImpl.LinkImpl(m2.m1(),
                                    LinkNatureImpl.makeIdenticalTo(null), m2.m2()));
                        }
                    }
                }
            }
            for (Link l : toAddRv) {
                boolean present = builder.linkSet().stream().anyMatch(x ->
                        x.from().equals(l.from()) && x.to().equals(l.to())
                        || x.from().equals(l.to()) && x.to().equals(l.from()));
                if (!present) builder.add(l.from(), l.linkNature(), l.to());
            }
        }
        if (Gate.isSet("BTRACE") && variable.toString().contains(Gate.get("BTRACE"))) {
            System.out.println("BTRACE stmt " + statement.source().index() + " var=" + variable
                               + " builder=" + builder.linkSet());
        }
        if (reuseCheckPrev != null) {
            reuseCheck(statement, variable, reuseCheckPrev, builder);
            reuseCheckPrev = null;
        }
        // the previous instance is shared only when the content is the same (see the build in go())
        if (assembledPrev != null && finalPrev != null && sameLinks(builder, finalPrev)) {
            reuse.untouched.put(variable, finalPrev);
        }
        if (newLinkedVariables.put(variable, builder) != null) {
            throw new UnsupportedOperationException("Each real variable must be a primary");
        }
        return toRemove;
    }

    /*
     REUSECHECK=1: a variable that would have reused its previous links is computed in full instead, and the two are
     compared; a difference is logged as 'REUSECHECK mismatch'.
     */
    static final boolean REUSE_CHECK = Gate.isSet("REUSECHECK");
    private final boolean checkReuse;
    private final java.util.function.Consumer<String> reuseMismatchSink; // Options.checkReuse; null without
    private Links reuseCheckPrev;

    private void reuseCheck(Statement statement, Variable variable, Links prev, Links.Builder full) {
        Set<Link> reused = new java.util.LinkedHashSet<>();
        prev.linkSet().forEach(reused::add);
        Set<Link> computed = new java.util.LinkedHashSet<>(full.linkSet());
        if (reused.equals(computed)) return;
        Set<Link> onlyReused = new java.util.LinkedHashSet<>(reused);
        onlyReused.removeAll(computed);
        Set<Link> onlyComputed = new java.util.LinkedHashSet<>(computed);
        onlyComputed.removeAll(reused);
        String message = (methodInfo == null ? "?" : methodInfo.fullyQualifiedName()) + " at "
                         + statement.source().index() + ": " + variable + " reused-only " + onlyReused
                         + " computed-only " + onlyComputed;
        LOGGER.warn("REUSECHECK mismatch in {}", message);
        if (reuseMismatchSink != null) reuseMismatchSink.accept(message);
    }

    /*
     Bart's ruling (a), 2026-12-13: a modification made through a downcast counts for a field only as far as its
     declared type sees it. A field declared java.lang.Object sees nothing: Object has no state to modify, so
     whatever modifies the object it holds does so after a downcast ('getDoneValue(Object obj) { ((Failure) obj)
     .newExecutionException(); }', called with 'localValue = valueField'). The field reference is unmodified at every
     statement, whether the modification arrives directly ('done(this.valueField)') or through a link
     ('local ← this.valueField'). The local, the parameter and the owner keep their own verdicts. Guava:
     AbstractFutureState.valueField, read modified in blockingGet(), was the seed that made Function.apply's
     parameter modified.
     */

    private static boolean objectField(Variable variable) {
        // the object's own field ('this.valueField'), which is what the field's verdict is read from. A field of
        // another variable ('r.object', r a parameter) stays in the summary's modified set: that is how the
        // parameter's @Modified(downcast) is recorded (TestCast)
        if (!(variable instanceof FieldReference fr) || Util.virtual(fr)
            || !fr.scopeIsThis()) return false;
        ParameterizedType pt = fr.fieldInfo().type();
        return pt != null && pt.arrays() == 0 && pt.isJavaLangObject();
    }

    /*
    The statement-local part of a non-return variable's processing: the modification verdict, the
    UNMODIFIED write, and the ⊇→~ flip collection. Runs on both the freshly assembled builder (slow path)
    and a reused one (fast path, remedy A) — every step here is idempotent on already-filtered links.
     */
    private void verdictAndFlips(Statement statement,
                                 VariableInfo vi,
                                 Variable variable,
                                 Links.Builder builder,
                                 Set<Variable> previouslyModified,
                                 Set<Variable> previouslyStructurallyModified,
                                 Map<Variable, Set<MethodInfo>> modifiedInThisEvaluation,
                                 Map<Variable, Set<MethodInfo>> structurallyModifiedInThisEvaluation,
                                 List<Link> toRemove) {
        modifiedNow = modifiedInThisEvaluation;
        structurallyModifiedNow = structurallyModifiedInThisEvaluation;
        traceLink = null;
        traceRule = null;
        boolean direct = modifiedInThisEvaluation.containsKey(variable);
        // 'modified by THIS statement's evaluation' — directly, or through a link to something modified now.
        // For previouslyModified variables only the direct check runs: the notLinked* probes (and
        // notLinkedToModified's completion side effect) stay short-circuited exactly as before.
        boolean modifiedInEval =
                !modifiedInThisEvaluation.isEmpty()
                && !assignedInThisStatement(statement, vi)
                && (modifiedInThisEvaluation.containsKey(variable)
                    || !previouslyModified.contains(variable)
                       // all the §m links
                       && (!notLinkedToModifiedVirtualModification(variable, modifiedInThisEvaluation)
                           // and other links such as ≺ IS_FIELD_OF
                           || !notLinkedToModified(builder, modifiedInThisEvaluation)));
        if (modifiedInEval && !direct && !Util.NO_VARIABLE_CAUSES) {
            linkedCauses.put(variable, causesThroughLinks(variable, builder, modifiedInThisEvaluation));
        } else if (!NO_PREVIOUS_CAUSES && !Util.NO_VARIABLE_CAUSES && !direct && !modifiedInThisEvaluation.isEmpty()
                   && previouslyModified.contains(variable) && !assignedInThisStatement(statement, vi)
                   && (!notLinkedToModifiedVirtualModification(variable, modifiedInThisEvaluation)
                       || !notLinkedToModified(builder, modifiedInThisEvaluation))) {
            // a variable modified before is modified again through a link: its causes are recorded all the same, the
            // verdict does not change. 'b.maybeSet(c, ..); b.add("x")' on a copy sharing this.box's list: this.box
            // was marked at maybeSet (≈), and List.add, the cause through 'b.l.§m ≡ this.box.l.§m', went unrecorded
            Set<MethodInfo> c = causesThroughLinks(variable, builder, modifiedInThisEvaluation);
            c.remove(methodInfo);
            if (!c.isEmpty()) linkedCauses.merge(variable, c, (x, y) -> {
                Set<MethodInfo> u = new HashSet<>(x);
                u.addAll(y);
                return u;
            });
        }
        // #351: only the verdict: the links of this variable are those of the object that it holds now
        Set<MethodInfo> storedBefore = storedBeforeNow.get(variable);
        if (storedBefore != null && !Util.NO_VARIABLE_CAUSES) {
            linkedCauses.merge(variable, storedBefore.isEmpty() ? Set.of(methodInfo) : storedBefore,
                    WriteLinksAndModification::union);
        }
        boolean unmodified =
                variable.isIgnoreModifications()
                || objectField(variable)
                ||
                !previouslyModified.contains(variable) && !modifiedInEval && storedBefore == null;
        // #25: the structural twin, the same decision over the structural view of the evaluation and without the
        // element link (∋): a variable linked to a modified one only as the container of that element is modified in
        // its hidden content, not itself. Never false where unmodified is true.
        boolean structurallyModifiedInEval = !unmodified
                && !structurallyModifiedInThisEvaluation.isEmpty()
                && !assignedInThisStatement(statement, vi)
                && (structurallyModifiedInThisEvaluation.containsKey(variable)
                    || !notLinkedToModifiedVirtualModification(variable, structurallyModifiedInThisEvaluation)
                    || !notLinkedToModified(builder, structurallyModifiedInThisEvaluation, true));
        boolean structurallyUnmodified = unmodified
                || !previouslyStructurallyModified.contains(variable) && !structurallyModifiedInEval
                   && !storedBeforeStructurally.contains(variable);
        if (RESPELL_SCOPE && !unmodified && modifiedInEval) {
            for (Variable r : scopeRespellings(variable)) {
                respelledModified.add(r);
                if (structurallyModifiedInEval) respelledStructural.add(r);
            }
        }
        if (MOD_TRACE != null && variable.fullyQualifiedName().contains(MOD_TRACE)
            && (modifiedInEval || structurallyModifiedInEval || previouslyModified.contains(variable))) {
            System.out.println("MODTRACE " + statement.source().compact2() + " " + variable
                               + " modifiedInEval=" + modifiedInEval + " structural=" + structurallyModifiedInEval
                               + " previously=" + previouslyModified.contains(variable)
                               + " direct=" + modifiedInThisEvaluation.containsKey(variable)
                               + " viaLink=" + traceLink + " rule=" + traceRule
                               + " links=" + builder.build());
        }
        builder.removeIf(WriteLinksAndModification::notInLinkedVariables);

        if (variable instanceof This) {
            // only keep direct links for "this", the others are replicated in its fields
            builder.removeIf(l -> !(l.from() instanceof This));
        }
        Value.Bool newValue = ValueImpl.BoolImpl.from(unmodified);
        TolerantWrite.setAllowControlledOverwrite(vi.analysis(), UNMODIFIED_VARIABLE, newValue, variable);
        TolerantWrite.setAllowControlledOverwrite(vi.analysis(), STRUCTURALLY_UNMODIFIED_VARIABLE,
                ValueImpl.BoolImpl.from(structurallyUnmodified), variable);

        // The ⊇→~ rewrite runs at the statement where the modification OCCURS. With the persistent graph the
        // rewrite survives into later statements by itself; re-flipping on previouslyModified (the old
        // engine's behavior, needed there because its per-statement graph rebuild resurrected ⊆/⊇) would
        // permanently destroy containment knowledge that this evaluation did not invalidate.
        // #133: only a STRUCTURAL modification can change which elements a container holds; one of its hidden content
        // only (its elements modified, the deep-only verdict) leaves ⊆/⊇ true. Flipping on it made a varargs summary
        // 'rv.l.§$ss ⊆ 0:xs.§$ss' read '~' once a later round marked xs deep-modified, which lost the per-element
        // links at the call site and with them the modification that had marked xs (a period-2 MODREACH cycle,
        // timefold's AbstractConstraintStreamTest.assertMatch).
        boolean flipTrigger = structurallyModifiedInEval;
        if (!unmodified && flipTrigger) {
            // ⊆, ⊇ become ~ after a modification
            builder.linkSet().forEach(link -> {
                if (link.linkNature() == IS_SUBSET_OF || link.linkNature() == IS_SUPERSET_OF) {
                    if (Gate.isSet("FLIPTRACE")) {
                        System.out.println("FLIPTRACE owner=" + variable + " link=" + link
                                           + " builder=" + builder.linkSet());
                    }
                    toRemove.add(link);
                    toRemove.add(new LinksImpl.LinkImpl(link.to(), link.linkNature().reverse(), link.from()));
                }
            });
        }
    }

    /*
     #218 plan (a), a holder in a holder: 'Outer o = new Outer(new Box(a)); o.box.add("x")'. The constructor's
     summary is applied to the call's temporary ('$__c0', the new object), so the argument's link reads
     '0:a → $__c0.box.lines'. The temporary is in a group with 'o', but a link into it is dropped from what is
     written (notInLinkedVariables), and the modification decision before that compares '$__c0.box.lines' with the
     modified 'o.box.lines': 'a' lost its link at the statement that built the holder and read unmodified at the
     one that modified it. One level deep the group's expansion gives the member's spelling ('b.lines'); two levels
     deep nothing did. A link into a field of a temporary is spelled as well on each real member of the
     temporary's group, before the decision. Gate NORESPELLTEMP.
     */
    private static final boolean NO_RESPELL_TEMP = Gate.isSet("NORESPELLTEMP");

    private static String linkKey(Link l) {
        return l.from().fullyQualifiedName() + " " + l.linkNature() + " " + l.to().fullyQualifiedName();
    }

    private List<Link> respellTemporaries(Variable variable, Links.Builder builder) {
        if (NO_RESPELL_TEMP) return List.of();
        List<Link> added = new ArrayList<>();
        for (Link l : builder.linkSet()) {
            if (!(Util.primary(l.to()) instanceof IntermediateVariable iv) || l.to().equals(iv)) continue;
            Set<Variable> spellings = new LinkedHashSet<>();
            realSpellings(l.to(), 3, spellings, new HashSet<>());
            for (Variable to : spellings) {
                if (to.equals(variable) || Util.scopeVariables(to).contains(variable)) continue;
                if (!builder.contains(l.from(), l.linkNature(), to)) {
                    added.add(new LinksImpl.LinkImpl(l.from(), l.linkNature(), to));
                }
            }
        }
        added.forEach(l -> builder.add(l.from(), l.linkNature(), l.to()));
        return added;
    }

    /*
     The spellings of a face of a temporary on real variables: through a member of the temporary's group, and when
     that member is itself rooted at a temporary, on through that one's group. An array initializer holds a chain of
     two: '{ new Box(a) }' fills slot 0 of its own temporary array ('$__c4[0] ← $__c5', the new Box), and that array is
     assigned to 'arr'; '$__c5.lines' is 'arr[0].lines'.
     */
    /*
     Bounded: a builder chain puts all its temporaries in one group ('return this'), and walking every member at every
     level was cubic in the chain's length per link (TestBuilderChainBench ran for hours). Each temporary is walked
     once per spelling (visited), its members are listed once per write-out (membersOfTemporary), and a link gets
     at most MAX_SPELLINGS real spellings.
     */
    private static final int MAX_SPELLINGS = 16;
    private final Map<IntermediateVariable, List<Variable>> membersOfTemporary = new HashMap<>();

    private void realSpellings(Variable v, int depth, Set<Variable> out, Set<IntermediateVariable> visited) {
        if (out.size() >= MAX_SPELLINGS) return;
        if (!(Util.primary(v) instanceof IntermediateVariable iv)) {
            out.add(v);
            return;
        }
        if (depth == 0 || v.equals(iv) || !visited.add(iv)) return;
        List<Variable> members = membersOfTemporary.computeIfAbsent(iv, t -> followGraph.graph().allShared(t).stream()
                .filter(m -> !m.equals(t) && !(m instanceof SharedVariable)
                             && m.parameterizedType().equals(t.parameterizedType()))
                .toList());
        // real members first: they end the walk; temporaries only while no real spelling was found
        for (Variable member : members) {
            if (Util.primary(member) instanceof IntermediateVariable) continue;
            Variable to = reroot(v, iv, member);
            if (to != null) realSpellings(to, depth - 1, out, visited);
            if (out.size() >= MAX_SPELLINGS) return;
        }
        // a temporary that is itself a member is the same object under another name, and its real members are this
        // group's (groups are transitive): nothing new. Only one rooted at another temporary through a slot or a field
        // ('$__c4[0]', the array initializer) leads on
        for (Variable member : members) {
            if (!(Util.primary(member) instanceof IntermediateVariable) || member instanceof IntermediateVariable) continue;
            Variable to = reroot(v, iv, member);
            if (to != null) realSpellings(to, depth - 1, out, visited);
            if (out.size() >= MAX_SPELLINGS) return;
        }
    }

    /*
     #218 plan (a), a holder in a holder put in a local first: 'Box b = new Box(a); Outer o = new Outer(b); o.add("x")'.
     'b' and 'o.box' are one group, a's link reads '0:a → b.lines', and the call modifies 'o.box.lines': the same
     object, spelled through another member of the group. The decision looks the field up under each such spelling
     too (a field of a scope that is in a group, re-rooted on the group's other real members). Gate NORESPELLTEMP.
     */
    private Set<MethodInfo> modifiedAsGroupSibling(Variable v, Map<Variable, Set<MethodInfo>> modified) {
        if (NO_RESPELL_TEMP || modified.isEmpty() || !(v instanceof FieldReference || v instanceof DependentVariable)) {
            return null;
        }
        if (NO_SIBLING_FILTER) return modifiedAsGroupSibling(v, modified, null);
        List<Variable> candidates = sameLastStep(modified).get(lastStep(v));
        Set<MethodInfo> causes = candidates == null ? null : modifiedAsGroupSibling(v, modified, candidates);
        if (SIBLING_CHECK && !Objects.equals(causes, modifiedAsGroupSibling(v, modified, null))) {
            throw new IllegalStateException("SIBLINGCHECK " + v + " in " + methodInfo + ": " + candidates);
        }
        return causes;
    }

    private Set<MethodInfo> modifiedAsGroupSibling(Variable v, Map<Variable, Set<MethodInfo>> modified,
                                                   List<Variable> candidates) {
        for (Variable scope : Util.scopeVariables(v)) {
            Set<Variable> bases = candidates == null ? null : bases(v, scope, candidates);
            if (bases != null && bases.isEmpty()) continue;
            for (Variable member : followGraph.graph().allShared(scope)) {
                if (bases != null && !(member instanceof This) && !bases.contains(member)) continue;
                if (member.equals(scope) || member instanceof SharedVariable
                    || Util.primary(member) instanceof IntermediateVariable) continue;
                Variable respelled = reroot(v, scope, member);
                if (respelled == null) continue;
                Set<MethodInfo> causes = modified.get(respelled);
                if (causes != null) return causes;
            }
        }
        return null;
    }

    /*
     CodeLaser/maddi-mod#285: a group can have hundreds of members, few variables are modified, and spelling 'v' through a
     member makes new variables with their names. So the other way round: only the members that a modified variable has in
     the place of 'scope', going down the same fields and indices, are tried. A field of 'this' is named without its scope,
     whichever 'this' it is: those members are always tried. Gate NOSIBLINGFILTER; SIBLINGCHECK=1 compares the two.
     */
    private static final boolean NO_SIBLING_FILTER = Gate.isSet("NOSIBLINGFILTER");
    private static final boolean SIBLING_CHECK = Gate.isSet("SIBLINGCHECK");

    private record SameLastStep(int size, Map<String, List<Variable>> variables) {
    }

    // per map of modified variables of this statement; variables are only ever added to those
    private final Map<Map<Variable, Set<MethodInfo>>, SameLastStep> sameLastStep = new IdentityHashMap<>();

    private Map<String, List<Variable>> sameLastStep(Map<Variable, Set<MethodInfo>> modified) {
        SameLastStep known = sameLastStep.get(modified);
        if (known == null || known.size != modified.size()) {
            Map<String, List<Variable>> variables = new HashMap<>();
            for (Variable m : modified.keySet()) {
                String step = lastStep(m);
                if (step != null) variables.computeIfAbsent(step, _ -> new ArrayList<>()).add(m);
            }
            known = new SameLastStep(modified.size(), variables);
            sameLastStep.put(modified, known);
        }
        return known.variables;
    }

    private static String lastStep(Variable v) {
        if (v instanceof FieldReference fr) return fr.fieldInfo().name();
        return v instanceof DependentVariable ? "[]" : null;
    }

    private static Variable scopeOrArray(Variable v) {
        if (v instanceof FieldReference fr) return fr.scopeVariable();
        return v instanceof DependentVariable dv ? dv.arrayVariable() : null;
    }

    // what the candidates have in the place of 'scope' in 'v'
    private static Set<Variable> bases(Variable v, Variable scope, List<Variable> candidates) {
        Set<Variable> bases = new HashSet<>();
        for (Variable candidate : candidates) {
            Variable walk = v;
            Variable base = candidate;
            while (walk != null && base != null && !walk.equals(scope)) {
                base = Objects.equals(lastStep(walk), lastStep(base)) ? scopeOrArray(base) : null;
                walk = scopeOrArray(walk);
            }
            if (walk != null && base != null) bases.add(base);
        }
        return bases;
    }

    private Variable reroot(Variable v, Variable root, Variable member) {
        if (v.equals(root)) return member;
        if (v instanceof FieldReference fr && fr.scopeVariable() != null) {
            Variable scope = reroot(fr.scopeVariable(), root, member);
            return scope == null ? null : runtime.newFieldReference(fr.fieldInfo(), runtime.newVariableExpression(scope),
                    fr.parameterizedType());
        }
        if (v instanceof DependentVariable dv && dv.arrayVariable() != null) {
            Variable array = reroot(dv.arrayVariable(), root, member);
            return array == null ? null : runtime.newDependentVariable(runtime.newVariableExpression(array),
                    dv.indexExpression(), dv.parameterizedType());
        }
        return null;
    }

    private static boolean notInLinkedVariables(Link l) {
        return Util.lvPrimaryOrNull(l.to()) instanceof IntermediateVariable
               || l.to() instanceof MarkerVariable mv && mv.isConstant()
                  && !(l.linkNature().equals(IS_ASSIGNED_FROM) || l.linkNature().equals(CONTAINS_AS_MEMBER))
               || l.from() instanceof MarkerVariable mvf && mvf.isConstant()
                  && !(l.linkNature().equals(IS_ASSIGNED_TO) || l.linkNature().equals(IS_ELEMENT_OF));
    }

    // remove any coarse scope-up link that a finer link in the same builder makes redundant (mirrors the
    // redundantFromUp/redundantToUp/redundantUp suppression in FollowGraph, but applied across builders): drop
    // 'coarse' when some 'fine' link has coarse.from/​to in its from/to scope and coarse's nature among fine's
    // scope-up natures (e.g. 'copy ≈ 0:pair' given 'copy.f ← 0:pair.f').
    /*
     Links enter the assembled builder from several paths (FollowGraph, the shared-variable reconstruct, the §m
     folds, rep expansion); FollowGraph's reverse-block only sees its own emissions. Remove exact duplicates and,
     for a pair present in BOTH directions ('b.variables[0] ∈ b.variables' and 'b.variables ∋ b.variables[0]'),
     keep the link keyed on the DEEPER from-side — FollowGraph's parts-first fromList convention ('∈' keyed on
     the element wins over '∋' keyed on the container; 's.r.j → s.k' wins over 's.k ← s.r.j'). Survivors keep
     their insertion order (output order is asserted by the tests).
     */
    // key by the Variable OBJECTS (fqn-based equality), not their printed form: the previous string key
    // concatenated the variables, and Variable.toString runs the full CST printer — 22.6% of the fernflower
    // run's CPU was inside dedupReversePairs building these keys (async-profiler round 1). The nature stays
    // keyed on its symbol so pass-variants compare exactly as the old string key did.
    private record LinkKey(Variable from, String nature, Variable to) {
    }

    private static final String RV_TRACE = Gate.get("RVTRACE");
    private static final String WRITE_TRACE = Gate.get("WRITETRACE");

    private static String describe(Variable v) {
        if (v instanceof FieldReference fr) {
            return v + " {" + v.getClass().getSimpleName() + " field " + fr.fieldInfo().fullyQualifiedName() + "@"
                   + System.identityHashCode(fr.fieldInfo()) + " type " + fr.parameterizedType() + " scope "
                   + (fr.scopeVariable() == null ? "-" : describe(fr.scopeVariable())) + "}";
        }
        return v + " {" + v.getClass().getSimpleName() + " type " + v.parameterizedType() + "}";
    }

    private static boolean rvTrace(ReturnVariable rv) {
        return RV_TRACE != null && ("1".equals(RV_TRACE) || rv.methodInfo().fullyQualifiedName().contains(RV_TRACE));
    }

    private void dedupReversePairs(Links.Builder builder) {
        List<Link> links = new ArrayList<>(builder.linkSet());
        // removals tracked BY INDEX: Link is a record with value equality, so equal duplicates would otherwise
        // all be swept by one removal (that bug dropped both ∈ copies while keeping the ∋)
        boolean[] removed = new boolean[links.size()];
        Set<LinkKey> seen = new HashSet<>();
        LinkKey[] keys = new LinkKey[links.size()];
        for (int i = 0; i < links.size(); i++) {
            Link link = links.get(i);
            LinkKey key = new LinkKey(link.from(), link.linkNature().toString(), link.to());
            keys[i] = key;
            if (!seen.add(key)) removed[i] = true; // exact duplicate: keep the first
        }
        // reverse-pair detection via a key index: the reverse-pair predicate is exactly "key(j) == revKey(i)"
        // (pass 1 above already relies on the same keyed identity), so only true candidates are
        // visited, in the same ascending index order as the former all-pairs scan — which was O(n^2) in
        // Variable.equals and the analysis-wide hot spot after the RedundantLinks fix (fernflower reorderIf).
        Map<LinkKey, List<Integer>> byKey = new HashMap<>();
        for (int i = 0; i < links.size(); i++) {
            if (!removed[i]) byKey.computeIfAbsent(keys[i], _ -> new ArrayList<>()).add(i);
        }
        for (int i = 0; i < links.size(); i++) {
            if (removed[i]) continue;
            Link a = links.get(i);
            LinkKey revKey = new LinkKey(a.to(), a.linkNature().reverse().toString(), a.from());
            List<Integer> candidates = byKey.get(revKey);
            if (candidates == null) continue;
            for (int j : candidates) {
                if (j <= i || removed[j]) continue;
                Link b = links.get(j);
                if (depth(a.from()) >= depth(b.from())) removed[j] = true;
                else removed[i] = true;
            }
        }
        boolean any = false;
        for (boolean r : removed) any |= r;
        if (any) {
            builder.removeIf(_ -> true);
            for (int i = 0; i < links.size(); i++) {
                if (!removed[i]) {
                    Link link = links.get(i);
                    // with its flags: one duplicate made every link of the variable a direct one, and nullability
                    // reads a direct 'queue[i] → m.f' as a flow (TestWholeObjectNull; CodeLaser/maddi-mod#289)
                    builder.add(link.from(), link.linkNature(), link.to(), link.mediated(), link.derived());
                }
            }
        }
    }

    // structural depth of a variable's access chain: b=0, b.variables=1, b.variables[0]=2
    private static int depth(Variable v) {
        if (v instanceof FieldReference fr && fr.scopeVariable() != null) return 1 + depth(fr.scopeVariable());
        if (v instanceof DependentVariable dv && dv.arrayVariable() != null) {
            return 1 + depth(dv.arrayVariable());
        }
        return 0;
    }

    /*
     EXPERIMENT (CodeLaser/maddi-mod#158), gate RVCOMPLETE (presence): no scope-up suppression on a return variable, the
     summary keeps the complete set. Which coarser links a finer one stands in for is not a monotone function of the
     set: one more fact changes it, and when the summary's export then removes the finer link, nothing is left of
     either. Two methods that wrap and unwrap each other's result then never write the same summary twice
     (TestWrapUnwrapRing; Guava's TypeResolver; convergence-in-call-cycles.adoc).
     */
    private static final boolean RV_COMPLETE = Gate.isSet("RVCOMPLETE");
    private static final boolean SUPPRESS_BY_PAIR = Gate.isSet("SUPPRESSBYPAIR");

    private void suppressRedundantScopeUps(Links.Builder builder) {
        List<Link> links = new ArrayList<>(builder.linkSet());
        /*
        Semantically identical to the former all-pairs scan, which cost n^2 pairs x up to 4 scope-chain
        walks each — a single guava method sat here for minutes (first-contact stall at 'Done 7863').
        A variable's scope chain never contains the variable itself, so the former fine.equals(coarse)
        guard was vacuous and the removal set is order-independent: build, once per 'fine' link, the
        scope-up (from,to) pair -> suppressed-natures maps, then drop every 'coarse' link whose
        endpoints + nature hit one of them.
         */
        record VPair(Variable from, Variable to) {
        }
        Map<VPair, Set<LinkNature>> fromUp = new HashMap<>();
        Map<VPair, Set<LinkNature>> toUp = new HashMap<>();
        Map<VPair, Set<LinkNature>> bothUp = new HashMap<>();
        for (Link fine : links) {
            Set<Variable> svFrom = Util.scopeVariables(fine.from());
            Set<Variable> svTo = Util.scopeVariables(fine.to());
            var rFrom = fine.linkNature().redundantFromUp();
            var rTo = fine.linkNature().redundantToUp();
            var rBoth = fine.linkNature().redundantUp();
            if (!rFrom.isEmpty()) {
                for (Variable sf : svFrom) {
                    fromUp.computeIfAbsent(new VPair(sf, fine.to()), _ -> new HashSet<>()).addAll(rFrom);
                }
            }
            if (!rTo.isEmpty()) {
                for (Variable st : svTo) {
                    toUp.computeIfAbsent(new VPair(fine.from(), st), _ -> new HashSet<>()).addAll(rTo);
                }
            }
            if (!rBoth.isEmpty()) {
                for (Variable sf : svFrom) {
                    for (Variable st : svTo) {
                        bothUp.computeIfAbsent(new VPair(sf, st), _ -> new HashSet<>()).addAll(rBoth);
                    }
                }
            }
        }
        List<Link> toRemove = new ArrayList<>();
        for (Link coarse : links) {
            VPair key = new VPair(coarse.from(), coarse.to());
            var f = fromUp.get(key);
            var t = toUp.get(key);
            var b = bothUp.get(key);
            if (f != null && f.contains(coarse.linkNature())
                || t != null && t.contains(coarse.linkNature())
                || b != null && b.contains(coarse.linkNature())) {
                toRemove.add(coarse);
            }
        }
        if (toRemove.isEmpty()) return;
        // by identity: two links are equal when their ends are (LinksImpl.LinkImpl.equals), so 'contains' took the
        // assignment 'find1 ← 0:n' along with the coarser 'find1 ≺ 0:n' that 'find1 ← 0:n.first' stands in for
        // (gate SUPPRESSBYPAIR: as before)
        if (SUPPRESS_BY_PAIR) {
            builder.removeIf(toRemove::contains);
        } else {
            Set<Link> identity = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            identity.addAll(toRemove);
            builder.removeIf(identity::contains);
        }
    }

    private void handleReturnVariable(ReturnVariable rv, Links.Builder builder) {
        // replace all intermediates by a marker; don't worry about duplicate makers for now
        // don't bother with modifications; not relevant.
        // side-band fresh-object fact: 'return new URL(...)' whose reduced intermediate never entered the
        // graph (LinkGraph.reduceLinks) — the marker must still appear
        boolean needMarker = followGraph.graph().isFreshObjectReturn(rv);
        List<Link> newLinks = new ArrayList<>();
        for (Link link : builder) {
            if (link.linkNature().isIdenticalToOrAssignedFromTo()
                && link.to() instanceof IntermediateVariable iv && iv.isNewObject()) {
                needMarker = true;
            } else if (LinkVariable.acceptForLinkedVariables(link.from())
                       && LinkVariable.acceptForLinkedVariables(link.to())) {
                newLinks.add(link);
            }
        }
        if (needMarker) {
            Variable marker = MarkerVariable.someValue(runtime, rv.methodInfo().returnType());
            newLinks.addFirst(new LinksImpl.LinkImpl(rv, IS_ASSIGNED_FROM, marker));
        }
        builder.replaceAll(newLinks);
    }

    /*
    Whole-return §m companions from content-flow links: the old engine's summaries carried directional §m links on the return that the
    reconstructed fold does not produce, because whole-return endpoints are excluded from the assignment-§m
    companions (FollowGraph's convention). Two shapes, both consumption-aware (the return builder never feeds
    this method's own modification verdicts — returns skip the unmodified branch entirely):
    1. 'method.§X ⊆ S.§Y' (the return's content comes from S's content) ⟹ 'method.§m ← S.§m': modifying S's
       content reaches the returned value. TestStaticValuesRecord test4c: 'method.§$s ⊆ 1:rr.§$s' gives
       'method.§m ← 1:rr.§m'.
    2. double-∩ 'method ∩ Y.§X' AND 'method.§X' ∩ Y': the returned value and Y may be the same object cluster
       (each sits in the other's content web) ⟹ 'method.§m ≡ Y.§m'. TestStaticValuesRecord test4b:
       'method ∩ 0:in.§$s' + 'method.§$s ∩ 0:in' give 'method.§m ≡ 0:in.§m'.
    3. 'method ← Y' across a change of static type (a downcast: 'return (StringBuilder) o') ⟹
       'method.§m ≡ Y.§m', by the one-runtime-object semantics of addModificationFieldEquivalence (either type
       mutable). A pattern binding got it already, but only because a return inside a block is rebuilt through
       the shared-variable reconstruct, which carries the binding's §m: 'if (o instanceof StringBuilder s) return
       s' summarised with it, 'return (StringBuilder) o' and 'x = (StringBuilder) o; return x' without, so a caller
       modifying the result did not modify o (CodeLaser/maddi#95; every Kotlin smart cast is such a cast since CodeLaser/maddi#67). A
       same-type return ('return sb') is left alone: its ← already denotes the object and its modification area.
     */
    private void returnSideModificationCompanions(ReturnVariable rv, Links.Builder builder) {
        if (virtualFieldComputer == null) return;
        List<Link> links = new ArrayList<>(builder.linkSet());
        List<Link> toAdd = new ArrayList<>();
        for (Link link : links) {
            Variable from = link.from(), to = link.to();
            if (link.linkNature() == IS_SUBSET_OF
                && Util.virtual(from) && rv.equals(Util.firstRealVariable(from))
                && Util.virtual(to) && to instanceof FieldReference frTo
                && !Util.isVirtualModificationField(frTo.fieldInfo())
                && !(from instanceof FieldReference frFrom && Util.isVirtualModificationField(frFrom.fieldInfo()))) {
                Variable realTo = Util.firstRealVariable(to);
                if (!rv.equals(realTo) && LinkVariable.acceptForLinkedVariables(realTo)
                    && !(realTo instanceof MarkerVariable)) {
                    VirtualFieldComputer.M2 m2 = virtualFieldComputer.addModificationFieldEquivalence(rv, realTo);
                    if (m2 != null && validCompanionFace(m2.m1()) && validCompanionFace(m2.m2())) {
                        toAdd.add(new LinksImpl.LinkImpl(m2.m1(), IS_ASSIGNED_FROM, m2.m2()));
                    }
                }
            }
            if (link.linkNature() == IS_ASSIGNED_FROM
                && rv.equals(from) && !Util.virtual(to)
                && LinkVariable.acceptForLinkedVariables(to) && !(to instanceof MarkerVariable)
                && !to.parameterizedType().equals(rv.parameterizedType())) {
                VirtualFieldComputer.M2 m2 = virtualFieldComputer.addModificationFieldEquivalence(rv, to);
                if (m2 != null && validCompanionFace(m2.m1()) && validCompanionFace(m2.m2())) {
                    toAdd.add(new LinksImpl.LinkImpl(m2.m1(), LinkNatureImpl.makeIdenticalTo(null), m2.m2()));
                }
            }
            if (link.linkNature() == OBJECT_GRAPH_OVERLAPS
                && rv.equals(from) && Util.virtual(to)) {
                Variable realTo = Util.firstRealVariable(to);
                if (!rv.equals(realTo) && LinkVariable.acceptForLinkedVariables(realTo)
                    && !(realTo instanceof MarkerVariable)
                    // the mirror direction: some content face of the return overlaps Y itself
                    && links.stream().anyMatch(l2 -> l2.linkNature() == OBJECT_GRAPH_OVERLAPS
                                                     && realTo.equals(l2.to())
                                                     && Util.virtual(l2.from())
                                                     && rv.equals(Util.firstRealVariable(l2.from())))) {
                    VirtualFieldComputer.M2 m2 = virtualFieldComputer.addModificationFieldEquivalence(rv, realTo);
                    LinkNature id = LinkNatureImpl.makeIdenticalTo(null);
                    if (m2 != null && validCompanionFace(m2.m1()) && validCompanionFace(m2.m2())) {
                        toAdd.add(new LinksImpl.LinkImpl(m2.m1(), id, m2.m2()));
                    }
                }
            }
        }
        for (Link l : toAdd) {
            // any existing §m link between the same pair subsumes the companion (an assignment's ≡ makes ← redundant)
            boolean present = builder.linkSet().stream().anyMatch(x ->
                    x.from().equals(l.from()) && x.to().equals(l.to())
                    || x.from().equals(l.to()) && x.to().equals(l.from()));
            if (!present) {
                builder.add(l.from(), l.linkNature(), l.to());
            }
        }
    }

    // mirrors LinkImpl's doNotStackMOnTopOfVirtualField invariant: on real-world deep-generic shapes (timefold
    // bavet lambdas), addModificationFieldEquivalence can produce a §m face whose scope is itself a virtual
    // field; such a companion is not representable as a Link -- skip it instead of tripping the constructor assert
    private static boolean validCompanionFace(Variable v) {
        return !(v instanceof FieldReference fr && Util.isVirtualModificationField(fr.fieldInfo())
                 && fr.scopeVariable() instanceof FieldReference fr2 && Util.virtual(fr2.fieldInfo()));
    }

    // mirrors the internal-reference filter in FollowGraph.followGraph: a link between two variables sharing the
    // same primary, where one is (part of) the primary itself, is an internal self-reference and not emitted.
    private record Assembly(Links.Builder builder1, Links.Builder builder2, Links.Builder builder, int afterExpansion) {
    }

    /*
     The graph-reading half of the assembly runs on ids, in the core (IdAssembly): default since 12-22, opt-out
     NOIDASSEMBLE for the original below, on variables. ASSEMBLYCHECK: both (with the opt-out, the original's result
     is used), and every difference in the links, their flags or their order is printed (the first 50) and counted (at exit).
     */
    private static final boolean ID_ASSEMBLE = !Gate.isSet("NOIDASSEMBLE");
    private static final boolean ASSEMBLY_CHECK = Gate.isSet("ASSEMBLYCHECK");
    private static final java.util.concurrent.atomic.AtomicLong ASSEMBLY_CHECKED = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong ASSEMBLY_DIFFER = new java.util.concurrent.atomic.AtomicLong();

    static {
        if (ASSEMBLY_CHECK) {
            java.lang.Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println(
                    "ASSEMBLYCHECK assemblies " + ASSEMBLY_CHECKED.get() + ", differ " + ASSEMBLY_DIFFER.get())));
        }
    }

    private Assembly assemble(Variable variable, Set<SharedVariable> detachedReps) {
        if (!ID_ASSEMBLE && !ASSEMBLY_CHECK) return assembleOnVariables(variable, detachedReps);
        Graph graph = followGraph.graph();
        // ASSEMBLYCHECK=javafirst: the Java original first (reading the group edges marks their mirrors direct, so
        // the one that runs second sees the first one's marks)
        Assembly javaFirst = ASSEMBLY_CHECK && "javafirst".equals(Gate.get("ASSEMBLYCHECK"))
                ? assembleOnVariables(variable, detachedReps) : null;
        IdAssembly.Assembled core;
        try {
            core = graph.assembleOnIds(variable, virtualFieldComputer != null,
                    LINK_VOLUME_CEILING);
        } catch (IdAssembly.LinkVolumeExceeded e) {
            LOGGER.info("LINKVOLUME {} links writing {}, in the expansion: followed {}", e.size,
                    nameForLog(variable), e.followed);
            throw new DegradedAnalysisException(DegradedAnalysisException.Reason.LINK_VOLUME);
        }
        Links.Builder followed = graph.linksBuilder(core.followed());
        Assembly onIds = new Assembly(followed, followed, graph.linksBuilder(core.links()), core.afterExpansion());
        if (!ASSEMBLY_CHECK) return onIds;
        Assembly java = javaFirst != null ? javaFirst : assembleOnVariables(variable, detachedReps);
        ASSEMBLY_CHECKED.incrementAndGet();
        List<String> j = new ArrayList<>();
        for (Link l : java.builder().linkSet()) {
            j.add(graph.vertexIds().id(l.from()) + " " + l.linkNature() + " " + graph.vertexIds().id(l.to())
                  + (l.mediated() ? " M" : "") + (l.derived() ? " D" : ""));
        }
        List<String> c = core.links().links().stream().map(l -> l.from() + " " + l.linkNature() + " " + l.to()
                + (l.mediated() ? " M" : "") + (l.derived() ? " D" : "")).toList();
        if ((!j.equals(c) || java.afterExpansion() != core.afterExpansion())
            && ASSEMBLY_DIFFER.incrementAndGet() <= FollowGraph.CHECK_PRINT) {
            System.out.println("ASSEMBLYCHECK " + variable + " after expansion " + java.afterExpansion() + " / "
                               + core.afterExpansion() + "\n  java " + j + " " + java.builder().linkSet()
                               + "\n  core " + c + " " + onIds.builder().linkSet()
                               + graph.describeAssemblyDifference(java.builder().linkSet(), core.links()));
        }
        return ID_ASSEMBLE ? onIds : java;
    }

    private Assembly assembleOnVariables(Variable variable, Set<SharedVariable> detachedReps) {
        Links.Builder builder2;
        Links.Builder builder;
        // step one, multiple real variables map onto a single shared variable
        Variable toFollow = followGraph.graph().translateForward(variable);
        Links.Builder builder1 = followGraph.followGraph(virtualFieldComputer, toFollow);
        if (toFollow != variable) {
            builder2 = new LinksImpl.Builder(variable);
            // A pure assignment source (a value that flows INTO the collapsed variable, e.g. 'alternative' in
            // 'x ← alternative') must not inherit the rep's incoming edges: 'rep ← optional.§x' belongs to the
            // recipient x (and whatever x flows into), not to the source. Attributing it would produce the spurious
            // 'alternative ← optional.§x'. So drop the rep's incoming-assignment edges when rehoming onto a source.
            boolean pureSource = followGraph.graph().isPureAssignmentSource(variable);
            builder1.linkSet().forEach(link -> {
                if (pureSource && link.linkNature().isAssignedFrom() && link.from().equals(toFollow)) return;
                VariableTranslationMap vtm = new VariableTranslationMap(runtime);
                vtm.put(toFollow, variable);
                Link translated = link.translateFrom(vtm);
                builder2.add(translated.from(), translated.linkNature(), translated.to(), translated.mediated());
            });
        } else {
            builder2 = builder1;
        }
        /*
         A variable a join evicted from its groups (IdSharedVariables.planJoin: its alternatives disagreed on its
         group) no longer reaches the facts on those groups' reps through translateForward, but in the alternative
         it came from it held that value. It gets the reps' facts, translated onto itself -- what membership gave
         it, without the identity with the other members. The plain join edge 'x ← rep' does not carry them: the
         engine derives no composite TARGETING a return value (a return evicted by a loop join lost 'm ∈ 0:g[0]').
         */
        for (SharedVariable rep : detachedReps) {
            Links.Builder repLinks = followGraph.followGraph(virtualFieldComputer, rep);
            VariableTranslationMap repToVariable = new VariableTranslationMap(runtime);
            repToVariable.put(rep, variable);
            for (Link link : repLinks.linkSet()) {
                Link translated = link.translateFrom(repToVariable);
                if (translated.to().equals(variable) || translated.to().equals(translated.from())) continue;
                // the rep's facts are the union over the alternatives; one that lands on the variable's own
                // field path ('rv → rv.delegate' from 'rv.delegate ← rep' in the OTHER branch) describes no
                // execution and seeds unbounded growth (see LinkComputerImpl's engine filter)
                if (isInternalSelfFieldLink(translated.from(), translated.to())) continue;
                if (!builder2.contains(translated.from(), translated.linkNature(), translated.to())) {
                    builder2.add(translated.from(), translated.linkNature(), translated.to(), translated.mediated());
                }
            }
        }

        builder = new LinksImpl.Builder(builder2.primary());
        // components of the variable can also be part of the shared variables...
        for (Link link : builder2.linkSet()) {
            // Directionality: on an assignment edge the recipient side (the 'from' of ←, the 'to' of →) must expand
            // only to recipient members of the rep, not to a pure source. 'optional.§x → rep' ({x, alternative})
            // means optional.§x flowed into x, not into the source 'alternative'; expanding to 'alternative' would
            // produce the spurious 'optional.§x → alternative'.
            boolean fromRecipient = link.linkNature().isAssignedFrom();
            boolean toRecipient = link.linkNature() == IS_ASSIGNED_TO;
            expandShared(link.from(), fromRecipient).forEach(from -> expandShared(link.to(), toRecipient)
                    .forEach(to -> {
                        // Expanding a shared-variable rep can surface two bad links that the rep previously masked:
                        // (1) an internal self-field link ('choose ≻ $__sv_s1' → 'choose ≻ choose.s1'), which
                        //     FollowGraph's internal-reference filter would have dropped;
                        // (2) an INVALID containment: a 'field ← param' collapse groups the field with the param, so
                        //     'wrap ≻ $__sv_v' expands to both 'wrap ≻ wrap.v' (valid, internal) and 'wrap ≻ 0:y'
                        //     (invalid — 0:y is the value source, not a field of wrap). A ≻/≺ asserts the field is
                        //     part of the container; drop the expansion when that does not hold.
                        if (!isInternalSelfFieldLink(from, to)
                            && !isInvalidFieldContainment(from, link.linkNature(), to)) {
                            // mediation provenance: the flag is erased inside the engine/collapse; recover it
                            // from the graph's direct-pair registry at this final emission point (task #39)
                            builder.add(from, link.linkNature(), to,
                                    link.mediated() || followGraph.graph().isMediatedPair(from, to),
                                    !followGraph.graph().isDirect(from, link.linkNature(), to));
                            checkLinkVolume(builder, variable, "expansion", builder2.size());
                        }
                    }));
        }
        int afterExpansion = builder.size();
        // reconstruct intra-group shared-variable assignment edges (the collapse stores 'field ← param' once;
        // e.g. a record constructor's this.s1 ← 0:s1). Unlike the §m fold below we do not gate on
        // containsPrimaryOf: the summary of a both-fresh group has no external edge yet to anchor to.
        followGraph.graph().sharedAssignmentEdgeStream(variable)
                // rank-desc, FollowGraph's convention: when the stream carries both directions of a pair
                // ('s.r.j → s.k' and 's.k ← s.r.j'), the higher-ranked → is processed first and wins the dedup
                .peek(_ -> GROUP_VISITS.incrementAndGet())
                .sorted((l1, l2) -> l2.linkNature().rank() - l1.linkNature().rank())
                .filter(link -> !builder.contains(link.from(), link.linkNature(), link.to())
                                // reverse-dedup, mirroring FollowGraph's block: if 's.r.j → s.k' is already in the
                                // builder, do not also add the reconstructed 's.k ← s.r.j'
                                && !builder.contains(link.to(), link.linkNature().reverse(), link.from())
                                // the internal self-reference filter, as in the expansion above: after a join, a
                                // return value evicted from the group of its argument and its own field face
                                // ('rv.delegate ← rep' from the other branch) share that group, and the
                                // reconstructed edge read 'rv → rv.delegate' -- the seed of unbounded field-path
                                // growth (EC's CollectionAdapter.wrapList; TestAdapterChainGrowth)
                                && !isInternalSelfFieldLink(link.from(), link.to()))
                .forEach(link -> {
                    builder.add(link.from(), link.linkNature(), link.to(),
                            link.mediated() || followGraph.graph().isMediatedPair(link.from(), link.to()),
                            !followGraph.graph().isDirect(link.from(), link.linkNature(), link.to()));
                    // a real assignment graph edge gets its §m modification-equivalence generated in FollowGraph;
                    // a reconstructed intra-group edge bypasses it, so add it here too (this.list ← 0:l yields
                    // 0:l.§m ≡ this.list.§m). Same guards as FollowGraph: skip return values and virtual fields.
                    Variable f = link.from(), t = link.to();
                    // whole-return endpoints get no §m companion (FollowGraph's convention), but a return's
                    // FIELD FACE does: 'withException.exit.exception ← 0:e' carries
                    // 'withException.exit.exception.§m ≡ 0:e.§m' into the summary — the §m is what modification
                    // propagation consumes at the call site
                    if (!(f instanceof ReturnVariable) && !(t instanceof ReturnVariable)
                        && !Util.virtual(f) && !Util.virtual(t) && virtualFieldComputer != null) {
                        VirtualFieldComputer.M2 m2 = virtualFieldComputer.addModificationFieldEquivalence(f, t);
                        LinkNature id = LinkNatureImpl.makeIdenticalTo(null);
                        if (m2 != null && !builder.contains(m2.m1(), id, m2.m2())) {
                            builder.add(m2.m1(), id, m2.m2());
                        }
                    }
                });
        return new Assembly(builder1, builder2, builder, afterExpansion);
    }

    private static boolean isInternalSelfFieldLink(Variable from, Variable to) {
        Variable primaryFrom = Util.primary(from);
        Variable primaryTo = Util.primary(to);
        if (primaryFrom == null || !primaryFrom.equals(primaryTo)) return false;
        Variable firstRealFrom = Util.firstRealVariable(from);
        Variable firstRealTo = Util.firstRealVariable(to);
        boolean crossField = !firstRealFrom.equals(primaryFrom)
                             && !firstRealTo.equals(primaryTo)
                             && !firstRealFrom.equals(firstRealTo);
        return !crossField;
    }

    // A field-containment link asserts the field is part of the container: 'A ≻ B' (CONTAINS_AS_FIELD) requires B
    // to be part of A; 'A ≺ B' (IS_FIELD_OF) requires A to be part of B. After rep-expansion a 'field ← param'
    // collapse can produce a link to the param side ('wrap ≻ 0:y'), which violates this — drop it.
    // NOTE (≺-family cluster): a group-aware relaxation of this filter (allow 'A ≺ B' when a group sibling of A
    // is part of B) was tried and reverted: it admits the unwanted 'o ≺ 0:r' for the accessor-copy shape
    // (TestCast, group {o, 0:r.object}) while NOT producing the wanted 'set ≺ 0:i' for the record-pattern shape
    // (TestInstanceOf, group {set, o} — the cast local, not the field face). The old engine emitted containment
    // for pattern bindings but not accessor copies; that distinction must come from the binding site, not from
    // this filter.
    private boolean isInvalidFieldContainment(Variable from, LinkNature linkNature, Variable to) {
        // Only a REAL field-side can make the containment invalid ('wrap ≻ 0:y' — 0:y is a value source, not a
        // part of wrap). A VIRTUAL field-side is content: with the owner≻own-content spine the closure derives
        // legitimate cross-variable content containment ('entry.§xy.§x ≺ 0:optional' — entry's content lives in
        // optional's object graph), which is expected output. A RETURN VARIABLE from-side is likewise value-level
        // by nature (a return is never structurally a field of anything): 'm ≺ 0:r' from a record-pattern
        // binding ('if (r instanceof R(X xx)) return xx;') says the returned value is a component of r.
        // A marked PATTERN BINDING (side-band, Graph.markPatternBinding — set at the binding site, the only
        // place that can distinguish deconstruction components from accessor-copy expansions) is genuine
        // containment, including through the binding's cast aliases ('0:i ≻ set' for bound 'o', group {o, set}).
        if (linkNature == CONTAINS_AS_FIELD) return !Util.virtual(to) && !Util.isPartOf(from, to)
                                                    && !expressionScoped(to)
                                                    && !followGraph.graph().isPatternBindingOrAlias(from, to);
        if (linkNature == IS_FIELD_OF) return !Util.virtual(from)
                                              && !(Util.primary(from) instanceof ReturnVariable)
                                              && !Util.isPartOf(to, from)
                                              && !expressionScoped(from)
                                              && !followGraph.graph().isPatternBindingOrAlias(to, from);
        return false;
    }

    /*
     A field of an expression's result, at any depth ('parent.wrapperNode().map', 'parent.self().data.list'): its
     scope chain stops at the call, so it is structurally part of nothing. Its containment comes through the result
     ('parent.wrapperNode().map ≺ $rv ← parent' gives '≺ parent', ExpressionVisitor.variableExpression), and is real:
     the variable holds a field of whatever the expression returned. Dropped, a modification through it in a later
     statement no longer reached 'parent' (fernflower NestedClassProcessor.insertLocalVars, CodeLaser/maddi-mod#72).
     */
    private static boolean expressionScoped(Variable variable) {
        Variable v = variable;
        while (v instanceof FieldReference fr) {
            Variable scope = fr.scopeVariable();
            if (scope == null) return fr.scope() != null && !(fr.scope() instanceof VariableExpression);
            v = scope;
        }
        return false;
    }

    // iterateOverShared, but when 'recipientSide' the rep expands only to recipient members (drops pure sources),
    // so an incoming assignment edge is not attributed to a value that merely flows into the collapsed variable.
    /*
     CodeLaser/maddi-mod#107: 'Ctx ctx = this.own; ctx.collector = c;' groups {this.own, ctx} and, separately,
     {ctx.collector, 0:c}. The second group's member is spelled through the local 'ctx', so the parameter's row reads
     only '0:c → ctx.collector', which the summary drops with 'ctx': the store left no trace on the parameter (fernflower's
     DecompilerContext.startClass, where 'ctx' comes from a static ThreadLocal). The members of the scope's group hold
     the same object, so the field reached through 'ctx' is the field reached through 'this.own': each link to a field
     rooted in a local is also emitted through every member of the local's group that outlives it (a field, a parameter,
     a static, this).
     */

    /*
     CodeLaser/maddi-mod#212, gate RESPELLSCOPE. A field of a local ('k.sb' after 'Cond k = c.get()') or of a call's
     result ('c.get().sb') is no variable a caller can name. Its links were spelled through the local's longer-lived
     source (above), but its modification was not, and a call result's field was spelled through nothing: the summary
     carried 'c.get()@20-90.sb', or, written through a local, lost that the field's content was modified
     ('d.set(k.sb); d.get().append(..)': Cond.sb read unmodified). The scope's source is the one variable a caller can
     name that the scope is assigned from: 'c.§v' for both, since 'k ← $__rv ← c.§v'. More than one source (a join of
     alternatives) is no spelling. Default since 2026-12-21 (verdicts identical on langchain4j, fernflower, vavr,
     guava); opt-out NORESPELLSCOPE.
     */
    static final boolean RESPELL_SCOPE = !Gate.isSet("NORESPELLSCOPE");

    private List<Variable> scopeRespellings(Variable variable) {
        return scopeRespellings(variable, false);
    }

    // allOwners: also what the scope is assigned to, 'make().value = v'
    private List<Variable> scopeRespellings(Variable variable, boolean allOwners) {
        if (!(variable instanceof FieldReference fr) || Util.virtual(fr.fieldInfo())) return List.of();
        List<Variable> scopes = new ArrayList<>();
        Variable scopeVariable = fr.scopeVariable();
        if (scopeVariable instanceof io.codelaser.maddi.cst.api.variable.LocalVariable
            && !(scopeVariable instanceof IntermediateVariable) && !(scopeVariable instanceof MarkerVariable)
            && !LinkVariable.acceptForLinkedVariables(scopeVariable)) {
            scopes.add(scopeVariable);
        } else if (LinkComputerImpl.isFaceOfCallResult(fr)) {
            // the call's result holds the field: '$__rv0 ≻ c.get().sb' (ExpressionVisitor, #72)
            Variable face = followGraph.graph().translateForward(fr);
            if (face == null) return List.of();
            for (Map.Entry<Variable, LinkNature> e : closure(face, allOwners)) {
                if (e.getValue() == IS_FIELD_OF && e.getKey() instanceof IntermediateVariable) scopes.add(e.getKey());
            }
        }
        Set<Variable> sources = new LinkedHashSet<>();
        for (Variable scope : scopes) {
            Variable s = followGraph.graph().translateForward(scope);
            if (s == null) continue;
            for (Map.Entry<Variable, LinkNature> e : closure(s, allOwners)) {
                Variable source = e.getKey();
                if ((e.getValue() == IS_ASSIGNED_FROM || allOwners && e.getValue() == IS_ASSIGNED_TO
                                                         && !(source instanceof ReturnVariable))
                    && LinkVariable.acceptForLinkedVariables(source)
                    && !(Util.primary(source) instanceof SharedVariable)
                    && !(Util.primary(source) instanceof IntermediateVariable)
                    && !(Util.primary(source) instanceof MarkerVariable)) {
                    sources.add(source);
                }
            }
        }
        if (sources.size() != 1) return List.of();
        Variable respelled = runtime.newFieldReference(fr.fieldInfo(),
                runtime.newVariableExpression(sources.iterator().next()), fr.parameterizedType());
        return respelled.equals(variable) ? List.of() : List.of(respelled);
    }

    /*
     #118, opt-in OWNERNAMES=all. It was the default on 2026-12-24 for a day: where the nodes of a tree point both ways (children in
     an array, a parent, siblings), one variable was written with hundreds of thousands of links, and the heap ran out (#209).
     'Node n = new Node(k); n.value = v; root = n;'. Object creations are tracked in a full analysis,
     so n is in one group with the created object and with this.root: two names that outlive n, so none was chosen, and k and
     v left no trace in the summary. The created object is no name to a caller and does not count.
     'all': nor do two fields that hold the object ('root = n; other = n') cancel each other out. For a parameter
     only: where it went is said nowhere else. For a return value the links of the node itself say it, and on gson's
     LinkedTreeMap the names of its fields made the summaries six times as long.
     */
    static volatile String ownerNames = Gate.get("OWNERNAMES");
    private static final int MAX_OWNER_NAMES = 8;

    private static boolean allOwners(Variable variable) {
        return variable instanceof ParameterInfo && "all".equals(ownerNames);
    }

    /*
     ownerNames 'all': 'Node n = make(); n.value = v', where make puts its new node in root: 'n → this.root' is an edge, not a
     group; so are the alternatives of 'n = c ? a : b'. The object may be the one these hold. The shortest names only: a tree
     has many for one node (gson's LinkedTreeMap, 'root.left.parent').
     */
    private List<Variable> ownersOf(Variable scope) {
        return ownersOf(scope, false);
    }

    /*
     CodeLaser/maddi-mod#341, on by default since 2026-12-28, opt-out NOCHOICESTORE: 'N n = c ? q : new N(); n.m = e;': the local is q in one alternative, so e may be in q.m.
     Said for a parameter that is stored, with what the local was assigned from only, not with all the owners that ownerNames
     'all' finds. Not for 'r = pick(e)', EMPTY or a new object with e: that is no store in r (AlternativeEnds.isStored).
     Settable for tests.
     */
    static boolean choiceStore = !Gate.isSet("NOCHOICESTORE");

    AlternativeEnds alternativeEnds; // of the method; null when off

    private List<Variable> choicesOf(Variable scope) {
        return shortestNames(closure(scope, true).stream()
                .filter(e -> e.getValue() == IS_ASSIGNED_FROM)
                .map(Map.Entry::getKey)
                .filter(v -> !Util.virtual(v) && !rootedInLocal(v) && LinkVariable.acceptForLinkedVariables(v)
                             && !(v instanceof ReturnVariable) && !LinkComputerImpl.isFaceOfObjectCreation(v)
                             && !(Util.primary(v) instanceof SharedVariable)
                             && !(Util.primary(v) instanceof IntermediateVariable)
                             && !(Util.primary(v) instanceof MarkerVariable)).toList());
    }

    // content: rather the content that the object is, 'this.ref.§v' after 'ref.set(n)'
    private List<Variable> ownersOf(Variable scope, boolean content) {
        List<Map.Entry<Variable, LinkNature>> closure = closure(scope, true);
        // 'r = pick(e)', EMPTY or 'new Regular(e)' (#246): the field may be the new object's, and that EMPTY holds e no execution
        // makes true. What the object is assigned to holds it in either case
        boolean created = scope instanceof SharedVariable
                          && followGraph.graph().allShared(scope).stream().anyMatch(ObjectCreationVariable.class::isInstance)
                          || closure.stream().anyMatch(e -> e.getValue() == IS_ASSIGNED_FROM
                                                            && e.getKey() instanceof ObjectCreationVariable);
        return shortestNames(closure.stream()
                .filter(e -> !created && e.getValue() == IS_ASSIGNED_FROM || e.getValue() == IS_ASSIGNED_TO)
                .map(Map.Entry::getKey)
                .filter(v -> Util.virtual(v) == content && !rootedInLocal(v)
                             && (content || LinkVariable.acceptForLinkedVariables(v))
                             && !(v instanceof ReturnVariable) && !LinkComputerImpl.isFaceOfObjectCreation(v)
                             && !(Util.primary(v) instanceof SharedVariable)
                             && !(Util.primary(v) instanceof IntermediateVariable)
                             && !(Util.primary(v) instanceof MarkerVariable)).toList());
    }

    // 'other.tail', read through a cast, is a field of Iterable, other's type, in one link and of the cast's type in another
    private static boolean sameButForCasts(Variable a, Variable b) {
        if (a instanceof FieldReference fa && b instanceof FieldReference fb && fa.scopeVariable() != null
            && fb.scopeVariable() != null) {
            return fa.fieldInfo().name().equals(fb.fieldInfo().name()) && sameButForCasts(fa.scopeVariable(), fb.scopeVariable());
        }
        return a.equals(b);
    }

    private static boolean partOf(Variable part, Variable whole) {
        for (Variable v = part; v instanceof FieldReference fr && fr.scopeVariable() != null; ) {
            v = fr.scopeVariable();
            if (sameButForCasts(v, whole)) return true;
        }
        return false;
    }

    // per primary, the names with the fewest steps; none when that leaves too many
    private static List<Variable> shortestNames(List<Variable> names) {
        Map<Variable, Integer> steps = new HashMap<>();
        for (Variable v : names) steps.merge(Util.primary(v), Util.scopeVariables(v).size(), Math::min);
        List<Variable> shortest = names.stream().distinct()
                .filter(v -> Util.scopeVariables(v).size() == steps.get(Util.primary(v))).toList();
        return shortest.size() > MAX_OWNER_NAMES ? List.of() : shortest;
    }

    // ownerNames 'all': a group at the other end is its members: 'n → $__sv[n.next, this.root]' in 'new Node(root)', put in root
    private List<Map.Entry<Variable, LinkNature>> closure(Variable v, boolean members) {
        List<Map.Entry<Variable, LinkNature>> result = new ArrayList<>();
        for (Map.Entry<Variable, LinkNature> e : followGraph.graph().closure(v)) {
            if (members && Util.primary(e.getKey()) instanceof SharedVariable) {
                followGraph.graph().expandRepToMembers(e.getKey()).forEach(m -> result.add(Map.entry(m, e.getValue())));
            } else {
                result.add(e);
            }
        }
        return result;
    }

    private static List<Variable> chosenAliases(Variable variable, Link link, List<Variable> aliases) {
        if (aliases.size() <= 1) return aliases;
        if (ownerNames == null) return List.of();
        // nor is the returned object an owner: its own links say what its fields hold
        List<Variable> named = aliases.stream().filter(a -> !LinkComputerImpl.isFaceOfObjectCreation(a)
                                                            && !(Util.primary(a) instanceof ReturnVariable)).toList();
        if (named.size() == 1) return named;
        // 'isEmpty() ? ofAll(other) : this' (vavr's List.orElse): '((Cons)other).tail → r.tail' because r may be other, and is
        // then not this
        if (!allOwners(variable) || named.stream().anyMatch(a -> sameButForCasts(a, link.from()))) return List.of();
        // the same for what other holds of itself: 'other.map ≥ r.map.list' (LinkedHashSet.orElse). Not for an assignment, the
        // store 'n = c ? a : this; n.parent = a'
        if (!link.linkNature().isIdenticalToOrAssignedFromTo()
            && named.stream().anyMatch(a -> partOf(a, link.from()) || partOf(link.from(), a))) return List.of();
        return shortestNames(named);
    }

    /*
     #205, opt-out NOCONTENTOFFIELDS: 'N n = new N(); n.value = v; ref.set(n);' with an AtomicReference: 'n → this.ref.§v' is an
     edge to a content, no group and no owner by name, and v left no trace. It is in 'this.ref.§v.value'. The same for the
     content of n, 'v → n.§v', when n is made by a factory.
     And when n was read from there, 'n = ref.get()', but only for what is stored in n later on: after
     'n = optional.orElseGet(() -> new Entry(v))', n holds v because it is then not the content of the optional.
     */
    private void addThroughContent(Link link, List<Link> added, VariableData vd) {
        Variable root = link.to();
        while (root instanceof FieldReference fr && fr.scopeVariable() != null) root = fr.scopeVariable();
        if (root == link.to() || !inLocal(root)) return;
        Variable scope = followGraph.graph().translateForward(root);
        List<Variable> owners = ownersOf(scope, true);
        if (owners.isEmpty()) return;
        boolean heldFromTheStart = heldWhenAssigned(root, link.from(), vd);
        for (Variable owner : owners) {
            if (heldFromTheStart && closure(scope, true).stream()
                    .noneMatch(e -> e.getValue() == IS_ASSIGNED_TO && owner.equals(e.getKey()))) continue;
            if (!Objects.equals(Util.primary(owner), Util.primary(link.from()))) {
                added.add(new LinksImpl.LinkImpl(link.from(), link.linkNature(), rerooted(link.to(), owner), link.mediated()));
            }
        }
    }

    // an assignment of this local already gave it the value
    private boolean heldWhenAssigned(Variable local, Variable value, VariableData vd) {
        VariableInfoContainer vic = vd == null ? null : vd.variableInfoContainerOrNull(local.fullyQualifiedName());
        if (vic == null) return false;
        for (String index : vic.best().assignments().allIndicesStripStage()) {
            Statement statement = statements.get(index);
            VariableData then = statement == null ? null
                    : io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl.of(statement);
            VariableInfoContainer vicThen = then == null ? null : then.variableInfoContainerOrNull(local.fullyQualifiedName());
            Links links = vicThen == null || !vicThen.hasEvaluation() ? null : vicThen.best(Stage.EVALUATION).linkedVariables();
            if (links != null && links.stream().anyMatch(l -> value.equals(l.to())
                                                              && l.linkNature().isIdenticalToOrAssignedFromTo())) return true;
        }
        return false;
    }

    /*
     On by default since 2026-12-29, opt-out NOEXPRESSIONSTORE (CodeLaser/maddi-mod#341): '(c ? q : new N()).m = e' and 'pick(q, c).m = e' link e to the field of the
     expression, which no caller can name. Said for each object the expression can be, as choiceStore does for a local. Settable for
     tests.
     */
    static boolean expressionStore = !Gate.isSet("NOEXPRESSIONSTORE");

    private void throughExpression(Link link, List<Link> added) {
        if (alternativeEnds == null || Util.virtual(link.from()) || Util.virtual(link.to())
            || !(link.linkNature().isIdenticalTo() || link.linkNature() == IS_ASSIGNED_TO)) return;
        for (Variable owner : alternativeEnds.expressionOwners(link.to())) {
            List<Variable> names = rootedInLocal(owner) ? namesOfLocal(owner) : List.of(owner);
            for (Variable name : names) {
                if (!Objects.equals(Util.primary(name), Util.primary(link.from()))) {
                    added.add(new LinksImpl.LinkImpl(link.from(), link.linkNature(), ofExpression(link.to(), name), link.mediated()));
                }
            }
        }
    }

    // 'N n = q': another name of the same object; 'N n = b ? q : p': what it can be
    private List<Variable> namesOfLocal(Variable local) {
        List<Variable> same = shortestNames(followGraph.graph().allShared(local).stream()
                .filter(v -> !Util.virtual(v) && !rootedInLocal(v) && LinkVariable.acceptForLinkedVariables(v)
                             && !(Util.primary(v) instanceof ReturnVariable)
                             && !(Util.primary(v) instanceof ObjectCreationVariable)).toList());
        return same.isEmpty() ? choicesOf(followGraph.graph().translateForward(local)) : same;
    }

    // '(..).next.value' for the owner q: 'q.next.value'
    private Variable ofExpression(Variable field, Variable owner) {
        FieldReference fr = (FieldReference) field;
        Variable scope = fr.scopeVariable() == null ? owner : ofExpression(fr.scopeVariable(), owner);
        return runtime.newFieldReference(fr.fieldInfo(), runtime.newVariableExpression(scope), fr.parameterizedType());
    }

    private Variable rerooted(Variable v, Variable root) {
        return v instanceof FieldReference fr && fr.scopeVariable() != null
                ? runtime.newFieldReference(fr.fieldInfo(),
                runtime.newVariableExpression(rerooted(fr.scopeVariable(), root)), fr.parameterizedType()) : root;
    }

    private void addScopeAliases(Variable variable, Links.Builder builder, VariableData vd) {
        List<Link> added = new ArrayList<>();
        ScopeAliasWalk walk = new ScopeAliasWalk(); // the graph does not change here: one memo for all links
        int overflows = 0;
        Variable firstOverflow = null;
        for (Link link : builder.linkSet()) {
            if (expressionStore && variable instanceof ParameterInfo) throughExpression(link, added);
            if (RESPELL_SCOPE && LinkComputerImpl.isFaceOfCallResult(link.to())) {
                // #212: a link into a field of a call's result, spelled through what the call returned
                // not onto the source's own object, as for an alias below: 'c ≻ c.get().sb' is 'c ≻ c.§v.sb', a part
                // of c saying it is a part of c
                for (Variable r : scopeRespellings(link.to(), allOwners(variable))) {
                    if (!r.equals(link.from()) && !Objects.equals(Util.primary(r), Util.primary(link.from()))) {
                        added.add(new LinksImpl.LinkImpl(link.from(), link.linkNature(), r, link.mediated()));
                    }
                }
                continue;
            }
            if (ContentOfFields.enabled && allOwners(variable) && !Util.virtual(link.from())
                && link.linkNature().isIdenticalToOrAssignedFromTo()) {
                addThroughContent(link, added, vd);
            }
            if (!(link.to() instanceof FieldReference fr) || !rootedInLocal(link.to()) || Util.virtual(link.to())) {
                continue;
            }
            // one longer-lived member only: a group joining alternatives ('x = c ? a : b') does not make 'x.f' both
            // 'a.f' and 'b.f'. More spellings than MAX_SCOPE_ALIASES: more than one, so none is chosen
            Collection<Variable> all = spelledInLocalsOnly(fr, walk) ? List.of() : scopeAliases(link.to(), walk);
            if (all == null && overflows++ == 0) firstOverflow = link.to();
            List<Variable> aliases = all == null ? List.of() : all.stream()
                    .filter(alias -> !alias.equals(link.to()) && !rootedInLocal(alias)).toList();
            for (Variable alias : chosenAliases(variable, link, aliases)) {
                // an element of a call's result ('c.getSubtypes()[k]') is its own primary since #197, as 'f().x' is;
                // when primary returned null for it, hibernate-orm's Cascade.cascadeLogicalOneToOneOrphanRemoval
                // crashed here. The null check is defensive only
                Variable aliasPrimary = Util.primary(alias);
                if (aliasPrimary != null && !alias.equals(link.from()) && !aliasPrimary.equals(Util.primary(link.from()))
                    && !isInternalSelfFieldLink(link.from(), alias)) {
                    added.add(new LinksImpl.LinkImpl(link.from(), link.linkNature(), alias, link.mediated()));
                }
            }
            /*
             'Ctx ctx = getCurrent(); ctx.collector = c;' where 'ctx ← X.current.§$': the local holds the object a
             field holds as its content (a ThreadLocal's), which no group records. The value stored in, or read from,
             the local's field is then that field of the content: '0:c → X.current.§$.collector'. Naming the field
             lets its modification reach the value, as for the store through a static field (#108).
             */
            if (link.linkNature().isIdenticalToOrAssignedFromTo() && fr.scopeVariable() != null
                && !(fr.scopeVariable() instanceof FieldReference) && !Util.virtual(link.from())) {
                Variable scope = followGraph.graph().translateForward(fr.scopeVariable());
                if (choiceStore && alternativeEnds != null && variable instanceof ParameterInfo && !allOwners(variable)
                    && alternativeEnds.isStored(fr, link.from())) {
                    for (Variable owner : choicesOf(scope)) {
                        Variable through = runtime.newFieldReference(fr.fieldInfo(), runtime.newVariableExpression(owner),
                                fr.parameterizedType());
                        if (!Objects.equals(Util.primary(through), Util.primary(link.from()))
                            && !sameButForCasts(through, link.from())) {
                            alternativeEnds.traceStored(link, through, fr);
                            added.add(new LinksImpl.LinkImpl(link.from(), link.linkNature(), through, link.mediated()));
                        }
                    }
                }
                if (allOwners(variable)) {
                    List<Variable> throughOwners = ownersOf(scope).stream().map(owner -> (Variable) runtime
                            .newFieldReference(fr.fieldInfo(), runtime.newVariableExpression(owner),
                                    fr.parameterizedType())).toList();
                    // 'Reg r = c ? a : b': a.array is r.array in one alternative, and is not stored in b's
                    if (throughOwners.stream().noneMatch(o -> sameButForCasts(o, link.from()))) {
                        for (Variable through : throughOwners) {
                            if (!Objects.equals(Util.primary(through), Util.primary(link.from()))) {
                                added.add(new LinksImpl.LinkImpl(link.from(), link.linkNature(), through, link.mediated()));
                            }
                        }
                    }
                }
                for (Map.Entry<Variable, LinkNature> e : followGraph.graph().closure(scope)) {
                    Variable source = e.getKey();
                    if (e.getValue() == IS_ASSIGNED_FROM && Util.virtual(source) && !rootedInLocal(source)
                        && !(Util.primary(source) instanceof SharedVariable)
                        && !(Util.primary(source) instanceof IntermediateVariable)
                        && !(Util.primary(source) instanceof MarkerVariable)) {
                        Variable through = runtime.newFieldReference(fr.fieldInfo(),
                                runtime.newVariableExpression(source), fr.parameterizedType());
                        // not onto the link's own source, as for the alias above: 'c.§v.sb → $__rv0.sb' with
                        // '$__rv0 ← c.§v' gave 'c.§v.sb → c.§v.sb' (#212, 'd.set(c.get().sb)')
                        if (through.equals(link.from())) continue;
                        added.add(new LinksImpl.LinkImpl(link.from(), link.linkNature(), through, link.mediated()));
                    }
                }
            }
        }
        for (Link link : added) {
            if (!builder.contains(link.from(), link.linkNature(), link.to())) {
                builder.add(link.from(), link.linkNature(), link.to(), link.mediated());
            }
        }
        if (maxScopeAliasSteps > 0 && walk.steps > maxScopeAliasSteps) {
            LOGGER.info("SCOPEALIASSTEPS {}, more than {}, writing {}", walk.steps, maxScopeAliasSteps, nameForLog(variable));
        }
        if (overflows > 0) {
            LOGGER.info("SCOPEALIAS {} links with more than {} spellings, or too many steps, the first {}, writing {}; {} links added",
                    overflows, MAX_SCOPE_ALIASES, firstOverflow, nameForLog(variable), added.size());
        }
    }

    private static final int LARGE_LINK_SET = 20_000;

    /*
     trino (2026-12-06): writing 'blocks' in BenchmarkUnnestOperator.BenchmarkContext.createInputPages expanded
     every link through the members of both its endpoints' groups, 53.8 million links for one variable, and a 16 GB
     heap ran out. The shared expansion is the cause; this ceiling only stops one write from taking the heap: past
     it the method degrades to its shallow summary, as on the work ceiling. -Dmaddi.linkVolumeCeiling.
     */
    private static final int LINK_VOLUME_CEILING = Integer.getInteger("maddi.linkVolumeCeiling", 1_000_000);

    private void checkLinkVolume(Links.Builder builder, Variable variable, String stage, int followed) {
        if (builder.size() > LINK_VOLUME_CEILING) {
            long intoIntermediate = builder.linkSet().stream()
                    .filter(l -> Util.lvPrimaryOrNull(l.to()) instanceof IntermediateVariable).count();
            LOGGER.info("LINKVOLUME {} links writing {}, in the {}: followed {}; {} into an intermediate",
                    builder.size(), nameForLog(variable), stage, followed, intoIntermediate);
            throw new DegradedAnalysisException(DegradedAnalysisException.Reason.LINK_VOLUME);
        }
    }

    private String nameForLog(Variable variable) {
        return variable.simpleName() + " in " + methodInfo.fullyQualifiedName();
    }

    private static boolean rootedInLocal(Variable variable) {
        Variable root = Util.primary(variable);
        return root instanceof io.codelaser.maddi.cst.api.variable.LocalVariable;
    }

    /*
     trino hung for hours in here (2026-12-06): an element's array has elements in its own group, whose arrays have
     elements in theirs, and every path through those groups was walked again, each new spelling checked against a
     list. The walk below memoizes an array's spellings (unless a cycle cut them short) and keeps them in a set; past
     MAX_SCOPE_ALIASES spellings it gives up, which addScopeAliases reads as "more than one".
     restores the plain walk (without the bound).
     */
    static final int MAX_SCOPE_ALIASES = 512;
    /*
     CodeLaser/maddi-mod#334, on by default since 2026-12-28, opt-out NOSCOPEALIASSTEPS: in a group with a cycle ('move' and 'move.moves[0]' in
     one group, of a method that returns an element of its array or an object with that array) no result is memoized, and every path is walked again, for every link: timefold's
     buildTwoElemMove took hours. So the steps are counted as well, over all links of one variable; past the budget what is
     not memoized has too many spellings. 0: no budget. Settable for tests.
     */
    static int maxScopeAliasSteps = Gate.isSet("NOSCOPEALIASSTEPS") ? 0 : 10_000;

    private record GroupInLocals(Set<Variable> members, boolean localsOnly) {
    }

    private static final class ScopeAliasWalk {
        final Set<Variable> visiting = new HashSet<>();
        final Map<Variable, Set<Variable>> memo = new HashMap<>();
        final Set<Variable> overflowed = new HashSet<>();
        final Map<Variable, GroupInLocals> groupsInLocals = new HashMap<>(); // per representative
        int cuts;
        int steps;
        boolean overflow;
    }

    /*
     CodeLaser/maddi-mod#286: no spelling of this field leaves the method, when every member of the group of its
     innermost scope is rooted in a local. addScopeAliases keeps the others only, so it need not make them: in a builder
     chain the group has a member per statement, and so many fields are linked. An element has spellings through its
     array's group as well: not decided here. A variable that a join evicted from its group is still translated to the
     representative, but it is alone: the answer for a group is for its members only.
     */
    private boolean spelledInLocalsOnly(FieldReference field, ScopeAliasWalk walk) {
        Variable base = field;
        while (base instanceof FieldReference fr && fr.scopeVariable() != null) base = fr.scopeVariable();
        if (!inLocal(base)) return false;
        Variable rep = followGraph.graph().translateForward(base);
        GroupInLocals group = walk.groupsInLocals.get(rep);
        if (group == null || !group.members.contains(base)) {
            Collection<Variable> shared = followGraph.graph().allShared(base);
            GROUP_VISITS.addAndGet(shared.size());
            group = new GroupInLocals(new HashSet<>(shared),
                    shared.stream().allMatch(WriteLinksAndModification::inLocal));
            walk.groupsInLocals.put(rep, group);
        }
        return group.localsOnly;
    }

    private static boolean inLocal(Variable variable) {
        return !(variable instanceof DependentVariable) && rootedInLocal(variable);
    }

    // group members and group edges looked at in the write-out by the loops of #286; TestBuilderChainBench asserts on
    // its growth
    private static final java.util.concurrent.atomic.AtomicLong GROUP_VISITS =
            new java.util.concurrent.atomic.AtomicLong();

    static long groupVisits() {
        return GROUP_VISITS.get();
    }

    // 'variable' spelled through every member of the groups along its scope chain (itself included); null when
    // there are more than MAX_SCOPE_ALIASES spellings. 'walk' carries the memo from one call to the next.
    private Collection<Variable> scopeAliases(Variable variable, ScopeAliasWalk walk) {
        walk.overflow = false;
        walk.cuts = 0;
        walk.visiting.clear();
        Set<Variable> result = scopeAliasesWalk(variable, walk);
        return walk.overflow ? null : result;
    }

    private Set<Variable> scopeAliasesWalk(Variable variable, ScopeAliasWalk walk) {
        if (variable instanceof FieldReference fr && fr.scopeVariable() != null) {
            Set<Variable> result = new LinkedHashSet<>();
            for (Variable scope : scopeAliasesWalk(fr.scopeVariable(), walk)) {
                if (walk.overflow) return result;
                result.add(scope.equals(fr.scopeVariable()) ? fr
                        : runtime.newFieldReference(fr.fieldInfo(), runtime.newVariableExpression(scope),
                        fr.parameterizedType()));
            }
            return result;
        }
        Set<Variable> memoized = walk.memo.get(variable);
        if (memoized != null) return memoized;
        if (walk.overflowed.contains(variable) || maxScopeAliasSteps > 0 && ++walk.steps > maxScopeAliasSteps) {
            walk.overflow = true;
            return Set.of();
        }
        Collection<Variable> shared = followGraph.graph().allShared(variable);
        Set<Variable> result = new LinkedHashSet<>();
        if (!shared.contains(variable)) result.add(variable);
        result.addAll(shared);
        if (!walk.visiting.add(variable)) {
            walk.cuts++;
            return result;
        }
        int cutsBefore = walk.cuts;
        for (Variable member : List.copyOf(result)) {
            if (walk.overflow) break;
            if (member instanceof DependentVariable dv && dv.arrayVariable() != null) {
                for (Variable array : scopeAliasesWalk(dv.arrayVariable(), walk)) {
                    if (walk.overflow) break;
                    if (array.equals(dv.arrayVariable())) continue;
                    result.add(runtime.newDependentVariable(runtime.newVariableExpression(array),
                            dv.indexExpression(), dv.parameterizedType()));
                    if (result.size() > MAX_SCOPE_ALIASES) {
                        walk.overflow = true;
                        break;
                    }
                }
            }
        }
        walk.visiting.remove(variable);
        if (walk.overflow) walk.overflowed.add(variable);
        else if (walk.cuts == cutsBefore) walk.memo.put(variable, result);
        return result;
    }

    /*
     CodeLaser/maddi-mod#201: an element is also spelled through every member of its array's group. With
     'Token[] array = tokens.tokens; Token first = array[0]; return first.ids;' the group of 'first' is
     {array[0], first}, and 'array[0]' is rooted in a local too; through the group {tokens.tokens, array} it is
     '0:tokens.tokens[0]', so 'first.ids' is '0:tokens.tokens[0].ids'. 'visiting' stops an array whose group holds
     an element of its own.
     */
    private List<Variable> scopeAliases(Variable variable, Set<Variable> visiting) {
        if (variable instanceof FieldReference fr && fr.scopeVariable() != null) {
            List<Variable> result = new ArrayList<>();
            for (Variable scope : scopeAliases(fr.scopeVariable(), visiting)) {
                result.add(scope.equals(fr.scopeVariable()) ? fr
                        : runtime.newFieldReference(fr.fieldInfo(), runtime.newVariableExpression(scope),
                        fr.parameterizedType()));
            }
            return result;
        }
        Collection<Variable> shared = followGraph.graph().allShared(variable);
        List<Variable> result = new ArrayList<>(shared);
        if (!shared.contains(variable)) result.addFirst(variable);
        if (!visiting.add(variable)) return result;
        for (Variable member : List.copyOf(result)) {
            if (member instanceof DependentVariable dv && dv.arrayVariable() != null) {
                for (Variable array : scopeAliases(dv.arrayVariable(), visiting)) {
                    if (array.equals(dv.arrayVariable())) continue;
                    Variable element = runtime.newDependentVariable(runtime.newVariableExpression(array),
                            dv.indexExpression(), dv.parameterizedType());
                    if (!result.contains(element)) result.add(element);
                }
            }
        }
        visiting.remove(variable);
        return result;
    }

    private Stream<Variable> expandShared(Variable variable, boolean recipientSide) {
        if (!recipientSide) return iterateOverShared(variable);
        return iterateOverShared(variable).filter(m -> !followGraph.graph().isPureAssignmentSource(m));
    }

    private Stream<Variable> iterateOverShared(Variable variable) {
        return followGraph.graph().expandRepToMembers(variable);
    }

    private static boolean assignedInThisStatement(Statement statement, VariableInfo vi) {
        String index = statement.source().index();
        return vi.assignments().contains(index) && !vi.reads().indices().contains(index);
    }

    /*
     #224: the causes of a variable this evaluation modifies through a link: those of every route the two rules below
     find, not only the first, collected without changing anything. None found: the method's own.
     */
    private Map<Variable, Set<MethodInfo>> linkedCauses = new HashMap<>();

    // #218: the causes of a variable modified before and again through a link in this evaluation (gate NOPREVIOUSCAUSES)
    private static final boolean NO_PREVIOUS_CAUSES = Gate.isSet("NOPREVIOUSCAUSES");

    private Set<MethodInfo> causesThroughLinks(Variable variable, Links.Builder builder,
                                               Map<Variable, Set<MethodInfo>> modified) {
        Set<MethodInfo> collect = new HashSet<>();
        followGraph.graph().eqGroups(variable).forEach(group ->
                group.members().stream().map(Util::firstRealVariable).forEach(m -> {
                    if (m == null || m.equals(variable)) return;
                    Set<MethodInfo> causes = modified.get(m);
                    if (causes == null) return;
                    Set<MethodInfo> pass = group.linkNature().pass();
                    if (pass.isEmpty() || !Collections.disjoint(pass, causes)) collect.addAll(causes);
                }));
        notLinkedToModified0(builder, modified, false, collect);
        collect.remove(null);
        if (collect.isEmpty()) collect.add(methodInfo);
        return collect;
    }

    private boolean notLinkedToModifiedVirtualModification(Variable variable,
                                                           Map<Variable, Set<MethodInfo>> modifiedVariablesAndTheirCause) {
        // Respect the ☷ pass semantics per group (mirrors the ≡-branch of notLinkedToModified): a pass-marked
        // §m-equivalence ('identical except via remove()', Iterable.iterator()) propagates a member's modification
        // only when the modifying method is in the pass set. E.g. iterating a collection modifies the ITERATOR
        // (next()), which must not mark the collection modified; remove() would.
        return followGraph.graph().eqGroups(variable).noneMatch(group ->
                group.members().stream().map(Util::firstRealVariable).anyMatch(m -> {
                    Set<MethodInfo> causes = modifiedVariablesAndTheirCause.get(m);
                    if (causes == null) return false;
                    Set<MethodInfo> pass = group.linkNature().pass();
                    return pass.isEmpty() || !Collections.disjoint(pass, causes);
                }));
    }

    /**
     * True when {@code primary ≈ other} is explained by field-level links of the builder -- {@code primary.f} linked
     * by identity or assignment to {@code other.g} -- and every one of them carries a value of a concrete, fully
     * immutable type (an enum, a String, a record of such; a primitive, unless NOPRIMITIVESHARES). Then nothing the two share can
     * change, and a modification of {@code other} (a setter writing its own field, say) does not reach
     * {@code primary}. When no field-level link explains the ≈, nothing is known about what is shared: false, and
     * the over-approximation stays. ⛔ {@code instance.setKind(command.getKind())}, an enum: {@code command ≈ instance},
     * and the setter's modification of {@code instance} made {@code command} modified.
     */

    /*
     #189, the call-result form ('getDirect().after = new Slice(value)'). 'value ≈ this.direct' has no field-level
     link between the two to explain it: the links run to the call result's spelling of the field
     ('getDirect().after.text ← value.text'), and sharesOnlyImmutable says nothing is known. But everything known
     of 'value' at this statement is then a link of one of its real fields that carries a value (a primitive, a
     concrete immutable type), next to the '≈' those links gave and the '≻' to the copies: whatever it shares with
     anything, it shares such values only, and no modification reaches it through them. Any other link of the
     variable (an assignment of the whole, an element, a virtual field) and nothing is concluded.
     */

    private boolean linksOnlyThroughValues(Links.Builder builder) {
        Variable primary = builder.primary();
        boolean any = false;
        for (Link l : builder) {
            if (l.from().equals(primary)) {
                if (l.linkNature() == SHARES_FIELDS) continue;
                if (l.linkNature() == CONTAINS_AS_FIELD && carriesValue(l.to().parameterizedType())) continue;
                return false;
            }
            if (!(l.from() instanceof FieldReference from) || !realFieldsDownFrom(primary, from)) return false;
            if (!l.linkNature().isIdenticalToOrAssignedFromTo() && l.linkNature() != CONTAINS_AS_FIELD) return false;
            if (!carriesValue(from.parameterizedType()) || !carriesValue(l.to().parameterizedType())) return false;
            any = true;
        }
        return any;
    }

    // a primitive, or a concrete type that is fully immutable: the declared type says what the object is
    private static boolean carriesValue(ParameterizedType pt) {
        if (pt == null) return false;
        if (pt.isPrimitiveExcludingVoid()) return LinkComputerImpl.PRIMITIVE_SHARES;
        TypeInfo best = pt.bestTypeInfo();
        if (pt.typeParameter() != null || pt.arrays() > 0 || best == null || best.isAbstract()) return false;
        return ValueImpl.ImmutableImpl.IMMUTABLE.equals(new AnalysisHelper().typeImmutable(pt));
    }

    // 'v' is 'top.f', 'top.f.g', ..: real fields only, no virtual field and no element on the way
    private static boolean realFieldsDownFrom(Variable top, FieldReference v) {
        Variable w = v;
        while (w instanceof FieldReference fr && !Util.virtual(fr.fieldInfo())) {
            Variable scope = fr.scopeVariable();
            if (top.equals(scope)) return true;
            w = scope;
        }
        return false;
    }

    private boolean sharesOnlyImmutable(Links.Builder builder, Variable other) {
        Variable primary = builder.primary();
        boolean any = false;
        for (Link l : builder) {
            if (!(l.from() instanceof FieldReference from) || !(l.to() instanceof FieldReference to)) continue;
            // any link between something under primary and something under other counts: a deeper one
            // (primary.a.§es ~ other.b.§es) is sharing this method cannot judge, and keeps the over-approximation
            // #174 (default; NOPRIMITIVESHARES): 'under' along the scope chain, so that a field as primary ('this.status',
            // whose fields have 'this' as their base) is judged too
            if (LinkComputerImpl.PRIMITIVE_SHARES
                ? !Util.scopeVariables(from).contains(primary) || !Util.scopeVariables(to).contains(other)
                : !primary.equals(from.fieldReferenceBase()) || !other.equals(to.fieldReferenceBase())) continue;
            // #189: a link below a field of a field ('p.after.text ← value.text', from
            // 'p.after = new Slice(value)') is judged as a direct one is, when every step down from the two
            // variables is a real field: what is shared is the value at the end, and its type decides. Through a
            // virtual field or an element the sharing is still not this method's to judge.
            if (!realFieldsDownFrom(primary, from) || !realFieldsDownFrom(other, to)) return false;
            if (Util.isVirtualModificationField(from.fieldInfo()) || Util.isVirtualModificationField(to.fieldInfo())) {
                return false;
            }
            if (!l.linkNature().isIdenticalToOrAssignedFromTo()) return false;
            // the declared type must say what the runtime object is: not a type parameter, not an abstract type
            // (unlike the assigned-to rule, a concrete library type such as String is fine: its verdict is annotated)
            ParameterizedType pt = from.parameterizedType();
            // #174 (default; NOPRIMITIVESHARES): a primitive is a value, copied; the two objects share nothing through it
            if (LinkComputerImpl.PRIMITIVE_SHARES && pt.isPrimitiveExcludingVoid()) {
                any = true;
                continue;
            }
            TypeInfo best = pt.bestTypeInfo();
            if (pt.typeParameter() != null || pt.arrays() > 0 || best == null || best.isAbstract()) return false;
            // fully immutable: with hidden content, the other side may still change what hides in it
            Value.Immutable immutable = new AnalysisHelper().typeImmutable(pt);
            if (!ValueImpl.ImmutableImpl.IMMUTABLE.equals(immutable)) return false;
            any = true;
        }
        return any;
    }

    /*
     #112's ≥ rule leaves alone a variable whose modification face is grouped with the container's: an iterator in the
     list's object graph ('deque ≥ it', 'it.§m ☷{remove} deque.§m'). The group decides, with its pass set: next() does
     not modify the deque, remove() does (TestModificationThroughView).
     */
    /*
     #62: the overlap is between the primary's own element content (a virtual field of it, not its §m) and a whole
     variable of the element type: that object may be one of the primary's elements, which ∈ would say, had the two
     element fields matched.
     */
    /*
     An element of an immutable type cannot be modified, so the container it is an element of ('bytes.§$s ∋ b') is not
     modified through it: 'for (byte b : bytes) formatter.format("%02x", b)' hands b to Formatter.format's Object...,
     which is @Modified, and b reads modified, yet bytes is not. The reachability pass makes the same cut
     (ShadowModificationPass.immutableVariable). Before position identity (VFIDENT=position, 776ba348d) the loop
     variable of a for-each over an array had no '∈' link at all, which hid this.
     Not only over '∋' and '∋?': whatever links the immutable object to the primary, its modification carries
     nothing. An iterator's 'String x = it.next()' gives 'items ≥ x' (#112), C#'s foreach over a List<T>.Enumerator
     reaches the list through the enumerator's hidden content (#181, contentObjectModified): Java's each(Consumer)
     and C#'s Each(Action) agree again (csharp TestDemoGoNoGo.parityWithJava).
     */
    private static boolean canBeModified(Variable variable) {
        ParameterizedType pt = variable.parameterizedType();
        return pt == null || !new AnalysisHelper().typeImmutableClass(pt).isImmutable();
    }

    private static final boolean NO_CO_ELEMENT_FIELD_IMMUTABLE = Gate.isSet("NOCOELEMENTFIELDIMMUTABLE");

    /*
     #260: an object that cannot be modified but for what a subclass might add ('class Currency { final Short id; }',
     BigDecimal): immutable with hidden content, without a field or type argument that holds any. 'It is somewhere in
     the object graph of a modified element' is no evidence that it is the one modified. A Money's currency, shared by
     a loan and its installments, read modified with every installment's due date, and kept itself so through the
     setters that a Money is passed to.
     */
    private static boolean immutableButForSubclass(Variable v) {
        ParameterizedType pt = v == null ? null : v.parameterizedType();
        return pt != null && immutableButForSubclass(pt, 0);
    }

    private static boolean immutableButForSubclass(ParameterizedType pt, int depth) {
        TypeInfo ti = pt.typeInfo();
        if (ti == null || depth > 3 || pt.arrays() > 0 || !pt.parameters().isEmpty() || !ti.typeParameters().isEmpty()
            || ti.isJavaLangObject() || ti.isInterface() || ti.isAbstract()) {
            return false;
        }
        if (ti.isPrimitiveExcludingVoid()) return true;
        if (!new AnalysisHelper().typeImmutable(pt).isAtLeastImmutableHC()) return false;
        // the fields of a library class are its own business: its contract says immutable
        return ti.compilationUnit().externalLibrary()
               || Stream.concat(Stream.of(ti), ti.superTypesExcludingJavaLangObject().stream())
                       .flatMap(t -> t.fields().stream())
                       .allMatch(f -> f.isStatic() || immutableButForSubclass(f.type(), depth + 1));
    }

    // #134: an element set whose elements can be modified at all: not a String[]'s, not an enum list's
    private static boolean mutableElements(Variable elementSet) {
        if (Util.isSlice(elementSet)) return true; // its type is the slice's, see Util.elementsMayOverlap
        ParameterizedType pt = elementSet.parameterizedType().copyWithoutArrays();
        return !new AnalysisHelper().typeImmutable(pt).isAtLeastImmutableHC();
    }

    private static boolean overlapsAsElement(Variable primary, Link link, Variable toReal) {
        Variable from = link.from();
        if (from.equals(primary) || Util.isVirtualModification(from)) return false;
        if (!primary.equals(Util.firstRealVariable(from))) return false;
        if (!link.to().equals(toReal)) return false;
        return Util.isElementTypeOf(toReal.parameterizedType(), from.parameterizedType());
    }

    /*
     #147: the whole variable may HOLD one of the face's elements, as its hidden content: '0:map.elements.§ts ∩ e', e an
     entry (Map.Entry<Integer, Bits>) whose value is one of the field's sets, modified through getValue(). The face may
     belong to a field of the primary. Judged on the face's real element type (its scope's), not the virtual field's
     formal one. Only for a variable modified in its hidden content (hiddenContentHolders).
     */
    private static boolean holdsElement(Variable primary, Link link, Variable toReal) {
        if (Util.NO_ELEMENTS_MAY_HOLD) return false;
        Variable from = link.from();
        if (from.equals(primary) || Util.isVirtualModification(from)) return false;
        Variable to = link.to();
        boolean whole = to.equals(toReal);
        // or one of toReal's hidden-content faces: '0:map.elements.§ts ∩ e.§$$.§$', the entry's value itself, once a
        // callee's composed '≤' is seeded at the call (maddi-mod ba2afed3; before, the closure kept the coarser
        // overlap of the whole entry). Judged on the face's own type: the value may be one of the face's elements, or
        // hold one.
        boolean face = !whole && Util.virtual(to) && !Util.isVirtualModification(to)
                       && toReal.equals(Util.firstRealVariable(to));
        if (!whole && !face) return false;
        Variable real = Util.firstRealVariable(from);
        if (!primary.equals(real) && !Util.isFieldOf(real, primary)) return false;
        ParameterizedType element = Util.elementTypeOfFace(from);
        if (element == null) return false;
        if (whole) return Util.typeMayHold(toReal.parameterizedType(), element);
        ParameterizedType faceType = to.parameterizedType();
        return faceType != null && (Util.mayBeSameObject(faceType, element) || Util.typeMayHold(faceType, element));
    }

    /*
     CodeLaser/maddi-mod#181: 'c.§$s ∋ d.§$', the element is d's hidden content (d = new AtomicReference, d.set(c.get(0));
     a container whose only accessor hands back one T has multiplicity 1, §$, not §$s). The element is not d: a
     modification of d itself ('set', structural) leaves the objects d holds alone, and must not reach c. Only a
     modification of d's hidden content (deep-only: 'd.get().append(..)') is one of the element. When the element is
     the variable itself ('list.§xs ∋ x'), any modification of it counts, as before.
     */
    private boolean elementItselfModified(Variable element, Variable elementReal) {
        if (element.equals(elementReal)) return true;
        if (!Util.virtual(element) || Util.isVirtualModification(element)) return true;
        if (!hiddenContentOfTypeParameters(elementReal)) return true;
        return !structurallyModifiedNow.containsKey(elementReal)
               || contentObjectModified(element, elementReal, modifiedNow) != null;
    }

    /*
     #181: the object in owner's hidden-content slot is itself modified this evaluation: the face is the same object
     (← → ≡) as a real variable, not the owner, that is modified. Owner structurally modified AND its content modified
     in one evaluation: 'while (e.MoveNext()) { T t = e.get_Current(); t.f.add(..); }', MoveNext on e, the add on t.
     */
    private Set<MethodInfo> contentObjectModified(Variable face, Variable owner,
                                                  Map<Variable, Set<MethodInfo>> modified) {
        if (modified.isEmpty()) return null;
        List<Variable> vertices = new ArrayList<>(2);
        vertices.add(face);
        // #138: a member of a shared-variable group has its facts on the group's rep ('o.§$' on '$__sv_o.§$')
        Variable rep = followGraph.graph().translateForward(face);
        if (rep != null && !rep.equals(face)) vertices.add(rep);
        for (Variable vertex : vertices) {
            // the same object: a member of the group ('t ← o.§$' collapses t into it), or reached by identity or
            // assignment in the closure
            for (Variable v : followGraph.graph().allShared(vertex)) {
                Set<MethodInfo> causes = realModified(v, owner, modified);
                if (causes != null) return causes;
            }
            for (Map.Entry<Variable, LinkNature> e : followGraph.graph().closure(vertex)) {
                if (!e.getValue().isIdenticalToOrAssignedFromTo()) continue;
                Set<MethodInfo> causes = realModified(e.getKey(), owner, modified);
                if (causes != null) return causes;
            }
        }
        return null;
    }

    private Set<MethodInfo> realModified(Variable v, Variable owner, Map<Variable, Set<MethodInfo>> modified) {
        if (Util.virtual(v) || v.equals(owner)) return null;
        Set<MethodInfo> causes = modified.get(v);
        if (causes != null && canBeModified(v)) return causes;
        // a rep stands for its members ('$__sv_o' for o and $__rv1)
        for (Variable m : followGraph.graph().expandRepToMembers(v).toList()) {
            if (!Util.virtual(m) && !m.equals(owner) && (causes = modified.get(m)) != null && canBeModified(m)) {
                return causes;
            }
        }
        return null;
    }

    /*
     #181: 'root ≻ n.data.§$s' is derived through the spine when root contains n.data itself (field of a field): then
     n.data's modification reaches root whatever face the link names (TestSelfReferentialReassignment
     .walkAndModify). Only a primary that does not contain the owner ('c ≈ d', 'c ≻ d.§$' from 'd.set(c.get().text)')
     gets the hidden-content exemption.
     */
    private boolean containsOwner(Variable primary, Variable owner) {
        List<Variable> vertices = new ArrayList<>(2);
        vertices.add(primary);
        Variable rep = followGraph.graph().translateForward(primary);
        if (rep != null && !rep.equals(primary)) vertices.add(rep);
        for (Variable vertex : vertices) {
            for (Map.Entry<Variable, LinkNature> e : followGraph.graph().closure(vertex)) {
                LinkNature n = e.getValue();
                if (n != CONTAINS_AS_FIELD && n != OBJECT_GRAPH_CONTAINS && !n.isIdenticalToOrAssignedFromTo()) continue;
                // the owner itself, or what it is a field of ('n ≻ m', owner m.data); v may be a group's rep
                Set<Variable> ownerAndScopes = new HashSet<>(Util.scopeVariables(owner));
                ownerAndScopes.add(owner);
                Variable v = e.getKey();
                if (ownerAndScopes.contains(v)
                    || followGraph.graph().expandRepToMembers(v).anyMatch(ownerAndScopes::contains)) {
                    return true;
                }
            }
        }
        return false;
    }

    /*
     #181: the principle holds for hidden content that comes from type parameters (or an array's elements): the
     container's own code cannot modify a T. A type without type parameters may modify what it holds itself: 'e ->
     e.getValue().variableInfo()', the value an interface whose unannotated method counts as modifying, linked to e only
     as 'e ≻ $__rv0.§$' (TestConsumers, test2).
     */
    private static boolean hiddenContentOfTypeParameters(Variable owner) {
        ParameterizedType pt = owner.parameterizedType();
        if (pt == null) return false;
        if (pt.arrays() > 0) return true;
        TypeInfo ti = pt.typeInfo();
        return ti != null && !ti.typeParameters().isEmpty();
    }

    // a hidden-content face of primary itself: 'ts.§$', not 'ts.§m', not 'ts.f.§$'
    private static boolean hiddenContentFaceOf(Variable face, Variable primary) {
        return face instanceof FieldReference fr && primary.equals(fr.scopeVariable()) && Util.virtual(face)
               && !Util.isVirtualModification(face);
    }

    /*
     #181: every link of the builder that reaches into 'other' lands on one of other's own hidden-content faces
     ('c.§$ ≻ d.§$', 'c ≻ d.§$'), whose object is not modified itself (contentObjectModified), and at least one does;
     a link to a real field of other, a deeper face or a §m says something else is shared. A link to other itself (the derived 'c ≈ d') says nothing about what, and is skipped.
     */
    /*
     x ≈ y, x of a type that is immutable at least up to its hidden content (Charset and Path, abstract; also Object
     and an interface without state such as Serializable: 'oos.writeObject(o)'), and nothing links x to
     y but that '≈': all x has is its hidden content stored somewhere ('charset.§$ → oc.§$', next to 'out.§$ → oc.§$':
     'new OutputStreamWriter(out, charset)' keeps both). The '≈' says a third object holds the two; y is not in x's
     hidden content, which '∋', '≥', an assignment into 'x.§$' or a link to something under y would say (none of
     which this rule accepts). So what modifies y does not reach x; what modifies the holder still reaches x through
     x's own links, as before. ⛔ the constructor's modification of 'out' (#218), and before it any use of
     the writer ('w.write(..)', 'out.§m ≡ w.§m'), made the Charset parameter modified (TestShadowCloneBench:
     isEqual's two Charsets, TextFileWriter.write).
     */

    private boolean immutableStoredNextTo(Links.Builder builder, Variable other) {
        Variable primary = builder.primary();
        ParameterizedType pt = primary.parameterizedType();
        if (pt == null || pt.typeParameter() != null || pt.arrays() > 0
            || !new AnalysisHelper().typeImmutable(pt).isAtLeastImmutableHC()) return false;
        boolean any = false;
        for (Link l : builder) {
            if (l.linkNature() == SHARES_FIELDS) continue;
            // anything else that reaches y, or a link of x itself or of a real field of x: not this rule's
            if (l.to().equals(other) || Util.scopeVariables(l.to()).contains(other)) return false;
            if (!(l.from() instanceof FieldReference from) || !primary.equals(from.scopeVariable())
                || !Util.virtual(from) || Util.isVirtualModification(from)) return false;
            if (!l.linkNature().isIdenticalToOrAssignedFromTo()) return false;
            any = true;
        }
        return any;
    }

    private boolean sharesOnlyHiddenContentOf(Links.Builder builder, Variable other) {
        if (!hiddenContentOfTypeParameters(other)) return false;
        boolean any = false;
        for (Link l : builder) {
            Variable to = l.to();
            if (to.equals(other) || !Util.scopeVariables(to).contains(other)) continue;
            if (to instanceof FieldReference fr && other.equals(fr.scopeVariable()) && Util.virtual(to)
                && !Util.isVirtualModification(to) && contentObjectModified(to, other, modifiedNow) == null) {
                any = true;
                continue;
            }
            return false;
        }
        return any;
    }

    private boolean sharesModificationGroup(Variable modified, Variable container) {
        return followGraph.graph().eqGroups(modified).anyMatch(group -> group.members().stream()
                .map(Util::firstRealVariable).anyMatch(container::equals));
    }

    /*
     #104: the same decision when the group is with something else than the container. A for-each over a call's
     result ('for (C c : groups.get(k))') iterates '$__rv2 = $__rv1.iterator()', grouped '$__rv2.§m ☷{remove}
     $__rv1.§m' with the lookup's result, not with groups. next() modifies the iterator, not the collection it walks:
     a group whose pass set holds none of the causes keeps the modification to the iterator.
     */
    private boolean modificationStaysInGroup(Variable modified, Set<MethodInfo> causes) {
        return followGraph.graph().eqGroups(modified).anyMatch(group -> {
            Set<MethodInfo> pass = group.linkNature().pass();
            return !pass.isEmpty() && Collections.disjoint(pass, causes);
        });
    }

    /*
     #138 (merge of 376c6ddb with b7cbf009): 'items.§$s ≥ copy.§$s', copy's elements inside the object graph of
     items' elements ('items.stream().map(a -> a.statement())', then copied). The ≥ rule (#112) was made
     for a real object on the right ('≥ e'); for an element set only a modified ELEMENT of it reaches the owner, as
     for '∩' above. copy.clear() modifies copy, not the objects it held (TestMappedElements copyCleared, flags,
     flagsDirect).
     */

    // #224: the variables this evaluation modifies in their own fields only (Result.slotOnly)
    private Set<Variable> slotOnlyNow = Set.of();

    /*
     #224 (MethodModification.slotOnlyReceiver). x ≈ y, y modified this evaluation by a call
     that changed only y's own fields and named whatever else it modified. The objects x and y share are those the
     field-level links behind the ≈ reach on y's side ('lower.chrono → m.chrono'); when none of them, nor a field on
     the way down from y, is modified, y's modification does not reach x; when some are, x is modified for their
     causes. Returns null when the rule does not apply (not slot-only, nothing explains the ≈, x holds y itself), the
     causes of the modified shared objects otherwise, empty when there are none. Without a field-level link, nothing is
     known about what they share, as for sharesOnlyImmutable.
     */
    private Set<MethodInfo> slotOnlyShares(Links.Builder builder, Variable other, Map<Variable, Set<MethodInfo>> modified) {
        if (!slotOnlyNow.contains(other)) return null;
        Variable primary = builder.primary();
        boolean any = false;
        Set<MethodInfo> causes = new HashSet<>();
        for (Link l : builder) {
            if (other.equals(l.to()) && (l.from().equals(primary) || l.from() instanceof FieldReference ff
                                                                     && Util.scopeVariables(ff).contains(primary))) {
                // 'this.lower ≈ m': a field of the primary shares objects with y, it is not y; anything else to y
                // itself ('this.f ← m', 'this.f ≡ m') makes y's own fields the primary's
                if (l.linkNature() != SHARES_FIELDS) return null;
                any = true;
                continue;
            }
            if (!(l.from() instanceof FieldReference from) || !(l.to() instanceof FieldReference to)) continue;
            if (!Util.scopeVariables(from).contains(primary) || !Util.scopeVariables(to).contains(other)) continue;
            Variable v = to;
            while (v != null && !v.equals(other)) {
                Set<MethodInfo> c = modified.get(v);
                if (c == null) {
                    Variable real = Util.firstRealVariable(v);
                    if (real != null && !real.equals(other)) c = modified.get(real);
                }
                if (c != null) causes.addAll(c);
                v = v instanceof FieldReference fr ? fr.scopeVariable() : null;
            }
            if (v == null) return null;
            any = true;
        }
        return any ? causes : null;
    }

    private boolean elementOfFaceModified(Variable to) {
        if (!Util.virtual(to) || Util.isVirtualModification(to)) return true;
        return modifiedElementOf.containsKey(to);
    }

    private boolean notLinkedToModified(Links.Builder builder,
                                        Map<Variable, Set<MethodInfo>> modifiedVariablesAndTheirCause) {
        return notLinkedToModified(builder, modifiedVariablesAndTheirCause, false);
    }

    /**
     * @param structural the structural question (#25): a modified ELEMENT of the primary (∋) does not count, the
     *                   other natures do -- identity, assignment, a modified field of the primary (≻), shared fields (≈)
     */
    // DIAGNOSTIC (#174): MODTRACE=<fqn substring>. At every statement where a matching variable is (or stays)
    // modified, the link through which notLinkedToModified found the modification, and the variable's links.
    private static final String MOD_TRACE = Gate.get("MODTRACE");
    private Link traceLink;
    private String traceRule;

    private boolean notLinkedToModified(Links.Builder builder,
                                        Map<Variable, Set<MethodInfo>> modifiedVariablesAndTheirCause,
                                        boolean structural) {
        boolean result = notLinkedToModified0(builder, modifiedVariablesAndTheirCause, structural, null);
        if (MOD_TRACE != null && result) traceLink = null;
        if (MOD_TRACE != null && !result) traceRule = (structural ? "structural " : "") + traceLink.linkNature();
        return result;
    }

    // collect: null to decide (the first route that modifies), else the set the causes of every route are added to,
    // nothing else changed (causesThroughLinks)
    private boolean notLinkedToModified0(Links.Builder builder,
                                         Map<Variable, Set<MethodInfo>> modifiedVariablesAndTheirCause,
                                         boolean structural,
                                         Set<MethodInfo> collect) {
        Map<Variable, Set<MethodInfo>> elementOf = structural ? structurallyModifiedElementOf : modifiedElementOf;
        for (Link link : builder) {
            if (MOD_TRACE != null) traceLink = link;
            if (structural) {
                Set<MethodInfo> causes = holderElementModified(builder.primary(), link);
                if (causes != null) {
                    if (collect != null) {
                        collect.addAll(causes);
                        continue;
                    }
                    modifiedVariablesAndTheirCause.putIfAbsent(builder.primary(), causes);
                    return false;
                }
            }
            if (!structural && link.linkNature() == IS_IN_OBJECT_GRAPH && !modifiedElementFields.isEmpty()
                && modifiedVariablesAndTheirCause == modifiedNow && canBeModified(builder.primary())
                && (NO_CO_ELEMENT_FIELD_IMMUTABLE || !immutableButForSubclass(Util.firstRealVariable(link.from())))) {
                /*
                 #218 plan (a): 'put(a, o)' adds 'new Box(a)' to o in a callee, the caller then modifies 'o.get(0)' at
                 its field 'lines'. The caller knows only '0:a ≤ o.§es': a is somewhere in the object graph of o's
                 elements, without the path. An element modified in one of its fields may have modified a, deeply.
                 Over-approximates when an element holds several objects. Gate NOCOELEMENTFIELD.
                 */
                Map<List<FieldInfo>, Set<MethodInfo>> paths = modifiedElementFields.get(link.to());
                if (paths != null) {
                    Set<MethodInfo> causes = paths.values().stream().flatMap(Set::stream)
                            .collect(Collectors.toUnmodifiableSet());
                    if (collect != null) {
                        collect.addAll(causes);
                        continue;
                    }
                    modifiedVariablesAndTheirCause.putIfAbsent(builder.primary(), causes);
                    return false;
                }
            }
            if (link.linkNature() == IS_ELEMENT_OF && !elementOf.isEmpty()) {
                Set<MethodInfo> causes = elementOf.get(link.to());
                if (causes != null) {
                    if (collect != null) {
                        collect.addAll(causes);
                        continue;
                    }
                    // #113: a co-element of a modified element (see modifiedElementOf)
                    modifiedVariablesAndTheirCause.putIfAbsent(builder.primary(), causes);
                    return false;
                }
            }
            if (!structural && !NO_OBJECT_GRAPH_MOD && link.linkNature() == OBJECT_GRAPH_OVERLAPS
                && !modifiedElementOf.isEmpty()
                && Util.virtual(link.from()) && !Util.isVirtualModification(link.from())
                && Util.virtual(link.to()) && !Util.isVirtualModification(link.to())
                && mutableElements(link.from())
                && (Util.elementsMayOverlap(link.from(), link.to())
                    || Util.elementsMayHold(link.from(), link.to()))) {
                Set<MethodInfo> causes = modifiedElementOf.get(link.to());
                if (causes != null) {
                    if (collect != null) {
                        collect.addAll(causes);
                        continue;
                    }
                    // #134: 'x.map.§$$s[-2] ∩ rv.§$s', rv filled with the elements of one of the field's values
                    // (addAll, add per element), and an element of rv modified: it may be one of x's, so x is
                    // modified, deeply, as for the copy's '≥' below. A modification of rv itself does not count.
                    // #138: or rv's elements may be objects inside x's elements ('sts.§$s ∩ items.§$s', sts
                    // collected with 'items.stream().map(a -> a.statement())'): modifying one modifies x deeply.
                    modifiedVariablesAndTheirCause.putIfAbsent(builder.primary(), causes);
                    return false;
                }
            }
            if (!structural && (link.linkNature().isIdenticalToOrAssignedFromTo() || link.linkNature() == CONTAINS_AS_FIELD)
                && hiddenContentFaceOf(link.from(), builder.primary())
                && !Util.isVirtualModification(link.to())) {
                /*
                 #181: 'ts.§$ → e.§$', primary's hidden content the same object as e's, and that object modified this
                 evaluation ('t ← e.§$', 't.dest.add(..)'): primary is modified in its hidden content. e itself need
                 not be: its modification through 't' is decided by the assignment rule below, which completes nothing
                 (a for-loop over a C# enumerator, 'Optional.ofNullable(ref.get()).get()'). Or 'states.§$ ≻
                 state.arriving.§$', an element's field holding that object: the element is modified, so primary is,
                 deeply; decided here, not by waiting for state.arriving's own verdict (the order of the variables).
                 */
                // the face of another holder ('e.§$'), or a real variable holding the same object ('ts.§$ → $__rv1',
                // passed on to 'o.§$' and out to 't')
                Variable owner = Util.virtual(link.to()) ? Util.firstRealVariable(link.to()) : link.to();
                Set<MethodInfo> causes = contentObjectModified(link.to(), owner, modifiedVariablesAndTheirCause);
                if (causes != null) {
                    if (collect != null) {
                        collect.addAll(causes);
                        continue;
                    }
                    modifiedVariablesAndTheirCause.putIfAbsent(builder.primary(), causes);
                    return false;
                }
            }
            Variable toReal = Util.firstRealVariable(link.to());
            Set<MethodInfo> causesOfModification = modifiedVariablesAndTheirCause.get(toReal);
            if (causesOfModification == null) causesOfModification = modifiedAsGroupSibling(toReal,
                    modifiedVariablesAndTheirCause);
            if (causesOfModification == null && !structural && modifiedVariablesAndTheirCause == modifiedNow) {
                causesOfModification = modifiedAsCoElementField(toReal);
            }
            // an object of an immutable type reads modified (passed to an @Modified parameter) but is not: nothing
            // it is linked to is modified through it (canBeModified)
            if (causesOfModification != null && canBeModified(toReal)) {
                LinkNature ln = link.linkNature();
                if (ln.isIdenticalTo()
                    && link.to() instanceof FieldReference fr
                    && Util.isVirtualModificationField(fr.fieldInfo())
                    && (ln.pass().isEmpty() || !Collections.disjoint(ln.pass(), causesOfModification))) {
                    // x.§m ≡ y.§m
                    // pass = see Iterable, whose iterator() method is @Independent(hc = true, except = "remove")

                    if (collect != null) {
                        collect.addAll(causesOfModification);
                        continue;
                    }
                    // because we're processing the variables in order, adding to the map here provides the completion
                    modifiedVariablesAndTheirCause.put(builder.primary(), causesOfModification);
                    return false;
                }
                /*
                 #147: 'e.§$$.§$ ← $__rv3', the primary's hidden content assigned from a modified object (an entry's
                 value, out of getValue()): the primary is modified in its hidden content, deeply.
                 */
                // (the modified variable itself, not a field of one: 'r.element = x' modifies r, not the object
                // r.element held -- TestKotlinLinkFunctions.varAssignedInLambda, 'xs.§$s ← r.element')
                if (!structural && !Util.NO_ELEMENTS_MAY_HOLD && ln == IS_ASSIGNED_FROM
                    && link.to().equals(toReal)
                    && Util.virtual(link.from()) && !Util.isVirtualModification(link.from())
                    && builder.primary().equals(Util.firstRealVariable(link.from()))) {
                    if (collect != null) {
                        collect.addAll(causesOfModification);
                        continue;
                    }
                    hiddenContentHolders.putIfAbsent(builder.primary(), causesOfModification);
                    modifiedVariablesAndTheirCause.putIfAbsent(builder.primary(), causesOfModification);
                    return false;
                }
                Set<MethodInfo> shared = ln == SHARES_FIELDS
                        ? slotOnlyShares(builder, toReal, modifiedVariablesAndTheirCause) : null;
                if (shared != null) {
                    // #224: y modified in its own fields only: 'm = lower.toMutable(); m.setZone(z)' leaves lower
                    // alone, unless an object the two share is modified, for the reasons that one is
                    if (shared.isEmpty()) continue;
                    if (collect != null) {
                        collect.addAll(shared);
                        continue;
                    }
                    modifiedVariablesAndTheirCause.putIfAbsent(builder.primary(), shared);
                    return false;
                }
                if (ln == SHARES_FIELDS && (sharesOnlyImmutable(builder, link.to()) || linksOnlyThroughValues(builder))) {
                    // x ≈ y, and every field-level link behind it carries an immutable value: nothing the two share
                    // can change, so y's modification does not reach x (analyzer TestSetterArgumentNotModified)
                    continue;
                }
                if (ln == SHARES_FIELDS && immutableStoredNextTo(builder, toReal)) {
                    // x ≈ y only because a third object holds both, x of an immutable type: y's modification is
                    // not x's ('new OutputStreamWriter(out, charset)')
                    continue;
                }
                if (ln == SHARES_FIELDS && structurallyModifiedNow.containsKey(toReal)
                    && sharesOnlyHiddenContentOf(builder, toReal)) {
                    // #181: x ≈ y only through y's hidden content ('d.set(c.get().text)': c.§$ ≻ d.§$), and y modified
                    // itself: what y holds is not touched
                    continue;
                }
                if (ln == CONTAINS_AS_FIELD && (elementItselfModified(link.to(), toReal) || containsOwner(builder.primary(), toReal))
                    || ln == SHARES_FIELDS // see impl/TestInstanceOf,2
                    || ln == CONTAINS_AS_MEMBER && !structural && elementItselfModified(link.to(), toReal)
                    // CodeLaser/maddi-mod#152: '∋?', a tentative element ('lst.§$s ∋? e', e an element of a copy of
                    // lst's elements filled in a loop, 'ret.§$s ~ lst.§$s'): e may be one of lst's elements, so
                    // modifying it modifies lst deeply, as '∋' does. Gate NOTENTATIVEELEMENTMOD
                    || ln == COULD_CONTAIN_AS_MEMBER && !structural && !NO_TENTATIVE_ELEMENT_MOD
                       && elementItselfModified(link.to(), toReal)
                    // #117: structurally too, when the element may be the object of an accessible field of the
                    // container's owner ('sequence.stats.§$s ∋ current', and St.first points to stats.get(0))
                    || ln == CONTAINS_AS_MEMBER && structural
                       && elementItselfModified(link.to(), toReal)
                       && mayAliasAccessibleField(builder.primary(), link.from(), toReal)
                    // #112: 'x.map.§$$s[-2] ≥ e', e from inside the object graph of the field's hidden content (an
                    // element of a copy of one of its values): modifying it modifies x deeply, as ∋ does
                    || ln == OBJECT_GRAPH_CONTAINS && !structural && !NO_OBJECT_GRAPH_MOD
                       && !sharesModificationGroup(toReal, builder.primary())
                       && !modificationStaysInGroup(toReal, causesOfModification)
                       && elementOfFaceModified(link.to())
                    // #62: 'this.map.§$$s[-2] ∩ tags', tags, a whole object, among the elements of the container: a
                    // for-each over map.values() ends up there, the view's element field (§$s, from V) and the
                    // iterated one (§$ss, from Set<String>) differing. Modifying tags modifies the map deeply.
                    || ln == OBJECT_GRAPH_OVERLAPS && !structural && !NO_VIEW_ELEMENT_MOD
                       && (overlapsAsElement(builder.primary(), link, toReal)
                           || hiddenContentHolders.containsKey(toReal) && holdsElement(builder.primary(), link, toReal))
                       && !sharesModificationGroup(toReal, builder.primary())) {
                    // the completion, as for ≡ above: a later variable holding this one as an element (∋) is
                    // modified in turn. vlist.get(i).put(..) modifies vlist through its element, and versions,
                    // which holds vlist, through vlist (CodeLaser/maddi-mod#62)
                    if (collect != null) {
                        collect.addAll(causesOfModification);
                        continue;
                    }
                    modifiedVariablesAndTheirCause.putIfAbsent(builder.primary(), causesOfModification);
                    return false;
                }
                // the following rule is only valid for variables of non-abstract types (those that have no §m)
                // in particular, it is NOT valid for arrays and unbound type parameters
                if (ln == IS_ASSIGNED_TO) {
                    ParameterizedType pt = toReal.parameterizedType();
                    if (!Util.needsVirtual(pt)) {
                        Value.Immutable immutable = new AnalysisHelper().typeImmutable(pt);
                        if (!immutable.isAtLeastImmutableHC()) {
                            if (collect == null) return false;
                            collect.addAll(causesOfModification);
                        }
                    }
                }
            }
        }
        return true;
    }
}
