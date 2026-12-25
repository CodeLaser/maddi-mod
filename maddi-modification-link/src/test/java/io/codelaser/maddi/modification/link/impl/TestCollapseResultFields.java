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
 * CodeLaser/maddi-mod#285, opt-in COLLAPSERESULTFIELDS=k: a summary names at most k fields deep into the returned object.
 */
public class TestCollapseResultFields extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.%s;
            import java.util.ArrayList;
            import java.util.List;
            class X {
                static class C { StringBuilder sb; final List<StringBuilder> list = new ArrayList<>(); }
                static class B { C c; }
                static class A { B b; }
                static A deep(A a, StringBuilder p) { a.b.c.sb = p; return a; }
                static A middle(A a, C p) { a.b.c = p; return a; }
                static B read(A a) { return a.b; }
            }
            """;

    private final int before = ExportCollapse.RESULT_FIELDS;

    @AfterEach
    public void reset() {
        ExportCollapse.RESULT_FIELDS = before;
    }

    @DisplayName("a deeper part of the result: the link goes to the k-th field, and says 'contains'")
    @Test
    public void deep() {
        assertEquals("deep.b.c.sb←0:a.b.c*.sb,deep.b.c.sb←1:p,deep←0:a*,deep.b.c.sb.§m≡0:a.b.c*.sb.§m,"
                     + "deep.b.c.sb.§m≡1:p.§m", result(0, "deep"));
        assertEquals("deep←0:a*,deep.b.c≥0:a.b.c*.sb,deep.b.c≥1:p", result(2, "deep"));
        assertEquals("deep←0:a*,deep.b≥0:a.b.c*.sb,deep.b≥1:p", result(1, "deep"));
        assertEquals(result(0, "deep"), result(3, "deep"));
    }

    @DisplayName("names up to k fields stay, and names of a parameter do")
    @Test
    public void unchanged() {
        assertEquals("middle.b.c←0:a.b*.c,middle.b.c←1:p,middle←0:a*", result(2, "middle"));
        assertEquals("read←0:a.b", result(1, "read"));
    }

    private int count;

    private String result(int fields, String methodName) {
        String links = links(fields, methodName);
        return links.substring(links.indexOf(" --> ") + 5);
    }

    private String links(int fields, String methodName) {
        ExportCollapse.RESULT_FIELDS = fields;
        String name = methodName + fields + "n" + count++;
        TypeInfo X = javaInspector.parse("a." + name + ".X", INPUT.formatted(name));
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        new LinkComputerImpl(javaInspector).doPrimaryType(X);
        return X.methods().stream().filter(m -> methodName.equals(m.name())).findFirst().orElseThrow().analysis()
                .getOrNull(METHOD_LINKS, MethodLinkedVariablesImpl.class).toString();
    }
}
