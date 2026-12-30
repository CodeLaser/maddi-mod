package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** CodeLaser/maddi-mod#354: the fields that an abandoned method reads, and may modify through a local variable. */
public class TestFieldsReadByAbandoned extends CommonTest {

    private static final String INPUT = """
            package a.b;
            import java.util.*;
            import java.util.function.*;
            class X {
                static class Container { final List<String> children = new ArrayList<>(); void removeFirst() { children.remove(0); } }
                static class P<T> {
                    Container f; Container g; Container[] array; List<Container> list; T t; int i;
                    Container getF() { return f; }
                    void setF(Container c) { f = c; }
                    P<T> next;
                }
                record R(Container inRecord, int k) { }
                static Container stat;
                Container own;
                X(P<?> p) { Container c = p.f; c.removeFirst(); }
                void direct(P<?> p) { p.f.removeFirst(); }
                void local(P<?> p) { Container c = p.f; c.removeFirst(); }
                void ownAndStatic() { Container c = own; c.removeFirst(); Container d = stat; d.removeFirst(); }
                void getter(P<?> p) { Container c = p.getF(); c.removeFirst(); }
                void getterReference(P<?> p) { Function<P<?>, Container> q = P::getF; q.apply(p).removeFirst(); }
                void setter(P<?> p, Container c) { p.setF(c); }
                void assigned(P<?> p, Container c) { p.f = c; }
                void assignedThroughNext(P<?> p, Container c) { p.next.f = c; }
                void assignedFrom(P<?> p) { p.f = p.g; }
                void scopeIsCall(P<?> p) { Container c = p.getF(); P<?> q = id(p.next); Container d = id(q.next).g; d.removeFirst(); }
                static <U> U id(U u) { return u; }
                void element(P<?> p, Container c) { p.array[0] = c; }
                void compound(P<?> p) { p.i += 1; }
                void increment(P<?> p) { p.i++; }
                boolean compared(P<?> p, Container c) { return p.f == c || null != p.g || p.getF() == c; }
                int onlyNumbers(P<?> p, int[] ks) { return p.list.size() + p.next.i + ks[p.next.next.i] + p.array.length; }
                boolean onlyBoolean(P<?> p) { return p.list.isEmpty() && !p.f.children.isEmpty(); }
                void incrementInside(P<?> p) { p.next.i++; }
                void assignedInside(P<?> p) { p.next.i = 3; }
                boolean objectArgument(P<?> p, Container c) { return p.list.contains(c); }
                void viaIterator(P<?> p) { p.list.iterator().next().removeFirst(); }
                void inLambda(P<?> p) { Runnable r = () -> { Container c = p.f; c.removeFirst(); }; r.run(); }
                void inAnonymous(P<?> p) { new Object() { final Container c = p.g; void go() { Container d = p.f; d.removeFirst(); } }.go(); }
                void inLocalClass(P<?> p) { class L { void go() { Container d = p.f; d.removeFirst(); } } new L().go(); }
                void loop(P<?> p) { for (Container c : p.list) c.removeFirst(); }
                <T> T typeParameter(P<T> p) { T t = p.t; return t; }
                void recordPattern(Object o) { if (o instanceof R(Container c, int k)) c.removeFirst(); }
                void none(P<?> p) { System.identityHashCode(p); }
            }
            """;

    @DisplayName("which fields a body reads")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime).doPrimaryType(X);
        assertEquals("""
                <init> f
                direct -
                local f
                ownAndStatic own stat
                getter f
                getterReference f
                setter -
                assigned -
                assignedThroughNext next
                assignedFrom g
                scopeIsCall f g next
                id -
                element array
                compound i
                increment i
                compared f
                onlyNumbers -
                onlyBoolean -
                incrementInside i next
                assignedInside next
                objectArgument list
                viaIterator list
                inLambda f
                inAnonymous f g
                inLocalClass f
                loop list
                typeParameter t
                recordPattern inRecord k
                none -""", X.constructorAndMethodStream().map(m -> {
            // 'c' of the anonymous class and 'out' of System are not what this is about
            String fields = AbandonedMethod.fieldsRead(m).stream().filter(f -> f.owner().primaryType() == X)
                    .map(FieldInfo::name).filter(n -> !"c".equals(n)).sorted().collect(Collectors.joining(" "));
            return m.name() + " " + (fields.isEmpty() ? "-" : fields);
        }).collect(Collectors.joining("\n")));
    }
}
