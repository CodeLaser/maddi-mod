package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;

/** CodeLaser/maddi-mod#298: an assignment that may not take effect leaves the old value as a possibility. */
public class TestMaybeAssigned extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            class X {
                static class N { int i; N next; static N make() { return new N(); } void set() { i = 4; } }
                static N ternaryNew(N s, boolean c) { N y = s; N z = c ? (y = new N()) : null; return y; }
                static N ternaryValue(N s, N t, boolean c) { N y = s; N z = c ? (y = t) : null; return y; }
                static N ternaryOuter(N s, N t, boolean c) { N y = s; N z = s; z = c ? (y = t) : null; return z; }
                static N andNew(N s, boolean c) { N y = s; boolean b = c && (y = new N()) != null; return y; }
                static N andValue(N s, N t, boolean c) { N y = s; boolean b = c && (y = t) != null; return y; }
                static N firstOperand(N s, N t, boolean c) { N y = s; boolean b = (y = t) != null && c; return y; }
                static N condition(N s, N t) { N y = s; if ((y = t) != null) { return y; } return null; }
                static N ifLeaves(N s, N t, boolean c) { N y = s; if (c) { return null; } y = t; return y; }
                static void whileModifies(N s) { N y; while ((y = s.next) != null) { y.set(); } }
                static void rightOperand(N s) { N y; if (null != (y = s.next)) { y.set(); } }
                static void andModifies(N s, boolean c) { N y = null; if (c && (y = s) != null) { y.set(); } }
                static N nested(N s, N t, boolean b) { N y; N z; if (b) { if ((y = s.next) != null && (z = t.next) != null) { s.next = null; N r = y; return r; } } return null; }
                static void poll(java.util.PriorityQueue<N> q, java.util.Collection<N> c, int max) { N e; while (max > 0 && (e = q.poll()) != null) { c.add(e); } }
                static N switchValue(N s, N t, int c) { N y = s; N z = switch (c) { case 1 -> y = t; default -> null; }; return y; }
                static N tryNew(N s) { N y = s; try { y = new N(); } catch (RuntimeException e) { } return y; }
                static N tryValue(N s, N t) { N y = s; try { y = t; } catch (RuntimeException e) { } return y; }
                static N catchNew(N s) { N y = s; try { N.make(); } catch (RuntimeException e) { y = new N(); } return y; }
                static N catchValue(N s, N t) { N y = s; try { N.make(); } catch (RuntimeException e) { y = t; } return y; }
                static N catchLeaves(N s, N t) { N y = s; try { y = t; } catch (RuntimeException e) { return null; } return y; }
                static void catchModifies(N s) { N y = s; try { y = N.make(); } catch (RuntimeException e) { y.set(); } }
                static void catchModifies2(N s, N t) { N y = s; try { y = t; N.make(); } catch (RuntimeException e) { y.set(); } }
                static void tryModifies(N s) { N y = s; try { y = new N(); y.set(); } catch (RuntimeException e) { } }
                static void finallyModifies(N s) { N y = s; try { y = new N(); } finally { y.set(); } }
                static N finallyElse(N s, N t, N u) { N y = s; try { y = t; } finally { u.set(); } return y; }
                static N inBetween(N s, N t) { N y = s; try { y = t; y = new N(); } catch (RuntimeException e) { } return y; }
                N f;
                N field(N s, N t) { f = s; try { f = t; } catch (RuntimeException e) { } return f; }
            }
            """;

    @DisplayName("the old value stays")
    @Test
    public void test() {
        assertEquals("""
                ternaryNew [-, -] --> ternaryNew←$_ce1,ternaryNew←$_v,ternaryNew←0:s modified\s
                ternaryValue [-, -, -] --> ternaryValue←$_ce0,ternaryValue←0:s,ternaryValue←1:t modified\s
                ternaryOuter [-, -, -] --> ternaryOuter←$_ce0,ternaryOuter←0:s,ternaryOuter←1:t modified\s
                andNew [-, -] --> andNew←0:s modified\s
                andValue [-, -, -] --> andValue←0:s,andValue←1:t modified\s
                firstOperand [-, -, -] --> firstOperand←1:t modified\s
                condition [-, -] --> condition←$_ce1,condition←1:t modified\s
                ifLeaves [-, -, -] --> ifLeaves←$_ce0,ifLeaves←1:t modified\s
                whileModifies [-] --> - modified 0:s, s.next
                rightOperand [-] --> - modified 0:s, s.next
                andModifies [-, -] --> - modified 0:s
                nested [-, -, -] --> nested←$_ce3,nested←0:s*.next modified 0:s
                poll [0:q*.§es~1:c*.§es, 1:c*.§es~0:q*.§es, -] --> - modified 0:q, 1:c
                switchValue [-, -, -] --> switchValue←$_ce2,switchValue←0:s,switchValue←1:t modified\s
                tryNew [-] --> tryNew←0:s modified\s
                tryValue [-, -] --> tryValue←0:s,tryValue←1:t modified\s
                catchNew [-] --> catchNew←0:s modified\s
                catchValue [-, -] --> catchValue←0:s,catchValue←1:t modified\s
                catchLeaves [-, -] --> catchLeaves←$_ce0,catchLeaves←1:t modified\s
                catchModifies [-] --> - modified 0:s
                catchModifies2 [-, -] --> - modified 0:s, 1:t
                tryModifies [-] --> - modified\s
                finallyModifies [-] --> - modified 0:s
                finallyElse [-, -, -] --> finallyElse←1:t modified 2:u
                inBetween [-, -] --> inBetween←0:s modified\s
                field [0:s→this*.f, 1:t→this*.f] --> field←this*.f,field←0:s,field←1:t modified this\
                """, links(true));
    }

    private String links(boolean maybeAssigned) {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        boolean before = LinkComputerImpl.SourceMethodComputer.MAYBE_ASSIGNED;
        LinkComputerImpl.SourceMethodComputer.MAYBE_ASSIGNED = maybeAssigned;
        boolean operand = ExpressionVisitor.ASSIGNED_OPERAND;
        ExpressionVisitor.ASSIGNED_OPERAND = maybeAssigned;
        try {
            new LinkComputerImpl(javaInspector).doPrimaryType(X);
        } finally {
            LinkComputerImpl.SourceMethodComputer.MAYBE_ASSIGNED = before;
            ExpressionVisitor.ASSIGNED_OPERAND = operand;
        }
        return X.methods().stream().map(m -> {
            MethodLinkedVariables mlv = m.analysis()
                    .getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS, MethodLinkedVariablesImpl.class);
            return m.name() + " " + mlv + " modified " + mlv.sortedModifiedString().replaceAll("a\\.b\\.X\\.\\w+\\([^)]*\\):", "");
        }).collect(Collectors.joining("\n"));
    }

    @DisplayName("without it, the old value is lost")
    @Test
    public void without() {
        assertEquals("""
                ternaryNew [-, -] --> - modified\s
                ternaryValue [-, -, -] --> ternaryValue←$_ce0,ternaryValue←1:t modified\s
                ternaryOuter [-, -, -] --> ternaryOuter←$_ce0,ternaryOuter←1:t modified\s
                andNew [-, -] --> andNew←0:s modified\s
                andValue [-, -, -] --> andValue←0:s modified\s
                firstOperand [-, -, -] --> firstOperand←0:s modified\s
                condition [-, -] --> condition←$_ce1,condition←0:s modified\s
                ifLeaves [-, -, -] --> ifLeaves←$_ce0,ifLeaves←1:t modified\s
                whileModifies [-] --> - modified\s
                rightOperand [-] --> - modified\s
                andModifies [-, -] --> - modified\s
                nested [0:s*.next←$_ce2, -, -] --> - modified 0:s
                poll [-, -, -] --> - modified 0:q, 1:c
                switchValue [-, -, -] --> switchValue←$_ce2,switchValue←0:s modified\s
                tryNew [-] --> - modified\s
                tryValue [-, -] --> tryValue←1:t modified\s
                catchNew [-] --> - modified\s
                catchValue [-, -] --> catchValue←1:t modified\s
                catchLeaves [-, -] --> catchLeaves←$_ce0,catchLeaves←1:t modified\s
                catchModifies [-] --> - modified 0:s
                catchModifies2 [-, -] --> - modified 1:t
                tryModifies [-] --> - modified\s
                finallyModifies [-] --> - modified\s
                finallyElse [-, -, -] --> finallyElse←1:t modified 2:u
                inBetween [-, -] --> - modified\s
                field [-, 1:t→this*.f] --> field←this*.f modified this\
                """, links(false));
    }
}
