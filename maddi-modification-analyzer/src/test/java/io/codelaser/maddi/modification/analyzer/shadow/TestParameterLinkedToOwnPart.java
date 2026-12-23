package io.codelaser.maddi.modification.analyzer.shadow;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.IteratingAnalyzer;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/*
 CodeLaser/maddi-mod#297: two parts of one argument that may be the same object ('0:n.left → 0:n.right.left') do not
 make the argument stored in the field 'left': that another method modifies some object's 'left' says nothing about
 this one. 'twice' only reads; it was modifying because of 'clearIt'. Gate OWNPARTISSTORED brings
 the old rule back.
 */
public class TestParameterLinkedToOwnPart extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            public class C {
                interface Ex { }
                static class Fun implements Ex {
                    Ex left; Ex right;
                    void clear() { left = null; right = null; }
                }
                static void clearIt(Fun f) { ((Fun) f.right).clear(); ((Fun) f.left).clear(); }
                static Ex pick(Fun n, int i) { Ex e = n; if (i == 0) e = n.left; if (i == 1) e = n.right; return e; }
                static Ex twice(Fun n, int i) { return pick((Fun) pick(n, i), i); }
                static boolean readTwice(Fun n, int i) { return twice(n, i) == null; }
                // the controls: modified by the method itself, and by way of a field that does hold the argument
                static void clearTwice(Fun n, int i) { ((Fun) pick((Fun) pick(n, i), i)).clear(); }
                static class Keeper {
                    Fun kept;
                    void keep(Fun n) { kept = n; }
                    void clearKept() { kept.clear(); }
                }
                static class ReadingKeeper {
                    Fun kept;
                    void keepToRead(Fun n) { kept = n; }
                    Ex read() { return kept.left; }
                }
            }
            """;

    private static final String EXPECTED = "{clearIt=false, clearTwice=false, keep=false, keepToRead=true, pick=true, "
                                           + "readTwice=true, twice=true}";

    @DisplayName("a parameter with a link between two of its own parts is not stored in a field (MODREACH)")
    @Test
    public void modReach() throws IOException {
        assertEquals(EXPECTED, unmodified(true).toString());
    }

    @DisplayName("... as in the fixpoint mode")
    @Test
    public void fixpoint() throws IOException {
        // the fixpoint mode misses the modification through two picks and a cast, with either rule: a gap of its own
        assertEquals(EXPECTED.replace("clearTwice=false", "clearTwice=true"), unmodified(false).toString());
    }

    private Map<String, Boolean> unmodified(boolean modReach) throws IOException {
        AnalyzerBundle bundle = buildAnalyzerBundle();
        TypeInfo C = bundle.javaInspector().parse("a.b.C", INPUT);
        List<Info> ao = bundle.prepAnalyzer().doPrimaryType(C);
        IteratingAnalyzer analyzer = new IteratingAnalyzerImpl(bundle.javaInspector(),
                new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                        .setModificationViaReachability(modReach).build());
        analyzer.analyze(ao);
        Map<String, Boolean> result = new TreeMap<>();
        C.recursiveSubTypeStream().flatMap(TypeInfo::methodStream).filter(m -> !m.parameters().isEmpty())
                .forEach(m -> result.put(m.name(), m.parameters().getFirst().isUnmodified()));
        return result;
    }
}
