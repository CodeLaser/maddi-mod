package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/*
 CodeLaser/maddi-mod#342, opt-out NOLOOPOTHER: 'for (..) { r.value = null; r = e; }' modifies e from the second round on.
 */
public class TestLoopOther extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            class X {
                static class N { Object value; N next; void set(Object o) { value = o; } }

                static void store(N e, N f) { N r = f; for (int i = 0; i < 2; i++) { r.value = null; r = e; } }
                static void call(N e, N f) { N r = f; for (int i = 0; i < 2; i++) { r.set(null); r = e; } }
                static void whileLoop(N e, N f) { N r = f; while (true) { r.value = null; if (r.next == null) break; r = e; } }
                static void previous(N e) { N r = null; for (int i = 0; i < 2; i++) { if (r != null) r.value = null; r = e; } }
                static void part(N e, N f) { N r = f; for (int i = 0; i < 2; i++) { r.value = null; r = e.next; } }

                static void before(N e, N f) { N r = f; for (int i = 0; i < 2; i++) { r = e; r.value = null; } }
                static Object read(N e, N f) { N r = f; Object x = null; for (int i = 0; i < 2; i++) { x = r.value; r = e; } return x; }
                static void after(N e, N f) { N r = f; for (int i = 0; i < 2; i++) { r = e; } f.value = null; }

                static void indexed(N[] e) { N r = null; for (int i = 0; i < e.length; i++) { if (r != null) r.value = null; r = e[i]; } }
            }
            """;

    private final boolean before = LinkComputerImpl.SourceMethodComputer.LOOP_OTHER;

    @AfterEach
    public void reset() {
        LinkComputerImpl.SourceMethodComputer.LOOP_OTHER = before;
    }

    // the modified parameters, by method
    private Map<String, String> modified(boolean on) {
        LinkComputerImpl.SourceMethodComputer.LOOP_OTHER = on;
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime).doPrimaryType(X);
        LinkComputer linkComputer = new LinkComputerImpl(javaInspector,
                new LinkComputer.Options.Builder().setRecurse(true).setTrackObjectCreations(true).build());
        Map<String, String> result = new TreeMap<>();
        for (MethodInfo methodInfo : X.methods()) {
            result.put(methodInfo.name(), linkComputer.doMethod(methodInfo).modified().stream()
                    .filter(v -> v instanceof ParameterInfo).map(v -> ((ParameterInfo) v).name()).sorted()
                    .collect(Collectors.joining(",")));
        }
        return result;
    }

    private static final String[] BOTH = {"store", "call", "whileLoop", "part"};

    @Test
    public void on() {
        Map<String, String> modified = modified(true);
        for (String name : BOTH) assertEquals("e,f", modified.get(name), name);
        assertEquals("e", modified.get("previous"));
        same(modified);
    }

    @Test
    public void off() {
        Map<String, String> modified = modified(false);
        for (String name : BOTH) assertEquals("f", modified.get(name), name);
        assertEquals("", modified.get("previous"));
        same(modified);
    }

    private static void same(Map<String, String> modified) {
        assertEquals("e", modified.get("before"));
        assertEquals("", modified.get("read"));
        // too cautious, with and without the rule: r can be either, e and f are not each other (#246)
        assertEquals("e,f", modified.get("after"));
        // not covered: e[i] is another element in the next round
        assertEquals("", modified.get("indexed"));
    }
}
