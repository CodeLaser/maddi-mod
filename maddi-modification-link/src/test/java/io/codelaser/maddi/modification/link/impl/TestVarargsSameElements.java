package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CodeLaser/maddi-mod#322: guava's 'ImmutableList.of(e1, e2)' calls 'construct(Object... elements)', whose list has the
 * elements of the array. Both arguments are elements of the result; the last one was taken for the array.
 */
public class TestVarargsSameElements extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package PACKAGE;
            import java.util.Arrays;
            class X {
                static abstract class Own<E> {
                    static final Own<Object> EMPTY = new Many<>(new Object[0]);
                    static <E> Own<E> empty() { return (Own<E>) EMPTY; }
                    static <E> Own<E> one(E e) { return new One<>(e); }
                    static <E> Own<E> of(E e1, E e2) { return construct(e1, e2); }
                    static <E> Own<E> construct(Object... es) { return view(es, es.length); }
                    static <E> Own<E> view(Object[] es, int length) {
                        switch (length) {
                            case 0: return empty();
                            case 1: E only = (E) es[0]; return one(only);
                            default: Object[] a = length < es.length ? Arrays.copyOf(es, length) : es; return new Many<>(a);
                        }
                    }
                }
                static class Many<E> extends Own<E> { final Object[] array; Many(Object[] array) { this.array = array; } }
                static class One<E> extends Own<E> { final E element; One(E e) { this.element = e; } }
            }
            """;

    private final boolean before = LinkMethodCall.VARARGS_SAME_ELEMENTS;

    @AfterEach
    public void reset() {
        LinkMethodCall.VARARGS_SAME_ELEMENTS = before;
    }

    private String of(String pkg, boolean gate) {
        LinkMethodCall.VARARGS_SAME_ELEMENTS = gate;
        TypeInfo X = javaInspector.parse(pkg + ".X", INPUT.replace("PACKAGE", pkg));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        MethodInfo of = X.findSubType("Own").findUniqueMethod("of", 2);
        return new LinkComputerImpl(javaInspector).doMethod(of).toString().replace("*", ""); // without the modification marks
    }

    @DisplayName("both arguments are elements, neither is the array")
    @Test
    public void both() {
        String links = of("a.b", true);
        assertTrue(links.contains("of.array∋0:e1"), links);
        assertTrue(links.contains("of.array∋1:e2"), links);
        assertFalse(links.contains("1:e2.§"), links);
        assertFalse(links.contains("0:e1∩1:e2"), links);
    }

    @DisplayName("without it, the last argument is taken for the array")
    @Test
    public void without() {
        String links = of("a.c", false);
        assertTrue(links.contains("of.array.§$s←1:e2.§es"), links);
    }
}
