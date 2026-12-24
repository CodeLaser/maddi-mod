package io.codelaser.maddi.modification.analyzer.modification;

import static org.junit.jupiter.api.Assertions.assertEquals;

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

/**
 * CodeLaser/maddi-mod#309: a parameter stored as the content of a field ('mu.set(a)' on an AtomicReference field) is kept
 * by the object, as one stored in the field itself is: a mutable one makes the parameter dependent. The reading side,
 * 'return mu.get()', was judged already (#107).
 */
public class TestStoredInFieldContent extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.concurrent.atomic.AtomicReference;
            class X {
                static final class Mu { int i; void inc() { i++; } }
                record Point(int x, int y) { }
                static final class Holder<T> {
                    private final AtomicReference<Mu> mu = new AtomicReference<>();
                    private final AtomicReference<String> string = new AtomicReference<>();
                    private final AtomicReference<Point> point = new AtomicReference<>();
                    private final AtomicReference<T> t = new AtomicReference<>();
                    private Mu direct;
                    void muSet(Mu a) { mu.set(a); }
                    Mu muGet() { return mu.get(); }
                    void directSet(Mu a) { direct = a; }
                    void stringSet(String a) { string.set(a); }
                    void pointSet(Point a) { point.set(a); }
                    void tSet(T a) { t.set(a); }
                    int read(Mu a) { return a.i + (mu.get() == null ? 0 : 1); }
                    void copy(Mu a) { Mu m = new Mu(); m.i = a.i; mu.set(m); }
                }
            }
            """;

    @DisplayName("a mutable argument stored as a field's content is dependent, an immutable or unstored one is not")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(30)
                .setModificationViaReachability(true).build()).analyze(ao);
        TypeInfo holder = X.findSubType("Holder");
        StringBuilder sb = new StringBuilder();
        for (String name : List.of("muSet", "directSet", "stringSet", "pointSet", "tSet", "read", "copy")) {
            MethodInfo m = holder.findUniqueMethod(name, 1);
            sb.append(name).append('=').append(m.parameters().getFirst().analysis().getOrDefault(
                    PropertyImpl.INDEPENDENT_PARAMETER, ValueImpl.IndependentImpl.DEPENDENT)).append('\n');
        }
        assertEquals("""
                muSet=@Dependent
                directSet=@Dependent
                stringSet=@Independent
                pointSet=@Independent
                tSet=@Independent(hc=true)
                read=@Independent
                copy=@Independent
                """, sb.toString());
    }

    @Language("java")
    private static final String ARRAY = """
            package a.b;
            import java.util.concurrent.atomic.AtomicReference;
            class Y {
                static final class Mu { int i; void inc() { i++; } }
                static final class Cell<V> { private V v; void set(V v) { this.v = v; } V get() { return v; } }
                static final class Table<T> {
                    private final Cell<Mu>[] cells;
                    private final Cell<T>[] generic;
                    private final Cell<String>[] strings;
                    private final Mu[] plain;
                    private final AtomicReference<Mu>[] refs;
                    private final Cell<Mu> cell = new Cell<>();
                    Table(int n) { cells = new Cell[n]; generic = new Cell[n]; strings = new Cell[n]; plain = new Mu[n]; refs = new AtomicReference[n]; }
                    void store(int i, Mu a) { cells[i].set(a); }
                    void storeLocal(int i, Mu a) { Cell<Mu> c = cells[i]; c.set(a); }
                    void storeGeneric(int i, T a) { Cell<T> c = generic[i]; c.set(a); }
                    void storeString(int i, String a) { strings[i].set(a); }
                    void storePlain(int i, Mu a) { plain[i] = a; }
                    void storeRef(int i, Mu a) { refs[i].set(a); }
                    void storeCell(Mu a) { cell.set(a); }
                    Mu loadRef(int i) { return refs[i].get(); }
                    int read(int i, Mu a) { return a.i + (cells[i].get() == null ? 0 : 1); }
                    Mu load(int i) { return cells[i].get(); }
                    Mu loadPlain(int i) { return plain[i]; }
                    String loadString(int i) { return strings[i].get(); }
                    int loadCount(int i) { return plain[i].i; }
                }
            }
            """;

    @DisplayName("the same through an element of the instance's array")
    @Test
    public void array() {
        TypeInfo Y = javaInspector.parse("a.b.Y", ARRAY);
        List<Info> ao = prepWork(Y);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(30)
                .setModificationViaReachability(true).build()).analyze(ao);
        TypeInfo table = Y.findSubType("Table");
        StringBuilder sb = new StringBuilder();
        table.methods().forEach(m -> {
            boolean load = m.name().startsWith("load");
            sb.append(m.name()).append('=').append(load
                    ? m.analysis().getOrDefault(PropertyImpl.INDEPENDENT_METHOD, ValueImpl.IndependentImpl.DEPENDENT)
                    : m.parameters().getLast().analysis().getOrDefault(PropertyImpl.INDEPENDENT_PARAMETER,
                    ValueImpl.IndependentImpl.DEPENDENT)).append('\n');
        });
        assertEquals("""
                store=@Dependent
                storeLocal=@Dependent
                storeGeneric=@Independent(hc=true)
                storeString=@Independent
                storePlain=@Dependent
                storeRef=@Dependent
                storeCell=@Dependent
                loadRef=@Dependent
                read=@Independent
                load=@Dependent
                loadPlain=@Dependent
                loadString=@Independent
                loadCount=@Independent
                """, sb.toString());
    }

    @Language("java")
    private static final String LOCAL_INDEX = """
            package a.b;
            class Z {
                static final class Mu { int i; void inc() { i++; } }
                static final class Seg<T> {
                    private Mu held;
                    private String string;
                    private T t;
                    private int count;
                    void set(Mu a) { held = a; }
                    void setString(String a) { string = a; }
                    void setT(T a) { t = a; }
                    void add(Mu a) { count += a.i; }
                    Mu get() { return held; }
                    int count() { return count; }
                }
                static final class Table<T> {
                    private final Seg<T>[] segs;
                    Table(int n) { segs = new Seg[n]; }
                    private Seg<T> segFor(int i) { return segs[i & 3]; }
                    static int hash(Object o) { return o.hashCode(); }
                    void parameterIndex(int i, Mu a) { segFor(i).set(a); }
                    void viaMethod(Object k, Mu a) { int h = hash(k); segFor(h).set(a); }
                    void direct(Object k, Mu a) { int h = hash(k); segs[h].set(a); }
                    void string(Object k, String a) { int h = hash(k); segs[h].setString(a); }
                    void generic(Object k, T a) { int h = hash(k); segs[h].setT(a); }
                    void onlyRead(Object k, Mu a) { int h = hash(k); segs[h].add(a); }
                    void copied(Object k, Mu a) { int h = hash(k); Mu m = new Mu(); m.i = a.i; segs[h].set(m); }
                    Mu load(Object k) { int h = hash(k); return segs[h].get(); }
                    int loadCount(Object k) { int h = hash(k); return segs[h].count(); }
                }
            }
            """;

    @DisplayName("an element at an index the summary cannot name: 'a ≤ this.segs'")
    @Test
    public void localIndex() {
        TypeInfo Z = javaInspector.parse("a.b.Z", LOCAL_INDEX);
        List<Info> ao = prepWork(Z);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(30)
                .setModificationViaReachability(true).build()).analyze(ao);
        TypeInfo table = Z.findSubType("Table");
        StringBuilder sb = new StringBuilder();
        for (String name : List.of("parameterIndex", "viaMethod", "direct", "string", "generic", "onlyRead", "copied",
                "load", "loadCount")) {
            MethodInfo m = table.methods().stream().filter(mi -> name.equals(mi.name())).findFirst().orElseThrow();
            sb.append(name).append('=').append(name.startsWith("load")
                    ? m.analysis().getOrDefault(PropertyImpl.INDEPENDENT_METHOD, ValueImpl.IndependentImpl.DEPENDENT)
                    : m.parameters().getLast().analysis().getOrDefault(PropertyImpl.INDEPENDENT_PARAMETER,
                    ValueImpl.IndependentImpl.DEPENDENT)).append('\n');
        }
        assertEquals("""
                parameterIndex=@Dependent
                viaMethod=@Dependent
                direct=@Dependent
                string=@Independent
                generic=@Independent(hc=true)
                onlyRead=@Independent
                copied=@Independent
                load=@Dependent
                loadCount=@Independent
                """, sb.toString());
    }

    @Language("java")
    private static final String SHARED_EMPTY = """
            package a.b;
            import java.util.Arrays;
            class W {
                static final class Arr<T> {
                    private static final Arr<?> EMPTY = new Arr<>(new Object[0]);
                    private final Object[] delegate;
                    private Arr(Object[] delegate) { this.delegate = delegate; }
                    @SuppressWarnings("unchecked")
                    static <T> Arr<T> empty() { return (Arr<T>) EMPTY; }
                    private static <T> Arr<T> wrap(Object[] array) { return array.length == 0 ? empty() : new Arr<>(array); }
                    Arr<T> append(T element) {
                        final Object[] copy = Arrays.copyOf(delegate, delegate.length + 1);
                        copy[delegate.length] = element;
                        return wrap(copy);
                    }
                }
            }
            """;

    @DisplayName("an argument that goes into a new object, returned in place of a shared constant, is not kept")
    @Test
    public void sharedEmpty() {
        TypeInfo W = javaInspector.parse("a.b.W", SHARED_EMPTY);
        List<Info> ao = prepWork(W);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(30)
                .setModificationViaReachability(true).build()).analyze(ao);
        MethodInfo append = W.findSubType("Arr").findUniqueMethod("append", 1);
        assertEquals("@Independent", append.parameters().getFirst().analysis().getOrDefault(
                PropertyImpl.INDEPENDENT_PARAMETER, ValueImpl.IndependentImpl.DEPENDENT).toString());
    }
}
