package io.codelaser.maddi.modification.link.impl.idgraph;

import io.codelaser.maddi.modification.link.impl.core.CoreGraph;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTable;
import io.codelaser.maddi.modification.prepwork.variable.LinkNature;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.IntPredicate;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

/**
 * The Java core's {@link CoreGraph}: {@link IdLinkGraph}'s statement calls and {@link IdGraph}'s questions, with the
 * follow ({@link IdFollowGraph}) and the assembly ({@link IdAssembly}) on them. Inside the core the classes call each
 * other directly; only Java's side goes through here.
 */
final class JavaCoreGraph implements CoreGraph {
    private final IdLinkGraph linkGraph;
    private final IdGraph graph;
    private final VertexTable table;

    JavaCoreGraph(IdLinkGraph linkGraph, VertexTable table) {
        this.linkGraph = linkGraph;
        this.graph = linkGraph.graph();
        this.table = table;
    }

    @Override
    public List<IdLinks> computeStart(String statementIndex, Map<Integer, IdLinks> newLinks, Set<Integer> toRemove,
                                      Set<Integer> computed) {
        return linkGraph.computeStart(statementIndex, newLinks, toRemove, computed);
    }

    @Override
    public void indexAssigned(Set<Integer> variables, String statementIndex) {
        graph.indexAssigned(variables, statementIndex);
    }

    @Override
    public void computeFinish(String statementIndex, List<IdLinks> statementLinksPerRecipient, Set<Integer> modifiedInThisEvaluation) {
        linkGraph.computeFinish(statementIndex, statementLinksPerRecipient, modifiedInThisEvaluation);
    }

    @Override
    public void addBeforeBlock(String statementIndex, IdLinks links) {
        linkGraph.addBeforeBlock(statementIndex, links);
    }

    @Override
    public void carryReturn(IdLinks linksBeforeThisStatement) {
        linkGraph.carryReturn(linksBeforeThisStatement);
    }

    @Override
    public void clear(int variable, String statementIndex) {
        graph.clear(variable, statementIndex);
    }

    @Override
    public void recompute(Set<Integer> affected, String statementIndex, List<LinkNature> removable) {
        graph.recompute(affected, statementIndex, removable);
    }

    @Override
    public void refreshImplicit() {
        graph.refreshImplicit();
    }

    @Override
    public int markGroupMirrors(Collection<Integer> primaries) {
        return graph.markGroupMirrors(primaries);
    }

    @Override
    public void markMirrors(int primary) {
        graph.markMirrors(primary);
    }

    @Override
    public void markPatternBinding(int container, int binding) {
        graph.markPatternBinding(container, binding);
    }

    @Override
    public void markPatternBindingAlias(int original, int alias) {
        graph.markPatternBindingAlias(original, alias);
    }

    @Override
    public Set<Integer> replaceReturnAffected(int from, int to, LinkNature currentLinkNature, LinkNature newLinkNature, String skipStatementIndex, int flipOwner) {
        return graph.replaceReturnAffected(from, to, currentLinkNature, newLinkNature, skipStatementIndex, flipOwner);
    }

    @Override
    public Set<Integer> drainDirtyVariables() {
        return graph.drainDirtyVariables();
    }

    @Override
    public void drainRaw() {
        graph.drainRaw();
    }

    @Override
    public State snapshot() {
        return graph.snapshot();
    }

    @Override
    public State detach() {
        return graph.detach();
    }

    @Override
    public State copyState(State state) {
        return graph.copyState((IdGraph.State) state);
    }

    @Override
    public void restore(State state) {
        graph.restore((IdGraph.State) state);
    }

    @Override
    public void join(List<State> alternatives, String statementIndex) {
        graph.join(alternatives.stream().map(s -> (IdGraph.State) s).toList(), statementIndex);
    }

    @Override
    public void enterAlternatives() {
        graph.enterAlternatives();
    }

    @Override
    public void leaveAlternatives() {
        graph.leaveAlternatives();
    }

    @Override
    public int alternativesMarked() {
        return graph.alternativesMarked();
    }

    @Override
    public void liftElementsLeavingScope(Set<Integer> toRemove, String statementIndex) {
        graph.liftElementsLeavingScope(toRemove, statementIndex);
    }

    @Override
    public void leaveScope(Set<Integer> toRemoveIn, String statementIndex) {
        graph.leaveScope(toRemoveIn, statementIndex);
    }

    @Override
    public Set<Integer> temporaries() {
        return graph.temporaries();
    }

    @Override
    public void dropTemporaries(Set<Integer> before) {
        graph.dropTemporaries(before);
    }

    @Override
    public List<String> leftoversOf(int root) {
        return graph.leftoversOf(root);
    }

    @Override
    public int rehome(int variable, int from, int to) {
        return graph.rehome(variable, from, to);
    }

    @Override
    public Set<Integer> variables() {
        return graph.variables();
    }

    @Override
    public boolean containsVariable(int primary) {
        return graph.containsVariable(primary);
    }

    @Override
    public Iterable<Map.Entry<Integer, LinkNature>> closure(int variable) {
        return graph.closure(variable);
    }

    @Override
    public Stream<Map.Entry<Integer, LinkNature>> closureStream(int variable) {
        return graph.closureStream(variable);
    }

    @Override
    public Iterable<Map.Entry<Integer, Map<Integer, LinkNature>>> edges() {
        return graph.edges();
    }

    @Override
    public Iterable<Map.Entry<Integer, Map<Integer, LinkNature>>> edgesWithEquivalence() {
        return graph.edgesWithEquivalence();
    }

    @Override
    public boolean isDirect(int from, LinkNature linkNature, int to) {
        return graph.isDirect(from, linkNature, to);
    }

    @Override
    public boolean isMediatedPair(int a, int b) {
        return graph.isMediatedPair(a, b);
    }

    @Override
    public boolean isFreshObjectReturn(int returnVariable) {
        return graph.isFreshObjectReturn(returnVariable);
    }

    @Override
    public boolean isPatternBindingOrAlias(int container, int part) {
        return graph.isPatternBindingOrAlias(container, part);
    }

    @Override
    public boolean isPureAssignmentSource(int variable) {
        return graph.isPureAssignmentSource(variable);
    }

    @Override
    public Collection<Integer> allShared(int variable) {
        return graph.allShared(variable);
    }

    @Override
    public Set<Integer> derivedShared(int variable) {
        return graph.derivedShared(variable);
    }

    @Override
    public Set<Integer> assignmentSources(int variable) {
        return graph.assignmentSources(variable);
    }

    @Override
    public Set<Integer> groupVariables(int rep) {
        return graph.groupVariables(rep);
    }

    @Override
    public Map<String, Integer> groupsByName() {
        return graph.groupsByName();
    }

    @Override
    public Set<Integer> detachedReps(int variable) {
        return graph.detachedReps(variable);
    }

    @Override
    public Set<Integer> detachedAliases(int variable) {
        return graph.detachedAliases(variable);
    }

    @Override
    public Stream<Integer> expandRepToMembers(int variable) {
        return graph.expandRepToMembers(variable);
    }

    @Override
    public int translateForward(int variable) {
        return graph.translateForward(variable);
    }

    @Override
    public Set<Integer> verticesPartOf(int base) {
        return graph.verticesPartOf(base);
    }

    @Override
    public Set<Integer> verticesWithRepInScope() {
        return graph.verticesWithRepInScope();
    }

    @Override
    public Set<Integer> verticesWithReturnPrimary() {
        return graph.verticesWithReturnPrimary();
    }

    @Override
    public Stream<IdLink> sharedAssignmentEdgeStream(int primary) {
        return graph.sharedAssignmentEdgeStream(primary);
    }

    @Override
    public Stream<IdLink> virtualModificationEdgeStream(int primary) {
        return graph.virtualModificationEdgeStream(primary);
    }

    @Override
    public List<IdLink> vmiDirectionalFacts(int owner) {
        return graph.vmiDirectionalFacts(owner);
    }

    @Override
    public Stream<IdVirtualModificationIdenticals.Group> eqGroups(int variable) {
        return graph.eqGroups(variable);
    }

    @Override
    public Stream<Integer> eqVariables() {
        return graph.eqVariables();
    }

    @Override
    public Stream<Integer> eqVariables(int variable) {
        return graph.eqVariables(variable);
    }

    @Override
    public IdLinks followGraph(int primary, IntPredicate overlapWanted, boolean mEquivalence) {
        return new IdFollowGraph(table, graph).followGraph(primary, overlapWanted, mEquivalence);
    }

    @Override
    public IdAssembly.Assembled assemble(int variable, IntPredicate overlapWanted, boolean mEquivalence, int volumeCeiling) {
        return new IdAssembly(table, graph).assemble(variable, overlapWanted, mEquivalence, volumeCeiling);
    }

    @Override
    public long work() {
        return graph.work();
    }

    @Override
    public void chargeExtraction(int links) {
        graph.chargeExtraction(links);
    }

    @Override
    public long extractionWork() {
        return graph.extractionWork();
    }

    @Override
    public void countExtracted(String key) {
        graph.countExtracted(key);
    }

    @Override
    public int size() {
        return graph.size();
    }

    @Override
    public int sizeOfClosure() {
        return graph.sizeOfClosure();
    }

    @Override
    public int sizeOfWitnesses() {
        return graph.sizeOfWitnesses();
    }

    @Override
    public List<String> closureLines() {
        return graph.closureLines();
    }

    @Override
    public List<String> closureLines(Function<Integer, String> vertexPrinter, UnaryOperator<String> names) {
        return graph.closureLines(vertexPrinter, names);
    }

    @Override
    public String closureDigest() {
        return graph.closureDigest();
    }

    @Override
    public String closureDigest(Function<Integer, String> vertexPrinter, UnaryOperator<String> names) {
        return graph.closureDigest(vertexPrinter, names);
    }

    @Override
    public Map<String, Long> extracted() {
        return graph.extracted();
    }

    @Override
    public Map<String, Long> workPerOp() {
        return graph.workPerOp();
    }

    @Override
    public Map<String, Long> workDetail() {
        return graph.workDetail();
    }

    @Override
    public List<String> expensiveEdges() {
        return graph.expensiveEdges();
    }

    @Override
    public Map<Integer, LinkNature> loops() {
        return graph.loops();
    }

    @Override
    public String print() {
        return graph.print();
    }

    @Override
    public String printClosure() {
        return graph.printClosure();
    }

    @Override
    public String printEdges() {
        return graph.printEdges();
    }

    @Override
    public String printEquivalence() {
        return graph.printEquivalence();
    }

    @Override
    public String printShared() {
        return graph.printShared();
    }
}
