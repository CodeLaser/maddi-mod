package io.codelaser.maddi.modification.link.impl;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * CodeLaser/maddi-mod#317, on unless NOINITIALIZERCAPTURE is set: an anonymous class that keeps a field of the enclosing object in
 * a field of its own, through that field's initializer. The new object had no link to the enclosing one, and a
 * modification through it was missed.
 */
public class TestInitializerCapture extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.%s;
            import java.util.ArrayList;
            import java.util.Iterator;
            import java.util.List;
            class X {
                static abstract class It { abstract String next(); }
                static abstract class Own extends It { final List<String> l = new ArrayList<>(); }
                static class H { final List<String> l = new ArrayList<>(); }
                static class B { final List<String> inherited = new ArrayList<>(); }
                static class R extends B {
                    final List<String> l = new ArrayList<>();
                    final List<String> k = new ArrayList<>();
                    final H h = new H();
                    boolean b;
                    It field() {
                        return new It() { final List<String> els = l; String next() { return els.remove(0); } };
                    }
                    It either() {
                        return new It() { final List<String> els = b ? l : (k); String next() { return els.remove(0); } };
                    }
                    It ofSuper() {
                        return new It() { final List<String> els = inherited; String next() { return els.remove(0); } };
                    }
                    It ofField() {
                        return new It() { final List<String> els = h.l; String next() { return els.remove(0); } };
                    }
                    It iterator() {
                        return new It() { final Iterator<String> it = l.iterator(); String next() { return it.next(); } };
                    }
                    It copy() {
                        return new It() {
                            final List<String> els = new ArrayList<>(l);
                            String next() { return els.remove(0); }
                        };
                    }
                    It own() {
                        return new Own() { final List<String> els = l; String next() { return els.remove(0); } };
                    }
                }
            }
            """;

    private final boolean before = ExpressionVisitor.INITIALIZER_CAPTURE;

    @AfterEach
    public void reset() {
        ExpressionVisitor.INITIALIZER_CAPTURE = before;
    }

    @DisplayName("the new object is modified with the field it keeps")
    @Test
    public void on() {
        TypeInfo R = analyze(true);
        assertEquals("[] --> field.§m≡this.l.§m", summary(R, "field"));
        assertEquals("[] --> either.§m≡this.k.§m,either.§m≡this.l.§m", summary(R, "either"));
        assertEquals("[] --> ofSuper.§m≡this.inherited.§m", summary(R, "ofSuper"));
        assertEquals("[] --> ofField.§m≡this.h.l.§m", summary(R, "ofField"));
    }

    @DisplayName("not when it keeps something made from the field, or a field that it inherits itself")
    @Test
    public void unchanged() {
        TypeInfo off = analyze(false), on = analyze(true);
        for (String name : new String[]{"iterator", "copy", "own"}) {
            assertEquals("[] --> -", summary(off, name));
            assertEquals("[] --> -", summary(on, name));
        }
    }

    @DisplayName("without it, nothing ties the new object to the field")
    @Test
    public void off() {
        assertEquals("[] --> -", summary(analyze(false), "field"));
    }

    private TypeInfo analyze(boolean on) {
        ExpressionVisitor.INITIALIZER_CAPTURE = on;
        String name = on ? "on" : "off";
        TypeInfo X = javaInspector.parse("a." + name + ".X", INPUT.formatted(name));
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        new LinkComputerImpl(javaInspector).doPrimaryType(X);
        return X.findSubType("R");
    }

    private static String summary(TypeInfo R, String methodName) {
        return R.findUniqueMethod(methodName, 0).analysis()
                .getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS, MethodLinkedVariablesImpl.class).toString();
    }
}
