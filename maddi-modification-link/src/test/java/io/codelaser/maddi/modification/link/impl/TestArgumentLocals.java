package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * CodeLaser/maddi-mod#347, opt out with NOARGUMENTLOCALS: the links of an argument name the content of a local that it was made from.
 */
public class TestArgumentLocals extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package PACKAGE;
            import java.util.*;
            class X {
                static class F { int i; }
                static void all(Iterable<? extends F> fs) { }
                static <T> Iterable<T> named(Iterable<T> it) { return () -> it.iterator(); }
                static void parameter(List<F> a) { all(new ArrayList<>(a)); }
                static void copy(F a) { List<F> l = List.of(a); all(new ArrayList<>(l)); }
                static void wrapper(F a) { List<F> l = List.of(a); all(named(l)); }
                static void both(F a) { List<F> l = List.of(a); all(named(new ArrayList<>(l))); }
                static void nested(List<List<F>> ls) { all(new ArrayList<>(ls.get(0))); }
                static void nestedSize(List<List<F>> ls) { all(new ArrayList<>(ls.get(0).size())); }
                static void size(F a) { List<F> l = List.of(a); all(new ArrayList<>(l.size())); }
                static void itself(F a) { List<F> l = List.of(a); all(l); }
            }
            """;

    private final boolean before = ExpressionVisitor.ARGUMENT_LOCALS;

    @AfterEach
    public void reset() {
        ExpressionVisitor.ARGUMENT_LOCALS = before;
    }

    private String links(String pkg, boolean on) {
        ExpressionVisitor.ARGUMENT_LOCALS = on;
        TypeInfo X = javaInspector.parse(pkg + ".X", INPUT.replace("PACKAGE", pkg));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        LinkComputerImpl linkComputer = new LinkComputerImpl(javaInspector,
                new LinkComputer.Options.Builder().setRecurse(true).setTrackObjectCreations(true).build());
        StringBuilder sb = new StringBuilder();
        for (String name : new String[]{"parameter", "copy", "wrapper", "both", "nested", "nestedSize", "size", "itself"}) {
            MethodInfo method = X.findUniqueMethod(name, 1);
            linkComputer.doMethod(method);
            MethodCall all = (MethodCall) method.methodBody().lastStatement().expression();
            sb.append(name).append(" ").append(all.analysis().getOrNull(LinkComputerImpl.LINKED_VARIABLES_ARGUMENTS,
                    LinkComputerImpl.ListOfLinksImpl.class).list()).append("\n");
        }
        return sb.toString().replaceAll("\\$__(rv|c)\\d+", "\\$__$1");
    }

    @Test
    public void on() {
        assertEquals("""
                parameter [$__c.§es⊆0:a.§es]
                copy [$__c.§es⊆l.§es]
                wrapper [$__rv≻l.§es,$__rv.§ts⊇l.§es]
                both [$__rv∩l.§es,$__rv.§ts~l.§es]
                nested [$__c.§es≤0:ls.§ess]
                nestedSize [-]
                size [-]
                itself [-]
                """, links("a.b", true));
    }

    @Test
    public void off() {
        assertEquals("""
                parameter [$__c.§es⊆0:a.§es]
                copy [-]
                wrapper [-]
                both [-]
                nested [-]
                nestedSize [-]
                size [-]
                itself [-]
                """, links("a.c", false));
    }
}
