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

package io.codelaser.maddi.modification.prepwork;

import static io.codelaser.maddi.inspection.api.integration.JavaInspector.InvalidationState.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.codelaser.maddi.callgraph.CallGraphContributions;
import io.codelaser.maddi.cst.api.analysis.Property;
import io.codelaser.maddi.cst.api.element.SourceSet;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.inspection.api.integration.JavaInspector;
import io.codelaser.maddi.inspection.api.parser.ParseResult;
import io.codelaser.maddi.inspection.api.resource.InputConfiguration;
import io.codelaser.maddi.inspection.openjdk.JavaInspectorImpl;
import io.codelaser.maddi.inspection.resource.InputConfigurationImpl;
import io.codelaser.maddi.inspection.resource.SourceSetImpl;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;

/**
 * Prep writes a type's methods onto the methods they override. A type that is deleted, or a method that is gone from a
 * re-parsed type, must leave those lists: the overridden method's type is often kept, with its lists. And a type parsed
 * again reads a chain of setters of a rewired type as a parse of everything does.
 */
public class TestPrepAfterRemoval {
    private static final String COUNT = "package a;\npublic interface Count {\n    int count();\n    String name();\n}\n";
    private static final String ONE = "package a;\npublic class One implements Count, Comparable<One> {\n"
                                      + "    public int count() { return 1; }\n    public String name() { return \"\"; }\n"
                                      + "    public int compareTo(One o) { return 0; }\n}\n";
    private static final String TWO = ONE.replace("One", "Two");
    private static final String MAKER = "package a;\npublic interface Maker {\n    int make();\n}\n";
    private static final String USE = "package a;\npublic class Use {\n    static int f() { return 1; }\n"
                                      + "    Maker reference() { return Use::f; }\n    Maker lambda() { return () -> 2; }\n}\n";

    private static final Predicate<TypeInfo> NO_EXTERNALS = _ -> false;

    @TempDir
    Path root;

    private final CallGraphContributions contributions = new CallGraphContributions();
    private InputConfiguration configuration;
    private JavaInspector inspector;

    @BeforeEach
    public void before() throws IOException {
        SourceSet main = new SourceSetImpl.Builder().setName("main").setSourceDirectories(List.of(root))
                .setUri(root.toUri()).build();
        configuration = new InputConfigurationImpl.Builder().addSourceSets(main)
                .addClassPath(InputConfigurationImpl.DEFAULT_MODULES).build();
    }

    private JavaInspector inspector() throws IOException {
        JavaInspector javaInspector = new JavaInspectorImpl(true, false);
        javaInspector.initialize(configuration);
        return javaInspector;
    }

    private void write(String type, String content) throws IOException {
        Files.writeString(Files.createDirectories(root.resolve("a")).resolve(type + ".java"), content);
    }

    private ParseResult parse() throws IOException {
        inspector = inspector();
        ParseResult pr = inspector.parse(Map.of(), JavaInspectorImpl.DETAILED_SOURCES).parseResult();
        prep(inspector, pr, contributions);
        return pr;
    }

    private ParseResult reparse(Set<String> invalid, Set<String> rewire) throws IOException {
        inspector.reloadSources(configuration, Map.of());
        ParseResult pr = inspector.parse(Map.of(), new JavaInspector.ParseOptions.Builder().setFailFast(true)
                .setDetailedSources(true).setInvalidated(t -> invalid.contains(t.fullyQualifiedName()) ? INVALID
                        : rewire.contains(t.fullyQualifiedName()) ? REWIRE : UNCHANGED).build()).parseResult();
        prep(inspector, pr, contributions);
        return pr;
    }

    private static void prep(JavaInspector inspector, ParseResult pr, CallGraphContributions contributions) {
        new PrepAnalyzer(inspector.runtime()).doPrimaryTypesReturnComputeCallGraph(Set.copyOf(pr.primaryTypes()),
                List.of(), NO_EXTERNALS, false, List.of(), null, contributions);
    }

    private static String list(MethodInfo overridden, Property property) {
        return overridden.analysis().haveAnalyzedValueFor(property)
                ? overridden.analysis().getOrDefault(property, ValueImpl.SetOfMethodInfoImpl.EMPTY).toString() : "none";
    }

    private static MethodInfo method(TypeInfo type, String name) {
        return type.methodStream().filter(m -> name.equals(m.name())).findFirst().orElseThrow();
    }

    @DisplayName("a class is deleted: the interface it implemented, kept, does not list its methods any more")
    @Test
    public void classDeleted() throws IOException {
        write("Count", COUNT);
        write("One", ONE);
        write("Two", TWO);
        ParseResult before = parse();
        TypeInfo count = before.findType("a.Count");
        assertTrue(list(method(count, "count"), PropertyImpl.IMPLEMENTATIONS).contains("a.Two.count()"), "the premise");
        MethodInfo compareTo = before.findType("a.One").interfacesImplemented().getLast().typeInfo()
                .findUniqueMethod("compareTo", 1);
        assertTrue(list(compareTo, PropertyImpl.EXTERNAL_IMPLEMENTATIONS).contains("a.Two.compareTo"), "the premise");

        Files.delete(root.resolve("a/Two.java"));
        ParseResult after = reparse(Set.of("a.Two"), Set.of());
        assertSame(count, after.findType("a.Count"), "the premise: Count is kept");
        assertEquals("SetOfMethodInfoImpl[methodInfoSet=[a.One.count()]]",
                list(method(count, "count"), PropertyImpl.IMPLEMENTATIONS));
        assertFalse(list(compareTo, PropertyImpl.EXTERNAL_IMPLEMENTATIONS).contains("a.Two"),
                "a library's method does not list it either");

        // the last one: no list at all, as after a parse of everything
        Files.delete(root.resolve("a/One.java"));
        reparse(Set.of("a.One"), Set.of());
        assertEquals("none", list(method(count, "count"), PropertyImpl.IMPLEMENTATIONS));
        assertEquals("none", list(compareTo, PropertyImpl.EXTERNAL_IMPLEMENTATIONS));
    }

    @DisplayName("a lambda and a method reference are gone from an edited class: so are they from the interface's lists")
    @Test
    public void lambdaAndMethodReferenceRemoved() throws IOException {
        write("Maker", MAKER);
        write("Use", USE);
        MethodInfo make = method(parse().findType("a.Maker"), "make");
        assertNotEquals("none", list(make, PropertyImpl.IMPLEMENTATIONS), "the premise");
        assertNotEquals("none", list(make, PropertyImpl.METHOD_REFERENCE_IMPLEMENTATIONS), "the premise");

        write("Use", USE.replace("Use::f", "null").replace("() -> 2", "null"));
        assertSame(make, method(reparse(Set.of("a.Use"), Set.of()).findType("a.Maker"), "make"));
        assertEquals("none", list(make, PropertyImpl.IMPLEMENTATIONS));
        assertEquals("none", list(make, PropertyImpl.METHOD_REFERENCE_IMPLEMENTATIONS));
    }

    @DisplayName("a chain of setters of a rewired class, in a class parsed again, is read as in a parse of everything")
    @Test
    public void chainOfSettersOfARewiredType() throws IOException {
        String size = "package a;\npublic class Size {\n    int one() { return 1; }\n}\n";
        String make = "package a;\npublic class Make {\n    Config c = new Config().withA(1).withB(2);\n"
                      + "    Config m() { return new Config().withA(3).withB(4); }\n}\n";
        write("Size", size);
        write("Config", "package a;\npublic class Config {\n    Size size;\n    private int a;\n    private int b;\n"
                        + "    public Config withA(int a) { this.a = a; return this; }\n"
                        + "    public Config withB(int b) { this.b = b; return this; }\n}\n");
        write("Make", make);
        parse();

        write("Size", size.replace("return 1", "return 2"));
        write("Make", "// edited\n" + make);
        ParseResult after = reparse(Set.of("a.Size", "a.Make"), Set.of("a.Config"));
        JavaInspector cold = inspector();
        ParseResult all = cold.parse(Map.of(), JavaInspectorImpl.DETAILED_SOURCES).parseResult();
        prep(cold, all, new CallGraphContributions());
        assertEquals(variables(all), variables(after));
    }

    @DisplayName("an edit removes, then adds, an assignment to a parameter: the variables are those of the present body")
    @Test
    public void parameterNoLongerReassigned() throws IOException {
        String reassigned = "package a;\npublic class Make {\n    Object c;\n    int m(int p) { p = p + 1; return p; }\n}\n";
        String not = reassigned.replace("p = p + 1; ", "");
        write("Make", reassigned);
        String before = method(parse().findType("a.Make"), "m").analysis().getOrNull(VariableDataImpl.VARIABLE_DATA,
                VariableDataImpl.class).toString();
        for (String content : List.of(not, reassigned)) {
            write("Make", content);
            ParseResult after = reparse(Set.of("a.Make"), Set.of());
            JavaInspector cold = inspector();
            ParseResult all = cold.parse(Map.of(), JavaInspectorImpl.DETAILED_SOURCES).parseResult();
            prep(cold, all, new CallGraphContributions());
            assertEquals(variables(all), variables(after));
            assertEquals(content.equals(reassigned), variables(after).endsWith(before), "the premise: the edit matters");
        }
    }

    private static String variables(ParseResult pr) {
        TypeInfo make = pr.findType("a.Make");
        return make.getFieldByName("c", true).analysis().getOrNull(VariableDataImpl.VARIABLE_DATA,
                VariableDataImpl.class) + "\n" + method(make, "m").analysis().getOrNull(VariableDataImpl.VARIABLE_DATA,
                VariableDataImpl.class);
    }
}
