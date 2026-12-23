package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * CodeLaser/maddi-mod#306: an abstract method whose parameter has a type parameter as its type, and is returned by an
 * implementation (guava's {@code Interner.intern}).
 */
public class TestGenericReturned extends CommonTest {

    private final boolean before = ImplementationReturns.typeParameters;

    @AfterEach
    public void reset() {
        ImplementationReturns.typeParameters = before;
    }

    private static void independent(TypeInfo X, String method, int level) {
        X.findSubType("A").findUniqueMethod(method, 1).parameters().getFirst().analysis().set(
                PropertyImpl.INDEPENDENT_PARAMETER, new ValueImpl.IndependentImpl(level, Map.of(-1, 0), List.of()));
    }

    private String links(String pkg, boolean on) {
        ImplementationReturns.typeParameters = on;
        TypeInfo X = javaInspector.parse(pkg + ".X", """
                package PACKAGE;
                class X {
                    static class N { N next; int i; }
                    static abstract class A<T> {
                        abstract T same(T t);
                        abstract T kept(T t);
                        abstract T other(T t);
                        abstract <U> U generic(U u, T t);
                        T call(T t) { return same(t); }
                    }
                    static class B<T> extends A<T> {
                        T mine;
                        T same(T t) { return t; }
                        T kept(T t) { mine = t; return t; }
                        T other(T t) { return mine; }
                        <U> U generic(U u, T t) { return u; }
                    }
                    static class C extends A<N> {
                        N same(N n) { return n; }
                        N kept(N n) { return n; }
                        N other(N n) { return n.next; }
                        <U> U generic(U u, N n) { return null; }
                    }
                    static void modify(A<N> a, N n) { N m = a.same(n); m.i = 3; }
                    static void modifyOther(A<N> a, N n) { N m = a.other(n); m.i = 3; }
                }
                """.replace("PACKAGE", pkg));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        // what the analyzer computes from the implementations: t is only returned, or its content is kept as well
        independent(X, "same", 2);
        independent(X, "kept", 1);
        LinkComputerImpl linkComputer = new LinkComputerImpl(javaInspector);
        // the implementations first, then the abstract methods, then their callers: a verdict once written stays
        Stream.concat(Stream.of("B", "C").flatMap(n -> X.findSubType(n).methods().stream()),
                        X.findSubType("A").methods().stream().filter(MethodInfo::isAbstract))
                .forEach(m -> m.analysis().overwrite(MethodLinkedVariablesImpl.METHOD_LINKS, linkComputer.doMethod(m)));
        TypeInfo A = X.findSubType("A");
        String ofA = A.methods().stream().filter(m -> !m.isConstructor())
                .map(m -> m.name() + " " + linkComputer.doMethod(m).ofReturnValue() + "\n").collect(Collectors.joining());
        String modified = X.methods().stream().filter(MethodInfo::isStatic)
                .map(m -> m.name() + " " + ((MethodLinkedVariablesImpl) linkComputer.doMethod(m)).modified().stream()
                        .map(v -> v.simpleName()).sorted().toList() + "\n").collect(Collectors.joining());
        return ofA + modified;
    }

    @DisplayName("the parameter that is returned as is")
    @Test
    public void on() {
        assertEquals("""
                same same←this.§t,same←0:t
                kept kept←this.§t
                other other←this.§t
                generic generic←0:u
                call call←0:t,call←this.§t
                modify [a, n]
                modifyOther [a, n]
                """, links("a.b", true));
    }

    @DisplayName("without it, no link to the parameter")
    @Test
    public void off() {
        assertEquals("""
                same same←this.§t
                kept kept←this.§t
                other other←this.§t
                generic -
                call call←this.§t
                modify [a]
                modifyOther [a, n]
                """, links("a.c", false));
    }
}
