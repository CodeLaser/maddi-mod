package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An arm of a switch expression that is itself an expression: what is known of its value holds for the value of the switch, as for
 * the arms of {@code c ? a : b}.
 */
public class TestSwitchArmLinks extends CommonTest {

    @Language("java")
    private static final String INPUT = """
                package PACKAGE;
                import java.util.*;
                class X {
                    enum E { A, B, C }
                    static List<String> f(List<String> in) { return new ArrayList<>(in); }
                    static List<String> two(E e, List<String> l) { return switch (e) { case A -> l; default -> f(l); }; }
                    static List<String> twoThrow(E e, List<String> l) { return switch (e) { case A -> throw new IllegalStateException(); default -> f(l); }; }
                    static List<String> twoThrowAfter(E e, List<String> l) { return switch (e) { case A -> f(l); default -> throw new IllegalStateException(); }; }
                    static List<String> twoYield(E e, List<String> l) { return switch (e) { case A -> { yield f(l); } default -> f(l); }; }
                    static List<String> plainThrow(E e, List<String> l) { return switch (e) { case A -> l; default -> throw new IllegalStateException(); }; }
                    static List<String> noThrow(E e, List<String> l) { List<String> k = f(l); return switch (e) { case A -> k; case B -> f(k); default -> l; }; }
                    static List<String> peer(E e, List<String> l) { List<String> k = f(l); return switch (e) { case A -> throw new IllegalStateException(k.toString()); default -> f(k); }; }
                    static List<String> peerIf(E e, List<String> l) { List<String> k = f(l); if (e == E.A) throw new IllegalStateException(k.toString()); return f(k); }
                    static List<String> toLocal(E e, List<String> l) { List<String> r = switch (e) { case A -> null; default -> f(l); }; return r; }
                    record R(List<String> a, String s) { }
                    static R ofFields(E e, List<String> l) { return switch (e) { case A -> new R(l, "x"); default -> null; }; }
                    static int num(E e, List<String> l) { return switch (e) { case A -> l.size(); default -> 0; }; }
                    static List<String> cond(boolean e, List<String> l) { return e ? l : f(l); }
                }
                """;

    private final boolean before = ExpressionVisitor.switchArmLinks;

    @AfterEach
    public void reset() {
        ExpressionVisitor.switchArmLinks = before;
    }

    private String summaries(String pkg, boolean on) {
        ExpressionVisitor.switchArmLinks = on;
        TypeInfo X = javaInspector.parse(pkg + ".X", INPUT.replace("PACKAGE", pkg));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        LinkComputer linkComputer = new LinkComputerImpl(javaInspector);
        return X.methods().stream().map(m -> m.name() + " " + linkComputer.doMethod(m) + "\n").collect(Collectors.joining());
    }

    @DisplayName("the arm's own links")
    @Test
    public void on() {
        assertEquals("""
                f [-] --> f.§es⊆0:in.§es,f.§m←0:in.§m
                two [-, -] --> two←1:l,two.§es←1:l.§es,two.§m≡1:l.§m,two.§m←1:l.§m
                twoThrow [-, -] --> twoThrow.§es⊆1:l.§es,twoThrow.§m←1:l.§m
                twoThrowAfter [-, -] --> twoThrowAfter.§es⊆1:l.§es,twoThrowAfter.§m←1:l.§m
                twoYield [-, -] --> twoYield.§es⊆1:l.§es,twoYield.§m←1:l.§m
                plainThrow [-, -] --> plainThrow←1:l*
                noThrow [-, -] --> noThrow←1:l,noThrow.§es←1:l.§es,noThrow.§m≡1:l.§m,noThrow.§m←1:l.§m
                peer [-, -] --> peer.§es⊆1:l.§es,peer.§m←1:l.§m
                peerIf [-, -] --> peerIf.§es⊆1:l.§es,peerIf.§m←1:l.§m
                toLocal [-, -] --> toLocal←$_ce1,toLocal.§es≺$_ce1,toLocal.§es⊆1:l.§es,toLocal.§m←1:l.§m
                ofFields [-, -] --> ofFields.a≺$_ce3,ofFields.a←1:l,ofFields.s←$_ce2,ofFields.s≺$_ce3,ofFields←$_ce3,ofFields.a.§m≡1:l.§m
                num [-, -] --> -
                cond [-, -] --> cond←1:l,cond.§es←1:l.§es,cond.§m≡1:l.§m,cond.§m←1:l.§m
                """, summaries("a.b", true));
    }

    @DisplayName("without them, only that the value is the arm's")
    @Test
    public void off() {
        assertEquals("""
                f [-] --> f.§es⊆0:in.§es,f.§m←0:in.§m
                two [-, -] --> two←1:l
                twoThrow [-, -] --> -
                twoThrowAfter [-, -] --> -
                twoYield [-, -] --> twoYield.§es⊆1:l.§es,twoYield.§m←1:l.§m
                plainThrow [-, -] --> plainThrow←1:l*
                noThrow [-, -] --> noThrow←1:l,noThrow.§es←1:l.§es,noThrow.§m≡1:l.§m
                peer [-, -] --> -
                peerIf [-, -] --> peerIf.§es⊆1:l.§es,peerIf.§m←1:l.§m
                toLocal [-, -] --> -
                ofFields [-, -] --> -
                num [-, -] --> -
                cond [-, -] --> cond←1:l,cond.§es←1:l.§es,cond.§m≡1:l.§m,cond.§m←1:l.§m
                """, summaries("a.c", false));
    }
}
