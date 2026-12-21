package io.codelaser.maddi.modification.analyzer.modification;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/*
 CodeLaser/maddi-mod#174, the second shape. Two ints copied into different fields of one new object
 ('new Offset(line.position, start)', start read from the builder) made their holders share fields with that
 object, and through it with each other: 'builder ≈ line ≈ this.lines[0]'. 'builder.build()' then modified
 'this.lines', and a method that only reads its own state was modifying. An int is a value, copied: the objects
 that hold the copies share nothing through it.
 */
public class TestPrimitiveCopiesIntoOneObject extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            public class X {
                static class Line { public int position; }
                static class Builder {
                    private int pos;
                    public int length() { return this.pos; }
                    public String build() { this.pos = 0; return ""; }
                }
                static class Offset {
                    public final int position;
                    public final int start;
                    public Offset(int position, int start) { this.position = position; this.start = start; }
                }
                public Line[] lines = new Line[1];
                public String join(Offset[] offsets) {
                    Builder builder = new Builder();
                    int start = builder.length();
                    Line line = this.lines[0];
                    offsets[0] = new Offset(line.position, start);
                    return builder.build();
                }
                public String split(Offset[] offsets) {
                    Builder builder = new Builder();
                    int start = builder.length();
                    Line line = this.lines[0];
                    offsets[0] = new Offset(line.position, 0);
                    offsets[1] = new Offset(0, start);
                    return builder.build();
                }
                // the object itself, not an int of it: the holder is reached, and build2 modifies it
                static class Holder { Line line; Builder builder; Holder(Line l, Builder b) { line = l; builder = b; } }
                public void keep(Holder[] holders) {
                    Line line = this.lines[0];
                    holders[0] = new Holder(line, new Builder());
                    holders[0].line.position = 3;
                }
            }
            """;

    @Test
    public void test() {
        run(false);
    }

    // #263: with the pass, which takes only what Holder's constructor body does at 'new Holder(line, ..)': the
    // modification of the new holder's line reaches this.lines through the local it was read into
    @Test
    public void reachability() {
        run(true);
    }

    private void run(boolean reach) {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(reach).build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String name : List.of("join", "split", "keep")) {
            MethodInfo m = X.findUniqueMethod(name, 1);
            sb.append(name).append(": nonModifying=").append(m.isNonModifying()).append(" parameter unmodified=")
                    .append(m.parameters().getFirst().isUnmodified()).append('\n');
        }
        // 'join: nonModifying=false' before (gate NOPRIMITIVESPINE)
        assertEquals("""
                join: nonModifying=true parameter unmodified=false
                split: nonModifying=true parameter unmodified=false
                keep: nonModifying=false parameter unmodified=false
                """, sb.toString());
    }
}
