package io.codelaser.maddi.modification.link.impl;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * CodeLaser/maddi-mod#285, opt-in OBJECTSONTRIP=n: a method that runs into the work ceiling is computed once more, with the
 * summaries of its callees at object level, before it is given up.
 */
public class TestObjectsOnTrip extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package PACKAGE;
            import java.util.ArrayList;
            import java.util.List;
            class X {
                static class In { final List<StringBuilder> list = new ArrayList<>(); }
                static class P { final In in = new In(); }
                static List<StringBuilder> listOf(P p) { P q = p; return q.in.list; }
                static void addTo(P to, P from) { to.in.list.addAll(from.in.list); }
                static int read(P p, P other) { return listOf(p).size() + other.in.list.size(); }
                static void viaResult(P p, P other) { listOf(p).add(new StringBuilder()); other.in.list.size(); }
                static void viaArgument(P p, P other) { addTo(p, other); }
            }
            """;

    private int count;
    private final boolean onTrip = ExportCollapse.OBJECTS_ON_TRIP;
    private final int links = ExportCollapse.OBJECTS_ON_TRIP_LINKS;

    @AfterEach
    public void reset() {
        LinkComputerImpl.DEGRADE_FOR_TESTING = null;
        ExportCollapse.OBJECTS_ON_TRIP = onTrip;
        ExportCollapse.OBJECTS_ON_TRIP_LINKS = links;
    }

    private String modifiedParameters(String method, boolean trips, boolean objects) {
        String pkg = "a.o" + ++count;
        TypeInfo X = javaInspector.parse(pkg + ".X", INPUT.replace("PACKAGE", pkg));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        MethodInfo m = X.findUniqueMethod(method, 2);
        ExportCollapse.OBJECTS_ON_TRIP = objects;
        ExportCollapse.OBJECTS_ON_TRIP_LINKS = 0;
        LinkComputerImpl.DEGRADE_FOR_TESTING = trips ? m::equals : null;
        LinkComputer linkComputer = new LinkComputerImpl(javaInspector);
        MethodLinkedVariablesImpl mlv = (MethodLinkedVariablesImpl) linkComputer.doMethod(m);
        String degraded = m.analysis().haveAnalyzedValueFor(PropertyImpl.DEGRADED_ANALYSIS_METHOD) ? " given up" : "";
        return m.parameters().stream().filter(pi -> mlv.modified().contains(pi)).map(pi -> pi.name()).toList() + degraded;
    }

    @DisplayName("given up, everything is modified; with the callees at object level, what the method modifies")
    @Test
    public void test() {
        for (String method : new String[]{"read", "viaResult", "viaArgument"}) {
            assertEquals("[p, other] given up", modifiedParameters(method, true, false), method);
            assertEquals(modifiedParameters(method, false, true), modifiedParameters(method, true, true), method);
        }
        assertEquals("[]", modifiedParameters("read", true, true));
        assertEquals("[p]", modifiedParameters("viaResult", true, true));
        assertEquals("[p]", modifiedParameters("viaArgument", true, true));
    }

    @DisplayName("the content of 'this' keeps its slices: what Map.put stores is what values() returns")
    @Test
    public void slicesOfThis() {
        TypeInfo map = javaInspector.compiledTypesManager().getOrLoad(java.util.Map.class);
        LinkComputer linkComputer = new LinkComputerImpl(javaInspector);
        ExportCollapse.OBJECTS_ON_TRIP_LINKS = 0;
        for (MethodInfo m : new MethodInfo[]{map.findUniqueMethod("put", 2), map.findUniqueMethod("values", 0)}) {
            var details = linkComputer.doMethod(m);
            org.junit.jupiter.api.Assertions.assertTrue(details.toString().contains("[-2]"), details.toString());
            assertEquals(details.toString(), ExportCollapse.calleeAtObjectLevel(details).toString());
        }
    }
}
