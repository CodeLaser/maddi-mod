package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;

/** CodeLaser/maddi-mod#305: 'h.rec(x, list)' links x to list when rec stores one in the other, whatever h is. */
public class TestArgumentLinks extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.LinkedList;
            import java.util.List;
            class X {
                static class B { int n; }
                static class H {
                    final int z = 3;
                    void rec(B root, List<B> lst) { lst.add(root); }
                    static void rs(B root, List<B> lst) { lst.add(root); }
                    void all(List<B> lst, B... bs) { for (B b : bs) { lst.add(b); } }
                    static void allStatic(List<B> lst, B... bs) { for (B b : bs) { lst.add(b); } }
                }
                final H h = new H();
                B first;
                static void viaStatic(B x) { List<B> l = new LinkedList<>(); H.rs(x, l); l.get(0).n = 3; }
                static void viaParameter(B x, H h) { List<B> l = new LinkedList<>(); h.rec(x, l); l.get(0).n = 3; }
                void viaField(B x) { List<B> l = new LinkedList<>(); h.rec(x, l); l.get(0).n = 3; }
                static void viaNew(B x) { List<B> l = new LinkedList<>(); new H().rec(x, l); l.get(0).n = 3; }
                static void store(B x, List<B> l, H h) { h.rec(x, l); }
                static void varargs(B x, B y, List<B> l, H h) { h.all(l, x, y); }
                static void varargsStatic(B x, B y, List<B> l) { H.allStatic(l, x, y); }
                List<B> result() { List<B> res = new LinkedList<>(); h.rec(first, res); return res; }
            }
            """;

    @DisplayName("a call on an object links its arguments to each other")
    @Test
    public void test() {
        assertEquals("""
                viaStatic [-] --> - modified 0:x
                viaParameter [-, -] --> - modified 0:x
                viaField [-] --> - modified 0:x
                viaNew [-] --> - modified 0:x
                store [0:x∈1:l*.§es, 1:l*.§es∋0:x, -] --> - modified 1:l
                varargs [0:x.§$s~1:y.§$s,0:x.§$s~2:l*.§es, 1:y.§$s~0:x.§$s,1:y.§$s~2:l*.§es, 2:l*.§es~0:x.§$s,2:l*.§es~1:y.§$s, -] --> - modified 2:l
                varargsStatic [0:x.§$s~1:y.§$s,0:x.§$s~2:l*.§es, 1:y.§$s~0:x.§$s,1:y.§$s~2:l*.§es, 2:l*.§es~0:x.§$s,2:l*.§es~1:y.§$s] --> - modified 2:l
                result [] --> result.§es∋this.first modified\s\
                """, links(true));
    }

    private String links(boolean argumentLinks) {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        boolean before = LinkMethodCall.ARGUMENT_LINKS;
        LinkMethodCall.ARGUMENT_LINKS = argumentLinks;
        try {
            new LinkComputerImpl(javaInspector).doPrimaryType(X);
        } finally {
            LinkMethodCall.ARGUMENT_LINKS = before;
        }
        return X.methods().stream().map(m -> {
            MethodLinkedVariables mlv = m.analysis()
                    .getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS, MethodLinkedVariablesImpl.class);
            return m.name() + " " + mlv + " modified " + mlv.sortedModifiedString().replaceAll("a\\.b\\.X\\.\\w+\\([^)]*\\):", "");
        }).collect(Collectors.joining("\n"));
    }

    @DisplayName("without it, only the static call does")
    @Test
    public void without() {
        assertEquals("""
                viaStatic [-] --> - modified 0:x
                viaParameter [-, -] --> - modified\s
                viaField [-] --> - modified\s
                viaNew [-] --> - modified\s
                store [-, -, -] --> - modified 1:l
                varargs [-, -, -, -] --> - modified 2:l
                varargsStatic [0:x.§$s~1:y.§$s,0:x.§$s~2:l*.§es, 1:y.§$s~0:x.§$s,1:y.§$s~2:l*.§es, 2:l*.§es~0:x.§$s,2:l*.§es~1:y.§$s] --> - modified 2:l
                result [] --> - modified\s\
                """, links(false));
    }
}
