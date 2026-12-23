package io.codelaser.maddi.modification.analyzer.modification;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.IteratingAnalyzer;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/*
 CodeLaser/maddi-mod#301: 'array[r][c] = value' modifies the row, not the object stored in it. The reachability pass took
 whatever is in the array, at any depth, for the row, and value with it. A modification of the stored object itself, or
 of a stored row, does reach value. The fixpoint mode had all of these right. Gate DEEPERELEMENTS: the old rule.
 */
public class TestArrayOfArraysSlotWrite extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            public class X {
                static class M { int i; void set(int j) { i = j; } }
                static class T1<V> {
                    private final V[] array;
                    T1(V[] a) { array = a.clone(); }
                    void set1(int r, V value) { array[r] = value; }
                }
                static class T2<V> {
                    private final V[][] array;
                    T2(V[][] a) { array = a.clone(); }
                    void setOnly(int r, int c, V value) { array[r][c] = value; }
                    void setViaRow(int r, int c, V value) { V[] row = array[r]; row[c] = value; }
                }
                static class T3<V> {
                    private final V[][][] array;
                    T3(V[][][] a) { array = a.clone(); }
                    void set3(int r, int c, V value) { array[r][c][0] = value; }
                    void setRow3(int r, int c, V[] value) { array[r][c] = value; }
                }
                static class TM {
                    private final M[][] ms;
                    TM(M[][] a) { ms = a.clone(); }
                    void storeM(int r, int c, M value) { ms[r][c] = value; }
                    void storeMThenField(int r, int c, M value) { ms[r][c] = value; ms[r][c].i = 3; }
                    void storeMThenCall(int r, int c, M value) { ms[r][c] = value; ms[r][c].set(3); }
                    void storeRowThenSlot(int r, int c, M[] value) { ms[r] = value; ms[r][c] = null; }
                    void storeRowThenElement(int r, int c, M[] value) { ms[r] = value; ms[r][c].i = 3; }
                    void localRow(M[] value) { M[][] l = {value}; l[0][0] = null; }
                    void localElement(M value) { M[][] l = {{value}}; l[0][0].i = 3; }
                    void localElementSlot(M value) { M[][] l = {{value}}; l[0][0] = null; }
                    void viaRowThenField(int r, int c, M value) { M[] row = ms[r]; row[c] = value; ms[r][c].i = 3; }
                    void viaRowThenRow(int r, int c, M value) { M[] row = ms[r]; row[c] = value; row[c].i = 3; }
                    void storeThenIndex(int r, int c, M value) { ms[r][c] = value; for (int k = 0; k < 3; k++) ms[k][0].i = 3; }
                    void storeThenLoopSlot(int r, int c, M value) { ms[r][c] = value; for (M[] row : ms) row[0] = null; }
                    void storeThenLoopField(int r, int c, M value) { ms[r][c] = value; for (M[] row : ms) row[0].i = 3; }
                    void storeThenLoops(int r, int c, M value) { ms[r][c] = value; for (M[] row : ms) for (M m : row) m.set(3); }
                    static void clearRow(M[] row) { row[0] = null; }
                    static void setRow(M[] row) { row[0].set(3); }
                    static void clearAll(M[][] all) { all[0][0] = null; }
                    static void setAll(M[][] all) { all[0][0].set(3); }
                    void storeThenClearRow(int r, int c, M value) { ms[r][c] = value; clearRow(ms[r]); }
                    void storeThenSetRow(int r, int c, M value) { ms[r][c] = value; setRow(ms[r]); }
                    void localThenClearAll(M value) { M[][] l = {{value}}; clearAll(l); }
                    void localThenSetAll(M value) { M[][] l = {{value}}; setAll(l); }
                    void localThenSetRow(M value) { M[][] l = {{value}}; setRow(l[0]); }
                    void castRow(Object value) { M[][] l = new M[1][]; l[0] = (M[]) value; l[0][0] = null; }
                }
            }
            """;

    // the objects that are modified; everything else is only stored. ('localThenClearAll' is cautious in either mode: the
    // callee writes a slot of a row only)
    private static final Set<String> MODIFIED = Set.of("castRow", "localElement", "localRow", "localThenClearAll",
            "localThenSetAll", "localThenSetRow", "storeMThenCall", "storeMThenField", "storeRowThenElement",
            "storeRowThenSlot", "storeThenIndex", "storeThenSetRow", "viaRowThenField", "viaRowThenRow");
    /*
     Wrong: both do modify value. A gap of its own, in either mode and with either rule: the loop variable of a for-each
     over an array of arrays has no link to that array ('for (M[] row : a) row[0].i = 3' leaves a unmodified). Before
     #301, the false alarm at the store hid it here.
     */
    private static final Set<String> MISSED = Set.of("storeThenLoopField", "storeThenLoops");

    @DisplayName("production configuration")
    @Test
    public void modReach() throws IOException {
        check(true);
    }

    @DisplayName("fixpoint mode")
    @Test
    public void fixpoint() throws IOException {
        // this mode does not see 'ms[k][0]' as the object stored at 'ms[r][c]' either
        check(false, "storeThenIndex");
    }

    private void check(boolean modReach, String... missed) throws IOException {
        Map<String, Boolean> actual = unmodified(modReach);
        assertTrue(actual.keySet().containsAll(MISSED));
        Map<String, Boolean> expected = new TreeMap<>();
        actual.keySet().forEach(m -> expected.put(m, !MODIFIED.contains(m) || List.of(missed).contains(m)));
        assertEquals(expected.toString(), actual.toString());
    }

    private Map<String, Boolean> unmodified(boolean modReach) throws IOException {
        AnalyzerBundle bundle = buildAnalyzerBundle();
        TypeInfo X = bundle.javaInspector().parse("a.b.X", INPUT);
        List<Info> ao = bundle.prepAnalyzer().doPrimaryType(X);
        IteratingAnalyzer analyzer = new IteratingAnalyzerImpl(bundle.javaInspector(),
                new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                        .setModificationViaReachability(modReach).build());
        analyzer.analyze(ao);
        Map<String, Boolean> result = new TreeMap<>();
        X.recursiveSubTypeStream().flatMap(TypeInfo::methodStream).forEach(m -> {
            for (ParameterInfo pi : m.parameters()) {
                if ("value".equals(pi.name())) result.put(m.name(), pi.isUnmodified());
            }
        });
        return result;
    }
}
