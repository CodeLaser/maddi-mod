package io.codelaser.maddi.modification.analyzer.modification;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Objects passed one by one to the varargs parameter of a container class of our own, one of them modified through the
 * container's getter (CodeLaser/maddi-mod#311). Two rules share the work: the links of the new object (VARARGSTOOBJECT)
 * are needed when it is held in a local, ShadowModificationPass.constructedField's 'separate' arguments when it is not
 * ('inline', 'listed').
 */
public class TestVarargsInOwnContainer extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.List;
            public class X {
                static class F { int n; void touch() { n++; } }
                static class AF { final F[] fs; AF(F... fs) { this.fs = fs; } F get(int i) { return fs[i]; } }
                static class NF { final String s; final F[] fs; NF(String s, F... fs) { this.s = s; this.fs = fs; } F get(int i) { return fs[i]; } }
                static class GF<E> { final E[] fs; @SafeVarargs GF(E... fs) { this.fs = fs; } E get(int i) { return fs[i]; } }
                static class CF { final F[] fs; CF(F... fs) { this.fs = fs.clone(); } F get(int i) { return fs[i]; } }
                static class LF { final List<F> fs; LF(F... fs) { this.fs = List.of(fs); } F get(int i) { return fs.get(i); } }
                static class SF extends AF { SF(F... fs) { super(fs); } }
                static class H { final F f; H(F f) { this.f = f; } F f() { return f; } }
                static void t(AF x) { x.get(0).touch(); }
                static void tN(NF x) { x.get(0).touch(); }
                static void tG(GF<F> x) { x.get(0).touch(); }
                static void tC(CF x) { x.get(0).touch(); }
                static void tL(LF x) { x.get(0).touch(); }
                static int r(AF x) { return x.get(0).n; }
                static void two(F a, F b) { t(new AF(a, b)); }
                static void one(F a) { t(new AF(a)); }
                static void array(F[] a) { t(new AF(a)); }
                static void inline(F a, F b) { new AF(a, b).get(0).touch(); }
                static void local(F a, F b) { AF x = new AF(a, b); x.get(0).touch(); }
                static void localArg(F a, F b) { AF x = new AF(a, b); t(x); }
                static void localHeld(F a, F b) { AF x = new AF(a, b); F f = x.get(1); f.touch(); }
                static void after(F a, F b) { tN(new NF("s", a, b)); }
                static void generic(F a, F b) { tG(new GF<>(a, b)); }
                static void copied(F a, F b) { tC(new CF(a, b)); }
                static void listed(F a, F b) { tL(new LF(a, b)); }
                static void sub(F a, F b) { t(new SF(a, b)); }
                static void chained(H a, H b) { t(new AF(a.f(), b.f())); }
                static int noRead(F a, F b) { return r(new AF(a, b)); }
            }
            """;
    @DisplayName("each object given to a varargs constructor may be the one handed out")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> analysisOrder = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(20).setModificationViaReachability(true).build()).analyze(analysisOrder);
        Map<String, String> expected = new TreeMap<>(), actual = new TreeMap<>();
        X.methods().forEach(m -> m.parameters().forEach(p -> {
            String key = m.name() + ":" + p.name();
            expected.put(key, "" + (!m.name().startsWith("no") && !m.name().equals("r")));
            actual.put(key, "" + p.isModified());
        }));
        assertEquals(32, actual.size());
        assertEquals(expected, actual);
    }
}
