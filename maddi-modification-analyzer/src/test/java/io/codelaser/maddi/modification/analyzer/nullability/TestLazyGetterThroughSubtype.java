package io.codelaser.maddi.modification.analyzer.nullability;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

/**
 * A lazy getter over a nullable field, reached through a subtype: the shape of Guava's {@code ImmutableMap.keySet()}
 * and {@code createKeySet()}. The getter never returns null; a subtype's factory returns the outer object's getter.
 * Since a real field seen through a subtype is its declaration (the link engine's decision 26), the links of those
 * calls name the field itself, and its null must not reach what the getter returns.
 */
public class TestLazyGetterThroughSubtype extends NullabilityFixtures {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            abstract class M {
                private Object keys;
                Object keys() { Object result = keys; return result == null ? keys = createKeys() : result; }
                abstract Object createKeys();
                static final class Regular extends M {
                    Object createKeys() { return new Object(); }
                    Object viaSub() { return keys(); }
                }
                M asView() {
                    return new M() {
                        Object createKeys() { return M.this.keys(); }
                    };
                }
                static Object read(Regular r) { return r.keys(); }
            }
            """;

    /*
     Guava's two shapes, under the Kotlin policy the translation runs with: the caches are annotated nullable.
     MapViewOfValuesAsSingletonSets.createKeySet() returns 'ImmutableMap.this.keySet()' (View.createKeys), and
     ImmutableSortedMap's constructor is handed 'keySet.descendingSet()', another lazy cache (SortedMap.descending).
     */
    @Language("java")
    private static final String GUAVA_SHAPES = """
            package a.b;
            import io.codelaser.maddi.annotation.Nullable;
            abstract class G {
                private @Nullable Object keys;
                Object keys() { Object result = keys; return result == null ? keys = createKeys() : result; }
                abstract Object createKeys();
                static final class Regular extends G {
                    Object createKeys() { return new Object(); }
                }
                final class View extends G {
                    Object createKeys() { return G.this.keys(); }
                }
                abstract static class SortedSet {
                    private @Nullable SortedSet descending;
                    SortedSet descendingSet() {
                        SortedSet result = descending;
                        if (result == null) { result = descending = createDescending(); result.descending = this; }
                        return result;
                    }
                    abstract SortedSet createDescending();
                }
                static final class RegularSortedSet extends SortedSet {
                    SortedSet createDescending() { return new RegularSortedSet(); }
                }
                static final class SortedMap {
                    private final RegularSortedSet keySet;
                    SortedMap(RegularSortedSet keySet) { this.keySet = keySet; }
                    RegularSortedSet keySet() { return keySet; }
                    SortedMap descending() { return new SortedMap((RegularSortedSet) keySet.descendingSet()); }
                }
            }
            """;

    @Test
    public void guavaShapes() {
        Report report = run("a.b.G", GUAVA_SHAPES, Policy.KOTLIN);
        Map<String, String> byLabel = report.verdicts().entrySet().stream()
                .collect(Collectors.toMap(e -> label(e.getKey()), e -> k(e.getValue()), (a, b) -> a + "/" + b));
        System.out.println("GUAVASHAPES " + new TreeMap<>(byLabel));
        assertEquals("Object?", byLabel.get("keys"));
        assertEquals("Object", byLabel.get("keys()"));
        assertEquals("Object/Object/Object", byLabel.get("createKeys()"));
        assertEquals("SortedSet", byLabel.get("descendingSet()"));
        assertEquals("RegularSortedSet", byLabel.get("keySet()"));
    }

    @Test
    public void test() {
        Report report = run("a.b.M", INPUT, Policy.KOTLIN);
        System.out.println(explain(report));
        Map<String, String> byLabel = report.verdicts().entrySet().stream()
                .collect(Collectors.toMap(e -> label(e.getKey()), e -> k(e.getValue()), (a, b) -> a + "/" + b));
        System.out.println("LAZYSUB " + new TreeMap<>(byLabel));
        assertEquals("Object?", byLabel.get("keys"));
        // with REALFIELDKEEP=none the next two hold and keys() does not: the copy of the field owned by Regular
        // was another node than M.keys. With the declaration, all three are 'Object?', by 'x <- M.keys'.
        assertEquals("Object", byLabel.get("viaSub()"));
        assertEquals("Object", byLabel.get("read()"));
        assertEquals("Object", byLabel.get("keys()"));
    }
}
