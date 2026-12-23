package io.codelaser.maddi.modification.link.impl.linkgraph;

import io.codelaser.maddi.modification.link.impl.core.CoreTable;
import java.util.ArrayList;
import io.codelaser.maddi.modification.link.impl.idgraph.IdVirtualModificationIdenticals;
import java.util.regex.Pattern;
import java.util.regex.Matcher;
import java.util.function.UnaryOperator;
import java.util.Comparator;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;

import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.idgraph.IdAssembly;
import io.codelaser.maddi.modification.link.impl.core.CoreGraph;
import io.codelaser.maddi.modification.link.impl.idgraph.IdLink;
import io.codelaser.maddi.modification.link.impl.idgraph.IdLinks;
import io.codelaser.maddi.modification.link.impl.localvar.SharedVariable;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTableBuilder;
import io.codelaser.maddi.modification.prepwork.variable.Link;
import io.codelaser.maddi.modification.prepwork.variable.LinkNature;
import io.codelaser.maddi.modification.prepwork.variable.Links;
import io.codelaser.maddi.modification.prepwork.variable.impl.LinksImpl;

/**
 * The link graph on integer ids, for callers that speak in {@link Variable}s: every question asked from outside is
 * translated, answered by the link core ({@link CoreGraph}), and the answer translated back ({@link VertexTableBuilder#materialize}).
 * The computation, and the reasons for its rules, are in the Java core's {@code IdGraph} and its neighbours. See id-graph.md.
 */
public final class Graph {

    private final Runtime runtime;
    private CoreGraph ids;
    private VertexTableBuilder builder;

    Graph(Runtime runtime) {
        this.runtime = runtime;
    }

    void install(CoreGraph ids, VertexTableBuilder builder) {
        this.ids = ids;
        this.builder = builder;
    }

    /** See {@link CoreGraph#close}. */
    public void close() {
        ids.counts().addToTotals();
        ids.close();
    }

    // ------------------------------------------------------------------------------------------ translation

    /** The variables of this graph as integer ids: one table for the method's whole computation. */
    public VertexTableBuilder vertexIds() {
        return builder;
    }

    int id(Variable v) {
        return v == null ? CoreTable.NONE : builder.id(v);
    }

    // a link end: when its vertex is not in the graph now, it enters with this instance's type (a reused name)
    private int entering(Variable v) {
        int id = id(v);
        return v == null || ids.containsVariable(id) ? id : builder.enterAs(v);
    }

    Set<Integer> ids(Collection<Variable> variables) {
        Set<Integer> result = new LinkedHashSet<>();
        for (Variable v : variables) result.add(id(v));
        return result;
    }

    IdLinks idLinks(Links links) {
        if (links == null) return null;
        if (links.primary() == null) return IdLinks.EMPTY;
        List<IdLink> list = new ArrayList<>();
        for (Link l : links) {
            list.add(new IdLink(entering(l.from()), l.linkNature(), entering(l.to()), l.mediated(), l.derived()));
        }
        return new IdLinks(entering(links.primary()), List.copyOf(list));
    }

    Variable variable(int id) {
        return builder.materialize(id, runtime);
    }

    /** {@code IdAssembly.assemble} on this graph: the graph-reading half of WriteLinksAndModification's assembly */
    public IdAssembly.Assembled assembleOnIds(Variable variable, boolean mEquivalence, int volumeCeiling) {
        Predicate<Variable> ow = overlapWanted();
        java.util.function.IntPredicate onIds = ow == null ? null : id -> ow.test(variable(id));
        return ids.assemble(id(variable), onIds, mEquivalence, volumeCeiling);
    }

    /** ASSEMBLYCHECK: per differing position, what the core answers for the Java link and the core's, now. */
    public String describeAssemblyDifference(Iterable<Link> javaLinks, IdLinks core) {
        List<Link> j = new ArrayList<>();
        javaLinks.forEach(j::add);
        List<IdLink> c = core.links();
        CoreTable t = builder.table();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.max(j.size(), c.size()); i++) {
            IdLink jl = i < j.size() ? new IdLink(id(j.get(i).from()), j.get(i).linkNature(), id(j.get(i).to()),
                    j.get(i).mediated(), j.get(i).derived()) : null;
            IdLink cl = i < c.size() ? c.get(i) : null;
            // IdLink's equality ignores the flags
            if (jl != null && jl.equals(cl) && cl != null && jl.mediated() == cl.mediated()
                && jl.derived() == cl.derived()) continue;
            sb.append("\n  at ").append(i);
            for (IdLink l : new IdLink[]{jl, cl}) {
                if (l == null) continue;
                sb.append(l == jl ? "\n    java " : "\n    core ").append(l).append(" rank ")
                        .append(l.linkNature().rank()).append(" direct ").append(ids.isDirect(l.from(), l.linkNature(), l.to()))
                        .append(" mediatedPair ").append(ids.isMediatedPair(l.from(), l.to()))
                        .append(" | ").append(t.printed(l.from())).append(" : ").append(t.typeName(t.type(l.from())))
                        .append(" | ").append(t.printed(l.to())).append(" : ").append(t.typeName(t.type(l.to())))
                        .append(" | m2 ").append(java.util.Arrays.toString(t.modificationFieldEquivalence(l.from(), l.to())));
                if (l == jl) {
                    Link v = j.get(i);
                    sb.append(" | java types ").append(v.from().parameterizedType()).append(" , ")
                            .append(v.to().parameterizedType());
                }
            }
            if (sb.length() > 6000) break;
        }
        return sb.toString();
    }

    /** The links as Java's builder, materialised, with their flags. */
    public Links.Builder linksBuilder(IdLinks links) {
        Links.Builder result = new LinksImpl.Builder(variable(links.primary()));
        for (IdLink l : links.links()) {
            result.add(variable(l.from()), l.linkNature(), variable(l.to()), l.mediated(), l.derived());
        }
        return result;
    }

    /** {@code IdFollowGraph.followGraph} on this graph; see FollowGraph */
    IdLinks followOnIds(Variable primary, Predicate<Variable> overlapWanted, boolean mEquivalence) {
        java.util.function.IntPredicate onIds = overlapWanted == null ? null : id -> overlapWanted.test(variable(id));
        return ids.followGraph(id(primary), onIds, mEquivalence);
    }

    private Set<Variable> variables(Collection<Integer> some) {
        Set<Variable> result = new LinkedHashSet<>();
        for (int id : some) result.add(variable(id));
        return result;
    }

    private Link link(IdLink l) {
        return new LinksImpl.LinkImpl(variable(l.from()), l.linkNature(), variable(l.to()), l.mediated(), l.derived());
    }

    private Map.Entry<Variable, LinkNature> entry(Map.Entry<Integer, LinkNature> e) {
        return Map.entry(variable(e.getKey()), e.getValue());
    }

    // ------------------------------------------------------------------------------------------ states

    /*
     Everything the graph knows at one point of the method, detached from this object. A statement with
     alternative sub-blocks (if/else, switch cases, a loop body that may not run) links each alternative from its
     own copy of the state before the statement, so that one alternative's strong update (an assignment erases
     what was known about its target) cannot destroy what a sibling alternative established. The Graph object
     itself stays: FollowGraph, IdMakeGraph and LinkGraph hold it, so a state is installed in place (restore).
     Caches and dirt tracking are not part of a state; restore drops the former and declares the latter global.
     */
    public interface State {
        State copy();
    }

    private record IdState(CoreGraph graph, CoreGraph.State state) implements State {
        @Override
        public State copy() {
            return new IdState(graph, graph.copyState(state));
        }
    }

    public State snapshot() {
        return new IdState(ids, ids.snapshot());
    }

    public State detach() {
        return new IdState(ids, ids.detach());
    }

    public void restore(State state) {
        ids.restore(((IdState) state).state);
    }

    public void join(List<State> alternatives, String statementIndex) {
        ids.join(alternatives.stream().map(s -> ((IdState) s).state).toList(), statementIndex);
    }

    public void enterAlternatives() {
        ids.enterAlternatives();
    }

    public void leaveAlternatives() {
        ids.leaveAlternatives();
    }

    // ------------------------------------------------------------------------------------------ changes

    public void markPatternBinding(Variable container, Variable binding) {
        ids.markPatternBinding(id(container), id(binding));
    }

    public void markPatternBindingAlias(Variable original, Variable alias) {
        ids.markPatternBindingAlias(id(original), id(alias));
    }

    public void clearByCall(Variable variable, String statementIndex) {
        ids.clear(id(variable), statementIndex);
    }

    public void recompute(Set<Variable> affected, String statementIndex, List<LinkNature> removable) {
        ids.recompute(ids(affected), statementIndex, removable);
    }

    /** @param flipOwner see {@link CoreGraph#replaceReturnAffected}; null: every raw fact */
    public Set<Variable> replaceReturnAffected(Variable from, Variable to, LinkNature currentLinkNature,
                                               LinkNature newLinkNature, String skipStatementIndex,
                                               Variable flipOwner) {
        return variables(ids.replaceReturnAffected(id(from), id(to), currentLinkNature, newLinkNature,
                skipStatementIndex, flipOwner == null ? CoreTable.NONE : id(flipOwner)));
    }

    public void liftElementsLeavingScope(Set<Variable> toRemove, String statementIndex) {
        ids.liftElementsLeavingScope(ids(toRemove), statementIndex);
    }

    // see IdGraph.temporaries
    public Set<Integer> temporaries() {
        return ids.temporaries();
    }

    public void dropTemporaries(Set<Integer> before) {
        ids.dropTemporaries(before);
    }

    public void remove(Set<Variable> toRemove, String statementIndex) {
        ids.leaveScope(ids(toRemove), statementIndex);
    }

    public void refreshImplicit() {
        ids.refreshImplicit();
    }

    public void drainRaw() {
        ids.drainRaw();
    }

    public Set<Variable> drainDirtyVariables() {
        Set<Integer> dirty = ids.drainDirtyVariables();
        return dirty == null ? null : variables(dirty);
    }

    // ------------------------------------------------------------------------------------------ questions

    public Set<SharedVariable> detachedReps(Variable variable) {
        Set<Integer> reps = ids.detachedReps(id(variable));
        if (reps.isEmpty()) return Set.of();
        Set<SharedVariable> result = new LinkedHashSet<>();
        for (int rep : reps) result.add((SharedVariable) variable(rep));
        return result;
    }

    public Set<Variable> groupMembers(SharedVariable rep) {
        return variables(ids.groupVariables(id(rep)));
    }

    public Set<Variable> detachedAliases(Variable variable) {
        return variables(ids.detachedAliases(id(variable)));
    }

    public Set<Variable> verticesPartOf(Variable base) {
        return variables(ids.verticesPartOf(id(base)));
    }

    public Set<Variable> verticesWithRepInScope() {
        return variables(ids.verticesWithRepInScope());
    }

    public Set<Variable> verticesWithReturnPrimary() {
        return variables(ids.verticesWithReturnPrimary());
    }

    public Collection<Variable> allShared(Variable variable) {
        Collection<Integer> shared = ids.allShared(id(variable));
        // as Graph: a variable in no group answers with the instance at hand
        return shared.size() == 1 && shared.iterator().next() == id(variable) ? List.of(variable) : variables(shared);
    }

    public Set<Variable> derivedShared(Variable variable) {
        return variables(ids.derivedShared(id(variable)));
    }

    public Set<Variable> assignmentSources(Variable variable) {
        return variables(ids.assignmentSources(id(variable)));
    }

    /*
     The group siblings 'source' is an assignment source of, in allShared order: allShared(source) filtered on
     isAssignmentSource(sibling, source), on ids. FollowGraph asked it per sibling, materializing each one and
     looking its id up again: quadratic in a group that a chain of inline conditionals builds (#268).
     */
    public List<Variable> assignmentRecipients(Variable source) {
        int s = id(source);
        List<Variable> result = null;
        for (int sibling : ids.allShared(s)) {
            if (sibling == s || !ids.assignmentSources(sibling).contains(s)) continue;
            if (result == null) result = new ArrayList<>();
            result.add(variable(sibling));
        }
        return result == null ? List.of() : result;
    }

    public boolean isAssignmentSource(Variable recipient, Variable source) {
        return ids.assignmentSources(id(recipient)).contains(id(source));
    }

    public boolean isPatternBindingOrAlias(Variable container, Variable part) {
        return ids.isPatternBindingOrAlias(id(container), id(part));
    }

    public boolean isMediatedPair(Variable a, Variable b) {
        return ids.isMediatedPair(id(a), id(b));
    }

    public boolean isDirect(Variable from, LinkNature linkNature, Variable to) {
        return ids.isDirect(id(from), linkNature, id(to));
    }

    public boolean isFreshObjectReturn(Variable returnVariable) {
        return ids.isFreshObjectReturn(id(returnVariable));
    }

    /** #123: what the graph and its groups hold of an earlier variable of {@code local}'s name, before it is declared */
    public List<String> leftoversOf(Variable local) {
        if (!builder.known(local)) return List.of();
        return ids.leftoversOf(id(local));
    }

    public boolean containsVariable(Variable primary) {
        return ids.containsVariable(id(primary));
    }

    public Iterable<Map.Entry<Variable, Map<Variable, LinkNature>>> edges() {
        return edges(ids.edges());
    }

    public Iterable<Map.Entry<Variable, Map<Variable, LinkNature>>> edgesWithEquivalence() {
        return edges(ids.edgesWithEquivalence());
    }

    private Iterable<Map.Entry<Variable, Map<Variable, LinkNature>>> edges(
            Iterable<Map.Entry<Integer, Map<Integer, LinkNature>>> edges) {
        List<Map.Entry<Variable, Map<Variable, LinkNature>>> result = new ArrayList<>();
        for (Map.Entry<Integer, Map<Integer, LinkNature>> e : edges) {
            Map<Variable, LinkNature> to = new LinkedHashMap<>();
            e.getValue().forEach((v, nature) -> to.put(variable(v), nature));
            result.add(Map.entry(variable(e.getKey()), to));
        }
        return result;
    }

    public Stream<Variable> eqVariables() {
        return ids.eqVariables().map(this::variable);
    }

    public Stream<Variable> eqVariables(Variable variable) {
        return ids.eqVariables(id(variable)).map(this::variable);
    }

    /** Variables that are equal for modification: a group of '≡', see {@link IdVirtualModificationIdenticals}. */
    public record Group(LinkNature linkNature, Set<Variable> members) {
    }

    public Stream<Group> eqGroups(Variable variable) {
        return ids.eqGroups(id(variable))
                .map(g -> new Group(g.linkNature(), variables(g.members())));
    }

    /** As {@link #eqGroups(Variable)}, one instance per group for one {@code known} (while the graph does not change). */
    public Stream<Group> eqGroups(Variable variable, Map<Object, Group> known) {
        return ids.eqGroups(id(variable))
                .map(g -> known.computeIfAbsent(g, _ -> new Group(g.linkNature(), variables(g.members()))));
    }

    public List<Link> vmiDirectionalFacts(Variable owner) {
        return ids.vmiDirectionalFacts(id(owner)).stream().map(this::link).toList();
    }

    /** see IdGraph.MIRROR_UPDATE */
    public int markGroupMirrors(Collection<Variable> primaries) {
        return ids.markGroupMirrors(ids(primaries));
    }

    /** see IdGraph.MIRROR_MARK */
    public void markMirrors(Variable primary) {
        ids.markMirrors(id(primary));
    }

    public Stream<Link> sharedAssignmentEdgeStream(Variable primary) {
        return ids.sharedAssignmentEdgeStream(id(primary)).map(this::link);
    }

    public Stream<Link> virtualModificationEdgeStream(Variable primary) {
        return ids.virtualModificationEdgeStream(id(primary)).map(this::link);
    }

    public boolean isPureAssignmentSource(Variable variable) {
        return ids.isPureAssignmentSource(id(variable));
    }

    public Variable translateForward(Variable variable) {
        int id = id(variable);
        int forward = ids.translateForward(id);
        return forward == id ? variable : variable(forward);
    }

    public Stream<Variable> expandRepToMembers(Variable variable) {
        int id = id(variable);
        // the caller's own instance for the vertex it asks about
        return ids.expandRepToMembers(id).map(m -> m == id ? variable : variable(m));
    }

    public Variable rehome(Variable variable, Variable from, Variable to) {
        return variable(ids.rehome(id(variable), id(from), id(to)));
    }

    public Set<Variable> variables() {
        return variables(ids.variables());
    }

    Stream<Map.Entry<Variable, LinkNature>> closureStream(Variable variable) {
        return ids.closureStream(id(variable)).map(this::entry);
    }

    public Iterable<Map.Entry<Variable, LinkNature>> closure(Variable variable) {
        Iterable<Map.Entry<Integer, LinkNature>> row = ids.closure(id(variable));
        return () -> {
            Iterator<Map.Entry<Integer, LinkNature>> it = row.iterator();
            return new Iterator<>() {
                @Override
                public boolean hasNext() {
                    return it.hasNext();
                }

                @Override
                public Map.Entry<Variable, LinkNature> next() {
                    return entry(it.next());
                }
            };
        };
    }

    // ------------------------------------------------------------------------------------------ sizes and prints

    public void chargeExtraction(int links) {
        ids.chargeExtraction(links);
    }

    // the engine's work and diagnostics (IdGraph's, which holds the engine)

    public long work() {
        return ids.work();
    }

    public long extractionWork() {
        return ids.extractionWork();
    }

    public void countExtracted(String key) {
        ids.countExtracted(key);
    }

    public Map<String, Long> extracted() {
        return ids.extracted();
    }

    public Map<String, Long> workPerOp() {
        return ids.workPerOp();
    }

    public Map<String, Long> workDetail() {
        return ids.workDetail();
    }

    public List<String> expensiveEdges() {
        return ids.expensiveEdges();
    }

    public Map<Integer, LinkNature> loops() {
        return ids.loops();
    }

    public String printEdges() {
        return ids.printEdges();
    }

    public List<String> closureLines(boolean canonical) {
        return canonical ? ids.closureLines(this::canonicalVertex, canonicalNames()) : ids.closureLines();
    }

    public String closureDigest(boolean canonical) {
        return canonical ? ids.closureDigest(this::canonicalVertex, canonicalNames()) : ids.closureDigest();
    }

    private String canonicalVertex(int id) {
        return LinkGraph.canonicalVertexPrinter(variable(id));
    }

    /*
     SVCANONDIGEST (diagnostic, notes section 37): a group written by its members, not by its name, which is that
     of the first assignment to arrive. '$__sv_x' becomes '$__SV{<first member by name>}'.
     */
    private UnaryOperator<String> canonicalNames() {
        Map<String, Integer> groups = ids.groupsByName();
        List<String> names = new ArrayList<>(groups.keySet());
        names.sort(Comparator.comparingInt(String::length).reversed().thenComparing(Comparator.naturalOrder()));
        List<Map.Entry<Pattern, String>> patterns = new ArrayList<>();
        for (String name : names) {
            // a member spelled through no representative first: a name through another group's name follows the
            // order again, and in a group that holds its own face it never ends
            List<String> printed = ids.groupVariables(groups.get(name)).stream()
                    .map(this::canonicalVertex).sorted().toList();
            String first = printed.stream().filter(p -> !p.contains(SharedVariable.PREFIX)).findFirst()
                    .orElse(printed.isEmpty() ? "" : printed.getFirst());
            patterns.add(Map.entry(Pattern.compile(Pattern.quote(name) + "(?![A-Za-z0-9_])"),
                    Matcher.quoteReplacement("$__SV{" + first + "}")));
        }
        return s -> {
            String now = s;
            for (int round = 0; round < 4 && now.contains(SharedVariable.PREFIX); round++) {
                for (Map.Entry<Pattern, String> p : patterns) now = p.getKey().matcher(now).replaceAll(p.getValue());
            }
            return now;
        };
    }

    public int size() {
        return ids.size();
    }

    public int sizeOfClosure() {
        return ids.sizeOfClosure();
    }

    public int sizeOfWitnesses() {
        return ids.sizeOfWitnesses();
    }

    public String print() {
        return ids.print();
    }

    public String printClosure() {
        return ids.printClosure();
    }

    public String printEquivalence() {
        return ids.printEquivalence();
    }

    public String printShared() {
        return ids.printShared();
    }

    // ------------------------------------------------------------------------------------------ settings

    /*
     Gate OVERLAPONDEMAND (FollowGraph, WriteLinksAndModification): which '∩' links between two real variables the extraction writes. The engine keeps the
     overlap as classes (IncrementalFixpointEngine.refreshImplicit); written out, a class of n variables is n links
     for each member at every statement, most of what a long method writes (56% of the facts of a 770-line
     closed-core method). Within a statement the one reader of such a link is the modification cascade, which asks
     about the variables modified in that statement: the predicate says which variables those are. Null: all of
     them, as for the last statement, whose links are the method's summary. A link with a hidden-content end is
     always written.
     */
    private Predicate<Variable> overlapWanted;

    public void setOverlapWanted(Predicate<Variable> overlapWanted) {
        this.overlapWanted = overlapWanted;
    }

    Predicate<Variable> overlapWanted() {
        return overlapWanted;
    }

    /** recipients this method's graph marked as alternatives: whether a retry without them differs */
    public int alternativesMarked() {
        return ids.alternativesMarked();
    }
}
