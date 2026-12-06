package io.codelaser.maddi.modification.analyzer.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * The early cutoff compares summaries without source positions (#128): an edit that adds lines above a literal must
 * not make a method read as moved. Since #198 a field of a scope that is no variable carries the scope's short
 * position too ({@code Util.nonVariableScope}); fernflower's {@code Statement.toString(int)} fell back to the cold
 * analysis on it (TestIncrementalFernflower, slowTest gate 47621084390).
 */
public class TestElementSummaryPositions {

    @Test
    public void test() {
        // the literal's own position, then the short one of the field's scope
        assertEquals("methodLinks=[-] --> toString.§m≡stringConstant.§m",
                ElementSummary.withoutPositions("methodLinks=[-] --> toString.§m≡stringConstant@853-70:853-73@853-70.§m"));
        assertEquals(ElementSummary.withoutPositions("x←stringConstant@853-70:853-73@853-70.§m"),
                ElementSummary.withoutPositions("x←stringConstant@855-70:855-73@855-70.§m"));
        // #128's form alone
        assertEquals("x≥stringConstant.§$", ElementSummary.withoutPositions("x≥stringConstant@910-30:910-33.§$"));
        // a constant renamed for its call site keeps the method hash and its relative position: no '@' + digits + '-'
        assertEquals("r←$_ce3@1f2e3d:4-9:4-15", ElementSummary.withoutPositions("r←$_ce3@1f2e3d:4-9:4-15"));
    }
}
