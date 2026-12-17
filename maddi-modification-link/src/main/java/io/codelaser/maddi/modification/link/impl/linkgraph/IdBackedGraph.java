package io.codelaser.maddi.modification.link.impl.linkgraph;

import java.util.ArrayList;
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
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Stream;

import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.graph.Fact;
import io.codelaser.maddi.modification.link.impl.graph.IncrementalFixpointEngine;
import io.codelaser.maddi.modification.link.impl.idgraph.IdGraph;
import io.codelaser.maddi.modification.link.impl.idgraph.IdLink;
import io.codelaser.maddi.modification.link.impl.idgraph.IdLinks;
import io.codelaser.maddi.modification.link.impl.idgraph.IdSharedVariable;
import io.codelaser.maddi.modification.link.impl.localvar.SharedVariable;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTable;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTableBuilder;
import io.codelaser.maddi.modification.prepwork.variable.Link;
import io.codelaser.maddi.modification.prepwork.variable.LinkNature;
import io.codelaser.maddi.modification.prepwork.variable.Links;
import io.codelaser.maddi.modification.prepwork.variable.impl.LinksImpl;

/**
 * The link graph on integer ids, for callers that speak in {@link Variable}s: every question asked from outside is
 * translated, answered by an {@link IdGraph}, and the answer translated back ({@link VertexTableBuilder#materialize}).
 * Nothing is kept in the fields of {@link Graph} itself; what only {@code Graph}'s own computation calls is not
 * overridden, and {@code TestIdBackedGraph} lists it. See id-graph.md.
 */
public final class IdBackedGraph extends Graph {

    private static final boolean ON = !Gate.isSet("NOIDPRIMARY");

    /** Is the id graph the one that computes? Not under a tap, which observes or mirrors the graph on Variables. */
    public static boolean active() {
        return ON && GraphTap.Install.factory() == null;
    }

    private final Runtime runtime;
    private IdGraph ids;
    private VertexTableBuilder builder;

    public IdBackedGraph(Runtime runtime) {
        super(runtime);
        this.runtime = runtime;
    }

    void install(IdGraph ids, VertexTableBuilder builder) {
        this.ids = ids;
        this.builder = builder;
    }

    // ------------------------------------------------------------------------------------------ translation

    int id(Variable v) {
        return v == null ? VertexTable.NONE : builder.id(v);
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

    private Predicate<Fact<Integer, LinkNature>> onVariables(Predicate<Fact<Variable, LinkNature>> predicate) {
        return f -> predicate.test(new Fact<>(variable(f.source()), variable(f.target()), f.label()));
    }

    // ------------------------------------------------------------------------------------------ states

    private record IdState(IdGraph.State state) implements State {
        @Override
        public State copy() {
            return new IdState(state.copy());
        }
    }

    @Override
    public State snapshot() {
        return new IdState(ids.snapshot());
    }

    @Override
    public State detach() {
        return new IdState(ids.detach());
    }

    @Override
    public void restore(State state) {
        ids.restore(((IdState) state).state);
    }

    @Override
    public void join(List<State> alternatives, String statementIndex) {
        ids.join(alternatives.stream().map(s -> ((IdState) s).state).toList(), statementIndex);
    }

    @Override
    public void enterAlternatives() {
        ids.enterAlternatives();
    }

    @Override
    public void leaveAlternatives() {
        ids.leaveAlternatives();
    }

    // ------------------------------------------------------------------------------------------ changes

    @Override
    public void markPatternBinding(Variable container, Variable binding) {
        ids.markPatternBinding(id(container), id(binding));
    }

    @Override
    public void markPatternBindingAlias(Variable original, Variable alias) {
        ids.markPatternBindingAlias(id(original), id(alias));
    }

    @Override
    public void clearByCall(Variable variable, String statementIndex) {
        ids.clear(id(variable), statementIndex);
    }

    @Override
    public void recompute(Set<Variable> affected, String statementIndex,
                          Predicate<Fact<Variable, LinkNature>> acceptRemoval) {
        ids.recompute(ids(affected), statementIndex, onVariables(acceptRemoval));
    }

    @Override
    public Set<Variable> replaceReturnAffected(Variable from, Variable to, LinkNature currentLinkNature,
                                               LinkNature newLinkNature, String skipStatementIndex,
                                               Predicate<Fact<Variable, LinkNature>> acceptRaw) {
        return variables(ids.replaceReturnAffected(id(from), id(to), currentLinkNature, newLinkNature,
                skipStatementIndex, onVariables(acceptRaw)));
    }

    @Override
    public void liftElementsLeavingScope(Set<Variable> toRemove, String statementIndex) {
        ids.liftElementsLeavingScope(ids(toRemove), statementIndex);
    }

    @Override
    public void remove(Set<Variable> toRemove) {
        ids.remove(ids(toRemove));
    }

    @Override
    public void refreshImplicit() {
        ids.refreshImplicit();
    }

    @Override
    public void drainRaw() {
        ids.drainRaw();
    }

    @Override
    public Set<Variable> drainDirtyVariables() {
        Set<Integer> dirty = ids.drainDirtyVariables();
        return dirty == null ? null : variables(dirty);
    }

    // ------------------------------------------------------------------------------------------ questions

    @Override
    public Set<SharedVariable> detachedReps(Variable variable) {
        Set<IdSharedVariable> reps = ids.detachedReps(id(variable));
        if (reps.isEmpty()) return Set.of();
        Set<SharedVariable> result = new LinkedHashSet<>();
        for (IdSharedVariable rep : reps) result.add((SharedVariable) variable(rep.rep()));
        return result;
    }

    @Override
    public Set<Variable> groupMembers(SharedVariable rep) {
        return variables(ids.sharedVariables().groupVariables(id(rep)));
    }

    @Override
    public Set<Variable> detachedAliases(Variable variable) {
        return variables(ids.detachedAliases(id(variable)));
    }

    @Override
    public Set<Variable> verticesPartOf(Variable base) {
        return variables(ids.verticesPartOf(id(base)));
    }

    @Override
    public Set<Variable> verticesWithRepInScope() {
        return variables(ids.verticesWithRepInScope());
    }

    @Override
    public Set<Variable> verticesWithReturnPrimary() {
        return variables(ids.verticesWithReturnPrimary());
    }

    @Override
    public Collection<Variable> allShared(Variable variable) {
        Collection<Integer> shared = ids.allShared(id(variable));
        // as Graph: a variable in no group answers with the instance at hand
        return shared.size() == 1 && shared.iterator().next() == id(variable) ? List.of(variable) : variables(shared);
    }

    @Override
    public Set<Variable> derivedShared(Variable variable) {
        return variables(ids.derivedShared(id(variable)));
    }

    @Override
    public Set<Variable> assignmentSources(Variable variable) {
        return variables(ids.assignmentSources(id(variable)));
    }

    @Override
    public boolean isAssignmentSource(Variable recipient, Variable source) {
        return ids.assignmentSources(id(recipient)).contains(id(source));
    }

    @Override
    public boolean isPatternBindingOrAlias(Variable container, Variable part) {
        return ids.isPatternBindingOrAlias(id(container), id(part));
    }

    @Override
    public boolean isMediatedPair(Variable a, Variable b) {
        return ids.isMediatedPair(id(a), id(b));
    }

    @Override
    public boolean isDirect(Variable from, LinkNature linkNature, Variable to) {
        return ids.isDirect(id(from), linkNature, id(to));
    }

    @Override
    public boolean isFreshObjectReturn(Variable returnVariable) {
        return ids.isFreshObjectReturn(id(returnVariable));
    }

    @Override
    public boolean containsVariable(Variable primary) {
        return ids.containsVariable(id(primary));
    }

    @Override
    public Iterable<Map.Entry<Variable, Map<Variable, LinkNature>>> edges() {
        return edges(ids.edges());
    }

    @Override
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

    @Override
    public Stream<Variable> eqVariables() {
        return ids.eqVariables().map(this::variable);
    }

    @Override
    public Stream<Variable> eqVariables(Variable variable) {
        return ids.eqVariables(id(variable)).map(this::variable);
    }

    @Override
    public Stream<VirtualModificationIdenticals.Group> eqGroups(Variable variable) {
        return ids.eqGroups(id(variable))
                .map(g -> new VirtualModificationIdenticals.Group(g.linkNature(), variables(g.members())));
    }

    @Override
    public List<Link> vmiDirectionalFacts(Variable owner) {
        return ids.vmiDirectionalFacts(id(owner)).stream().map(this::link).toList();
    }

    @Override
    public Stream<Link> sharedAssignmentEdgeStream(Variable primary) {
        return ids.sharedAssignmentEdgeStream(id(primary)).map(this::link);
    }

    @Override
    public Stream<Link> virtualModificationEdgeStream(Variable primary) {
        return ids.virtualModificationEdgeStream(id(primary)).map(this::link);
    }

    @Override
    public boolean isPureAssignmentSource(Variable variable) {
        return ids.isPureAssignmentSource(id(variable));
    }

    @Override
    public Variable translateForward(Variable variable) {
        int id = id(variable);
        int forward = ids.translateForward(id);
        return forward == id ? variable : variable(forward);
    }

    @Override
    public Stream<Variable> expandRepToMembers(Variable variable) {
        int id = id(variable);
        // the caller's own instance for the vertex it asks about
        return ids.expandRepToMembers(id).map(m -> m == id ? variable : variable(m));
    }

    @Override
    public Variable rehome(Variable variable, Variable from, Variable to) {
        return variable(ids.rehome(id(variable), id(from), id(to)));
    }

    @Override
    public Set<Variable> variables() {
        return variables(ids.variables());
    }

    @Override
    Stream<Map.Entry<Variable, LinkNature>> closureStream(Variable variable) {
        return ids.closureStream(id(variable)).map(this::entry);
    }

    @Override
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

    /** There is no engine on Variables here; an empty one would answer every question with nothing. */
    @Override
    public IncrementalFixpointEngine<Variable, LinkNature> engine() {
        throw new UnsupportedOperationException("The link graph computes on ids, see workEngine()");
    }

    @Override
    public IncrementalFixpointEngine<?, LinkNature> workEngine() {
        return ids.engine();
    }

    @Override
    public List<String> closureLines(boolean canonical) {
        return canonical ? ids.engine().closureLines(this::canonicalVertex, canonicalNames()) : ids.engine().closureLines();
    }

    @Override
    public String closureDigest(boolean canonical) {
        return canonical ? ids.engine().closureDigest(this::canonicalVertex, canonicalNames())
                : ids.engine().closureDigest();
    }

    private String canonicalVertex(int id) {
        return LinkGraph.canonicalVertexPrinter(variable(id));
    }

    /*
     SVCANONDIGEST (diagnostic, notes section 37): a group written by its members, not by its name, which is that
     of the first assignment to arrive. '$__sv_x' becomes '$__SV{<first member by name>}'.
     */
    private UnaryOperator<String> canonicalNames() {
        Map<String, Integer> groups = ids.sharedVariables().groupsByName();
        List<String> names = new ArrayList<>(groups.keySet());
        names.sort(Comparator.comparingInt(String::length).reversed().thenComparing(Comparator.naturalOrder()));
        List<Map.Entry<Pattern, String>> patterns = new ArrayList<>();
        for (String name : names) {
            // a member spelled through no representative first: a name through another group's name follows the
            // order again, and in a group that holds its own face it never ends
            List<String> printed = ids.sharedVariables().groupVariables(groups.get(name)).stream()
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

    @Override
    public int size() {
        return ids.size();
    }

    @Override
    public int sizeOfClosure() {
        return ids.sizeOfClosure();
    }

    @Override
    public int sizeOfWitnesses() {
        return ids.sizeOfWitnesses();
    }

    @Override
    public String print() {
        return ids.print();
    }

    @Override
    public String printClosure() {
        return ids.printClosure();
    }

    @Override
    public String printEquivalence(Function<Variable, String> variablePrinter) {
        return ids.printEquivalence();
    }

    @Override
    public String printShared(Function<Variable, String> variablePrinter) {
        return ids.printShared();
    }

    // ALTCENSUS is a census of the graph on Variables
    @Override
    public void censusReturnGroups(String methodFqn) {
    }
}
