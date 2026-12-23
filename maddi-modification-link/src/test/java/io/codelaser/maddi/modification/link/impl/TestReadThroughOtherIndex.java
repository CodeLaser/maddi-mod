package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.impl.linkgraph.LinkGraph;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/** CodeLaser/maddi-mod#291: an element stored under one name of its index, read under another. Opt-out NOINDEXREAD=1. */
public class TestReadThroughOtherIndex extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            class X {
                static class M { int i; void inc() { i++; } }
                static int id(int i) { return i; }
                // linked to x
                static M same(M x, int key) { M[] l = new M[9]; l[key] = x; return l[key]; }
                static M alias(M x, int key) { M[] l = new M[9]; int k = key; l[k] = x; return l[key]; }
                static M aliasReverse(M x, int key) { M[] l = new M[9]; int k = key; l[key] = x; return l[k]; }
                static M aliasLater(M x, int key) { M[] l = new M[9]; l[key] = x; int k = key; return l[k]; }
                static M aliasTwo(M x, int key) { M[] l = new M[9]; int k = key; int j = k; l[j] = x; return l[key]; }
                static M aliasSiblings(M x, int key) { M[] l = new M[9]; int k = key; int j = key; l[j] = x; return l[k]; }
                static M aliasCall(M x, int key) { M[] l = new M[9]; int k = id(key); l[k] = x; return l[key]; }
                static M overwritten(M x, M y, int key) { M[] l = new M[9]; int k = key; l[key] = y; l[k] = x; return l[key]; }
                static M toLocal(M x, int key) { M[] l = new M[9]; int k = key; l[k] = x; M m = l[key]; return m; }
                static M arrayAndIndex(M x, int key) { M[] l = new M[9]; M[] z = l; int k = key; l[k] = x; return z[key]; }
                static M parameterArray(M x, M[] p, int key) { int k = key; p[k] = x; return p[key]; }
                static M notLast(M x, int key) { M[] l = new M[9]; int k = key; l[k] = x; M m = l[key]; System.out.println(m); return m; }
                // not linked to x
                static M changedBefore(M x, int key) { M[] l = new M[9]; int k = key; k++; l[k] = x; return l[key]; }
                static M changedBetween(M x, int key) { M[] l = new M[9]; int k = key; l[k] = x; k++; return l[k]; }
                static M changedBetweenAdd(M x, int key, int d) { M[] l = new M[9]; int k = key; l[k] = x; k = k + d; return l[k]; }
                static M reassigned(M x, int key, int o) { M[] l = new M[9]; int k = key; l[k] = x; k = o; return l[k]; }
                static M newAlias(M x, int key, int o) { M[] l = new M[9]; int k = key; l[k] = x; k = o; int j = k; return l[j]; }
                static M newAliasInc(M x, int key) { M[] l = new M[9]; int k = key; l[k] = x; k++; int j = k; return l[j]; }
                static M newAliasKey(M x, int key, int o) { M[] l = new M[9]; int k = key; l[k] = x; key = o; int j = key; return l[j]; }
                static M onePath(M x, int key, boolean c) { M[] l = new M[9]; int k = 0; if (c) { k = key; } l[k] = x; return l[key]; }
                static M twoArrays(M x, M y, int key) { M[] l = new M[9]; M[] z = new M[9]; int k = key; l[k] = x; z[k] = y; return z[key]; }
                static M otherIndex(M x, int key, int o) { M[] l = new M[9]; int k = key; l[k] = x; return l[o]; }
                static M keyChanged(M x, int key) { M[] l = new M[9]; int k = key; l[k] = x; key++; return l[key]; }
                static M overwrittenOther(M x, M y, int key) { M[] l = new M[9]; int k = key; l[k] = x; l[key] = y; return l[k]; }
                // linked to x: the slot keeps its value when the name it was stored under changes
                static M nameChanged(M x, int key) { M[] l = new M[9]; int k = key; l[k] = x; k++; return l[key]; }
                static M keyChangedReadK(M x, int key) { M[] l = new M[9]; int k = key; l[key] = x; key++; return l[k]; }
                static M thirdName(M x, int key) { M[] l = new M[9]; int k = key; int j = k; l[k] = x; k++; key++; return l[j]; }
                static M onePathOldName(M x, int key, boolean c) { M[] l = new M[9]; int k = key; l[k] = x; if (c) { k++; } return l[key]; }
                // may still be the slot of x
                static M mayChange(M x, int key, boolean c) { M[] l = new M[9]; int k = key; l[k] = x; if (c) { k++; } return l[k]; }
                static M mayChangeInExpression(M x, int key, boolean c) { M[] l = new M[9]; int k = key; l[k] = x; boolean b = c && k++ > 0; return l[k]; }
                static M mayChangeInTry(M x, int key) { M[] l = new M[9]; int k = key; l[k] = x; try { k = Integer.parseInt("3"); } catch (RuntimeException e) { } return l[k]; }
                // x stays in the array
                static M[] wholeArray(M x, M y, int key) { M[] l = new M[9]; int k = key; l[k] = x; k++; l[k] = y; return l; }
                static M[][] filled(M[] b, int n) { M[][] t = new M[n][n]; for (int u = 0; u < n; u++) { for (int v = 0; v < n; v++) { t[u][v] = b[u]; } } return t; }
                static M[] copied(M[] a) { M[] b = new M[a.length]; int i = 0; while (i < a.length) { b[i] = a[i]; i++; } return b; }
            }
            """;

    private String parameterLinksOfFilled;

    private Map<String, String> returnLinks() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        boolean before = LinkGraph.INDEX_ASSIGNED;
        LinkGraph.INDEX_ASSIGNED = true;
        try {
            new LinkComputerImpl(javaInspector).doPrimaryType(X);
        } finally {
            LinkGraph.INDEX_ASSIGNED = before;
        }
        MethodInfo filled = X.findUniqueMethod("filled", 2);
        parameterLinksOfFilled = filled.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                MethodLinkedVariablesImpl.class).ofParameters().getFirst().toString().replace("filled", "ret");
        return X.methods().stream().filter(m -> !"id".equals(m.name())).collect(Collectors.toMap(MethodInfo::name, m -> {
            String s = m.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                    MethodLinkedVariablesImpl.class).toString();
            return s.substring(s.indexOf("--> ") + 4).replace(m.name(), "ret");
        }, (a, _) -> a, TreeMap::new));
    }

    @DisplayName("what was stored in the slot is read, under any name of the index")
    @Test
    public void test() {
        Map<String, String> links = returnLinks();
        for (String name : List.of("same", "alias", "aliasReverse", "aliasLater", "aliasTwo", "aliasSiblings",
                "aliasCall", "overwritten", "toLocal", "arrayAndIndex", "notLast", "onePath")) {
            assertEquals("ret←0:x", links.get(name), name);
        }
        assertEquals("ret←0:x,ret∈1:p*,ret←1:p*[2:key]", links.get("parameterArray"));
        assertEquals("ret←1:y", links.get("overwrittenOther"));
        assertEquals("ret←1:y", links.get("twoArrays"));
    }

    @DisplayName("another slot is not read")
    @Test
    public void otherSlot() {
        Map<String, String> links = returnLinks();
        for (String name : List.of("changedBefore", "otherIndex", "keyChanged", "newAliasKey")) {
            assertEquals("-", links.get(name), name);
        }
    }

    /*
     CodeLaser/maddi-mod#295: when 'k' gets another value, 'l[k]' is another slot, and the one x was stored in keeps the
     names that are left.
     */
    @DisplayName("the index changes after the store")
    @Test
    public void indexChanges() {
        Map<String, String> links = returnLinks();
        for (String name : List.of("changedBetween", "changedBetweenAdd", "reassigned", "newAlias", "newAliasInc")) {
            assertEquals("-", links.get(name), name);
        }
        for (String name : List.of("nameChanged", "keyChangedReadK", "thirdName", "onePathOldName",
                "mayChange", "mayChangeInExpression", "mayChangeInTry")) {
            assertEquals("ret←0:x", links.get(name), name);
        }
        assertEquals("ret∋0:x,ret∋1:y,ret[2:key]←0:x", links.get("wholeArray"));
        assertEquals("ret~0:a", links.get("copied"));
        // an array in an array: nothing is dropped, the link to b would become '∩', which is no dependence
        assertEquals("0:b~ret", parameterLinksOfFilled);
    }
}
