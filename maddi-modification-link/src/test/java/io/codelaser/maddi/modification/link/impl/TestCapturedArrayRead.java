package io.codelaser.maddi.modification.link.impl;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * CodeLaser/maddi-mod#285: an anonymous iterator over an array modifies its own counter, not the array it captured.
 */
public class TestCapturedArrayRead extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package PACKAGE;
            import java.util.Arrays;
            import java.util.Iterator;
            class X {
                static Iterator<Integer> read(int[] e) {
                    return new Iterator<Integer>() {
                        int i = 0;
                        public Integer next() { return e[i++]; }
                        public boolean hasNext() { return i < e.length; }
                    };
                }
                static Iterator<Integer> write(int[] e) {
                    return new Iterator<Integer>() {
                        int i = 0;
                        public Integer next() { e[i] = 0; return e[i++]; }
                        public boolean hasNext() { return i < e.length; }
                    };
                }
                static Iterator<Integer> increment(int[] e) {
                    return new Iterator<Integer>() {
                        int i = 0;
                        public Integer next() { return e[i]++; }
                        public boolean hasNext() { return i < e.length; }
                    };
                }
                static Iterator<Integer> pass(int[] e) {
                    return new Iterator<Integer>() {
                        int i = 0;
                        public Integer next() { Arrays.sort(e); return e[i++]; }
                        public boolean hasNext() { return i < e.length; }
                    };
                }
                static <T> Iterator<T> generic(T[] e) {
                    return new Iterator<T>() {
                        int i = 0;
                        public T next() { return e[i++]; }
                        public boolean hasNext() { return i < e.length; }
                    };
                }
                static Integer useRead(int[] e) { Iterator<Integer> it = read(e); return it.next(); }
                static Integer useWrite(int[] e) { Iterator<Integer> it = write(e); return it.next(); }
                static Integer useIncrement(int[] e) { Iterator<Integer> it = increment(e); return it.next(); }
                static Integer usePass(int[] e) { Iterator<Integer> it = pass(e); return it.next(); }
                static <T> T useGeneric(T[] e) { Iterator<T> it = generic(e); return it.next(); }
            }
            """;

    private final boolean before = ExpressionVisitor.CAPTURED_ARRAY_READ;
    private int count;

    @AfterEach
    public void reset() {
        ExpressionVisitor.CAPTURED_ARRAY_READ = before;
    }

    private boolean modified(String method, boolean gate) {
        ExpressionVisitor.CAPTURED_ARRAY_READ = gate;
        String pkg = "a.q" + ++count;
        TypeInfo X = javaInspector.parse(pkg + ".X", INPUT.replace("PACKAGE", pkg));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        LinkComputer linkComputer = new LinkComputerImpl(javaInspector);
        MethodInfo m = X.findUniqueMethod(method, 1);
        MethodLinkedVariablesImpl mlv = (MethodLinkedVariablesImpl) linkComputer.doMethod(m);
        return mlv.modified().contains(m.parameters().getFirst());
    }

    @DisplayName("reading elements and length: the array is not modified")
    @Test
    public void read() {
        assertEquals(false, modified("useRead", true));
        assertEquals(true, modified("useRead", false));
    }

    @DisplayName("any other use of the array, or elements that may be modified: as before")
    @Test
    public void other() {
        assertEquals(true, modified("useWrite", true));
        assertEquals(true, modified("useIncrement", true));
        assertEquals(true, modified("usePass", true));
        assertEquals(true, modified("useGeneric", true));
    }
}
