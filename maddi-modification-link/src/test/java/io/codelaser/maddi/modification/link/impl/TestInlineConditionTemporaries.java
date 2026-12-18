package io.codelaser.maddi.modification.link.impl;

import static io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.METHOD_LINKS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.util.ArrayList;
import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;

/*
 CodeLaser/maddi-mod#268. The temporary of an inline conditional ('$__ic') is statement-local. Left in the graph and
 in its groups, the temporaries of every statement piled up, and the join at the end of a loop turned each one's
 group membership back into an edge: nested conditionals read in a loop took time cubic in their depth. At the end
 of each statement of the method body, none may be left; the summary is what it was with them.
 */
public class TestInlineConditionTemporaries extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.Set;
            class X {
                interface Event { }
                static final class E0 implements Event { final String type; E0(String type) { this.type = type; } }
                static final class E1 implements Event { final String type; E1(String type) { this.type = type; } }
                static final class E2 implements Event { final String type; E2(String type) { this.type = type; } }
                interface Events { Event next(); }

                static int loop(Events events, Set<String> seen) {
                    for (;;) {
                        Event e = events.next();
                        if (e == null) return seen.size();
                        if ("t0".equals(e instanceof E0 ? ((E0) e).type
                                      : e instanceof E1 ? ((E1) e).type
                                      : ((E2) e).type)) { seen.add("x"); continue; }
                        String t = e instanceof E0 ? ((E0) e).type : e instanceof E1 ? ((E1) e).type : ((E2) e).type;
                        if ("t1".equals(t)) seen.add(t);
                    }
                }
            }
            """;

    @DisplayName("no inline-condition temporary outlives its statement")
    @Test
    public void test() {
        assumeFalse(Gate.isSet("NOTEMPDROP"));
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        List<String> left = new ArrayList<>();
        List<String> visited = new ArrayList<>();
        LinkComputer tlc = new LinkComputerImpl(javaInspector, (statementIndex, graph) -> {
            visited.add(statementIndex);
            // the loop's body: statements '0.0.n'; what is left after one is no enclosing statement's
            if (statementIndex.startsWith("0.0.") && statementIndex.indexOf('.', 4) < 0
                && !graph.temporaries().isEmpty()) {
                left.add(statementIndex + " " + graph.temporaries().size());
            }
        });
        MethodInfo loop = X.findUniqueMethod("loop", 2);
        MethodLinkedVariables mlv = loop.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(loop));
        assertTrue(visited.contains("0.0.2") && visited.contains("0.0.3"), visited.toString());
        assertEquals("[-, 1:seen*.§es∋$_ce5] --> -", mlv.toString());
        assertEquals(List.of(), left);
    }
}
