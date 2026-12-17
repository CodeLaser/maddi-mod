package io.codelaser.maddi.modification.link.impl.linkgraph;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.BinaryOperator;
import java.util.function.IntUnaryOperator;
import java.util.function.Predicate;

import io.codelaser.maddi.cst.api.info.MethodInfo;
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

/** {@link LinkGraph} with the computation on integer ids ({@link IdLinkGraph}); see {@link IdBackedGraph}. */
public final class IdBackedLinkGraph extends LinkGraph {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(IdBackedLinkGraph.class);


    private final IdBackedGraph backed;
    private final IdLinkGraph ids;
    private final VertexTable table;

    /**
     * @param valid        the labels the closure keeps ({@code Options.objectGraphLinks})
     * @param nullTerminal {@code Options.nullConstantReturns}, see {@link IdComposite}
     * @param implicit     whether '∩' is computed per statement (#92)
     */
    public static IdBackedLinkGraph create(JavaInspector javaInspector, boolean checkDuplicateNames,
                                           BinaryOperator<LinkNature> best, Predicate<LinkNature> valid,
                                           boolean nullTerminal, boolean implicit) {
        return new IdBackedLinkGraph(javaInspector, checkDuplicateNames, new IdBackedGraph(javaInspector.runtime()),
                best, valid, nullTerminal, implicit);
    }

    private IdBackedLinkGraph(JavaInspector javaInspector, boolean checkDuplicateNames, IdBackedGraph graph,
                              BinaryOperator<LinkNature> best, Predicate<LinkNature> valid,
                              boolean nullTerminal, boolean implicit) {
        super(javaInspector.runtime(), checkDuplicateNames, graph,
                new MakeGraph(javaInspector, javaInspector.runtime(), graph));
        IdGraph.CONST_NO_FACES = Graph.CONST_NO_FACES; // settable for tests
        this.backed = graph;
        VertexTableBuilder builder = vertexIds();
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
        IdGraph idGraph = new IdGraph(table, engine, Graph::altSourcesOff, Graph::alternativesMarked);
        graph.install(idGraph, builder);
        this.ids = new IdLinkGraph(table, idGraph);
    }

    @Override
    public void compute(String statementIndex, Map<Variable, Links> newLinks, Set<Variable> toRemove,
                        TranslationMap replaceConstants, Map<Variable, Set<MethodInfo>> modifiedInThisEvaluation) {
        Map<Integer, IdLinks> in = new LinkedHashMap<>();
        newLinks.forEach((v, links) -> in.put(backed.id(v), backed.idLinks(links)));
        IntUnaryOperator constants = replaceConstants == null ? null : id -> {
            Variable v = backed.variable(id);
            Variable translated = replaceConstants.translateVariableRecursively(v);
            return translated == v ? id : backed.id(translated);
        };
        try {
            ids.compute(statementIndex, in, backed.ids(toRemove), constants,
                    backed.ids(modifiedInThisEvaluation.keySet()));
            checkNames();
        } catch (IdLinkGraph.ExpansionRounds e) {
            throw degraded(e);
        }
    }

    @Override
    public void addBeforeBlock(String statementIndex, Links links) {
        if (links.isEmpty()) return;
        try {
            ids.addBeforeBlock(statementIndex, backed.idLinks(links));
        } catch (IdLinkGraph.ExpansionRounds e) {
            throw degraded(e);
        }
    }

    // the links that still change are what tells a cause; the exception itself is reported without them
    private static DegradedAnalysisException degraded(IdLinkGraph.ExpansionRounds e) {
        LOGGER.info("Expansion does not settle: expansion-rounds in {}: {}", IdGraph.methodName(), e.getMessage());
        return new DegradedAnalysisException(DegradedAnalysisException.Reason.EXPANSION_ROUNDS);
    }

    @Override
    public void carryReturn(Links linksBeforeThisStatement) {
        ids.carryReturn(backed.idLinks(linksBeforeThisStatement));
    }

    // the experiments DEADLOCALS and GONELOCALS=remove exist on the graph on Variables only
    @Override
    public void removeLeavingScope(Set<Variable> locals, String statementIndex) {
        throw new UnsupportedOperationException("DEADLOCALS, GONELOCALS=remove: not on the id graph");
    }
}
