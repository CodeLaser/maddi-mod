package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.HashMap;
import java.util.Map;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/**
 * CodeLaser/maddi-mod#277: a varargs method's result holds the objects of ALL its arguments. 'of(a, b)' and
 * 'merge(m, n)' linked the result to one argument only (the first for 'V...' through the for-each's 'vs[0]', the last
 * for 'List<V>...' through the array's hidden content), so modifying the result's elements modified one argument. Gate
 * NOVARARGSELEMENTS restores the old translation.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class TestVarargsResultAllArguments extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package demo;
            import java.util.*;
            public class X {
                public static class Todo { public boolean done; public List<String> tags; }
                @SafeVarargs
                public static <V> List<V> of(V... vs) { List<V> r = new ArrayList<>(); for (V v : vs) r.add(v); return r; }
                @SafeVarargs
                public static <V> List<V> ofI(V... vs) {
                    List<V> r = new ArrayList<>();
                    for (int i = 0; i < vs.length; i++) r.add(vs[i]);
                    return r;
                }
                @SafeVarargs
                public static <V> List<V> ofA(V... vs) { return new ArrayList<>(Arrays.asList(vs)); }
                @SafeVarargs
                public static <V> List<V> merge(List<V>... lists) {
                    List<V> r = new ArrayList<>();
                    for (List<V> l : lists) r.addAll(l);
                    return r;
                }
                public static <V> List<V> merge2(List<V> a, List<V> b) { List<V> r = new ArrayList<>(a); r.addAll(b); return r; }

                public static void ofAll(Todo a, Todo b) { List<Todo> c = of(a, b); for (Todo t : c) t.done = true; }
                public static void ofIAll(Todo a, Todo b) { List<Todo> c = ofI(a, b); for (Todo t : c) t.done = true; }
                public static void ofAAll(Todo a, Todo b) { List<Todo> c = ofA(a, b); for (Todo t : c) t.done = true; }
                public static void ofAll3(Todo a, Todo b, Todo d) { List<Todo> c = of(a, b, d); for (Todo t : c) t.done = true; }
                public static void varargsAll(List<Todo> m, List<Todo> n) { List<Todo> c = merge(m, n); for (Todo t : c) t.done = true; }
                public static void varargsOne(List<Todo> m, List<Todo> n) { List<Todo> c = merge(m, n); c.get(0).done = true; }
                public static void twoAll(List<Todo> m, List<Todo> n) { List<Todo> c = merge2(m, n); for (Todo t : c) t.done = true; }
                public static List<Todo> ofOnly(Todo a, Todo b) { return of(a, b); }
                public static List<Todo> mergeOnly(List<Todo> m, List<Todo> n) { return merge(m, n); }
            }
            """;

    private Map<String, String> cache;

    private String mlv(String name) {
        if (cache == null) {
            TypeInfo x = javaInspector.parse("demo.X", INPUT);
            new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(x);
            LinkComputerImpl lc = new LinkComputerImpl(javaInspector);
            cache = new HashMap<>();
            x.recursiveSubTypeStream().flatMap(TypeInfo::constructorAndMethodStream).forEach(m -> {
                var mlv = lc.doMethod(m);
                cache.put(m.name(), (mlv + "  MOD[" + mlv.sortedModifiedString() + "]")
                        .replaceAll("demo\\.X\\.[a-zA-Z0-9]+\\([^)]*\\):", ""));
            });
        }
        return cache.get(name);
    }

    private static final boolean OFF = System.getenv("NOVARARGSELEMENTS") != null;

    @Test
    public void elements() {
        String ab = "[0:a*∩1:b*, 1:b*∩0:a*] --> -  MOD[0:a, 1:b]";
        assertEquals(OFF ? "[-, -] --> -  MOD[0:a]" : ab, mlv("ofAll"));
        assertEquals(OFF ? "[-, -] --> -  MOD[]" : ab, mlv("ofIAll"));
        assertEquals(OFF ? "[-, -] --> -  MOD[1:b]" : ab, mlv("ofAAll"));
        assertEquals(OFF ? "[-, -, -] --> -  MOD[0:a]"
                : "[0:a*∩1:b*,0:a*∩2:d*, 1:b*∩0:a*,1:b*∩2:d*, 2:d*∩0:a*,2:d*∩1:b*] --> -  MOD[0:a, 1:b, 2:d]",
                mlv("ofAll3"));
        assertEquals(OFF ? "[-, -] --> ofOnly.§es∋0:a  MOD[]" : "[-, -] --> ofOnly.§es∋0:a,ofOnly.§es∋1:b  MOD[]",
                mlv("ofOnly"));
    }

    @Test
    public void collections() {
        String mn = "[0:m*.§es∩1:n*.§es, 1:n*.§es∩0:m*.§es] --> -  MOD[0:m, 1:n]";
        assertEquals(OFF ? "[-, -] --> -  MOD[1:n]" : mn, mlv("varargsAll"));
        assertEquals(OFF ? "[-, -] --> -  MOD[1:n]" : mn, mlv("varargsOne"));
        assertEquals("[0:m*.§es~1:n*.§es, 1:n*.§es~0:m*.§es] --> -  MOD[0:m, 1:n]", mlv("twoAll"));
        assertEquals(OFF ? "[-, -] --> mergeOnly.§es∩1:n.§ess  MOD[]"
                : "[0:m.§es∩1:n.§es, 1:n.§es∩0:m.§es] --> mergeOnly.§es∩0:m.§es,mergeOnly.§es∩1:n.§es  MOD[]",
                mlv("mergeOnly"));
    }
}
