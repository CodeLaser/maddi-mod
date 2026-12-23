package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.impl.linkgraph.LinkGraph;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/** CodeLaser/maddi-mod#290: a variable assigned a call result that links to nothing lets go of its old value. */
public class TestOldValue extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            import java.util.Objects;
            class X {
                record P(int x) { P plus(int d) { return new P(x + d); } }
                static class N { int i; N next; static N make(int d) { return new N(); } N self() { return this; } }
                static <T> T id(T t) { return t; }
                // the old value is gone
                static P recPlus(P s) { P y = s; y = y.plus(1); return y; }
                static P recPlusZ(P s) { P y = s; P z = y.plus(1); return z; }
                static N mutMake(N s) { N y = s; y = N.make(1); return y; }
                static N mutNew(N s) { N y = s; y = new N(); return y; }
                static N mutNull(N s) { N y = s; y = null; return y; }
                static N aliasKeeps(N s) { N y = s; N z = y; y = N.make(1); return z; }
                static N aliasGone(N s) { N y = s; N z = y; z = N.make(1); return z; }
                static void writeAfter(N s) { N y = s; y = N.make(1); y.i = 3; }
                static void writeBefore(N s) { N y = s; y.i = 3; y = N.make(1); }
                static List<N> copy(List<N> s) { List<N> y = s; y = new ArrayList<>(y); return y; }
                static N[] array(N[] s) { N[] y = s; y = new N[3]; return y; }
                static N param(N s) { s = N.make(1); return s; }
                static N field(N h, N n) { h.next = n; h.next = N.make(1); return h.next; }
                static N element(N[] a, N n) { a[0] = n; a[0] = N.make(1); return a[0]; }
                // the old value stays
                static N self(N s) { N y = s; y = y.self(); return y; }
                static N ident(N s) { N y = s; y = id(y); return y; }
                static N cast(N s) { N y = s; y = (N) y; return y; }
                static N same(N s) { N y = s; y = y; return y; }
                static N nonNull(N s) { N y = s; y = Objects.requireNonNull(y); return y; }
                static N next(N s) { N y = s; y = y.next; return y; }
                static N ternary(N s, boolean c) { N y = s; y = c ? y : N.make(1); return y; }
                static N ternary2(N s, boolean c) { N y = s; y = c ? N.make(1) : y; return y; }
                static N swtch(N s, int c) { N y = s; y = switch (c) { case 1 -> N.make(1); default -> y; }; return y; }
                static N ifThen(N s, boolean c) { N y = s; if (c) { y = N.make(1); } return y; }
                static N loop(N s, int n) { N y = s; for (int i = 0; i < n; i++) { y = N.make(i); } return y; }
                static N whileCond(N s, int n) { N y = s; while (n > 0 && (y = N.make(n)) != null) { n--; } return y; }
                static N and(N s, boolean c) { N y = s; boolean b = c && (y = N.make(1)) != null; return y; }
                static N or(N s, boolean c) { N y = s; if (c || (y = N.make(1)) != null) { c = false; } return y; }
                static N ternaryAssign(N s, boolean c) { N y = s; N z = c ? (y = N.make(1)) : null; return y; }
                static N swtchAssign(N s, int c) { N y = s; N z = switch (c) { case 1 -> y = N.make(1); default -> null; }; return y; }
                static N andValue(N s, N t, boolean c) { N y = s; boolean b = c && (y = t) != null; return y; }
                static N ternaryValue(N s, N t, boolean c) { N y = s; N z = c ? (y = t) : null; return y; }
                static N tryCatch(N s) { N y = s; try { y = N.make(1); } catch (RuntimeException e) { } return y; }
                static N readFirst(N s) { N y = s; N[] h = { y, y = N.make(1) }; return h[0]; }
                // the same with a value that does link, or a new object: as a comparison
                static N aliasNew(N s) { N y = s; N z = y; y = new N(); return z; }
                static N aliasNull(N s) { N y = s; N z = y; y = null; return z; }
                static N aliasOther(N s, N t) { N y = s; N z = y; y = t; return z; }
                static N chainKeeps(N s) { N y = s; N z = y; N w = z; z = N.make(1); return w; }
                static N andNew(N s, boolean c) { N y = s; boolean b = c && (y = new N()) != null; return y; }
                static N ternaryNew(N s, boolean c) { N y = s; N z = c ? (y = new N()) : null; return y; }
                static N tryCatchNew(N s) { N y = s; try { y = new N(); } catch (RuntimeException e) { } return y; }
                static N tryCatchOther(N s, N t) { N y = s; try { y = t; } catch (RuntimeException e) { } return y; }
                static N tryCatchAfter(N s) { N y = s; try { y = N.make(1); y.i = 3; } catch (RuntimeException e) { y.i = 4; } return y; }
                static N chained(N s, N t) { N y = s; N z = t; y = z = N.make(1); return y; }
                static N chainedZ(N s, N t) { N y = s; N z = t; y = z = N.make(1); return z; }
                static N aliasWrite(N s) { N y = s; N z = y; y = N.make(1); z.i = 3; return y; }
                static P loopPlus(P s, int n) { P y = s; while (n-- > 0) { y = y.plus(1); } return y; }
                static P forPlus(P s, int n) { P y; for (y = s; n > 0; y = y.plus(1)) { n--; } return y; }
                static String stringAlias(String s) { String y = s; String z = y; y = y + "x"; return z; }
                static int intAlias(int s) { int y = s; int z = y; y++; return z; }
                static N paramAlias(N s) { N z = s; s = N.make(1); return z; }
                static void fin(N s) { N y = s; try { y = N.make(1); y.i = 3; } finally { y.i = 4; } }
                static N inTryLocal(N s) { try { N y = s; y = N.make(1); return y; } catch (RuntimeException e) { return null; } }
                static N twoReturns(N s, boolean c) { if (c) { return s; } return N.make(1); }
            }
            """;

    @DisplayName("a value that links to nothing ends the equality with the old one")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        boolean before = LinkGraph.DROP_ANY_OLD_VALUE;
        LinkGraph.DROP_ANY_OLD_VALUE = true;
        try {
            new LinkComputerImpl(javaInspector).doPrimaryType(X);
        } finally {
            LinkGraph.DROP_ANY_OLD_VALUE = before;
        }
        String summaries = X.methods().stream().map(m -> m.name() + " " + m.analysis()
                .getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS, MethodLinkedVariablesImpl.class))
                .collect(Collectors.joining("\n"));
        // twoReturns apart, a link to 's' where the old value is gone is wrong. An assignment that may not take effect
        // (tryCatch.., ternary.., and..) keeps the old value beside the new one, since #298
        assertEquals("""
                id [-] --> id←0:t
                recPlus [-] --> -
                recPlusZ [-] --> -
                mutMake [-] --> -
                mutNew [-] --> -
                mutNull [-] --> -
                aliasKeeps [-] --> aliasKeeps←0:s
                aliasGone [-] --> -
                writeAfter [-] --> -
                writeBefore [0:s*.i←$_ce0] --> -
                copy [-] --> copy.§es⊆0:s.§es,copy.§m←0:s.§m
                array [-] --> -
                param [-] --> -
                field [-, -] --> field←0:h*.next
                element [0:a*∋1:n, 1:n∈0:a*] --> element∈0:a*,element←0:a*[0]
                self [-] --> self←0:s
                ident [-] --> ident←0:s
                cast [-] --> cast←0:s
                same [-] --> same←0:s
                nonNull [-] --> nonNull←0:s
                next [-] --> next←0:s.next
                ternary [-, -] --> ternary←0:s
                ternary2 [-, -] --> ternary2←0:s
                swtch [-, -] --> swtch←0:s
                ifThen [-, -] --> ifThen←0:s
                loop [-, -] --> loop←0:s
                whileCond [-, -] --> whileCond←0:s
                and [-, -] --> and←0:s
                or [-, -] --> or←0:s
                ternaryAssign [-, -] --> ternaryAssign←$_ce1,ternaryAssign←0:s
                swtchAssign [-, -] --> swtchAssign←$_ce3,swtchAssign←0:s
                andValue [-, -, -] --> andValue←0:s,andValue←1:t
                ternaryValue [-, -, -] --> ternaryValue←$_ce0,ternaryValue←0:s,ternaryValue←1:t
                tryCatch [-] --> tryCatch←0:s
                readFirst [-] --> readFirst←0:s
                aliasNew [-] --> aliasNew←0:s
                aliasNull [-] --> aliasNull←0:s
                aliasOther [-, -] --> aliasOther←0:s
                chainKeeps [-] --> chainKeeps←0:s
                andNew [-, -] --> andNew←0:s
                ternaryNew [-, -] --> ternaryNew←$_ce1,ternaryNew←$_v,ternaryNew←0:s
                tryCatchNew [-] --> tryCatchNew←0:s
                tryCatchOther [-, -] --> tryCatchOther←0:s,tryCatchOther←1:t
                tryCatchAfter [0:s*.i←$_ce1,0:s*.i←$_ce2] --> tryCatchAfter.i←$_ce1,tryCatchAfter.i←$_ce2,tryCatchAfter.i←0:s*.i,tryCatchAfter←0:s*
                chained [-, -] --> -
                chainedZ [-, -] --> -
                aliasWrite [0:s*.i←$_ce1] --> -
                loopPlus [-, -] --> loopPlus←0:s
                forPlus [-, -] --> -
                stringAlias [-] --> stringAlias←0:s
                intAlias [-] --> intAlias←0:s
                paramAlias [-] --> paramAlias←0:s
                fin [0:s*.i←$_ce1,0:s*.i←$_ce2] --> -
                inTryLocal [-] --> inTryLocal←0:s,inTryLocal←$_ce1
                twoReturns [-, -] --> twoReturns←$_v,twoReturns←0:s\
                """, summaries);
    }
}
