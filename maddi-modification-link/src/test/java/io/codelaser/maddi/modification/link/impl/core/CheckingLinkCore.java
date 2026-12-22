package io.codelaser.maddi.modification.link.impl.core;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicLong;

import io.codelaser.maddi.modification.link.impl.idgraph.JavaLinkCore;

/**
 * The Java core, with a check on how long and by whom a graph is used, which a core with memory of its own relies on:
 * a call after {@link CoreGraph#close}, a second close, or a call from another thread than the one that made the graph
 * is an error. {@code LINKCORE=io.codelaser.maddi.modification.link.impl.core.CheckingLinkCore} runs a suite with it.
 */
public class CheckingLinkCore implements LinkCore {
    public static final AtomicLong MADE = new AtomicLong();
    public static final AtomicLong CLOSED = new AtomicLong();

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println(
                "CHECKINGCORE graphs made " + MADE.get() + ", closed " + CLOSED.get())));
    }

    private final LinkCore java = new JavaLinkCore();

    @Override
    public String name() {
        return "checking";
    }

    @Override
    public boolean isJava() {
        return true;
    }

    @Override
    public CoreTable newTable() {
        return java.newTable();
    }

    @Override
    public CoreGraph newGraph(CoreTable table, boolean objectGraphLinks, boolean nullTerminal, boolean altSourcesOff) {
        CoreGraph graph = java.newGraph(table, objectGraphLinks, nullTerminal, altSourcesOff);
        Thread owner = Thread.currentThread();
        boolean[] closed = new boolean[1];
        MADE.incrementAndGet();
        return (CoreGraph) Proxy.newProxyInstance(CoreGraph.class.getClassLoader(), new Class<?>[]{CoreGraph.class},
                (_, method, args) -> {
                    if (Thread.currentThread() != owner) {
                        throw new AssertionError("CoreGraph." + method.getName() + " from another thread");
                    }
                    if (closed[0]) throw new AssertionError("CoreGraph." + method.getName() + " after close");
                    if ("close".equals(method.getName())) {
                        closed[0] = true;
                        CLOSED.incrementAndGet();
                    }
                    try {
                        return method.invoke(graph, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }
}
