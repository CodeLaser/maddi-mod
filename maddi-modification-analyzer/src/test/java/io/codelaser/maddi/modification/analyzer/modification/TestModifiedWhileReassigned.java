package io.codelaser.maddi.modification.analyzer.modification;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * CodeLaser/maddi-mod#130, fernflower's ExprProcessor.getTypeName: 'helpers = write(sb, helpers)' modifies the
 * parameter's object in the statement that gives the parameter another value; so for any local that holds it.
 * 'onlyCopy' is overcautious: only the new list is modified (the parameter stays a node of the pass, see
 * ShadowModificationPass.reassignedParameter).
 */
public class TestModifiedWhileReassigned extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayDeque;
            import java.util.ArrayList;
            import java.util.Deque;
            import java.util.List;
            import java.util.stream.Collectors;
            class X {
                static final class Helper { final Deque<String> paths = new ArrayDeque<>(); Deque<String> getPaths() { return paths; } }
                static List<Helper> pop(List<Helper> in) {
                    return in.stream().filter(h -> { if (h.getPaths().peek() != null) h.getPaths().pop(); return true; }).collect(Collectors.toList());
                }
                static List<Helper> clearIt(List<Helper> in) { in.clear(); return new ArrayList<>(); }
                static int plain(List<Helper> a) { List<Helper> b = pop(a); return b.size(); }
                static int reassigned(List<Helper> a) { a = pop(a); return a.size(); }
                static int plainClear(List<Helper> a) { List<Helper> b = clearIt(a); return b.size(); }
                static int reassignedClear(List<Helper> a) { a = clearIt(a); return a.size(); }
                static int twice(List<Helper> a, boolean c) { a = pop(a); if (c) { a = pop(a); return 1; } return a.size(); }
                static int local(List<Helper> a) { List<Helper> b = a; b = clearIt(b); return b.size(); }
                static int localTwo(List<Helper> a) { List<Helper> b = a; clearIt(b); b = new ArrayList<>(); return b.size(); }
                static int two(List<Helper> a) { clearIt(a); a = new ArrayList<>(); return a.size(); }
                static int second(List<Helper> a) { int n = a.size(); a = clearIt(a); return n; }
                static int nested(List<Helper> a) { a = new ArrayList<>(clearIt(a)); return a.size(); }
                static int removeAt(List<Helper> a, Helper h) { h = a.remove(0); return h.getPaths().size(); }
                static int own(java.util.Deque<java.util.Deque<String>> a, java.util.Deque<String> d) { d = d.pop().isEmpty() ? new ArrayDeque<>() : a.peek(); return d.size(); }
                static int localFresh(List<Helper> a) { List<Helper> b = new ArrayList<>(a); b = clearIt(b); return b.size(); }
                static int localReplaced(List<Helper> a) { List<Helper> b = a; b = new ArrayList<>(); b = clearIt(b); return b.size(); }
                static int read(List<Helper> a) { return a.size(); }
                static int onlyRead(List<Helper> a) { int n = 0; n = read(a) + n; a = null; return n; }
                static int loop(List<Helper> a) { List<Helper> b = a; for (int i = 0; i < 3; i++) { b = clearIt(b); } return b.size(); }
                static int element(List<List<Helper>> a) { List<Helper> b = a.get(0); b = clearIt(b); return b.size(); }
                static int onlyCopy(List<Helper> a) { a = new ArrayList<>(); a.clear(); return a.size(); }
            }
            """;

    @DisplayName("modified in the statement that reassigns it")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(30)
                .setModificationViaReachability(true).build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        X.methods().forEach(m -> sb.append(m.name()).append('=')
                .append(m.parameters().getFirst().isUnmodified() ? "unmodified" : "modified").append('\n'));
        assertEquals("""
                pop=modified
                clearIt=modified
                plain=modified
                reassigned=modified
                plainClear=modified
                reassignedClear=modified
                twice=modified
                local=modified
                localTwo=modified
                two=modified
                second=modified
                nested=modified
                removeAt=modified
                own=modified
                localFresh=unmodified
                localReplaced=unmodified
                read=unmodified
                onlyRead=unmodified
                loop=modified
                element=modified
                onlyCopy=modified
                """, sb.toString());
    }
}
