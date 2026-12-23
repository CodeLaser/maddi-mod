package io.codelaser.maddi.modification.link.impl.core;

import io.codelaser.maddi.modification.link.impl.idgraph.IdAssembly;
import io.codelaser.maddi.modification.link.impl.idgraph.IdLink;
import io.codelaser.maddi.modification.link.impl.idgraph.IdLinks;
import io.codelaser.maddi.modification.link.impl.idgraph.IdVirtualModificationIdenticals;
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
 * One method's link graph in the link core, as Java's side uses it: the statement's life cycle (computeStart and
 * computeFinish around Java's translation of the links, snapshots and joins of alternatives, scopes), the questions
 * Java's write-out asks, the assembly of a variable's links, and the engine's work. On the core's ids, those of the
 * {@link CoreTable} it was made on ({@link LinkCore#newGraph}). The values ({@link IdLink}, {@link IdLinks}, the
 * '§m' groups, {@link IdAssembly.Assembled}, {@link LinkNature}) are shared: both sides hold them.
 * <p>
 * The Java core implements it on {@code IdLinkGraph} and {@code IdGraph}; their documentation holds the rules. See
 * id-graph.md, and {@code core-boundary.txt} for the calls Java's side makes.
 * <p>
 * <b>Order.</b> Every result is in the order the Java core gives it, sets, streams and iterables included, and another
 * core reproduces that order: Java's side reads results in order, and what it builds from them (links, vertices,
 * the verdicts) can depend on it. Known cases: {@link #sharedAssignmentEdgeStream} (a stable sort by rank follows,
 * so equal ranks keep this order), {@link #allShared} (the group's members in the order they joined),
 * {@link #verticesPartOf}, {@link #drainDirtyVariables}, {@link #expandRepToMembers}, {@link #computeStart} (per
 * recipient, in the order of {@code newLinks}), and the vertices a call creates in the table, whose ids follow the
 * order of creation. The exception: a set the Java core makes with {@code Set.of} or {@code toUnmodifiableSet}
 * ({@link #replaceReturnAffected}) iterates in an order salted per JVM, so it is no one's. The replay of
 * {@code GRAPHLOG} logs ({@link GraphLog}) compares every result in order but those.
 */
public interface CoreGraph extends AutoCloseable {

    /**
     * Java is done with this graph, its table and its states: a core that holds memory outside the heap frees it here.
     * Called once per graph, by the thread that used it, also after an exception; the Java core has nothing to do.
     */
    @Override
    default void close() {
    }

    /**
     * What this graph has counted and Java's static counters do not have yet; read once, just before {@link #close}, also
     * after an exception, when it must not throw. The Java core counts in the static counters directly: nothing here.
     */
    default CoreCounts counts() {
        return CoreCounts.NONE;
    }

    /**
     * Everything the graph knows at one point of the method: an opaque handle, valid on its own graph only. A state given
     * to {@link #restore} or {@link #join} belongs to the graph from then on and is not used again; to keep one,
     * pass a {@link #copyState copy}. A core may refuse the second use.
     */
    interface State {
    }

    // ---- a statement

    /**
     * {@code IdLinkGraph.computeStart}: the statement's new links in, the variables leaving it out; {@code computed}:
     * those of them that get a computed value, equal to nothing the graph knows (#289); returns the links per
     * recipient for Java to translate (constants) before {@link #computeFinish}. Throws
     * {@code IdLinkGraph.ExpansionRounds} and {@code DegradedAnalysisException}. The statement index may be null, here
     * and in the calls below.
     */
    List<IdLinks> computeStart(String statementIndex, Map<Integer, IdLinks> newLinks, Set<Integer> toRemove,
                               Set<Integer> computed);

    /**
     * Before {@link #computeStart}: these variables certainly get another value, so an element that has one as its index
     * loses that name (#295). Called with a non-empty set only.
     */
    void indexAssigned(Set<Integer> variables, String statementIndex);

    void computeFinish(String statementIndex, List<IdLinks> statementLinksPerRecipient,
                       Set<Integer> modifiedInThisEvaluation);

    void addBeforeBlock(String statementIndex, IdLinks links);

    void carryReturn(IdLinks linksBeforeThisStatement);

    void clear(int variable, String statementIndex);

    void recompute(Set<Integer> affected, String statementIndex, List<LinkNature> removable);

    void refreshImplicit();

    int markGroupMirrors(Collection<Integer> primaries);

    void markMirrors(int primary);

    void markPatternBinding(int container, int binding);

    void markPatternBindingAlias(int original, int alias);

    Set<Integer> replaceReturnAffected(int from, int to, LinkNature currentLinkNature, LinkNature newLinkNature,
                                       String skipStatementIndex, int flipOwner);

    Set<Integer> drainDirtyVariables();

    void drainRaw();

    // ---- alternatives and scopes

    State snapshot();

    State detach();

    State copyState(State state);

    void restore(State state);

    void join(List<State> alternatives, String statementIndex);

    void enterAlternatives();

    void leaveAlternatives();

    int alternativesMarked();

    void liftElementsLeavingScope(Set<Integer> toRemove, String statementIndex);

    void leaveScope(Set<Integer> toRemoveIn, String statementIndex);

    Set<Integer> temporaries();

    void dropTemporaries(Set<Integer> before);

    List<String> leftoversOf(int root);

    int rehome(int variable, int from, int to);

    // ---- questions

    Set<Integer> variables();

    boolean containsVariable(int primary);

    Iterable<Map.Entry<Integer, LinkNature>> closure(int variable);

    Stream<Map.Entry<Integer, LinkNature>> closureStream(int variable);

    Iterable<Map.Entry<Integer, Map<Integer, LinkNature>>> edges();

    Iterable<Map.Entry<Integer, Map<Integer, LinkNature>>> edgesWithEquivalence();

    boolean isDirect(int from, LinkNature linkNature, int to);

    boolean isMediatedPair(int a, int b);

    boolean isFreshObjectReturn(int returnVariable);

    boolean isPatternBindingOrAlias(int container, int part);

    boolean isPureAssignmentSource(int variable);

    Collection<Integer> allShared(int variable);

    Set<Integer> derivedShared(int variable);

    Set<Integer> assignmentSources(int variable);

    Set<Integer> groupVariables(int rep);

    Map<String, Integer> groupsByName();

    Set<Integer> detachedReps(int variable);

    Set<Integer> detachedAliases(int variable);

    Stream<Integer> expandRepToMembers(int variable);

    int translateForward(int variable);

    Set<Integer> verticesPartOf(int base);

    Set<Integer> verticesWithRepInScope();

    Set<Integer> verticesWithReturnPrimary();

    Stream<IdLink> sharedAssignmentEdgeStream(int primary);

    Stream<IdLink> virtualModificationEdgeStream(int primary);

    List<IdLink> vmiDirectionalFacts(int owner);

    /**
     * As long as a group does not change it is the same object each time: Java tells visited groups by identity. The
     * objects belong to the state: a snapshot that is restored, or an alternative that is joined, has its own again.
     */
    Stream<IdVirtualModificationIdenticals.Group> eqGroups(int variable);

    Stream<Integer> eqVariables();

    Stream<Integer> eqVariables(int variable);

    // ---- extraction

    /** {@code IdFollowGraph.followGraph}: a variable's links, read from the graph (opt-out NOIDFOLLOW). */
    IdLinks followGraph(int primary, IntPredicate overlapWanted, boolean mEquivalence);

    /** {@code IdAssembly.assemble}: the graph-reading half of the write-out's assembly (opt-out NOIDASSEMBLE). */
    IdAssembly.Assembled assemble(int variable, IntPredicate overlapWanted, boolean mEquivalence, int volumeCeiling);

    // ---- the engine's work, as the work ceiling counts it

    long work();

    void chargeExtraction(int links);

    long extractionWork();

    void countExtracted(String key);

    int size();

    int sizeOfClosure();

    int sizeOfWitnesses();

    // ---- what a check compares (LINKCORE=check, CLOSUREDIGEST)

    List<String> closureLines();

    List<String> closureLines(Function<Integer, String> vertexPrinter, UnaryOperator<String> names);

    String closureDigest();

    String closureDigest(Function<Integer, String> vertexPrinter, UnaryOperator<String> names);

    // ---- diagnostics (WORKOPS, LINKWORK, GRAPHDUMP, RAWDIGEST, PRINTDUP, traces): a core that cannot serve one
    // throws UnsupportedOperationException, naming the core and the diagnostic, rather than answering nothing

    Map<String, Long> extracted();

    Map<String, Long> workPerOp();

    Map<String, Long> workDetail();

    List<String> expensiveEdges();

    Map<Integer, LinkNature> loops();

    String print();

    /** Not only for people: a test compares the text between cores (TestSimpleSharedVariable). */
    String printClosure();

    String printEdges();

    String printEquivalence();

    String printShared();
}
