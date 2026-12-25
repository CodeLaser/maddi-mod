package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.StringJoiner;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.expression.Lambda;
import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.link.CommonTest;

/**
 * CodeLaser/maddi-mod#310, opt-out NODEEPELEMENTFUNCTION: the functions that a call hands the elements of a container to, and that
 * modify something in them without changing their structure ('l -> l.get(0).setLength(0)').
 */
public class TestDeepElementFunction extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            import java.util.function.Function;
            class X {
                static void each(List<List<StringBuilder>> in) { in.forEach(l -> l.get(0).setLength(0)); }
                static void filter(List<List<StringBuilder>> in) { in.stream().filter(l -> l.get(0).isEmpty()); }
                static void sort(List<List<StringBuilder>> in) { Collections.sort(in, (l, m) -> 0); }
                static void andThen(Function<String, List<StringBuilder>> in) { in.andThen(l -> l.get(0)); }
            }
            """;

    private final boolean before = MethodModification.DEEP_ELEMENT_FUNCTION;

    @AfterEach
    public void reset() {
        MethodModification.DEEP_ELEMENT_FUNCTION = before;
    }

    @DisplayName("a function that modifies deeply is listed as such, and only with the gate")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        // every lambda is taken to modify its first argument, deeply
        X.methods().forEach(m -> m.methodBody().visit(e -> {
            if (e instanceof Lambda lambda) {
                var analysis = lambda.methodInfo().parameters().getFirst().analysis();
                analysis.setAllowControlledOverwrite(PropertyImpl.UNMODIFIED_PARAMETER, ValueImpl.BoolImpl.FALSE);
                analysis.setAllowControlledOverwrite(PropertyImpl.STRUCTURALLY_UNMODIFIED_PARAMETER, ValueImpl.BoolImpl.TRUE);
            }
            return true;
        }));
        MethodModification.DEEP_ELEMENT_FUNCTION = true;
        assertEquals("in 0 deep", functions(X, "each"));
        assertEquals("in.stream() 0 deep", functions(X, "filter"));
        assertEquals("in 0 deep", functions(X, "sort"));
        // a function does not hold what it returns
        assertEquals("", functions(X, "andThen"));

        MethodModification.DEEP_ELEMENT_FUNCTION = false;
        for (String name : List.of("each", "filter", "sort", "andThen")) assertEquals("", functions(X, name));
    }

    private static String functions(TypeInfo X, String name) {
        StringJoiner result = new StringJoiner(", ");
        X.findUniqueMethod(name, 1).methodBody().visit(e -> {
            if (e instanceof Lambda) return false;
            if (e instanceof MethodCall mc) {
                for (var list : List.of(MethodModification.elementFunctions(mc),
                        MethodModification.lazyStageElementFunctions(mc), MethodModification.staticElementFunctions(mc))) {
                    list.forEach(f -> result.add(f.container() + " " + f.argumentIndex() + (f.deepOnly() ? " deep" : "")));
                }
            }
            return true;
        });
        return result.toString();
    }
}
