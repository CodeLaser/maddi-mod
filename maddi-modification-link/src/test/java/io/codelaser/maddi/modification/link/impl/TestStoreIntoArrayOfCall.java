package io.codelaser.maddi.modification.link.impl;
import static org.junit.jupiter.api.Assertions.assertEquals;
import java.util.HashMap;
import java.util.Map;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;
/**
 * #236: a store into an element of an array that is an expression's result ('getArray(null, a)[0] = 1') modifies
 * that result, and through its links the argument it may be, as a store into a field of one does
 * ('requireNonNull(tail).next = node'). Gate NOEXPRESSIONSCOPEARRAY.
 */
public class TestStoreIntoArrayOfCall extends CommonTest {
    private static final String INPUT = """
            package a.b;
            public class X {
                static int[] getArray(String k, int[] d) { return k == null ? d : new int[1]; }
                static int[] same(int[] d) { return d; }
                static void array(int[] a) { getArray(null, a)[0] = 1; }
                static void viaLocal(int[] a) { int[] r = getArray(null, a); r[0] = 1; }
                static void viaSame(int[] a) { same(a)[0] = 1; }
                static void direct(int[] a) { a[0] = 1; }
            }
            """;
    private Map<String, String> cache;

    private String mlv(String name) {
        if (cache == null) {
            TypeInfo c = javaInspector.parse("a.b.X", INPUT);
            new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(c);
            LinkComputerImpl lc = new LinkComputerImpl(javaInspector);
            cache = new HashMap<>();
            c.methodStream().forEach(m -> {
                MethodLinkedVariables mlv = lc.doMethod(m);
                cache.put(m.name(), mlv + "  MOD[" + mlv.sortedModifiedString() + "]");
            });
        }
        return cache.get(name);
    }

    @DisplayName("a store into the array a call may return: the argument is modified")
    @Test
    public void array() {
        // was 'MOD[]'
        assertEquals("[-] --> -  MOD[a.b.X.array(int[]):0:a]", mlv("array"));
    }

    @DisplayName("the same through a method that always returns its argument")
    @Test
    public void viaSame() {
        // was 'MOD[]'
        assertEquals("[-] --> -  MOD[a.b.X.viaSame(int[]):0:a]", mlv("viaSame"));
    }

    @DisplayName("the controls: through a local, and directly")
    @Test
    public void controls() {
        assertEquals("[0:a*∋$_ce2,0:a*[0]←$_ce2] --> -  MOD[a.b.X.viaLocal(int[]):0:a]", mlv("viaLocal"));
        assertEquals("[0:a*∋$_ce0,0:a*[0]←$_ce0] --> -  MOD[a.b.X.direct(int[]):0:a]", mlv("direct"));
    }
}
