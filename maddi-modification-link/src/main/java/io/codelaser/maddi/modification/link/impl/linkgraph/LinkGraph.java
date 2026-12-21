package io.codelaser.maddi.modification.link.impl.linkgraph;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BinaryOperator;
import java.util.function.IntUnaryOperator;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.modification.prepwork.variable.ReturnVariable;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.link.vf.VirtualFieldComputer;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.DependentVariable;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.translate.TranslationMap;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.inspection.api.integration.JavaInspector;
import io.codelaser.maddi.modification.link.impl.LinkNatureImpl;
import io.codelaser.maddi.modification.link.impl.graph.DegradedAnalysisException;
import io.codelaser.maddi.modification.link.impl.graph.IncrementalFixpointEngine;
import io.codelaser.maddi.modification.link.impl.idgraph.IdComposite;
import io.codelaser.maddi.modification.link.impl.idgraph.IdGraph;
import io.codelaser.maddi.modification.link.impl.idgraph.IdLinkGraph;
import io.codelaser.maddi.modification.link.impl.idgraph.IdLinks;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTable;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTableBuilder;
import io.codelaser.maddi.modification.prepwork.variable.LinkNature;
import io.codelaser.maddi.modification.prepwork.variable.Links;
import io.codelaser.maddi.modification.link.impl.Gate;

/** One method's link graph, for callers that speak in variables: the computation is {@link IdLinkGraph}'s; see {@link Graph}. */
public final class LinkGraph {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(LinkGraph.class);

    private final Runtime runtime;
    private final boolean checkDuplicateNames;
    private final Graph graph;
    private final IdLinkGraph ids;
    private final VertexTable table;

    /**
     * @param methodName   the method whose links this graph computes, for traces
     * @param valid        the labels the closure keeps ({@code Options.objectGraphLinks})
     * @param nullTerminal {@code Options.nullConstantReturns}, see {@link IdComposite}
     * @param implicit     whether '∩' is computed per statement (#92)
     * @param altSourcesOff no alternatives: the retry after a work ceiling, see {@link Graph#alternativesMarked}
     */
    public static LinkGraph create(JavaInspector javaInspector, String methodName, boolean checkDuplicateNames,
                                           BinaryOperator<LinkNature> best, Predicate<LinkNature> valid,
                                           boolean nullTerminal, boolean implicit, boolean altSourcesOff) {
        return new LinkGraph(javaInspector, methodName, checkDuplicateNames, new Graph(javaInspector.runtime()),
                best, valid, nullTerminal, implicit, altSourcesOff);
    }

    private LinkGraph(JavaInspector javaInspector, String methodName, boolean checkDuplicateNames, Graph graph,
                              BinaryOperator<LinkNature> best, Predicate<LinkNature> valid,
                              boolean nullTerminal, boolean implicit, boolean altSourcesOff) {
        this.runtime = javaInspector.runtime();
        this.checkDuplicateNames = checkDuplicateNames;
        this.graph = graph;
        VertexTableBuilder builder = new VertexTableBuilder(new VertexTable());
        builder.table().setMethodName(methodName);
        builder.table().setTypeOrder(builder.typeOrder(runtime));
        builder.table().setFieldMaker(builder.fieldMaker(runtime, new VirtualFieldComputer(javaInspector)));
        this.table = builder.table();
        IdComposite composite = new IdComposite(table, nullTerminal);
        IncrementalFixpointEngine<Integer, LinkNature> engine = new IncrementalFixpointEngine<>(LinkNature::combine,
                best, valid, LinkNature::score, LinkNature::reverse, table::printed, table::compare,
                composite.acceptForComposite(), composite.acceptComposite());
        if (LinkNatureImpl.COMBO_LABELS) {
            engine.setCombination(LinkNatureImpl::split, LinkNatureImpl::implied, LinkNatureImpl::outward);
            if (!Gate.isSet("NOSELFEDGES")) {
                engine.setLoopLabel(LinkNatureImpl::loop, !"raw".equals(Gate.get("SELFEDGES")));
            }
        }
        if (implicit && (Gate.isSet("REACHCHECK") || Gate.isSet("REACHIMPLICIT"))) {
            engine.setReachCheck(LinkNatureImpl.OBJECT_GRAPH_CONTAINS);
        }
        // CodeLaser/maddi-mod#92: '∩' is computed once per statement from the rest of the closure, not derived and stored
        if (implicit) {
            engine.setImplicitLabel(LinkNatureImpl.OBJECT_GRAPH_OVERLAPS, composite.implicitMiddleOk(),
                    composite.implicitPairOk());
        }
        IdGraph idGraph = new IdGraph(table, engine, altSourcesOff);
        graph.install(idGraph, builder);
        this.ids = new IdLinkGraph(table, idGraph);
    }

    public void compute(String statementIndex, Map<Variable, Links> newLinks, Set<Variable> toRemove,
                        TranslationMap replaceConstants, Map<Variable, Set<MethodInfo>> modifiedInThisEvaluation) {
        Map<Integer, IdLinks> in = new LinkedHashMap<>();
        newLinks.forEach((v, links) -> in.put(graph.id(v), graph.idLinks(links)));
        IntUnaryOperator constants = replaceConstants == null ? null : id -> {
            Variable v = graph.variable(id);
            Variable translated = replaceConstants.translateVariableRecursively(v);
            return translated == v ? id : graph.id(translated);
        };
        try {
            ids.compute(statementIndex, in, graph.ids(toRemove), constants,
                    graph.ids(modifiedInThisEvaluation.keySet()));
            checkNames();
        } catch (IdLinkGraph.ExpansionRounds e) {
            throw degraded(e);
        }
    }

    public void addBeforeBlock(String statementIndex, Links links) {
        if (links.isEmpty()) return;
        try {
            ids.addBeforeBlock(statementIndex, graph.idLinks(links));
        } catch (IdLinkGraph.ExpansionRounds e) {
            throw degraded(e);
        }
    }

    // the links that still change are what tells a cause; the exception itself is reported without them
    private DegradedAnalysisException degraded(IdLinkGraph.ExpansionRounds e) {
        LOGGER.info("Expansion does not settle: expansion-rounds in {}: {}", table.methodName(), e.getMessage());
        return new DegradedAnalysisException(DegradedAnalysisException.Reason.EXPANSION_ROUNDS);
    }

    public void carryReturn(Links linksBeforeThisStatement) {
        ids.carryReturn(graph.idLinks(linksBeforeThisStatement));
    }

    public Graph graph() {
        return graph;
    }

    // see TestModificationParameter, a return variable with the same name as a local variable
    private static String stringForDuplicate(Variable v) {
        if (v instanceof ReturnVariable) return "rv " + v;
        if (v instanceof ParameterInfo pi) return pi.methodInfo().name() + ":" + pi.index();
        // 'f()[i]' has no array variable (Util.primary): it prints as itself, below
        if (v instanceof DependentVariable dv && dv.arrayVariable() != null && dv.indexVariable() != null) {
            return stringForDuplicate(dv.arrayVariable()) + "[" + stringForDuplicate(dv.indexVariable()) + "]";
        }
        if (v instanceof FieldReference fr && fr.scopeVariable() != null) {
            // as the links print it: a field read through a type that does not have it with a cast
            String scope = stringForDuplicate(fr.scopeVariable());
            if (Util.throughCast(fr)) scope = "((" + fr.fieldInfo().owner().simpleName() + ")" + scope + ")";
            return scope + "." + fr.fieldInfo().variableName();
        }
        // as the links print it: a scope that is no variable with its position (#198)
        if (v instanceof FieldReference fr && !fr.scopeIsThis()) {
            return Util.nonVariableScope(fr) + "." + fr.fieldInfo().variableName();
        }
        return v.toString();
    }

    /*
     The duplicate-name check used to be written inline as a size-vs-distinct-count comparison, so when it
     failed it threw an AssertionError carrying NOTHING -- and the throw is caught per method
     (LinkComputerImpl.doMethod), which degrades that method to a SHALLOW summary without a word about why.
     Measured on the OpenSearch DAG corpus on 2026-08-26: 25,143 of 170,191 methods lost their link facts
     entirely and 177,379 statements degraded, every one here, every one reported as `null`. An assertion
     that fires fifty thousand times and names nothing cannot be acted on, so it now names the collision.
     */
    private void checkNames() {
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
