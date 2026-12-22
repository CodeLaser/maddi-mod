package io.codelaser.maddi.modification.link.impl;

import static io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.METHOD_LINKS;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import java.util.TreeMap;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/*
 A local that has left scope and a later local of the same name are equal as variables (a local's fully qualified
 name is its name). Withholding the links to "a local that left" (notes section 38, decision 23) withheld every
 link of the second one: in four of these five methods the parameter 'b' had no link at all. Found in review.
 */
public class TestLocalNameReused extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            class X {
                static class Item { Object o; }
                static void loops(List<Item> a, List<Item> b, List<Item> out) {
                    for (Item x : a) { out.add(x); }
                    System.out.println("mid");
                    for (Item x : b) { out.add(x); }
                }
                static void patterns(Object a, Object b, List<Item> out) {
                    if (a instanceof Item t) { out.add(t); }
                    System.out.println("mid");
                    if (b instanceof Item t) { out.add(t); }
                }
                static void adjacent(Object a, Object b, List<Item> out) {
                    if (a instanceof Item t) { out.add(t); }
                    if (b instanceof Item t) { out.add(t); }
                }
                static Item patternReturn(Object a, Object b) {
                    if (a instanceof Item t) { System.out.println(t); }
                    System.out.println("mid");
                    if (b instanceof Item t) { return t; }
                    return null;
                }
                static void tries(List<Item> a, List<Item> b, List<Item> out) {
                    try (Scanner s = new Scanner("x")) { out.addAll(a); }
                    System.out.println("mid");
                    for (Iterator<Item> it = a.iterator(); it.hasNext(); ) { out.add(it.next()); }
                    System.out.println("mid");
                    for (Iterator<Item> it = b.iterator(); it.hasNext(); ) { out.add(it.next()); }
                }
            }
            """;

    @DisplayName("the links of a local that reuses the name of one that left scope")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        new LinkComputerImpl(javaInspector).doPrimaryType(X);
        Map<String, String> links = new TreeMap<>();
        X.methods().forEach(mi -> links.put(mi.name(),
                String.valueOf(mi.analysis().getOrNull(METHOD_LINKS, MethodLinkedVariablesImpl.class))));
        links.forEach((k, v) -> System.out.println("NAMEREUSED\t" + k + "\t" + v));
        // in every mode: the second local's parameter has links
        for (String method : new String[]{"patterns", "adjacent", "loops", "tries"}) {
            org.junit.jupiter.api.Assertions.assertTrue(links.get(method).contains("1:b"), method + ": " + links.get(method));
        }
        org.junit.jupiter.api.Assertions.assertTrue(links.get("patternReturn").contains("patternReturn←1:b"), links.get("patternReturn"));
        if (System.getenv("COMBOLABELS") != null) return; // the exact strings below are those of the other labels
        // the second local's parameter keeps its links
        assertEquals("[0:a∈2:out*.§es, 1:b∈2:out*.§es, 2:out*.§es∋0:a,2:out*.§es∋1:b] --> -", links.get("patterns"));
        assertEquals("[0:a∈2:out*.§es, 1:b∈2:out*.§es, 2:out*.§es∋0:a,2:out*.§es∋1:b] --> -", links.get("adjacent"));
        assertEquals("[-, -] --> patternReturn←$_ce1,patternReturn←1:b", links.get("patternReturn"));
        // 'loops': 'b' linked to 'a' is no naming problem: the distinct-name twin has it too (TestLocalNameTwins). It
        // composes 'a.§es ~ out.§es' and 'out.§es ~ b.§es': '~' (shares elements) is taken as transitive.
        // 'b ~ out', written in the last loop, was missing until CodeLaser/maddi-mod#292
        assertEquals("[0:a.§es~2:out*.§es,0:a.§es~1:b.§es, 1:b.§es~0:a.§es,1:b.§es~2:out*.§es, "
                     + "2:out*.§es~0:a.§es,2:out*.§es~1:b.§es] --> -", links.get("loops"));
        // 'tries': the summary of distinct names, since the locals leave every structure at their block's end
        // (#253 BLOCKENDGROUPS; Bart, 12-20). It was '0:a.§es∩1:b.§es,..,0:a.§m☷1:b.§m,..': the two 'it' as one.
        // 'a ~ b', as in 'loops', since CodeLaser/maddi-mod#292: no longer dropped inside the last loop
        if (io.codelaser.maddi.modification.link.impl.idgraph.IdGraph.BLOCK_END_GROUPS) {
            assertEquals("[0:a.§es~2:out*.§es,0:a.§es~1:b.§es, 1:b.§es~0:a.§es,1:b.§es~2:out*.§es, "
                         + "2:out*.§es~0:a.§es,2:out*.§es~1:b.§es] --> -", links.get("tries"));
        }
    }
}
