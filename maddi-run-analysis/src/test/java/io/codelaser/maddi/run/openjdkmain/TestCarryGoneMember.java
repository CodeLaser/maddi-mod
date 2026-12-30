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
package io.codelaser.maddi.run.openjdkmain;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.codelaser.maddi.analysis.api.ModificationOptions;
import io.codelaser.maddi.analysis.api.ModificationOutcome;
import io.codelaser.maddi.analysis.api.ModificationRequest;
import io.codelaser.maddi.callgraph.CallGraphContributions;
import io.codelaser.maddi.callgraph.ComputeAnalysisOrder;
import io.codelaser.maddi.callgraph.ComputeCallGraph;
import io.codelaser.maddi.callgraph.ReparseWithDependents;
import io.codelaser.maddi.cst.api.element.SourceSet;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.inspection.api.integration.JavaInspector;
import io.codelaser.maddi.inspection.api.parser.ParseResult;
import io.codelaser.maddi.inspection.openjdk.JavaInspectorImpl;
import io.codelaser.maddi.inspection.resource.InputConfigurationImpl;
import io.codelaser.maddi.inspection.resource.SourceSetImpl;
import io.codelaser.maddi.modification.prepwork.CarryDerived;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.io.AnalysisFingerprint;
import io.codelaser.maddi.run.analysis.AnalysisEngineImpl;

/**
 * CodeLaser/maddi-mod#353: a private member of {@code C} is renamed or removed. Its callers are rewired, not parsed
 * again, and what the previous analysis found about them can name the member. Such values are not carried; the element
 * is analysed again. With {@code C} in the callers' source set, and in one of its own: the rewire map answers
 * differently (an exception, and the old object).
 */
public class TestCarryGoneMember {

    private static final ModificationOptions OPTIONS = new ModificationOptions(20, true, true, true, false, false, false, false);

    @Language("java")
    private static final String C = """
            package s;
            import java.util.ArrayList;
            import java.util.List;
            public class C {
                private final List<String> list = new ArrayList<>();
                private List<String> other = new ArrayList<>();
                public C() { }
                public C(List<String> in) { other = in; }
                public void add(String x) { list.add(x); }
                public String first() { return list.get(0); }
                public int size() { return list.size(); }
                public List<String> either(boolean b) { return b ? list : other; }
                public void poke(String x) { helper(x); }
                private void helper(String x) { other.add(x); }
                public int plain(int i) { return i + 1; }
            }
            """;

    @Language("java")
    private static final String USER = """
            package t;
            import java.util.List;
            import s.C;
            public class User {
                private final C field = new C();
                public void add(C c, String x) { c.add(x); }
                public String first(C c) { return c.first(); }
                public int size(C c) { return c.size(); }
                public C make(List<String> in) { return new C(in); }
                public List<String> either(C c) { return c.either(true); }
                public void poke(C c, String x) { c.poke(x); }
                public Runnable later(C c) { return () -> c.add("x"); }
                public void own(String x) { field.add(x); }
                public int plain(C c) { return c.plain(3); }
            }
            """;

    // one step further: names C's field through User's links only
    @Language("java")
    private static final String USER2 = """
            package t;
            import java.util.List;
            import s.C;
            public class User2 {
                public List<String> either(User u, C c) { return u.either(c); }
                public void add(User u, C c) { u.add(c, "y"); }
                public int nothing(User u) { return 3; }
            }
            """;

    @TempDir
    Path root;

    private List<SourceSet> sets;

    private record Reparsed(JavaInspector inspector, ParseResult before, ParseResult after, ComputeCallGraph callGraph,
                            Set<TypeInfo> carryFrom, Set<TypeInfo> changed) {
    }

    /* cold analysis; C edited; User and User2 rewired; prep. The derived values are still to be carried */
    private Reparsed edit(boolean ownSet, String newC) throws IOException {
        Path src = root.resolve("src");
        Path lib = ownSet ? root.resolve("lib") : src;
        write(lib, "s/C.java", C);
        write(src, "t/User.java", USER);
        write(src, "t/User2.java", USER2);
        if (ownSet) {
            SourceSet library = set("lib", lib, List.of());
            sets = List.of(library, set("main", src, List.of(library)));
        } else {
            sets = List.of(set("main", src, List.of()));
        }
        JavaInspector inspector = inspector();
        CallGraphContributions contributions = new CallGraphContributions();
        ParseResult before = inspector.parse(Map.of(), JavaInspectorImpl.DETAILED_SOURCES).parseResult();
        ComputeCallGraph ccg = prep(inspector, before, contributions);
        new AnalysisEngineImpl().modification(new ModificationRequest(inspector, order(ccg), ccg.graph(),
                before.primaryTypes(), OPTIONS, null));

        write(lib, "s/C.java", newC);
        Set<TypeInfo> changed = Set.of(before.findType("s.C"));
        Set<TypeInfo> users = Set.of(before.findType("t.User"), before.findType("t.User2"));
        ReparseWithDependents.Outcome outcome = ReparseWithDependents.go(inspector, changed, users,
                invalidated -> new JavaInspector.ParseOptions.Builder().setDetailedSources(true).setFailFast(true)
                        .setInvalidated(invalidated).build());
        assertFalse(outcome.dependentsReparsed(), "a private member: the users are rewired");
        ccg = prep(inspector, outcome.parseResult(), contributions);
        return new Reparsed(inspector, before, outcome.parseResult(), ccg, users, changed);
    }

    /* the elements that the carry leaves to the analysis; nothing that is carried names a gone member */
    private String notCarried(boolean ownSet, String newC, String... gone) throws IOException {
        Reparsed r = edit(ownSet, newC);
        Set<Info> notCarried = new HashSet<>();
        for (TypeInfo type : r.carryFrom) {
            notCarried.addAll(CarryDerived.primaryType(type, r.inspector.lastRewireInfoMap()));
        }
        String carried = dump(r.after, r.inspector).entrySet().stream().filter(e -> e.getKey().startsWith("t."))
                .map(Map.Entry::getValue).collect(Collectors.joining());
        for (String name : gone) assertFalse(carried.contains(name), name + " in " + carried);
        assertTrue(carried.contains("plain"), carried);
        return notCarried.stream().map(i -> i.typeInfo().simpleName() + "." + i.simpleName()).sorted()
                .collect(Collectors.joining(", "));
    }

    /* the engine's seeded analysis against a cold one of the same sources; does it stay incremental? */
    private boolean incremental(boolean ownSet, String newC) throws IOException {
        Reparsed r = edit(ownSet, newC);
        List<Info> order = order(r.callGraph);
        Set<Info> seed = order.stream().filter(i -> "s.C".equals((i instanceof TypeInfo ti ? ti : i.typeInfo())
                .primaryType().fullyQualifiedName())).collect(Collectors.toSet());
        ModificationOutcome outcome = new AnalysisEngineImpl().modification(new ModificationRequest(r.inspector, order,
                r.callGraph.graph(), r.after.primaryTypes(), OPTIONS, null, seed, r.carryFrom, r.changed));

        JavaInspector cold = inspector();
        ParseResult pr = cold.parse(Map.of(), JavaInspectorImpl.DETAILED_SOURCES).parseResult();
        ComputeCallGraph ccg = prep(cold, pr, null);
        new AnalysisEngineImpl().modification(new ModificationRequest(cold, order(ccg), ccg.graph(), pr.primaryTypes(),
                OPTIONS, null));
        Map<String, String> expected = dump(pr, cold);
        Map<String, String> actual = dump(r.after, r.inspector);
        for (String type : new TreeSet<>(expected.keySet())) assertEquals(expected.get(type), actual.get(type), type);
        return outcome.scope() != null;
    }

    private static final String RENAMED = C.replaceAll("\\blist\\b", "items");
    private static final String METHOD_RENAMED = C.replace("helper", "assistant");
    private static final String FIELD_REMOVED = C.replace("private List<String> other = new ArrayList<>();", "")
            .replace("other = in;", "list.addAll(in);").replace("b ? list : other", "list").replace("other.add", "list.add");

    // User.field: the links of a field of type C. User2.nothing, User.plain and the types are carried
    private static final String NAME_LIST = "User.add, User.either, User.field, User.first, User.later, User.own, "
                                            + "User.size, User2.add, User2.either";
    private static final String NAME_OTHER = "User.either, User.make, User.poke, User2.either";

    @DisplayName("a comment: everything is carried")
    @Test
    public void commentCarried() throws IOException {
        assertEquals("", notCarried(false, "// a comment\n" + C));
    }

    @DisplayName("a comment: everything is carried, C in a source set of its own")
    @Test
    public void commentCarriedOwnSet() throws IOException {
        assertEquals("", notCarried(true, "// a comment\n" + C));
    }

    @DisplayName("a private field is renamed: not carried")
    @Test
    public void renamedNotCarried() throws IOException {
        assertEquals(NAME_LIST, notCarried(false, RENAMED, ".list"));
    }

    @DisplayName("a private field is renamed: not carried, C in a source set of its own")
    @Test
    public void renamedNotCarriedOwnSet() throws IOException {
        assertEquals(NAME_LIST, notCarried(true, RENAMED, ".list"));
    }

    @DisplayName("a private field is removed: not carried")
    @Test
    public void removedNotCarried() throws IOException {
        assertEquals(NAME_OTHER, notCarried(false, FIELD_REMOVED, ".other"));
    }

    @DisplayName("a private field is removed: not carried, C in a source set of its own")
    @Test
    public void removedNotCarriedOwnSet() throws IOException {
        assertEquals(NAME_OTHER, notCarried(true, FIELD_REMOVED, ".other"));
    }

    @DisplayName("a private method is renamed: no value names it, everything is carried")
    @Test
    public void methodCarried() throws IOException {
        assertEquals("", notCarried(false, METHOD_RENAMED, "helper"));
    }

    @DisplayName("a private method is renamed: no value names it, everything is carried, C in a source set of its own")
    @Test
    public void methodCarriedOwnSet() throws IOException {
        assertEquals("", notCarried(true, METHOD_RENAMED, "helper"));
    }

    @DisplayName("the engine: a comment stays incremental, as a cold analysis")
    @Test
    public void comment() throws IOException {
        assertTrue(incremental(false, "// a comment\n" + C));
    }

    @DisplayName("the engine: a comment stays incremental, as a cold analysis, C in a source set of its own")
    @Test
    public void commentOwnSet() throws IOException {
        assertTrue(incremental(true, "// a comment\n" + C));
    }

    // the early cutoff compares C's summaries by name: 'this.list' against 'this.items' reads as moved
    @DisplayName("the engine: a private field is renamed, as a cold analysis")
    @Test
    public void renamed() throws IOException {
        assertFalse(incremental(false, RENAMED));
    }

    @DisplayName("the engine: a private field is renamed, as a cold analysis, C in a source set of its own")
    @Test
    public void renamedOwnSet() throws IOException {
        assertFalse(incremental(true, RENAMED));
    }

    @DisplayName("the engine: a private field is removed, as a cold analysis")
    @Test
    public void removed() throws IOException {
        assertFalse(incremental(false, FIELD_REMOVED));
    }

    @DisplayName("the engine: a private field is removed, as a cold analysis, C in a source set of its own")
    @Test
    public void removedOwnSet() throws IOException {
        assertFalse(incremental(true, FIELD_REMOVED));
    }

    @DisplayName("the engine: a private method is renamed, as a cold analysis")
    @Test
    public void methodRenamed() throws IOException {
        incremental(false, METHOD_RENAMED);
    }

    @DisplayName("the engine: a private method is renamed, as a cold analysis, C in a source set of its own")
    @Test
    public void methodRenamedOwnSet() throws IOException {
        incremental(true, METHOD_RENAMED);
    }

    private static List<Info> order(ComputeCallGraph ccg) {
        return new ComputeAnalysisOrder().go(ccg.graph(), false);
    }

    private static ComputeCallGraph prep(JavaInspector inspector, ParseResult pr, CallGraphContributions contributions) {
        return new PrepAnalyzer(inspector.runtime(), new PrepAnalyzer.Options.Builder().setFaultTolerant(true).build())
                .doPrimaryTypesReturnComputeCallGraph(Set.copyOf(pr.primaryTypes()),
                        pr.sourceSetToModuleInfoMap().values(), _ -> false, false, List.of(), null, contributions);
    }

    private static Map<String, String> dump(ParseResult pr, JavaInspector inspector) {
        Map<String, String> map = new TreeMap<>();
        for (TypeInfo type : pr.primaryTypes()) {
            map.put(type.fullyQualifiedName(), AnalysisFingerprint.normalize(AnalysisFingerprint.dump(
                    inspector.runtime(), type, AnalysisFingerprint.ANALYZER_OUTPUT_ONLY), AnalysisFingerprint.DEFAULT));
        }
        return map;
    }

    private JavaInspector inspector() throws IOException {
        JavaInspector inspector = new JavaInspectorImpl(true, false);
        inspector.initialize(new InputConfigurationImpl.Builder().addSourceSets(sets.toArray(new SourceSet[0]))
                .addClassPath(InputConfigurationImpl.DEFAULT_MODULES).build());
        return inspector;
    }

    private static SourceSet set(String name, Path dir, List<SourceSet> dependencies) {
        return new SourceSetImpl.Builder().setName(name).setSourceDirectories(List.of(dir)).setUri(dir.toUri())
                .setDependencies(dependencies).build();
    }

    private static void write(Path sourceRoot, String relative, String content) throws IOException {
        Path file = sourceRoot.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }
}
