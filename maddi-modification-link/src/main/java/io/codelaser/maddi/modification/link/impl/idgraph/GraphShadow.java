/*
 * maddi: a modification analyzer for duplication detection and immutability.
 * Copyright 2020-2026, CodeLaser BV, https://github.com/CodeLaser/maddi
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.codelaser.maddi.modification.link.impl.idgraph;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiPredicate;
import java.util.function.BinaryOperator;
import java.util.function.Function;
import java.util.function.IntUnaryOperator;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.translate.TranslationMap;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.graph.EngineTap;
import io.codelaser.maddi.modification.link.impl.graph.Fact;
import io.codelaser.maddi.modification.link.impl.graph.IncrementalFixpointEngine;
import io.codelaser.maddi.modification.link.impl.linkgraph.Graph;
import io.codelaser.maddi.modification.link.impl.linkgraph.GraphTap;
import io.codelaser.maddi.modification.link.impl.linkgraph.LinkGraph;
import io.codelaser.maddi.modification.prepwork.variable.Link;
import io.codelaser.maddi.modification.prepwork.variable.LinkNature;
import io.codelaser.maddi.modification.prepwork.variable.Links;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTable;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTableBuilder;

/**
 * Runs the link graph on ids ({@link IdLinkGraph}) next to the real one, in a real analysis: every call into a
 * {@link LinkGraph} / {@link Graph} from outside (through {@link GraphTap}) is replayed on an id graph over the
 * method's {@link VertexTable}, and before each statement's refresh the two graphs are compared: edges, closure,
 * assignment groups, '≡' groups of modification faces. The analysis itself keeps using the real graph. Switched on by
 * the gate {@code IDGRAPH=<n>}, which compares one statement in n; see id-graph.md.
 * <p>
 * The id graph's engine gets the real engine's label functions (captured through {@link EngineTap}) and the composite
 * filters on ids ({@link IdComposite}). What still needs {@link Variable}s is counted ("upcall"): the statement's
 * constant map ({@code replaceConstants}) and the predicates of {@code recompute} / {@code replaceReturnAffected}.
 */
public final class GraphShadow implements EngineTap.Factory, GraphTap.Factory {

    private static final int EXAMPLES = 8;
    private static final Map<String, AtomicLong> COUNTS = new ConcurrentHashMap<>();
    private static final Map<String, List<String>> FIRST = new ConcurrentHashMap<>();
    private static volatile int sample = 1;
    private static volatile boolean nullTerminal;

    // the real engines' configurations, until their LinkGraph is built
    private static final Map<IncrementalFixpointEngine<?, ?>, Config> CONFIGS =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final ThreadLocal<Boolean> BUILDING = ThreadLocal.withInitial(() -> false);
    private static final ThreadLocal<PerGraph> CURRENT = new ThreadLocal<>();

    public static void install(boolean nullConstantReturns, int sampleOneIn) {
        reset();
        nullTerminal = nullConstantReturns && !Gate.isSet("NULLCOMPOSE");
        sample = Math.max(1, sampleOneIn);
        GraphShadow shadow = new GraphShadow();
        EngineTap.Install.factory(shadow);
        GraphTap.Install.factory(shadow);
    }

    private static final String GATE = Gate.get("IDGRAPH");
    private static final AtomicBoolean GATED = new AtomicBoolean();

    /** With {@code IDGRAPH=<n>}: installs the shadow once per JVM, and logs its counts when the JVM exits. */
    public static void installIfGated(boolean nullConstantReturns) {
        if (GATE == null || !GATED.compareAndSet(false, true)) return;
        install(nullConstantReturns, Integer.parseInt(GATE));
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            Stats stats = stats();
            StringBuilder sb = new StringBuilder("IDGRAPH " + stats);
            stats.examples().forEach((k, v) -> v.forEach(e -> sb.append("\n  ").append(k).append(": ").append(e)));
            System.out.println(sb);
        }));
    }

    public static void uninstall() {
        EngineTap.Install.factory(null);
        GraphTap.Install.factory(null);
    }

    public static void reset() {
        COUNTS.clear();
        FIRST.clear();
    }

    public record Stats(Map<String, Long> counts, Map<String, List<String>> examples) {
        public long get(String key) {
            return counts.getOrDefault(key, 0L);
        }

        public long mismatches() {
            return counts.entrySet().stream().filter(e -> e.getKey().startsWith("mismatch:"))
                    .mapToLong(Map.Entry::getValue).sum();
        }

        @Override
        public String toString() {
            return counts.toString();
        }
    }

    public static Stats stats() {
        Map<String, Long> m = new TreeMap<>();
        COUNTS.forEach((k, v) -> m.put(k, v.get()));
        return new Stats(m, new TreeMap<>(FIRST));
    }

    private static void count(String what) {
        COUNTS.computeIfAbsent(what, _ -> new AtomicLong()).incrementAndGet();
    }

    private static void add(String what, long n) {
        COUNTS.computeIfAbsent(what, _ -> new AtomicLong()).addAndGet(n);
    }

    private static void note(String what, String example) {
        count(what);
        List<String> list = FIRST.computeIfAbsent(what, _ -> Collections.synchronizedList(new ArrayList<>()));
        if (list.size() < (what.equals("diverged-at") ? 400 : EXAMPLES)) list.add(example);
    }

    // ------------------------------------------------------------------ engine configurations

    private record Config(BinaryOperator<LinkNature> combine, BinaryOperator<LinkNature> best,
                          Predicate<LinkNature> valid, Function<LinkNature, Integer> score,
                          UnaryOperator<LinkNature> reverse, LinkNature[] implicitLabel) {
    }

    @Override
    @SuppressWarnings("unchecked")
    public <V, L> EngineTap<V, L> created(IncrementalFixpointEngine<V, L> engine, BinaryOperator<L> combine,
                                          BinaryOperator<L> best, Predicate<L> valid,
                                          Function<L, Integer> scoreFunction, UnaryOperator<L> reverse,
                                          Function<V, String> vertexPrinter, Comparator<V> vertexComparator,
                                          Predicate<V> acceptForComposite,
                                          BiPredicate<Fact<V, L>, V> acceptComposite) {
        if (BUILDING.get()) return null;
        LinkNature[] implicit = new LinkNature[1];
        CONFIGS.put(engine, new Config((BinaryOperator<LinkNature>) combine, (BinaryOperator<LinkNature>) best,
                (Predicate<LinkNature>) valid, (Function<LinkNature, Integer>) scoreFunction,
                (UnaryOperator<LinkNature>) reverse, implicit));
        return (EngineTap<V, L>) new ImplicitLabelTap(implicit);
    }

    // only to learn the implicit label ('∩', #92) the real engine is given
    private record ImplicitLabelTap(LinkNature[] implicit) implements EngineTap<Object, Object> {
        @Override
        public void setImplicitLabel(Object label, Predicate<Object> middleOk, BiPredicate<Object, Object> pairOk) {
            if (label instanceof LinkNature ln) implicit[0] = ln;
        }

        // @formatter:off
        @Override public void addVertex(Object v) { }
        @Override public void addSymmetricEdge(Object from, Object to, Object label, String statementIndex) { }
        @Override public void removeVertices(Set<Object> vertices) { }
        @Override public void recompute(Set<Object> affected, String si, Predicate<Fact<Object, Object>> a) { }
        @Override public void replaceReturnAffected(Object from, Object to, Object c, Object n, String s,
                                                    Predicate<Fact<Object, Object>> a) { }
        @Override public void refreshImplicit() { }
        @Override public void unionWith(IncrementalFixpointEngine<Object, Object> other) { }
        @Override public EngineTap<Object, Object> copied(IncrementalFixpointEngine<Object, Object> copy) { return null; }
        // @formatter:on
    }

    // ------------------------------------------------------------------ per graph

    // GRAPHSHADOW_METHODS=<regex>: only the graphs of the methods whose fully qualified name it finds
    private static final java.util.regex.Pattern METHODS = System.getenv("GRAPHSHADOW_METHODS") == null ? null
            : java.util.regex.Pattern.compile(System.getenv("GRAPHSHADOW_METHODS"));
    // GRAPHSHADOW_CALLS=<file>: for every graph that diverges, the calls that led there, appended to this file;
    // with GRAPHSHADOW_CALLS_ALL set, also at every comparison without a difference
    private static final java.nio.file.Path CALLS = System.getenv("GRAPHSHADOW_CALLS") == null ? null
            : java.nio.file.Path.of(System.getenv("GRAPHSHADOW_CALLS"));

    private static synchronized void writeCalls(String text) {
        try {
            java.nio.file.Files.writeString(CALLS, text, java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    @Override
    public GraphTap created(LinkGraph linkGraph) {
        Config config = CONFIGS.remove(linkGraph.graph().engine());
        if (config == null) {
            count("graph:no-engine-config");
            return null;
        }
        if (METHODS != null && !METHODS.matcher(String.valueOf(IdGraph.methodName())).find()) return null;
        count("graphs");
        IdGraph.CONST_NO_FACES = Graph.CONST_NO_FACES; // settable for tests
        VertexTableBuilder builder = linkGraph.vertexIds();
        VertexTable t = builder.table();
        if (Boolean.getBoolean("graphshadow.namedFields")) t.setFieldMaker(null);
        IdComposite composite = new IdComposite(t, nullTerminal);
        IncrementalFixpointEngine<Integer, LinkNature> engine;
        BUILDING.set(true);
        try {
            engine = new IncrementalFixpointEngine<>(config.combine(), config.best(), config.valid(), config.score(),
                    config.reverse(), t::printed, t::compare, composite.acceptForComposite(),
                    composite.acceptComposite());
        } finally {
            BUILDING.set(false);
        }
        if (config.implicitLabel()[0] != null) {
            engine.setImplicitLabel(config.implicitLabel()[0], composite.implicitMiddleOk(), composite.implicitPairOk());
        }
        IdGraph graph = new IdGraph(t, engine, Graph::altSourcesOff, _ -> { });
        return new PerGraph(linkGraph, builder, new IdLinkGraph(t, graph));
    }

    @Override
    public void stateCopied(Graph.State original, Graph.State copy) {
        PerGraph pg = CURRENT.get();
        if (pg != null) pg.copied(original, copy);
    }

    private static final class PerGraph implements GraphTap {
        final LinkGraph real;
        final VertexTableBuilder b;
        final VertexTable t;
        final IdLinkGraph core; // the id graph; "core" in the counts and examples too
        final IdentityHashMap<Graph.State, IdGraph.State> states = new IdentityHashMap<>();
        boolean broken;
        boolean diverged;
        long refreshes;
        String lastStatement = "";

        // the method being linked when this graph was made (LinkComputerImpl.currentMethod), for a method
        // the graph's vertices do not name (no return variable, no parameter)
        final String madeIn;

        PerGraph(LinkGraph real, VertexTableBuilder b, IdLinkGraph core) {
            this.real = real;
            this.b = b;
            this.t = b.table();
            t.onClash((what, name) -> noteClash(what, () -> name));
            this.core = core;
            this.madeIn = IdGraph.methodName();
        }

        private final StringBuilder calls = CALLS == null ? null : new StringBuilder();

        private void call(String what, Object... arguments) {
            if (calls == null || diverged) return;
            calls.append(what);
            for (Object o : arguments) calls.append(" | ").append(o);
            calls.append('\n');
        }

        private String typed(Variable v) {
            return v == null ? "-" : v + "{" + t.key(id(v)) + " : " + v.parameterizedType() + "}";
        }

        private String typed(java.util.Collection<Variable> vs) {
            return vs.stream().map(this::typed).sorted().toList().toString();
        }

        private String typed(Links links) {
            if (links == null || links.primary() == null) return "-";
            StringBuilder sb = new StringBuilder();
            for (Link l : links) {
                sb.append("\n        ").append(typed(l.from())).append(' ').append(l.linkNature()).append(' ')
                        .append(typed(l.to())).append(l.mediated() ? " mediated" : "").append(l.derived() ? " derived" : "");
            }
            return sb.toString();
        }

        private boolean live() {
            CURRENT.set(this);
            if (stoppedAt != null) {
                // the id graph stopped (expansion rounds, work ceiling) and the real graph is still in use: it went on
                note("stopped:core-only", stoppedAt);
                if (stoppedEnds != null) {
                    // the real graph's view of the vertices the id graph's last round kept changing, beside the id graph's
                    for (int end : stoppedEnds) note("stopped:state", stateOf(end));
                }
                stoppedAt = null;
                stoppedEnds = null;
            }
            return !broken;
        }

        // where the id graph's engine or expansion stopped, until we learn whether the real one's did too
        private String stoppedAt;
        private int[] stoppedEnds;

        private String stateOf(int id) {
            Graph g = real.graph();
            String key = t.key(id);
            Variable v = b.variable(id);
            Variable vertex = null;
            for (Variable x : g.engine().vertices()) {
                if (x.fullyQualifiedName().equals(t.name(id))) {
                    vertex = x;
                    break;
                }
            }
            StringBuilder sb = new StringBuilder(t.printed(id) + " [" + key + "] real: ");
            sb.append("vertex=").append(vertex == null ? "-" : vertex.getClass().getSimpleName());
            Variable any = v != null ? v : vertex;
            if (any == null) {
                sb.append(" (no instance)");
            } else {
                sb.append(" tf=").append(g.translateForward(any))
                        .append(" shared=").append(g.allShared(any))
                        .append(" inGraph=").append(g.verticesPartOf(any));
            }
            sb.append(" || core: ").append(core.graph().groupState(id));
            return sb.toString();
        }

        private void fail(String where, Throwable e) {
            broken = true;
            if (e.getClass().getSimpleName().equals("DegradedAnalysisException")) {
                stoppedAt = "work ceiling in " + where + " " + method(real.graph(), madeIn) + " @" + lastStatement;
            }
            StackTraceElement top = java.util.Arrays.stream(e.getStackTrace())
                    .filter(f -> f.getClassName().startsWith("io.codelaser")).findFirst().orElse(null);
            note("failure:" + where, e + " at " + top);
        }

        private int id(Variable v) {
            if (v != null && TRACE_NAME != null && TRACE_NAME.equals(v.fullyQualifiedName())) {
                System.out.println("GSTRACE @" + lastStatement + " " + v + " type=" + v.parameterizedType()
                                   + " instance=" + System.identityHashCode(v));
            }
            if (v == null) return VertexTable.NONE;
            int id = b.id(v);
            noteClash(id, v);
            return id;
        }

        /*
         What the two graphs cannot agree on, whatever the rules: an id is a name, and the real graph tells apart
         variables of one name by the instance it holds. 'kinds': '$__sv_a[0]' is the representative of 'a[0]' and
         element 0 of that of 'a' (#175). 'types': a variable with two types, and so with other fields (#250). 'fields':
         a field with two types (#251), 'virtual' a virtual one. 'names': two variables that are not equal. Counted per graph, and for the graphs that diverge: 'diverged-with:none' are
         differences with another cause.
         */
        private final Set<String> clashes = new java.util.TreeSet<>();
        private final Map<Integer, Variable> firstOfId = new HashMap<>();

        private void noteClash(int id, Variable v) {
            Variable first = firstOfId.putIfAbsent(id, v);
            if (first == null || first == v) return;
            String clash = !first.equals(v) ? "names"
                    : first.parameterizedType() != v.parameterizedType() && typeOf(first) != typeOf(v) ? "types" : null;
            if (clash != null) {
                noteClash(clash, () -> first + " : " + first.getClass().getSimpleName() + " " + first.parameterizedType()
                                       + " | " + v + " : " + v.getClass().getSimpleName() + " " + v.parameterizedType());
            }
        }

        private void noteClash(String clash, java.util.function.Supplier<String> what) {
            if (!clashes.add(clash)) return;
            count("graphs-with:" + clash);
            note("clash:" + clash, method(real.graph(), madeIn) + " @" + lastStatement + " " + what.get());
        }

        // a link end: if its vertex is not in the graph now, it enters with this instance's type (a reused name)
        private int entering(Variable v) {
            int id = id(v);
            if (v != null && !core.graph().engine().vertices().contains(id)) {
                if (b.table().type(id) != typeOf(v)) count("retyped");
                return b.retypeAs(v);
            }
            return id;
        }

        private int typeOf(Variable v) {
            return b.type(v.parameterizedType());
        }

        // -Dgraphshadow.trace=<fully qualified name>: every instance of that variable handed to the id graph
        private static final String TRACE_NAME = System.getProperty("graphshadow.trace");
        // how many lines of a difference are printed: GRAPHSHADOW_LINES in the environment, 4 by default
        private static final int EXAMPLE_LINES = System.getenv("GRAPHSHADOW_LINES") == null ? 4
                : Integer.parseInt(System.getenv("GRAPHSHADOW_LINES"));

        private Set<Integer> ids(Set<Variable> vs) {
            Set<Integer> result = new LinkedHashSet<>();
            for (Variable v : vs) result.add(id(v));
            return result;
        }

        private IdLinks links(Links links) {
            if (links == null) return null;
            if (links.primary() == null) return IdLinks.EMPTY;
            List<IdLink> list = new ArrayList<>();
            for (Link l : links) {
                list.add(new IdLink(entering(l.from()), l.linkNature(), entering(l.to()), l.mediated(), l.derived()));
            }
            return new IdLinks(entering(links.primary()), List.copyOf(list));
        }

        // an id fact as the real graph's, for a predicate that reads Variables; null when an end was never seen
        private Fact<Variable, LinkNature> fact(Fact<Integer, LinkNature> f) {
            Variable s = b.variable(f.source(), real.runtime());
            Variable tg = b.variable(f.target(), real.runtime());
            if (s == null || tg == null) {
                // a representative the id graph made itself: the real graph has the variable. A compared statement gives
                // every vertex its id, so only a run that compares one statement in n comes here
                for (Variable v : real.graph().engine().vertices()) id(v);
                s = b.variable(f.source(), real.runtime());
                tg = b.variable(f.target(), real.runtime());
            }
            if (s == null || tg == null) {
                count("upcall:fact-unknown-vertex");
                return null;
            }
            count("upcall:fact");
            return new Fact<>(s, tg, f.label());
        }

        private Predicate<Fact<Integer, LinkNature>> predicate(Predicate<Fact<Variable, LinkNature>> p) {
            return f -> {
                Fact<Variable, LinkNature> real = fact(f);
                return real == null || p.test(real);
            };
        }

        void copied(Graph.State original, Graph.State copy) {
            IdGraph.State s = states.get(original);
            if (s != null) states.put(copy, s.copy());
        }

        @Override
        public void compute(String statementIndex, Map<Variable, Links> newLinks, Set<Variable> toRemove,
                            TranslationMap replaceConstants, Map<Variable, Set<MethodInfo>> modified) {
            if (!live()) return;
            try {
                lastStatement = statementIndex;
                Map<Integer, IdLinks> in = new LinkedHashMap<>();
                newLinks.forEach((k, v) -> in.put(id(k), links(v)));
                IntUnaryOperator constants = replaceConstants == null ? null : v -> {
                    Variable var = b.variable(v, real.runtime());
                    if (var == null) {
                        count("upcall:constants-unknown-vertex");
                        return v;
                    }
                    count("upcall:constants");
                    Variable translated = replaceConstants.translateVariableRecursively(var);
                    // unchanged: no variable of the analysis when it was built from the id
                    if (translated == var) return v;
                    return translated == null ? VertexTable.NONE : id(translated);
                };
                if (calls != null) {
                    call("compute @" + statementIndex, "remove " + typed(toRemove), "modified " + typed(modified.keySet()),
                            "constants " + (replaceConstants != null));
                    newLinks.forEach((k, v) -> call("    " + typed(k) + ":" + typed(v)));
                }
                count("computes");
                lastStatement = statementIndex;
                core.compute(statementIndex, in, ids(toRemove), constants, ids(modified.keySet()));
            } catch (IdLinkGraph.ExpansionRounds e) {
                note("core:expansion-rounds", statementIndex);
                broken = true;
                stoppedAt = "expansion rounds " + method(real.graph(), madeIn) + " @" + statementIndex + " last round: "
                            + e.getMessage();
                stoppedEnds = e.ends;
            } catch (RuntimeException | AssertionError e) {
                fail("compute", e);
            }
        }

        @Override
        public void carryReturn(Links linksBeforeThisStatement) {
            if (!live()) return;
            try {
                if (calls != null) call("carryReturn", typed(linksBeforeThisStatement));
                core.carryReturn(links(linksBeforeThisStatement));
            } catch (RuntimeException | AssertionError e) {
                fail("carryReturn", e);
            }
        }

        @Override
        public void snapshot(Graph.State result) {
            if (!live()) return;
            call("snapshot", System.identityHashCode(result));
            states.put(result, core.graph().snapshot());
        }

        @Override
        public void detach(Graph.State result) {
            if (!live()) return;
            call("detach", System.identityHashCode(result));
            states.put(result, core.graph().detach());
        }

        @Override
        public void restore(Graph.State state) {
            if (!live()) return;
            IdGraph.State s = states.get(state);
            if (s == null) {
                fail("restore", new IllegalStateException("unknown state"));
                return;
            }
            call("restore", System.identityHashCode(state));
            core.graph().restore(s);
        }

        @Override
        public void join(List<Graph.State> alternatives, String statementIndex) {
            if (!live()) return;
            List<IdGraph.State> list = new ArrayList<>();
            for (Graph.State s : alternatives) {
                IdGraph.State cs = states.get(s);
                if (cs == null) {
                    fail("join", new IllegalStateException("unknown state"));
                    return;
                }
                list.add(cs);
            }
            try {
                call("join @" + statementIndex, alternatives.stream().map(System::identityHashCode).toList());
                core.graph().join(list, statementIndex);
            } catch (RuntimeException | AssertionError e) {
                fail("join", e);
            }
        }

        @Override
        public void enterAlternatives() {
            if (live()) core.graph().enterAlternatives();
        }

        @Override
        public void leaveAlternatives() {
            if (live()) core.graph().leaveAlternatives();
        }

        @Override
        public void markPatternBinding(Variable container, Variable binding) {
            if (live()) core.graph().markPatternBinding(id(container), id(binding));
        }

        @Override
        public void markPatternBindingAlias(Variable original, Variable alias) {
            if (live()) core.graph().markPatternBindingAlias(id(original), id(alias));
        }

        @Override
        public void refreshImplicit() {
            if (!live()) return;
            try {
                call("compare");
                if (!diverged && refreshes++ % sample == 0) compare();
                core.graph().refreshImplicit();
            } catch (RuntimeException | AssertionError e) {
                fail("refreshImplicit", e);
            }
        }

        @Override
        public void recompute(Set<Variable> affected, String statementIndex,
                              Predicate<Fact<Variable, LinkNature>> acceptRemoval) {
            if (!live()) return;
            try {
                if (calls != null) call("recompute @" + statementIndex, typed(affected));
                core.graph().recompute(ids(affected), statementIndex, predicate(acceptRemoval));
            } catch (RuntimeException | AssertionError e) {
                fail("recompute", e);
            }
        }

        @Override
        public void replaceReturnAffected(Variable from, Variable to, LinkNature currentLinkNature,
                                          LinkNature newLinkNature, String skipStatementIndex,
                                          Predicate<Fact<Variable, LinkNature>> acceptRaw) {
            if (!live()) return;
            try {
                core.graph().replaceReturnAffected(id(from), id(to), currentLinkNature, newLinkNature,
                        skipStatementIndex, predicate(acceptRaw));
            } catch (RuntimeException | AssertionError e) {
                fail("replaceReturnAffected", e);
            }
        }

        @Override
        public void drainRaw() {
            if (live()) core.graph().drainRaw();
        }

        @Override
        public void drainDirtyVariables() {
            if (live()) core.graph().drainDirtyVariables();
        }

        @Override
        public void liftElementsLeavingScope(Set<Variable> toRemove, String statementIndex) {
            if (!live()) return;
            try {
                if (calls != null) call("lift @" + statementIndex, typed(toRemove));
                core.graph().liftElementsLeavingScope(ids(toRemove), statementIndex);
            } catch (RuntimeException | AssertionError e) {
                fail("liftElementsLeavingScope", e);
            }
        }

        @Override
        public void clearByCall(Variable variable, String statementIndex) {
            if (!live()) return;
            try {
                if (calls != null) call("clearByCall @" + statementIndex, typed(variable));
                core.graph().clear(id(variable), statementIndex);
            } catch (RuntimeException | AssertionError e) {
                fail("clearByCall", e);
            }
        }

        @Override
        public void remove(Set<Variable> toRemove) {
            if (!live()) return;
            try {
                if (calls != null) call("remove", typed(toRemove));
                core.graph().remove(ids(toRemove));
            } catch (RuntimeException | AssertionError e) {
                fail("remove", e);
            }
        }

        // ---------------------------------------------------------- the comparison

        private void compare() {
            count("comparisons");
            Graph g = real.graph();
            IdGraph c = core.graph();
            boolean differs = false;
            differing.clear();
            // edges
            Set<String> realEdges = new HashSet<>();
            for (Map.Entry<Variable, Map<Variable, LinkNature>> e : g.edges()) {
                int from = id(e.getKey());
                e.getValue().forEach((to, ln) -> realEdges.add(from + " " + ln + " " + id(to)));
            }
            Set<String> coreEdges = new HashSet<>();
            for (Map.Entry<Integer, Map<Integer, LinkNature>> e : c.edges()) {
                int from = e.getKey();
                e.getValue().forEach((to, ln) -> coreEdges.add(from + " " + ln + " " + to));
            }
            differs |= diff("edges", realEdges, coreEdges);
            // closure
            Set<String> realClosure = new HashSet<>();
            for (Variable v : g.engine().vertices()) {
                int from = id(v);
                for (Map.Entry<Variable, LinkNature> e : g.engine().successors(v)) {
                    realClosure.add(from + " " + e.getValue() + " " + id(e.getKey()));
                }
            }
            Set<String> coreClosure = new HashSet<>();
            for (int v : c.engine().vertices()) {
                for (Map.Entry<Integer, LinkNature> e : c.engine().successors(v)) {
                    coreClosure.add(v + " " + e.getValue() + " " + e.getKey());
                }
            }
            differs |= diff("closure", realClosure, coreClosure);
            // assignment groups, as seen from every real vertex and its scopes
            Set<String> realShared = new HashSet<>();
            Set<String> coreShared = new HashSet<>();
            for (Variable v : g.engine().vertices()) {
                int id = id(v);
                Set<Integer> rs = new java.util.TreeSet<>();
                for (Variable s : g.allShared(v)) rs.add(id(s));
                realShared.add(id + "=" + rs);
                coreShared.add(id + "=" + new java.util.TreeSet<>(c.allShared(id)));
            }
            differs |= diff("shared", realShared, coreShared);
            // every variable that was translated: its rep and its group (members of a group are no engine vertices)
            Set<String> realForward = new HashSet<>();
            Set<String> coreForward = new HashSet<>();
            int known = t.size();
            for (int id = 0; id < known; id++) {
                Variable v = b.variable(id);
                if (v == null) continue;
                Set<Integer> rs = new java.util.TreeSet<>();
                for (Variable s : g.allShared(v)) rs.add(id(s));
                realForward.add(id + "→" + id(g.translateForward(v)) + " " + rs);
                coreForward.add(id + "→" + c.translateForward(id) + " " + new java.util.TreeSet<>(c.allShared(id)));
            }
            differs |= diff("groups", realForward, coreForward);
            // '≡' groups of modification faces
            Set<String> realEq = new HashSet<>();
            g.eqVariables().forEach(v -> realEq.add(String.valueOf(id(v))));
            Set<String> coreEq = new HashSet<>();
            c.eqVariables().forEach(v -> coreEq.add(String.valueOf(v)));
            differs |= diff("eq", realEq, coreEq);
            add("compared:edges", realEdges.size());
            add("compared:closure", realClosure.size());
            add("compared:shared", realShared.size());
            add("compared:eq", realEq.size());
            if (!differs && calls != null && System.getenv("GRAPHSHADOW_CALLS_ALL") != null) {
                writeCalls("=== same " + method(g, madeIn) + " @" + lastStatement + "\n" + calls + "--- both\n" + lines(realEdges));
            }
            if (differs) {
                // the first divergence of this method's graph: later statements inherit it, and are not compared
                if (calls != null) {
                    writeCalls("=== " + method(g, madeIn) + " @" + lastStatement + " " + firstDiff + "\n" + calls
                               + "--- real\n" + lines(realEdges) + "--- core\n" + lines(coreEdges) + "\n");
                }
                diverged = true;
                count("diverged-graphs");
                // which parts differ: 'edges' alone, with an equal closure, is another set of direct edges for the
                // same facts
                count("diverged-in:" + String.join("+", differing));
                count("diverged-with:" + (clashes.isEmpty() ? "none" : String.join("+", clashes)));
                note("diverged-at", method(g, madeIn) + " @" + lastStatement + " " + String.join("+", differing)
                                    + " with " + (clashes.isEmpty() ? "none" : String.join("+", clashes)) + ": " + firstDiff);
                if (Boolean.getBoolean("graphshadow.debug")) debug(g, c);
            }
        }

        private String lines(Set<String> edges) {
            return edges.stream().map(e -> print(Set.of(e), false)).sorted()
                    .collect(java.util.stream.Collectors.joining("\n")) + "\n";
        }

        private final List<String> differing = new ArrayList<>();
        private String firstDiff = "";
        private final Set<Integer> diffIds = new java.util.TreeSet<>();

        // -Dgraphshadow.debug=true: for each vertex of the first divergence, both sides' view of it
        private void debug(Graph g, IdGraph c) {
            for (int id : diffIds) {
                Variable v = b.variable(id);
                if (v == null) continue;
                StringBuilder realOut = new StringBuilder();
                for (Map.Entry<Variable, Map<Variable, LinkNature>> e : g.edges()) {
                    if (e.getKey().equals(v)) e.getValue().forEach((to, ln) -> realOut.append(ln).append(' ').append(to)
                            .append('{').append(to.fullyQualifiedName()).append("} "));
                }
                StringBuilder coreOut = new StringBuilder();
                for (Map.Entry<Integer, Map<Integer, LinkNature>> e : c.edges()) {
                    if (e.getKey() == id) e.getValue().forEach((to, ln) -> coreOut.append(ln).append(' ')
                            .append(t.printed(to)).append('{').append(t.key(to)).append("} "));
                }
                System.out.println("GRAPHSHADOW-EDGES " + t.printed(id) + "{" + t.key(id) + "} | real " + realOut
                                   + "| core " + coreOut);
            }
            Set<Integer> withScopes = new java.util.TreeSet<>(diffIds);
            for (int id : diffIds) if (t.parent(id) != VertexTable.NONE) withScopes.add(t.parent(id));
            for (int id : withScopes) {
                Variable v = b.variable(id);
                if (v == null) continue;
                String realFlags;
                try {
                    realFlags = "hvf=" + io.codelaser.maddi.modification.prepwork.Util.hasVirtualFields(v) + " mutable="
                                + new io.codelaser.maddi.modification.common.AnalysisHelper()
                                        .typeImmutable(v.parameterizedType()).isMutable();
                } catch (RuntimeException | AssertionError e) {
                    realFlags = "flags: " + e;
                }
                System.out.println("GRAPHSHADOW-FLAGS " + t.printed(id) + " | real " + realFlags + " type="
                                   + v.parameterizedType() + " | core hvf=" + t.flag(id, VertexTable.HAS_VIRTUAL_FIELDS)
                                   + " mutable=" + t.typeFlag(t.type(id), VertexTable.T_MUTABLE));
            }
            for (int id : diffIds) {
                Variable v = b.variable(id);
                String real = v == null ? "(no variable)"
                        : "fwd=" + t.printed(id(g.translateForward(v))) + " key=" + v.fullyQualifiedName()
                          + " vertex=" + g.engine().vertices().contains(v) + " type=" + v.parameterizedType();
                String vm = v == null ? "-" : String.valueOf(io.codelaser.maddi.modification.prepwork.Util
                        .isVirtualModification(v));
                int f = t.fieldOf(id);
                System.out.println("GRAPHSHADOW " + t.printed(id) + " | real " + real + " vm=" + vm + " | core fwd="
                                   + t.printed(c.translateForward(id)) + " key=" + t.key(id) + " vertex="
                                   + c.engine().vertices().contains(id) + " kind=" + t.kind(id) + " vm="
                                   + t.isVirtualModification(id)
                                   + (f == VertexTable.NONE ? "" : " field=" + t.fieldName(f) + "/"
                                                                   + t.fieldFlag(f, VertexTable.F_MODIFICATION)));
            }
        }

        // the method, from a return variable or parameter among the vertices
        private static String method(Graph g, String madeIn) {
            for (Variable v : g.engine().vertices()) {
                if (v instanceof io.codelaser.maddi.modification.prepwork.variable.ReturnVariable rv) {
                    return rv.methodInfo().fullyQualifiedName();
                }
                if (v instanceof io.codelaser.maddi.cst.api.info.ParameterInfo pi) {
                    return pi.methodInfo().fullyQualifiedName();
                }
            }
            return madeIn;
        }

        private boolean diff(String what, Set<String> real, Set<String> core) {
            if (real.equals(core)) return false;
            Set<String> onlyReal = new java.util.TreeSet<>(real);
            onlyReal.removeAll(core);
            Set<String> onlyCore = new java.util.TreeSet<>(core);
            onlyCore.removeAll(real);
            if (firstDiff.isEmpty()) {
                for (String l : onlyReal) for (String n : l.split("[^0-9-]+")) if (!n.isEmpty()) diffIds.add(Integer.parseInt(n));
                for (String l : onlyCore) for (String n : l.split("[^0-9-]+")) if (!n.isEmpty()) diffIds.add(Integer.parseInt(n));
            }
            // two variables can print the same (the owner of a '§m'): then their keys
            boolean keys = print(onlyReal, false).equals(print(onlyCore, false));
            String line = "real only " + print(onlyReal, keys) + " | core only " + print(onlyCore, keys);
            note("mismatch:" + what, line);
            differing.add(what);
            if (firstDiff.isEmpty()) firstDiff = what + ": " + line;
            return true;
        }

        // the ids in a diff line, printed
        private String print(Set<String> lines, boolean keys) {
            StringBuilder sb = new StringBuilder("[");
            int n = 0;
            for (String line : lines) {
                if (n++ == EXAMPLE_LINES) {
                    sb.append(", ... ").append(lines.size()).append(" in all");
                    break;
                }
                if (n > 1) sb.append(", ");
                sb.append(java.util.regex.Pattern.compile("-?\\d+").matcher(line).replaceAll(mr -> {
                    int id = Integer.parseInt(mr.group());
                    return id >= 0 && id < t.size() ? java.util.regex.Matcher.quoteReplacement(keys ? t.key(id) : t.printed(id))
                            : mr.group();
                }));
            }
            return sb.append("]").toString();
        }
    }
}
