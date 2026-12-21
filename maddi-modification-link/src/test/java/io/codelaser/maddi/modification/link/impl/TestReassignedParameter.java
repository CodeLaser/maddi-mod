package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.ParameterLocals;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/**
 * A parameter reassigned in the body holds another object afterwards: what happens to that object is not about the
 * caller's (CodeLaser/maddi-mod#9). '0:list' stands for the caller's object only.
 */
public class TestReassignedParameter extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            class X {
                interface Broker { }
                static final class Wrap implements Broker { final Broker b; Wrap(Broker b) { this.b = b; } }
                boolean flag, other;
                static void fill(List<String> list, String s) {
                    list = new ArrayList<>(list);
                    list.add(s);
                }
                static List<String> replace(List<String> list, String s) {
                    list.add(s);
                    list = new ArrayList<>();
                    list.add("x");
                    return list;
                }
                Broker add(Broker broker) {
                    if (flag) { broker = new Wrap(broker); }
                    if (other) { broker = new Wrap(broker); }
                    return broker;
                }
            }
            """;

    private TypeInfo X;

    private void analyze() {
        if (X != null) return;
        X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        new LinkComputerImpl(javaInspector).doPrimaryType(X);
    }

    private String links(String name, int n) {
        assumeTrue(ParameterLocals.ON);
        analyze();
        MethodInfo mi = X.findUniqueMethod(name, n);
        return mi.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS, MethodLinkedVariablesImpl.class)
                .toString();
    }

    @Test
    public void fill() {
        String s = links("fill", 2);
        // the copy is modified, not the caller's list. ('0:list.§es∋1:s' remains: the copy shares the elements of the
        // list, and '~' then '∋' is composed into '∋', also with an explicit local; #279)
        assertFalse(s.contains("0:list*"), s);
    }

    @Test
    public void replace() {
        String s = links("replace", 2);
        assertTrue(s.contains("0:list*"), s);              // add(s) before the reassignment
        assertFalse(s.contains("replace←0:list"), s);       // the result is the new list
        assertFalse(s.contains("0:list*.§es∋$_ce"), s);     // "x" went into the new list
    }

    @Test
    public void add() {
        String s = links("add", 1);
        assertTrue(s.contains("add←0:broker"), s);          // neither condition holds
        // after one wrap the caller's broker is add.b, after two add.b.b; never add.b's own field b equal to broker.b
        assertFalse(s.contains("add.b.§m≡0:broker.b.§m"), s);
    }
}
