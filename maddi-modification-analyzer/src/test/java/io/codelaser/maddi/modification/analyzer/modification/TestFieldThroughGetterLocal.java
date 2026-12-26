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
 * The object a getter hands out, held in a local before it is modified: the getter's field is modified, as when the call
 * is the argument or the receiver itself. The field names tell the expectation: those starting with 'm' are modified.
 */
public class TestFieldThroughGetterLocal extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.List;
            public class X {
                static class T { int n; void touch() { n++; } }
                static class Direct { private final T mDirect; Direct(T t) { mDirect = t; } T get() { return mDirect; } }
                static class Local { private final T mLocal; Local(T t) { mLocal = t; } T get() { return mLocal; } }
                static class Loop { private final T mLoop; Loop(T t) { mLoop = t; } T get() { return mLoop; } }
                static class Holder<E> { private final List<E> mHeld; Holder(List<E> l) { mHeld = l; } List<E> all() { return mHeld; } }
                static class Read { private final T read; Read(T t) { read = t; } T get() { return read; } }
                static class Other { private final T other; Other(T t) { other = t; } T get() { return other; }
                    T fresh() { T t = new T(); t.n = other.n; return t; } }
                static class LT { final List<T> mList; LT(List<T> l) { mList = l; } T get(int i) { return mList.get(i); } }
                static class LR { final List<T> list; LR(List<T> l) { list = l; } T get(int i) { return list.get(i); } }

                static void w(T t) { t.touch(); }
                static int r(T t) { return t.n; }

                static void direct(Holder<Direct> x) { w(x.all().get(0).get()); }
                static void local(Holder<Local> x) { T t = x.all().get(0).get(); w(t); }
                static void loop(Holder<Loop> x) { for (int i = 0; i < x.all().size(); i++) { T t = x.all().get(i).get(); t.touch(); } }
                static int noRead(Holder<Read> x) { T t = x.all().get(0).get(); return r(t); }
                static void noOther(Holder<Other> x) { T t = x.all().get(0).fresh(); w(t); }

                static void element(LT x) { T t = x.get(0); t.touch(); }
                static void elements(T a, T b) { LT x = new LT(List.of(a, b)); T t = x.get(0); w(t); }
                static void elementsAtCall(T a, T b) { element(new LT(List.of(a, b))); }
                static int noElement(LR x) { T t = x.get(0); return r(t); }
                static int noElements(T a, T b) { return noElement(new LR(List.of(a, b))); }
            }
            """;

    @DisplayName("a getter's field, modified through a local that holds the getter's result")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> analysisOrder = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(20).setModificationViaReachability(true).build()).analyze(analysisOrder);
        Map<String, String> expected = new TreeMap<>(), actual = new TreeMap<>();
        X.subTypes().stream().flatMap(t -> t.fields().stream()).filter(f -> !f.name().equals("n")).forEach(f -> {
            expected.put(f.name(), "" + f.name().startsWith("m"));
            actual.put(f.name(), "" + f.isModified());
        });
        X.methods().forEach(m -> m.parameters().forEach(p -> {
            String key = m.name() + ":" + p.name();
            expected.put(key, "" + (!m.name().startsWith("no") && !m.name().equals("r")));
            actual.put(key, "" + p.isModified());
        }));
        assertEquals(23, actual.size());
        assertEquals(expected, actual);
    }
}
