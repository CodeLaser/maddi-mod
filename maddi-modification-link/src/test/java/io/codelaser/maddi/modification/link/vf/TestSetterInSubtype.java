package io.codelaser.maddi.modification.link.vf;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.impl.LinkComputerImpl;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * CodeLaser/maddi-mod#26: a type with a setter for its type parameter, whose getter is in the supertype, has hidden content:
 * what the setter puts in is what the getter returns.
 */
public class TestSetterInSubtype extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package PACKAGE;
            class X {
                interface P<T> { T first(); }
                interface M<T> extends P<T> { void set(T t); }
                interface Fluent<T> extends P<T> { Fluent<T> with(T t); }
                interface Two<K, T> extends P<T> { void set(T t); void key(K k); }
                interface SetOnly<T> { void set(T t); }
                interface Other<K, T> extends P<T> { void key(K k); }
                interface Plain<T> extends P<T> { int size(); }
                interface Test<T> extends P<T> { boolean matches(T t); }
                interface Scope<T> { T scope(); }
                interface Phase<T> extends P<T> { void solve(Scope<T> scope); }
                static <A> A roundTrip(M<A> m, A a) { m.set(a); return m.first(); }
            }
            """;

    private final boolean before = VirtualFieldComputer.SETTER_IN_SUBTYPE;

    @AfterEach
    public void reset() {
        VirtualFieldComputer.SETTER_IN_SUBTYPE = before;
    }

    private TypeInfo parse(String pkg, boolean gate) {
        VirtualFieldComputer.SETTER_IN_SUBTYPE = gate;
        TypeInfo X = javaInspector.parse(pkg + ".X", INPUT.replace("PACKAGE", pkg));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        return X;
    }

    private boolean hasContent(TypeInfo X, String name) {
        return new VirtualFieldComputer(javaInspector).compute(X.findSubType(name)).hiddenContent() != null;
    }

    @DisplayName("the setter makes the subtype hold the supertype's content")
    @Test
    public void with() {
        TypeInfo X = parse("a.b", true);
        for (String name : new String[]{"P", "M", "Fluent", "Two"}) assertTrue(hasContent(X, name), name);
        // no setter for the parameter that the supertype returns
        for (String name : new String[]{"SetOnly", "Other", "Plain", "Test", "Phase"}) assertFalse(hasContent(X, name), name);
        assertEquals("[0:m*.§t←1:a, 1:a→0:m*.§t] --> roundTrip←0:m*.§t,roundTrip←1:a",
                new LinkComputerImpl(javaInspector).doMethod(X.findUniqueMethod("roundTrip", 2)).toString());
    }

    @DisplayName("without it, only the type with the getter does")
    @Test
    public void without() {
        TypeInfo X = parse("a.c", false);
        assertTrue(hasContent(X, "P"));
        for (String name : new String[]{"M", "Two"}) assertFalse(hasContent(X, name), name);
        assertTrue(hasContent(X, "Fluent")); // its setter returns a Fluent<T>
        String links = new LinkComputerImpl(javaInspector).doMethod(X.findUniqueMethod("roundTrip", 2)).toString();
        assertFalse(links.contains("1:a"), links);
    }
}
