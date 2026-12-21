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

import io.codelaser.maddi.cst.api.variable.LocalVariable;
import io.codelaser.maddi.modification.prepwork.ParameterLocals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.expression.ConstructorCall;
import io.codelaser.maddi.cst.api.expression.Lambda;
import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.statement.IfElseStatement;
import io.codelaser.maddi.cst.api.statement.Statement;
import io.codelaser.maddi.cst.api.statement.WhileStatement;
import io.codelaser.maddi.modification.prepwork.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;

public class TestReads extends CommonTest {

    @Language("java")
    private static final String INPUT1 = """
            package a.b;
            public class X {
                public static int arrayIndexOf(byte[] array, byte[] subsequence, int fromIndex) {
                    if (subsequence.length == 0)
                        return 0;
                    else {
                        int j;
                        int stop = (array.length - subsequence.length) + 1;
                        while (fromIndex < stop) {
                            if (array[fromIndex] == subsequence[0]) {
                                j = 1;
                                while (j < subsequence.length) {
                                    if (array[fromIndex + j] == subsequence[j])
                                        j++;
                                    else
                                        break;
                                }
                                if (j == subsequence.length)
                                    return fromIndex;
                            }
                            fromIndex++;
                        }
                        return -1;
                    }
                }
            }
            """;

    @DisplayName("nested while, array access")
    @Test
    public void test1() {
        TypeInfo X = javaInspector.parse(ABX, INPUT1);
        MethodInfo method = X.findUniqueMethod("arrayIndexOf", 3);
        PrepAnalyzer analyzer = new PrepAnalyzer(runtime);
        analyzer.doMethod(method);
        IfElseStatement ie0 = (IfElseStatement) method.methodBody().statements().getFirst();
        Statement outerWhile = ie0.elseBlock().statements().get(2);
        WhileStatement innerWhile = (WhileStatement) outerWhile.block().statements().getFirst().block().statements().get(1);
        IfElseStatement ieInInner = (IfElseStatement) innerWhile.block().statements().getFirst();
        VariableData vd = VariableDataImpl.of(ieInInner);
        ParameterInfo fromIndex = method.parameters().get(2);
        VariableInfo viFromIndex = vd.variableInfo(fromIndex);
        if (ParameterLocals.ON) {
            // #9 (PARAMLOCAL): fromIndex is reassigned, so the body reads its local, which holds the caller's object
            // from before the method; the parameter itself is not read in the body
            assertEquals("-", viFromIndex.reads().toString());
            LocalVariable local = ParameterLocals.locals(runtime, method).get(fromIndex);
            assertEquals("0.1.2-E, 0.1.2.0.0-E, 0.1.2.0.0.0.1.0.0-E, 0.1.2;E",
                    vd.variableInfo(local).reads().toString());
        } else {
            assertEquals("0.1.2-E, 0.1.2.0.0-E, 0.1.2.0.0.0.1.0.0-E, 0.1.2;E", viFromIndex.reads().toString());
        }
    }


    @Language("java")
    private static final String INPUT2 = """
            package a.b;
            import java.util.Arrays;
            public class X {
                public static float method(Float[] array, float f) {
                   return Arrays.stream(array).filter(v -> {
                       System.out.println("in filter, value "+v);
                       return v == f;
                   }).findFirst().orElseThrow();
                }
            }
            """;

    @DisplayName("reads in lambdas")
    @Test
    public void test2() {
        TypeInfo X = javaInspector.parse(ABX, INPUT2);
        MethodInfo method = X.findUniqueMethod("method", 2);
        PrepAnalyzer analyzer = new PrepAnalyzer(runtime);
        analyzer.doPrimaryType(X);

        Statement returnStatement = method.methodBody().lastStatement();
        VariableData vd = VariableDataImpl.of(returnStatement);
        ParameterInfo f = method.parameters().get(1);
        VariableInfo vif = vd.variableInfo(f);
        assertEquals("0", vif.reads().toString());

        MethodCall mc1 = (MethodCall) returnStatement.expression();
        MethodCall mc2 = (MethodCall) mc1.object();
        MethodCall mc3 = (MethodCall) mc2.object();
        Lambda lambda = (Lambda) mc3.parameterExpressions().getFirst();
        MethodInfo test = lambda.methodInfo();
        Statement return2 = test.methodBody().lastStatement();

        VariableData vd2 = VariableDataImpl.of(return2);
        VariableInfo vif2 = vd2.variableInfo(f);
        assertEquals("1", vif2.reads().toString());
    }

    @Language("java")
    private static final String INPUT3 = """
            package a.b;
            import java.util.Arrays;
            import java.util.function.Predicate;
            public class X {
                static class Auto implements AutoCloseable {
                    Auto(float f) { }
                    @Override
                    public void close() {
                    }
                }
                public static float method(Float[] array, float f) {
                    try(Auto a = new Auto(f)) {
                       return Arrays.stream(array).filter(new Predicate<Float>() {
                           @Override
                           public boolean test(Float v) {
                               System.out.println("in filter, value "+v);
                               return internalEquals(v);
                           }
                           private boolean internalEquals(float v) {
                               return f == v;
                           }
                       }).findFirst().orElseThrow();
                   }
                }
            }
            """;

    @DisplayName("reads in anonymous type + try/resource")
    @Test
    public void test3() {
        TypeInfo X = javaInspector.parse(ABX, INPUT3);
        MethodInfo method = X.findUniqueMethod("method", 2);
        PrepAnalyzer analyzer = new PrepAnalyzer(runtime);
        analyzer.doPrimaryType(X);

        Statement returnStatement = method.methodBody().lastStatement().block().lastStatement();
        VariableData vd = VariableDataImpl.of(returnStatement);
        ParameterInfo f = method.parameters().get(1);
        VariableInfo vif = vd.variableInfo(f);
        assertEquals("0+0, 0.0.0", vif.reads().toString());

        MethodCall mc1 = (MethodCall) returnStatement.expression();
        MethodCall mc2 = (MethodCall) mc1.object();
        MethodCall mc3 = (MethodCall) mc2.object();
        ConstructorCall cc = (ConstructorCall) mc3.parameterExpressions().getFirst();
        MethodInfo test = cc.anonymousClass().findUniqueMethod("internalEquals", 1);
        Statement return2 = test.methodBody().lastStatement();

        VariableData vd2 = VariableDataImpl.of(return2);
        VariableInfo vif2 = vd2.variableInfo(f);
        assertEquals("0", vif2.reads().toString());
    }

    @Language("java")
    public static final String INPUT4 = """
            import java.io.File;
            import java.io.IOException;
            import java.nio.file.Files;
            import java.nio.file.Path;
            import java.util.List;
            import java.util.regex.Pattern;
            import java.util.stream.Collectors;
            import java.util.stream.Stream;
            class X{
                private List<File> find(Path sourceDirectory) {
                    try(Stream<Path> sourceDocumentCandidates=Files.walk(sourceDirectory)) {
                        return sourceDocumentCandidates.filter(Files::isRegularFile)
                            .filter(path -> {
                                String s = sourceDirectory.relativize(path).toString();
                                return s.isEmpty();
                            })
                            .map(Path::toFile).collect(Collectors.toList());
                    } catch(IOException e){
                        throw new RuntimeException();
                    }
                }
            }
            """;

    @DisplayName("variant with LVC, that fails")
    @Test
    public void test4() {
        TypeInfo X = javaInspector.parse("X", INPUT4);
        PrepAnalyzer prepAnalyzer = new PrepAnalyzer(runtime);
        prepAnalyzer.doPrimaryType(X);
        MethodInfo find = X.findUniqueMethod("find", 1);
        ParameterInfo sourceDirectory = find.parameters().getFirst();
        Statement last = find.methodBody().lastStatement();
        VariableData vdLast = VariableDataImpl.of(last);
        VariableInfo viSd = vdLast.variableInfo(sourceDirectory);
        assertEquals("0+0, 0.0.0", viSd.reads().toString());
    }

    @Language("java")
    public static final String INPUT5 = """
            import java.io.IOException;
            import java.io.InputStream;
            import java.nio.ByteBuffer;
            import java.nio.channels.ReadableByteChannel;
            
            public class X {
            
                public static ReadableByteChannel newChannel(final InputStream in) {
                    return new ReadableByteChannel() {
            
                        public boolean open = true;
            
                        public int read(ByteBuffer dst) throws IOException {
                            assert dst.hasArray();
                            byte[] array = dst.array();
                            int arrayOffset = dst.arrayOffset();
                            int totalRead = 0;
                            int bytesRead = 0;
                            int bytesToRead;
                            while ((bytesToRead = dst.remaining()) > 0) {
                                if ((totalRead > 0) && !(in.available() > 0)) {
                                    break;
                                }
                                int pos = dst.position();
                                bytesRead = in.read(array, arrayOffset + pos, bytesToRead);
                                if (bytesRead < 0) {
                                    break;
                                } else {
                                    dst.position(pos + bytesRead);
                                    totalRead += bytesRead;
                                }
                            }
                            if ((bytesRead < 0) && (totalRead == 0)) {
                                return -1;
                            }
                            return totalRead;
                        }
            
                        public boolean isOpen() {
                            return open;
                        }
            
                        public void close() throws IOException {
                            in.close();
                            open = false;
                        }
                    };
                }
            }
            """;

    @DisplayName("copyReadsFromAnonymousMethod for field initializer 'true'")
    @Test
    public void test5() {
        TypeInfo X = javaInspector.parse("X", INPUT5);
        PrepAnalyzer prepAnalyzer = new PrepAnalyzer(runtime);
        prepAnalyzer.doPrimaryType(X);
    }


    @Language("java")
    private static final String INPUT_FIRST = """
            package a.b;
            public class Y {
                static int bump(int p, int q) {
                    System.out.println(q);
                    p = p + q;
                    return p;
                }
            }
            """;

    // #9 (PARAMLOCAL), what a source-level consumer reads (refactor-base's firstAssignmentVariables): the first
    // statement neither assigns the local of the reassigned parameter nor reads the parameter; the local is defined
    // before the method, and the assignment 'p = p + q' is the local's, in statement 1
    @DisplayName("a reassigned parameter's local is not assigned in the first statement")
    @Test
    public void parameterLocalFirstStatement() {
        TypeInfo Y = javaInspector.parse("a.b.Y", INPUT_FIRST);
        MethodInfo method = Y.findUniqueMethod("bump", 2);
        new PrepAnalyzer(runtime).doMethod(method);
        ParameterInfo p = method.parameters().getFirst();
        VariableData vd0 = VariableDataImpl.of(method.methodBody().statements().getFirst());
        if (!ParameterLocals.ON) return;
        LocalVariable local = ParameterLocals.locals(runtime, method).get(p);
        VariableInfo localAt0 = vd0.variableInfo(local);
        assertEquals("D:-, A:[]", localAt0.assignments().toString());
        assertEquals("-", localAt0.reads().toString());
        assertEquals("D:-, A:[]", vd0.variableInfo(p).assignments().toString());
        assertEquals("-", vd0.variableInfo(p).reads().toString());
        VariableData vd1 = VariableDataImpl.of(method.methodBody().statements().get(1));
        assertEquals("D:-, A:[1]", vd1.variableInfo(local).assignments().toString());
    }
}
