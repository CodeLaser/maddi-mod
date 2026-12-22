package io.codelaser.maddi.modification.analyzer.modification;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl;

/** CodeLaser/maddi-mod#255: a value that passes through an element of a local array. */
public class TestThroughArrayElement extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            class X {
                static class M { int i; void inc() { i++; } }
                static M direct(M x) { M[] a = new M[1]; a[0] = x; return a[0]; }
                static M alias(M x) { M[] a = new M[1]; a[0] = x; M[] b = a; return b[0]; }
                static M local(M x) { M[] a = new M[1]; a[0] = x; M y = a[0]; return y; }
                static M init(M x) { M[] a = { x }; return a[0]; }
                static M index(M x, int i) { M[] a = new M[3]; a[i] = x; return a[i]; }
                static M field(M x) { M[] a = new M[1]; a[0] = x; return a[0]; }
                static M plain(M x) { M y = x; return y; }
                static void callDirect(M x) { direct(x).inc(); }
                static void callAlias(M x) { alias(x).inc(); }
                static void callLocal(M x) { local(x).inc(); }
                static void callInit(M x) { init(x).inc(); }
                static void callIndex(M x) { index(x, 1).inc(); }
                static void callPlain(M x) { plain(x).inc(); }
                static void inside(M x) { M[] a = new M[1]; a[0] = x; a[0].inc(); }
                static M swap(M x, M y) { M[] a = new M[2]; a[0] = x; a[1] = y; return a[1]; }
                static M overwritten(M x, M y) { M[] a = new M[1]; a[0] = x; a[0] = y; return a[0]; }
                static M grid(M x) { M[][] g = new M[1][1]; g[0][0] = x; return g[0][0]; }
                static M row(M x) { M[][] g = new M[1][]; M[] r = { x }; g[0] = r; return g[0][0]; }
                static M[] rowItself(M[] x) { M[][] g = new M[1][]; g[0] = x; return g[0]; }
                static M ofParameter(M[] p, M x) { p[0] = x; return p[0]; }
                static M chain(M x) { M[] a = new M[1]; M[] b = new M[1]; a[0] = x; b[0] = a[0]; return b[0]; }
                private M held;
                void store(M x) { M[] a = new M[1]; a[0] = x; held = a[0]; }
                M get() { M[] a = new M[1]; a[0] = held; return a[0]; }
            }
            """;

    private void run(boolean reachability, boolean track) {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                .setModificationViaReachability(reachability).setTrackObjectCreations(track).build()).analyze(ao);
        boolean on = !Gate.isSet("NOCHAINELEMENT");
        for (String name : List.of("callDirect", "callLocal", "callInit", "callIndex")) {
            assertEquals(!on, X.findUniqueMethod(name, 1).parameters().getFirst().isUnmodified(), name);
        }
        // these were right already
        for (String name : List.of("callAlias", "callPlain", "inside")) {
            assertFalse(X.findUniqueMethod(name, 1).parameters().getFirst().isUnmodified(), name);
        }
        if (!on) return;
        // exactly the value that went in: the last one written, and of two elements the one that is read
        for (String link : List.of("direct←0:x", "alias←0:x", "local←0:x", "init←0:x", "index←0:x", "swap←1:y",
                "overwritten←1:y", "grid←0:x", "row←0:x", "rowItself←0:x", "chain←0:x", "get←this.held")) {
            String links = links(X, link.substring(0, link.indexOf('←')));
            assertTrue(links.contains("--> " + link), links);
            assertEquals(1, links.chars().filter(c -> c == '←').count(), links);
        }
        assertTrue(links(X, "store").contains("0:x→this*.held"), links(X, "store"));
        assertTrue(X.findUniqueMethod("store", 1).parameters().getFirst().analysis().getOrDefault(
                PropertyImpl.INDEPENDENT_PARAMETER, ValueImpl.IndependentImpl.INDEPENDENT).isDependent());
    }

    private static String links(TypeInfo X, String name) {
        MethodInfo m = X.methodStream().filter(mi -> name.equals(mi.name())).findFirst().orElseThrow();
        return m.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS, MethodLinkedVariablesImpl.class).toString();
    }

    @DisplayName("without the reachability pass")
    @Test
    public void plain() {
        run(false, false);
    }

    @DisplayName("with the reachability pass")
    @Test
    public void reachability() {
        run(true, true);
    }
}
