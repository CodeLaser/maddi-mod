package io.codelaser.maddi.modification.link.impl;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

import static io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.METHOD_LINKS;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * CodeLaser/maddi-mod#285, opt-in COLLAPSETYPEPARAMETERFIELDS: a path in a summary that reads a field of an object known
 * only as a T stops at that object. The link itself stays: the path can come from a cast.
 */
public class TestCollapseTypeParameterFields extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.%s;
            class X {
                static class Cons<T> {
                    T head;
                    Object tail;
                }
                static <T> Object ofElement(Cons<T> s) { return ((Cons<?>) s.head).tail; }
                static <T> Object ofElementObject(Cons<T> s) { return s.head; }
                static <T extends Cons<?>> Object bounded(Cons<T> s) { return s.head.tail; }
                static Object known(Cons<Cons<String>> s) { return s.head.tail; }
            }
            """;

    private final boolean before = ExportCollapse.TYPE_PARAMETER_FIELDS;

    @AfterEach
    public void reset() {
        ExportCollapse.TYPE_PARAMETER_FIELDS = before;
    }

    @DisplayName("a field of a T: the link stays, on the T")
    @Test
    public void test() {
        assertEquals("[-] --> ofElement←0:s.head.tail", links(false, "ofElement"));
        assertEquals("[-] --> ofElement≤0:s.head", links(true, "ofElement"));
    }

    @DisplayName("the T itself, a T with a bound, and a known type stay as they are")
    @Test
    public void others() {
        for (String name : new String[]{"ofElementObject", "bounded", "known"}) {
            String on = links(true, name);
            assertEquals(links(false, name), on);
            if ("known".equals(name)) assertEquals("[-] --> known←0:s.head.tail", on);
        }
    }

    private String links(boolean on, String methodName) {
        ExportCollapse.TYPE_PARAMETER_FIELDS = on;
        String name = methodName.toLowerCase() + (on ? "on" : "off");
        TypeInfo X = javaInspector.parse("a." + name + ".X", INPUT.formatted(name));
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        new LinkComputerImpl(javaInspector).doPrimaryType(X);
        return X.findUniqueMethod(methodName, 1).analysis()
                .getOrNull(METHOD_LINKS, MethodLinkedVariablesImpl.class).toString();
    }
}
