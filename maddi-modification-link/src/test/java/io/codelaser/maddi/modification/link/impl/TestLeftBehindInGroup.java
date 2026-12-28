package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.impl.idgraph.IdSharedVariables;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A member of a group of assignments that has no record of receiving a value is a source, not a recipient (CodeLaser/maddi-mod#285):
 * the two cases of the switch give the result's fields a value each, and neither value goes into the other.
 */
public class TestLeftBehindInGroup extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package PACKAGE;
            public class C {
                static abstract class IList<E> {
                    static <E> IList<E> of(E e1) { return new Singleton<>(e1); }
                    static <E> IList<E> construct(Object[] elements) {
                        switch (elements.length) {
                            case 1:
                                @SuppressWarnings("unchecked") E only = (E) elements[0];
                                return of(only);
                            default:
                                return new Regular<>(elements);
                        }
                    }
                }
                static final class Regular<E> extends IList<E> {
                    final Object[] array;
                    Regular(Object[] array) { this.array = array; }
                }
                static final class Singleton<E> extends IList<E> {
                    final E element;
                    Singleton(E element) { this.element = element; }
                }
                static <E> IList<E> switchReturns(E[] elements, Object[] other) {
                    switch (elements.length) {
                        case 1:
                            return IList.of(elements[0]);
                        default:
                            return IList.construct(other);
                    }
                }
            }
            """;

    private final boolean before = IdSharedVariables.LEFT_BEHIND;

    @AfterEach
    public void reset() {
        IdSharedVariables.LEFT_BEHIND = before;
    }

    private String summary(String pkg, boolean gate) {
        IdSharedVariables.LEFT_BEHIND = gate;
        TypeInfo C = javaInspector.parse(pkg + ".C", INPUT.replace("PACKAGE", pkg));
        new PrepAnalyzer(runtime).doPrimaryType(C);
        return new LinkComputerImpl(javaInspector).doMethod(C.findUniqueMethod("switchReturns", 2)).toString();
    }

    @DisplayName("the element of one case is not assigned from that of the other, and the result's field receives it")
    @Test
    public void with() {
        String s = summary("a.b", true);
        assertFalse(s.contains("0:elements[0]←1:other[0]"), s);
        assertFalse(s.contains("1:other[0]→0:elements[0]"), s);
        assertFalse(s.contains("switchReturns.element→0:elements[0]"), s);
        assertTrue(s.contains("switchReturns.element←0:elements[0]"), s);
        assertTrue(s.contains("switchReturns.element←1:other[0]"), s);
    }

    @DisplayName("without it, the element goes into the element of the other case")
    @Test
    public void without() {
        String s = summary("a.c", false);
        assertTrue(s.contains("0:elements[0]←1:other[0]"), s);
        assertTrue(s.contains("switchReturns.element→0:elements[0]"), s);
    }
}
