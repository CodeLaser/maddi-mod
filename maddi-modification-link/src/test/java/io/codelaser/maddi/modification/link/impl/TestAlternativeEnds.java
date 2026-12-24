package io.codelaser.maddi.modification.link.impl;

import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** CodeLaser/maddi-mod#246: a parameter is not linked to the other alternative of what holds it. */
public class TestAlternativeEnds extends CommonTest {
    private final boolean before = AlternativeEnds.enabled;

    @AfterEach
    public void reset() {
        AlternativeEnds.enabled = before;
    }

    @Language("java")
    private static final String INPUT = """
            package PACKAGE;
            class X {
                static class Reg { Object[] array; Reg next; Reg(Object[] a) { array = a; } }
                static final Reg EMPTY = new Reg(new Object[1]);
                static Reg pick(Object[] e, boolean c) { if (c) { return EMPTY; } else { return new Reg(e); } }
                static Reg stored(Object[] e, boolean c) { if (c) { EMPTY.array = e; return EMPTY; } else { return new Reg(e); } }
                static Reg self(Reg r, Object[] e) { r.array = e; return r; }

                static Object[] read(Object[] e, boolean c) { Reg r = pick(e, c); return r.array; }
                static Object[] read2(Object[] e, boolean c) { return pick(e, c).array; }
                static void write(Object[] e, boolean c, Object x) { Reg r = pick(e, c); r.array[0] = x; }
                static void local(Object[] e, boolean c, Object x) { Reg r = c ? EMPTY : new Reg(e); r.array[0] = x; }

                static void next(Object[] e, boolean c, boolean d) { Reg r = pick(e, c); Reg q = pick(e, d); r.next = q; }
                static void later(Object[] e, boolean c) { Reg r = pick(e, c); EMPTY.array = e; }
                static void inCallee(Object[] e, boolean c) { Reg r = stored(e, c); r.array[0] = null; }
                static void twice(Object[] e, boolean c) { Reg r = EMPTY; if (c) { r.next = new Reg(e); } r.array[0] = null; }
                static void loop(Object[] e, int n) { Reg p = null; for (int i = 0; i < n; i++) { Reg r = pick(e, i > 1); r.next = p; p = r; } }
                static final ThreadLocal<Ctx> current = new ThreadLocal<>();
                static class Ctx { java.util.Map<String, Object> map; Object last; Ctx with(Object o) { last = o; return this; } }
                static Ctx getCurrent() { return current.get(); }
                static void chainedPut(Object v) { getCurrent().map.put("a", v); }
                static void chainedDirect(Object v) { current.get().map.put("a", v); }
                static void chainedWith(Object v) { Ctx c = getCurrent().with(v); c.last = null; }
                static void chainedElement(Object v, Object[] e, boolean c) { pick(e, c).array[0] = v; }
                static void inTry(Object[] e, boolean c) { try { if (c) { Reg r = pick(e, c); r.array[0] = null; } } finally { EMPTY.next = null; } }
                static void inArrow(Object[] e, int k) { switch (k) { case 1 -> { Reg r = pick(e, true); r.array[0] = null; } default -> { } } }
                static void through(Object[] e) { Reg r = self(EMPTY, e); r.array[0] = null; }
            }
            """;

    private String links(String pkg, boolean on) {
        AlternativeEnds.enabled = on;
        TypeInfo X = javaInspector.parse(pkg + ".X", INPUT.replace("PACKAGE", pkg));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        LinkComputerImpl linkComputer = new LinkComputerImpl(javaInspector);
        return X.methods().stream().map(m -> m.name() + " " + linkComputer.doMethod(m).ofParameters() + "\n")
                .collect(Collectors.joining());
    }

    @DisplayName("without it, e is linked to EMPTY in read, read2, write and inTry too")
    @Test
    public void off() {
        assertEquals("""
                pick [-, -]
                stored [0:e→X.EMPTY.array,0:e.§m≡X.EMPTY.array.§m, -]
                self [0:r.array←1:e,0:r.array.§m≡1:e.§m, 1:e→0:r.array,1:e.§m≡0:r.array.§m]
                read [0:e→X.EMPTY.array, -]
                read2 [0:e→X.EMPTY.array, -]
                write [0:e→X.EMPTY.array,0:e∋2:x,0:e[0]≤X.EMPTY,0:e[0]←2:x, -, 2:x≤X.EMPTY,2:x∈X.EMPTY.array,2:x∈0:e,2:x→0:e[0]]
                local [0:e→X.EMPTY.array,0:e∋2:x,0:e[0]≤X.EMPTY,0:e[0]←2:x,0:e.§m≡X.EMPTY.array.§m, -, 2:x≤X.EMPTY,2:x∈0:e,2:x→0:e[0]]
                next [0:e→X.EMPTY.array, -, -]
                later [0:e→X.EMPTY.array,0:e.§m≡X.EMPTY.array.§m, -]
                inCallee [0:e∋$_ce1,0:e→X.EMPTY.array,0:e[0]←$_ce1,0:e[0]≤X.EMPTY,0:e.§m≡X.EMPTY.array.§m, -]
                twice [0:e→X.EMPTY.next.array, -]
                loop [0:e→X.EMPTY.array, -]
                getCurrent []
                chainedPut [0:v≤X.current.§t]
                chainedDirect [0:v≤X.current.§t]
                chainedWith [0:v→X.current.§t.last]
                chainedElement [0:v≤X.EMPTY,0:v∈X.EMPTY.array,0:v∈1:e,0:v→1:e[0], 1:e→X.EMPTY.array,1:e∋0:v,1:e[0]≤X.EMPTY,1:e[0]←0:v, -]
                inTry [0:e∋$_ce1,0:e→X.EMPTY.array,0:e[0]←$_ce1,0:e[0]≤X.EMPTY,0:e[0]∈X.EMPTY.array,0:e∋X.EMPTY.array[0],0:e.§m≡X.EMPTY.array.§m, -]
                inArrow [0:e∋$_ce2,0:e→X.EMPTY.array,0:e[0]←$_ce2,0:e[0]≤X.EMPTY,0:e[0]∈X.EMPTY.array, -]
                through [0:e∋$_ce1,0:e→X.EMPTY.array,0:e[0]←$_ce1,0:e[0]≤X.EMPTY,0:e[0]→X.EMPTY.array[0],0:e.§m≡X.EMPTY.array.§m]
                """, links("a.b", false));
    }

    // local: a value made in the method itself is no result of a call, not covered.
    // next to loop, later, inCallee, through: an execution makes the link: r new and q EMPTY; EMPTY itself gets e; the object
    // of an earlier round. chained..: v is stored in what the first call returns, no alternative to it (fernflower's
    // DecompilerContext.setProperty)
    @DisplayName("e is linked to EMPTY only where an execution stores it there")
    @Test
    public void on() {
        assertEquals("""
                pick [-, -]
                stored [0:e→X.EMPTY.array,0:e.§m≡X.EMPTY.array.§m, -]
                self [0:r.array←1:e,0:r.array.§m≡1:e.§m, 1:e→0:r.array,1:e.§m≡0:r.array.§m]
                read [-, -]
                read2 [-, -]
                write [0:e∋2:x,0:e[0]←2:x, -, 2:x≤X.EMPTY,2:x∈X.EMPTY.array,2:x∈0:e,2:x→0:e[0]]
                local [0:e→X.EMPTY.array,0:e∋2:x,0:e[0]≤X.EMPTY,0:e[0]←2:x,0:e.§m≡X.EMPTY.array.§m, -, 2:x≤X.EMPTY,2:x∈0:e,2:x→0:e[0]]
                next [0:e→X.EMPTY.array, -, -]
                later [0:e→X.EMPTY.array,0:e.§m≡X.EMPTY.array.§m, -]
                inCallee [0:e∋$_ce1,0:e→X.EMPTY.array,0:e[0]←$_ce1,0:e[0]≤X.EMPTY,0:e.§m≡X.EMPTY.array.§m, -]
                twice [0:e→X.EMPTY.next.array, -]
                loop [0:e→X.EMPTY.array, -]
                getCurrent []
                chainedPut [0:v≤X.current.§t]
                chainedDirect [0:v≤X.current.§t]
                chainedWith [0:v→X.current.§t.last]
                chainedElement [0:v≤X.EMPTY,0:v∈X.EMPTY.array,0:v∈1:e,0:v→1:e[0], 1:e∋0:v,1:e[0]←0:v, -]
                inTry [0:e∋$_ce1,0:e[0]←$_ce1, -]
                inArrow [0:e∋$_ce2,0:e[0]←$_ce2, -]
                through [0:e∋$_ce1,0:e→X.EMPTY.array,0:e[0]←$_ce1,0:e[0]≤X.EMPTY,0:e[0]→X.EMPTY.array[0],0:e.§m≡X.EMPTY.array.§m]
                """, links("a.c", true));
    }
}
