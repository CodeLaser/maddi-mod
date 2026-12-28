package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.impl.idgraph.IdGraph;
import io.codelaser.maddi.modification.link.impl.idgraph.IdSharedVariables;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A field with several possible values: the lower bound of 'range.isect(other)' is that of range, or that of other. The two are
 * not each other (guava's Range.intersection, ContiguousSet.create).
 */
public class TestAlternativesOfField extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package PACKAGE;
            class X {
                static class C { int i; static final C LOW = new C(); static final C HIGH = new C(); static C low() { return LOW; } }
                static class R { final C lo; final C up; R(C lo, C up) { this.lo = lo; this.up = up; }
                  boolean hasLo() { return lo != C.LOW; } boolean hasUp() { return up != C.HIGH; }
                  static R atLeast(C c) { return new R(c, C.HIGH); } static R atMost(C c) { return new R(C.LOW, c); }
                  R isect(R o) { int l = lo.i - o.lo.i; int u = up.i - o.up.i;
                    if (l >= 0 && u <= 0) return this; else if (l <= 0 && u >= 0) return o;
                    else { C nl = l >= 0 ? lo : o.lo; C nu = u <= 0 ? up : o.up; return new R(nl, nu); } }
                }
                static R once(R range, C c) { return range.isect(R.atMost(c)); }
                static R onceVar(R range, C c) { R eff = range; eff = eff.isect(R.atMost(c)); return eff; }
                static R onceIf(R range, C c) { R eff = range; if (!range.hasUp()) { eff = eff.isect(R.atMost(c)); } return eff; }
                static R two(R range, C c, C d) { R eff = range; if (!range.hasLo()) { eff = eff.isect(R.atLeast(c)); } if (!range.hasUp()) { eff = eff.isect(R.atMost(d)); } return eff; }
            }
            """;

    private final boolean before = IdGraph.ALT_FIELDS;
    private final boolean otherValuesBefore = IdSharedVariables.OTHER_VALUES;

    @AfterEach
    public void reset() {
        IdGraph.ALT_FIELDS = before;
        IdSharedVariables.OTHER_VALUES = otherValuesBefore;
    }

    private String summary(String pkg, boolean gate, String method) {
        IdGraph.ALT_FIELDS = gate;
        TypeInfo X = javaInspector.parse(pkg + ".X", INPUT.replace("PACKAGE", pkg));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        return new LinkComputerImpl(javaInspector).doMethod(X.methodStream()
                .filter(m -> method.equals(m.name())).findFirst().orElseThrow()).toString();
    }

    private static String ofParameters(String summary) {
        return summary.substring(0, summary.indexOf(" --> "));
    }

    @DisplayName("OTHERVALUES: the other value of a returned field is not another name of that field")
    @Test
    public void otherValues() {
        IdSharedVariables.OTHER_VALUES = true;
        assertEquals("[0:range≻C.LOW, -] --> once.lo←C.LOW,once.lo←0:range.lo,once.up←0:range.up,once.up←1:c,once←0:range",
                summary("a.d", false, "once"));
    }

    @DisplayName("ALTFIELDS: neither the parameter's field nor the argument becomes the other alternative")
    @Test
    public void with() {
        int i = 0;
        for (String method : new String[]{"once", "onceVar", "onceIf", "two"}) {
            String s = summary("a.b" + ++i, true, method);
            assertFalse(ofParameters(s).contains("range.lo"), s);
            assertFalse(ofParameters(s).contains("range.up"), s);
            // the result has both
            assertTrue(s.contains(method + ".lo←C.LOW"), s);
            assertTrue(s.contains(method + ".lo←0:range.lo"), s);
        }
    }

    @DisplayName("without it, the constant and the argument are linked to the parameter's fields")
    @Test
    public void without() {
        IdSharedVariables.OTHER_VALUES = false;
        String s = summary("a.c", false, "once");
        assertTrue(ofParameters(s).contains("0:range.lo→C.LOW"), s);
        assertTrue(ofParameters(s).contains("1:c→0:range.up"), s);
    }
}
