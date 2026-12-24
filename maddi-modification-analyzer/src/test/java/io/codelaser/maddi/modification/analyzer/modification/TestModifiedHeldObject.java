package io.codelaser.maddi.modification.analyzer.modification;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * CodeLaser/maddi-mod#26: modifying the object that a holder hands out modifies the object that was put there, also when
 * the holder has a single object rather than elements ('l.set(in); l.first().append("x")'), and when it is a plain field
 * ('h.list = in; h.list.clear()').
 * <p>
 * 'replace=modified' is overcautious: nothing says that the interface's second 'set' replaces what the first one put.
 */
public class TestModifiedHeldObject extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            class X {
                interface L<T> { void set(T t); T first(); }
                static class O<T> implements L<T> {
                    private T t;
                    @Override public void set(T t) { this.t = t; }
                    @Override public T first() { return t; }
                }
                static class H {
                    List<String> list;
                    List<String> second;
                    void setList(List<String> l) { list = l; }
                    List<String> getList() { return list; }
                }
                static void one(StringBuilder in) { L<StringBuilder> l = new O<>(); l.set(in); l.first().append("x"); }
                static void concrete(StringBuilder in) { O<StringBuilder> l = new O<>(); l.set(in); l.first().append("x"); }
                static void local(StringBuilder in) { L<StringBuilder> l = new O<>(); l.set(in); StringBuilder sb = l.first(); sb.append("x"); }
                static void concreteLocal(StringBuilder in) { O<StringBuilder> l = new O<>(); l.set(in); StringBuilder sb = l.first(); sb.append("x"); }
                static void param(L<StringBuilder> l, StringBuilder in) { l.set(in); l.first().append("x"); }
                static void field(List<String> in) { H h = new H(); h.list = in; h.list.clear(); }
                static void fieldOfParam(H h, List<String> in) { h.list = in; h.list.clear(); }
                static void setGet(List<String> in) { H h = new H(); h.setList(in); h.getList().clear(); }
                static void read(StringBuilder in) { L<StringBuilder> l = new O<>(); l.set(in); l.first().length(); }
                static void replace(StringBuilder in) { L<StringBuilder> l = new O<>(); l.set(in); l.set(new StringBuilder()); l.first().append("x"); }
                static void replaceField(List<String> in) { H h = new H(); h.list = in; h.list = new ArrayList<>(); h.list.clear(); }
                static void otherHolder(StringBuilder in) { L<StringBuilder> l = new O<>(); l.set(in); L<StringBuilder> k = new O<>(); k.set(new StringBuilder()); k.first().append("x"); }
                static void otherField(List<String> in) { H h = new H(); h.list = in; h.second = new ArrayList<>(); h.second.clear(); }
            }
            """;

    @DisplayName("what was put into a holder, or assigned to a field, and is modified there")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(true).build()).analyze(ao);
        String actual = X.methodStream().map(m -> m.name() + "="
                + (m.parameters().getLast().isUnmodified() ? "unmodified" : "modified")).collect(Collectors.joining("\n"));
        assertEquals("""
                one=modified
                concrete=modified
                local=modified
                concreteLocal=modified
                param=modified
                field=modified
                fieldOfParam=modified
                setGet=modified
                read=unmodified
                replace=modified
                replaceField=unmodified
                otherHolder=unmodified
                otherField=unmodified""", actual);
    }
}
