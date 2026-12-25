package io.codelaser.maddi.modification.analyzer.modification;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What a callee does to its argument by calling one of its methods: the remove() of an inner class's object modifies the
 * enclosing instance, also when 'clear(new It())' makes the call. Not when the callee only reads ('new..' methods).
 * Guava's LinkedListMultimap.removeAllNodes. In the reachability pass only; the fixpoint alone misses it.
 */
public class TestModifiedThroughCreatedOrElement extends CommonTest {

    @Language("java")
    private static final String INNER = """
            package a.b;
            import java.util.Iterator;
            import java.util.List;
            public class X {
                private int size;
                private final StringBuilder log = new StringBuilder();
                static void clear(Iterator<?> it) { while (it.hasNext()) { it.next(); it.remove(); } }
                static void drain(It it) { it.remove(); }
                static void clearVia(Iterator<?> it) { Iterator<?> local = it; clear(local); }
                static int count(Iterator<?> it) { int n = 0; while (it.hasNext()) { it.next(); ++n; } return n; }
                static boolean peek(Iterator<?> it) { return it.hasNext(); }
                private void removeNode() { size--; }
                class It implements Iterator<String> {
                    int i;
                    public boolean hasNext() { return i < size; }
                    public String next() { ++i; return ""; }
                    public void remove() { removeNode(); }
                }
                class LogIt implements Iterator<String> {
                    public boolean hasNext() { return false; }
                    public String next() { return ""; }
                    public void remove() { log.setLength(0); }
                }
                class OwnIt {
                    int j;
                    void remove() { ++j; }
                }
                static void own(OwnIt it) { it.remove(); }
                void created() { clear(new It()); }
                void createdConcrete() { drain(new It()); }
                void createdLocal() { It it = new It(); clear(it); }
                void createdDirect() { new It().remove(); }
                void createdLocalDirect() { It it = new It(); it.remove(); }
                void createdLog() { clear(new LogIt()); }
                Iterator<String> iterator() { return new It(); }
                It it() { return new It(); }
                void returned() { clear(iterator()); }
                void returnedConcrete() { drain(it()); }
                void anonymous() {
                    clear(new Iterator<String>() {
                        public boolean hasNext() { return false; }
                        public String next() { return ""; }
                        public void remove() { size--; }
                    });
                }
                void twoSteps() { clearVia(iterator()); }
                int newCount() { return count(iterator()); }
                int newCountCreated() { return count(new It()); }
                int newCountLocal() { Iterator<String> it = iterator(); return count(it); }
                boolean newPeek() { return peek(new It()); }
                void newOwn() { own(new OwnIt()); }
            }
            """;

    @Language("java")
    private static final String ELEMENT = """
            package a.b;
            import java.util.List;
            import java.util.Queue;
            import java.util.concurrent.locks.ReentrantLock;
            public class X {
                static class Segment<K> { int count; void clear() { count = 0; } int count() { return count; } }
                static class Locked<K> extends ReentrantLock {
                    final Back<K> map; int count;
                    Locked(Back<K> map) { this.map = map; }
                    void clear() { if (count != 0) { lock(); try { count = 0; } finally { unlock(); map.pending(); } } }
                }
                static class Back<K> {
                    final Locked<K>[] segments;
                    final Queue<K> queue;
                    Back(Locked<K>[] segments, Queue<K> queue) { this.segments = segments; this.queue = queue; }
                    void pending() { while (queue.poll() != null) { } }
                    void backLoop() { for (Locked<K> s : segments) { s.clear(); } }
                    void backWildcard() { for (Locked<?> s : segments) { s.clear(); } }
                }
                static class Plain<K> {
                    final Segment<K>[] segments;
                    final List<Segment<K>> list;
                    Plain(Segment<K>[] segments, List<Segment<K>> list) { this.segments = segments; this.list = list; }
                    void loop() { for (Segment<K> s : segments) { s.clear(); } }
                    void wildcard() { for (Segment<?> s : segments) { s.clear(); } }
                    void index() { for (int i = 0; i < segments.length; i++) { segments[i].clear(); } }
                    void listLoop() { for (Segment<K> s : list) { s.clear(); } }
                    int newRead() { int n = 0; for (Segment<K> s : segments) { n += s.count(); } return n; }
                }
            }
            """;

    private void check(String input, boolean reachability) {
        TypeInfo X = javaInspector.parse("a.b.X", input);
        List<Info> analysisOrder = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(20).setModificationViaReachability(reachability).build()).analyze(analysisOrder);
        Map<String, Boolean> expected = new TreeMap<>(), actual = new TreeMap<>();
        X.recursiveSubTypeStream().filter(t -> t == X || t.simpleName().equals("Back") || t.simpleName().equals("Plain"))
                .flatMap(TypeInfo::methodStream)
                .filter(m -> !m.isStatic() && !List.of("iterator", "it").contains(m.name()))
                .forEach((MethodInfo m) -> {
                    expected.put(m.name(), !m.name().startsWith("new"));
                    actual.put(m.name(), m.isModifying());
                });
        assertEquals(expected, actual);
    }

    @DisplayName("an object made here holds its enclosing instance: a callee that calls its remove() modifies 'this'")
    @Test
    public void inner() {
        check(INNER, true);
    }

    @DisplayName("an element of an array field, modified in a loop")
    @Test
    public void element() {
        check(ELEMENT, true);
    }

    @Test
    public void elementFixpoint() {
        check(ELEMENT, false);
    }
}
