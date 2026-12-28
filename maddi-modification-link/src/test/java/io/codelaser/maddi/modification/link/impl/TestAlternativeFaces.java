package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CodeLaser/maddi-mod#246, guava's {@code ImmutableList.of(e1, e2)}: a method returns the shared EMPTY, or a new object that holds its
 * argument. A few calls further the argument went into EMPTY.
 */
public class TestAlternativeFaces extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package PACKAGE;
            class X {
                static class I<E> {
                    static <E> I<E> of() { return (I<E>) Reg.EMPTY; }
                    static <E> I<E> three(Object[] es) {
                        if (es.length == 0) return of();
                        if (es.length == 1) return new Sing<>((E) es[0]);
                        return new Reg<>(es);
                    }
                    static <E> I<E> three2(Object[] es) { return three(es); }
                    static <E> I<E> three3(Object[] es) { return three2(es); }
                    static <E> I<E> two(Object[] es) { if (es.length == 0) return of(); return new Sing<>((E) es[0]); }
                    static <E> I<E> two2(Object[] es) { return two(es); }
                    static <E> I<E> two3(Object[] es) { return two2(es); }
                    static <E> I<E> of(E e1, E e2) { return three3(new Object[] { e1, e2 }); }
                }
                static class Reg<E> extends I<E> { static final I<Object> EMPTY = new Reg<>(new Object[0]); final Object[] array; Reg(Object[] a) { array = a; } }
                static class Sing<E> extends I<E> { final E element; Sing(E e) { element = e; } }
                static class M { int i; }
                static class N { M m; N next; N(M m) { this.m = m; } }
                static class B<E> {
                    java.util.List<E> contents = new java.util.ArrayList<>();
                    B<E> add(E e) { contents.add(e); return this; }
                    B<E> addAll(Iterable<E> es) {
                        if (es instanceof java.util.List<E> list) list.forEach(e -> contents.add(e));
                        else for (E e : es) add(e);
                        return this;
                    }
                }
                static N stored(boolean c, M e, N q) {
                    if (c) return q;
                    q.m = e;
                    return new N(e);
                }
            }
            """;

    private final boolean before = AlternativeEnds.faces;
    private final boolean flowBefore = AlternativeEnds.flow;

    @AfterEach
    public void reset() {
        AlternativeEnds.faces = before;
        AlternativeEnds.flow = flowBefore;
    }

    private Map<String, String> links(String pkg, boolean on) {
        AlternativeEnds.faces = on;
        TypeInfo X = javaInspector.parse(pkg + ".X", INPUT.replace("PACKAGE", pkg));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        LinkComputerImpl linkComputer = new LinkComputerImpl(javaInspector);
        Map<String, String> result = new HashMap<>();
        X.findSubType("I").methods().forEach(m -> result.put(m.name() + m.parameters().size(), linkComputer.doMethod(m).toString()));
        X.methods().forEach(m -> result.put(m.name(), linkComputer.doMethod(m).toString()));
        return result;
    }

    private static String ofParameters(String links) {
        return links.substring(0, links.indexOf(" --> "));
    }

    @DisplayName("the argument does not go into the shared object, however many calls away")
    @Test
    public void on() {
        Map<String, String> links = links("a.b", true);
        for (String name : new String[]{"three1", "three21", "three31", "two1", "two21", "two31"}) {
            assertEquals("[-]", ofParameters(links.get(name)), name);
        }
        assertEquals("[-, -]", ofParameters(links.get("of2")));
        // of the returned value: it may be EMPTY, its array may be es
        String three = links.get("three1");
        assertTrue(three.contains("three←Reg.EMPTY") && three.contains("three.array←0:es"), three);
        assertFalse(three.contains("three.array[0]→Reg.EMPTY.element"), three);
    }

    @DisplayName("without it, it does")
    @Test
    public void off() {
        AlternativeEnds.flow = false; // FLOWENDS removes the same link
        Map<String, String> links = links("a.c", false);
        assertTrue(ofParameters(links.get("of2")).contains("0:e1→Reg.EMPTY.element"), links.get("of2"));
    }

    @DisplayName("a builder returns itself, and keeps what it is given")
    @Test
    public void builder() {
        for (String pkg : new String[]{"a.f", "a.g"}) {
            AlternativeEnds.faces = "a.f".equals(pkg);
            TypeInfo X = javaInspector.parse(pkg + ".X", INPUT.replace("PACKAGE", pkg));
            new PrepAnalyzer(runtime).doPrimaryType(X);
            String links = new LinkComputerImpl(javaInspector).doMethod(X.findSubType("B").findUniqueMethod("addAll", 1)).toString();
            assertTrue(ofParameters(links).contains("this.contents"), links);
        }
    }

    @DisplayName("what the method stores itself stays")
    @Test
    public void stored() {
        for (String pkg : new String[]{"a.d", "a.e"}) {
            Map<String, String> links = links(pkg, "a.d".equals(pkg));
            assertTrue(ofParameters(links.get("stored")).contains("1:e→2:q*.m"), links.get("stored"));
        }
    }
}
