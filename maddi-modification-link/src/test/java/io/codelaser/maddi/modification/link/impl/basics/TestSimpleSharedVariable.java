package io.codelaser.maddi.modification.link.impl.basics;

import static io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.METHOD_LINKS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.link.impl.LinkComputerImpl;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;
import io.codelaser.maddi.modification.prepwork.variable.VariableData;
import io.codelaser.maddi.modification.prepwork.variable.VariableInfo;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;


public class TestSimpleSharedVariable extends CommonTest {
    @Language("java")
    private static final String INPUT1 = """
            package a.b;
            import java.util.List;
            class X {
                String method(List<String> in) {
                    List<String> copy = in;
                    return copy.getFirst();
                }
            }
            """;

    @DisplayName("direct assignment")
    @Test
    public void test1() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT1);
        PrepAnalyzer analyzer = new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build());
        analyzer.doPrimaryType(X);
        LinkComputer tlc = new LinkComputerImpl(javaInspector, (statementIndex, graph) -> {
            if ("1".equals(statementIndex)) {
                Assertions.assertEquals("""
                        $__sv_copy ≻ $__sv_copy.§es   1($__sv_copy ≻ $__sv_copy.§es)
                        return method ≤ $__sv_copy   *[return method ∈ $__sv_copy.§es, $__sv_copy.§es ≺ $__sv_copy]
                        return method ∈ $__sv_copy.§es   1(return method ∈ $__sv_copy.§es)
                        $__sv_copy.§es ≺ $__sv_copy   1($__sv_copy.§es ≺ $__sv_copy)
                        $__sv_copy.§es ∋ return method   1($__sv_copy.§es ∋ return method)
                        """, graph.printClosure());
            }
        });
        MethodInfo method = X.findUniqueMethod("method", 1);
        MethodLinkedVariables mlv = method.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(method));
        assertEquals("[-] --> method∈0:in.§es", mlv.toString());
    }

    @Language("java")
    private static final String INPUT2 = """
            package a.b;
            import java.util.List;
            class X {
                String method(List<String> in) {
                    List<String> copy = in;
                    String first = copy.getFirst();
                    return first;
                }
            }
            """;

    @DisplayName("away from return")
    @Test
    public void test2() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT2);
        PrepAnalyzer analyzer = new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build());
        analyzer.doPrimaryType(X);
        LinkComputer tlc = new LinkComputerImpl(javaInspector, (statementIndex, graph) -> {
            if ("1".equals(statementIndex)) {
                Assertions.assertEquals("""
                        $__sv_copy ≥ first   *[$__sv_copy ≻ $__sv_copy.§es, $__sv_copy.§es ∋ first]
                        $__sv_copy ≻ $__sv_copy.§es   1($__sv_copy ≻ $__sv_copy.§es)
                        first ≤ $__sv_copy   *[first ∈ $__sv_copy.§es, $__sv_copy.§es ≺ $__sv_copy]
                        first ∈ $__sv_copy.§es   1(first ∈ $__sv_copy.§es)
                        $__sv_copy.§es ≺ $__sv_copy   1($__sv_copy.§es ≺ $__sv_copy)
                        $__sv_copy.§es ∋ first   1($__sv_copy.§es ∋ first)
                        """, graph.printClosure());
            }
            if ("2".equals(statementIndex)) {
                Assertions.assertEquals("""
                        $__sv_copy ≥ $__sv_return method   *[$__sv_copy ≻ $__sv_copy.§es, $__sv_copy.§es ∋ $__sv_return method]
                        $__sv_copy ≻ $__sv_copy.§es   1($__sv_copy ≻ $__sv_copy.§es)
                        $__sv_return method ≤ $__sv_copy   *[$__sv_return method ∈ $__sv_copy.§es, $__sv_copy.§es ≺ $__sv_copy]
                        $__sv_return method ∈ $__sv_copy.§es   2($__sv_return method ∈ $__sv_copy.§es)
                        $__sv_copy.§es ≺ $__sv_copy   1($__sv_copy.§es ≺ $__sv_copy)
                        $__sv_copy.§es ∋ $__sv_return method   2($__sv_copy.§es ∋ $__sv_return method)
                        """, graph.printClosure());
            }
        });
        MethodInfo method = X.findUniqueMethod("method", 1);
        MethodLinkedVariables mlv = method.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(method));
        assertEquals("[-] --> method∈0:in.§es", mlv.toString());
    }


    @Language("java")
    private static final String INPUT3 = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            class X {
                String method(List<String> in) {
                    List<String> copy = new ArrayList<>(in);
                    String first = copy.getFirst();
                    return first;
                }
            }
            """;

    @DisplayName("add new ArrayList")
    @Test
    public void test3() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT3);
        PrepAnalyzer analyzer = new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build());
        analyzer.doPrimaryType(X);
        LinkComputer tlc = new LinkComputerImpl(javaInspector, (statementIndex, graph) -> {
            if ("0".equals(statementIndex)) {
                assertEquals("""
                        0:in ∩ copy   implicit
                        0:in ≻ 0:in.§es   0(0:in ≻ 0:in.§es)
                        0:in ≥ copy.§es   *[0:in ≻ 0:in.§es, 0:in.§es ⊇ copy.§es]
                        copy ∩ 0:in   implicit
                        copy ∩ 0:in.§es   implicit
                        copy ≻ copy.§es   0(copy ≻ copy.§es)
                        0:in.§es ≺ 0:in   0(0:in.§es ≺ 0:in)
                        0:in.§es ∩ copy   implicit
                        0:in.§es ⊇ copy.§es   0(0:in.§es ⊇ copy.§es)
                        copy.§es ≤ 0:in   *[copy.§es ⊆ 0:in.§es, 0:in.§es ≺ 0:in]
                        copy.§es ≺ copy   0(copy.§es ≺ copy)
                        copy.§es ⊆ 0:in.§es   0(copy.§es ⊆ 0:in.§es)
                        """, graph.printClosure());
            }
            // (3 choose 2) = 3 combinations; always x2 because of symmetry
            if ("1".equals(statementIndex)) {
                assertEquals("""
                        0:in ∩ copy   implicit
                        0:in ≥ first   *[0:in ≻ 0:in.§es, 0:in.§es ∋ first] support: 0:in.§es ⊇ copy.§es, copy.§es ∋ first
                        0:in ≻ 0:in.§es   0(0:in ≻ 0:in.§es)
                        0:in ≥ copy.§es   *[0:in ≻ 0:in.§es, 0:in.§es ⊇ copy.§es]
                        copy ∩ 0:in   implicit
                        copy ≥ first   *[copy ≻ copy.§es, copy.§es ∋ first]
                        copy ∩ 0:in.§es   implicit
                        copy ≻ copy.§es   0(copy ≻ copy.§es)
                        first ≤ 0:in   *[first ∈ 0:in.§es, 0:in.§es ≺ 0:in] support: copy.§es ⊆ 0:in.§es, first ∈ copy.§es
                        first ≤ copy   *[first ∈ copy.§es, copy.§es ≺ copy]
                        first ∈ 0:in.§es   *[first ∈ copy.§es, copy.§es ⊆ 0:in.§es]
                        first ∈ copy.§es   1(first ∈ copy.§es)
                        0:in.§es ≺ 0:in   0(0:in.§es ≺ 0:in)
                        0:in.§es ∩ copy   implicit
                        0:in.§es ∋ first   *[0:in.§es ⊇ copy.§es, copy.§es ∋ first]
                        0:in.§es ⊇ copy.§es   0(0:in.§es ⊇ copy.§es)
                        copy.§es ≤ 0:in   *[copy.§es ⊆ 0:in.§es, 0:in.§es ≺ 0:in]
                        copy.§es ≺ copy   0(copy.§es ≺ copy)
                        copy.§es ∋ first   1(copy.§es ∋ first)
                        copy.§es ⊆ 0:in.§es   0(copy.§es ⊆ 0:in.§es)
                        """, graph.printClosure());
            }
            // now comes a new variable, but because it goes into an equivalence group, it remains (3 choose 2)
            // the alternative was 6 instead of 2 related to first+return
            if ("2".equals(statementIndex)) {
                assertEquals("""
                        $__sv_return method ≤ 0:in   *[$__sv_return method ∈ 0:in.§es, 0:in.§es ≺ 0:in] support: $__sv_return method ∈ copy.§es, copy.§es ⊆ 0:in.§es
                        $__sv_return method ≤ copy   *[$__sv_return method ∈ copy.§es, copy.§es ≺ copy]
                        $__sv_return method ∈ 0:in.§es   *[$__sv_return method ∈ copy.§es, copy.§es ⊆ 0:in.§es]
                        $__sv_return method ∈ copy.§es   2($__sv_return method ∈ copy.§es)
                        0:in ≥ $__sv_return method   *[0:in ≻ 0:in.§es, 0:in.§es ∋ $__sv_return method] support: 0:in.§es ⊇ copy.§es, copy.§es ∋ $__sv_return method
                        0:in ∩ copy   implicit
                        0:in ≻ 0:in.§es   0(0:in ≻ 0:in.§es)
                        0:in ≥ copy.§es   *[0:in ≻ 0:in.§es, 0:in.§es ⊇ copy.§es]
                        copy ≥ $__sv_return method   *[copy ≻ copy.§es, copy.§es ∋ $__sv_return method]
                        copy ∩ 0:in   implicit
                        copy ∩ 0:in.§es   implicit
                        copy ≻ copy.§es   0(copy ≻ copy.§es)
                        0:in.§es ∋ $__sv_return method   *[0:in.§es ⊇ copy.§es, copy.§es ∋ $__sv_return method]
                        0:in.§es ≺ 0:in   0(0:in.§es ≺ 0:in)
                        0:in.§es ∩ copy   implicit
                        0:in.§es ⊇ copy.§es   0(0:in.§es ⊇ copy.§es)
                        copy.§es ∋ $__sv_return method   2(copy.§es ∋ $__sv_return method)
                        copy.§es ≤ 0:in   *[copy.§es ⊆ 0:in.§es, 0:in.§es ≺ 0:in]
                        copy.§es ≺ copy   0(copy.§es ≺ copy)
                        copy.§es ⊆ 0:in.§es   0(copy.§es ⊆ 0:in.§es)
                        """, graph.printClosure());
            }
        });
        MethodInfo method = X.findUniqueMethod("method", 1);
        MethodLinkedVariables mlv = method.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(method));
        assertEquals("[-] --> method∈0:in.§es", mlv.toString());
    }


    @Language("java")
    private static final String INPUT4 = """
            package a.b;
            import java.util.ArrayList;import java.util.Collections;
            import java.util.List;
            class X {
                String field;
                String second;
                List<String> method(List<String> in) {
                    List<String> copy = in;
                    copy.add(field);
                    copy = new ArrayList<>();
                    copy.add(second);
                    return copy;
                }
            }
            """;

    @DisplayName("Simple reassignment")
    @Test
    public void test4() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT4);
        PrepAnalyzer analyzer = new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build());
        analyzer.doPrimaryType(X);

        LinkComputerImpl linkComputer = new LinkComputerImpl(javaInspector, (statementIndex, graph) -> {
            if ("1".equals(statementIndex) || "2".equals(statementIndex)) {
                Assertions.assertEquals("""
                        $__sv_copy ≥ this.field   *[$__sv_copy ≻ $__sv_copy.§es, $__sv_copy.§es ∋ this.field]
                        $__sv_copy ≻ $__sv_copy.§es   1($__sv_copy ≻ $__sv_copy.§es)
                        this.field ≤ $__sv_copy   *[this.field ∈ $__sv_copy.§es, $__sv_copy.§es ≺ $__sv_copy]
                        this.field ∈ $__sv_copy.§es   1(this.field ∈ $__sv_copy.§es)
                        $__sv_copy.§es ≺ $__sv_copy   1($__sv_copy.§es ≺ $__sv_copy)
                        $__sv_copy.§es ∋ this.field   1($__sv_copy.§es ∋ this.field)
                        """, graph.printClosure());
            }
            if ("3".equals(statementIndex)) {
                Assertions.assertEquals("""
                        $__sv_copy ≥ this.field   *[$__sv_copy ≻ $__sv_copy.§es, $__sv_copy.§es ∋ this.field]
                        $__sv_copy ≻ $__sv_copy.§es   1($__sv_copy ≻ $__sv_copy.§es)
                        this.field ≤ $__sv_copy   *[this.field ∈ $__sv_copy.§es, $__sv_copy.§es ≺ $__sv_copy]
                        this.field ∈ $__sv_copy.§es   1(this.field ∈ $__sv_copy.§es)
                        this.second ≤ copy   *[this.second ∈ copy.§es, copy.§es ≺ copy]
                        this.second ∈ copy.§es   3(this.second ∈ copy.§es)
                        copy ≥ this.second   *[copy ≻ copy.§es, copy.§es ∋ this.second]
                        copy ≻ copy.§es   3(copy ≻ copy.§es)
                        $__sv_copy.§es ≺ $__sv_copy   1($__sv_copy.§es ≺ $__sv_copy)
                        $__sv_copy.§es ∋ this.field   1($__sv_copy.§es ∋ this.field)
                        copy.§es ∋ this.second   3(copy.§es ∋ this.second)
                        copy.§es ≺ copy   3(copy.§es ≺ copy)
                        """, graph.printClosure());
            }
            if ("4".equals(statementIndex)) {
                Assertions.assertEquals("""
                        $__sv_copy ≥ this.field   *[$__sv_copy ≻ $__sv_copy.§es, $__sv_copy.§es ∋ this.field]
                        $__sv_copy ≻ $__sv_copy.§es   1($__sv_copy ≻ $__sv_copy.§es)
                        $__sv_return method ≥ this.second   *[$__sv_return method ≻ $__sv_return method.§es, $__sv_return method.§es ∋ this.second]
                        $__sv_return method ≻ $__sv_return method.§es   4($__sv_return method ≻ $__sv_return method.§es)
                        this.field ≤ $__sv_copy   *[this.field ∈ $__sv_copy.§es, $__sv_copy.§es ≺ $__sv_copy]
                        this.field ∈ $__sv_copy.§es   1(this.field ∈ $__sv_copy.§es)
                        this.second ≤ $__sv_return method   *[this.second ∈ $__sv_return method.§es, $__sv_return method.§es ≺ $__sv_return method]
                        this.second ∈ $__sv_return method.§es   4(this.second ∈ $__sv_return method.§es)
                        $__sv_copy.§es ≺ $__sv_copy   1($__sv_copy.§es ≺ $__sv_copy)
                        $__sv_copy.§es ∋ this.field   1($__sv_copy.§es ∋ this.field)
                        $__sv_return method.§es ≺ $__sv_return method   4($__sv_return method.§es ≺ $__sv_return method)
                        $__sv_return method.§es ∋ this.second   4($__sv_return method.§es ∋ this.second)
                        """, graph.printClosure());
            }
        });
        MethodInfo method = X.findUniqueMethod("method", 1);
        ParameterInfo in = method.parameters().getFirst();
        MethodLinkedVariables mlvListAdd = method.analysis().getOrCreate(METHOD_LINKS,
                () -> linkComputer.doMethod(method));

        VariableData vd1 = VariableDataImpl.of(method.methodBody().statements().get(1));
        VariableInfo copy1 = vd1.variableInfo("copy");
        assertTrue(copy1.isModified());
        VariableInfo in1 = vd1.variableInfo(in);
        assertTrue(in1.isModified());

        VariableData vd2 = VariableDataImpl.of(method.methodBody().statements().get(2));
        VariableInfo field2 = vd2.variableInfo("a.b.X.field");
        assertEquals("this.field∈0:in.§es", field2.linkedVariables().toString());
        VariableInfo copy2 = vd2.variableInfo("copy");
        // '-' because we're not tracking the intermediary variable
        assertEquals("-", copy2.linkedVariables().toString());

        VariableData vd3 = VariableDataImpl.of(method.methodBody().statements().get(3));
        VariableInfo copy3 = vd3.variableInfo("copy");
        assertEquals("copy.§es∋this.second", copy3.linkedVariables().toString());

        // important that this.second not part of 0:in
        // also important is that 0:in remains modified...
        assertEquals("[0:in*.§es∋this.field] --> method.§es∋this.second", mlvListAdd.toString());
    }

}
