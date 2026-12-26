/*
 * maddi: a modification analyzer for duplication detection and immutability.
 * Copyright 2020-2026, CodeLaser BV, https://github.com/CodeLaser/maddi
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.codelaser.maddi.aapi.parser;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.internal.InternalFutureFailureAccess;

import io.codelaser.maddi.callgraph.ComputeAnalysisOrder;
import io.codelaser.maddi.cst.api.element.SourceSet;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.inspection.api.integration.JavaInspector;
import io.codelaser.maddi.inspection.openjdk.JavaInspectorImpl;
import io.codelaser.maddi.inspection.resource.InputConfigurationImpl;
import io.codelaser.maddi.inspection.resource.SourceSetImpl;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.io.LoadAnalysisResults;

/**
 * Guava's views (CodeLaser/maddi#265): a modification through the result of {@code Lists.transform(p, f)} or
 * {@code table.row(r)} modifies {@code p} or {@code table}; the call and a read through the view do not. The hints
 * state it by the view rows of GUAVA.md, which must survive a recomposition of the hints.
 */
public class TestGuavaViews {
    private static final Path REPORT = Path.of(
            "../../maddi/maddi-aapi-archive/src/main/java/io/codelaser/maddi/aapi/archive/libs/guava/GUAVA.md");

    /** The argument p, the view of it, a modification through the view, a read through the view. */
    private record Case(String parameter, String view, String modify, String read) {
        Case(String parameter, String view) {
            this(parameter, view, "clear()", "size()");
        }
    }

    private static final String MULTIMAP = "Multimap<String, String> p";
    private static final String TABLE = "Table<String, String, String> p";
    private static final String ITERATOR = "Iterator<String> p";

    // an iterator's hasNext() is no read: the JDK's hints say @Modified, a lazy iterator computes its element there
    private static final List<Case> VIEWS = List.of(
            new Case("List<String> p", "Lists.transform(p, x -> x.length())"),
            new Case("List<String> p", "Lists.reverse(p)", "add(\"x\")", "size()"),
            new Case("List<String> p", "Lists.partition(p, 2)", "get(0).clear()", "size()"),
            new Case("Collection<String> p", "Collections2.filter(p, x -> x.isEmpty())"),
            new Case("Set<String> p", "Sets.filter(p, x -> x.isEmpty())"),
            new Case("Map<String, Boolean> p", "Sets.newSetFromMap(p)", "add(\"x\")", "size()"),
            new Case("NavigableSet<String> p", "Sets.subSet(p, Range.closed(\"a\", \"b\"))"),
            new Case("NavigableMap<String, String> p", "Maps.subMap(p, Range.closed(\"a\", \"b\"))"),
            new Case("Set<String> p", "Maps.asMap(p, x -> x.length())"),
            new Case("Map<String, String> p", "Maps.filterKeys(p, x -> x.isEmpty())"),
            new Case("Map<String, String> p", "Maps.transformValues(p, x -> x.length())"),
            new Case("BiMap<String, String> p", "Maps.synchronizedBiMap(p)"),
            new Case(MULTIMAP, "Multimaps.transformValues(p, x -> x.length())"),
            new Case(MULTIMAP, "Multimaps.synchronizedMultimap(p)"),
            new Case(MULTIMAP, "Multimaps.asMap(p)"),
            new Case("Map<String, String> p", "Multimaps.forMap(p)"),
            new Case("Map<String, Collection<String>> p", "Multimaps.newMultimap(p, () -> new ArrayList<>())"),
            new Case("Multiset<String> p", "Multisets.filter(p, x -> x.isEmpty())"),
            new Case(TABLE, "Tables.transpose(p)"),
            new Case("Queue<String> p", "Queues.synchronizedQueue(p)"),
            new Case("Collection<String> p", "Iterables.filter(p, x -> x.isEmpty())", "iterator().remove()",
                    "iterator().hasNext()"),
            new Case("Collection<String> p", "Iterables.concat(p, p)", "iterator().remove()", "iterator().hasNext()"),
            new Case("Collection<String> p", "FluentIterable.from(p)", "iterator().remove()", "toList()"),
            new Case("Collection<String> p", "FluentIterable.from(p).skip(1)", "iterator().remove()", "toSet()"),
            new Case(ITERATOR, "Iterators.transform(p, x -> x.length())", "next()", "getClass()"),
            new Case(ITERATOR, "Iterators.limit(p, 2)", "next()", "getClass()"),
            new Case(ITERATOR, "Iterators.unmodifiableIterator(p)", "next()", "getClass()"),
            new Case(MULTIMAP, "p.asMap()"), new Case(MULTIMAP, "p.get(\"a\")"),
            new Case("ListMultimap<String, String> p", "p.asMap()"),
            new Case("TreeMultimap<String, String> p", "p.get(\"a\")"),
            new Case(TABLE, "p.row(\"a\")"), new Case(TABLE, "p.column(\"a\")"), new Case(TABLE, "p.rowMap()"),
            new Case("HashBiMap<String, String> p", "p.inverse()"),
            new Case("HashBiMap<String, String> p", "p.keySet()"),
            new Case("Multiset<String> p", "p.elementSet()"),
            new Case("SortedMultiset<String> p", "p.descendingMultiset()"),
            new Case("RangeSet<Integer> p", "p.subRangeSet(Range.closed(1, 2))", "clear()", "isEmpty()"),
            new Case("RangeMap<Integer, String> p", "p.subRangeMap(Range.closed(1, 2))", "clear()", "span()"));

    private static final List<Case> COPIES = List.of(
            new Case("List<String> p", "Lists.newArrayList(p)"),
            new Case("Set<String> p", "Sets.newHashSet(p)"),
            new Case("Collection<String> p", "HashMultiset.create(p)"),
            new Case("Map<String, String> p", "Maps.newHashMap(p)"));

    /** An object's own iterators: what modifies through them; a loop does not, though next() modifies the iterator. */
    private static final List<Case> ITERATORS = List.of(
            iterator("Multiset<String> p", "p.iterator()"), iterator("SortedMultiset<String> p", "p.iterator()"),
            iterator("TreeMultiset<String> p", "p.iterator()"), iterator("ConcurrentHashMultiset<String> p", "p.iterator()"),
            iterator("EnumMultiset<Thread.State> p", "p.iterator()"),
            iterator("MinMaxPriorityQueue<String> p", "p.iterator()"),
            iterator("ForwardingCollection<String> p", "p.iterator()"),
            iterator("ForwardingDeque<String> p", "p.descendingIterator()"),
            iterator("ForwardingNavigableSet<String> p", "p.descendingIterator()"),
            iterator("ForwardingList<String> p", "p.listIterator()"),
            new Case("ForwardingList<String> p", "p.listIterator(1)", "set(\"x\")", "next()"),
            new Case("ForwardingList<String> p", "p.listIterator()", "add(\"x\")", "previous()"));

    private static Case iterator(String parameter, String view) {
        return new Case(parameter, view, "remove()", "next()");
    }

    private static JavaInspector javaInspector;
    private static TypeInfo client;

    @BeforeAll
    public static void beforeAll(@TempDir Path tmp) throws IOException {
        StringBuilder sb = new StringBuilder("package a;\nimport java.util.*;\nimport com.google.common.collect.*;\nclass X {\n");
        for (int i = 0; i < VIEWS.size(); i++) methods(sb, "view" + i, VIEWS.get(i));
        for (int i = 0; i < COPIES.size(); i++) methods(sb, "copy" + i, COPIES.get(i));
        for (int i = 0; i < ITERATORS.size(); i++) methods(sb, "iterator" + i, ITERATORS.get(i));
        sb.append("static void loop(Multiset<String> p) { for (String s : p) System.out.println(s); }\n");
        Path sources = Files.createDirectories(tmp.resolve("src"));
        Files.writeString(Files.createDirectories(sources.resolve("a")).resolve("X.java"), sb.append("}\n"));

        SourceSet guava = SourceSetImpl.sourceSetOf(ImmutableList.class);
        SourceSet failureAccess = SourceSetImpl.sourceSetOf(InternalFutureFailureAccess.class);
        SourceSet main = new SourceSetImpl.Builder().setName("main").setSourceDirectories(List.of(sources))
                .setUri(sources.toUri()).setDependencies(List.of(guava, failureAccess)).build();
        javaInspector = new JavaInspectorImpl(true, false);
        javaInspector.initialize(new InputConfigurationImpl.Builder().addSourceSets(main)
                .addClassPath(InputConfigurationImpl.DEFAULT_MODULES)
                .addClassPathParts(guava, failureAccess).build());
        var types = javaInspector.parse(Map.of(), JavaInspectorImpl.DETAILED_SOURCES).parseResult().primaryTypes();
        new LoadAnalysisResults(javaInspector.runtime(), main).go(LoadAnalysisResults.ANALYZED_RESULTS);
        var callGraph = new PrepAnalyzer(javaInspector.runtime()).doPrimaryTypesReturnGraph(Set.copyOf(types));
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(20)
                .setModificationViaReachability(true).build()).analyze(new ComputeAnalysisOrder().go(callGraph));
        client = types.iterator().next();
    }

    private static void methods(StringBuilder sb, String name, Case c) {
        sb.append("""
                static void %1$sLocal(%2$s) { var v = %3$s; v.%4$s; }
                static void %1$sChained(%2$s) { %3$s.%4$s; }
                static void %1$sRead(%2$s) { var v = %3$s; System.out.println(v.%5$s); }
                """.formatted(name, c.parameter, c.view, c.modify, c.read));
    }

    private static String verdicts(String name) {
        StringBuilder sb = new StringBuilder();
        for (String use : List.of("Local", "Chained", "Read")) {
            boolean unmodified = client.findUniqueMethod(name + use, 1).parameters().getFirst().isUnmodified();
            sb.append(use).append(unmodified ? "=U " : "=M ");
        }
        return sb.toString().trim();
    }

    @DisplayName("a modification through a view modifies its source, a read does not")
    @Test
    public void views() {
        modifyAndRead("view", VIEWS);
    }

    @DisplayName("remove() through an object's own iterator modifies it, next() and a loop do not")
    @Test
    public void iterators() {
        modifyAndRead("iterator", ITERATORS);
        assertTrue(client.findUniqueMethod("loop", 1).parameters().getFirst().isUnmodified());
    }

    private static void modifyAndRead(String name, List<Case> cases) {
        List<String> wrong = new ArrayList<>();
        for (int i = 0; i < cases.size(); i++) {
            String verdicts = verdicts(name + i);
            if (!"Local=M Chained=M Read=U".equals(verdicts)) wrong.add(cases.get(i).parameter + " " + cases.get(i).view + ": " + verdicts);
        }
        assertEquals(List.of(), wrong);
    }

    @DisplayName("a modification of a copy leaves its source alone")
    @Test
    public void copies() {
        for (int i = 0; i < COPIES.size(); i++) {
            assertEquals("Local=U Chained=U Read=U", verdicts("copy" + i), COPIES.get(i).view);
        }
    }

    @DisplayName("the compiled hints state every view row of GUAVA.md, and applying a row gives the same values")
    @Test
    public void hintsStateTheRows() throws IOException {
        var rows = ComposeAnalysisHints.readExpectedRows(REPORT).stream()
                .filter(r -> r.isMemberRow() && r.statesDependent() || r.statesDependentReturnValue()
                             || !r.dependentMethodsOfResult().isEmpty()).toList();
        assertTrue(rows.size() > 150, "found " + rows.size() + " view rows");
        for (var row : rows) {
            String pattern = row.pattern();
            TypeInfo type = javaInspector.compiledTypesManager()
                    .getOrLoad(pattern.substring(0, pattern.indexOf('#')), javaInspector.mainSources());
            assertNotNull(type, pattern);
            List<String> before = values(type, row);
            assertFalse(before.isEmpty(), "matches nothing: " + pattern);
            ComposeAnalysisHints.applyExpected(List.of(row), List.of(type));
            assertEquals(values(type, row), before, pattern);
            String expected = row.isParameterRow() ? "true " + new ValueImpl.IndependentImpl(0, Map.of(-1, 0), List.of())
                    : "true " + ValueImpl.IndependentImpl.DEPENDENT;
            if (!row.dependentMethodsOfResult().isEmpty()) continue; // compared with the applied row above
            before.forEach(v -> assertEquals(expected, v, pattern));
        }
    }

    @DisplayName("the compiled hints state the other rows judged by hand: what reads, and what shares elements only")
    @Test
    public void hintsStateTheOtherRows() throws IOException {
        var rows = ComposeAnalysisHints.readExpectedRows(REPORT).stream()
                .filter(r -> r.computed().equals("not compared") && (r.isMemberRow() || r.isParameterRow())
                             && !r.statesDependent() && !r.statesDependentReturnValue()
                             && r.dependentMethodsOfResult().isEmpty()).toList();
        assertTrue(rows.size() > 100, "found " + rows.size() + " rows");
        for (var row : rows) {
            String pattern = row.pattern();
            TypeInfo type = javaInspector.compiledTypesManager()
                    .getOrLoad(pattern.substring(0, pattern.indexOf('#')), javaInspector.mainSources());
            assertNotNull(type, pattern);
            List<String> values = values(type, row);
            assertFalse(values.isEmpty(), "matches nothing: " + pattern);
            for (String value : values) {
                if (row.statesModification()) {
                    assertTrue(value.startsWith(row.expectsNotModified() + " "), pattern + ": " + value);
                }
                if (row.statesIndependentHc()) {
                    assertTrue(value.endsWith(" " + ValueImpl.IndependentImpl.INDEPENDENT_HC), pattern + ": " + value);
                }
            }
        }
    }

    @DisplayName("Guava's immutable results are not dependent, except for the views that a row states")
    @Test
    public void immutableResults() {
        for (String name : List.of("FluentIterable#toList", "ImmutableMultimap.Builder#build", "RangeSet#span",
                "ContiguousSet#range", "ImmutableMap.Builder#build")) {
            int hash = name.indexOf('#');
            TypeInfo type = javaInspector.compiledTypesManager().getOrLoad(
                    "com.google.common.collect." + name.substring(0, hash), javaInspector.mainSources());
            List<MethodInfo> methods = type.methods().stream()
                    .filter(m -> m.name().equals(name.substring(hash + 1))).toList();
            assertFalse(methods.isEmpty(), name);
            methods.forEach(m -> assertFalse(m.analysis().getOrDefault(PropertyImpl.INDEPENDENT_METHOD,
                    ValueImpl.IndependentImpl.DEPENDENT).isDependent(), m.fullyQualifiedName()));
        }
    }

    @DisplayName("ForwardingBlockingDeque: what blocks, modifies; its elements are shared (stated by hand, GUAVA.md)")
    @Test
    public void blockingDeque() {
        TypeInfo type = javaInspector.compiledTypesManager()
                .getOrLoad("com.google.common.collect.ForwardingBlockingDeque", javaInspector.mainSources());
        Set<String> blocking = Set.of("drainTo", "offer", "offerFirst", "offerLast", "poll", "pollFirst", "pollLast",
                "put", "putFirst", "putLast", "take", "takeFirst", "takeLast");
        int count = 0;
        for (MethodInfo m : type.methods()) {
            if ("remainingCapacity".equals(m.name())) assertTrue(m.isNonModifying());
            if (!blocking.contains(m.name())) continue;
            ++count;
            assertTrue(m.isModifying(), m.fullyQualifiedName());
            if (m.returnType().typeParameter() != null) {
                assertEquals(ValueImpl.IndependentImpl.INDEPENDENT_HC, m.analysis().getOrDefault(
                        PropertyImpl.INDEPENDENT_METHOD, ValueImpl.IndependentImpl.DEPENDENT), m.fullyQualifiedName());
            }
            for (ParameterInfo pi : m.parameters()) {
                boolean target = "drainTo".equals(m.name()) && pi.index() == 0;
                assertEquals(target, pi.isModified(), pi.fullyQualifiedName());
                if (target || pi.parameterizedType().typeParameter() != null) {
                    assertEquals(ValueImpl.IndependentImpl.INDEPENDENT_HC, pi.analysis().getOrDefault(
                            PropertyImpl.INDEPENDENT_PARAMETER, ValueImpl.IndependentImpl.DEPENDENT),
                            pi.fullyQualifiedName());
                }
            }
        }
        assertEquals(14, count);
    }

    @DisplayName("Ordering: a comparison reads, whatever the Function of onResultOf does (stated by hand, GUAVA.md)")
    @Test
    public void comparisons() {
        TypeInfo type = javaInspector.compiledTypesManager()
                .getOrLoad("com.google.common.collect.Ordering", javaInspector.mainSources());
        Set<String> comparisons = Set.of("compare", "isOrdered", "isStrictlyOrdered", "max", "min");
        int count = 0;
        for (MethodInfo m : type.methods()) {
            if (!comparisons.contains(m.name())) continue;
            ++count;
            assertTrue(m.isNonModifying(), m.fullyQualifiedName());
            for (ParameterInfo pi : m.parameters()) {
                // max and min consume their iterator
                boolean iterator = "java.util.Iterator".equals(ComposeAnalysisHints.declaredType(pi));
                assertEquals(iterator, pi.isModified(), pi.fullyQualifiedName());
            }
        }
        assertEquals(11, count);
    }

    private static List<String> values(TypeInfo type, ComposeAnalysisHints.ExpectedRow row) {
        List<String> result = new ArrayList<>();
        for (MethodInfo m : type.methods()) {
            if (!row.matchesMember(type.fullyQualifiedName(), m.name())) continue;
            if (!row.isParameterRow()) {
                if (!m.isStatic()) result.add(m.isNonModifying() + " " + m.analysis().getOrDefault(
                        PropertyImpl.INDEPENDENT_METHOD, ValueImpl.IndependentImpl.DEPENDENT));
                continue;
            }
            for (ParameterInfo pi : m.parameters()) {
                if (!row.parameterType().equals(ComposeAnalysisHints.declaredType(pi))) continue;
                result.add(pi.isUnmodified() + " " + pi.analysis().getOrDefault(
                        PropertyImpl.INDEPENDENT_PARAMETER, ValueImpl.IndependentImpl.DEPENDENT));
            }
        }
        return result;
    }
}
