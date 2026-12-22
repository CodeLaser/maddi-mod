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

import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.graph.IncrementalFixpointEngine;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTable;
import io.codelaser.maddi.modification.prepwork.variable.LinkNature;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.SequencedCollection;
import java.util.SequencedMap;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntBinaryOperator;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Diagnostic {@code GRAPHLOG=<dir>}: every call Java's side makes into a method's link core, for a replay elsewhere
 * (the Rust port's graph oracle). One file per thread, {@code graph-<pid>-<thread>.log}; a line is the graph's
 * number, a tab, then:
 * <ul>
 *     <li>{@code create}, the options, the table's gates, the method's name, then the engine's work ceiling and the
 *     two switches tests set ({@code DEGRADE_ON_ALT_SOURCES_FOR_TESTING}, {@code CONST_NO_FACES});</li>
 *     <li>a call: its name and arguments, then what it makes Java answer (below), then {@code =} and its result,
 *     or {@code !} and the exception it throws;</li>
 *     <li>inside a call, {@code maker} and the question of the table's field maker or type order, the table calls
 *     the answer makes (Java's, so logged), then {@code answer} and the answer: the vertex oracle's format.</li>
 * </ul>
 * A call is Java's when no call of the core is under way, or when the innermost one is an answer of Java's: the core's
 * own calls of the table and of the graph are the port's to make. Arguments are written in the order the core sees
 * them; a result that is an unordered set is written sorted. Values: a label as {@link EngineLog#label}, a link
 * {@code from label to mediated derived}, links {@code primary:link|link}, a kind its ordinal, a list {@code [a;b]}, a set {@code {a;b}},
 * a state {@code S<n>}, {@code -} null and {@code \-} the string "-".
 */
public final class GraphLog implements VertexTable.Tap {
    public static final String DIR = Gate.get("GRAPHLOG");

    private static final AtomicInteger GRAPHS = new AtomicInteger();
    private static final List<Writer> WRITERS = new CopyOnWriteArrayList<>();
    private static final ThreadLocal<Writer> WRITER = ThreadLocal.withInitial(GraphLog::open);

    static {
        if (DIR != null) {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                for (Writer w : WRITERS) {
                    try {
                        synchronized (w) {
                            w.close();
                        }
                    } catch (IOException e) {
                        // at exit: nothing to do
                    }
                }
            }));
        }
    }

    private static Writer open() {
        try {
            Path dir = Path.of(DIR);
            Files.createDirectories(dir);
            Path file = dir.resolve("graph-" + ProcessHandle.current().pid() + "-" + Thread.currentThread().threadId()
                                    + ".log");
            Writer w = new BufferedWriter(Files.newBufferedWriter(file, StandardCharsets.UTF_8), 1 << 16);
            WRITERS.add(w);
            return w;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private final int id = GRAPHS.incrementAndGet();
    private final Writer out = WRITER.get();
    // the calls under way: 'C' the core's (a graph call), 'T' the table's, 'J' an answer of Java's
    private final ArrayDeque<Character> frames = new ArrayDeque<>();
    private final Map<IdGraph.State, Integer> states = new IdentityHashMap<>();

    private GraphLog() {
    }

    /**
     * From {@link IdLinkGraph#create}: a log on the table, whose field maker and type order are installed by now, and
     * the graph to make, logged.
     */
    static IdLinkGraph create(VertexTable t, IncrementalFixpointEngine<Integer, LinkNature> engine,
                              boolean objectGraphLinks, boolean nullTerminal, boolean altSourcesOff) {
        GraphLog log = new GraphLog();
        Predicate set = g -> System.getenv(g) != null;
        log.line("create", objectGraphLinks, nullTerminal, altSourcesOff, !set.test("NOFIELDTYPEFROMSCOPE"),
                set.test("SCOPETYPEFROMPARENT"), set.test("MFIELDFROMSCOPE"),
                "owner".equals(System.getenv("MFIELDFROMSCOPE")), set.test("PRINTCANON"), esc(t.methodName()),
                IncrementalFixpointEngine.workCeiling(), IdGraph.DEGRADE_ON_ALT_SOURCES_FOR_TESTING,
                IdGraph.CONST_NO_FACES);
        IntBinaryOperator order = t.typeOrder();
        t.setTypeOrder((a, b) -> log.answer("typeOrder", a, b, () -> order.applyAsInt(a, b)));
        VertexTable.FieldMaker maker = t.fieldMaker();
        if (maker != null) t.setFieldMaker(log.maker(maker));
        t.setTap(log);
        return new LoggedLinkGraph(log, t, new Logged(log, t, engine, altSourcesOff));
    }

    private interface Predicate {
        boolean test(String gate);
    }

    // ---- the frames

    private boolean inside() {
        Character top = frames.peek();
        return top != null && top != 'J';
    }

    @Override
    public <T> T call(String op, Supplier<T> body, Object... args) {
        return call('T', op, body, args);
    }

    <T> T core(String op, Supplier<T> body, Object... args) {
        return call('C', op, body, args);
    }

    private <T> T call(char kind, String op, Supplier<T> body, Object... args) {
        boolean logged = !inside();
        if (logged) {
            Object[] parts = new Object[args.length + 1];
            parts[0] = op;
            for (int i = 0; i < args.length; i++) parts[i + 1] = value(args[i], false);
            line(parts);
        }
        frames.push(kind);
        T result;
        try {
            result = body.get();
        } catch (RuntimeException | Error e) {
            if (logged) line("!", e.getClass().getSimpleName());
            throw e;
        } finally {
            frames.pop();
        }
        if (logged) line("=", value(result, true));
        return result;
    }

    void coreRun(String op, Runnable body, Object... args) {
        call('C', op, () -> {
            body.run();
            return null;
        }, args);
    }

    private int answer(String what, int a, int b, IntSupplier body) {
        line("maker", what, a, b);
        frames.push('J');
        int answer;
        try {
            answer = body.getAsInt();
        } finally {
            frames.pop();
        }
        line("answer", answer);
        return answer;
    }

    private VertexTable.FieldMaker maker(VertexTable.FieldMaker m) {
        return new VertexTable.FieldMaker() {
            @Override
            public int reowned(int field, int owner) {
                return answer("reowned", field, owner, () -> m.reowned(field, owner));
            }

            @Override
            public int reownedForType(int field, int type) {
                return answer("reownedForType", field, type, () -> m.reownedForType(field, type));
            }

            @Override
            public int ownContent(int field, int type) {
                return answer("ownContent", field, type, () -> m.ownContent(field, type));
            }

            @Override
            public int mFieldForType(int type) {
                return answer("mFieldForType", type, 0, () -> m.mFieldForType(type));
            }

            @Override
            public int mField(int owner) {
                return answer("mField", owner, 0, () -> m.mField(owner));
            }

            @Override
            public int modificationEquivalence(int fromType, int toType) {
                return answer("modificationEquivalence", fromType, toType,
                        () -> m.modificationEquivalence(fromType, toType));
            }

            @Override
            public int fieldTypeIn(int field, int scopeType) {
                return answer("fieldTypeIn", field, scopeType, () -> m.fieldTypeIn(field, scopeType));
            }

            @Override
            public int elementType(int type) {
                return answer("elementType", type, 0, () -> m.elementType(type));
            }

            @Override
            public int sliceType(int type, int negativeIndex) {
                return answer("sliceType", type, negativeIndex, () -> m.sliceType(type, negativeIndex));
            }
        };
    }

    // ---- the lines

    private void line(Object... parts) {
        StringBuilder sb = new StringBuilder().append(id);
        for (Object p : parts) sb.append('\t').append(p);
        sb.append('\n');
        synchronized (out) {
            try {
                out.write(sb.toString());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    // a string as a line holds it; the string "-" is '\-', as '-' is null (a statement index can be "-")
    static String esc(String s) {
        if ("-".equals(s)) return "\\-";
        return s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n");
    }

    // a value as a line holds it; 'result': an unordered set is sorted (its order is no one's), an argument's order
    // is the order the core sees
    private String value(Object o, boolean result) {
        return switch (o) {
            case null -> "-";
            case String s -> esc(s);
            case LinkNature l -> EngineLog.label(l);
            case VertexTable.Kind k -> String.valueOf(k.ordinal());
            case IdLink l -> l.from() + " " + EngineLog.label(l.linkNature()) + " " + l.to() + " "
                             + (l.mediated() ? 1 : 0) + " " + (l.derived() ? 1 : 0);
            case IdLinks ls -> ls.primary() + ":" + ls.links().stream().map(l -> value(l, result))
                    .collect(Collectors.joining("|"));
            case IdSharedVariable sv -> String.valueOf(sv.rep());
            case IdVirtualModificationIdenticals.Group g -> EngineLog.label(g.linkNature()) + " "
                                                            + value(g.members(), result);
            case IdGraph.State s -> "S" + states.computeIfAbsent(s, _ -> states.size());
            case int[] a -> java.util.Arrays.stream(a).mapToObj(Integer::toString).collect(Collectors.joining(","));
            case Map.Entry<?, ?> e -> value(e.getKey(), result) + " " + value(e.getValue(), result);
            case Map<?, ?> m -> collection(m.entrySet(), result && !(m instanceof SequencedMap<?, ?>), "<", ">");
            case Collection<?> c -> c instanceof SequencedCollection<?>
                    ? collection(c, false, "[", "]") : collection(c, result, "{", "}");
            default -> o.toString();
        };
    }

    private String collection(Collection<?> c, boolean sort, String open, String close) {
        Stream<String> s = c.stream().map(x -> value(x, sort));
        if (sort) s = s.sorted();
        return s.collect(Collectors.joining(";", open, close));
    }

    // ---- the graph, logged: a call from Java's side is written, the core's calls of its own methods are not

    static final class Logged extends IdGraph {
        private final GraphLog log;

        Logged(GraphLog log, VertexTable t, IncrementalFixpointEngine<Integer, LinkNature> engine,
               boolean altSourcesOff) {
            super(t, engine, altSourcesOff);
            this.log = log;
        }

        private <T> T c(String op, Supplier<T> body, Object... args) {
            return log.core(op, body, args);
        }

        private void r(String op, Runnable body, Object... args) {
            log.coreRun(op, body, args);
        }

        private boolean in() {
            return log.inside();
        }

        // a stream or an iterable is a list once it is logged: the caller consumes it after the call
        private static <T> List<T> list(Stream<T> s) {
            return s.toList();
        }

        private static <K, V> List<Map.Entry<K, V>> entries(Iterable<Map.Entry<K, V>> it) {
            List<Map.Entry<K, V>> list = new ArrayList<>();
            for (Map.Entry<K, V> e : it) list.add(Map.entry(e.getKey(), e.getValue()));
            return list;
        }

        @Override
        public Collection<Integer> allShared(int v) {
            return in() ? super.allShared(v) : c("allShared", () -> super.allShared(v), v);
        }

        @Override
        public int alternativesMarked() {
            return in() ? super.alternativesMarked() : c("alternativesMarked", super::alternativesMarked);
        }

        @Override
        public Set<Integer> assignmentSources(int v) {
            return in() ? super.assignmentSources(v) : c("assignmentSources", () -> super.assignmentSources(v), v);
        }

        @Override
        public void clear(int v, String statementIndex) {
            if (in()) super.clear(v, statementIndex);
            else r("clear", () -> super.clear(v, statementIndex), v, statementIndex);
        }

        @Override
        public Iterable<Map.Entry<Integer, LinkNature>> closure(int v) {
            return in() ? super.closure(v) : c("closure", () -> entries(super.closure(v)), v);
        }

        @Override
        public Stream<Map.Entry<Integer, LinkNature>> closureStream(int v) {
            return in() ? super.closureStream(v)
                    : c("closureStream", () -> list(super.closureStream(v).map(e -> Map.entry(e.getKey(),
                    e.getValue()))), v).stream();
        }

        @Override
        public boolean containsVariable(int v) {
            return in() ? super.containsVariable(v) : c("containsVariable", () -> super.containsVariable(v), v);
        }

        @Override
        public Set<Integer> derivedShared(int v) {
            return in() ? super.derivedShared(v) : c("derivedShared", () -> super.derivedShared(v), v);
        }

        @Override
        public State detach() {
            return in() ? super.detach() : c("detach", super::detach);
        }

        @Override
        public Set<Integer> detachedAliases(int v) {
            return in() ? super.detachedAliases(v) : c("detachedAliases", () -> super.detachedAliases(v), v);
        }

        @Override
        public Set<IdSharedVariable> detachedReps(int v) {
            return in() ? super.detachedReps(v) : c("detachedReps", () -> super.detachedReps(v), v);
        }

        @Override
        public Set<Integer> drainDirtyVariables() {
            return in() ? super.drainDirtyVariables() : c("drainDirtyVariables", super::drainDirtyVariables);
        }

        @Override
        public void drainRaw() {
            if (in()) super.drainRaw();
            else r("drainRaw", super::drainRaw);
        }

        @Override
        public void dropTemporaries(Set<Integer> before) {
            if (in()) super.dropTemporaries(before);
            else r("dropTemporaries", () -> super.dropTemporaries(before), before);
        }

        @Override
        public Iterable<Map.Entry<Integer, Map<Integer, LinkNature>>> edges() {
            return in() ? super.edges() : c("edges", () -> entries(super.edges()));
        }

        @Override
        public Iterable<Map.Entry<Integer, Map<Integer, LinkNature>>> edgesWithEquivalence() {
            return in() ? super.edgesWithEquivalence() : c("edgesWithEquivalence",
                    () -> entries(super.edgesWithEquivalence()));
        }

        @Override
        public void enterAlternatives() {
            if (in()) super.enterAlternatives();
            else r("enterAlternatives", super::enterAlternatives);
        }

        @Override
        public Stream<IdVirtualModificationIdenticals.Group> eqGroups(int v) {
            return in() ? super.eqGroups(v) : c("eqGroups", () -> list(super.eqGroups(v)), v).stream();
        }

        @Override
        public Stream<Integer> eqVariables() {
            return in() ? super.eqVariables() : c("eqVariables", () -> list(super.eqVariables())).stream();
        }

        @Override
        public Stream<Integer> eqVariables(int v) {
            return in() ? super.eqVariables(v) : c("eqVariablesOf", () -> list(super.eqVariables(v)), v).stream();
        }

        @Override
        public Stream<Integer> expandRepToMembers(int v) {
            return in() ? super.expandRepToMembers(v)
                    : c("expandRepToMembers", () -> list(super.expandRepToMembers(v)), v).stream();
        }

        @Override
        public boolean isDirect(int from, LinkNature ln, int to) {
            return in() ? super.isDirect(from, ln, to) : c("isDirect", () -> super.isDirect(from, ln, to), from, ln,
                    to);
        }

        @Override
        public boolean isFreshObjectReturn(int v) {
            return in() ? super.isFreshObjectReturn(v) : c("isFreshObjectReturn", () -> super.isFreshObjectReturn(v),
                    v);
        }

        @Override
        public boolean isMediatedPair(int a, int b) {
            return in() ? super.isMediatedPair(a, b) : c("isMediatedPair", () -> super.isMediatedPair(a, b), a, b);
        }

        @Override
        public boolean isPatternBindingOrAlias(int container, int part) {
            return in() ? super.isPatternBindingOrAlias(container, part)
                    : c("isPatternBindingOrAlias", () -> super.isPatternBindingOrAlias(container, part), container,
                    part);
        }

        @Override
        public boolean isPureAssignmentSource(int v) {
            return in() ? super.isPureAssignmentSource(v)
                    : c("isPureAssignmentSource", () -> super.isPureAssignmentSource(v), v);
        }

        @Override
        public void join(List<State> alternatives, String statementIndex) {
            if (in()) super.join(alternatives, statementIndex);
            else r("join", () -> super.join(alternatives, statementIndex), alternatives, statementIndex);
        }

        @Override
        public void leaveAlternatives() {
            if (in()) super.leaveAlternatives();
            else r("leaveAlternatives", super::leaveAlternatives);
        }

        @Override
        public void leaveScope(Set<Integer> toRemove, String statementIndex) {
            if (in()) super.leaveScope(toRemove, statementIndex);
            else r("leaveScope", () -> super.leaveScope(toRemove, statementIndex), toRemove, statementIndex);
        }

        @Override
        public List<String> leftoversOf(int root) {
            return in() ? super.leftoversOf(root) : c("leftoversOf", () -> super.leftoversOf(root), root);
        }

        @Override
        public void liftElementsLeavingScope(Set<Integer> toRemove, String statementIndex) {
            if (in()) super.liftElementsLeavingScope(toRemove, statementIndex);
            else r("liftElementsLeavingScope", () -> super.liftElementsLeavingScope(toRemove, statementIndex),
                    toRemove, statementIndex);
        }

        @Override
        public int markGroupMirrors(Collection<Integer> primaries) {
            return in() ? super.markGroupMirrors(primaries)
                    : c("markGroupMirrors", () -> super.markGroupMirrors(primaries), primaries);
        }

        @Override
        public void markMirrors(int primary) {
            if (in()) super.markMirrors(primary);
            else r("markMirrors", () -> super.markMirrors(primary), primary);
        }

        @Override
        public void markPatternBinding(int container, int binding) {
            if (in()) super.markPatternBinding(container, binding);
            else r("markPatternBinding", () -> super.markPatternBinding(container, binding), container, binding);
        }

        @Override
        public void markPatternBindingAlias(int original, int alias) {
            if (in()) super.markPatternBindingAlias(original, alias);
            else r("markPatternBindingAlias", () -> super.markPatternBindingAlias(original, alias), original, alias);
        }

        @Override
        public void recompute(Set<Integer> affected, String statementIndex, List<LinkNature> removable) {
            if (in()) super.recompute(affected, statementIndex, removable);
            else r("recompute", () -> super.recompute(affected, statementIndex, removable), affected,
                    statementIndex, removable);
        }

        @Override
        public void refreshImplicit() {
            if (in()) super.refreshImplicit();
            else r("refreshImplicit", super::refreshImplicit);
        }

        @Override
        public int rehome(int v, int from, int to) {
            return in() ? super.rehome(v, from, to) : c("graphRehome", () -> super.rehome(v, from, to), v, from, to);
        }

        @Override
        public Set<Integer> replaceReturnAffected(int from, int to, LinkNature current, LinkNature next,
                                                  String skipStatementIndex, int flipOwner) {
            return in() ? super.replaceReturnAffected(from, to, current, next, skipStatementIndex, flipOwner)
                    : c("replaceReturnAffected", () -> super.replaceReturnAffected(from, to, current, next,
                    skipStatementIndex, flipOwner), from, to, current, next, skipStatementIndex, flipOwner);
        }

        @Override
        public void restore(State state) {
            if (in()) super.restore(state);
            else r("restore", () -> super.restore(state), state);
        }

        @Override
        public Stream<IdLink> sharedAssignmentEdgeStream(int primary) {
            return in() ? super.sharedAssignmentEdgeStream(primary)
                    : c("sharedAssignmentEdgeStream", () -> list(super.sharedAssignmentEdgeStream(primary)),
                    primary).stream();
        }

        @Override
        public int size() {
            return in() ? super.size() : c("size", super::size);
        }

        @Override
        public int sizeOfClosure() {
            return in() ? super.sizeOfClosure() : c("sizeOfClosure", super::sizeOfClosure);
        }

        @Override
        public int sizeOfWitnesses() {
            return in() ? super.sizeOfWitnesses() : c("sizeOfWitnesses", super::sizeOfWitnesses);
        }

        @Override
        public State snapshot() {
            return in() ? super.snapshot() : c("snapshot", super::snapshot);
        }

        @Override
        public State copyState(State state) {
            return in() ? super.copyState(state) : c("copyState", () -> super.copyState(state), state);
        }

        @Override
        public void chargeExtraction(int links) {
            if (in()) super.chargeExtraction(links);
            else r("chargeExtraction", () -> super.chargeExtraction(links), links);
        }

        @Override
        public Set<Integer> groupVariables(int rep) {
            return in() ? super.groupVariables(rep) : c("groupVariables", () -> super.groupVariables(rep), rep);
        }

        @Override
        public Set<Integer> temporaries() {
            return in() ? super.temporaries() : c("temporaries", super::temporaries);
        }

        @Override
        public int translateForward(int v) {
            return in() ? super.translateForward(v) : c("translateForward", () -> super.translateForward(v), v);
        }

        @Override
        public Set<Integer> variables() {
            return in() ? super.variables() : c("variables", super::variables);
        }

        @Override
        public Set<Integer> verticesPartOf(int base) {
            return in() ? super.verticesPartOf(base) : c("verticesPartOf", () -> super.verticesPartOf(base), base);
        }

        @Override
        public Set<Integer> verticesWithRepInScope() {
            return in() ? super.verticesWithRepInScope() : c("verticesWithRepInScope", super::verticesWithRepInScope);
        }

        @Override
        public Set<Integer> verticesWithReturnPrimary() {
            return in() ? super.verticesWithReturnPrimary()
                    : c("verticesWithReturnPrimary", super::verticesWithReturnPrimary);
        }

        @Override
        public Stream<IdLink> virtualModificationEdgeStream(int primary) {
            return in() ? super.virtualModificationEdgeStream(primary)
                    : c("virtualModificationEdgeStream", () -> list(super.virtualModificationEdgeStream(primary)),
                    primary).stream();
        }

        @Override
        public List<IdLink> vmiDirectionalFacts(int owner) {
            return in() ? super.vmiDirectionalFacts(owner)
                    : c("vmiDirectionalFacts", () -> super.vmiDirectionalFacts(owner), owner);
        }
    }

    static final class LoggedLinkGraph extends IdLinkGraph {
        private final GraphLog log;

        LoggedLinkGraph(GraphLog log, VertexTable t, IdGraph graph) {
            super(t, graph);
            this.log = log;
        }

        @Override
        public List<IdLinks> computeStart(String statementIndex, Map<Integer, IdLinks> newLinks,
                                          Set<Integer> toRemove, Set<Integer> computed) {
            return log.inside() ? super.computeStart(statementIndex, newLinks, toRemove, computed)
                    : log.core("computeStart", () -> super.computeStart(statementIndex, newLinks, toRemove, computed),
                    statementIndex, newLinks, toRemove, computed);
        }

        @Override
        public void computeFinish(String statementIndex, List<IdLinks> links, Set<Integer> modified) {
            if (log.inside()) super.computeFinish(statementIndex, links, modified);
            else log.coreRun("computeFinish", () -> super.computeFinish(statementIndex, links, modified),
                    statementIndex, links, modified);
        }

        @Override
        public void addBeforeBlock(String statementIndex, IdLinks links) {
            if (log.inside()) super.addBeforeBlock(statementIndex, links);
            else log.coreRun("addBeforeBlock", () -> super.addBeforeBlock(statementIndex, links), statementIndex, links);
        }

        @Override
        public void carryReturn(IdLinks before) {
            if (log.inside()) super.carryReturn(before);
            else log.coreRun("carryReturn", () -> super.carryReturn(before), before);
        }
    }
}
