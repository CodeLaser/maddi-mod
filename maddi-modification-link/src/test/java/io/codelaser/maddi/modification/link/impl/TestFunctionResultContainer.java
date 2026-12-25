package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/**
 * CodeLaser/maddi-mod#310: in 'Stream<R> flatMap(Function<T, Stream<R>>)' the function returns what the method returns,
 * not an R as in 'map'. The summary made from the signature did not see that R, and flatMap's result was linked to
 * nothing (ShallowMethodLinkComputer.FUNCTION_RESULT_CONTAINER).
 */
public class TestFunctionResultContainer extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package PACKAGE;
            import java.util.List;
            import java.util.stream.Stream;
            class X {
                static Stream<StringBuilder> map(List<List<StringBuilder>> in) { return in.stream().map(l -> l.get(0)); }
                static Stream<StringBuilder> lambda(List<List<StringBuilder>> in) { return in.stream().flatMap(l -> l.stream()); }
                static Stream<StringBuilder> reference(List<List<StringBuilder>> in) { return in.stream().flatMap(List::stream); }
                static Stream<StringBuilder> fresh(List<List<StringBuilder>> in) {
                    return in.stream().flatMap(l -> Stream.of(new StringBuilder()));
                }
            }
            """;

    private final boolean before = ShallowMethodLinkComputer.FUNCTION_RESULT_CONTAINER;

    @AfterEach
    public void reset() {
        ShallowMethodLinkComputer.FUNCTION_RESULT_CONTAINER = before;
    }

    private String links(String pkg, boolean on) {
        ShallowMethodLinkComputer.FUNCTION_RESULT_CONTAINER = on;
        TypeInfo X = javaInspector.parse(pkg + ".X", INPUT.replace("PACKAGE", pkg));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        LinkComputerImpl linkComputer = new LinkComputerImpl(javaInspector, LinkComputer.Options.TEST);
        StringBuilder sb = new StringBuilder();
        for (MethodInfo m : X.methods()) sb.append(m.name()).append(": ").append(linkComputer.doMethod(m)).append('\n');
        return sb.toString();
    }

    @DisplayName("the elements of flatMap's result are elements of the source's elements")
    @Test
    public void test() {
        assertEquals("""
                map: [-] --> map.§ts∈0:in.§ess
                lambda: [-] --> lambda.§m←0:in.§m,lambda.§ts⊆0:in.§ess
                reference: [-] --> reference.§m←0:in.§m,reference.§ts⊆0:in.§ess
                fresh: [-] --> -
                """, links("a.on", true));
    }

    @DisplayName("without it, flatMap's result has no links")
    @Test
    public void without() {
        assertEquals("""
                map: [-] --> map.§ts∈0:in.§ess
                lambda: [-] --> -
                reference: [-] --> -
                fresh: [-] --> -
                """, links("a.off", false));
    }
}
