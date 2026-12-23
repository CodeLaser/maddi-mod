package io.codelaser.maddi.modification.link.impl.core;

import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.LinkNatureImpl;
import io.codelaser.maddi.modification.link.impl.graph.IncrementalFixpointEngine;
import io.codelaser.maddi.modification.link.impl.idgraph.IdAssembly;
import io.codelaser.maddi.modification.link.impl.idgraph.IdGraph;
import io.codelaser.maddi.modification.link.impl.idgraph.IdSharedVariables;
import io.codelaser.maddi.modification.link.impl.idgraph.IdLink;
import io.codelaser.maddi.modification.link.impl.idgraph.IdLinks;
import io.codelaser.maddi.modification.link.impl.idgraph.IdVirtualModificationIdenticals;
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
import java.util.Arrays;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.SequencedCollection;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.IntBinaryOperator;
import java.util.function.IntPredicate;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Diagnostic {@code GRAPHLOG=<dir>}: every call Java's side makes into a method's link core, for a replay elsewhere
 * (the Rust port's graph oracle). A decorator on the seam ({@link LinkCore#get} puts it around the core of the run,
 * whichever that is), so what passes through it is Java's by construction: the core's calls of its own table and
 * graph never do. One file per thread, {@code graph-<pid>-<thread>.log}; a line is the graph's number, a tab, then:
 * <ul>
 *     <li>{@code create}, the options, the table's switches ({@link CoreTable#switches}), the method's name, then the engine's work ceiling and the
 *     two switches tests set ({@code DEGRADE_ON_ALT_SOURCES_FOR_TESTING}, {@code CONST_NO_FACES}), then
 *     {@code ordered}: its sets are in their order (a log without it, from before the seam, wrote them sorted),
 *     then {@code ownFieldFaces=true|false} (#297; a log without it ran with false, unless it was asked for) and
 *     {@code outerIndexFaces=true|false} (#299, the same);</li>
 *     <li>a call: its name and arguments, then what it makes Java answer (below), then {@code =} and its result,
 *     or {@code !} and the exception it throws;</li>
 *     <li>inside a call, {@code maker} and the question of the table's field maker or type order, the table calls
 *     the answer makes (Java's, so logged), then {@code answer} and the answer: the vertex oracle's format.</li>
 * </ul>
 * A call Java makes while one of the core is under way (a predicate it passed, {@code onIds}) is not written, unless
 * it is inside an answer of Java's. Of the table, its changes and derivations are written, not its reads. Values,
 * results and arguments alike in the order the core gives or sees them: a label {@code symbol[:pass ids]}, a link
 * {@code from label to mediated derived}, links {@code primary:link|link}, a kind its ordinal, a list {@code [a;b]},
 * another collection {@code {a;b}} (a set Java made with {@code Set.of} or {@code toUnmodifiableSet}, whose order is
 * salted per JVM, {@code ~{a;b}} and sorted), a map {@code <k v;...>}, a state {@code S<n>}, {@code -} null and {@code \-} the
 * string "-".
 */
public final class GraphLog {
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

    /**
     * The table under the log, for white-box tests that reach past the seam into the Java core's table; what they call
     * there is not logged (the replay counts such a graph as not replayable).
     */
    public static CoreTable inner(CoreTable table) {
        return table instanceof Table t ? t.inner : table;
    }

    /** {@code core}, logged when GRAPHLOG is set. */
    static LinkCore around(LinkCore core) {
        return DIR == null ? core : new Core(core);
    }

    private final int id = GRAPHS.incrementAndGet();
    private final Writer out = WRITER.get();
    // the calls under way: 'C' the core's (a graph call), 'T' the table's, 'J' an answer of Java's
    private final ArrayDeque<Character> frames = new ArrayDeque<>();
    private final Map<CoreGraph.State, Integer> states = new IdentityHashMap<>();

    private GraphLog() {
    }

    // ---- the core: its tables and graphs, logged from the graph's creation on

    private record Core(LinkCore inner) implements LinkCore {
        @Override
        public String name() {
            return inner.name() + "+graphlog";
        }

        @Override
        public boolean isJava() {
            return inner.isJava();
        }

        @Override
        public CoreTable newTable() {
            return new Table(inner.newTable());
        }

        @Override
        public CoreGraph newGraph(CoreTable table, boolean objectGraphLinks, boolean nullTerminal,
                                  boolean altSourcesOff) {
            if (!(table instanceof Table t)) {
                throw new IllegalArgumentException("GRAPHLOG logs a graph on its own table, not on "
                                                   + table.getClass().getName());
            }
            GraphLog log = new GraphLog();
            // the table's switches as the core reports them, not the gates read a second time (they changed defaults)
            log.line("create", objectGraphLinks, nullTerminal, altSourcesOff, t.inner.switches(),
                    esc(t.inner.methodName()), IncrementalFixpointEngine.workCeiling(),
                    IdGraph.DEGRADE_ON_ALT_SOURCES_FOR_TESTING, IdGraph.CONST_NO_FACES, "ordered",
                    "ownFieldFaces=" + IdSharedVariables.FIELD_FACES_FROM,
                    "outerIndexFaces=" + IdSharedVariables.OUTER_INDEX_FACES);
            if (t.typeOrder != null) {
                IntBinaryOperator order = t.typeOrder;
                t.inner.setTypeOrder((a, b) -> log.answer("typeOrder", a, b, () -> order.applyAsInt(a, b)));
            }
            if (t.fieldMaker != null) t.inner.setFieldMaker(log.maker(t.fieldMaker));
            t.log = log;
            return new Graph(log, inner.newGraph(t.inner, objectGraphLinks, nullTerminal, altSourcesOff));
        }
    }

    // ---- the frames

    private boolean inside() {
        Character top = frames.peek();
        return top != null && top != 'J';
    }

    private <T> T call(String op, Supplier<T> body, Object... args) {
        return call('C', op, body, args);
    }

    private void run(String op, Runnable body, Object... args) {
        call('C', op, () -> {
            body.run();
            return null;
        }, args);
    }

    private <T> T call(char kind, String op, Supplier<T> body, Object... args) {
        boolean logged = !inside();
        if (logged) {
            Object[] parts = new Object[args.length + 1];
            parts[0] = op;
            for (int i = 0; i < args.length; i++) parts[i + 1] = value(args[i]);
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
        if (logged) line("=", value(result));
        return result;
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

    private CoreTable.FieldMaker maker(CoreTable.FieldMaker m) {
        return new CoreTable.FieldMaker() {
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

            @Override
            public String describe(int field, int type) {
                return m.describe(field, type);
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

    /** A label as EngineLog writes it: its symbol, then ':' and its pass's method ids when it has a pass. */
    static String label(LinkNature l) {
        int[] ids = ((LinkNatureImpl) l).passIds();
        if (ids.length == 0) return l.toString();
        return l + ":" + Arrays.stream(ids).mapToObj(Integer::toString).collect(Collectors.joining(","));
    }

    private String value(Object o) {
        return value(o, s -> "S" + states.computeIfAbsent(s, _ -> states.size()));
    }

    // a value as a line holds it, in the order the core gives or sees it; also what LINKCORE=check compares
    static String value(Object o, Function<CoreGraph.State, String> state) {
        return switch (o) {
            case null -> "-";
            case String s -> esc(s);
            case LinkNature l -> label(l);
            case CoreTable.Kind k -> String.valueOf(k.ordinal());
            case IdLink l -> l.from() + " " + label(l.linkNature()) + " " + l.to() + " "
                             + (l.mediated() ? 1 : 0) + " " + (l.derived() ? 1 : 0);
            case IdLinks ls -> ls.primary() + ":" + ls.links().stream().map(l -> value(l, state))
                    .collect(Collectors.joining("|"));
            case IdVirtualModificationIdenticals.Group g -> label(g.linkNature()) + " " + value(g.members(), state);
            case IdAssembly.Assembled a -> value(a.links(), state) + " " + value(a.followed(), state) + " "
                                           + a.afterExpansion();
            case CoreGraph.State s -> state.apply(s);
            case int[] a -> Arrays.stream(a).mapToObj(Integer::toString).collect(Collectors.joining(","));
            case Map.Entry<?, ?> e -> value(e.getKey(), state) + " " + value(e.getValue(), state);
            case Map<?, ?> m -> collection(m.entrySet(), "<", ">", state);
            case Collection<?> c when c instanceof SequencedCollection<?> -> collection(c, "[", "]", state);
            // Set.of, toUnmodifiableSet: their order is salted per JVM, Java's own runs differ; sorted, as no one's
            case Collection<?> c when c.getClass().getName().startsWith("java.util.ImmutableCollections$Set") ->
                    c.stream().map(e -> value(e, state)).sorted().collect(Collectors.joining(";", "~{", "}"));
            case Collection<?> c -> collection(c, "{", "}", state);
            default -> o.toString();
        };
    }

    private static String collection(Collection<?> c, String open, String close,
                                     Function<CoreGraph.State, String> state) {
        return c.stream().map(e -> value(e, state)).collect(Collectors.joining(";", open, close));
    }

    private static <K, V> List<Map.Entry<K, V>> entries(Iterable<Map.Entry<K, V>> it) {
        List<Map.Entry<K, V>> list = new ArrayList<>();
        for (Map.Entry<K, V> e : it) list.add(Map.entry(e.getKey(), e.getValue()));
        return list;
    }

    // ---- the table: before its graph exists nothing is logged (the method's name, the type order and the field
    // maker are set then); after, its changes and derivations are, its reads are not

    private static final class Table implements CoreTable {
        private final CoreTable inner;
        private GraphLog log;
        private IntBinaryOperator typeOrder;
        private FieldMaker fieldMaker;

        Table(CoreTable inner) {
            this.inner = inner;
        }

        private <T> T c(String op, Supplier<T> body, Object... args) {
            return log == null ? body.get() : log.call('T', op, body, args);
        }

        private void r(String op, Runnable body, Object... args) {
            if (log == null) body.run();
            else log.call('T', op, () -> {
                body.run();
                return null;
            }, args);
        }

        @Override
        public void setMethodName(String methodName) {
            r("setMethodName", () -> inner.setMethodName(methodName), methodName);
        }

        @Override
        public String methodName() {
            return inner.methodName();
        }

        @Override
        public String switches() {
            return inner.switches();
        }

        @Override
        public void setFieldMaker(FieldMaker fieldMaker) {
            this.fieldMaker = fieldMaker;
            inner.setFieldMaker(log == null || fieldMaker == null ? fieldMaker : log.maker(fieldMaker));
        }

        @Override
        public void setTypeOrder(IntBinaryOperator typeOrder) {
            this.typeOrder = typeOrder;
            GraphLog l = log;
            inner.setTypeOrder(l == null || typeOrder == null ? typeOrder
                    : (a, b) -> l.answer("typeOrder", a, b, () -> typeOrder.applyAsInt(a, b)));
        }

        @Override
        public int typeInfo(String fqn) {
            return c("typeInfo", () -> inner.typeInfo(fqn), fqn, fqn);
        }

        @Override
        public int typeInfo(String key, String fqn) {
            return c("typeInfo", () -> inner.typeInfo(key, fqn), key, fqn);
        }

        @Override
        public int addType(int typeInfo, int owner, int arrays, int flags, int[] parameterInfos) {
            return c("addType", () -> inner.addType(typeInfo, owner, arrays, flags, parameterInfos), typeInfo, owner,
                    arrays, flags, parameterInfos);
        }

        @Override
        public void retype(int v, int type, int flagBits) {
            r("retype", () -> inner.retype(v, type, flagBits), v, type, flagBits);
        }

        @Override
        public void rescopeType(int v, int scopeTypeOfReference) {
            r("rescopeType", () -> inner.rescopeType(v, scopeTypeOfReference), v, scopeTypeOfReference);
        }

        @Override
        public int flagsOfDerivedType(int type) {
            return inner.flagsOfDerivedType(type);
        }

        @Override
        public String typeName(int t) {
            return inner.typeName(t);
        }

        @Override
        public void setAtomicBooleanType(int type) {
            r("setAtomicBooleanType", () -> inner.setAtomicBooleanType(type), type);
        }

        @Override
        public void setContainerFields(int typeInfo, List<Integer> fields) {
            r("setContainerFields", () -> inner.setContainerFields(typeInfo, fields), typeInfo, fields);
        }

        @Override
        public void setContainerIdentity(int typeInfo, int identity) {
            r("setContainerIdentity", () -> inner.setContainerIdentity(typeInfo, identity), typeInfo, identity);
        }

        @Override
        public void setTypeContainerFields(int type, List<Integer> fields, List<Integer> fieldTypes) {
            r("setTypeContainerFields", () -> inner.setTypeContainerFields(type, fields, fieldTypes), type, fields,
                    fieldTypes);
        }

        @Override
        public int addRoot(String key, String simpleName, Kind kind, int type, int flags, int parameterIndex) {
            return c("addRoot", () -> inner.addRoot(key, simpleName, kind, type, flags, parameterIndex), key, key,
                    simpleName, kind, type, flags, parameterIndex);
        }

        @Override
        public int addRoot(String key, String name, String simpleName, Kind kind, int type, int flags,
                           int parameterIndex) {
            return c("addRoot", () -> inner.addRoot(key, name, simpleName, kind, type, flags, parameterIndex), key,
                    name, simpleName, kind, type, flags, parameterIndex);
        }

        @Override
        public int addField(String key, String fqn, String name, String variableName, int flags, int ownerTypeInfo,
                            int typeParameter, int fieldType) {
            return c("addField", () -> inner.addField(key, fqn, name, variableName, flags, ownerTypeInfo,
                    typeParameter, fieldType), key, fqn, name, variableName, flags, ownerTypeInfo, typeParameter,
                    fieldType);
        }

        @Override
        public void setFieldToken(int field, String token) {
            r("setFieldToken", () -> inner.setFieldToken(field, token), field, token);
        }

        @Override
        public int addOpaqueField(String key, String name, int field, int type, int flags) {
            return c("addOpaqueField", () -> inner.addOpaqueField(key, name, field, type, flags), key, name, field,
                    type, flags);
        }

        @Override
        public int addOpaqueElement(String key, String simpleName, int indexVertex, String indexKey,
                                    String indexSimple, Long indexConstant, int type, int flags) {
            return c("addOpaqueElement", () -> inner.addOpaqueElement(key, simpleName, indexVertex, indexKey,
                    indexSimple, indexConstant, type, flags), key, simpleName, indexVertex, indexKey, indexSimple,
                    indexConstant, type, flags);
        }

        @Override
        public void setExpressionScopedRoot(int v) {
            r("setExpressionScopedRoot", () -> inner.setExpressionScopedRoot(v), v);
        }

        @Override
        public void reachedThrough(int field, int thisVertex) {
            r("reachedThrough", () -> inner.reachedThrough(field, thisVertex), field, thisVertex);
        }

        @Override
        public boolean checksClashes() {
            return inner.checksClashes();
        }

        @Override
        public void fieldWithTwoTypes(int field) {
            inner.fieldWithTwoTypes(field);
        }

        @Override
        public int field(int scope, int field, int type, int scopeTypeOfReference) {
            return c("field", () -> inner.field(scope, field, type, scopeTypeOfReference), scope, field, type,
                    scopeTypeOfReference);
        }

        @Override
        public int element(int array, int index, int type) {
            return c("element", () -> inner.element(array, index, type), array, index, type);
        }

        @Override
        public int elementAt(int array, int index, String indexKeyPart, String indexSimplePart, Long constant,
                             int type) {
            return c("elementAt", () -> inner.elementAt(array, index, indexKeyPart, indexSimplePart, constant, type),
                    array, index, indexKeyPart, indexSimplePart, constant, type);
        }

        @Override
        public Kind kind(int v) {
            return inner.kind(v);
        }

        @Override
        public String key(int v) {
            return inner.key(v);
        }

        @Override
        public String name(int v) {
            return inner.name(v);
        }

        @Override
        public String printed(int v) {
            return inner.printed(v);
        }

        @Override
        public int parent(int v) {
            return inner.parent(v);
        }

        @Override
        public int type(int v) {
            return inner.type(v);
        }

        @Override
        public int fieldOf(int v) {
            return inner.fieldOf(v);
        }

        @Override
        public String fieldKey(int field) {
            return inner.fieldKey(field);
        }

        @Override
        public int indexVertex(int v) {
            return inner.indexVertex(v);
        }

        @Override
        public String indexKey(int v) {
            return inner.indexKey(v);
        }

        @Override
        public Long indexConstantOrNull(int v) {
            return inner.indexConstantOrNull(v);
        }

        @Override
        public int[] modificationFieldEquivalence(int from, int to) {
            return c("mfe", () -> inner.modificationFieldEquivalence(from, to), from, to);
        }
    }

    // ---- the graph: every call Java makes, but for the work and the diagnostics

    private record Graph(GraphLog log, CoreGraph inner) implements CoreGraph {

        // not logged: a replay closes its own graph
        @Override
        public void close() {
            inner.close();
        }

        @Override
        public CoreCounts counts() {
            return inner.counts();
        }

        @Override
        public List<IdLinks> computeStart(String statementIndex, Map<Integer, IdLinks> newLinks, Set<Integer> toRemove, Set<Integer> computed) {
            return log.call("computeStart", () -> inner.computeStart(statementIndex, newLinks, toRemove, computed), statementIndex, newLinks, toRemove, computed);
        }

        @Override
        public void indexAssigned(Set<Integer> variables, String statementIndex) {
            log.run("indexAssigned", () -> inner.indexAssigned(variables, statementIndex), variables, statementIndex);
        }

        @Override
        public void computeFinish(String statementIndex, List<IdLinks> statementLinksPerRecipient, Set<Integer> modifiedInThisEvaluation) {
            log.run("computeFinish", () -> inner.computeFinish(statementIndex, statementLinksPerRecipient, modifiedInThisEvaluation), statementIndex, statementLinksPerRecipient, modifiedInThisEvaluation);
        }

        @Override
        public void addBeforeBlock(String statementIndex, IdLinks links) {
            log.run("addBeforeBlock", () -> inner.addBeforeBlock(statementIndex, links), statementIndex, links);
        }

        @Override
        public void carryReturn(IdLinks linksBeforeThisStatement) {
            log.run("carryReturn", () -> inner.carryReturn(linksBeforeThisStatement), linksBeforeThisStatement);
        }

        @Override
        public void clear(int variable, String statementIndex) {
            log.run("clear", () -> inner.clear(variable, statementIndex), variable, statementIndex);
        }

        @Override
        public void recompute(Set<Integer> affected, String statementIndex, List<LinkNature> removable) {
            log.run("recompute", () -> inner.recompute(affected, statementIndex, removable), affected, statementIndex, removable);
        }

        @Override
        public void refreshImplicit() {
            log.run("refreshImplicit", () -> inner.refreshImplicit());
        }

        @Override
        public int markGroupMirrors(Collection<Integer> primaries) {
            return log.call("markGroupMirrors", () -> inner.markGroupMirrors(primaries), primaries);
        }

        @Override
        public void markMirrors(int primary) {
            log.run("markMirrors", () -> inner.markMirrors(primary), primary);
        }

        @Override
        public void markPatternBinding(int container, int binding) {
            log.run("markPatternBinding", () -> inner.markPatternBinding(container, binding), container, binding);
        }

        @Override
        public void markPatternBindingAlias(int original, int alias) {
            log.run("markPatternBindingAlias", () -> inner.markPatternBindingAlias(original, alias), original, alias);
        }

        @Override
        public Set<Integer> replaceReturnAffected(int from, int to, LinkNature currentLinkNature, LinkNature newLinkNature, String skipStatementIndex, int flipOwner) {
            return log.call("replaceReturnAffected", () -> inner.replaceReturnAffected(from, to, currentLinkNature, newLinkNature, skipStatementIndex, flipOwner), from, to, currentLinkNature, newLinkNature, skipStatementIndex, flipOwner);
        }

        @Override
        public Set<Integer> drainDirtyVariables() {
            return log.call("drainDirtyVariables", () -> inner.drainDirtyVariables());
        }

        @Override
        public void drainRaw() {
            log.run("drainRaw", () -> inner.drainRaw());
        }

        @Override
        public State snapshot() {
            return log.call("snapshot", () -> inner.snapshot());
        }

        @Override
        public State detach() {
            return log.call("detach", () -> inner.detach());
        }

        @Override
        public State copyState(State state) {
            return log.call("copyState", () -> inner.copyState(state), state);
        }

        @Override
        public void restore(State state) {
            log.run("restore", () -> inner.restore(state), state);
        }

        @Override
        public void join(List<State> alternatives, String statementIndex) {
            log.run("join", () -> inner.join(alternatives, statementIndex), alternatives, statementIndex);
        }

        @Override
        public void enterAlternatives() {
            log.run("enterAlternatives", () -> inner.enterAlternatives());
        }

        @Override
        public void leaveAlternatives() {
            log.run("leaveAlternatives", () -> inner.leaveAlternatives());
        }

        @Override
        public int alternativesMarked() {
            return log.call("alternativesMarked", () -> inner.alternativesMarked());
        }

        @Override
        public void liftElementsLeavingScope(Set<Integer> toRemove, String statementIndex) {
            log.run("liftElementsLeavingScope", () -> inner.liftElementsLeavingScope(toRemove, statementIndex), toRemove, statementIndex);
        }

        @Override
        public void leaveScope(Set<Integer> toRemoveIn, String statementIndex) {
            log.run("leaveScope", () -> inner.leaveScope(toRemoveIn, statementIndex), toRemoveIn, statementIndex);
        }

        @Override
        public Set<Integer> temporaries() {
            return log.call("temporaries", () -> inner.temporaries());
        }

        @Override
        public void dropTemporaries(Set<Integer> before) {
            log.run("dropTemporaries", () -> inner.dropTemporaries(before), before);
        }

        @Override
        public List<String> leftoversOf(int root) {
            return log.call("leftoversOf", () -> inner.leftoversOf(root), root);
        }

        @Override
        public int rehome(int variable, int from, int to) {
            return log.call("graphRehome", () -> inner.rehome(variable, from, to), variable, from, to);
        }

        @Override
        public Set<Integer> variables() {
            return log.call("variables", () -> inner.variables());
        }

        @Override
        public boolean containsVariable(int primary) {
            return log.call("containsVariable", () -> inner.containsVariable(primary), primary);
        }

        @Override
        public Iterable<Map.Entry<Integer, LinkNature>> closure(int variable) {
            return log.inside() ? inner.closure(variable) : log.call("closure", () -> entries(inner.closure(variable)), variable);
        }

        @Override
        public Stream<Map.Entry<Integer, LinkNature>> closureStream(int variable) {
            return log.inside() ? inner.closureStream(variable)
                    : log.call("closureStream", () -> inner.closureStream(variable).map(e -> Map.entry(e.getKey(), e.getValue())).toList(), variable).stream();
        }

        @Override
        public Iterable<Map.Entry<Integer, Map<Integer, LinkNature>>> edges() {
            return log.inside() ? inner.edges() : log.call("edges", () -> entries(inner.edges()));
        }

        @Override
        public Iterable<Map.Entry<Integer, Map<Integer, LinkNature>>> edgesWithEquivalence() {
            return log.inside() ? inner.edgesWithEquivalence() : log.call("edgesWithEquivalence", () -> entries(inner.edgesWithEquivalence()));
        }

        @Override
        public boolean isDirect(int from, LinkNature linkNature, int to) {
            return log.call("isDirect", () -> inner.isDirect(from, linkNature, to), from, linkNature, to);
        }

        @Override
        public boolean isMediatedPair(int a, int b) {
            return log.call("isMediatedPair", () -> inner.isMediatedPair(a, b), a, b);
        }

        @Override
        public boolean isFreshObjectReturn(int returnVariable) {
            return log.call("isFreshObjectReturn", () -> inner.isFreshObjectReturn(returnVariable), returnVariable);
        }

        @Override
        public boolean isPatternBindingOrAlias(int container, int part) {
            return log.call("isPatternBindingOrAlias", () -> inner.isPatternBindingOrAlias(container, part), container, part);
        }

        @Override
        public boolean isPureAssignmentSource(int variable) {
            return log.call("isPureAssignmentSource", () -> inner.isPureAssignmentSource(variable), variable);
        }

        @Override
        public Collection<Integer> allShared(int variable) {
            return log.call("allShared", () -> inner.allShared(variable), variable);
        }

        @Override
        public Set<Integer> derivedShared(int variable) {
            return log.call("derivedShared", () -> inner.derivedShared(variable), variable);
        }

        @Override
        public Set<Integer> assignmentSources(int variable) {
            return log.call("assignmentSources", () -> inner.assignmentSources(variable), variable);
        }

        @Override
        public Set<Integer> groupVariables(int rep) {
            return log.call("groupVariables", () -> inner.groupVariables(rep), rep);
        }

        @Override
        public Map<String, Integer> groupsByName() {
            return inner.groupsByName();
        }

        @Override
        public Set<Integer> detachedReps(int variable) {
            return log.call("detachedReps", () -> inner.detachedReps(variable), variable);
        }

        @Override
        public Set<Integer> detachedAliases(int variable) {
            return log.call("detachedAliases", () -> inner.detachedAliases(variable), variable);
        }

        @Override
        public Stream<Integer> expandRepToMembers(int variable) {
            return log.inside() ? inner.expandRepToMembers(variable) : log.call("expandRepToMembers", () -> inner.expandRepToMembers(variable).toList(), variable).stream();
        }

        @Override
        public int translateForward(int variable) {
            return log.call("translateForward", () -> inner.translateForward(variable), variable);
        }

        @Override
        public Set<Integer> verticesPartOf(int base) {
            return log.call("verticesPartOf", () -> inner.verticesPartOf(base), base);
        }

        @Override
        public Set<Integer> verticesWithRepInScope() {
            return log.call("verticesWithRepInScope", () -> inner.verticesWithRepInScope());
        }

        @Override
        public Set<Integer> verticesWithReturnPrimary() {
            return log.call("verticesWithReturnPrimary", () -> inner.verticesWithReturnPrimary());
        }

        @Override
        public Stream<IdLink> sharedAssignmentEdgeStream(int primary) {
            return log.inside() ? inner.sharedAssignmentEdgeStream(primary) : log.call("sharedAssignmentEdgeStream", () -> inner.sharedAssignmentEdgeStream(primary).toList(), primary).stream();
        }

        @Override
        public Stream<IdLink> virtualModificationEdgeStream(int primary) {
            return log.inside() ? inner.virtualModificationEdgeStream(primary) : log.call("virtualModificationEdgeStream", () -> inner.virtualModificationEdgeStream(primary).toList(), primary).stream();
        }

        @Override
        public List<IdLink> vmiDirectionalFacts(int owner) {
            return log.call("vmiDirectionalFacts", () -> inner.vmiDirectionalFacts(owner), owner);
        }

        @Override
        public Stream<IdVirtualModificationIdenticals.Group> eqGroups(int variable) {
            return log.inside() ? inner.eqGroups(variable) : log.call("eqGroups", () -> inner.eqGroups(variable).toList(), variable).stream();
        }

        @Override
        public Stream<Integer> eqVariables() {
            return log.inside() ? inner.eqVariables() : log.call("eqVariables", () -> inner.eqVariables().toList()).stream();
        }

        @Override
        public Stream<Integer> eqVariables(int variable) {
            return log.inside() ? inner.eqVariables(variable) : log.call("eqVariablesOf", () -> inner.eqVariables(variable).toList(), variable).stream();
        }

        @Override
        public IdLinks followGraph(int primary, IntPredicate overlapWanted, boolean mEquivalence) {
            return log.call("followGraph", () -> inner.followGraph(primary, overlapWanted, mEquivalence), primary, overlapWanted, mEquivalence);
        }

        @Override
        public IdAssembly.Assembled assemble(int variable, IntPredicate overlapWanted, boolean mEquivalence, int volumeCeiling) {
            return log.call("assemble", () -> inner.assemble(variable, overlapWanted, mEquivalence, volumeCeiling), variable, overlapWanted, mEquivalence, volumeCeiling);
        }

        @Override
        public long work() {
            return inner.work();
        }

        @Override
        public void chargeExtraction(int links) {
            log.run("chargeExtraction", () -> inner.chargeExtraction(links), links);
        }

        @Override
        public long extractionWork() {
            return inner.extractionWork();
        }

        @Override
        public void countExtracted(String key) {
            inner.countExtracted(key);
        }

        @Override
        public int size() {
            return log.call("size", () -> inner.size());
        }

        @Override
        public int sizeOfClosure() {
            return log.call("sizeOfClosure", () -> inner.sizeOfClosure());
        }

        @Override
        public int sizeOfWitnesses() {
            return log.call("sizeOfWitnesses", () -> inner.sizeOfWitnesses());
        }

        @Override
        public List<String> closureLines() {
            return inner.closureLines();
        }

        @Override
        public List<String> closureLines(Function<Integer, String> vertexPrinter, UnaryOperator<String> names) {
            return inner.closureLines(vertexPrinter, names);
        }

        @Override
        public String closureDigest() {
            return inner.closureDigest();
        }

        @Override
        public String closureDigest(Function<Integer, String> vertexPrinter, UnaryOperator<String> names) {
            return inner.closureDigest(vertexPrinter, names);
        }

        @Override
        public Map<String, Long> extracted() {
            return inner.extracted();
        }

        @Override
        public Map<String, Long> workPerOp() {
            return inner.workPerOp();
        }

        @Override
        public Map<String, Long> workDetail() {
            return inner.workDetail();
        }

        @Override
        public List<String> expensiveEdges() {
            return inner.expensiveEdges();
        }

        @Override
        public Map<Integer, LinkNature> loops() {
            return inner.loops();
        }

        @Override
        public String print() {
            return inner.print();
        }

        @Override
        public String printClosure() {
            return inner.printClosure();
        }

        @Override
        public String printEdges() {
            return inner.printEdges();
        }

        @Override
        public String printEquivalence() {
            return inner.printEquivalence();
        }

        @Override
        public String printShared() {
            return inner.printShared();
        }

    }
}
