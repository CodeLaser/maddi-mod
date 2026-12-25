package io.codelaser.maddi.modification.analyzer.modification;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 'new D(a, b)' modifies a and b when the constructor that D's invokes, with super(..) or this(..), modifies the
 * elements of the list it is given: guava's ClosingFuture.whenAllSucceed. What the object does to them after its
 * construction is not the work of the 'new' ('new..' methods).
 */
public class TestModifiedWhileConstructing extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.Arrays;
            import java.util.Iterator;
            import java.util.List;
            public class X {
                static class F { int n; void touch() { n++; } }
                static class Base {
                    final List<F> list;
                    Base(List<F> l) { this.list = List.copyOf(l); for (F f : l) f.touch(); }
                }
                static class Fields extends Base { final F a, b; Fields(F a, F b) { super(List.of(a, b)); this.a = a; this.b = b; } }
                static class Plain extends Base { Plain(F a, F b) { super(Arrays.asList(a, b)); } }
                static class TwoLevels extends Fields { TwoLevels(F a, F b) { super(a, b); } }
                static class This extends Base { This(List<F> l) { super(l); } This(F a, F b) { this(List.of(a, b)); } }
                static Fields fields(F a, F b) { return new Fields(a, b); }
                static void plain(F a, F b) { new Plain(a, b); }
                static void twoLevels(F a, F b) { new TwoLevels(a, b); }
                static void thisInvocation(F a, F b) { new This(a, b); }

                // a list of our own, which keeps its elements in an array, as guava's ImmutableList does
                static class Own<E> implements Iterable<E> {
                    final Object[] array;
                    Own(Object[] array) { this.array = array; }
                    @SuppressWarnings("unchecked")
                    public Iterator<E> iterator() { return (Iterator<E>) Arrays.asList(array).iterator(); }
                    static <E> Own<E> of(E e1, E e2) { return construct(e1, e2); }
                    static <E> Own<E> construct(Object... elements) { return new Own<E>(elements); }
                }
                static class Each {
                    int n;
                    Each(Iterable<F> in) { for (F f : in) f.touch(); }
                    Each(int start, Iterable<F> in) { n = start; for (F f : in) n += f.n; }
                }
                static class SubEach extends Each { SubEach(F a, F b) { super(Own.of(a, b)); } }
                static class SubRead extends Each { SubRead(F a, F b) { super(3, Own.of(a, b)); } }
                static void loop(Iterable<F> in) { for (F f : in) f.touch(); }
                static int read(Iterable<F> in) { int n = 0; for (F f : in) n += f.n; return n; }
                static void ownList(F a, F b) { loop(Own.of(a, b)); }
                static void ownListInSuper(F a, F b) { new SubEach(a, b); }
                static int newReadOwnList(F a, F b) { return read(Own.of(a, b)); }
                static int newReadOwnListInSuper(F a, F b) { return new SubRead(a, b).n; }

                static class Later {
                    final List<F> list;
                    Later(List<F> list) { this.list = list; }
                    void later() { list.get(0).touch(); list.clear(); }
                }
                static class SubLater extends Later {
                    SubLater(List<F> l) { super(l); }
                    SubLater(F a, F b) { this(List.of(a, b)); }
                }
                record Canonical(F f, F g, int n) {
                    Canonical(F f, F g) { this(f, g, 0); }
                    void later() { f.touch(); g.touch(); }
                }
                static int newRecord(F a, F b) { return new Canonical(a, b).n; }
                static int newLater(List<F> a, F b) { return new SubLater(a).list.size(); }
                static int newLaterElements(F a, F b) { return new SubLater(a, b).list.size(); }
            }
            """;

    @DisplayName("modified by the invoked constructor; not by what the object does later")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> analysisOrder = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(20).setModificationViaReachability(true).build()).analyze(analysisOrder);
        Map<String, String> expected = new TreeMap<>(), actual = new TreeMap<>();
        X.methods().stream().filter(m -> m.parameters().size() == 2).forEach(m -> {
            boolean modified = !m.name().startsWith("new");
            expected.put(m.name(), modified + " " + modified);
            actual.put(m.name(), m.parameters().get(0).isModified() + " " + m.parameters().get(1).isModified());
        });
        assertEquals(11, actual.size());
        assertEquals(expected, actual);
    }
}
