package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.impl.idgraph.IdGraph;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/**
 * A local reassigned from a constant no longer holds its old value: the group of the old value must let it go,
 * also when the new value is a marker (gate MARKERREASSIGN, opt-out NOMARKERREASSIGN).
 */
public class TestReassignFromConstant extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package a.b;
            class R {
                static String decode(String s) { return s.isEmpty() ? null : s; }
                String constant(String p) { String l = p; l = "x"; return l; }
                String fromCall(String p) { String l = p; l = decode("x"); return l; }
                String conditional(String p) { String l = p; if (p.isEmpty()) l = "x"; return l; }
            }
            """;

    private String links(String name) {
        assumeTrue(IdGraph.MARKER_REASSIGN);
        TypeInfo R = javaInspector.parse("a.b.R", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(R);
        new LinkComputerImpl(javaInspector).doPrimaryType(R);
        MethodInfo mi = R.findUniqueMethod(name, 1);
        return mi.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS, MethodLinkedVariablesImpl.class)
                .toString();
    }

    @Test
    public void constant() {
        // before: 'constant←$_ce0,constant←0:p', the old value kept
        assertEquals("[-] --> -", links("constant"));
    }

    @Test
    public void fromCall() {
        assertEquals("[-] --> -", links("fromCall"));
    }

    @Test
    public void conditional() {
        // the path without the assignment still returns p
        String s = links("conditional");
        assertEquals(true, s.contains("conditional←0:p"), s);
    }
}
