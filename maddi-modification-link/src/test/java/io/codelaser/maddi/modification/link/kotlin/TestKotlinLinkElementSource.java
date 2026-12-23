package io.codelaser.maddi.modification.link.kotlin;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.modification.link.impl.LinkMethodCall;

/** CodeLaser/maddi-mod#304, cause 2: what the function of a Kotlin 'map' returns comes from the collection's elements. */
public class TestKotlinLinkElementSource extends CommonKotlinLinkTest {

    @Language("kotlin")
    private static final String KOTLIN = """
            package k
            class Part(var n: Int)
            class Box(val part: Part)
            class X {
                fun mapField(boxes: List<Box>): List<Part> = boxes.map { it.part }
                fun mapSelf(boxes: List<Box>): List<Box> = boxes.map { it }
                fun mapNew(boxes: List<Box>): List<Part> = boxes.map { Part(it.part.n) }
                fun mapLength(boxes: List<Box>): List<Int> = boxes.map { it.part.n }
                fun mapNotNull(boxes: List<Box>): List<Part> = boxes.mapNotNull { it.part }
                fun mapIndexed(boxes: List<Box>): List<Part> = boxes.mapIndexed { i, b -> b.part }
                fun mapSet(boxes: List<Box>): Set<Part> = boxes.filter { it.part.n > 0 }.map { it.part }.toMutableSet()
                fun flat(boxes: List<List<Box>>): List<Box> = boxes.flatMap { it }
                fun array(boxes: Array<Box>): List<Part> = boxes.map { it.part }
                fun folded(boxes: List<Box>, p: Part): Part = boxes.fold(p) { acc, b -> b.part }
                fun zipped(boxes: List<Box>, ps: List<Part>): List<Part> = boxes.zip(ps) { b, p -> p }
                fun either(boxes: List<Box>, p: Part): List<Part> = boxes.map { if (it.part.n > 0) it.part else p }
                fun early(boxes: List<Box>): Box? { boxes.map { if (it.part.n > 0) return it; it.part }; return null }
                fun captured(boxes: List<Box>, p: Part): List<Part> = boxes.map { p }
            }
            """;

    @Language("java")
    private static final String JAVA = """
            package j;
            import java.util.List;
            final class X { static class Part { int n; } }
            """;

    private static String links(boolean staticFunctionSource) {
        boolean before = LinkMethodCall.STATIC_FUNCTION_SOURCE;
        LinkMethodCall.STATIC_FUNCTION_SOURCE = staticFunctionSource;
        try {
            Parsed p = link(KOTLIN, JAVA);
            return Stream.of("mapField", "mapSelf", "mapNew", "mapLength", "mapNotNull", "mapIndexed", "mapSet", "flat",
                            "array", "folded", "zipped", "either", "early", "captured")
                    .map(m -> m + " " + p.kotlinLinks(m)).collect(Collectors.joining("\n"));
        } finally {
            LinkMethodCall.STATIC_FUNCTION_SOURCE = before;
        }
    }

    @DisplayName("the result is linked to the collection")
    @Test
    public void test() {
        assertEquals("""
                mapField [-] --> mapField.§es≤0:boxes.§es
                mapSelf [-] --> mapSelf.§es⊆0:boxes.§es,mapSelf.§m←0:boxes.§m
                mapNew [-] --> -
                mapLength [-] --> mapLength.§es≤0:boxes.§es
                mapNotNull [-] --> mapNotNull.§es≤0:boxes.§es
                mapIndexed [-] --> mapIndexed.§es≤0:boxes.§es
                mapSet [-] --> mapSet.§es≤0:boxes.§es
                flat [-] --> -
                array [-] --> array.§es≤0:boxes.§$s
                folded [-, -] --> folded←1:p
                zipped [-, -] --> -
                either [0:boxes.§es≥1:p, 1:p≤0:boxes.§es] --> either.§es≤0:boxes.§es,either.§es∋1:p
                early [-] --> -
                captured [-, -] --> captured.§es∋1:p\
                """, links(true));
    }

    @DisplayName("without it, the elements are lost")
    @Test
    public void without() {
        assertEquals("""
                mapField [-] --> -
                mapSelf [-] --> -
                mapNew [-] --> -
                mapLength [-] --> -
                mapNotNull [-] --> -
                mapIndexed [-] --> -
                mapSet [-] --> -
                flat [-] --> -
                array [-] --> -
                folded [-, -] --> folded←1:p
                zipped [-, -] --> -
                either [-, -] --> -
                early [-] --> -
                captured [-, -] --> -\
                """, links(false));
    }
}
