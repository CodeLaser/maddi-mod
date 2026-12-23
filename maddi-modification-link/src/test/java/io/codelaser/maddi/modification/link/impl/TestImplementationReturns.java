package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/** CodeLaser/maddi-mod#306: an abstract method returns the part of its argument that its implementations return. */
public class TestImplementationReturns extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            class X {
                static class N { N next; }
                static class H { N field; N other; H self; }
                static abstract class A<T> {
                    abstract N part(H h, N n);
                    abstract N swap(H h, N n);
                    abstract N fresh(H h);
                    abstract N own(H h);
                    abstract H whole(H h);
                    abstract N ofType(T t);
                }
                static class B extends A<H> {
                    N mine;
                    N part(H h, N n) { return h.field; }
                    N swap(H h, N n) { N old = h.field; h.field = n; return old; }
                    N fresh(H h) { return new N(); }
                    N own(H h) { return mine; }
                    H whole(H h) { return h; }
                    N ofType(H t) { return t.field; }
                }
                static class C extends A<H> {
                    N part(H h, N n) { return h.other; }
                    N swap(H h, N n) { return null; }
                    N fresh(H h) { return new N(); }
                    N own(H h) { return null; }
                    H whole(H h) { return h.self; }
                    N ofType(H t) { return null; }
                }
            }
            """;

    private String links(boolean implementationReturns) {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        boolean before = ImplementationReturns.enabled;
        ImplementationReturns.enabled = implementationReturns;
        try {
            LinkComputerImpl linkComputer = new LinkComputerImpl(javaInspector);
            linkComputer.doPrimaryType(X);
            // the implementations have their links now; the analyzer comes back to the abstract methods as well
            TypeInfo A = X.findSubType("A");
            return Stream.of("part", "swap", "fresh", "own", "whole", "ofType").map(name -> {
                MethodInfo m = A.methods().stream().filter(mi -> name.equals(mi.name())).findFirst().orElseThrow();
                return name + " " + linkComputer.doMethod(m).ofReturnValue();
            }).collect(Collectors.joining("\n"));
        } finally {
            ImplementationReturns.enabled = before;
        }
    }

    @DisplayName("the fields of the argument that the implementations return")
    @Test
    public void test() {
        assertEquals("""
                part part.§$←1:n.§$,part←0:h.field,part←0:h.other
                swap swap.§$←1:n.§$,swap←0:h.field
                fresh -
                own -
                whole whole.§$←0:h.§$,whole←0:h,whole←0:h.self
                ofType -\
                """, links(true));
    }

    @DisplayName("without it, the verdicts only")
    @Test
    public void without() {
        assertEquals("""
                part part.§$←1:n.§$
                swap swap.§$←1:n.§$
                fresh -
                own -
                whole whole.§$←0:h.§$
                ofType -\
                """, links(false));
    }
}
