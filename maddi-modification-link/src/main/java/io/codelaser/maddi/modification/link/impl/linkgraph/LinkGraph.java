package io.codelaser.maddi.modification.link.impl.linkgraph;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.translate.TranslationMap;
import io.codelaser.maddi.cst.api.variable.DependentVariable;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.This;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.LinkNatureImpl;
import io.codelaser.maddi.modification.link.impl.graph.DegradedAnalysisException;
import io.codelaser.maddi.modification.link.impl.localvar.IntermediateVariable;
import io.codelaser.maddi.modification.link.impl.translate.VariableTranslationMap;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTable;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTableBuilder;
import io.codelaser.maddi.modification.link.vf.VirtualFieldComputer;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.variable.Link;
import io.codelaser.maddi.modification.prepwork.variable.Links;
import io.codelaser.maddi.modification.prepwork.variable.ReturnVariable;
import io.codelaser.maddi.modification.prepwork.variable.impl.LinksImpl;

public class LinkGraph {
    final Runtime runtime;
    final boolean checkDuplicateNames;
    final Graph graph;
    final MakeGraph makeGraph;
    private VertexTableBuilder vertexIds;

    public LinkGraph(Runtime runtime,
                     boolean checkDuplicateNames,
                     Graph graph,
                     MakeGraph makeGraph) {
        this.checkDuplicateNames = checkDuplicateNames;
        this.graph = graph;
        this.makeGraph = makeGraph;
        this.runtime = runtime;
        GraphTap.Factory factory = GraphTap.Install.factory();
        if (factory != null) graph.tap = factory.created(this);
    }

    // for a tap that mirrors the graph and has to ask what this graph asks of the types
    public Runtime runtime() {
        return runtime;
    }

    // for a tap that mirrors the graph and makes the fields this graph makes (CanonicalVirtuals, VirtualFieldComputer)
    public MakeGraph makeGraph() {
        return makeGraph;
    }

    public Graph graph() {
        return graph;
    }

    /**
     * The variables of this graph as integer ids: one table for the method's whole computation, made on first use.
     * The fields its derivations make are those {@link MakeGraph} and {@link VariableTranslationMap} make.
     */
    public VertexTableBuilder vertexIds() {
        if (vertexIds == null) {
            vertexIds = new VertexTableBuilder(new VertexTable());
            vertexIds.table().setTypeOrder(vertexIds.typeOrder(runtime));
            vertexIds.table().setFieldMaker(vertexIds.fieldMaker(runtime,
                    new VirtualFieldComputer(makeGraph.javaInspector())));
        }
        return vertexIds;
    }

    private static final Logger LOGGER = LoggerFactory.getLogger(LinkGraph.class);

    // see TestModificationParameter, a return variable with the same name as a local variable
    private static String stringForDuplicate(Variable v) {
        if (v instanceof ReturnVariable) return "rv " + v;
        if (v instanceof ParameterInfo pi) return pi.methodInfo().name() + ":" + pi.index();
        // 'f()[i]' has no array variable (Util.primary): it prints as itself, below
        if (v instanceof DependentVariable dv && dv.arrayVariable() != null && dv.indexVariable() != null) {
            return stringForDuplicate(dv.arrayVariable()) + "[" + stringForDuplicate(dv.indexVariable()) + "]";
        }
        if (v instanceof FieldReference fr && fr.scopeVariable() != null) {
            return stringForDuplicate(fr.scopeVariable()) + "." + fr.fieldInfo().variableName();
        }
        // as the links print it: a scope that is no variable with its position (#198)
        if (v instanceof FieldReference fr && !fr.scopeIsThis()) {
            return Util.nonVariableScope(fr) + "." + fr.fieldInfo().variableName();
        }
        return v.toString();
    }

    //-------------------------------------------------------------------------------------------------

    /*
     Write the links in terms of variables that we have, removing the temporarily created ones.
     Ensure that we use the variables and not their virtual fields.
     Ensure that v1 == v2 also means that v1.ts == v2.ts, v1.$m == v2.$m, so that these connections can be made.
     Filtering out ? links is done in followGraph.
     */
    /*
     DEADLOCALS (experiment): variables that leave the graph between two statements, with their fields and
     their places in the groups, as the variables of a sub-block do at the end of compute.
     */
    public void removeLeavingScope(Set<Variable> locals, String statementIndex) {
        // with every field and element of them the graph holds: the variable data lists those of a sub-block's
        // locals one by one, here only the locals are given
        Set<Variable> toRemove = new java.util.HashSet<>(locals);
        for (Variable v : graph.variables()) {
            if (locals.contains(Graph.root(Util.firstRealVariable(v)))) toRemove.add(Util.firstRealVariable(v));
        }
        graph.forgetMembers(locals);
        graph.liftElementsLeavingScope(toRemove, statementIndex);
        graph.dropDetached(toRemove);
        graph.evictReassignedSources(toRemove, statementIndex);
        graph.dropReassignedFaces(toRemove, statementIndex);
        Set<Variable> allToRemove = graph.variables().stream()
                .filter(v -> toRemove.contains(Util.firstRealVariable(v)))
                .collect(Collectors.toUnmodifiableSet());
        if (!allToRemove.isEmpty()) {
            graph.removeInternal(allToRemove);
        }
        Set<Variable> allToRemove2 = graph.eqVariables()
                .filter(v -> toRemove.contains(Util.firstRealVariable(v)))
                .collect(Collectors.toUnmodifiableSet());
        if (!allToRemove2.isEmpty()) {
            graph.removeEquivalence(allToRemove2);
        }
    }

    /*
     Links that hold before a block inside an expression is linked: the pattern binding of a switch expression's
     arm (ExpressionVisitor.evaluateSwitchEntry). The statement's own compute comes after the block.
     */
    public void addBeforeBlock(String statementIndex, Links links) {
        if (links.isEmpty()) return;
        for (Link link : links) {
            graph.addStatementLink(link.from(), link.linkNature(), link.to(), statementIndex, link.mediated());
        }
        int rounds = 0;
        while (makeGraph.expandGraph(statementIndex, Set.of())) {
            if (++rounds > 30) throw new DegradedAnalysisException(DegradedAnalysisException.Reason.EXPANSION_ROUNDS);
        }
    }

    public void compute(String statementIndex,
                        Map<Variable, Links> newLinks,
                        Set<Variable> toRemove,
                        TranslationMap replaceConstants,
                        Map<Variable, Set<MethodInfo>> modifiedInThisEvaluation) {
        if (graph.tap != null) {
            graph.tap.compute(statementIndex, newLinks, toRemove, replaceConstants, modifiedInThisEvaluation);
        }
        graph.dropDetached(toRemove);
        graph.evictReassignedSources(toRemove, statementIndex);
        graph.dropReassignedFaces(toRemove, statementIndex);
        Set<Variable> allToRemove = graph.variables().stream()
                .filter(v -> toRemove.contains(Util.firstRealVariable(v)))
                .collect(Collectors.toUnmodifiableSet());
        if (!allToRemove.isEmpty()) {
            graph.removeInternal(allToRemove);
        }
        Set<Variable> allToRemove2 = graph.eqVariables()
                .filter(v -> toRemove.contains(Util.firstRealVariable(v)))
                .collect(Collectors.toUnmodifiableSet());
        if (!allToRemove2.isEmpty()) {
            graph.removeEquivalence(allToRemove2);
        }

        Reduce r = reduceLinks(newLinks);
        Links carried = carriedReturn;
        carriedReturn = null;
        if (r != null && r.clear != null) {
            graph.clear(r.clear, statementIndex);
        }
        Map<Variable, Links> newLinks2 = r == null ? respellSelfReassignment(newLinks) : r.newLinks;
        if (r != null && r.clear instanceof ReturnVariable && carried != null) {
            // see carryReturn: the earlier returns' values, next to this statement's
            Links now = newLinks2.get(r.clear);
            newLinks2 = new HashMap<>(newLinks2);
            newLinks2.put(r.clear, now == null ? carried : now.merge(carried));
        }
        List<Link> statementLinks = new ArrayList<>();
        newLinks2.entrySet()
                .stream()
                .filter(e -> !(e.getKey() instanceof This))
                .filter(e -> e.getValue().primary() != null)
                .sorted(Map.Entry.comparingByKey(Variable::compareTo))
                .forEach(e -> e.getValue().translate(replaceConstants).forEach(statementLinks::add));
        // a recipient of several values in this statement forms no group with them (Graph.markMultiValuedRecipients)
        graph.markMultiValuedRecipients(statementLinks, toRemove);
        if (io.codelaser.maddi.modification.link.impl.Gate.get("TRACEVAR") != null) {
            String tv = io.codelaser.maddi.modification.link.impl.Gate.get("TRACEVAR");
            var m = io.codelaser.maddi.modification.link.impl.LinkComputerImpl.currentMethod();
            for (var e : newLinks.entrySet()) {
                if (e.getValue().toString().contains(tv)) {
                    System.out.println("TRACE input " + statementIndex + " " + e.getKey() + ": " + e.getValue()
                                       + "   in " + (m == null ? "?" : m.fullyQualifiedName()));
                }
            }
            for (Link link : statementLinks) {
                if (link.toString().contains(tv)) {
                    System.out.println("TRACE stmtlink " + statementIndex + " " + link.from() + " " + link.linkNature()
                                       + " " + link.to() + "   in " + (m == null ? "?" : m.fullyQualifiedName()));
                }
            }
        }
        if (Graph.STATEMENT_ORDER) Graph.statementOrder(statementLinks, Link::from, Link::to, Link::linkNature);
        if (Graph.EDGE_ORDER_LINKS) java.util.Collections.reverse(statementLinks);
        if (Graph.GROUPS_FIRST) {
            // the assignments that make or join a group before every other link, each part in its own order:
            // a link then names a variable by the group it ends the statement in (notes section 37)
            List<Link> grouping = new ArrayList<>();
            List<Link> others = new ArrayList<>();
            for (Link link : statementLinks) (graph.formsGroup(link.from(), link.linkNature(), link.to()) ? grouping : others).add(link);
            // GROUPSFIRST=sorted (a test of the cause, not a remedy): the group-forming part in one order whatever
            // the order it came in; what then still differs between edge orders is not the order within this part
            if (Graph.GROUPS_SORTED) {
                grouping.sort(java.util.Comparator.comparing((Link l) -> l.from().fullyQualifiedName())
                        .thenComparing(l -> l.to().fullyQualifiedName()).thenComparing(l -> l.linkNature().toString()));
            }
            if (Graph.GROUPS_DEPTH) Graph.shallowFirst(grouping, Link::from, Link::to);
            statementLinks.clear();
            statementLinks.addAll(grouping);
            statementLinks.addAll(others);
            if (Graph.GROUPS_BATCH) graph.beforeGroupForming(grouping.stream().map(Link::from).toList(), statementIndex);
        }
        for (Link link : statementLinks) {
            graph.addStatementLink(link.from(), link.linkNature(), link.to(), statementIndex, link.mediated());
        }
        if (Graph.GROUPS_BATCH) graph.afterGroupForming();

        boolean change = true;
        int cycleProtection = 0;
        while (change) {
            ++cycleProtection;
            if (cycleProtection > 30) {
                // NOTE: a class in the maddi code base needs >10 rounds, camel's generated bulk-converter
                // loaders >20. Keeping the partial graph is NOT an option (its size makes everything
                // downstream minutes-slow: measured 5s -> 30min on camel-base); the throw is caught at the
                // method level, which degrades to a SHALLOW summary (LinkComputerImpl.doMethod).
                throw new DegradedAnalysisException(DegradedAnalysisException.Reason.EXPANSION_ROUNDS);
            }
            change = makeGraph.expandGraph(statementIndex, modifiedInThisEvaluation.keySet());
        }
        if (LOGGER.isDebugEnabled()) {
            LOGGER.debug("Bi-directional graph for local:\n{}\n{}", graph.engine().printClosure(),
                    graph.printEquivalence(LinkGraph::vertexPrinter));
        }
        checkNames();
    }

    /*
     The duplicate-name check used to be written inline as a size-vs-distinct-count comparison, so when it
     failed it threw an AssertionError carrying NOTHING -- and the throw is caught per method
     (LinkComputerImpl.doMethod), which degrades that method to a SHALLOW summary without a word about why.
     Measured on the OpenSearch DAG corpus on 2026-08-26: 25,143 of 170,191 methods lost their link facts
     entirely and 177,379 statements degraded, every one here, every one reported as `null`. An assertion
     that fires fifty thousand times and names nothing cannot be acted on, so it now names the collision.
     */
    final void checkNames() {
        assert !checkDuplicateNames || duplicateNames().isEmpty() : duplicateNameReport();
        if (io.codelaser.maddi.modification.link.vf.VirtualNameCensus.ON) {
            io.codelaser.maddi.modification.link.vf.VirtualNameCensus.references(graph.variables());
        }
    }

    private Map<String, List<Variable>> duplicateNames() {
        // stage 5: two of one name are two when their identities differ; the tokens tell them apart
        Map<String, List<Variable>> byName = graph.variables().stream()
                .collect(Collectors.groupingBy(v -> stringForDuplicate(v)
                        + io.codelaser.maddi.modification.link.vf.CanonicalVirtuals.chainToken(v)));
        return byName.entrySet().stream().filter(e -> e.getValue().size() > 1)
                .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    private String duplicateNameReport() {
        return "graph.size()=" + graph.size() + ", distinct printed names="
               + graph.variables().stream().map(LinkGraph::stringForDuplicate).distinct().count()
               + "; colliding: " + duplicateNames().entrySet().stream()
                       .map(e -> e.getKey() + " <- " + e.getValue().stream().map(v -> v.getClass().getSimpleName()
                               + "(" + v + identityDetail(v) + ")").collect(Collectors.joining(", ")))
                       .sorted().collect(Collectors.joining(" | "));
    }

    // two variables of one name differ in a field's identity: say which, and in what
    private static String identityDetail(Variable v) {
        if (!(v instanceof io.codelaser.maddi.cst.api.variable.FieldReference fr)) return "";
        var fi = fr.fieldInfo();
        if (fi.identity() == null && !(fr.scopeVariable() instanceof io.codelaser.maddi.cst.api.variable.FieldReference)) {
            return "";
        }
        return " [" + fi.identity() + " " + fi.type().detailedString() + " " + fi.type().nullable()
               + " owner " + fi.owner().fullyQualifiedName() + "@" + Integer.toHexString(System.identityHashCode(fi.owner()))
               + " scope type " + (fr.scope() == null ? null : fr.scope().parameterizedType().detailedString())
               + (fr.scopeVariable() != null ? " scope:" + identityDetail(fr.scopeVariable()) : "") + "]";
    }

    private final Set<IntermediateVariable> intermediateVariablesRemoved = new HashSet<>();

    /*
     The direct form of reduceLinks' old-value respelling: 'n = n.next' arrives as 'n ← n.next' (no intermediate to
     reduce), and mergeEdgeBi takes 'n' out of its group before it looks at 'n.next'. Every spelling of n's faces
     on a right-hand side, and every other entry about them, is the OLD value: respell those on a sibling of n's
     group. n's own left-hand faces ('n.§m' as a from) are the NEW value and stay.
     */
    private Map<Variable, Links> respellSelfReassignment(Map<Variable, Links> newLinks) {
        if (Gate.isSet("NOOLDVALUE")) return newLinks;
        Map<Variable, Links> res = newLinks;
        for (Map.Entry<Variable, Links> entry : newLinks.entrySet()) {
            Variable target = entry.getKey();
            boolean selfAssigned = false;
            for (Link l : entry.getValue().linkSet()) {
                selfAssigned |= l.linkNature() == LinkNatureImpl.IS_ASSIGNED_FROM && l.from().equals(target)
                                && !l.to().equals(target) && Util.isPartOf(target, l.to());
            }
            if (!selfAssigned) continue;
            Variable alias = graph.survivingAlias(target);
            if (alias == null) continue;
            VariableTranslationMap oldValue = new VariableTranslationMap(runtime).put(target, alias);
            Map<Variable, Links> next = new HashMap<>();
            for (Map.Entry<Variable, Links> e : res.entrySet()) {
                if (e.getKey().equals(target)) {
                    Links.Builder builder = new LinksImpl.Builder(target);
                    for (Link l : e.getValue().linkSet()) {
                        Variable to = Util.isPartOf(target, l.to()) ? oldValue.translateVariableRecursively(l.to())
                                : l.to();
                        builder.add(l.from(), l.linkNature(), to, l.mediated());
                    }
                    next.put(target, builder.build());
                } else {
                    Variable key = Util.isPartOf(target, e.getKey())
                            ? oldValue.translateVariableRecursively(e.getKey()) : e.getKey();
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
    private Links carriedReturn;

    public void carryReturn(Links linksBeforeThisStatement) {
        if (graph.tap != null) graph.tap.carryReturn(linksBeforeThisStatement);
        if (NO_CARRY_RETURN || linksBeforeThisStatement == null || linksBeforeThisStatement.primary() == null) return;
        // the values only ('rv ← n', 'rv ← null'): what holds of a value's faces comes with the value, and a face
        // link of the return variable ('rv.§m ≡ 0:in.§m') next to this statement's own turned into 'rv.§m ≡ rv.§m'
        Variable rv = linksBeforeThisStatement.primary();
        Links.Builder builder = new LinksImpl.Builder(rv);
        for (Link l : linksBeforeThisStatement.linkSet()) {
            if (l.from().equals(rv) && l.linkNature() == LinkNatureImpl.IS_ASSIGNED_FROM
                && !(Util.primary(l.to()) instanceof IntermediateVariable) && !rv.equals(Util.primary(l.to()))) {
                builder.add(l.from(), l.linkNature(), l.to(), l.mediated());
            }
        }
        Links kept = builder.build();
        carriedReturn = kept.isEmpty() ? null : kept;
    }

    private record Reduce(Map<Variable, Links> newLinks, Variable clear) {
    }

    // gate REDUCEBYOBJECT: the key of the intermediate's own links compared by object, as before. An equal variable in
    // another object kept its key: its links, now about the target, entered the graph in the intermediate's place in
    // the order, and another group was the first one (NODE_FLOOR in TestGraphShadow).
    private static final boolean REDUCE_BY_OBJECT = Gate.isSet("REDUCEBYOBJECT");

    private static boolean isSource(Variable key, Variable source) {
        return REDUCE_BY_OBJECT ? key == source : key.equals(source);
    }

    private Reduce reduceLinks(Map<Variable, Links> newLinks) {
        Variable source = null; // iis ← $__c0  == target ← source
        Variable target = null;
        Links skip = null;
        VariableTranslationMap vtm = new VariableTranslationMap(runtime);
        for (Map.Entry<Variable, Links> entry : newLinks.entrySet()) {
            Links links = entry.getValue();
            if (links.size() == 1) {
                Link link = links.link(0);
                if (link.linkNature() == LinkNatureImpl.IS_ASSIGNED_FROM
                    && link.to() instanceof IntermediateVariable iv
                    && intermediateVariablesRemoved.add(iv)) {
                    source = iv;
                    target = link.from();
                    skip = links;
                    vtm.put(source, target);
                    break;
                }
            }
        }
        if (source == null) return null;
        // the intermediate's links become target's: so does a containment the call site marked genuine on it
        // ('w = parent.getWrapper()', ExpressionVisitor, CodeLaser/maddi-mod#80)
        graph.markPatternBindingAliasInternal(source, target);
        // 'node = node.next': until the reduction below, every spelling of 'target' (and of its faces) in this
        // statement's links is the OLD value, the new one is still the intermediate. compute() clears 'target'
        // before the links go in, so those spellings would land on fresh vertices, unrelated to anything: the
        // walk loses where it came from (CodeLaser/maddi-mod#72, 4a). Respell them on a sibling of target's
        // shared group, which survives the clear and carries the same facts.
        Variable oldValueAlias = Gate.isSet("NOOLDVALUE") ? null : graph.survivingAlias(target);
        VariableTranslationMap oldValue = oldValueAlias == null ? null
                : new VariableTranslationMap(runtime).put(target, oldValueAlias);
        Map<Variable, Links> res = new HashMap<>();
        for (Map.Entry<Variable, Links> entry : newLinks.entrySet()) {
            if (skip != entry.getValue()) {
                Variable key = entry.getKey();
                Links old = entry.getValue();
                if (oldValue != null && !isSource(key, source) && Util.isPartOf(target, key)) {
                    key = oldValue.translateVariableRecursively(key);
                }
                if (oldValue != null) old = old.translate(oldValue);
                Variable v = isSource(key, source) ? target : key;
                Links links = old.translate(vtm);
                res.put(v, links);
            } else if (source instanceof IntermediateVariable iv && iv.isNewObject()
                       && Util.primary(target) instanceof ReturnVariable) {
                // the reduced pair 'method ← $__c(new URL(...))' carries the FRESH-OBJECT fact: a return
                // value that is a fresh (unanalyzable) object must not end up looking like a parameter
                // identity. Record it side-band for handleReturnVariable's '← $_v' marker — NOT as a graph
                // edge: a shared $_v graph vertex acts as a closure hub (TestParSeqLinkBench 0.9s -> 3-19s).
                graph.markFreshObjectReturn(Util.primary(target));
            }
        }
        return new Reduce(res, target);
    }

    public static String vertexPrinter(Variable variable) {
        if (variable instanceof ParameterInfo pi) {
            return pi.isUnnamed() ? "_" : pi.index() + ":" + pi.name();
        }
        if (variable instanceof FieldReference fr && fr.scopeVariable() != null) {
            return vertexPrinter(fr.scopeVariable()) + "." + fr.fieldInfo().variableName();
        }
        return variable.simpleName();
    }

    /*
     For the digests (SVCANONDIGEST): as vertexPrinter, and an element or a slice by its array as the vertex has
     it. A dependent variable's simple name is made from its array's simple name when it is created, and two
     fields that are one vertex (the names of a virtual field, 'x.§<$$>s' written '§$vs' or '§e$s') have two; the
     vertex is the one that arrived first, so that name followed the order of the edges (Guava, 17 statements).
     Likewise 'this' by its type.
     */
    public static String canonicalVertexPrinter(Variable variable) {
        if (variable instanceof DependentVariable dv && dv.arrayVariable() != null) {
            String index = dv.indexVariable() != null ? canonicalVertexPrinter(dv.indexVariable())
                    : String.valueOf(dv.indexExpression());
            return canonicalVertexPrinter(dv.arrayVariable()) + "[" + index + "]";
        }
        if (variable instanceof FieldReference fr && fr.scopeVariable() != null) {
            return canonicalVertexPrinter(fr.scopeVariable()) + "." + fr.fieldInfo().variableName();
        }
        if (variable instanceof io.codelaser.maddi.cst.api.variable.This thisVar) {
            // 'super' and 'this' of one type are one vertex (its name is the type's and '.this'): Guava's
            // MapRetrievalCache.get had 'super.cacheEntry' in one order and 'this.cacheEntry' in the other
            return thisVar.typeInfo().simpleName() + ".this";
        }
        return vertexPrinter(variable);
    }

}
