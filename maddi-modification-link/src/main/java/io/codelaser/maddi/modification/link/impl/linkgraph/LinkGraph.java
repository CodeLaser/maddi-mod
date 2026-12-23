package io.codelaser.maddi.modification.link.impl.linkgraph;

import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.modification.link.impl.Gate;
import java.util.LinkedHashSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntBinaryOperator;
import java.util.function.IntUnaryOperator;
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
import io.codelaser.maddi.modification.link.impl.core.CoreGraph;
import io.codelaser.maddi.modification.link.impl.core.CoreTable;
import io.codelaser.maddi.modification.link.impl.core.LinkCore;
import io.codelaser.maddi.modification.link.impl.graph.DegradedAnalysisException;
import io.codelaser.maddi.modification.link.impl.idgraph.IdComposite;
import io.codelaser.maddi.modification.link.impl.idgraph.IdLink;
import io.codelaser.maddi.modification.link.impl.idgraph.IdLinkGraph;
import io.codelaser.maddi.modification.link.impl.idgraph.IdLinks;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTableBuilder;
import io.codelaser.maddi.modification.prepwork.variable.Links;

/** One method's link graph, for callers that speak in variables: the computation is {@link IdLinkGraph}'s; see {@link Graph}. */
public final class LinkGraph {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(LinkGraph.class);

    private final Runtime runtime;
    private final boolean checkDuplicateNames;
    private final Graph graph;
    private final CoreGraph ids;
    private final CoreTable table;

    /**
     * @param methodName       the method whose links this graph computes, for traces
     * @param objectGraphLinks {@code Options.objectGraphLinks}, see {@link IdLinkGraph#create}
     * @param nullTerminal     {@code Options.nullConstantReturns}, see {@link IdComposite}
     * @param altSourcesOff    no alternatives: the retry after a work ceiling, see {@link Graph#alternativesMarked}
     */
    public static LinkGraph create(JavaInspector javaInspector, String methodName, boolean checkDuplicateNames,
                                   boolean objectGraphLinks, boolean nullTerminal, boolean altSourcesOff) {
        return new LinkGraph(javaInspector, methodName, checkDuplicateNames, new Graph(javaInspector.runtime()),
                objectGraphLinks, nullTerminal, altSourcesOff);
    }

    private LinkGraph(JavaInspector javaInspector, String methodName, boolean checkDuplicateNames, Graph graph,
                      boolean objectGraphLinks, boolean nullTerminal, boolean altSourcesOff) {
        this.runtime = javaInspector.runtime();
        this.checkDuplicateNames = checkDuplicateNames;
        this.graph = graph;
        LinkCore core = LinkCore.get();
        VertexTableBuilder builder = new VertexTableBuilder(core.newTable());
        builder.table().setMethodName(methodName);
        IntBinaryOperator typeOrder = builder.typeOrder(runtime);
        CoreTable.FieldMaker fieldMaker = builder.fieldMaker(runtime, new VirtualFieldComputer(javaInspector));
        if (BoundaryStats.ON) {
            BoundaryStats.GRAPHS.incrementAndGet();
            typeOrder = BoundaryStats.typeOrder(typeOrder);
            fieldMaker = BoundaryStats.fieldMaker(fieldMaker);
        }
        builder.table().setTypeOrder(typeOrder);
        builder.table().setFieldMaker(fieldMaker);
        this.table = builder.table();
        this.ids = core.newGraph(table, objectGraphLinks, nullTerminal, altSourcesOff);
        graph.install(ids, builder);
    }

    /**
     * @param certainlyAssigned those of {@code toRemove} that have the statement's value whenever anything after it is
     *                          reached: not in 'c && (y = make()) != null', nor in a try block with a catch clause
     */
    public void compute(String statementIndex, Map<Variable, Links> newLinks, Set<Variable> toRemove,
                        Set<Variable> certainlyAssigned,
                        TranslationMap replaceConstants, Map<Variable, Set<MethodInfo>> modifiedInThisEvaluation) {
        Map<Integer, IdLinks> in = new LinkedHashMap<>();
        newLinks.forEach((v, links) -> in.put(graph.id(v), graph.idLinks(links)));
        if (BoundaryStats.ON) BoundaryStats.STATEMENTS.incrementAndGet();
        try {
            if (INDEX_ASSIGNED) {
                Set<Variable> indices = new LinkedHashSet<>();
                for (Variable v : toRemove) {
                    if (certainlyAssigned.contains(v) && v.parameterizedType().arrays() == 0
                        && v.parameterizedType().isPrimitiveExcludingVoid()) indices.add(v);
                }
                if (!indices.isEmpty()) ids.indexAssigned(graph.ids(indices), statementIndex);
            }
            List<IdLinks> statementLinks = ids.computeStart(statementIndex, in,
                    graph.ids(withConstantIndices(toRemove, replaceConstants)), graph.ids(computed(toRemove, certainlyAssigned, newLinks)));
            if (replaceConstants != null) {
                statementLinks = statementLinks.stream().map(links -> translate(links, replaceConstants)).toList();
            }
            ids.computeFinish(statementIndex, statementLinks, graph.ids(modifiedInThisEvaluation.keySet()));
            checkNames();
        } catch (IdLinkGraph.ExpansionRounds e) {
            throw degraded(e);
        }
    }

    /*
     An assignment to 'arr[k]', k known to be 5, links 'arr[5]' (translate, below), so that is the element whose old links
     go. They stayed, and in 'old = arr[k]; arr[k] = x' x was not linked to the array (CodeLaser/maddi-mod#289).
     Gate NOERASECONSTANTINDEX.
     */
    private static Set<Variable> withConstantIndices(Set<Variable> toRemove, TranslationMap replaceConstants) {
        if (NO_ERASE_CONSTANT_INDEX || replaceConstants == null) return toRemove;
        Set<Variable> result = null;
        for (Variable v : toRemove) {
            if (v instanceof DependentVariable
                && replaceConstants.translateVariableRecursively(v) instanceof DependentVariable translated
                && !translated.equals(v)) {
                if (result == null) result = new LinkedHashSet<>(toRemove);
                result.add(translated);
            }
        }
        return result == null ? toRemove : result;
    }

    /*
     CodeLaser/maddi-mod#299, on by default since 2026-12-23, opt-out NOOUTERINDEXFACES: 'ms[u].next ← x', u a local, lifted to the array is 'ms ≥ x':
     the slot holds x. Composing gives nothing for '≻ . ←', as two assignments into one variable are alternatives; so the
     link was dropped at the export, and 'int u = key; ms[u].next = x' had no link between ms and x.
     */
    // settable for tests
    public static boolean LIFT_ASSIGNED = !Gate.isSet("NOOUTERINDEXFACES");

    // CodeLaser/maddi-mod#295, on by default since 2026-12-23, opt-out KEEPINDEXNAMES: 'l[k] = x; k++': l[k] is another
    // slot now. Settable for tests
    public static boolean INDEX_ASSIGNED = !Gate.isSet("KEEPINDEXNAMES");

    /*
     CodeLaser/maddi-mod#290: a variable of any type, when the statement certainly assigns it ('y = y.plus(1)', whose
     result links to nothing). On by default since 2026-12-23, opt-out KEEPOLDVALUE.
     */
    // settable for tests
    public static boolean DROP_ANY_OLD_VALUE = !Gate.isSet("KEEPOLDVALUE");

    /*
     The assigned variables that get a computed value: nothing is assigned to them as is ('k = k + 1', 'k -= 1000'), and
     they are of a type without identity, or certainly assigned. Such a variable is equal to nothing any more, not to its
     old value either.
     */
    private static Set<Variable> computed(Set<Variable> assigned, Set<Variable> certainlyAssigned,
                                          Map<Variable, Links> newLinks) {
        Set<Variable> result = null;
        for (Variable v : assigned) {
            ParameterizedType pt = v.parameterizedType();
            if (!(DROP_ANY_OLD_VALUE && certainlyAssigned.contains(v))
                && (pt.arrays() > 0 || pt.typeInfo() == null
                    || !(pt.isPrimitiveExcludingVoid() || pt.isBoxedExcludingVoid() || pt.isJavaLangString()))) continue;
            Links links = newLinks.get(v);
            if (links != null && links.stream().anyMatch(l -> l.from().equals(v) && l.linkNature().isAssignedFrom())) {
                continue;
            }
            if (result == null) result = new LinkedHashSet<>();
            result.add(v);
        }
        return result == null ? Set.of() : result;
    }

    private static final boolean NO_ERASE_CONSTANT_INDEX = Gate.isSet("NOERASECONSTANTINDEX");

    /*
     The statement's constant map on one recipient's links, as IdLinks.translate does it: the primary, then both ends
     of every link, in order. Translating may add vertices to the table, so the order is kept.
     */
    private IdLinks translate(IdLinks links, TranslationMap replaceConstants) {
        IntUnaryOperator constants = id -> {
            Variable v = graph.variable(id);
            Variable translated = replaceConstants.translateVariableRecursively(v);
            return translated == v ? id : graph.id(translated);
        };
        int primary = constants.applyAsInt(links.primary());
        if (primary == CoreTable.NONE) return IdLinks.EMPTY;
        List<IdLink> translated = new ArrayList<>(links.links().size());
        for (IdLink l : links.links()) {
            int from = constants.applyAsInt(l.from());
            int to = constants.applyAsInt(l.to());
            translated.add(new IdLink(from, l.linkNature(), to, l.mediated(), l.derived()));
        }
        return new IdLinks(primary, translated);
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
