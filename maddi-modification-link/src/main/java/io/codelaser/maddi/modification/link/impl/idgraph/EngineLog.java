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

import io.codelaser.maddi.modification.prepwork.variable.LinkNature;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.LinkNatureImpl;
import io.codelaser.maddi.modification.link.impl.graph.EngineTap;
import io.codelaser.maddi.modification.link.impl.graph.Fact;
import io.codelaser.maddi.modification.link.impl.graph.IncrementalFixpointEngine;
import io.codelaser.maddi.modification.link.impl.graph.Witness;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTable;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Diagnostic ENGINELOG=&lt;directory&gt;: every link engine's mutations, written so that another implementation of the
 * engine can replay them and be compared, operation by operation. Off by default; with it the analysis is
 * unchanged, only slower.
 *
 * <p>One file per thread ({@code engine-<pid>-<thread>.log}), lines tab-separated and prefixed by the method's
 * engine family ({@code root}, one per {@link IdLinkGraph#create}) and the engine within it (0 for the first, a
 * new number per copy):
 * <ul>
 *     <li>{@code create objectGraphLinks nullTerminal method}, {@code copy <from>};</li>
 *     <li>{@code v id printed name kind flags arrays virtual parent firstRealVariable} for every vertex of the
 *     table before an operation that comes after it entered, {@code vt id arrays flags} when its type or flags
 *     changed (a retype); the engine's filters ({@link IdComposite}) read only these;</li>
 *     <li>an operation with its arguments, then {@code = result work digest}: the result, the work count and a
 *     digest of the raw edges, the closure and the implicit facts, each in the engine's own order. An operation
 *     without its end threw (the work ceiling). Operations an operation makes itself are not written;</li>
 *     <li>the predicates of {@code recompute} and {@code replaceReturnAffected} as the answers they give on the
 *     closure at the time, and for {@code replaceReturnAffected} each answer its walk got ({@code rawAnswer});</li>
 *     <li>{@code drained} with the vertices, then the full state ({@code s}, {@code c}, {@code i} lines).</li>
 * </ul>
 * A label is its symbol, an identity with a pass set {@code ☷:id,id}. The digest is FNV-1a (64 bits) over the
 * UTF-8 of the state lines.
 */
public final class EngineLog implements EngineTap<Integer, LinkNature> {
    public static final String DIR = Gate.get("ENGINELOG");

    private static final AtomicInteger ROOTS = new AtomicInteger();
    private static final List<Writer> WRITERS = new CopyOnWriteArrayList<>();
    private static final ThreadLocal<Writer> WRITER = ThreadLocal.withInitial(EngineLog::open);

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
            Path file = dir.resolve("engine-" + ProcessHandle.current().pid() + "-" + Thread.currentThread().threadId()
                                    + ".log");
            Writer w = new BufferedWriter(Files.newBufferedWriter(file, StandardCharsets.UTF_8), 1 << 16);
            WRITERS.add(w);
            return w;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // what the engines of one method share
    private static final class Root {
        final int id = ROOTS.incrementAndGet();
        final VertexTable t;
        final Writer out = WRITER.get();
        final Map<IncrementalFixpointEngine<Integer, LinkNature>, Integer> ids = new IdentityHashMap<>();
        int engines;
        int vertices;
        int[] arrays = new int[64];
        int[] flags = new int[64];
        // the operations open, the outer one and those it makes itself (removeSymmetricEdge recomputes); only the
        // outer one is written
        int depth;

        Root(VertexTable t) {
            this.t = t;
        }

        void write(String line) {
            synchronized (out) {
                try {
                    out.write(String.valueOf(id));
                    out.write('\t');
                    out.write(line);
                    out.write('\n');
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        }
    }

    private final Root root;
    private final IncrementalFixpointEngine<Integer, LinkNature> engine;
    private final int id;

    private EngineLog(Root root, IncrementalFixpointEngine<Integer, LinkNature> engine) {
        this.root = root;
        this.engine = engine;
        this.id = root.engines++;
        root.ids.put(engine, id);
    }

    /** Attaches a log to a method's new engine (from {@link IdLinkGraph#create}). */
    static void attach(IncrementalFixpointEngine<Integer, LinkNature> engine, VertexTable t, boolean objectGraphLinks,
                       boolean nullTerminal) {
        EngineLog log = new EngineLog(new Root(t), engine);
        log.line("create", objectGraphLinks, nullTerminal, esc(t.methodName()));
        engine.setTap(log);
    }

    private void line(Object... parts) {
        StringBuilder sb = new StringBuilder().append(id);
        for (Object p : parts) sb.append('\t').append(p);
        root.write(sb.toString());
    }

    private static String esc(String s) {
        return s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n");
    }

    static String label(LinkNature l) {
        int[] ids = ((LinkNatureImpl) l).passIds();
        if (ids.length == 0) return l.toString();
        return l + ":" + Arrays.stream(ids).mapToObj(Integer::toString).collect(Collectors.joining(","));
    }

    private static String ids(Set<Integer> set) {
        return set.stream().sorted().map(String::valueOf).collect(Collectors.joining(","));
    }

    // ---- the vertices, before every operation

    private int arraysOf(int v) {
        int type = root.t.type(v);
        return type < 0 ? -1 : root.t.arrays(type);
    }

    private int flagsOf(int v) {
        int f = 0;
        for (int b = 1; b <= 64; b <<= 1) if (root.t.flag(v, b)) f |= b;
        return f;
    }

    private void vertices() {
        VertexTable t = root.t;
        int n = t.size();
        if (n > root.arrays.length) {
            root.arrays = Arrays.copyOf(root.arrays, Math.max(n, 2 * root.arrays.length));
            root.flags = Arrays.copyOf(root.flags, root.arrays.length);
        }
        for (int v = 0; v < root.vertices; v++) {
            int a = arraysOf(v), f = flagsOf(v);
            if (a != root.arrays[v] || f != root.flags[v]) {
                root.arrays[v] = a;
                root.flags[v] = f;
                line("vt", v, a, f);
            }
        }
        for (int v = root.vertices; v < n; v++) {
            int a = arraysOf(v), f = flagsOf(v);
            root.arrays[v] = a;
            root.flags[v] = f;
            line("v", v, esc(t.printed(v)), esc(t.name(v)), t.kind(v).ordinal(), f, a, t.virtual(v), t.parent(v),
                    t.firstRealVariable(v));
        }
        root.vertices = n;
    }

    // false: an operation is open, this one is part of it
    private boolean start(Object... parts) {
        if (root.depth++ > 0) return false;
        vertices();
        line(parts);
        return true;
    }

    @Override
    public void done(Object result) {
        if (--root.depth > 0) return;
        String r;
        if (result == null) r = "-";
        else if (result instanceof Set<?> set) {
            @SuppressWarnings("unchecked") Set<Integer> s = (Set<Integer>) set;
            r = "{" + ids(s) + "}";
        } else r = result.toString();
        line("=", r, engine.work(), Long.toHexString(digest(state())));
    }

    // ---- the state: raw edges, closure, implicit facts, each in the engine's order

    private List<String> state() {
        List<String> lines = new ArrayList<>();
        for (Integer v : engine.vertices()) {
            StringBuilder sb = new StringBuilder("s\t").append(v);
            for (Map.Entry<Integer, LinkNature> e : engine.edges(v)) sb.append('\t').append(e.getKey()).append(' ').append(label(e.getValue()));
            lines.add(sb.toString());
        }
        for (Integer v : engine.vertices()) {
            StringBuilder sb = new StringBuilder("c\t").append(v);
            for (Map.Entry<Integer, LinkNature> e : engine.successors(v)) sb.append('\t').append(e.getKey()).append(' ').append(label(e.getValue()));
            sb.append("\ti");
            for (Map.Entry<Integer, LinkNature> e : engine.implicitSuccessors(v).entrySet()) sb.append('\t').append(e.getKey()).append(' ').append(label(e.getValue()));
            lines.add(sb.toString());
        }
        return lines;
    }

    // the witness index after a drain, by key: 'w', the key's pair (its label is not read), then D and the direct witness's fact
    // and statement, or C, the composite's left and right facts and whether it was inferred
    private List<String> witnesses() {
        Map<Long, String> lines = new java.util.TreeMap<>();
        engine.forEachWitness((f, w) -> {
            String body = switch (w) {
                case Witness.DirectWitness<Integer, LinkNature> dw -> "D\t" + fact(dw.fact()) + "\t" + esc(dw.statementIndex());
                case Witness.CompositeWitness<Integer, LinkNature> cw -> "C\t" + fact(cw.left()) + "\t" + fact(cw.right())
                                                                         + "\t" + (cw.inferred() ? 1 : 0);
            };
            lines.put((long) f.source() << 32 | f.target() & 0xffffffffL, "w\t" + f.source() + " " + f.target() + "\t" + body);
        });
        return new ArrayList<>(lines.values());
    }

    private static String fact(Fact<Integer, LinkNature> f) {
        return f.source() + " " + f.target() + " " + label(f.label());
    }

    static long digest(List<String> lines) {
        long h = 0xcbf29ce484222325L;
        for (String line : lines) {
            for (byte b : (line + "\n").getBytes(StandardCharsets.UTF_8)) {
                h ^= b & 0xff;
                h *= 0x100000001b3L;
            }
        }
        return h;
    }

    // ---- the operations

    @Override
    public void setImplicitLabel(LinkNature label, Predicate<Integer> middleOk, BiPredicate<Integer, Integer> pairOk) {
        start("setImplicitLabel", label(label));
    }

    @Override
    public void addVertex(Integer v) {
        start("addVertex", v);
    }

    @Override
    public void addSymmetricEdge(Integer from, Integer to, LinkNature label, String statementIndex) {
        start("addSymmetricEdge", from, to, label(label), esc(statementIndex));
    }

    @Override
    public void removeVertices(Set<Integer> vertices) {
        start("removeVertices", ids(vertices));
    }

    @Override
    public void removeSymmetricEdge(Integer from, Integer to, String statementIndex) {
        start("removeSymmetricEdge", from, to, esc(statementIndex));
    }

    @Override
    public void recompute(Set<Integer> affected, String statementIndex, Predicate<Fact<Integer, LinkNature>> acceptRemoval) {
        if (!start("recompute", ids(affected), esc(statementIndex))) return;
        // the answers on the closure as it is: by label when the label decides, else per pair
        Map<String, Boolean> byLabel = new HashMap<>();
        boolean mixed = false;
        List<String> pairs = new ArrayList<>();
        for (Integer v : engine.vertices()) {
            for (Map.Entry<Integer, LinkNature> e : engine.successors(v)) {
                boolean ok = acceptRemoval.test(new Fact<>(v, e.getKey(), e.getValue()));
                Boolean before = byLabel.put(label(e.getValue()), ok);
                if (before != null && before != ok) mixed = true;
                if (ok) pairs.add(v + " " + e.getKey());
            }
        }
        if (mixed) line("removable", "pairs", String.join(",", pairs));
        else {
            line("removable", "labels", byLabel.entrySet().stream().filter(Map.Entry::getValue).map(Map.Entry::getKey)
                    .sorted().collect(Collectors.joining(",")),
                    byLabel.entrySet().stream().filter(e -> !e.getValue()).map(Map.Entry::getKey).sorted()
                            .collect(Collectors.joining(",")));
        }
    }

    @Override
    public void replaceReturnAffected(Integer from, Integer to, LinkNature currentLabel, LinkNature newLabel,
                                      String skipStatementIndex, Predicate<Fact<Integer, LinkNature>> acceptRaw) {
        if (!start("replaceReturnAffected", from, to, label(currentLabel), label(newLabel),
                skipStatementIndex == null ? "\\N" : esc(skipStatementIndex))) return;
        // the answers on every pair of the closure and of the raw edges; the pairs it refuses
        List<String> refused = new ArrayList<>();
        Set<List<Integer>> seen = new java.util.HashSet<>();
        for (Integer v : engine.vertices()) {
            for (var row : List.of(engine.successors(v), engine.edges(v))) {
                for (Map.Entry<Integer, LinkNature> e : row) {
                    if (v.equals(e.getKey()) || !seen.add(List.of(v, e.getKey()))) continue;
                    if (!acceptRaw.test(new Fact<>(v, e.getKey(), e.getValue()))) refused.add(v + " " + e.getKey());
                }
            }
        }
        line("rawRefused", String.join(",", refused));
    }

    @Override
    public void rawAnswer(Integer source, Integer target, boolean accepted) {
        if (root.depth == 1) line("rawAnswer", source, target, accepted ? 1 : 0);
    }

    @Override
    public void chargeExtraction(int links) {
        start("chargeExtraction", links);
    }

    @Override
    public void refreshImplicit() {
        start("refreshImplicit");
    }

    @Override
    public void unionWith(IncrementalFixpointEngine<Integer, LinkNature> other) {
        Integer o = root.ids.get(other);
        start("unionWith", o == null ? "?" : o);
    }

    @Override
    public EngineTap<Integer, LinkNature> copied(IncrementalFixpointEngine<Integer, LinkNature> copy) {
        EngineLog log = new EngineLog(root, copy);
        if (root.depth == 0) {
            vertices();
            log.line("copy", id);
        } else {
            log.line("copy", id, "inside");
        }
        return log;
    }

    @Override
    public void drained(Set<Integer> touched) {
        if (root.depth != 0) return;
        line("drained", ids(touched));
        for (String s : state()) line(s);
        for (String s : witnesses()) line(s);
    }
}
