package io.codelaser.maddi.modification.analyzer.modification;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * A modification through a reassigned parameter modifies what it was assigned: 'loc = value; loc.add("x")' modifies
 * value. The reachability pass stopped at the parameter and wrote value as unmodified (found with
 * CodeLaser/maddi-mod#192); the engine alone had it right.
 */
public class TestReassignedParameterReach extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.List;
            class X {
                static class Box { List<String> list; }
                static void array(Object[] loc, Object[] value) { loc = value; loc[0] = null; }
                static void list(List<String> loc, List<String> value) { loc = value; loc.add("x"); }
                static void field(Box loc, Box value) { loc = value; loc.list.add("x"); }
                static void argument(List<String> loc, List<String> value) { loc = value; add(loc); }
                static void add(List<String> list) { list.add("x"); }
                static void local(List<String> value) { List<String> loc = value; loc.add("x"); }
                static int reads(List<String> loc, List<String> value) { loc = value; return loc.size(); }
            }
            """;

    private static final String EXPECTED = """
            array value=modified
            list value=modified
            field value=modified
            argument value=modified
            add list=modified
            local value=modified
            reads value=unmodified
            """;

    @DisplayName("a modification through a reassigned parameter")
    @Test
    public void test() {
        assertEquals(EXPECTED, run(false));
    }

    @DisplayName("... and with the reachability pass")
    @Test
    public void testModReach() {
        assertEquals(EXPECTED, run(true));
    }

    private String run(boolean modReach) {
        TypeInfo x = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(x);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                .setModificationViaReachability(modReach).build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (MethodInfo m : x.methods()) {
            var pi = m.parameters().getLast();
            sb.append(m.name()).append(' ').append(pi.name()).append(pi.isModified() ? "=modified\n" : "=unmodified\n");
        }
        return sb.toString();
    }
}
