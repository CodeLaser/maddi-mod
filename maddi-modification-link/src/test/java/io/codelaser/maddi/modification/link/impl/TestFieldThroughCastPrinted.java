package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/**
 * CodeLaser/maddi-mod#214: two fields of one name, read through casts of one variable, are two variables and print
 * apart: the field that the variable's own type does not have prints with its cast. A field of the declared type
 * and a field read through a pattern variable print as before. Gate NOCASTPRINT.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class TestFieldThroughCastPrinted extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            class C {
                interface Elem { }
                static class A implements Elem { String description; String description() { return description; } }
                static class B implements Elem { String description; String description() { return description; } }
                static class Sub extends A { }
                static String m1(Elem element) {
                    if (element instanceof A) return ((A) element).description();
                    if (element instanceof B) return ((B) element).description();
                    return null;
                }
                static String m2(Elem element) {
                    if (element instanceof A) return ((A) element).description;
                    return ((B) element).description;
                }
                static class P implements Elem { private final String description; P(String d) { description = d; } String description() { return description; } }
                static class Q implements Elem {
                    private final String description; private final List<String> values;
                    Q(String d, List<String> v) { description = d; values = v; }
                    String description() { return description; }
                    List<String> values() { return values; }
                }
                static Map<String, Object> typed(String type, String description) {
                    Map<String, Object> map = new LinkedHashMap<>();
                    map.put("type", type);
                    if (description != null) map.put("description", description);
                    return map;
                }
                static Map<String, Object> toMapCast(Elem element) {
                    if (element instanceof Q) {
                        Map<String, Object> map = typed("string", ((Q) element).description());
                        map.put("enum", new ArrayList<>(((Q) element).values()));
                        return map;
                    }
                    if (element instanceof P) return typed("string", ((P) element).description());
                    return null;
                }
                static String declared(Sub sub) { return sub.description; }
                static String pattern(Elem element) {
                    if (element instanceof A a) return a.description;
                    return null;
                }
            }
            """;

    private Map<String, String> cache;

    private String mlv(String name) {
        if (cache == null) {
            TypeInfo c = javaInspector.parse("a.b.C", INPUT);
            new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(c);
            LinkComputerImpl lc = new LinkComputerImpl(javaInspector);
            cache = new HashMap<>();
            c.recursiveSubTypeStream().flatMap(TypeInfo::constructorAndMethodStream)
                    .forEach(m -> cache.put(m.name(), lc.doMethod(m).toString()));
        }
        return cache.get(name);
    }

    @Test
    public void test() {
        boolean off = System.getenv("NOCASTPRINT") != null;
        assertEquals(off ? "[-] --> m1←$_ce0,m1←0:element.description,m1←0:element.description"
                : "[-] --> m1←$_ce0,m1←((A)0:element).description,m1←((B)0:element).description", mlv("m1"));
        assertEquals(off ? "[-] --> m2←0:element.description,m2←0:element.description"
                : "[-] --> m2←((A)0:element).description,m2←((B)0:element).description", mlv("m2"));
        // with NOCASTPRINT, the graph's duplicate-name check (on in Options.TEST) failed on toMapCast:
        // 'colliding: toMapCast:0.description@'. Its constants print with an identity, so only the two spellings are pinned.
        String toMapCast = mlv("toMapCast");
        assertTrue(toMapCast.contains("((P)0:element).description∩((Q)0:element).description"), toMapCast);
        assertEquals("[-] --> declared←0:sub.description", mlv("declared"));
        // the binding 'a' is one object with 'element'; the field read through it is spelled as part of element
        assertEquals("[-] --> pattern←$_ce0,pattern≺0:element", mlv("pattern"));
    }
}
