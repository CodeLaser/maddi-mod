package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * CodeLaser/maddi-mod#285: a method that hit the work ceiling twice in a row is not computed again up to the ceiling; one
 * that comes through in between starts counting from zero.
 */
public class TestTripMemory extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package PACKAGE;
            class X {
                static class N { N next; }
                N field;
                N store(N n) { this.field = n; return n; }
            }
            """;

    private int count;
    private final boolean before = LinkComputerImpl.tripMemory;
    private final boolean onTrip = ExportCollapse.OBJECTS_ON_TRIP;

    @AfterEach
    public void reset() {
        LinkComputerImpl.DEGRADE_FOR_TESTING = null;
        LinkComputerImpl.tripMemory = before;
        ExportCollapse.OBJECTS_ON_TRIP = onTrip;
    }

    // 'T': the computation is made to trip, '.': it is left alone, 'F': the trips are forgotten first; the summary after the last one
    private String after(String attempts) {
        // a type can be parsed once only
        String pkg = "a.b" + ++count;
        TypeInfo X = javaInspector.parse(pkg + ".X", INPUT.replace("PACKAGE", pkg));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        MethodInfo store = X.findUniqueMethod("store", 1);
        LinkComputer linkComputer = new LinkComputerImpl(javaInspector);
        String last = null;
        for (char c : attempts.toCharArray()) {
            if (c == 'F') linkComputer.forgetTrips();
            LinkComputerImpl.DEGRADE_FOR_TESTING = c == 'T' ? store::equals : null;
            last = String.valueOf(linkComputer.doMethod(store)).replace(pkg, "a.b");
        }
        return last;
    }

    @DisplayName("given up after two trips in a row")
    @Test
    public void twice() {
        LinkComputerImpl.tripMemory = true;
        ExportCollapse.OBJECTS_ON_TRIP = false;
        String computed = after(".");
        String shallow = after("T");
        assertNotEquals(computed, shallow);
        assertEquals(computed, after("T."));
        assertEquals(shallow, after("TT."));
        assertEquals(computed, after("T.T."));
        assertEquals(computed, after("TTF"));
    }

    @DisplayName("after two trips in a row, straight to the attempt with the callees at object level")
    @Test
    public void objectLevel() {
        LinkComputerImpl.tripMemory = true;
        ExportCollapse.OBJECTS_ON_TRIP = true;
        assertEquals(after("."), after("TT."));
        assertNotEquals(after("."), after("TT"));
    }

    @DisplayName("without it, computed again every time")
    @Test
    public void off() {
        LinkComputerImpl.tripMemory = false;
        assertEquals(after("."), after("TT."));
    }
}
