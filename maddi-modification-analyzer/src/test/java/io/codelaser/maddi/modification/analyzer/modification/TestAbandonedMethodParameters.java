package io.codelaser.maddi.modification.analyzer.modification;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.link.impl.LinkComputerImpl;

/** CodeLaser/maddi-mod#285: an abandoned method modifies all its parameters, but for those its body never mentions. */
public class TestAbandonedMethodParameters extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            class X {
                interface Sink { void add(String s); }
                static class M { int i; void inc() { i++; } }
                // each of these is abandoned; only 'unused' is not mentioned
                void plain(M unused, M used) { used.inc(); }
                void inLambda(M unused, M used) { Runnable r = () -> used.inc(); r.run(); }
                void inAnonymous(M unused, M used) {
                    Sink s = new Sink() { public void add(String t) { used.inc(); } };
                    s.add("x");
                }
                void inAnonymousField(M unused, M used) {
                    Sink s = new Sink() { final M m = used; public void add(String t) { m.inc(); } };
                    s.add("x");
                }
                void inInitializerBlock(M unused, M used) { Object o = new Object() { { used.inc(); } }; o.hashCode(); }
                void inLocalClass(M unused, M used) {
                    class L { void go() { used.inc(); } }
                    new L().go();
                }
                void inIndex(M unused, M[] used) { used[0].i = 3; }
                // the caller's own parameter follows
                void caller(M unused, M used) { plain(unused, used); }
                static class Base { void over(M unused, M other) { System.out.println("base"); } }
                static class Sub extends Base { void over(M unused, M other) { other.inc(); } }
            }
            """;

    private static String verdicts(TypeInfo typeInfo) {
        return typeInfo.methods().stream().filter(m -> m.parameters().size() == 2).map(TestAbandonedMethodParameters::verdict)
                .collect(Collectors.joining("\n"));
    }

    private static String verdict(MethodInfo m) {
        return m.name() + " " + m.parameters().stream().map(p -> p.isUnmodified() ? "unmodified" : "modified")
                .collect(Collectors.joining(" "));
    }

    private void run(boolean reachability) {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        LinkComputerImpl.DEGRADE_FOR_TESTING = mi -> mi.parameters().size() == 2 && !"caller".equals(mi.name())
                                                     && !"Sub".equals(mi.typeInfo().simpleName());
        try {
            new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                    .setMaxIterations(10).setModificationViaReachability(reachability).build()).analyze(ao);
        } finally {
            LinkComputerImpl.DEGRADE_FOR_TESTING = null;
        }
        assertEquals("""
                plain unmodified modified
                inLambda unmodified modified
                inAnonymous unmodified modified
                inAnonymousField unmodified modified
                inInitializerBlock unmodified modified
                inLocalClass unmodified modified
                inIndex unmodified modified
                caller unmodified modified""", verdicts(X));
        // 'other' is not mentioned in Base.over either, but Sub.over modifies it
        assertEquals("over unmodified modified", verdicts(X.findSubType("Base")));
        assertEquals("over unmodified modified", verdicts(X.findSubType("Sub")));
    }

    @DisplayName("without the reachability pass")
    @Test
    public void plain() {
        run(false);
    }

    @DisplayName("with the reachability pass")
    @Test
    public void reachability() {
        run(true);
    }
}
