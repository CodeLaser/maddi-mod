package io.codelaser.maddi.modification.link.impl;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * CodeLaser/maddi-mod#311, on unless NOVARARGSTOOBJECT is set: an object that keeps the array of a varargs
 * parameter, or something of it, at a call that passes the elements one by one. The first argument was taken for the
 * array, the others had no link.
 */
public class TestVarargsToObject extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.%s;
            import java.util.ArrayList;
            import java.util.List;
            class X {
                static class F { int n; }
                static class AF {
                    F[] fs;
                    F first;
                    final List<F> list = new ArrayList<>();
                    AF(F... fs) { this.fs = fs; }
                    AF(int k, F... fs) { this.fs = fs; }
                    void set(F... gs) { this.fs = gs; }
                    void first(F... gs) { first = gs[0]; }
                    void loop(F... gs) { for (F g : gs) list.add(g); }
                }
                static void constructor(F a, F b) { AF x = new AF(a, b); }
                static void second(F a, F b) { AF x = new AF(3, a, b); }
                static void array(F[] a) { AF x = new AF(a); }
                static void newArray(F a, F b) { AF x = new AF(new F[]{a, b}); }
                static void none() { AF x = new AF(); }
                static void set(AF x, F a, F b) { x.set(a, b); }
                static void first(AF x, F a, F b) { x.first(a, b); }
                static void loop(AF x, F a, F b) { x.loop(a, b); }
            }
            """;

    private final boolean before = LinkMethodCall.VARARGS_TO_OBJECT;

    @AfterEach
    public void reset() {
        LinkMethodCall.VARARGS_TO_OBJECT = before;
    }

    @DisplayName("each argument is an element of the array that the object keeps")
    @Test
    public void on() {
        TypeInfo X = analyze(true);
        assertEquals("x.fs∋0:a,x.fs∋1:b", links(X, "constructor"));
        assertEquals("x.fs∋0:a,x.fs∋1:b", links(X, "second"));
        assertEquals("0:x.fs∋1:a,0:x.fs∋2:b", links(X, "set"));
        assertEquals("0:x.first←1:a", links(X, "first"));
        assertEquals("0:x.list.§es∋1:a,0:x.list.§es∋2:b", links(X, "loop"));
    }

    @DisplayName("a call that passes the array itself, or nothing, stays as it was")
    @Test
    public void unchanged() {
        TypeInfo off = analyze(false), on = analyze(true);
        for (String name : new String[]{"array", "newArray", "none"}) {
            assertEquals(links(off, name), links(on, name));
        }
        assertEquals("x.fs←0:a", links(on, "array"));
    }

    @DisplayName("without it, the first argument is the array")
    @Test
    public void off() {
        assertEquals("x.fs←0:a", links(analyze(false), "constructor"));
    }

    private TypeInfo analyze(boolean on) {
        LinkMethodCall.VARARGS_TO_OBJECT = on;
        String name = on ? "on" : "off";
        TypeInfo X = javaInspector.parse("a." + name + ".X", INPUT.formatted(name));
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        new LinkComputerImpl(javaInspector).doPrimaryType(X);
        return X;
    }

    private static String links(TypeInfo X, String methodName) {
        var method = X.methods().stream().filter(m -> methodName.equals(m.name())).findFirst().orElseThrow();
        return VariableDataImpl.of(method.methodBody().statements().getLast()).variableInfoStream()
                .filter(vi -> "x".equals(vi.variable().simpleName())).findFirst().orElseThrow().linkedVariables().toString();
    }
}
