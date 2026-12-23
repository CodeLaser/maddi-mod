package io.codelaser.maddi.modification.analyzer.modification;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * CodeLaser/maddi-mod#309: a parameter stored as the content of a field ('mu.set(a)' on an AtomicReference field) is kept
 * by the object, as one stored in the field itself is: a mutable one makes the parameter dependent. The reading side,
 * 'return mu.get()', was judged already (#107).
 */
public class TestStoredInFieldContent extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.concurrent.atomic.AtomicReference;
            class X {
                static final class Mu { int i; void inc() { i++; } }
                record Point(int x, int y) { }
                static final class Holder<T> {
                    private final AtomicReference<Mu> mu = new AtomicReference<>();
                    private final AtomicReference<String> string = new AtomicReference<>();
                    private final AtomicReference<Point> point = new AtomicReference<>();
                    private final AtomicReference<T> t = new AtomicReference<>();
                    private Mu direct;
                    void muSet(Mu a) { mu.set(a); }
                    Mu muGet() { return mu.get(); }
                    void directSet(Mu a) { direct = a; }
                    void stringSet(String a) { string.set(a); }
                    void pointSet(Point a) { point.set(a); }
                    void tSet(T a) { t.set(a); }
                    int read(Mu a) { return a.i + (mu.get() == null ? 0 : 1); }
                    void copy(Mu a) { Mu m = new Mu(); m.i = a.i; mu.set(m); }
                }
            }
            """;

    @DisplayName("a mutable argument stored as a field's content is dependent, an immutable or unstored one is not")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(30)
                .setModificationViaReachability(true).build()).analyze(ao);
        TypeInfo holder = X.findSubType("Holder");
        StringBuilder sb = new StringBuilder();
        for (String name : List.of("muSet", "directSet", "stringSet", "pointSet", "tSet", "read", "copy")) {
            MethodInfo m = holder.findUniqueMethod(name, 1);
            sb.append(name).append('=').append(m.parameters().getFirst().analysis().getOrDefault(
                    PropertyImpl.INDEPENDENT_PARAMETER, ValueImpl.IndependentImpl.DEPENDENT)).append('\n');
        }
        assertEquals("""
                muSet=@Dependent
                directSet=@Dependent
                stringSet=@Independent
                pointSet=@Independent
                tSet=@Independent(hc=true)
                read=@Independent
                copy=@Independent
                """, sb.toString());
    }
}
