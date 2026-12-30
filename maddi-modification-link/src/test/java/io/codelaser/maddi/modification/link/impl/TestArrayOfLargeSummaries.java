package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CodeLaser/maddi-mod#209, reduced from trino's BenchmarkUnnestOperator.createInputPages: elements of an array come from a method
 * whose result holds one object in many fields. Every two field paths that hold the object share an element ('~'), within one
 * element of the array and across all of them. Work of 'pages' on 2026-12-30, the ceiling being 10M, and on 2026-12-26:
 * <pre>
 *   fields  stores       work     2026-12-26   most links written for 'blocks'
 *     2       2        38,168        135,844        94
 *     4       2        94,562        537,103       284
 *     8       2       323,750      2,849,491     1,000
 *    16       2     1,484,387        ceiling     3,776
 *     8       1        94,816        619,768       267
 *     8       3       756,785      7,854,423     2,170
 *     8       4     1,443,176        ceiling     3,788
 *     8      loop     687,074      2,178,012       785
 *    16      loop   3,875,775        ceiling     2,841
 * </pre>
 * Nearly all these links are '~' pairs, so their number is still quadratic in the number of field paths.
 * The assertions are upper limits, 10% above these
 * numbers, which do not vary between runs: lower them when the work goes down.
 */
public class TestArrayOfLargeSummaries extends CommonTest {

    private static String repeat(int n, String separator, java.util.function.IntFunction<String> f) {
        return IntStream.range(0, n).mapToObj(f).collect(Collectors.joining(separator));
    }

    /** stores = 0: one store before, and one in a loop, as in trino */
    private static String input(String pkg, int fields, int stores) {
        String store = stores == 0
                ? """
                blocks[0] = produce(types.get(0), n);
                            for (int j = 1; j < blocks.length; j++) { blocks[j] = produce(types.get(j), n); }"""
                : repeat(stores, "\n            ", i -> "blocks[" + i + "] = produce(types.get(" + i + "), n);");
        return """
                package %s;
                import java.util.*;
                class X {
                    static class Block {
                        %s
                        Block(%s) { %s }
                    }
                    static class Page { Block[] blocks; Page(Block[] b) { blocks = b; } }
                    static Block produce(Object type, int n) { return new Block(%s); }
                    static List<Page> pages(List<Object> types, int n) {
                        List<Page> pages = new ArrayList<>();
                        for (int i = 0; i < n; i++) {
                            Block[] blocks = new Block[types.size()];
                            %s
                            pages.add(new Page(blocks));
                        }
                        return pages;
                    }
                }
                """.formatted(pkg, repeat(fields, " ", i -> "Object[] v" + i + ";"), repeat(fields, ", ", i -> "Object[] a" + i),
                repeat(fields, " ", i -> "v" + i + " = a" + i + ";"), repeat(fields, ", ", _ -> "new Object[]{type}"), store);
    }

    private long work(int fields, int stores) {
        String pkg = "f" + fields + "s" + stores;
        TypeInfo X = javaInspector.parse(pkg + ".X", input(pkg, fields, stores));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        LinkComputerImpl linkComputer = new LinkComputerImpl(javaInspector,
                new LinkComputer.Options.Builder().setRecurse(true).setTrackObjectCreations(true).build());
        MethodInfo pages = X.findUniqueMethod("pages", 2);
        linkComputer.recordWork();
        linkComputer.doMethod(pages);
        LinkComputerImpl.WorkOf workOf = linkComputer.workOf().get(pages.fullyQualifiedName());
        assertFalse(workOf.tripped(), "reached the ceiling");
        assertTrue(workOf.work() > 0);
        return workOf.work();
    }

    private static void atMost(long limit, long work) {
        assertTrue(work <= limit, "work " + work + ", at most " + limit);
    }

    @DisplayName("more fields that hold the same object")
    @Test
    public void fields() {
        atMost(42_000, work(2, 2));
        atMost(105_000, work(4, 2));
        atMost(357_000, work(8, 2));
        atMost(1_633_000, work(16, 2));
    }

    @DisplayName("more elements stored into one array")
    @Test
    public void stores() {
        atMost(105_000, work(8, 1));
        atMost(833_000, work(8, 3));
    }

    @DisplayName("the shape of trino: one store before the loop, one in it")
    @Test
    public void loop() {
        atMost(756_000, work(8, 0));
    }
}
