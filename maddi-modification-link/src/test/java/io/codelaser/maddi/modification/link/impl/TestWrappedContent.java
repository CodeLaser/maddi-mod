package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * CodeLaser/maddi-mod#331: an object that wraps a container holds what the container holds, and an argument that is itself a
 * call keeps what is known of that call's arguments.
 */
public class TestWrappedContent extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package PACKAGE;
            import java.util.*;
            class X {
                static class F<V> { int i; }
                static class Named<E> implements Iterable<E> {
                    final Iterable<E> it; final List<String> labels = new ArrayList<>();
                    Named(Iterable<E> it) { this.it = it; }
                    public Iterator<E> iterator() { return it.iterator(); }
                }
                record Two<E>(List<E> list, Set<E> set) { }
                static <E> Two<E> two(List<E> list, Set<E> set) { return new Two<>(list, set); }
                static void all(Iterable<? extends F<?>> fs) { }
                static <E> Iterable<E> named(Iterable<E> it) { return new Named<>(it); }
                static <V> void direct(F<V> a) { all(List.of(a)); }
                static <V> void nested(F<V> a) { all(named(List.of(a))); }
                static <V> void created(F<V> a) { all(new Named<>(List.of(a))); }
            }
            """;

    private final boolean wrapped = ContentOfFields.wrapped;
    private final boolean nested = ExpressionVisitor.NESTED_ARGUMENTS;

    @AfterEach
    public void reset() {
        ContentOfFields.wrapped = wrapped;
        ExpressionVisitor.NESTED_ARGUMENTS = nested;
    }

    private String links(String pkg, boolean wrappedOn, boolean nestedOn) {
        ContentOfFields.wrapped = wrappedOn;
        ExpressionVisitor.NESTED_ARGUMENTS = nestedOn;
        TypeInfo X = javaInspector.parse(pkg + ".X", INPUT.replace("PACKAGE", pkg));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        LinkComputerImpl linkComputer = new LinkComputerImpl(javaInspector,
                new LinkComputer.Options.Builder().setRecurse(true).setTrackObjectCreations(true).build());
        StringBuilder sb = new StringBuilder("named " + linkComputer.doMethod(X.findUniqueMethod("named", 1)).ofReturnValue());
        for (String name : new String[]{"direct", "nested", "created"}) {
            MethodInfo method = X.findUniqueMethod(name, 1);
            linkComputer.doMethod(method);
            MethodCall all = (MethodCall) method.methodBody().statements().getFirst().expression();
            sb.append("\n").append(name).append(" ").append(all.analysis().getOrNull(LinkComputerImpl.LINKED_VARIABLES_ARGUMENTS,
                    LinkComputerImpl.ListOfLinksImpl.class).list());
        }
        // the numbers of positions and intermediate values
        return sb.toString().replaceAll("oc:[0-9|:-]+", "oc").replaceAll("\\$__(rv|c)\\d+", "\\$__$1");
    }

    @DisplayName("the content of the wrapper includes that of the wrapped, and reaches the outer call")
    @Test
    public void both() {
        assertEquals("""
                named named←oc,named.it←Λ0:it,named.§ts⊇0:it.§ts,named.it.§ts←0:it.§ts
                direct [$__rv.§es∋0:a]
                nested [$__rv←oc,$__rv.§ts∋0:a,$__rv.it.§ts∋0:a]
                created [$__c.§es∋0:a]""", links("a.b", true, true));
    }

    @DisplayName("a record of two containers: no elements in common")
    @Test
    public void two() {
        ContentOfFields.wrapped = true;
        TypeInfo X = javaInspector.parse("a.e.X", INPUT.replace("PACKAGE", "a.e"));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        String links = new LinkComputerImpl(javaInspector).doMethod(X.findUniqueMethod("two", 2)).toString();
        assertFalse(links.contains("∩"), links);
        assertFalse(links.contains("⊇"), links);
    }

    @DisplayName("only the wrapper: the outer call does not see it")
    @Test
    public void wrapperOnly() {
        assertEquals("""
                named named←oc,named.it←Λ0:it,named.§ts⊇0:it.§ts,named.it.§ts←0:it.§ts
                direct [$__rv.§es∋0:a]
                nested [$__rv←oc]
                created [-]""", links("a.c", true, false));
    }

    @DisplayName("neither")
    @Test
    public void neither() {
        assertEquals("""
                named named←oc,named.it←Λ0:it
                direct [$__rv.§es∋0:a]
                nested [$__rv←oc]
                created [-]""", links("a.d", false, false));
    }
}
