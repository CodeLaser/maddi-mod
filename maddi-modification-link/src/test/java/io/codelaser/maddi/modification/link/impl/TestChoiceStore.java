package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * CodeLaser/maddi-mod#341: what is stored in a field of a local that is one of several objects may be in that field of each.
 */
public class TestChoiceStore extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package PACKAGE;
            class X {
                static class M { int i; }
                static class N { M m; N(M m) { this.m = m; } N() { } }
                static N G;
                N f;
                static N pick(boolean c, M e, N q) { return c ? q : new N(e); }
                static void fill(N n, M v) { n.m = v; }
                static M fillAndReturn(N n, M v) { n.m = v; return v; }
                static M same(M v) { return v; }
                static void inCallee(boolean c, M e, N q) { N n = c ? q : new N(); fill(n, e); }
                static void inCalleeReturned(boolean c, M e, N q) { N n = c ? q : new N(); M w = fillAndReturn(n, e); }
                static void ofCallee(boolean c, M e, N q) { N n = c ? q : new N(); n.m = same(e); }
                static void orNew(boolean c, M e, N q) { N n = c ? q : new N(); n.m = e; }
                static void orOther(boolean c, M e, N q, N p) { N n = c ? q : p; n.m = e; }
                static void ifElse(boolean c, M e, N q) { N n; if (c) n = q; else n = new N(); n.m = e; }
                void orField(boolean c, M e, N q) { N n = c ? q : f; n.m = e; }
                static void orStatic(boolean c, M e) { N n = c ? G : new N(); n.m = e; }
                static void otherName(boolean c, M e, N q) { M x = e; N n = pick(c, e, q); n.m = x; }
                static void onlyInNew(boolean c, M e, N q) { N n = c ? q : new N(e); }
                static void onlyInResult(boolean c, M e, N q) { N n = pick(c, e, q); }
                static void storedOther(boolean c, M e, M x, N q) { N n = pick(c, e, q); n.m = x; }
            }
            """;

    private static final Set<String> HELPERS = Set.of("pick", "fill", "fillAndReturn", "same");

    private final boolean before = WriteLinksAndModification.choiceStore;

    @AfterEach
    public void reset() {
        WriteLinksAndModification.choiceStore = before;
    }

    private String links(String pkg, boolean on) {
        WriteLinksAndModification.choiceStore = on;
        TypeInfo X = javaInspector.parse(pkg + ".X", INPUT.replace("PACKAGE", pkg));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        // as in a full analysis: the new object is an alternative of its own
        LinkComputerImpl linkComputer = new LinkComputerImpl(javaInspector,
                new LinkComputer.Options.Builder().setRecurse(true).setTrackObjectCreations(true).build());
        return X.methods().stream().filter(m -> !HELPERS.contains(m.name()))
                .map(m -> m.name() + " " + linkComputer.doMethod(m).ofParameters())
                .collect(Collectors.joining("\n", "", "\n"));
    }

    @DisplayName("a store reaches each object the local may be; what a new object is made with is in no other")
    @Test
    public void on() {
        assertEquals("""
                inCallee [-, 1:e→2:q.m, -]
                inCalleeReturned [-, 1:e→2:q.m, -]
                ofCallee [-, 1:e→2:q.m, -]
                orNew [-, 1:e→2:q.m, -]
                orOther [-, 1:e→2:q.m,1:e→3:p.m, -, -]
                ifElse [-, 1:e→2:q.m, -]
                orField [-, 1:e→this.f.m,1:e→2:q.m, -]
                orStatic [-, 1:e→X.G.m]
                otherName [-, 1:e→2:q.m, -]
                onlyInNew [-, -, -]
                onlyInResult [-, -, -]
                storedOther [-, -, 2:x→3:q.m, -]
                """, links("a.b", true));
    }

    @DisplayName("without it, the store is linked to none of them")
    @Test
    public void off() {
        assertEquals("""
                inCallee [-, -, -]
                inCalleeReturned [-, -, -]
                ofCallee [-, -, -]
                orNew [-, -, -]
                orOther [-, -, -, -]
                ifElse [-, -, -]
                orField [-, -, -]
                orStatic [-, -]
                otherName [-, -, -]
                onlyInNew [-, -, -]
                onlyInResult [-, -, -]
                storedOther [-, -, -, -]
                """, links("a.c", false));
    }
}
