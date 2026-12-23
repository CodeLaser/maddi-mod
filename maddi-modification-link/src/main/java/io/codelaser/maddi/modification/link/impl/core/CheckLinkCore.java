package io.codelaser.maddi.modification.link.impl.core;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.IntBinaryOperator;
import java.util.function.IntPredicate;
import java.util.stream.Stream;

import io.codelaser.maddi.modification.link.impl.graph.DegradedAnalysisException;
import io.codelaser.maddi.modification.link.impl.idgraph.IdAssembly;
import io.codelaser.maddi.modification.link.impl.idgraph.IdLinkGraph;
import io.codelaser.maddi.modification.link.impl.idgraph.IdVirtualModificationIdenticals;

/**
 * {@code LINKCORE=check}, {@code LINKCORE_CHECKED=<class>}: two cores side by side. Every call Java's side makes goes to
 * the Java core, whose answer is returned, and then to the other one; the answers are compared as {@link GraphLog}
 * writes them, ids and order included. The first difference in a graph is reported (a line {@code LINKCHECK
 * difference}: the method, the call's number, the call, both answers), and the rest of that graph runs on the Java
 * core alone. A last line, {@code LINKCHECK total}, gives the graphs, the calls compared and the graphs that differ: a
 * run without it, or with 0 calls, has checked nothing.
 * <p>
 * What the cores ask Java during a call (the field maker, the type order, a predicate) Java answers once, for the Java
 * core: its side remembers what it has entered in the table, so a second answer would enter nothing. The calls an
 * answer makes are recorded and made on the other core when that asks the same question.
 * <p>
 * Not compared: the diagnostics ({@link #JAVA_ONLY}). A graph in which the other core does not serve a call
 * ({@link UnsupportedOperationException}, but not {@link DegradedAnalysisException}) is compared up to there: a line {@code LINKCHECK not served} names the call, once
 * per method of the seam, and the total counts such graphs. Going on would blame a later call for what was left out.
 */
public final class CheckLinkCore implements LinkCore {

    private static final Set<String> JAVA_ONLY = Set.of("counts", "countExtracted", "extracted", "workPerOp",
            "workDetail", "expensiveEdges", "groupsByName", "loops", "print", "printEdges", "printEquivalence", "printShared");

    private final LinkCore java;
    private final LinkCore other;
    private final Consumer<String> report;
    // several methods are computed at the same time
    private final AtomicLong graphs = new AtomicLong();
    private final AtomicLong calls = new AtomicLong();
    private final AtomicLong different = new AtomicLong();
    private final AtomicLong cutShort = new AtomicLong();
    private final Set<String> notServed = ConcurrentHashMap.newKeySet();

    CheckLinkCore(LinkCore java, LinkCore other, Consumer<String> report) {
        this.java = java;
        this.other = other;
        this.report = report;
    }

    /** The check of a run: its differences and its totals on standard output. */
    static CheckLinkCore ofRun(LinkCore java, LinkCore other) {
        CheckLinkCore check = new CheckLinkCore(java, other, System.out::println);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println(check.totals())));
        return check;
    }

    String totals() {
        return "LINKCHECK total " + other.name() + ": " + graphs.get() + " graphs, " + calls.get()
               + " calls compared, " + different.get() + " graphs different, "
               + cutShort.get() + " graphs not compared to the end" + (notServed.isEmpty() ? ""
                : ", not served: " + String.join(", ", new TreeSet<>(notServed)));
    }

    @Override
    public String name() {
        return "check(" + java.name() + "," + other.name() + ")";
    }

    @Override
    public CoreTable newTable() {
        Pair pair = new Pair(java.newTable(), other.newTable());
        return (CoreTable) proxy(CoreTable.class, pair, pair.javaTable, pair.otherTable);
    }

    @Override
    public CoreGraph newGraph(CoreTable table, boolean objectGraphLinks, boolean nullTerminal, boolean altSourcesOff) {
        if (!Proxy.isProxyClass(table.getClass()) || !(Proxy.getInvocationHandler(table) instanceof Handler handler)) {
            throw new IllegalArgumentException("LINKCORE=check: a table of another core, "
                                               + table.getClass().getName());
        }
        Pair pair = handler.pair;
        CoreGraph javaGraph = java.newGraph(pair.javaTable, objectGraphLinks, nullTerminal, altSourcesOff);
        CoreGraph otherGraph = other.newGraph(pair.otherTable, objectGraphLinks, nullTerminal, altSourcesOff);
        graphs.incrementAndGet();
        return (CoreGraph) proxy(CoreGraph.class, pair, javaGraph, otherGraph);
    }

    private static Object proxy(Class<?> type, Pair pair, Object java, Object other) {
        return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, new Handler(pair, java, other));
    }

    /** One state on both sides; {@code other} is null once the graph is no longer compared. */
    private record StatePair(CoreGraph.State java, CoreGraph.State other) implements CoreGraph.State {
    }

    private record Question(String what, int a, int b) {
    }

    /** A call that Java's answer to a question made, and its result as text. */
    private record Nested(Handler target, Method method, Object[] args, String result) {
    }

    private static final class Answer {
        private Object value;
        // made on the Java core, not yet on the other one
        private final List<Nested> pending = new ArrayList<>();
    }

    private static final class StopException extends RuntimeException {
        StopException(String message) {
            super(message, null, false, false);
        }
    }

    // ---- a table and its graph, on both sides

    private final class Pair {
        private final CoreTable javaTable;
        private final CoreTable otherTable;
        private final Map<Question, Answer> answers = new HashMap<>();
        // of the predicate of the call under way
        private final Map<Question, Answer> predicateAnswers = new HashMap<>();
        // the answers Java is giving now, innermost first
        private final Deque<Answer> answering = new ArrayDeque<>();
        // the other core's group for a group of the Java core, with its text
        private final Map<Object, Map.Entry<Object, String>> groups = new IdentityHashMap<>();
        private boolean stopped;
        private long calls;

        private Pair(CoreTable javaTable, CoreTable otherTable) {
            this.javaTable = javaTable;
            this.otherTable = otherTable;
        }

        private void counted() {
            CheckLinkCore.this.calls.incrementAndGet();
        }

        private void differ(String call, String javaAnswer, String otherAnswer) {
            stopped = true;
            different.incrementAndGet();
            report.accept("LINKCHECK difference in " + javaTable.methodName() + ", call " + calls + ": " + call
                          + "\n  java:  " + javaAnswer + "\n  other: " + otherAnswer);
        }

        private void notServed(String method, String call) {
            stopped = true;
            cutShort.incrementAndGet();
            if (CheckLinkCore.this.notServed.add(method)) {
                report.accept("LINKCHECK not served by " + other.name() + ", first in " + javaTable.methodName()
                              + ", call " + calls + ": " + call + "; such a graph is not compared from there");
            }
        }

        // Java's side answers the Java core, and what it calls meanwhile is recorded
        private Object ask(Map<Question, Answer> known, Question question, java.util.function.Supplier<Object> body) {
            Answer answer = known.computeIfAbsent(question, _ -> new Answer());
            answering.push(answer);
            try {
                answer.value = body.get();
            } finally {
                answering.pop();
            }
            return answer.value;
        }

        // the other core gets the same answer, after the calls that came with it
        private Object replay(Map<Question, Answer> known, Question question) {
            Answer answer = known.get(question);
            if (answer == null) throw new StopException("asks " + question + ", which the Java core did not");
            List<Nested> pending = List.copyOf(answer.pending);
            answer.pending.clear();
            for (Nested nested : pending) {
                String result = text(call(nested.target.other, nested.method, sideOf(nested.args, false)));
                if (!result.equals(nested.result)) {
                    throw new StopException("in the answer to " + question + ", " + describe(nested.method, nested.args)
                                            + " gives " + result + " instead of " + nested.result);
                }
            }
            return answer.value;
        }

        private CoreTable.FieldMaker maker(CoreTable.FieldMaker maker, boolean forJava) {
            return (CoreTable.FieldMaker) Proxy.newProxyInstance(CoreTable.FieldMaker.class.getClassLoader(),
                    new Class<?>[]{CoreTable.FieldMaker.class}, (proxy, method, args) -> {
                        if (method.getDeclaringClass() == Object.class) return ofObject(proxy, method, args);
                        if ("describe".equals(method.getName())) return call(maker, method, args);
                        Question question = new Question(method.getName(), (int) args[0],
                                args.length > 1 ? (int) args[1] : 0);
                        return forJava ? ask(answers, question, () -> call(maker, method, args))
                                : replay(answers, question);
                    });
        }

        private IntBinaryOperator typeOrder(IntBinaryOperator order, boolean forJava) {
            return (a, b) -> {
                Question question = new Question("typeOrder", a, b);
                return (int) (forJava ? ask(answers, question, () -> order.applyAsInt(a, b))
                        : replay(answers, question));
            };
        }

        private IntPredicate predicate(IntPredicate predicate, boolean forJava) {
            return id -> {
                Question question = new Question("predicate", id, 0);
                return (boolean) (forJava ? ask(predicateAnswers, question, () -> predicate.test(id))
                        : replay(predicateAnswers, question));
            };
        }

        private Object[] sideOf(Object[] args, boolean forJava) {
            if (args == null) return null;
            Object[] result = new Object[args.length];
            for (int i = 0; i < args.length; i++) {
                result[i] = switch (args[i]) {
                    case StatePair s -> forJava ? s.java : s.other;
                    case List<?> l when !l.isEmpty() && l.getFirst() instanceof StatePair -> l.stream()
                            .map(s -> forJava ? ((StatePair) s).java : ((StatePair) s).other).toList();
                    case CoreTable.FieldMaker m -> maker(m, forJava);
                    case IntBinaryOperator o -> typeOrder(o, forJava);
                    case IntPredicate p -> predicate(p, forJava);
                    case null, default -> args[i];
                };
            }
            return result;
        }

        // the same group is the same object on the Java side: on the other side too, as long as it reads the same
        private void checkGroups(List<?> java, List<?> other) {
            for (int i = 0; i < java.size(); i++) {
                if (!(java.get(i) instanceof IdVirtualModificationIdenticals.Group group)) return;
                String text = text(group);
                Map.Entry<Object, String> before = groups.put(group, Map.entry(other.get(i), text));
                if (before != null && before.getValue().equals(text) && before.getKey() != other.get(i)) {
                    throw new StopException("another object for the unchanged group " + text);
                }
            }
        }
    }

    // ---- one side's result, its text, and the call as a line shows it

    private static Object call(Object target, Method method, Object[] args) {
        try {
            return listed(method.invoke(target, args));
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException r) throw r;
            if (e.getCause() instanceof Error r) throw r;
            throw new IllegalStateException(e.getCause());
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    // what can be read once only, or is a view of a graph that goes on
    private static Object listed(Object result) {
        if (result instanceof Stream<?> stream) return new OnceMore(stream.toList(), true);
        if (result instanceof Iterable<?> iterable && !(result instanceof java.util.Collection<?>)) {
            List<Object> list = new ArrayList<>();
            for (Object o : iterable) {
                list.add(o instanceof Map.Entry<?, ?> e ? new java.util.AbstractMap.SimpleImmutableEntry<>(e) : o);
            }
            return new OnceMore(list, false);
        }
        return result;
    }

    private record OnceMore(List<?> list, boolean stream) {
        Object result() {
            return stream ? list.stream() : list;
        }
    }

    private static String text(Object o) {
        return GraphLog.value(o instanceof OnceMore once ? once.list : o, _ -> "state");
    }

    private static String text(Throwable t) {
        return "throws " + switch (t) {
            case DegradedAnalysisException d -> "DegradedAnalysisException " + d.reason();
            case IdLinkGraph.ExpansionRounds e -> "ExpansionRounds " + text(e.ends);
            case IdAssembly.LinkVolumeExceeded v -> "LinkVolumeExceeded " + v.size + " " + v.followed;
            default -> t.getClass().getSimpleName();
        };
    }

    private static String describe(Method method, Object[] args) {
        StringBuilder sb = new StringBuilder(method.getName()).append('(');
        for (int i = 0; args != null && i < args.length; i++) {
            if (i > 0) sb.append(", ");
            sb.append(args[i] instanceof CoreTable.FieldMaker || args[i] instanceof IntPredicate
                      || args[i] instanceof IntBinaryOperator ? "*" : text(args[i]));
        }
        return sb.append(')').toString();
    }

    private static Object ofObject(Object proxy, Method method, Object[] args) {
        return switch (method.getName()) {
            case "equals" -> proxy == args[0];
            case "hashCode" -> System.identityHashCode(proxy);
            default -> "check@" + Integer.toHexString(System.identityHashCode(proxy));
        };
    }

    // ---- a call on the table or the graph

    private static final class Handler implements java.lang.reflect.InvocationHandler {
        private final Pair pair;
        private final Object java;
        private final Object other;

        private Handler(Pair pair, Object java, Object other) {
            this.pair = pair;
            this.java = java;
            this.other = other;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            if (method.getDeclaringClass() == Object.class) return ofObject(proxy, method, args);
            // closureLines and closureDigest with Java's functions: they print Java's variables
            if (JAVA_ONLY.contains(method.getName()) || method.getName().startsWith("closure") && args != null
                                                        && args.length == 2) {
                return result(call(java, method, args));
            }
            Answer answering = pair.answering.peek();
            if (answering != null) {
                // Java's side, asked by the Java core
                Object result = call(java, method, pair.sideOf(args, true));
                answering.pending.add(new Nested(this, method, args, text(result)));
                return result(result);
            }
            boolean close = "close".equals(method.getName());
            if (close) compareClosures();
            pair.calls++;
            pair.predicateAnswers.clear();
            Object javaResult = null;
            Throwable javaThrown = null;
            // before the call: a core may change what it is given
            String call = pair.stopped ? null : describe(method, args);
            try {
                javaResult = call(java, method, pair.sideOf(args, true));
            } catch (RuntimeException | Error e) {
                javaThrown = e;
            }
            Object otherState = pair.stopped && !close ? null
                    : compare(method, args, call, javaResult, javaThrown);
            if (javaThrown instanceof RuntimeException r) throw r;
            if (javaThrown instanceof Error e) throw e;
            if (javaResult instanceof CoreGraph.State s) return new StatePair(s, (CoreGraph.State) otherState);
            return result(javaResult);
        }

        private Object compare(Method method, Object[] args, String call, Object javaResult, Throwable javaThrown) {
            boolean stopped = pair.stopped;
            String javaText = javaThrown != null ? text(javaThrown) : text(javaResult);
            Object otherResult = null;
            String otherText;
            try {
                otherResult = call(other, method, pair.sideOf(args, false));
                otherText = text(otherResult);
                if (javaText.equals(otherText) && javaResult instanceof OnceMore j
                    && otherResult instanceof OnceMore o) {
                    pair.checkGroups(j.list, o.list);
                }
            } catch (DegradedAnalysisException e) {
                // an UnsupportedOperationException too, but an answer: the work ceiling, which Java's core reaches as well
                otherText = text(e);
            } catch (UnsupportedOperationException e) {
                if (!stopped) pair.notServed(method.getName(), call);
                return null;
            } catch (StopException e) {
                otherText = e.getMessage();
            } catch (RuntimeException | Error e) {
                otherText = text(e);
                if (!otherText.equals(javaText)) otherText += ": " + e.getMessage();
            }
            if (stopped) return null; // the close of a graph that differs already
            pair.counted();
            if (!javaText.equals(otherText)) {
                pair.differ(call, javaText, otherText);
                return null;
            }
            return otherResult;
        }

        // what no call has asked for: the whole closure, at the end
        private void compareClosures() {
            if (pair.stopped) return;
            List<String> javaLines = ((CoreGraph) java).closureLines();
            List<String> otherLines;
            try {
                otherLines = ((CoreGraph) other).closureLines();
            } catch (UnsupportedOperationException e) {
                pair.notServed("closureLines", "the closure at the end");
                return;
            }
            pair.counted();
            if (javaLines.equals(otherLines)) return;
            List<String> onlyJava = new ArrayList<>(javaLines);
            onlyJava.removeAll(Set.copyOf(otherLines));
            List<String> onlyOther = new ArrayList<>(otherLines);
            onlyOther.removeAll(Set.copyOf(javaLines));
            pair.differ("the closure at the end", javaLines.size() + " lines, only here " + onlyJava.stream().limit(5)
                    .toList(), otherLines.size() + " lines, only here " + onlyOther.stream().limit(5).toList());
        }

        private static Object result(Object result) {
            return result instanceof OnceMore once ? once.result() : result;
        }
    }
}
