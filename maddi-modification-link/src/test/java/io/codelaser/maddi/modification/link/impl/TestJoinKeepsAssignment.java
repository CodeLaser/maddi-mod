package io.codelaser.maddi.modification.link.impl;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.link.impl.idgraph.IdGraph;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * CodeLaser/maddi-mod#285: after 'N r = p; if (c) r = r.push(a);' the statement that follows brings the names of the two
 * alternatives together. Renamed one vertex at a time, 'r.next is p' became 'r.next and p share something', which carries no
 * modification: 'condP(p, a, c).next.i = 3' left p unmodified. With BATCHUPDATE it stays.
 */
public class TestJoinKeepsAssignment extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package PACKAGE;
            class X {
                static class N {
                    int i; Object head; N next;
                    N(Object head, N next) { this.head = head; this.next = next; }
                    N push(Object h) { return new N(h, this); }
                }
                N f;
                static N condP(N p, Object a, boolean c) { N r = p; if (c) { r = r.push(a); } return r; }
                N condF(Object a, boolean c) { N r = f; if (c) { r = r.push(a); } return r; }
            }
            """;

    private final boolean before = IdGraph.BATCH_UPDATE;
    private int count;

    @AfterEach
    public void reset() {
        IdGraph.BATCH_UPDATE = before;
    }

    private String links(String method, int parameters, boolean batch) {
        IdGraph.BATCH_UPDATE = batch;
        String pkg = "a.j" + ++count;
        TypeInfo X = javaInspector.parse(pkg + ".X", INPUT.replace("PACKAGE", pkg));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        MethodInfo m = X.findUniqueMethod(method, parameters);
        LinkComputer linkComputer = new LinkComputerImpl(javaInspector);
        return linkComputer.doMethod(m).toString();
    }

    @DisplayName("BATCHUPDATE: the next of the new node is the old one")
    @Test
    public void batch() {
        assertEquals("[0:p.head←1:a, -, -] --> condP.head≺0:p,condP.head←1:a,condP.next←0:p,condP←0:p", links("condP", 3, true));
        assertEquals("[-, -] --> condF.head←0:a,condF.head≺this.f,condF.next←this.f,condF←this.f", links("condF", 2, true));
    }

    @DisplayName("without it, they share something: a modification of the next one does not reach the old one")
    @Test
    public void oneByOne() {
        assertEquals("[0:p.head←1:a, -, -] --> condP.head≺0:p,condP.head←1:a,condP.next≈0:p,condP←0:p", links("condP", 3, false));
    }
}
