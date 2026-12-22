package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/*
 CodeLaser/maddi-mod#294. The links of the branches of a statement are merged one per pair of ends; of two natures the
 stronger one is kept, not the one of the first branch.
 */
public class TestMergeKeepsStrongestLink extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            class X {
                static List<Object> viewFirst(List<Object> a, boolean t) {
                    if (t) { return a.subList(0, 1); } else { return new ArrayList<>(a); }
                }
                static List<Object> copyFirst(List<Object> a, boolean t) {
                    if (t) { return new ArrayList<>(a); } else { return a.subList(0, 1); }
                }
            }
            """;

    @DisplayName("a view in one branch, a copy in the other: the order of the branches makes no difference")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        new LinkComputerImpl(javaInspector).doPrimaryType(X);
        assertEquals("[-, -] --> viewFirst.§es⊆0:a.§es,viewFirst.§m≡0:a.§m", links(X, "viewFirst"));
        assertEquals("[-, -] --> copyFirst.§es⊆0:a.§es,copyFirst.§m≡0:a.§m", links(X, "copyFirst"));
    }

    private static String links(TypeInfo typeInfo, String name) {
        MethodInfo methodInfo = typeInfo.findUniqueMethod(name, 2);
        return methodInfo.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                MethodLinkedVariablesImpl.class).toString();
    }
}
