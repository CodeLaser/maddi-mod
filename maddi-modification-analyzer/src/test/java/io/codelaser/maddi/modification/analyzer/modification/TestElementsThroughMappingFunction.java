package io.codelaser.maddi.modification.analyzer.modification;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CodeLaser/maddi-mod#310: what a stream's mapping function hands out is a part of the stream's source when the function
 * returns (a part of) its argument; modifying it modifies the source. Not when the function makes a new object.
 */
public class TestElementsThroughMappingFunction extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            import java.util.stream.Stream;
            public class X {
                static class Item {
                    final StringBuilder text = new StringBuilder();
                    StringBuilder text() { return text; }
                }
                static void map(List<List<StringBuilder>> in) { in.stream().map(l -> l.get(0)).forEach(sb -> sb.setLength(0)); }
                static void mapFindFirst(List<List<StringBuilder>> in) { in.stream().map(l -> l.get(0)).findFirst().get().setLength(0); }
                static void mapLocal(List<List<StringBuilder>> in) {
                    Stream<StringBuilder> s = in.stream().map(l -> l.get(0));
                    s.forEach(sb -> sb.setLength(0));
                }
                static void mapField(List<Item> in) { in.stream().map(i -> i.text).forEach(sb -> sb.setLength(0)); }
                static void mapReference(List<Item> in) { in.stream().map(Item::text).forEach(sb -> sb.setLength(0)); }
                static void mapIdentity(List<StringBuilder> in) { in.stream().map(sb -> sb).forEach(sb -> sb.setLength(0)); }
                static void flatMap(List<List<StringBuilder>> in) { in.stream().flatMap(l -> l.stream()).forEach(sb -> sb.setLength(0)); }
                static void flatMapReference(List<List<StringBuilder>> in) { in.stream().flatMap(List::stream).forEach(sb -> sb.setLength(0)); }
                static void flatMapFindFirst(List<List<StringBuilder>> in) { in.stream().flatMap(l -> l.stream()).findFirst().get().setLength(0); }
                static void findFirst(List<List<StringBuilder>> in) { in.stream().findFirst().get().get(0).setLength(0); }

                static void newMap(List<List<StringBuilder>> in) { in.stream().map(l -> new StringBuilder(l.get(0))).forEach(sb -> sb.setLength(0)); }
                static void newMapCopy(List<List<StringBuilder>> in) { in.stream().map(l -> new ArrayList<>(l)).forEach(l -> l.clear()); }
                static void newMapFindFirst(List<List<StringBuilder>> in) { in.stream().map(l -> new StringBuilder()).findFirst().get().setLength(0); }
                static void newFlatMap(List<List<StringBuilder>> in) { in.stream().flatMap(l -> Stream.of(new StringBuilder())).forEach(sb -> sb.setLength(0)); }
                static void newRead(List<List<StringBuilder>> in) { in.stream().flatMap(l -> l.stream()).forEach(sb -> sb.length()); }
                static void newReadFirst(List<List<StringBuilder>> in) { in.stream().map(l -> l.get(0)).findFirst().get().length(); }
            }
            """;

    @DisplayName("modified, unless the function makes a new object ('new..') or nothing is modified")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> analysisOrder = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(20).setModificationViaReachability(true).build()).analyze(analysisOrder);
        Map<String, Boolean> expected = new TreeMap<>(), actual = new TreeMap<>();
        X.methods().forEach(m -> {
            expected.put(m.name(), !m.name().startsWith("new"));
            actual.put(m.name(), m.parameters().getFirst().isModified());
        });
        assertEquals(16, actual.size());
        assertEquals(expected, actual);
    }

    @Language("java")
    private static final String RECURSIVE = """
            package a.b;
            import java.util.List;
            import java.util.function.Predicate;
            import java.util.stream.Stream;
            public class Y {
                interface Element { Stream<String> names(Predicate<Element> predicate); }
                static class Leaf implements Element {
                    final String name;
                    Leaf(String name) { this.name = name; }
                    public Stream<String> names(Predicate<Element> predicate) { return Stream.of(name); }
                }
                static class Node implements Element {
                    final List<Leaf> leaves;
                    final List<Node> nodes;
                    Node(List<Leaf> leaves, List<Node> nodes) { this.leaves = leaves; this.nodes = nodes; }
                    public Stream<String> names(Predicate<Element> predicate) {
                        if (!predicate.test(this)) return Stream.of();
                        return Stream.of(leaves, nodes).flatMap(List::stream).flatMap(e -> e.names(predicate));
                    }
                }
            }
            """;

    @DisplayName("a method that only reads, and calls itself on the elements through flatMap, modifies nothing")
    @Test
    public void recursive() {
        TypeInfo Y = javaInspector.parse("a.b.Y", RECURSIVE);
        List<Info> analysisOrder = prepWork(Y);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(20).setModificationViaReachability(true).build()).analyze(analysisOrder);
        TypeInfo node = Y.findSubType("Node");
        assertTrue(node.findUniqueMethod("names", 1).isNonModifying());
        assertTrue(Y.findSubType("Element").findUniqueMethod("names", 1).isNonModifying());
        assertTrue(node.getFieldByName("nodes", true).isUnmodified());
        assertTrue(node.getFieldByName("leaves", true).isUnmodified());
    }
}
