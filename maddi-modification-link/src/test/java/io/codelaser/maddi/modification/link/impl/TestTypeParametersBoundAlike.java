package io.codelaser.maddi.modification.link.impl;

import static io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.METHOD_LINKS;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/**
 * #200: two type parameters of one owner bound to one type keep their contents apart through a call. For
 * {@code Map.Entry<String, String>} the container is {@code §<$$>} with components {@code §$} (K's content) and
 * {@code §$~2} (V's). {@code getValue()}'s {@code this.§kv.§v} translated to {@code §$} too: another variable than
 * K's (position identity), but with its name, and the vertex table keys vertices by name.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class TestTypeParametersBoundAlike extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            class X {
                static String key(Map.Entry<String, String> e) { return e.getKey(); }
                static String value(Map.Entry<String, String> e) { return e.getValue(); }
                static void swap(Map.Entry<String, String> e, Map<String, String> out) { out.put(e.getValue(), e.getKey()); }
            }
            """;

    private TypeInfo X;
    private LinkComputer tlc;

    private String links(String name) {
        if (X == null) {
            X = javaInspector.parse("a.b.X", INPUT);
            new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
            tlc = new LinkComputerImpl(javaInspector);
        }
        MethodInfo method = X.methodStream().filter(m -> name.equals(m.name())).findFirst().orElseThrow();
        return method.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(method)).toString();
    }

    @DisplayName("getKey and getValue on an Entry<String, String> are its two components")
    @Test
    public void keyAndValue() {
        assertEquals("[-] --> key→0:e.§<$$>.§$", links("key"));
        assertEquals("[-] --> value→0:e.§<$$>.§$~2", links("value"));
    }

    @DisplayName("an entry's value goes into the key slot, its key into the value slot")
    @Test
    public void swap() {
        String s = links("swap");
        assertEquals(true, s.contains("1:out*.§<$$>s[-1]∋0:e.§<$$>.§$~2"), s);
        assertEquals(true, s.contains("1:out*.§<$$>s[-2]∋0:e.§<$$>.§$"), s);
        assertEquals(false, s.contains("1:out*.§<$$>s[-1]∋0:e.§<$$>.§$,"), s);
    }
}
