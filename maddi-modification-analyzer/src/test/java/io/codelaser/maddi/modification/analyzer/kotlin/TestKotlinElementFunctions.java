package io.codelaser.maddi.modification.analyzer.kotlin;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/*
 CodeLaser/maddi-mod#304: a Kotlin extension function that hands a collection's elements to a lambda which modifies them
 ('parts.filter { p -> p.bump() > 1 }') modifies the content of that collection, as the Java stream does. On the JVM the
 extension is a static method with the collection as its first argument.
 */
public class TestKotlinElementFunctions extends CommonKotlinAnalyzerTest {
    private static final String KOTLIN = """
            package k
            class Part { private var n: Int = 0; fun bump(): Int { n += 1; return n }; fun get(): Int = n }
            class Box(val part: Part, val del: Boolean)
            class Holder(private val part: Part) { fun go(): Int = part.bump() }
            class Bumping(part: Part) { val first: Int = part.bump() }
            object Pop {
                fun wrapped(parts: List<Part>): List<Holder> = parts.map(::Holder)
                fun wrappedInLambda(parts: List<Part>): List<Holder> = parts.map { Holder(it) }
                fun bumpedInConstructor(parts: List<Part>): List<Bumping> = parts.map(::Bumping)
                fun methodReference(parts: List<Part>): List<Int> = parts.map(Part::bump)
                fun viaFilter(parts: List<Part>): List<Part> = parts.filter { p -> p.bump() > 1 }
                fun viaFilterNot(parts: List<Part>): List<Part> = parts.filterNot { p -> p.bump() > 1 }
                fun viaMap(parts: List<Part>): List<Int> = parts.map { p -> p.bump() }
                fun viaAny(parts: List<Part>): Boolean = parts.any { p -> p.bump() > 1 }
                fun viaMapNotNull(parts: List<Part>): List<Int> = parts.mapNotNull { p -> p.bump() }
                fun viaOnEach(parts: List<Part>): List<Part> = parts.onEach { p -> p.bump() }
                fun viaForEachIndexed(parts: List<Part>) { parts.forEachIndexed { i, p -> p.bump() } }
                fun chained(parts: List<Part>): List<Int> = parts.filter { it.get() > 1 }.map { p -> p.bump() }
                fun ofArray(parts: Array<Part>): Boolean = parts.any { p -> p.bump() > 1 }
                fun zipFirst(parts: List<Part>, others: List<Part>): List<Int> = parts.zip(others) { a, b -> a.bump() + b.get() }
                fun zipSecond(parts: List<Part>, others: List<Part>): List<Int> = parts.zip(others) { a, b -> a.get() + b.bump() }
                fun foldResult(parts: List<Part>): Part = parts.fold(Part()) { acc, p -> if (p.get() > 1) acc.bump(); acc }
                fun foldElement(parts: List<Part>): Int = parts.fold(0) { acc, p -> acc + p.bump() }
                fun readAssociate(parts: List<Part>): Map<Int, Int> = parts.associate { p -> p.get() to 1 }
                fun viaStream(parts: List<Part>): Boolean = parts.stream().anyMatch { p -> p.bump() > 1 }
                fun readFilter(parts: List<Part>): List<Part> = parts.filter { p -> p.get() > 1 }
                fun loopFiltered(parts: List<Part>) { for (p in parts.filter { it.get() > 1 }) p.bump() }
                fun loopFilteredSet(parts: List<Part>) { for (p in parts.filter { it.get() > 1 }.toMutableSet()) p.bump() }
                fun loopMapped(boxes: List<Box>) { for (p in boxes.map { it.part }) p.bump() }
                fun loopMappedSet(boxes: List<Box>) { val ps: MutableSet<Part> = boxes.filter { it.del }.map { it.part }.toMutableSet(); for (p in ps) p.bump() }
            }
            """;
    private static final String JAVA = """
            package j;
            import java.util.*;
            import java.util.stream.*;
            final class Part { private int n; int bump() { n += 1; return n; } int get() { return n; } }
            record Box(Part part, boolean del) { }
            final class Pop {
                static List<Part> viaFilter(List<Part> parts) { return parts.stream().filter(p -> p.bump() > 1).collect(Collectors.toList()); }
                static List<Part> viaFilterNot(List<Part> parts) { return parts.stream().filter(p -> !(p.bump() > 1)).collect(Collectors.toList()); }
                static List<Integer> viaMap(List<Part> parts) { return parts.stream().map(p -> p.bump()).collect(Collectors.toList()); }
                static boolean viaAny(List<Part> parts) { return parts.stream().anyMatch(p -> p.bump() > 1); }
                static List<Integer> viaMapNotNull(List<Part> parts) { return parts.stream().map(p -> p.bump()).filter(Objects::nonNull).collect(Collectors.toList()); }
                static List<Part> viaOnEach(List<Part> parts) { parts.forEach(p -> p.bump()); return parts; }
                static void viaForEachIndexed(List<Part> parts) { parts.forEach(p -> p.bump()); }
                static boolean viaStream(List<Part> parts) { return parts.stream().anyMatch(p -> p.bump() > 1); }
                static List<Part> readFilter(List<Part> parts) { return parts.stream().filter(p -> p.get() > 1).collect(Collectors.toList()); }
                static void loopFiltered(List<Part> parts) { for (Part p : parts.stream().filter(q -> q.get() > 1).collect(Collectors.toList())) p.bump(); }
                static void loopFilteredSet(List<Part> parts) { for (Part p : parts.stream().filter(q -> q.get() > 1).collect(Collectors.toSet())) p.bump(); }
                static void loopMapped(List<Box> boxes) { for (Part p : boxes.stream().map(b -> b.part()).collect(Collectors.toList())) p.bump(); }
                static void loopMappedSet(List<Box> boxes) { Set<Part> ps = boxes.stream().filter(b -> b.del()).map(b -> b.part()).collect(Collectors.toSet()); for (Part p : ps) p.bump(); }
            }
            """;

    // the others: the Java counterpart's verdict. 'zipSecond' modifies the elements of 'others' only: cautious for
    // 'parts', and so without the rule (gate NOSTATICELEMENTFUNCTION)
    private static final Map<String, Boolean> KOTLIN_ONLY = new TreeMap<>(Map.of("chained", false, "ofArray", false,
            "zipFirst", false, "zipSecond", false, "foldResult", true, "foldElement", false, "readAssociate", true,
            "wrapped", true, "wrappedInLambda", true)) {{
        put("bumpedInConstructor", false);
        put("methodReference", false);
    }};
    /*
     Wrong, all modified. 'onEach' is 'C extends Iterable<T>', and the Kotlin front end does not load the bound of C. The
     two loops: the elements of 'boxes.map { it.part }' are not linked to those of boxes (#304, cause 2).
     */
    private static final List<String> MISSED = List.of("viaOnEach", "loopMapped", "loopMappedSet");

    @DisplayName("with the reachability pass")
    @Test
    public void modReach() {
        check(true);
    }

    @DisplayName("the fixpoint alone")
    @Test
    public void fixpoint() {
        // this mode does not carry the modification from the result of 'parts.filter { .. }' to parts, nor sees
        // what a property initializer in a constructor does to the constructor's parameter
        check(false, "chained", "bumpedInConstructor");
    }

    private void check(boolean reachability, String... missedToo) {
        Analyzed a = analyze(List.of("X.kt", KOTLIN), List.of("X.java", JAVA), reachability);
        Map<String, Boolean> expected = new TreeMap<>(KOTLIN_ONLY);
        a.javaType("Pop").methods().forEach(m -> expected.put(m.name(), MISSED.contains(m.name())
                                                                        || m.parameters().getFirst().isUnmodified()));
        for (String name : missedToo) expected.put(name, true);
        Map<String, Boolean> actual = new TreeMap<>();
        a.kotlinType("Pop").methods().stream().filter(m -> expected.containsKey(m.name()))
                .forEach(m -> actual.put(m.name(), m.parameters().getFirst().isUnmodified()));
        assertEquals(expected.toString(), actual.toString());
    }
}
