package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * CodeLaser/maddi-mod#331, opt-out NOITERATORCONTENT: an Iterable that is a lambda, a method reference or an anonymous class holds what
 * its iterator() gives out. {@link TestWrappedContent} has the named class.
 */
public class TestIteratorContent extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package PACKAGE;
            import java.util.*;
            class X {
                static class F<V> { int i; }
                static void all(Iterable<? extends F<?>> fs) { }
                static <E> Iterable<E> anonymous(Iterable<E> it) {
                    return new Iterable<E>() { public Iterator<E> iterator() { return it.iterator(); } };
                }
                static <E> Iterable<E> field(Iterable<E> i0) {
                    return new Iterable<E>() { final Iterable<E> it = i0; public Iterator<E> iterator() { return it.iterator(); } };
                }
                static <E> Iterable<E> lambda(Iterable<E> it) { return () -> it.iterator(); }
                static <E> Iterable<E> reference(Iterable<E> it) { return it::iterator; }
                static <E> Iterable<E> own(Iterable<E> it) {
                    return () -> { List<E> none = new ArrayList<>(); return none.iterator(); };
                }
                static <V> void nested(F<V> a) { all(anonymous(List.of(a))); }
                static <V> void nestedLambda(F<V> a) { all(lambda(List.of(a))); }
                static <V> void inline(F<V> a) {
                    List<F<V>> l = List.of(a);
                    Iterable<F<V>> n = new Iterable<F<V>>() { public Iterator<F<V>> iterator() { return l.iterator(); } };
                    all(n);
                }
                static <V> void inlineLambda(F<V> a) {
                    List<F<V>> l = List.of(a);
                    Iterable<F<V>> n = () -> l.iterator();
                    all(n);
                }
            }
            """;

    private final boolean before = ExpressionVisitor.ITERATOR_CONTENT;

    @AfterEach
    public void reset() {
        ExpressionVisitor.ITERATOR_CONTENT = before;
    }

    private String links(String pkg, boolean on) {
        ExpressionVisitor.ITERATOR_CONTENT = on;
        TypeInfo X = javaInspector.parse(pkg + ".X", INPUT.replace("PACKAGE", pkg));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        LinkComputerImpl linkComputer = new LinkComputerImpl(javaInspector,
                new LinkComputer.Options.Builder().setRecurse(true).setTrackObjectCreations(true).build());
        StringBuilder sb = new StringBuilder();
        for (String name : new String[]{"anonymous", "field", "lambda", "reference", "own"}) {
            sb.append(name).append(" ").append(linkComputer.doMethod(X.findUniqueMethod(name, 1)).ofReturnValue()).append("\n");
        }
        // what the argument of 'all' holds
        for (String name : new String[]{"nested", "nestedLambda"}) {
            MethodInfo method = X.findUniqueMethod(name, 1);
            linkComputer.doMethod(method);
            MethodCall all = (MethodCall) method.methodBody().lastStatement().expression();
            sb.append(name).append(" ").append(all.analysis().getOrNull(LinkComputerImpl.LINKED_VARIABLES_ARGUMENTS,
                    LinkComputerImpl.ListOfLinksImpl.class).list()).append("\n");
        }
        // written in the method: the content is that of our local
        for (String name : new String[]{"inline", "inlineLambda"}) {
            MethodInfo method = X.findUniqueMethod(name, 1);
            linkComputer.doMethod(method);
            sb.append(name).append(" ").append(VariableDataImpl.of(method.methodBody().statements().get(1)).variableInfo("n")
                    .linkedVariables()).append("\n");
        }
        return sb.toString().replaceAll("\\$__(rv|c)\\d+", "\\$__$1");
    }

    @Test
    public void on() {
        assertEquals("""
                anonymous anonymous≻0:it.§ts,anonymous.§m≡0:it.§m,anonymous.§ts⊇0:it.§ts
                field field≻0:i0.§ts,field.§m≡0:i0.§m,field.§ts⊇0:i0.§ts
                lambda lambda≻0:it.§ts,lambda.§ts⊇0:it.§ts
                reference reference≻0:it.§ts,reference.§ts⊇0:it.§ts
                own own←Λ$_fi0
                nested [$__rv≥0:a,$__rv.§ts∋0:a]
                nestedLambda [$__rv≥0:a,$__rv.§ts∋0:a]
                inline n.§m≡l.§m,n.§ts∋0:a,n.§ts⊇l.§es,n≻l.§es
                inlineLambda n.§ts∋0:a,n.§ts⊇l.§es,n≻l.§es
                """, links("a.b", true));
    }

    @Test
    public void off() {
        assertEquals("""
                anonymous anonymous←iterator,anonymous.§m☷0:it.§m,anonymous.§m☷iterator.§m,anonymous.§ts⊆0:it.§ts,anonymous.§ts←iterator.§es
                field field←iterator,field.§m☷this.it.§m,field.§m☷iterator.§m,field.§ts⊆this.it.§ts,field.§ts←iterator.§es
                lambda lambda←Λ$_fi0
                reference reference←Λ$_fi0
                own own←Λ$_fi0
                nested [$__rv←iterator,$__rv.§m☷iterator.§m,$__rv.§ts←iterator.§es]
                nestedLambda [$__rv←Λ$_fi0]
                inline -
                inlineLambda n←Λ$_fi1
                """, links("a.c", false));
    }
}
