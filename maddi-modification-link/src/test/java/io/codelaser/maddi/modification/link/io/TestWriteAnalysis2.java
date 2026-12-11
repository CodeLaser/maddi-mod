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

package io.codelaser.maddi.modification.link.io;

import static io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.METHOD_LINKS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.codelaser.maddi.cst.api.analysis.Codec;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.variable.DependentVariable;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.link.impl.LinkComputerImpl;
import io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.io.DecoratorImpl;
import io.codelaser.maddi.modification.prepwork.io.LoadAnalysisResults;
import io.codelaser.maddi.modification.prepwork.io.WriteAnalysisResults;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;
import io.codelaser.maddi.util.Trie;

public class TestWriteAnalysis2 extends CommonTest {

    /**
     * The per-call temp dir now lives INSIDE a JUnit-managed root, so each call still gets its own unique
     * directory and JUnit deletes the whole tree afterwards. At top level these accumulated across runs
     * until /tmp's tmpfs ran out of INODES and createTempDirectory itself began failing.
     */
    @TempDir
    private Path tempRoot;
    private static final Logger LOGGER = LoggerFactory.getLogger(TestWriteAnalysis2.class);

    @Language("java")
    private static final String INPUT1 = """
            package a.b;
            public class X {
                private int n;
                private int i;
                public X(int n) { this.n = n; }
                int getI() { return i; }
                int getN() { return n; }
            }
            """;

    @Language("java")
    private static final String OUTPUT1 = """
            package a.b;
            import io.codelaser.maddi.annotation.Final;
            import io.codelaser.maddi.annotation.NotModified;
            import io.codelaser.maddi.annotation.method.GetSet;
            public class X {
                @Final private int n;
                @Final private int i;
                public X(int n) { this.n = n; }
                @NotModified @GetSet("i") int getI() { return i; }
                @NotModified @GetSet("n") int getN() { return n; }
            }
            """;

    @Language("json")
    private static final String JSON1 = """
            [
            {"format": "maddi-analysis-results", "version": 2},

            {"name": "Ta.b.X", "data":{"partOfConstructionType":["C<init>(0,int)"]}, "subs":[
             {"name": "Fi(0)", "data":{"finalField":1}},
             {"name": "Fn(1)", "data":{"finalField":1}},
             {"name": "C<init>(0,int)", "data":{"methodLinks":[[],[[["P",["Ta.b.X","C<init>(0,int)","Pn(0)"]],[["P",["Ta.b.X","C<init>(0,int)","Pn(0)"]],"→",["F",["Ta.b.X","Fn(1)"]]]]],["T",["Ta.b.X"]],["A",["F",["Ta.b.X","Fn(1)"]]]]}},
             {"name": "MgetI(0)", "data":{"getSetField":["Fi(0)",false,false],"methodLinks":[[["R",["Ta.b.X","MgetI(0)"]],[["R",["Ta.b.X","MgetI(0)"]],"←",["F",["Ta.b.X","Fi(0)"]]]],[]],"nonModifyingMethod":1,"structurallyNonModifyingMethod":1}},
             {"name": "MgetN(1)", "data":{"getSetField":["Fn(1)",false,false],"methodLinks":[[["R",["Ta.b.X","MgetN(1)"]],[["R",["Ta.b.X","MgetN(1)"]],"←",["F",["Ta.b.X","Fn(1)"]]]],[]],"nonModifyingMethod":1,"structurallyNonModifyingMethod":1}}]}
            ]
            """;

    @DisplayName("basics")
    @Test
    public void test1() throws IOException {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT1);
        prepWork(X);
        LinkComputer lc = new LinkComputerImpl(javaInspector);
        lc.doPrimaryType(X);

        String s = javaInspector.print2(X.compilationUnit(), new DecoratorImpl(runtime, javaInspector.mainSources()),
                javaInspector.importComputer(4, javaInspector.mainSources()));
        assertEquals(OUTPUT1, s);
        Trie<TypeInfo> typeTrie = new Trie<>();
        typeTrie.add(X.fullyQualifiedName().split("\\."), X);
        WriteAnalysisResults writeAnalysisResults = new WriteAnalysisResults(runtime);
        File dest = new File("build/json");
        if (dest.mkdirs()) LOGGER.info("Created {}", dest);
        Codec codec = new LinkCodec(javaInspector).codec();
        writeAnalysisResults.write(dest, typeTrie, codec);
        String written = Files.readString(new File(dest, "ABX.json").toPath());
        assertEquals(JSON1, written);
    }


    @Language("java")
    private static final String INPUT2 = """
            package a.b;
            import java.util.ArrayList;
            import java.util.HashSet;
            import java.util.Set;
            import java.util.List;
            class X {
                record R(Set<Integer> set, int i, List<String> list) {}
            
                void setAdd(R r) {
                    r.set.add(r.i);
                }
            
                void method() {
                    List<String> l = new ArrayList<>();
                    Set<Integer> s = new HashSet<>();
                    R r = new R(s, 3, l);
                    setAdd(r); // at this point, s1 should have been modified, via???
                }
            }
            """;

    // FIXME PRINT want a space after int i,; too many spaces after ArrayList<>
    // The comment after 'setAdd(r);' on its line belongs to that statement (CodeLaser/maddi#128); the printer writes a
    // statement's comments in front of it (comment positions on output: CodeLaser/maddi#49)
    @Language("java")
    private static final String OUTPUT2 = """
            package a.b;
            import java.util.*;
            import io.codelaser.maddi.annotation.NotModified;
            class X {
                record R(Set<Integer> set, int i, List<String> list) { }
                @NotModified void setAdd(X.R r) { r.set.add(r.i); }
                @NotModified
                void method() {
                    List<String> l = new ArrayList<>();
                    Set<Integer> s = new HashSet<>();
                    X.R r = new X.R(s, 3, l);
                    setAdd(r); // at this point, s1 should have been modified, via???
                }
            }
            """;

    @Language("json")
    private static final String JSON2 = """
            [
            {"format": "maddi-analysis-results", "version": 2},

            {"name": "Ta.b.X", "data":{"partOfConstructionType":["C<init>(0)"]}, "subs":[
             {"name": "SR(0)", "data":{"partOfConstructionType":["C<init>(0,java.util.Set,int,java.util.List)"]}, "subs":[
              {"name": "Fi(0)", "data":{"finalField":1}},
              {"name": "Flist(1)", "data":{"finalField":1}},
              {"name": "Fset(2)", "data":{"finalField":1}},
              {"name": "C<init>(0,java.util.Set,int,java.util.List)", "data":{"methodLinks":[[],[[["P",["Ta.b.X","SR(0)","C<init>(0,java.util.Set,int,java.util.List)","Pset(0)"]],[["P",["Ta.b.X","SR(0)","C<init>(0,java.util.Set,int,java.util.List)","Pset(0)"]],"→",["F",["Ta.b.X","SR(0)","Fset(2)"]]],[["F",["Tjava.util.Set","V§m","Tjava.util.concurrent.atomic.AtomicBoolean"],["variableExpression","0-0:0-0",["P",["Ta.b.X","SR(0)","C<init>(0,java.util.Set,int,java.util.List)","Pset(0)"]]]],"≡",["F",["Tjava.util.Set","V§m","Tjava.util.concurrent.atomic.AtomicBoolean"],["variableExpression","0-0:0-0",["F",["Ta.b.X","SR(0)","Fset(2)"]]]]]],[["P",["Ta.b.X","SR(0)","C<init>(0,java.util.Set,int,java.util.List)","Pi(1)"]],[["P",["Ta.b.X","SR(0)","C<init>(0,java.util.Set,int,java.util.List)","Pi(1)"]],"→",["F",["Ta.b.X","SR(0)","Fi(0)"]]]],[["P",["Ta.b.X","SR(0)","C<init>(0,java.util.Set,int,java.util.List)","Plist(2)"]],[["P",["Ta.b.X","SR(0)","C<init>(0,java.util.Set,int,java.util.List)","Plist(2)"]],"→",["F",["Ta.b.X","SR(0)","Flist(1)"]]],[["F",["Tjava.util.List","V§m","Tjava.util.concurrent.atomic.AtomicBoolean"],["variableExpression","0-0:0-0",["P",["Ta.b.X","SR(0)","C<init>(0,java.util.Set,int,java.util.List)","Plist(2)"]]]],"≡",["F",["Tjava.util.List","V§m","Tjava.util.concurrent.atomic.AtomicBoolean"],["variableExpression","0-0:0-0",["F",["Ta.b.X","SR(0)","Flist(1)"]]]]]]],["T",["Ta.b.X","SR(0)"]],["A",["F",["Ta.b.X","SR(0)","Fi(0)"]],["F",["Ta.b.X","SR(0)","Flist(1)"]],["F",["Ta.b.X","SR(0)","Fset(2)"]]]]}},
              {"name": "Mi(2)", "data":{"getSetField":["Fi(0)",false,false]}},
              {"name": "Mlist(3)", "data":{"getSetField":["Flist(1)",false,false]}},
              {"name": "Mset(4)", "data":{"getSetField":["Fset(2)",false,false]}}]},
             {"name": "Mmethod(0)", "data":{"nonModifyingMethod":1,"structurallyNonModifyingMethod":1}},
             {"name": "MsetAdd(1,a.b.X.R)", "data":{"methodLinks":[[],[[["P",["Ta.b.X","MsetAdd(1,a.b.X.R)","Pr(0)"]],[["F",["Ta.b.X","SR(0)","Fi(0)"],["variableExpression","10-19:10-19",["P",["Ta.b.X","MsetAdd(1,a.b.X.R)","Pr(0)"]]]],"∈",["F",["Tjava.util.Set","V§$s",["Tjava.lang.Integer",1,[]]],["variableExpression","0-0:0-0",["F",["Ta.b.X","SR(0)","Fset(2)"],["variableExpression","10-9:10-9",["P",["Ta.b.X","MsetAdd(1,a.b.X.R)","Pr(0)"]]]]]]]]],["F",["Ta.b.X","SR(0)","Fset(2)"],["variableExpression","10-9:10-9",["P",["Ta.b.X","MsetAdd(1,a.b.X.R)","Pr(0)"]]]],["P",["Ta.b.X","MsetAdd(1,a.b.X.R)","Pr(0)"]]],"nonModifyingMethod":1,"structurallyNonModifyingMethod":1,"variableCauses":[[["F",["Ta.b.X","SR(0)","Fset(2)"],["variableExpression","10-9:10-9",["P",["Ta.b.X","MsetAdd(1,a.b.X.R)","Pr(0)"]]]],["Tjava.util.Set","Madd(0,E)"]],[["P",["Ta.b.X","MsetAdd(1,a.b.X.R)","Pr(0)"]],["Tjava.util.Set","Madd(0,E)"]]]}}]}
            ]
            """;

    @DisplayName("analyzer info")
    @Test
    public void test2() throws IOException {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT2);
        prepWork(X);
        LinkComputer linkComputer = new LinkComputerImpl(javaInspector);
        MethodInfo setAdd = X.findUniqueMethod("setAdd", 1);
        MethodLinkedVariables mlvSetAdd = setAdd.analysis().getOrCreate(METHOD_LINKS, () -> linkComputer.doMethod(setAdd));
        assertEquals("[0:r*.i∈0:r.set*.§es] --> -", mlvSetAdd.toString());
        assertEquals("a.b.X.setAdd(a.b.X.R):0:r, r.set", mlvSetAdd.sortedModifiedString());

        MethodInfo method = X.findUniqueMethod("method", 0);
        MethodLinkedVariables mlvMethod = method.analysis().getOrCreate(METHOD_LINKS, () -> linkComputer.doMethod(method));
        // setAdd's own parameter (and r.set, rooted in it) is not method()'s: it reaches method() through the argument,
        // on setAdd's verdict, which this link-only run does not compute. In a call cycle, the parameter carried up
        // came back to setAdd as a direct modification (MethodModification.inCallerScope, gate NOFOREIGNPARAMETER;
        // before: "a.b.X.setAdd(a.b.X.R):0:r, r.set")
        assertEquals("", mlvMethod.sortedModifiedString());
        assertTrue(method.isNonModifying());

        String s = javaInspector.print2(X.compilationUnit(), new DecoratorImpl(runtime, javaInspector.mainSources()),
                javaInspector.importComputer(4, javaInspector.mainSources()));
        assertEquals(OUTPUT2, s);
        Trie<TypeInfo> typeTrie = new Trie<>();
        typeTrie.add(X.fullyQualifiedName().split("\\."), X);
        WriteAnalysisResults writeAnalysisResults = new WriteAnalysisResults(runtime);
        File dest = new File("build/json");
        if (dest.mkdirs()) LOGGER.info("Created {}", dest);
        Codec codec = new LinkCodec(javaInspector).codec();
        writeAnalysisResults.write(dest, typeTrie, codec);
        String written = Files.readString(new File(dest, "ABX.json").toPath());
        // assertEquals(JSON2, written);

        javaInspector.invalidateAllSources();
        TypeInfo X2 = javaInspector.parse("a.b.X", INPUT2);
        LoadAnalysisResults load = new LoadAnalysisResults(javaInspector.runtime(), javaInspector.mainSources());
        load.go(codec, written);

        MethodInfo setAdd2 = X2.findUniqueMethod("setAdd", 1);
        MethodLinkedVariables mlvSetAdd2 = setAdd2.analysis().getOrNull(METHOD_LINKS, MethodLinkedVariablesImpl.class);
        assertEquals("[0:r*.i∈0:r.set*.§es] --> -", mlvSetAdd2.toString());
        assertEquals(mlvSetAdd, mlvSetAdd2);

        assertEquals(JSON2, written);
    }

    @Language("java")
    private static final String INPUT3 = """
            package a.b;
            import java.util.Map;
            import java.util.HashMap;
            import java.util.Set;
            import java.util.stream.Collectors;
            public class C<K, V> {
                Map<K, V> map;
            
                C(Map<K, V> map) { this.map = map; }
            
                private C<V, K> reverse() {
                    Map<V, K> map = new HashMap<>();
                    for(Map.Entry<K, V> entry: this.map.entrySet()) {
                        map.put(entry.getValue(), entry.getKey());
                    }
                    return new C<>(map);
                }
            }
            """;

    @Test
    public void test3() throws IOException {
        TypeInfo C = javaInspector.parse("a.b.C", INPUT3);

        PrepAnalyzer analyzer = new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build());
        analyzer.doPrimaryType(C);
        LinkComputer tlc = new LinkComputerImpl(javaInspector);
        MethodInfo reverse = C.findUniqueMethod("reverse", 0);
        MethodLinkedVariables mlvReverse0 = reverse.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(reverse));
        testLink3(mlvReverse0);

        Trie<TypeInfo> typeTrie = new Trie<>();
        typeTrie.add(C.fullyQualifiedName().split("\\."), C);
        WriteAnalysisResults writeAnalysisResults = new WriteAnalysisResults(runtime);
        Path dest = Files.createTempDirectory(tempRoot, "writeAnalysis2Test3");
        Files.createDirectories(dest);
        Codec codec = new LinkCodec(javaInspector).codec();
        writeAnalysisResults.write(dest.toFile(), typeTrie, codec);
        String written = Files.readString(new File(dest.toFile(), "ABC.json").toPath());
        LOGGER.info("Wrote {}", written);

        javaInspector.invalidateAllSources();
        TypeInfo CC = javaInspector.parse("a.b.C", INPUT3);
        LoadAnalysisResults load = new LoadAnalysisResults(javaInspector.runtime(), javaInspector.mainSources());
        load.go(codec, written);

        MethodInfo reverseCC = CC.findUniqueMethod("reverse", 0);
        MethodLinkedVariables mlvReverseCC = reverseCC.analysis().getOrNull(METHOD_LINKS, MethodLinkedVariablesImpl.class);
        assertEquals(mlvReverse0, mlvReverseCC);
        testLink3(mlvReverseCC);
    }

    private void testLink3(MethodLinkedVariables mlv) {
        String expected = """
                [] --> reverse.map.§<$$>s~this.map.§<$$>s,reverse.map.§<$$>s[-1]∩this.map.§<$$>s,reverse.map.§<$$>s[-2]∩this.map.§<$$>s\
                """;
        assertEquals(expected, mlv.toString());

        // the slice link now sorts after the whole-field ~ link: take link(1)
        DependentVariable vksSlice = (DependentVariable) mlv.ofReturnValue().link(1).from();
        assertEquals("Type param V[]", vksSlice.parameterizedType().toString());
        FieldReference vks = (FieldReference) vksSlice.arrayVariable();
        assertEquals("§vks", vks.fieldInfo().name());
        assertEquals("java.util.Map", vks.fieldInfo().owner().fullyQualifiedName());
        assertEquals("Type java.util.Map.§VK[]", vks.parameterizedType().toString());
        TypeInfo vk = vks.parameterizedType().typeInfo();
        assertTrue(Util.isContainerType(vk));
        assertEquals(2, vk.fields().size());
        assertEquals("java.util.Map", vk.compilationUnitOrEnclosingType().getRight().fullyQualifiedName());
    }

    @Language("java")
    private static final String INPUT4 = """
            package a.b;
            import java.util.AbstractMap;
            import java.util.Map;
            import java.util.stream.Stream;
            public class C<K, V> {
                public Map.Entry<Stream<K>, Stream<V>> oneInstance(K x, V y) {
                    return new AbstractMap.SimpleEntry<>(Stream.of(x), Stream.of(y));
                }
            }
            """;

    @Test
    public void test4() throws IOException {
        TypeInfo C = javaInspector.parse("a.b.C", INPUT4);

        PrepAnalyzer analyzer = new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build());
        analyzer.doPrimaryType(C);
        LinkComputer tlc = new LinkComputerImpl(javaInspector);

        MethodInfo oneInstance = C.findUniqueMethod("oneInstance", 2);
        MethodLinkedVariables mlvOne = oneInstance.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(oneInstance));

        testLink4(mlvOne);

        Trie<TypeInfo> typeTrie = new Trie<>();
        typeTrie.add(C.fullyQualifiedName().split("\\."), C);
        WriteAnalysisResults writeAnalysisResults = new WriteAnalysisResults(runtime);
        File dest = new File("build/json");
        if (dest.mkdirs()) LOGGER.info("Created {}", dest);
        Codec codec = new LinkCodec(javaInspector).codec();
        writeAnalysisResults.write(dest, typeTrie, codec);
        String written = Files.readString(new File(dest, "ABC.json").toPath());

        LOGGER.info("Encoded: {}", written);

        javaInspector.invalidateAllSources();
        TypeInfo CC = javaInspector.parse("a.b.C", INPUT4);
        LoadAnalysisResults load = new LoadAnalysisResults(javaInspector.runtime(), javaInspector.mainSources());
        load.go(codec, written);


        MethodInfo oneCC = CC.findUniqueMethod("oneInstance", 2);
        MethodLinkedVariables mlvOneCC = oneCC.analysis().getOrNull(METHOD_LINKS, MethodLinkedVariablesImpl.class);
        assertEquals(mlvOne, mlvOneCC);
        testLink4(mlvOneCC);
    }

    @Language("java")
    private static final String INPUT5 = """
            package a.b;
            import java.util.HashMap;
            public class C {
                private final HashMap<String, Integer> a = new HashMap<>();
                private final HashMap<Long, StringBuilder> b = new HashMap<>();
                void putA(HashMap<String, Integer> other) { a.putAll(other); }
                void putB(HashMap<Long, StringBuilder> other) { b.putAll(other); }
            }
            """;

    /*
     Two of HashMap's containers have the same name, java.util.HashMap.§$$, and different fields (String and Integer,
     Long and StringBuilder). The reader made one object per name, so the second method read back the first one's
     container (fernflower, 2026-11-12).
     */
    @DisplayName("containers with the same name and other fields read back as two")
    @Test
    public void test5() throws IOException {
        TypeInfo C = javaInspector.parse("a.b.C", INPUT5);
        PrepAnalyzer analyzer = new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build());
        analyzer.doPrimaryType(C);
        LinkComputer tlc = new LinkComputerImpl(javaInspector);
        MethodInfo putA = C.findUniqueMethod("putA", 1);
        MethodInfo putB = C.findUniqueMethod("putB", 1);
        MethodLinkedVariables mlvA = putA.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(putA));
        MethodLinkedVariables mlvB = putB.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(putB));

        Trie<TypeInfo> typeTrie = new Trie<>();
        typeTrie.add(C.fullyQualifiedName().split("\\."), C);
        Path dest = Files.createTempDirectory(tempRoot, "writeAnalysis2Test5");
        Codec codec = new LinkCodec(javaInspector).codec();
        new WriteAnalysisResults(runtime).write(dest.toFile(), typeTrie, codec);
        String written = Files.readString(new File(dest.toFile(), "ABC.json").toPath());
        LOGGER.info("Wrote {}", written);
        // not vacuous: both definitions of the one name are in the file
        assertTrue(written.contains("\"U§$$\""), written);
        assertTrue(written.contains("Tjava.lang.Integer") && written.contains("Tjava.lang.StringBuilder"), written);

        javaInspector.invalidateAllSources();
        TypeInfo CC = javaInspector.parse("a.b.C", INPUT5);
        new LoadAnalysisResults(javaInspector.runtime(), javaInspector.mainSources()).go(codec, written);
        MethodLinkedVariables mlvA2 = CC.findUniqueMethod("putA", 1).analysis()
                .getOrNull(METHOD_LINKS, MethodLinkedVariablesImpl.class);
        MethodLinkedVariables mlvB2 = CC.findUniqueMethod("putB", 1).analysis()
                .getOrNull(METHOD_LINKS, MethodLinkedVariablesImpl.class);
        assertTrue(containerFieldTypes(mlvA).contains("§$$"), containerFieldTypes(mlvA));
        assertTrue(containerFieldTypes(mlvB).contains("§$$"), containerFieldTypes(mlvB));
        assertEquals(mlvA, mlvA2);
        assertEquals(mlvB, mlvB2);
        assertEquals(containerFieldTypes(mlvA), containerFieldTypes(mlvA2));
        assertEquals(containerFieldTypes(mlvB), containerFieldTypes(mlvB2));
    }

    // the field types of every container a summary's links name, which equality of the variables does not compare
    private static String containerFieldTypes(MethodLinkedVariables mlv) {
        java.util.TreeSet<String> out = new java.util.TreeSet<>();
        mlv.ofParameters().forEach(links -> links.forEach(link -> java.util.stream.Stream.of(link.from(), link.to())
                .forEach(v -> {
                    var pt = v.parameterizedType();
                    if (pt.typeInfo() != null && Util.isContainerType(pt.typeInfo())) {
                        out.add(pt.typeInfo().fullyQualifiedName() + pt.typeInfo().fields().stream()
                                .map(f -> f.type().toString()).toList());
                    }
                })));
        return out.toString();
    }

    private void testLink4(MethodLinkedVariables mlvOne) {
        assertEquals("""
                [0:x∩1:y, 1:y∩0:x] --> oneInstance.§<$S$S>.§$s∋0:x,oneInstance.§<$S$S>.§$s∩1:y,oneInstance.§<$S$S>.§$~2s∩0:x,oneInstance.§<$S$S>.§$~2s∋1:y\
                """, mlvOne.toString());

        FieldReference ks = (FieldReference) mlvOne.ofReturnValue().link(0).from();
        assertEquals("§ks", ks.fieldInfo().name());
        assertEquals("java.util.AbstractMap.SimpleEntry.§KSVS", ks.fieldInfo().owner().fullyQualifiedName());
        assertEquals("Type param K[]", ks.parameterizedType().toString());

        FieldReference ksvs = (FieldReference) ks.scopeVariable();
        assertEquals("§ksvs", ksvs.fieldInfo().name());
        assertEquals("Type java.util.AbstractMap.SimpleEntry.§KSVS", ksvs.parameterizedType().toString());
        assertEquals("java.util.Map.Entry", ksvs.fieldInfo().owner().fullyQualifiedName());
        assertTrue(Util.isContainerType(ksvs.parameterizedType().typeInfo()));
    }
}
