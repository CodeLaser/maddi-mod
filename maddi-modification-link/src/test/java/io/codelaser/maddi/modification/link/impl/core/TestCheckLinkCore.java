package io.codelaser.maddi.modification.link.impl.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.modification.link.impl.idgraph.JavaLinkCore;

/*
 LINKCORE=check on a few calls. On real methods: the suite with
 LINKCORE=check LINKCORE_CHECKED=io.codelaser.maddi.modification.link.impl.idgraph.JavaLinkCore (no difference), and
 with LINKCORE_CHECKED=...core.WrongLinkCore WRONGCORE=groups|table|order|unserved|degraded (differences; cut short).
 Two Java cores both count in Java's static counters, so with the first TestAlternativeSources fails (2 for 1).
 */
public class TestCheckLinkCore {
    private final List<String> reports = new ArrayList<>();
    private CheckLinkCore core;

    @DisplayName("two times the Java core: nothing to report, and the calls are counted")
    @Test
    public void same() {
        assertElement(new JavaLinkCore());
        assertEquals(List.of(), reports);
        // the 9 of assertElement, the closure at the end, and close
        assertEquals("LINKCHECK total java: 1 graphs, 11 calls compared, 0 graphs different, "
                     + "0 graphs not compared to the end", core.totals());
    }

    @DisplayName("a wrong answer is reported once, with both answers; Java's is the one returned")
    @Test
    public void wrong() {
        assertElement(new WrongLinkCore("table"));
        assertEquals(1, reports.size());
        String report = reports.getFirst();
        assertTrue(report.contains("in a.b.X.method()") && report.contains("type(") && report.contains("java:")
                   && report.contains("other:"), report);
        assertTrue(core.totals().endsWith(" 1 graphs different, 0 graphs not compared to the end"), core.totals());
    }

    @DisplayName("a call that the other core does not serve ends the comparison, and is no difference")
    @Test
    public void notServed() {
        assertElement(new WrongLinkCore("unserved"));
        assertEquals(1, reports.size());
        assertTrue(reports.getFirst().startsWith("LINKCHECK not served by wrong:unserved, first in a.b.X.method(), call ")
                   && reports.getFirst().contains(": element("), reports.getFirst());
        assertTrue(core.totals().endsWith(" 0 graphs different, 1 graphs not compared to the end, not served: element"),
                core.totals());
    }

    @DisplayName("a core that gives up where Java's does not is a difference, not a call that is not served")
    @Test
    public void degraded() {
        assertElement(new WrongLinkCore("degraded"));
        assertEquals(1, reports.size());
        assertTrue(reports.getFirst().startsWith("LINKCHECK difference in a.b.X.method()")
                   && reports.getFirst().contains("throws DegradedAnalysisException EXPANSION_ROUNDS"), reports.getFirst());
        assertTrue(core.totals().endsWith(" 1 graphs different, 0 graphs not compared to the end"), core.totals());
    }

    @DisplayName("a graph on a table of another core is refused")
    @Test
    public void foreignTable() {
        core = new CheckLinkCore(new JavaLinkCore(), new JavaLinkCore(), reports::add);
        assertThrows(IllegalArgumentException.class,
                () -> core.newGraph(new JavaLinkCore().newTable(), false, false, false));
    }

    // an array, an element of it, and the type the check returns for that element
    private void assertElement(LinkCore other) {
        core = new CheckLinkCore(new JavaLinkCore(), other, reports::add);
        CoreTable table = core.newTable();
        table.setMethodName("a.b.X.method()");
        int info = table.typeInfo("a.b.X");
        int plain = table.addType(info, info, 0, 0, new int[0]);
        int array = table.addType(info, info, 1, 0, new int[0]);
        int root = table.addRoot("a", "a", CoreTable.Kind.LOCAL, array, 0, 0);
        int index = table.addRoot("i", "i", CoreTable.Kind.LOCAL, plain, 0, 0);
        CoreGraph graph = core.newGraph(table, false, false, false);
        assertEquals(plain, table.type(table.element(root, index, plain)));
        assertEquals(0, graph.size());
        graph.close();
    }
}
