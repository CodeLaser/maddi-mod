package io.codelaser.maddi.modification.analyzer.modification;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.IteratingAnalyzer;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * CodeLaser/maddi-mod#261: a parameter that a method only hands to one of its functional parameters is unmodified, with
 * an entry in {@link PropertyImpl#MODIFIED_THROUGH_PASSED_FUNCTION}, and a call site decides what the function it passes
 * does to its argument. An abstract method took the 'unmodified' of its implementations without their entries, so a call
 * through it lost the modification. The same for a concrete method and its overrides.
 */
public class TestPassedFunctionThroughAbstractMethod extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.List;
            import java.util.function.BiFunction;
            import java.util.function.Consumer;
            class X {
                static class Ctx { int n; void inc() { n++; } int get() { return n; } }
                interface Cb<S> { String call(Ctx c, S s); }

                static <S> String lib(BiFunction<Ctx, S, String> f, Ctx c, S s) { return f.apply(c, s); }
                static String callsLib(Ctx c) { return lib((x, y) -> { x.inc(); return "" + y; }, c, "a"); }

                static <S> String own(Cb<S> f, Ctx c, S s) { return f.call(c, s); }
                static String callsOwn(Ctx c) { return own((x, y) -> { x.inc(); return "" + y; }, c, "a"); }

                static abstract class St { abstract <S> String exec(BiFunction<Ctx, S, String> f, Ctx c, S s); }
                static class N extends St {
                    <S> String exec(BiFunction<Ctx, S, String> f, Ctx c, S s) { return f.apply(c, s); }
                }
                // does not apply the function
                static class Skip extends St {
                    <S> String exec(BiFunction<Ctx, S, String> f, Ctx c, S s) { return "" + s; }
                }
                // an implementation that hands on to the abstract method
                static class Wrap extends St {
                    final St inner;
                    Wrap(St inner) { this.inner = inner; }
                    <S> String exec(BiFunction<Ctx, S, String> f, Ctx c, S s) { return inner.exec(f, c, s); }
                }
                static String viaAbstract(St st, Ctx c) {
                    return st.exec((x, y) -> { x.inc(); return "" + y; }, c, "a");
                }
                static String viaAbstractReads(St st, Ctx c) { return st.exec((x, y) -> y + x.get(), c, "a"); }
                static String viaAbstractForward(St st, BiFunction<Ctx, String, String> f, Ctx c) {
                    return st.exec(f, c, "a");
                }
                static String viaForward(St st, Ctx c) {
                    return viaAbstractForward(st, (x, y) -> { x.inc(); return y; }, c);
                }

                // one implementation modifies whatever the function does; two methods, so that Both itself is no function
                interface Both { void run(Consumer<Ctx> f, Ctx c); int id(); }
                static class Applies implements Both {
                    public void run(Consumer<Ctx> f, Ctx c) { f.accept(c); }
                    public int id() { return 1; }
                }
                static class Modifies implements Both {
                    public void run(Consumer<Ctx> f, Ctx c) { c.inc(); }
                    public int id() { return 2; }
                }
                static void viaBothReads(Both b, Ctx c) { b.run(x -> x.get(), c); }

                // an implementation that hands c on into the union, with a function of its own that modifies it
                static abstract class Own { abstract void run(Consumer<Ctx> f, Ctx c); }
                static class OwnApplies extends Own { void run(Consumer<Ctx> f, Ctx c) { f.accept(c); } }
                static class OwnWrap extends Own {
                    final Own inner;
                    OwnWrap(Own inner) { this.inner = inner; }
                    void run(Consumer<Ctx> f, Ctx c) { inner.run(x -> x.inc(), c); }
                }
                static void viaOwnReads(Own o, Ctx c) { o.run(x -> x.get(), c); }

                // elements
                interface Each { void each(List<Ctx> list, Consumer<Ctx> f); int id(); }
                static class EachImpl implements Each {
                    public void each(List<Ctx> list, Consumer<Ctx> f) { for (Ctx x : list) f.accept(x); }
                    public int id() { return 3; }
                }
                static void viaEach(Each e, List<Ctx> c) { e.each(c, x -> x.inc()); }
                static void viaEachReads(Each e, List<Ctx> c) { e.each(c, x -> x.get()); }

                // a concrete method, overridden
                static class Base { void run(Consumer<Ctx> f, Ctx c) { } }
                static class Derived extends Base { void run(Consumer<Ctx> f, Ctx c) { f.accept(c); } }
                static void viaOverridden(Base b, Ctx c) { b.run(x -> x.inc(), c); }
                static void viaOverriddenReads(Base b, Ctx c) { b.run(x -> x.get(), c); }
            }
            """;

    private static final String EXPECTED = """
            callsLib modified
            callsOwn modified
            viaAbstract modified
            viaAbstractReads unmodified
            viaAbstractForward unmodified
            viaForward modified
            viaBothReads modified
            viaOwnReads modified
            viaEach modified
            viaEachReads unmodified
            viaOverridden modified
            viaOverriddenReads unmodified
            St.exec [0:0, 0:1]
            Both.run []
            Each.each [1:0:e]
            Base.run [0:0]
            """;

    @DisplayName("a function passed through an abstract or overridden method")
    @Test
    public void test() throws IOException {
        assertEquals(EXPECTED, run(false));
    }

    @DisplayName("... and with the reachability pass")
    @Test
    public void testModReach() throws IOException {
        assertEquals(EXPECTED, run(true));
    }

    private String run(boolean modReach) throws IOException {
        AnalyzerBundle bundle = buildAnalyzerBundle();
        TypeInfo x = bundle.javaInspector().parse("a.b.X", INPUT);
        List<Info> analysisOrder = bundle.prepAnalyzer().doPrimaryType(x);
        IteratingAnalyzer analyzer = new IteratingAnalyzerImpl(bundle.javaInspector(),
                new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                        .setModificationViaReachability(modReach).build());
        analyzer.analyze(analysisOrder);

        StringBuilder sb = new StringBuilder();
        for (String name : List.of("callsLib", "callsOwn", "viaAbstract", "viaAbstractReads", "viaAbstractForward",
                "viaForward", "viaBothReads", "viaOwnReads",
                "viaEach", "viaEachReads", "viaOverridden", "viaOverriddenReads")) {
            sb.append(name).append(parameterC(method(x, name)).isModified() ? " modified\n" : " unmodified\n");
        }
        for (String[] tm : List.of(new String[]{"St", "exec"}, new String[]{"Both", "run"},
                new String[]{"Each", "each"}, new String[]{"Base", "run"})) {
            Set<String> entries = new TreeSet<>();
            for (ParameterInfo pi : method(x.findSubType(tm[0]), tm[1]).parameters()) {
                entries.addAll(pi.analysis().getOrDefault(PropertyImpl.MODIFIED_THROUGH_PASSED_FUNCTION,
                        ValueImpl.SetOfStringsImpl.EMPTY_SET).set());
            }
            sb.append(tm[0]).append('.').append(tm[1]).append(' ').append(entries).append('\n');
        }
        return sb.toString();
    }

    private static MethodInfo method(TypeInfo type, String name) {
        return type.methods().stream().filter(m -> m.name().equals(name)).findFirst().orElseThrow();
    }

    private static ParameterInfo parameterC(MethodInfo method) {
        return method.parameters().stream().filter(p -> p.name().equals("c")).findFirst().orElseThrow();
    }
}
