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
 * A call that modifies a local and keeps an argument in it: the call's own links replace the precise link the local had
 * ('t ≤ x.row.fields.§es' becomes 't ≤ x'). The object modified is the one the local held before the call, so the fields
 * in between are modified (trino's EntriesTable, TypeUtils.writeNativeValue). The field names tell the expectation:
 * those starting with 'm' are modified.
 */
public class TestLinksBeforeCall extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.List;
            public class X {
                interface T { void put(Object o); int size(); }
                static class Keep implements T { Object kept; public void put(Object o) { this.kept = o; } public int size() { return 1; } }
                static class Fi { private final T type; Fi(T type) { this.type = type; } T getType() { return type; } }

                record Direct(List<Fi> mDirect) { }
                record Through(List<Fi> mThrough) { }
                record Inner(List<Fi> mInner) { }
                record Outer(Inner mOuter) { }
                record Loop(List<Fi> mLoop) { }
                record Element(List<T> mElement) { }
                record Read(List<Fi> read) { }
                record Replaced(List<Fi> replaced) { }
                record After(List<Fi> after) { }

                static void w(T t, Object value) { if (value != null) t.put(value); }
                static int r(T t, Object value) { return value == null ? 0 : t.size(); }

                static void direct(Direct x, Object value) { T t = x.mDirect().get(0).getType(); t.put(value); }
                static void through(Through x, Object value) { T t = x.mThrough().get(0).getType(); w(t, value); }
                static void outer(Outer x, Object value) { T t = x.mOuter().mInner().get(0).getType(); w(t, value); }
                static void element(Element x, Object value) { T t = x.mElement().get(0); w(t, value); }
                static void loop(Loop x, List<Object> values) {
                    for (int i = 0; i < x.mLoop().size(); i++) { T t = x.mLoop().get(i).getType(); w(t, values.get(i)); }
                }
                static int noRead(Read x, Object value) { T t = x.read().get(0).getType(); return r(t, value); }
                static void noReplaced(Replaced x, Object value) {
                    T t = x.replaced().get(0).getType();
                    t = new Keep();
                    w(t, value);
                }
                static int noAfter(After x, Object value) {
                    T t = new Keep();
                    w(t, value);
                    t = x.after().get(0).getType();
                    return r(t, value);
                }
            }
            """;

    @DisplayName("the fields a local came through, when the modifying call also keeps an argument in the local's object")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> analysisOrder = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(20).setModificationViaReachability(true).build()).analyze(analysisOrder);
        Map<String, String> expected = new TreeMap<>(), actual = new TreeMap<>();
        X.subTypes().stream().filter(t -> t.typeNature().isRecord()).flatMap(t -> t.fields().stream()).forEach(f -> {
            expected.put(f.name(), "" + f.name().startsWith("m"));
            actual.put(f.name(), "" + f.isModified());
        });
        X.methods().forEach(m -> m.parameters().forEach(p -> {
            String key = m.name() + ":" + p.name();
            expected.put(key, "" + (!m.name().startsWith("no") && !m.name().equals("r")
                                   && !p.name().startsWith("value")));
            actual.put(key, "" + p.isModified());
        }));
        assertEquals(29, actual.size());
        assertEquals(expected, actual);
    }
}
