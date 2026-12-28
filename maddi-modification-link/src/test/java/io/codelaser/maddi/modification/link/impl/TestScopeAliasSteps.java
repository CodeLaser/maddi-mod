package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * CodeLaser/maddi-mod#334, after timefold's SelectorBasedCompositeMoveTest.buildTwoElemMove, with more asserts: 'buildMove' returns an element of its array,
 * or a new object that holds the array, so that 'move' and 'move.moves[0]' are in one group. The search for other names of a
 * field went round in it, and did not end within hours.
 */
public class TestScopeAliasSteps extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package PACKAGE; import java.util.*;
            class X {
              interface Move<S> { boolean doable(S s); }
              static class Dummy<S> implements Move<S> { public boolean doable(S s) { return true; } }
              static class NoChange<S> implements Move<S> { static final NoChange<?> INSTANCE = new NoChange<>(); static <S> NoChange<S> getInstance() { return (NoChange<S>) INSTANCE; } public boolean doable(S s) { return false; } }
              static class Composite<S> implements Move<S> {
                final Move<S>[] moves;
                @SafeVarargs static <S, M extends Move<S>> Move<S> buildMove(M... moves) { return switch (moves.length) { case 0 -> NoChange.getInstance(); case 1 -> moves[0]; default -> new Composite<>(moves); }; }
                @SafeVarargs Composite(Move<S>... moves) { this.moves = moves; }
                Move<S>[] getMoves() { return moves; }
                public boolean doable(S s) { for (Move<S> m : moves) if (m.doable(s)) return true; return false; }
              }
              static class Assert<T> { final T actual; Assert(T a) { actual = a; } Assert<T> isInstanceOf(Class<?> c) { if (!c.isInstance(actual)) throw new AssertionError(); return this; } }
              static <T> Assert<T> assertThat(T t) { return new Assert<>(t); }
              <S> void two() {
                Move<S> first = (Move<S>) new Dummy<S>();
                Move<S> second = NoChange.getInstance();
                var move = Composite.buildMove(first, second);
                assertThat(move).isInstanceOf(Composite.class);
                assertThat(((Composite<S>) move).getMoves()[0]).isInstanceOf(Dummy.class);
                assertThat(((Composite<S>) move).getMoves()[1]).isInstanceOf(NoChange.class);
                assertThat(move).isInstanceOf(Composite.class);
                assertThat(((Composite<S>) move).getMoves()[0]).isInstanceOf(Dummy.class);
                assertThat(((Composite<S>) move).getMoves()[1]).isInstanceOf(NoChange.class);
                move = Composite.buildMove(first, second);
                assertThat(move).isInstanceOf(Composite.class);
                assertThat(((Composite<S>) move).getMoves()[0]).isInstanceOf(Dummy.class);
                assertThat(((Composite<S>) move).getMoves()[1]).isInstanceOf(NoChange.class);
                assertThat(move).isInstanceOf(Composite.class);
                assertThat(((Composite<S>) move).getMoves()[0]).isInstanceOf(Dummy.class);
                assertThat(((Composite<S>) move).getMoves()[1]).isInstanceOf(NoChange.class);
              }
            }
            """;

    private final int before = WriteLinksAndModification.maxScopeAliasSteps;

    @AfterEach
    public void reset() {
        WriteLinksAndModification.maxScopeAliasSteps = before;
    }

    @DisplayName("the walk through a group with a cycle ends")
    @Timeout(120)
    @Test
    public void test() {
        WriteLinksAndModification.maxScopeAliasSteps = 10_000;
        TypeInfo X = javaInspector.parse("a.b.X", INPUT.replace("PACKAGE", "a.b"));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        assertEquals("[] --> -", new LinkComputerImpl(javaInspector).doMethod(X.findUniqueMethod("two", 0)).toString());
    }
}
