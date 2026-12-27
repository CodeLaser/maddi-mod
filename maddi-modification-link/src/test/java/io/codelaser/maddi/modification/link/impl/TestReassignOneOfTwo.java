package io.codelaser.maddi.modification.link.impl;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.link.impl.idgraph.IdGraph;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * CodeLaser/maddi-mod#325: a local that holds one of two values and is assigned the result of a call on itself. Its old value has no
 * other name, as it is in no group with either of the two.
 */
public class TestReassignOneOfTwo extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package PACKAGE;
            class X {
                static class N { int i; }
                static class R { N lo; R next; R self() { return this; } }
                static R id(R r) { return r; }
                static R cond(R r, R s, boolean b) { R c = b ? r : s; c = id(c); return c; }
                static R fluent(R r, R s, boolean b) { R c = b ? r : s; c = c.self(); return c; }
                static R walk(R r, R s, boolean b) { R c = b ? r : s; c = c.next; return c; }
                static R another(R r, R s, R z, boolean b) { R c = b ? r : s; c = z; return c; }
                static void modify(R r, R s, boolean b) { R c = b ? r : s; c = c.self(); c.lo = null; }
            }
            """;

    private final boolean before = IdGraph.OLD_VALUES;
    private int count;

    @AfterEach
    public void reset() {
        IdGraph.OLD_VALUES = before;
    }

    private String links(String method, boolean oldValues) {
        IdGraph.OLD_VALUES = oldValues;
        String pkg = "a.q" + ++count;
        TypeInfo X = javaInspector.parse(pkg + ".X", INPUT.replace("PACKAGE", pkg));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        MethodInfo m = X.methods().stream().filter(mi -> method.equals(mi.name())).findFirst().orElseThrow();
        LinkComputer linkComputer = new LinkComputerImpl(javaInspector);
        MethodLinkedVariablesImpl mlv = (MethodLinkedVariablesImpl) linkComputer.doMethod(m);
        return mlv + " modified " + m.parameters().stream().filter(p -> mlv.modified().contains(p)).map(p -> p.name()).toList();
    }

    @DisplayName("OLDVALUES: the result is one of the two values")
    @Test
    public void both() {
        assertEquals("[-, -, -] --> cond←0:r,cond←1:s modified []", links("cond", true));
        assertEquals("[-, -, -] --> fluent←0:r,fluent←1:s modified []", links("fluent", true));
        assertEquals("[-, -, -] --> walk←0:r.next,walk←1:s.next modified []", links("walk", true));
        assertEquals("[r, s]", links("modify", true).replaceAll(".* modified ", ""));
    }

    @DisplayName("a new value that has nothing to do with the old one stays as it is")
    @Test
    public void unrelated() {
        String z = "[-, -, -, -] --> another←2:z modified []";
        assertEquals(z, links("another", true));
        assertEquals(z, links("another", false));
    }

    @DisplayName("without it, both are lost")
    @Test
    public void lost() {
        assertEquals("[-, -, -] --> - modified []", links("fluent", false));
        assertEquals("[]", links("modify", false).replaceAll(".* modified ", ""));
    }
}
