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

    private static void independent(TypeInfo X, String type, String method, int level) {
        X.findSubType(type).findUniqueMethod(method, 1).parameters().getFirst().analysis().overwrite(
                PropertyImpl.INDEPENDENT_PARAMETER, new ValueImpl.IndependentImpl(level, Map.of(-1, 0), List.of()));
    }

    private static void store(LinkComputerImpl linkComputer, TypeInfo X, boolean implementations, String... types) {
        Stream.of(types).flatMap(n -> X.findSubType(n).methods().stream())
                .filter(m -> implementations || m.isAbstract())
                .forEach(m -> m.analysis().overwrite(MethodLinkedVariablesImpl.METHOD_LINKS, linkComputer.doMethod(m)));
    }

    private String links(String pkg, boolean on) {
        ImplementationReturns.typeParameters = on;
        TypeInfo X = javaInspector.parse(pkg + ".X", """
                package PACKAGE;
                import java.util.*;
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
                    // the content of an L is a list: 'keptInList ∈ this.§ts' rather than '← this.§t'
                    static abstract class L<T> {
                        abstract T keptInList(T t);
                        abstract List<T> all();
                    }
                    static class LI<T> extends L<T> {
                        List<T> list = new ArrayList<>();
                        T keptInList(T t) { list.add(t); return t; }
                        List<T> all() { return list; }
                    }
                    // guava's DiscreteDomain: no implementation returns its argument
                    static abstract class Dom<D> { abstract D next(D d); abstract D orSame(D d); }
                    static class DomImpl extends Dom<N> {
                        N next(N n) { return new N(); }
                        N orSame(N n) { return null; }
                    }
                    static class DomForwarding<D> extends Dom<D> {
                        Dom<D> to;
                        D next(D d) { return d == null ? null : (D) to.next(d); }
                        D orSame(D d) { return d.equals(to) ? d : to.orSame(d); }
                    }
                    static class Pair<P> { P p; Pair(P p) { this.p = p; } }
                    static abstract class Net<P, E> { abstract Pair<P> ends(E e); }
                    static class NetForwarding<P, E> extends Net<P, E> {
                        Net<P, E> to;
                        Pair<P> ends(E e) { return to.ends(e); }
                    }
                    static class NetImpl<P, E> extends Net<P, E> {
                        Map<E, P> map = new HashMap<>();
                        Pair<P> ends(E e) { return new Pair<>(map.get(e)); }
                    }
                    static void keep(A<N> a, N n) { a.kept(n); }
                    static void keepInList(L<N> a, N n) { a.keptInList(n); }
                    static void modify(A<N> a, N n) { N m = a.same(n); m.i = 3; }
                    static void modifyOther(A<N> a, N n) { N m = a.other(n); m.i = 3; }
                }
                """.replace("PACKAGE", pkg));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        LinkComputerImpl linkComputer = new LinkComputerImpl(javaInspector);
        // the implementations first, then the abstract methods, then their callers: a verdict once written stays
        store(linkComputer, X, true, "B", "C", "LI", "NetImpl", "NetForwarding", "DomImpl", "DomForwarding");
        // what the analyzer computes from the implementations: t is only returned, or its content is kept as well
        independent(X, "A", "same", 2);
        independent(X, "A", "kept", 1);
        independent(X, "L", "keptInList", 1);
        independent(X, "Net", "ends", 2);
        independent(X, "Dom", "next", 2);
        independent(X, "Dom", "orSame", 2);
        store(linkComputer, X, false, "A", "L", "Net", "Dom");
        String ofAbstract = Stream.of("A", "L", "Net", "Dom").flatMap(n -> X.findSubType(n).methods().stream())
                .filter(m -> !m.isConstructor())
                .map(m -> m.name() + " " + linkComputer.doMethod(m).ofReturnValue() + "\n").collect(Collectors.joining());
        String ofCallers = X.methods().stream().filter(MethodInfo::isStatic).map(m -> {
            MethodLinkedVariablesImpl mlv = (MethodLinkedVariablesImpl) linkComputer.doMethod(m);
            return m.name() + " " + mlv.modified().stream().map(v -> v.simpleName()).sorted().toList() + " " + mlv + "\n";
        }).collect(Collectors.joining());
        return ofAbstract + ofCallers;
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
                keptInList keptInList∈this.§ts,keptInList←0:t
                all all.§es⊆this.§ts,all.§m≡this.§m
                ends -
                next next←this.§d
                orSame orSame←this.§d,orSame←0:d
                keep [a] [0:a*.§t←1:n, 1:n→0:a*.§t] --> -
                keepInList [a] [0:a*.§ts∋1:n, 1:n∈0:a*.§ts] --> -
                modify [a, n] [-, 1:n*.i←$_ce1,1:n*.i→0:a*.§t.i] --> -
                modifyOther [a, n] [0:a*.§t←1:n*, 1:n*→0:a*.§t] --> -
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
                keptInList keptInList∈this.§ts
                all all.§es⊆this.§ts,all.§m≡this.§m
                ends -
                next next←this.§d
                orSame orSame←this.§d
                keep [a] [0:a*.§t←1:n, 1:n→0:a*.§t] --> -
                keepInList [a] [0:a*.§ts∋1:n, 1:n∈0:a*.§ts] --> -
                modify [a] [-, -] --> -
                modifyOther [a, n] [0:a*.§t←1:n*, 1:n*→0:a*.§t] --> -
                """, links("a.c", false));
    }
}
