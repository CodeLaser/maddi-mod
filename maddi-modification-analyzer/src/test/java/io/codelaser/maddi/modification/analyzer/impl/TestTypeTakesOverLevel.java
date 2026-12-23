package io.codelaser.maddi.modification.analyzer.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl.IndependentImpl;

/**
 * A type takes over the level of its methods' and parameters' independence, not what a parameter says about the return
 * value: the guard on a type's value (AnnotationToProperty) rejects that. Seen on guava's Predicate with an experimental
 * link rule; no example without it is known.
 */
public class TestTypeTakesOverLevel {

    @Test
    public void test() {
        for (int level = 0; level <= 2; level++) {
            Value.Independent returned = new IndependentImpl(level, Map.of(-1, 0), List.of());
            assertEquals(new IndependentImpl(level, Map.of(), List.of()), TypeIndependentAnalyzerImpl.forType(returned));
        }
        assertSame(IndependentImpl.INDEPENDENT_HC, TypeIndependentAnalyzerImpl.forType(IndependentImpl.INDEPENDENT_HC));
    }
}
