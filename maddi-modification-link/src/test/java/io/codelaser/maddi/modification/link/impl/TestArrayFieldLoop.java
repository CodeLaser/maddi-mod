package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;

/**
 * Opt-out NOARRAYFIELDLOOP: 'for (S<K, V> s : segments) s.clear()' over an array in a field or a parameter. As soon as a method of
 * S returns one of its type parameters, iterator() and next() named the array's content differently, and the loop variable
 * had no link to the array: guava's LocalCache.clear() came out non-modifying.
 */
public class TestArrayFieldLoop extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.%s;
            class X<K, V> {
                static class S<K, V> {
                    int count;
                    V value;
                    V get(K k) { return value; }
                    void clear() { count = 0; }
                }
                S<K, V>[] segments;
                void field() { for (S<K, V> s : segments) { s.clear(); } }
                static <K, V> void parameter(S<K, V>[] array) { for (S<K, V> s : array) { s.clear(); } }
            }
            """;

    private String loopVariable(String pkg, String method, boolean on) {
        boolean before = LinkComputerImpl.SourceMethodComputer.ARRAY_FIELD_LOOP;
        LinkComputerImpl.SourceMethodComputer.ARRAY_FIELD_LOOP = on;
        try {
            TypeInfo X = javaInspector.parse("a." + pkg + ".X", INPUT.formatted(pkg));
            new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
            new LinkComputerImpl(javaInspector).doPrimaryType(X);
            MethodInfo methodInfo = X.methods().stream().filter(m -> method.equals(m.name())).findFirst().orElseThrow();
            return VariableDataImpl.of(methodInfo.methodBody().statements().getFirst().block().statements().getFirst())
                    .variableInfo("s").linkedVariables().toString();
        } finally {
            LinkComputerImpl.SourceMethodComputer.ARRAY_FIELD_LOOP = before;
        }
    }

    @DisplayName("the loop variable is an element of the array's content")
    @Test
    public void test() {
        assertEquals("s∈this.segments.§t‹java.lang.Iterable›s", loopVariable("on1", "field", true));
        assertEquals("s∈0:array.§t‹java.lang.Iterable›s", loopVariable("on2", "parameter", true));
    }

    @Language("java")
    private static final String STORE = """
            package a.store;
            import java.util.HashMap;
            import java.util.Map;
            class X {
                final Map<String, String> map = new HashMap<>();
                void store(Map.Entry<String, String>[] a) {
                    for (Map.Entry<String, String> e : a) { map.put(e.getKey(), e.getValue()); }
                }
            }
            """;

    // as an element 'a[0]' of the array itself, the entry was in the map, and the parameter dependent
    @DisplayName("what is taken out of the elements and stored does not store the elements")
    @Test
    public void store() {
        boolean before = LinkComputerImpl.SourceMethodComputer.ARRAY_FIELD_LOOP;
        LinkComputerImpl.SourceMethodComputer.ARRAY_FIELD_LOOP = true;
        try {
            TypeInfo X = javaInspector.parse("a.store.X", STORE);
            new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
            new LinkComputerImpl(javaInspector).doPrimaryType(X);
            String links = X.findUniqueMethod("store", 1).analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                    MethodLinkedVariablesImpl.class).toString();
            assertEquals("""
                    [0:a.§t‹java.lang.Iterable›s~this.map*.§<$$>s,0:a.§t‹java.lang.Iterable›s∩this.map*.§<$$>s[-1],\
                    0:a.§t‹java.lang.Iterable›s∩this.map*.§<$$>s[-2]] --> -\
                    """, links);
        } finally {
            LinkComputerImpl.SourceMethodComputer.ARRAY_FIELD_LOOP = before;
        }
    }

    @DisplayName("without it, no link at all")
    @Test
    public void without() {
        assertEquals("-", loopVariable("off1", "field", false));
        assertEquals("-", loopVariable("off2", "parameter", false));
    }
}
