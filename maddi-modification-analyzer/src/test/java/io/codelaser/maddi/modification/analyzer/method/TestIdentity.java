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

package io.codelaser.maddi.modification.analyzer.method;

import static io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.METHOD_LINKS;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Objects;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.codelaser.maddi.modification.prepwork.ParameterLocals;

import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.statement.TryStatement;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.link.impl.LinkComputerImpl;
import io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;
import io.codelaser.maddi.modification.prepwork.variable.VariableData;
import io.codelaser.maddi.modification.prepwork.variable.VariableInfo;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;


public class TestIdentity extends CommonTest {

    @Language("java")
    private static final String INPUT1 = """
            import static java.util.Objects.requireNonNull;
            
            import java.io.PrintWriter;
            import java.io.StringWriter;
            
            public class ExceptionUtils {
              public static String printStackTrace(Throwable throwable) {
                requireNonNull(throwable, "throwable may not be null");
                StringWriter stringWriter = new StringWriter();
                try (PrintWriter printWriter = new PrintWriter(stringWriter)) {
                  throwable.printStackTrace(printWriter);
                }
                return stringWriter.toString();
              }
            }
            """;

    @DisplayName("using @Identity method")
    @Test
    public void test1() {
        TypeInfo B = javaInspector.parse("ExceptionUtils", INPUT1);
        List<Info> ao = prepWork(B);
        analyzer.go(ao);
    }


    @Language("java")
    private static final String INPUT2 = """
            import java.net.MalformedURLException;
            import java.net.URL;
            
            public class X {
            
                public static URL method(URL jarURL) {
                    String jarfile = jarURL.toString();
                    try {
                        return new URL(jarfile);
                    } catch (MalformedURLException e) {
                        return jarURL;
                    }
                }
            }
            """;

    @DisplayName("should not be @Identity method, two return statements")
    @Test
    public void test2() {
        TypeInfo B = javaInspector.parse("X", INPUT2);
        PrepAnalyzer analyzer = new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build());
        analyzer.doPrimaryType(B);
        LinkComputer tlc = new LinkComputerImpl(javaInspector);
        tlc.doPrimaryType(B);

        MethodInfo method = B.findUniqueMethod("method", 1);
        VariableData vd = VariableDataImpl.of(method.methodBody().lastStatement());
        VariableInfo viRv = vd.variableInfo(method.fullyQualifiedName());
        assertEquals("D:-, A:[1.0.0, 1.1.0, 1=M]", viRv.assignments().toString());

        TryStatement ts = (TryStatement)method.methodBody().statements().get(1);
        VariableData vdMain = VariableDataImpl.of(ts.block().statements().getFirst());
        VariableInfo viRvMain = vdMain.variableInfo(method.fullyQualifiedName());
        assertEquals("method←$_v", viRvMain.linkedVariables().toString());

        VariableData vdCatch = VariableDataImpl.of(ts.catchClauses().getFirst().block().statements().getFirst());
        VariableInfo viRvCatch  = vdCatch.variableInfo(method.fullyQualifiedName());
        assertEquals("method←$_v,method←0:jarURL", viRvCatch.linkedVariables().toString());

        assertEquals("method←$_v,method←0:jarURL", viRv.linkedVariables().toString());

    }


    @Language("java")
    private static final String INPUT3 = """
            public class X {
            
                public int method(int amb, int num) {
                    int x1 = 0, x2 = 1, y1 = 1, y2 = 0, q, r, x, y;
                    if (amb == 0)
                        return num;
                    while (amb > 0) {
                        q = num / amb;
                        r = num - q * amb;
                        x = x2 - q * x1;
                        y = y2 - q * y1;
                        num = amb;
                        amb = r;
                        x2 = x1;
                        x1 = x;
                        y2 = y1;
                        y1 = y;
                    }
                    return num;
                }
            }
            """;

    @DisplayName("should not be @Identity method, num has been re-assigned")
    @Test
    public void test3() {
        TypeInfo B = javaInspector.parse("X", INPUT3);
        List<Info> ao = prepWork(B);
        analyzer.go(ao);

        MethodInfo method = B.findUniqueMethod("method", 2);
        VariableData vd = VariableDataImpl.of(method.methodBody().lastStatement());
        VariableInfo viRv = vd.variableInfo(method.fullyQualifiedName());
        // the openjdk parser zero-pads statement indices to the block's digit width (this method body has >= 10
        // statements), so '1' -> '01' and '3' -> '03'
        assertEquals("D:-, A:[01.0.0, 03]", viRv.assignments().toString());
        // #9 (Bart, 12-21): 'num = amb' in the loop, so the result can be the caller's amb
        assertEquals(ParameterLocals.ON ? "method←0:amb,method←1:num" : "method←1:num",
                viRv.linkedVariables().toString());

        assertFalse(method.isIdentity());
    }


    @Language("java")
    private static final String INPUT4 = """
            import java.io.File;
            
            public class B {
              public static File[] add(File[] list, File item) {
                if (null == item) return list;
                else if (null == list) return new File[] {item};
                else {
                  int len = list.length;
                  File[] copier = new File[len + 1];
                  System.arraycopy(list, 0, copier, 0, len);
                  copier[len] = item;
                  return copier;
                }
              }
            }""";

    @DisplayName("should not be @Identity method")
    @Test
    public void test4() {
        TypeInfo B = javaInspector.parse("B", INPUT4);
        List<Info> ao = prepWork(B);
        analyzer.go(ao);

        MethodInfo method = B.findUniqueMethod("add", 2);
        VariableData vd = VariableDataImpl.of(method.methodBody().lastStatement());
        VariableInfo viRv = vd.variableInfo(method.fullyQualifiedName());
        assertEquals("D:-, A:[0.0.0, 0.1.0.0.0, 0.1.0.1.4, 0.1.0=M, 0=M]", viRv.assignments().toString());
        // no add[0].§m≡1:item.§m since 2026-10-12: java.io.File is @Immutable in the JDK hints (like Path), so it
        // has no mutable content to share
        assertEquals("add←0:list,add←$_v,add∋1:item,add[0]←1:item,add.§$←0:list.§$",
                viRv.linkedVariables().toString());

        MethodLinkedVariables mlv = method.analysis().getOrNull(METHOD_LINKS, MethodLinkedVariablesImpl.class);
        assertEquals("""
                [-, -] --> add←0:list,add←$_v,add∋1:item,add[0]←1:item,add.§$←0:list.§$\
                """, mlv.toString());

        assertFalse(method.isIdentity());
    }


    @Language("java")
    private static final String INPUT5 = """
            public class B {
                private static int method(long lVal) { return (int)lVal; }
            }
            """;

    @DisplayName("should not be @Identity method: long to int cast")
    @Test
    public void test5() {
        TypeInfo B = javaInspector.parse("B", INPUT5);
        List<Info> ao = prepWork(B);
        analyzer.go(ao);

        MethodInfo method = B.findUniqueMethod("method", 1);
        MethodLinkedVariables mlv = method.analysis().getOrNull(METHOD_LINKS, MethodLinkedVariablesImpl.class);
        assertEquals("[-] --> -", mlv.toString());
        assertFalse(method.isIdentity());
    }

    @Language("java")
    String INPUT6 = """
            package a.b.ii;
            import java.util.Objects;
            class C1 {
                interface II {
                    void method2(int i);
                    void method1(String s);
                }
                void method(II ii) { // cannot change
                    II ii2 = Objects.requireNonNull(ii);
                    ii2.method2(1);
                }
                void method2(II ii) { // changes
                    II ii2 = Objects.requireNonNull(ii);
                    ii2.method1("1");
                }
            }
            """;

    /*
     Distilled from closed-core SqlUtil.getConditionItem (2026-08-02, jfocus M2 'condition' bucket):
     a FRESH-FILL FACTORY — new object, fields fed from the parameter's content, returned. Its return links
     are all FACE links (rv.value ← 0:theInfo.name); there is no direct rv link at all. doIdentityAnalysis's
     allMatch was VACUOUSLY true on that shape, certifying a method that returns a different type than its
     first parameter as @Identity — and downstream, jfocus-standardize's walker aliased the call's result
     variable to the argument ('condition ≙ icIncomingCostState'), losing the declaration and killing 155
     methods on one assertion. Identity needs positive evidence: a direct rv ≡/← p0 link.
     */
    @Language("java")
    private static final String INPUT7 = """
            package a.b;
            public class F {
                static class Info { String name; }
                static class Item { Object value; }
                public static Item make(Info theInfo, long id) {
                    Item q = new Item();
                    q.value = theInfo.name;
                    return q;
                }
            }
            """;

    @DisplayName("fresh-fill factory: faces-only return links must not be vacuously @Identity")
    @Test
    public void test7() {
        TypeInfo F = javaInspector.parse("a.b.F", INPUT7);
        List<Info> ao = prepWork(F);
        analyzer.go(ao);

        MethodInfo make = F.findUniqueMethod("make", 2);
        MethodLinkedVariables mlv = make.analysis().getOrNull(METHOD_LINKS, MethodLinkedVariablesImpl.class);
        assertFalse(mlv.ofReturnValue().isEmpty(),
                "the regression needs non-empty, faces-only return links; got " + mlv);
        assertTrue(mlv.ofReturnValue().stream().noneMatch(l -> l.from().equals(mlv.ofReturnValue().primary())),
                "the regression needs NO direct rv link (vacuous-allMatch shape); got " + mlv);
        assertFalse(make.isIdentity(),
                "a method returning a fresh object of a different type is never @Identity; mlv=" + mlv);
    }

    @DisplayName("identity and variables linked to object")
    @Test
    public void test6() {
        TypeInfo X = javaInspector.parse("a.b.ii.C1", INPUT6);
        List<Info> ao = prepWork(X);
        analyzer.go(ao);

        TypeInfo objects = javaInspector.compiledTypesManager().type(Objects.class);
        MethodInfo requireNonNull = objects.findUniqueMethod("requireNonNull", 1);
        assertTrue(requireNonNull.isIdentity());
        MethodLinkedVariables mlvRnn = requireNonNull.analysis().getOrNull(METHOD_LINKS, MethodLinkedVariablesImpl.class);
        assertEquals("[-] --> requireNonNull←0:obj", mlvRnn.toString());

        MethodInfo method = X.findUniqueMethod("method", 1);

        VariableData vd0 = VariableDataImpl.of(method.methodBody().statements().getFirst());
        VariableInfo vi0ii2 = vd0.variableInfo("ii2");
        assertEquals("ii2.§m≡0:ii.§m,ii2←0:ii", vi0ii2.linkedVariables().toString());

        MethodCall call2 = (MethodCall) method.methodBody().statements().getLast().expression();
        Value.VariableBooleanMap vbm = call2.analysis().getOrNull(LinkComputerImpl.VARIABLES_LINKED_TO_OBJECT,
                ValueImpl.VariableBooleanMapImpl.class);
        assertEquals("a.b.ii.C1.method(a.b.ii.C1.II):0:ii=false, ii2=true", vbm.toString());

    }

    /*
     A null-guarding method returns something else on one branch. 'List.of()' links to nothing, so the return
     links held only 'rv ← 0:l' and the method came out @Identity; refactor-base then aliased 'nonNull(steps)' to
     'steps' and dropped the guard ('nonNull(steps).size() == 0' became 'steps.isEmpty()'). Every return must
     yield the parameter.
     */
    @Language("java")
    private static final String INPUT8 = """
            package a.b;
            import java.util.List;
            import java.util.Objects;
            class N {
                static <T> List<T> nonNull(List<T> l) {
                    return l == null ? List.of() : l;
                }
                static <T> List<T> nonNullIf(List<T> l) {
                    if (l == null) return List.of();
                    return l;
                }
                static <T> List<T> nonNullLocal(List<T> l) {
                    List<T> r = l;
                    if (r == null) r = List.of();
                    return r;
                }
                static String orNull(String s) {
                    return s.isEmpty() ? null : s;
                }
                static <T> List<T> checked(List<T> l) {
                    if (l == null) throw new IllegalArgumentException();
                    return l;
                }
                static <T> List<T> viaLocal(List<T> l) {
                    List<T> r = l;
                    return r;
                }
                static <T> List<T> conditionalOnItself(List<T> l, boolean b) {
                    return b ? l : (List<T>) l;
                }
                static <T> List<T> viaRequireNonNull(List<T> l) {
                    return Objects.requireNonNull(l);
                }
            }
            """;

    @DisplayName("a branch returning something other than the parameter is never @Identity")
    @Test
    public void test8() {
        TypeInfo N = javaInspector.parse("a.b.N", INPUT8);
        List<Info> ao = prepWork(N);
        analyzer.go(ao);

        for (String name : List.of("nonNull", "nonNullIf", "nonNullLocal", "orNull")) {
            assertFalse(N.findUniqueMethod(name, 1).isIdentity(), name);
        }
        for (String name : List.of("checked", "viaLocal", "viaRequireNonNull")) {
            assertTrue(N.findUniqueMethod(name, 1).isIdentity(), name);
        }
        assertTrue(N.findUniqueMethod("conditionalOnItself", 2).isIdentity());
    }
}
