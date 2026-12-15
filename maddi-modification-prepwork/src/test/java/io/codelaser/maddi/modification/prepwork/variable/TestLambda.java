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

package io.codelaser.maddi.modification.prepwork.variable;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.expression.ConstructorCall;
import io.codelaser.maddi.cst.api.expression.Lambda;
import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.statement.LocalVariableCreation;
import io.codelaser.maddi.cst.api.statement.Statement;
import io.codelaser.maddi.modification.prepwork.CommonTest;
import io.codelaser.maddi.modification.prepwork.MethodAnalyzer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;

public class TestLambda extends CommonTest {

    @Language("java")
    private static final String INPUT1 = """
            package a.b;
            import java.util.stream.IntStream;
            public class X {
                void method(byte[] b) {
                    IntStream.iterate(0, i -> i < b.length, i -> i + 1);
                }
            }
            """;


    @DisplayName("lambda parameters")
    @Test
    public void test1() {
        TypeInfo X = javaInspector.parse(ABX, INPUT1);
        PrepAnalyzer analyzer = new PrepAnalyzer(runtime);
        analyzer.doPrimaryType(X);

        MethodInfo method = X.findUniqueMethod("method", 1);
        Statement s0 = method.methodBody().statements().getFirst();
        VariableData vd0 = VariableDataImpl.of(s0);
        // we don't want the variables that have been created in the lambda. We do get b
        assertEquals("a.b.X.method(byte[]):0:b", vd0.knownVariableNamesToString());
        Lambda lambda = (Lambda) ((MethodCall) s0.expression()).parameterExpressions().get(1);
        assertTrue(lambda.methodInfo().typeInfo().analysis().getOrDefault(MethodAnalyzer.VARIABLES_OF_ENCLOSING_METHOD,
                MethodAnalyzer.EMPTY_VARIABLE_INFO_MAP).isEmpty());
        assertEquals("a.b.X.$0.test(int)", lambda.methodInfo().fullyQualifiedName());
        Statement l0 = lambda.methodInfo().methodBody().statements().getFirst();
        assertEquals("return i<b.length;", l0.print(runtime.qualificationFullyQualifiedNames()).toString());
        VariableData vdL0 = VariableDataImpl.of(l0);
        assertEquals("a.b.X.$0.test(int), a.b.X.$0.test(int):0:i, a.b.X.method(byte[]):0:b",
                vdL0.knownVariableNamesToString());

        Lambda lambda2 = (Lambda) ((MethodCall) s0.expression()).parameterExpressions().get(2);
        assertEquals("a.b.X.$1.applyAsInt(int)", lambda2.methodInfo().fullyQualifiedName());
    }


    @Language("java")
    private static final String INPUT2 = """
            import java.io.*;
            import java.util.*;
            
            public class X {
            
                public static void method(final String extension, File currentDir, List<File> filesList) {
                    String lc = extension.toLowerCase();
                    String[] files = currentDir.list(new FilenameFilter() {
            
                        public boolean accept(File dir, String name) {
                            File f = new File(dir, name);
                            return f.isDirectory() || name.endsWith(lc);
                        }
                    });
                    for (String filename : files) {
                        File f = new File(currentDir, filename);
                        if (f.isDirectory())
                            method(extension, f, filesList);
                        else
                            filesList.add(f);
                    }
                }
            }
            """;


    @DisplayName("created in lambda")
    @Test
    public void test2() {
        TypeInfo X = javaInspector.parse("X", INPUT2);
        PrepAnalyzer analyzer = new PrepAnalyzer(runtime);
        analyzer.doPrimaryType(X);
        MethodInfo method = X.findUniqueMethod("method", 3);
        LocalVariableCreation lvc = (LocalVariableCreation) method.methodBody().statements().get(1);
        MethodCall mc = (MethodCall) lvc.localVariable().assignmentExpression();
        ConstructorCall cc = (ConstructorCall) mc.parameterExpressions().getFirst();
        TypeInfo anon = cc.anonymousClass();
        assertEquals("lc", anon.analysis().getOrDefault(MethodAnalyzer.VARIABLES_OF_ENCLOSING_METHOD,
                MethodAnalyzer.EMPTY_VARIABLE_INFO_MAP).sortedByFqn());
        VariableData vd1 = VariableDataImpl.of(lvc);
        VariableInfo vi1Lc = vd1.variableInfo("lc");
        assertEquals("1", vi1Lc.reads().toString());
        assertEquals("D:0, A:[0]", vi1Lc.assignments().toString());
    }

    @Language("java")
    private static final String INPUT3 = """
            import java.io.File;
            import java.net.URI;
            
            public class X {
            
                public void open(File file) throws Exception {
                    if (file != null) {
                        File fixedFile = new File(file.getAbsoluteFile().toString()) {
            
                            public URI toURI() {
                                try {
                                    return new URI("file://" + getAbsolutePath());
                                } catch (Exception e) {
                                    return super.toURI();
                                }
                            }
                        };
                    }
                }
            }
            """;

    @DisplayName("created in anonymous type, with parameters in constructor call")
    @Test
    public void test3() {
        TypeInfo X = javaInspector.parse("X", INPUT3);
        PrepAnalyzer analyzer = new PrepAnalyzer(runtime);
        analyzer.doPrimaryType(X);
        MethodInfo methodInfo = X.findUniqueMethod("open", 1);
        VariableData vd = VariableDataImpl.of(methodInfo.methodBody().statements().getFirst().block().statements().getFirst());
        // important: test 'file' parameter present
        assertEquals("X.open(java.io.File):0:file, fixedFile", vd.knownVariableNamesToString());
    }


    @Language("java")
    private static final String INPUT4 = """
            package a.b;
            import java.util.stream.IntStream;
            public class X {
                void method(byte[] b) {
                    int max = b.length/2;
                    IntStream.iterate(0, i -> i < max, i -> i + 1);
                }
            }
            """;


    @DisplayName("lambda parameters and closure")
    @Test
    public void test4() {
        TypeInfo X = javaInspector.parse(ABX, INPUT4);
        PrepAnalyzer analyzer = new PrepAnalyzer(runtime);
        analyzer.doPrimaryType(X);

        MethodInfo method = X.findUniqueMethod("method", 1);
        Statement s1 = method.methodBody().statements().get(1);
        VariableData vd1 = VariableDataImpl.of(s1);
        // we don't want the variables that have been created in the lambda. We do get b, max
        assertEquals("a.b.X.method(byte[]):0:b, max", vd1.knownVariableNamesToString());
        Lambda lambda = (Lambda) ((MethodCall) s1.expression()).parameterExpressions().get(1);
        assertEquals("max", lambda.methodInfo().typeInfo().analysis()
                .getOrDefault(MethodAnalyzer.VARIABLES_OF_ENCLOSING_METHOD,
                        MethodAnalyzer.EMPTY_VARIABLE_INFO_MAP).sortedByFqn());
        assertEquals("a.b.X.$0.test(int)", lambda.methodInfo().fullyQualifiedName());
        Statement l0 = lambda.methodInfo().methodBody().statements().getFirst();
        assertEquals("return i<max;", l0.print(runtime.qualificationFullyQualifiedNames()).toString());
        VariableData vdL0 = VariableDataImpl.of(l0);
        assertEquals("a.b.X.$0.test(int), a.b.X.$0.test(int):0:i, max", vdL0.knownVariableNamesToString());
    }


    @Language("java")
    private static final String INPUT5 = """
            package a.b;
            import java.util.stream.IntStream;
            public class X {
                void method(int k) {
                    int[] max = new int[] { k };
                    IntStream.iterate(0, i -> i < max[0], i -> i + 1);
                }
            }
            """;


    @DisplayName("lambda parameters and closure, 2")
    @Test
    public void test5() {
        TypeInfo X = javaInspector.parse(ABX, INPUT5);
        PrepAnalyzer analyzer = new PrepAnalyzer(runtime);
        analyzer.doPrimaryType(X);

        MethodInfo method = X.findUniqueMethod("method", 1);
        Statement s1 = method.methodBody().statements().get(1);
        VariableData vd1 = VariableDataImpl.of(s1);
        // we don't want the variables that have been created in the lambda. We do get b, max
        assertEquals("a.b.X.method(int):0:k, max, max[0]", vd1.knownVariableNamesToString());
        Lambda lambda = (Lambda) ((MethodCall) s1.expression()).parameterExpressions().get(1);
        assertEquals("max", lambda.methodInfo().typeInfo().analysis()
                .getOrDefault(MethodAnalyzer.VARIABLES_OF_ENCLOSING_METHOD,
                        MethodAnalyzer.EMPTY_VARIABLE_INFO_MAP).sortedByFqn());
        assertEquals("a.b.X.$0.test(int)", lambda.methodInfo().fullyQualifiedName());
        Statement l0 = lambda.methodInfo().methodBody().statements().getFirst();
        assertEquals("return i<max[0];", l0.print(runtime.qualificationFullyQualifiedNames()).toString());
        VariableData vdL0 = VariableDataImpl.of(l0);
        assertEquals("a.b.X.$0.test(int), a.b.X.$0.test(int):0:i, max, max[0]", vdL0.knownVariableNamesToString());

        VariableInfo max0 = vd1.variableInfo("max[0]");
        assertEquals("1", max0.reads().toString());
        assertEquals("D:0, A:[]", max0.assignments().toString());

        VariableInfo max = vd1.variableInfo("max");
        assertEquals("1", max.reads().toString());
        assertEquals("D:0, A:[0]", max.assignments().toString());
    }


    @Language("java")
    private static final String INPUT6 = """
            package a.b;
            import java.util.stream.IntStream;
            import java.util.List;
            
            public abstract class X {
            
                private record R(String r) {}
                private record Wrapper(String w) {}
                abstract List<Wrapper> diff(Wrapper[] w1, Wrapper[] w2);
            
                public List<Wrapper> diffLines(List<R> list1, List<R> list2) {
                    Wrapper[] r1 = list1.stream().map(r -> new Wrapper(r.r)).toArray(Wrapper[]::new);
                    Wrapper[] r2 = list2.stream().map(r -> new Wrapper(r.r)).toArray(Wrapper[]::new);
                    List<Wrapper> rawDiffs = diff(r1, r2);
                    for (int i = 0; i < rawDiffs.size(); ++i) {
                        System.out.println(rawDiffs.get(i));
                    }
                    return List.copyOf(rawDiffs);
                }
            }
            """;


    @DisplayName("lambda parameters and closure, 3")
    @Test
    public void test6() {
        TypeInfo X = javaInspector.parse(ABX, INPUT6);
        PrepAnalyzer analyzer = new PrepAnalyzer(runtime);
        analyzer.doPrimaryType(X);

        MethodInfo method = X.findUniqueMethod("diffLines", 2);
        Statement s1 = method.methodBody().statements().get(1);
        VariableData vd1 = VariableDataImpl.of(s1);
        // we don't want the variables that have been created in the lambda. We do get b, max
        assertEquals("""
                a.b.X.diffLines(java.util.List,java.util.List):0:list1, a.b.X.diffLines(java.util.List,java.util.List):1:list2, r1, r2\
                """, vd1.knownVariableNamesToString());
    }

    @Language("java")
    private static final String INPUT7 = """
            package a.b;
            import java.util.function.Function;
            public class X {
                Long m(Function<String, Long> function) {
                    return function.apply("s");
                }
                record  R(long id) {}
                R makeR(String s) {
                    return new R(s.length());
                }
                void method() {
                    Long id = m(status -> {
                      String string = status.toLowerCase();
                      return makeR(string).id;
                    });
                    int[] array = { 10, 20, 0, 15, 0, 5 };
                    for (int i = 0; i < array.length; i++) {
                      final int index = i;
                      array[index] ++;
                    }
                }
            }
            """;

    @DisplayName("variable in lambda")
    @Test
    public void test7() {
        TypeInfo X = javaInspector.parse(ABX, INPUT7);
        PrepAnalyzer analyzer = new PrepAnalyzer(runtime);
        analyzer.doPrimaryType(X);

    }


    @Language("java")
    private static final String INPUT_NESTED = """
            package a.b;
            import java.util.function.IntPredicate;
            public class X {
                int f1;
                int run(IntPredicate p) {
                    return p.test(f1) ? 1 : 0;
                }
                void method(int x) {
                    int y = x + 1;
                    f1 = run(k -> run(j -> j == y) > k);
                }
            }
            """;

    /*
    A lambda inside a lambda reads a local of the enclosing method. The inner lambda may read what the outer one may:
    the outer lambda's body has no statement before the inner one, so its own closure is all that tells it y is a
    local of the enclosing method. Without it the read of y was dropped, and statement 1 did not read y: split method
    then left y out of what an extracted run hands back (timefold-solver AbstractBiConstraintStreamTest,
    `.filter(entity -> entity.getValue() == value1)` inside `buildScoreDirector(factory -> ...)`).
    */
    @DisplayName("a local read in a lambda nested in a lambda")
    @Test
    public void nestedLambdaReadsTheEnclosingMethodsLocal() {
        TypeInfo X = javaInspector.parse(ABX, INPUT_NESTED);
        PrepAnalyzer analyzer = new PrepAnalyzer(runtime);
        analyzer.doPrimaryType(X);

        MethodInfo method = X.findUniqueMethod("method", 1);
        VariableData vd1 = VariableDataImpl.of(method.methodBody().statements().get(1));
        VariableInfo y = vd1.variableInfo("y");
        assertEquals("1", y.reads().toString(), "the statements that read y (left: statement 1, whose nested lambda"
                                                 + " reads it); right: what prep recorded");
    }
}
