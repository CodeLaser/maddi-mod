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

package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.DependentVariable;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.impl.linkgraph.GraphTap;
import io.codelaser.maddi.modification.link.impl.linkgraph.LinkGraph;
import io.codelaser.maddi.modification.link.impl.translate.VariableTranslationMap;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTable;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTableBuilder;
import io.codelaser.maddi.modification.link.vf.VirtualFieldComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.variable.Links;

/**
 * The variables of a link graph as integer ids ({@link LinkGraph#vertexIds()}): every variable of a
 * statement's links, and every vertex the graph holds between two calls, goes through the translation, and the table's answers are compared with those of the variable itself.
 */
public class TestVertexIds extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.HashMap;
            import java.util.List;
            import java.util.Map;
            public class C<T> {
                interface Cell<R, K, V> { R row(); K column(); V value(); }
                static class Node<E> { E e; Node<E> next; List<E> list = new ArrayList<>(); }
                static int count;
                private final Map<String, Object> map = new HashMap<>();
                private Node<T> head;

                boolean same(Object obj, Object r, Object k, Object v) {
                    if (!(obj instanceof Cell)) return false;
                    Cell<?, ?, ?> other = (Cell<?, ?, ?>) obj;
                    return r.equals(other.row()) && k.equals(other.column()) && v.equals(other.value());
                }
                void copyTo(Map<String, String> metadata) {
                    for (Map.Entry<String, String> entry : metadata.entrySet()) map.put(entry.getKey(), entry.getValue());
                }
                T push(T t, List<T> all, T[] array, int i) {
                    Node<T> n = new Node<>();
                    n.e = t;
                    n.next = head;
                    n.list.addAll(all);
                    n.list.add(array[i]);
                    array[0] = all.get(i);
                    head = n;
                    count = i;
                    return head.next == null ? n.e : head.next.list.get(0);
                }
                static Object[] all(Object o) { return new Object[] {o}; }
                static Object viaCall(Map<Object, List<Object>> in, Object key) {
                    Object first = all(key)[0];
                    List<Object> list = new ArrayList<>();
                    list.add(in.get(first));
                    list.add(in.values().toArray(new List[0])[0].get(0));
                    return list.toArray()[1];
                }
                static <X> List<X> sub(List<X> in, boolean b) {
                    List<X> view = b ? in : in.subList(0, 1);
                    X first = view.get(0);
                    List<X> out = new ArrayList<>(view);
                    out.add(first);
                    return out;
                }
            }
            """;

    private final Map<LinkGraph, List<Variable>> graphs = new IdentityHashMap<>();

    @BeforeEach
    public void analyze() {
        GraphTap.Install.factory(linkGraph -> {
            Set<Variable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
            List<Variable> list = new ArrayList<>();
            synchronized (graphs) {
                graphs.put(linkGraph, list);
            }
            return (GraphTap) Proxy.newProxyInstance(GraphTap.class.getClassLoader(), new Class[]{GraphTap.class},
                    (_, method, arguments) -> {
                        Stream<Variable> inLinks = !"compute".equals(method.getName()) ? Stream.of()
                                : ((Map<?, ?>) arguments[1]).values().stream().flatMap(links -> ((Links) links).stream())
                                .flatMap(link -> Stream.of(link.from(), link.to()));
                        Stream.concat(inLinks, linkGraph.graph().engine().vertices().stream())
                                .filter(seen::add).forEach(list::add);
                        return null;
                    });
        });
        try {
            TypeInfo c = javaInspector.parse("a.b.C", INPUT);
            new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(c);
            LinkComputerImpl lc = new LinkComputerImpl(javaInspector);
            c.methodStream().forEach(lc::doMethod);
        } finally {
            GraphTap.Install.factory(null);
        }
        int count = graphs.values().stream().mapToInt(List::size).sum();
        assertTrue(count > 50, "only " + count + " variables in " + graphs.size() + " graphs");
    }

    @AfterEach
    public void clear() {
        graphs.clear();
    }

    private interface Check {
        void accept(VertexTableBuilder ids, VertexTable table, Variable v, int id);
    }

    private void forEach(Check check) {
        graphs.forEach((linkGraph, variables) -> {
            VertexTableBuilder ids = linkGraph.vertexIds();
            for (Variable v : variables) check.accept(ids, ids.table(), v, ids.id(v));
        });
    }

    private static int idOrNone(VertexTableBuilder ids, Variable v) {
        return v == null ? VertexTable.NONE : ids.id(v);
    }

    @DisplayName("two variables have one id exactly when they are equal; the name is the variable's")
    @Test
    public void testEquality() {
        graphs.forEach((linkGraph, variables) -> {
            VertexTableBuilder ids = linkGraph.vertexIds();
            assertSame(ids, linkGraph.vertexIds());
            for (Variable v : variables) {
                assertEquals(v.fullyQualifiedName(), ids.table().name(ids.id(v)));
                assertEquals(v, ids.variable(ids.id(v)));
                for (Variable w : variables) {
                    assertEquals(v.equals(w), ids.id(v) == ids.id(w), v + " and " + w);
                }
            }
        });
    }

    @DisplayName("the order of the ids' vertices is the variables' order")
    @Test
    public void testOrder() {
        graphs.forEach((linkGraph, variables) -> {
            VertexTableBuilder ids = linkGraph.vertexIds();
            for (Variable v : variables) {
                for (Variable w : variables) {
                    assertEquals(Integer.signum(v.compareTo(w)),
                            Integer.signum(ids.table().compare(ids.id(v), ids.id(w))), v + " and " + w);
                }
            }
        });
    }

    @DisplayName("scope chain, primary and virtual fields, as Util has them")
    @Test
    public void testUtil() {
        forEach((ids, t, v, id) -> {
            assertEquals(idOrNone(ids, Util.primary(v)), t.primary(id), "primary of " + v);
            assertEquals(idOrNone(ids, Util.firstRealVariable(v)), t.firstRealVariable(id), "first real of " + v);
            assertEquals(Util.scopeVariables(v).stream().map(ids::id).collect(Collectors.toSet()),
                    t.scopeVariables(id), "scopes of " + v);
            assertEquals(Util.virtual(v), t.virtual(id), "virtual " + v);
            assertEquals(Util.isVirtualModification(v), t.isVirtualModification(id), "modification " + v);
            assertEquals(Util.isSlice(v), t.isSlice(id), "slice " + v);
        });
    }

    @DisplayName("a vertex moved onto another scope is the vertex of the translated variable")
    @Test
    public void testRehome() {
        int[] moved = {0};
        graphs.forEach((linkGraph, variables) -> {
            VertexTableBuilder ids = linkGraph.vertexIds();
            VertexTable t = ids.table();
            for (Variable v : variables) {
                for (Variable scope : Util.scopeVariables(v)) {
                    for (Variable target : variables) {
                        // as the graph picks one: another variable of the scope's type, not itself part of the scope
                        if (target.equals(scope) || t.parent(ids.id(target)) != VertexTable.NONE
                            || t.type(ids.id(target)) != t.type(ids.id(scope))) continue;
                        Variable translated = new VariableTranslationMap(runtime).put(scope, target)
                                .translateVariableRecursively(v);
                        assertEquals(ids.id(translated), t.rehome(ids.id(v), ids.id(scope), ids.id(target)),
                                v + " from " + scope + " to " + target);
                        moved[0]++;
                    }
                }
            }
        });
        assertTrue(moved[0] > 10, "only " + moved[0] + " moves");
    }

    @DisplayName("an element moved onto an array of another type is what that array holds, and owns the fields on it")
    @Test
    public void testRehomeElement() {
        LinkGraph linkGraph = graphs.keySet().iterator().next();
        VertexTableBuilder ids = linkGraph.vertexIds();
        VertexTable t = ids.table();
        TypeInfo entry = javaInspector.compiledTypesManager().getOrLoad(Map.Entry.class);
        ParameterizedType object = runtime.objectParameterizedType();
        Variable objects = runtime.newLocalVariable("objects", object.copyWithArrays(1));
        Variable entries = runtime.newLocalVariable("entries", entry.asSimpleParameterizedType().copyWithArrays(1));
        Variable plain = runtime.newLocalVariable("plain", object);
        DependentVariable element = runtime.newDependentVariable(runtime.newVariableExpression(objects), runtime.newInt(0));
        FieldInfo m = new VirtualFieldComputer(javaInspector).newMField(runtime.objectTypeInfo());
        Variable field = runtime.newFieldReference(m, runtime.newVariableExpression(element), m.type());
        for (Variable target : List.of(entries, plain)) { // 'plain' is no array: the element keeps its type
            for (Variable v : List.of(element, field)) {
                int moved = t.rehome(ids.id(v), ids.id(objects), ids.id(target));
                int type = t.type(moved);
                Variable translated = new VariableTranslationMap(runtime).put(objects, target)
                        .translateVariableRecursively(v);
                assertEquals(ids.id(translated), moved, v + " to " + target);
                assertEquals(ids.type(translated.parameterizedType()), type, "type of " + v + " on " + target);
            }
        }
    }

    @DisplayName("moving an element of a deeply nested array takes one walk, not one that doubles with every level")
    @Test
    public void testRehomeNestedElement() {
        VertexTableBuilder ids = graphs.keySet().iterator().next().vertexIds();
        TypeInfo entry = javaInspector.compiledTypesManager().getOrLoad(Map.Entry.class);
        int depth = 60;
        Variable objects = runtime.newLocalVariable("nested", runtime.objectParameterizedType().copyWithArrays(depth));
        Variable entries = runtime.newLocalVariable("nestedEntries",
                entry.asSimpleParameterizedType().copyWithArrays(depth));
        Variable v = objects;
        for (int i = 0; i < depth; i++) {
            v = runtime.newDependentVariable(runtime.newVariableExpression(v), runtime.newInt(0));
        }
        Variable element = v;
        int moved = assertTimeoutPreemptively(Duration.ofSeconds(20),
                () -> ids.table().rehome(ids.id(element), ids.id(objects), ids.id(entries)));
        assertEquals(ids.type(entry.asSimpleParameterizedType()), ids.table().type(moved));
        Variable translated = new VariableTranslationMap(runtime).put(objects, entries)
                .translateVariableRecursively(element);
        assertEquals(ids.id(translated), moved);
    }

    @DisplayName("the graph on ids reads no variable: its classes import neither the CST nor the link module's variables")
    @Test
    public void testIdGraphReadsNoCst() throws IOException {
        Path idGraph = Path.of("src/main/java/io/codelaser/maddi/modification/link/impl/idgraph");
        Set<String> allowed = Set.of("modification.prepwork.variable.LinkNature;", "modification.link.impl.Gate;",
                "modification.link.impl.LinkNatureImpl;", "modification.link.impl.LinkNatureImpl.CONTAINS_AS_FIELD;",
                // IdGraph.methodName, for a trace
                "cst.api.info.MethodInfo;", "modification.link.impl.LinkComputerImpl;");
        List<String> offending = new ArrayList<>();
        try (Stream<Path> files = Files.list(idGraph)) {
            for (Path file : files.filter(f -> f.getFileName().toString().startsWith("Id")).toList()) {
                for (String line : Files.readAllLines(file)) {
                    String name = line.replace("import static ", "import ").replace("import io.codelaser.maddi.", "");
                    if (name.equals(line) || allowed.contains(name) || name.startsWith("modification.link.impl.graph.")
                        || name.startsWith("modification.link.impl.vertex.VertexTable")) continue;
                    offending.add(file.getFileName() + ": " + line);
                }
            }
        }
        assertEquals(List.of(), offending);
    }
}
