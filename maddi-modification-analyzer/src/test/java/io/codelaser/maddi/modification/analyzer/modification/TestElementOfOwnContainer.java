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
 * CodeLaser/maddi-mod#311: a class that keeps a list or an array in a field and hands out its elements. What is done to
 * such an element is done to an object that was put into the container. Methods named 'no..' leave both arguments alone.
 */
public class TestElementOfOwnContainer extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            public class X {
                static class F { int n; void touch() { n++; } }
                static class LF { final List<F> fs; LF(List<F> fs) { this.fs = fs; } F get(int i) { return fs.get(i); }
                    void drop() { fs.clear(); } }
                static class LG<E> { final List<E> fs; LG(List<E> fs) { this.fs = fs; } E get(int i) { return fs.get(i); } }
                static class AG<E> { final E[] fs; AG(E[] fs) { this.fs = fs; } E get(int i) { return fs[i]; }
                    void wipe() { fs[0] = null; } }
                static class AF { final F[] fs; AF(F... fs) { this.fs = fs; } F get(int i) { return fs[i]; } }
                static class IL<E> {
                    final Object[] array;
                    IL(Object[] array) { this.array = array; }
                    @SuppressWarnings("unchecked") E get(int i) { return (E) array[i]; }
                    static <E> IL<E> of(E e1, E e2) { return new IL<E>(new Object[] {e1, e2}); }
                }
                static class Two {
                    final List<F> left, right;
                    Two(List<F> left, List<F> right) { this.left = left; this.right = right; }
                    F left(int i) { return left.get(i); }
                    F right(int i) { return right.get(i); }
                }
                static class SubLF extends LF { SubLF(List<F> l) { super(l); } }

                static void tLF(LF x) { x.get(0).touch(); }
                static void tLG(LG<F> x) { x.get(0).touch(); }
                static void tAG(AG<F> x) { x.get(0).touch(); }
                static void tAF(AF x) { x.get(0).touch(); }
                static void tIL(IL<F> x) { x.get(0).touch(); }
                static void loopLF(LF x) { for (F f : x.fs) f.touch(); }
                static void fieldLF(LF x) { x.fs.get(0).touch(); }
                static void viaLF(LF x) { tLF(x); }
                static int readLF(LF x) { return x.get(0).n; }
                static int readAG(AG<F> x) { return x.get(0).n; }
                static void dropLF(LF x) { x.drop(); }
                static void wipeAG(AG<F> x) { x.wipe(); }
                static void leftOf(Two x) { x.left(0).touch(); }
                static void rightOf(Two x) { x.right(0).touch(); }

                static void argLF(F a, F b) { tLF(new LF(List.of(a, b))); }
                static void argLG(F a, F b) { tLG(new LG<>(List.of(a, b))); }
                static void argAG(F a, F b) { tAG(new AG<>(new F[] {a, b})); }
                static void argAF(F a, F b) { tAF(new AF(a, b)); }
                static void argAFarray(F a, F b) { tAF(new AF(new F[] {a, b})); }
                static void argIL(F a, F b) { tIL(IL.of(a, b)); }
                static void argSub(F a, F b) { tLF(new SubLF(List.of(a, b))); }
                static void argLocal(F a, F b) { LF x = new LF(List.of(a, b)); tLF(x); }
                static void argLocalList(F a, F b) { List<F> l = new ArrayList<>(); l.add(a); l.add(b); tLF(new LF(l)); }
                static void argLoop(F a, F b) { loopLF(new LF(List.of(a, b))); }
                static void argField(F a, F b) { fieldLF(new LF(List.of(a, b))); }
                static void argVia(F a, F b) { viaLF(new LF(List.of(a, b))); }
                static void localLF(F a, F b) { LF x = new LF(List.of(a, b)); x.get(0).touch(); }
                static void localLG(F a, F b) { LG<F> x = new LG<>(List.of(a, b)); x.get(0).touch(); }
                static void localAG(F a, F b) { AG<F> x = new AG<>(new F[] {a, b}); x.get(0).touch(); }
                static void localIL(F a, F b) { IL<F> x = IL.of(a, b); x.get(0).touch(); }
                static void chainNew(F a, F b) { new LF(List.of(a, b)).get(0).touch(); }
                static void chainFactory(F a, F b) { IL.<F>of(a, b).get(0).touch(); }
                static void argLists(List<F> a, List<F> b) { tLF(new LF(a)); localList(b); }
                static void localList(List<F> b) { LF x = new LF(b); x.get(0).touch(); }

                static int noRead(F a, F b) { return readLF(new LF(List.of(a, b))); }
                static int noReadArray(F a, F b) { return readAG(new AG<>(new F[] {a, b})); }
                static int noReadLocal(F a, F b) { LF x = new LF(List.of(a, b)); return x.get(0).n; }
                static int noReadLists(List<F> a, List<F> b) { return readLF(new LF(a)) + new LF(b).get(0).n; }
                static void noDrop(F a, F b) { dropLF(new LF(new ArrayList<>(List.of(a, b)))); }
                static void noWipe(F a, F b) { wipeAG(new AG<>(new F[] {a, b})); }

                static void left(F a, F b) { leftOf(new Two(List.of(a), List.of(b))); }
                static void right(F a, F b) { rightOf(new Two(List.of(a), List.of(b))); }
                static void leftLocal(F a, F b) { Two x = new Two(List.of(a), List.of(b)); x.left(0).touch(); }
                static void rightLists(List<F> a, List<F> b) { rightOf(new Two(a, b)); }
            }
            """;

    @DisplayName("an element handed out by a container of our own is an object that was put into it")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> analysisOrder = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(20).setModificationViaReachability(true).build()).analyze(analysisOrder);
        Map<String, String> expected = new TreeMap<>(), actual = new TreeMap<>();
        X.methods().forEach(m -> {
            boolean modified = !m.name().startsWith("no") && !m.name().startsWith("read");
            boolean first = modified && !m.name().startsWith("right") || m.name().equals("rightOf");
            boolean second = modified && !m.name().startsWith("left");
            boolean two = m.parameters().size() == 2;
            expected.put(m.name(), first + (two ? " " + second : ""));
            actual.put(m.name(), m.parameters().get(0).isModified()
                                 + (two ? " " + m.parameters().get(1).isModified() : ""));
        });
        assertEquals(44, actual.size());
        assertEquals(expected, actual);
    }
}
