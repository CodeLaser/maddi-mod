package io.codelaser.maddi.modification.analyzer.modification;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.intellij.lang.annotations.Language;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl;

/**
 * A reassigned parameter is replaced by a local in every expression of the body (prepwork's ParameterLocals). A switch
 * expression has statements in it, and the replacement copied those: a copy has no variable data, and the analysis of
 * the method, and of its callers, ended in a NullPointerException (100 on trino, OrcTypeConverter.toOrcType).
 */
public class TestReassignedParameterInSwitchExpression extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            public class X {
                enum E { A, B }
                static List<String> copy(List<String> in) { return new ArrayList<>(in); }
                static List<String> block(E e, List<String> list) {
                    return switch (e) {
                        case A -> { list = copy(list); yield list; }
                        case B -> list;
                    };
                }
                static List<String> nested(E e, List<String> list) {
                    return switch (e) {
                        case A -> switch (list.size()) {
                            case 0 -> { list = copy(list); yield list; }
                            default -> list;
                        };
                        case B -> list;
                    };
                }
                static List<String> throwing(E e, List<String> list) {
                    list = copy(list);
                    return switch (e) {
                        case A -> throw new IllegalStateException(list.toString());
                        case B -> copy(list);
                    };
                }
                static List<String> modifies(E e, List<String> list) {
                    return switch (e) {
                        case A -> { list.add("x"); list = copy(list); yield list; }
                        case B -> list;
                    };
                }
            }
            """;

    @DisplayName("the statements in a switch expression keep their analysis when a parameter is reassigned")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> order = prepWork(X);
        // as in production, with the reachability pass; a failure in the analysis of a method leaves it without links
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(20).setModificationViaReachability(true).build()).analyze(order);
        for (String name : List.of("block", "nested", "throwing", "modifies")) {
            MethodInfo method = X.findUniqueMethod(name, 2);
            assertNotNull(method.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                    MethodLinkedVariablesImpl.class), name);
            assertEquals("modifies".equals(name), method.parameters().get(1).isModified(), name);
        }
    }

    @DisplayName("the elements come from the parameter")
    @Test
    public void links() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        analyzer.go(prepWork(X));
        for (String name : List.of("block", "nested")) {
            String links = X.findUniqueMethod(name, 2).analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                    MethodLinkedVariablesImpl.class).ofReturnValue().toString();
            assertTrue(links.contains(name + ".§es⊆1:list.§es"), links);
        }
    }
}
