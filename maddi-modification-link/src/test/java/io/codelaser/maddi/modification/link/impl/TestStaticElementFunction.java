package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.HashSet;
import java.util.Set;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.link.CommonTest;

/** CodeLaser/maddi-mod#304: which arguments of a static library method hold the elements its function modifies. */
public class TestStaticElementFunction extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            import java.util.function.*;
            import java.util.stream.*;
            class X {
                static class M { int i; int bump() { return ++i; } }
                static Collector<M, ?, List<M>> supplier(Supplier<List<M>> s) {
                    return Collector.of(s, (list, m) -> list.add(m), (l1, l2) -> { l1.addAll(l2); return l1; });
                }
                static void sort(List<M> ms) { Collections.sort(ms, (m1, m2) -> m1.bump() - m2.i); }
                static void sortArray(M[] ms) { Arrays.sort(ms, (m1, m2) -> m1.bump() - m2.i); }
            }
            """;

    @DisplayName("a collection and an array do, a supplier does not")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        assertEquals(Set.of(), containers(X, "supplier"));
        assertEquals(Set.of(0), containers(X, "sort"));
        assertEquals(Set.of(0), containers(X, "sortArray"));
    }

    // every lambda is taken to modify its first argument
    private static Set<Integer> containers(TypeInfo X, String name) {
        Set<Integer> result = new HashSet<>();
        X.findUniqueMethod(name, 1).methodBody().visit(e -> {
            if (e instanceof MethodCall mc && mc.methodInfo().isStatic()) {
                mc.parameterExpressions().forEach(a -> {
                    if (a instanceof io.codelaser.maddi.cst.api.expression.Lambda lambda) {
                        lambda.methodInfo().parameters().getFirst().analysis().setAllowControlledOverwrite(
                                PropertyImpl.STRUCTURALLY_UNMODIFIED_PARAMETER, ValueImpl.BoolImpl.FALSE);
                    }
                });
                result.addAll(MethodModification.argumentsWithModifiedElements(mc));
                return false;
            }
            return true;
        });
        return result;
    }
}
