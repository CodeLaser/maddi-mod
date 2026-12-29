package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * CodeLaser/maddi-mod#341, opt-out NOEXPRESSIONSTORE: what is stored in a field of an expression that is one of several objects may be
 * in that field of each. {@link TestChoiceStore} has the same with a local.
 */
public class TestExpressionStore extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package a.b;
            class X {
                static class M { int i; }
                static class N { M m; N next; N(M m) { this.m = m; } N() { } }
                N f;
                static N pick(boolean c, N q) { return c ? q : new N(); }
                static N pickNext(boolean c, N q) { return c ? q.next : new N(); }
                static N pickOrMake(boolean c, M e, N q) { return c ? q : new N(e); }
                static void orNew(boolean c, M e, N q) { (c ? q : new N()).m = e; }
                static void orOther(boolean c, M e, N q, N p) { (c ? q : p).m = e; }
                static void nested(boolean c, boolean d, M e, N q, N p) { (c ? q : d ? p : new N()).m = e; }
                static void ofCall(boolean c, M e, N q) { pick(c, q).m = e; }
                void ofField(boolean c, M e) { (c ? f : new N()).m = e; }
                static void otherName(boolean c, M e, N q) { M x = e; (c ? q : new N()).m = x; }
                static void ofLocal(boolean c, M e, N q) { N n = q; (c ? n : new N()).m = e; }
                static void part(boolean c, M e, N q) { (c ? q.next : new N()).m = e; }
                static void partOfCall(boolean c, M e, N q) { pickNext(c, q).m = e; }
                static void storedOther(boolean c, M e, M x, N q) { pickOrMake(c, e, q).m = x; }
                static M read(boolean c, M e, N q) { return (c ? q : new N(e)).m; }
            }
            """;

    private static final Set<String> HELPERS = Set.of("pick", "pickNext", "pickOrMake");

    private final boolean before = WriteLinksAndModification.expressionStore;

    @AfterEach
    public void reset() {
        WriteLinksAndModification.expressionStore = before;
    }

    private String links(boolean on) {
        WriteLinksAndModification.expressionStore = on;
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime).doPrimaryType(X);
        LinkComputerImpl linkComputer = new LinkComputerImpl(javaInspector,
                new LinkComputer.Options.Builder().setRecurse(true).setTrackObjectCreations(true).build());
        // of the stored value: to what a caller can name
        return X.methods().stream().filter(m -> !HELPERS.contains(m.name()))
                .map(m -> m.name() + " " + linkComputer.doMethod(m).ofParameters().stream()
                        .filter(l -> l.primary() != null && "M".equals(l.primary().parameterizedType().typeInfo().simpleName()))
                        .flatMap(l -> l.stream().map(Object::toString)).filter(s -> !s.contains("@")).sorted().toList())
                .collect(Collectors.joining("\n", "", "\n"));
    }

    @Test
    public void on() {
        assertEquals("""
                orNew [1:e→2:q.m]
                orOther [1:e→2:q.m, 1:e→3:p.m]
                nested [2:e→3:q.m, 2:e→4:p.m]
                ofCall [1:e→2:q.m]
                ofField [1:e→this.f.m]
                otherName [1:e→2:q.m]
                ofLocal [1:e→2:q.m]
                part [1:e→2:q.next.m]
                partOfCall [1:e→2:q.next.m]
                storedOther [2:x→3:q.m]
                read []
                """, links(true));
    }

    @Test
    public void off() {
        assertEquals("""
                orNew []
                orOther []
                nested []
                ofCall []
                ofField []
                otherName []
                ofLocal []
                part []
                partOfCall []
                storedOther [2:x→3:q.m]
                read []
                """, links(false));
    }
}
