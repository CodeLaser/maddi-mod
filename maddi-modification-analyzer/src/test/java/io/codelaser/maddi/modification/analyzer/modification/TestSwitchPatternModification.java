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
package io.codelaser.maddi.modification.analyzer.modification;

import static io.codelaser.maddi.cst.impl.analysis.PropertyImpl.DOWNCAST_PARAMETER;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl;

/**
 * A parameter is modified through the binding of a switch pattern: {@code switch (o) { case StringBuilder sb ->
 * sb.append(1); ... }}. The binding is the selector (a type pattern) or a component of it (a record pattern), as the
 * binding of a pattern-matching {@code instanceof} is, and the pattern's type is a downcast of the selector.
 * <p>
 * The bug, in both modes, until the switch code bound its patterns as ExpressionVisitor.instanceOf does: nothing
 * tied a case's binding to the selector, so the parameter read unmodified and no downcast was recorded. Gate
 * NOSWITCHPATTERNBINDING restores that.
 */
public class TestSwitchPatternModification extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.List;
            public class X {
                record Box(List<Integer> list) { }
                static void cast(Object o) { ((List<Integer>) o).add(1); }
                static void inst(Object o) { if (o instanceof List<?> l) ((List<Integer>) l).add(1); }
                static void instRecord(Object o) { if (o instanceof Box(List<Integer> l)) l.add(1); }
                static void switchStmt(Object o) {
                    switch (o) {
                        case StringBuilder sb -> sb.append(1);
                        case List<?> l -> ((List<Integer>) l).add(1);
                        default -> { }
                    }
                }
                static void switchStmtOld(Object o) {
                    switch (o) {
                        case StringBuilder sb: sb.append(1); break;
                        default: break;
                    }
                }
                static void switchStmtRecord(Object o) {
                    switch (o) {
                        case Box(List<Integer> l) -> l.add(1);
                        default -> { }
                    }
                }
                static void switchStmtOldRecord(Object o) {
                    switch (o) {
                        case Box(List<Integer> l): l.add(1); break;
                        default: break;
                    }
                }
                static int switchExpr(Object o) {
                    return switch (o) {
                        case StringBuilder sb -> { sb.append(1); yield 1; }
                        case List<?> l -> l.size();
                        default -> 0;
                    };
                }
                static int switchExprRecord(Object o) {
                    return switch (o) {
                        case Box(List<Integer> l) -> { l.add(1); yield 1; }
                        default -> 0;
                    };
                }
                static final class Keep {
                    Object f;
                    void stmt(Object o) {
                        switch (o) {
                            case List<?> l -> f = l;
                            default -> { }
                        }
                    }
                    void stmtOld(Object o) {
                        switch (o) {
                            case List<?> l: f = l; break;
                            default: break;
                        }
                    }
                    int expr(Object o) {
                        return switch (o) {
                            case List<?> l -> { f = l; yield 1; }
                            default -> 0;
                        };
                    }
                    void inst(Object o) { if (o instanceof List<?> l) f = l; }
                }
                static int switchRead(Object o) {
                    return switch (o) {
                        case StringBuilder sb -> sb.length();
                        case List<?> l -> l.size();
                        default -> 0;
                    };
                }
            }
            """;

    @Test
    public void defaultMode() {
        run(false);
    }

    @Test
    public void modificationReachability() {
        run(true);
    }

    // what is stored through a binding is the selector: the parameter is linked to the field, as with instanceof.
    // The switch expression keeps the modification companion as well: the binding of its block is still in the
    // graph when the method ends, where a statement's block removes its locals. Without the run ends of a colon-form
    // switch (#245, gate NOSWITCHRUNENDS), stmtOld lost the modification of 'this'.
    @Test
    public void storedThroughBinding() {
        boolean off = System.getenv("NOSWITCHPATTERNBINDING") != null;
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).build()).analyze(ao);
        TypeInfo keep = X.findSubType("Keep");
        StringBuilder sb = new StringBuilder();
        for (String m : List.of("inst", "stmt", "stmtOld", "expr")) {
            MethodInfo mi = keep.findUniqueMethod(m, 1);
            sb.append(m).append(' ').append(mi.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                    MethodLinkedVariablesImpl.class)).append(' ').append(mi.parameters().getFirst().analysis()
                    .getOrDefault(PropertyImpl.INDEPENDENT_PARAMETER, ValueImpl.IndependentImpl.DEPENDENT)).append('\n');
        }
        assertEquals(off ? """
                inst [0:o→this*.f] --> - @Independent(hc=true)
                stmt [-] --> - @Independent
                stmtOld [-] --> - @Independent
                expr [-] --> - @Independent
                """ : """
                inst [0:o→this*.f] --> - @Independent(hc=true)
                stmt [0:o→this*.f] --> - @Independent(hc=true)
                stmtOld [0:o→this%s.f] --> - @Independent(hc=true)
                expr [0:o→this*.f,0:o.§m≡this*.f.§m] --> - @Independent(hc=true)
                """.formatted(System.getenv("NOSWITCHRUNENDS") != null ? "" : "*"), sb.toString());
    }

    private void run(boolean modificationViaReachability) {
        boolean off = System.getenv("NOSWITCHPATTERNBINDING") != null;
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(modificationViaReachability).build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String m : List.of("cast", "inst", "instRecord", "switchStmt", "switchStmtOld", "switchStmtRecord",
                "switchStmtOldRecord", "switchExpr", "switchExprRecord", "switchRead")) {
            ParameterInfo o = X.findUniqueMethod(m, 1).parameters().getFirst();
            ValueImpl.VariableToTypeInfoSetImpl downcast = o.analysis().getOrNull(DOWNCAST_PARAMETER,
                    ValueImpl.VariableToTypeInfoSetImpl.class);
            // the types sorted: the value holds a set
            String types = downcast == null ? "-" : downcast.variableToTypeInfoSet().entrySet().stream()
                    .map(e -> e.getKey().simpleName() + "->" + e.getValue().stream().map(Object::toString).sorted()
                            .toList()).sorted().collect(Collectors.joining(", "));
            sb.append(m).append(' ').append(types).append(' ')
                    .append(o.isUnmodified() ? "U" : "M").append('\n');
        }
        String switches = off ? """
                switchStmt - U
                switchStmtOld - U
                switchStmtRecord - U
                switchStmtOldRecord - U
                switchExpr - U
                switchExprRecord - U
                switchRead - U
                """ : """
                switchStmt o->[java.lang.StringBuilder, java.util.List] M
                switchStmtOld o->[java.lang.StringBuilder] M
                switchStmtRecord o->[a.b.X.Box] M
                switchStmtOldRecord o->[a.b.X.Box] M
                switchExpr o->[java.lang.StringBuilder, java.util.List] M
                switchExprRecord o->[a.b.X.Box] M
                switchRead o->[java.lang.StringBuilder, java.util.List] U
                """;
        assertEquals("""
                cast o->[java.util.List] M
                inst o->[java.util.List] M
                instRecord o->[a.b.X.Box] M
                """ + switches, sb.toString(), "per method: the parameter's recorded downcasts, and Unmodified or"
                                               + " Modified, modReach=" + modificationViaReachability);
    }
}
