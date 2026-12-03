package io.codelaser.maddi.modification.analyzer.nullability;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.expression.MethodCall;

/**
 * CodeLaser/maddi-mod#48 B7: {@code ref.get() == null ? next() : ref.get()} repeats a pure call (gap 8), but on a
 * {@code java.util.concurrent.atomic} holder another thread may {@code set(null)} between the two reads. The repeated
 * read is a fact only on a holder no other thread can reach: a local initialised with a creation, used as the receiver
 * of its own calls, and handed only by borrows that end with the call. nacos RpcClient.reconnect keeps such a local
 * to reassign it from a loop.
 */
public class TestThreadConfinedHolder extends NullabilityFixtures {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.List;
            import java.util.concurrent.Executor;
            import java.util.concurrent.atomic.AtomicReference;
            final class H {
                interface Server { String address(); }
                private final AtomicReference<Server> shared = new AtomicReference<>();
                private AtomicReference<Server> kept;
                Server next() { return () -> "x"; }
                boolean ok() { return false; }
                void later(Runnable r) { Thread t = new Thread(r); t.start(); }
                void now(Runnable r) { r.run(); }
                void keep(AtomicReference<Server> r) { kept = r; }
                // nacos' shape: owned by the method, reassigned in a loop
                void reconnect(Server recommended) {
                    AtomicReference<Server> rec = new AtomicReference<>(recommended);
                    boolean done = false;
                    while (!done) {
                        try {
                            Server s1 = rec.get() == null ? next() : rec.get();
                            done = ok();
                        } finally {
                            rec.set(null);
                        }
                    }
                }
                void field() {
                    Server s2 = shared.get() == null ? next() : shared.get();
                }
                void submitted(Executor executor, Server s) {
                    AtomicReference<Server> rec = new AtomicReference<>(s);
                    executor.execute(() -> rec.set(null));
                    Server s3 = rec.get() == null ? next() : rec.get();
                }
                void forEach(List<String> list, Server s) {
                    AtomicReference<Server> rec = new AtomicReference<>(s);
                    list.forEach(x -> rec.set(null));
                    Server s4 = rec.get() == null ? next() : rec.get();
                }
                void forEachBetween(List<String> list, Server s) {
                    AtomicReference<Server> rec = new AtomicReference<>(s);
                    if (rec.get() != null) {
                        list.forEach(x -> rec.set(null));
                        Server s5 = rec.get();
                    }
                }
                void thread(Server s) {
                    AtomicReference<Server> rec = new AtomicReference<>(s);
                    later(() -> rec.set(null));
                    Server s6 = rec.get() == null ? next() : rec.get();
                }
                void ran(Server s) {
                    AtomicReference<Server> rec = new AtomicReference<>(s);
                    now(() -> rec.set(null));
                    Server s7 = rec.get() == null ? next() : rec.get();
                }
                void added(List<Runnable> list, Server s) {
                    AtomicReference<Server> rec = new AtomicReference<>(s);
                    list.add(() -> rec.set(null));
                    Server s8 = rec.get() == null ? next() : rec.get();
                }
                void stored(Server s) {
                    AtomicReference<Server> rec = new AtomicReference<>(s);
                    keep(rec);
                    Server s9 = rec.get() == null ? next() : rec.get();
                }
            }
            """;

    @Test
    public void test() {
        Report report = run("a.b.H", INPUT);
        Map<String, Boolean> secondGet = new TreeMap<>();
        for (String m : List.of("reconnect", "field", "submitted", "forEach", "forEachBetween", "thread", "ran",
                "added", "stored")) {
            List<MethodCall> gets = calls(m, "get");
            assertEquals(2, gets.size(), m);
            secondGet.put(m, report.useSites().pureCallNonNullWhenCalled(gets.get(1)));
        }
        // owned by the method: nacos' loop, a borrow by 'forEach' before the test, by our 'now' that runs it
        // shared: a field, a lambda to an executor, to our 'later' that starts a thread with it, stored by 'add',
        // the holder itself stored by 'keep'; 'forEach' between test and read runs the lambda that sets null
        assertEquals("{added=false, field=false, forEach=true, forEachBetween=false, ran=true, reconnect=true, "
                     + "stored=false, submitted=false, thread=false}", secondGet.toString());
    }
}
