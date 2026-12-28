package io.codelaser.maddi.modification.link.impl;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.statement.Statement;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.VariableData;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CodeLaser/maddi-mod#321: in the body of a loop that walks a linked list, the variable holds the first node, or one reached
 * through the field the loop follows. Without the second, a change of the nodes left that field unmodified.
 */
public class TestLoopStep extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package PACKAGE;
            class X {
                static class T { T v; int i; T getV() { return v; } }
                static class N { N l; N r; int i; }
                static void useFirst(T h) { T b = h; while (b != null) { b.i = 3; b = b.v; } }
                static void forLoop(T h) { for (T b = h; b != null; b = b.v) { b.i = 3; } }
                static void helper(T h) { T b = h; while (b != null) { T next = b.v; b.i = 3; b = next; } }
                static void getter(T h) { for (T b = h; b != null; b = b.getV()) { b.i = 3; } }
                static void doLoop(T h) { T b = h; do { b.i = 3; b = b.v; } while (b != null); }
                static void tree(N h, boolean c) { N b = h; while (b != null) { b.i = 3; if (c) b = b.l; else b = b.r; } }
                static T last(T h) { T p = h; for (T b = h; b != null; b = b.v) { p = b; } return p; }
            }
            """;

    private final boolean before = LinkComputerImpl.SourceMethodComputer.LOOP_STEP;
    private int count;
    private String summary;

    @AfterEach
    public void reset() {
        LinkComputerImpl.SourceMethodComputer.LOOP_STEP = before;
    }

    // the links of 'b' where the loop body changes it
    private String linksOfB(String method, boolean loopStep) {
        LinkComputerImpl.SourceMethodComputer.LOOP_STEP = loopStep;
        String pkg = "a.q" + ++count;
        TypeInfo X = javaInspector.parse(pkg + ".X", INPUT.replace("PACKAGE", pkg));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        MethodInfo m = X.methods().stream().filter(mi -> method.equals(mi.name())).findFirst().orElseThrow();
        summary = new LinkComputerImpl(javaInspector).doMethod(m).toString();
        for (Statement s : m.methodBody().statements()) {
            if (s.subBlockStream().findAny().isEmpty()) continue;
            for (Statement inBody : s.subBlockStream().findFirst().orElseThrow().statements()) {
                if (!inBody.toString().contains("b.i")) continue;
                VariableData vd = VariableDataImpl.of(inBody);
                Variable b = vd.variableInfoStream().map(vi -> vi.variable()).filter(v -> "b".equals(v.simpleName()))
                        .findFirst().orElseThrow();
                return vd.variableInfo(b).linkedVariables().toString();
            }
        }
        return null;
    }

    @DisplayName("the changed node is the first one, or the next")
    @Test
    public void step() {
        for (String method : new String[]{"useFirst", "forLoop", "helper", "getter", "doLoop"}) {
            String links = linksOfB(method, true);
            assertTrue(links.contains("b←0:h,") || links.endsWith("b←0:h"), method + ": " + links);
            assertTrue(links.contains("b←0:h.v"), method + ": " + links);
        }
        String links = linksOfB("tree", true);
        assertTrue(links.contains("b←0:h.l"), links);
        assertTrue(links.contains("b←0:h.r"), links);
    }

    @DisplayName("a variable that follows one step behind")
    @Test
    public void last() {
        linksOfB("last", true);
        assertEquals("[-] --> last←0:h.v,last←0:h", summary);
    }

    @DisplayName("without it, the first one only")
    @Test
    public void without() {
        for (String method : new String[]{"useFirst", "forLoop", "helper", "getter", "doLoop"}) {
            String links = linksOfB(method, false);
            assertFalse(links.contains("b←0:h.v"), method + ": " + links);
        }
    }
}
