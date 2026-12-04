package io.codelaser.maddi.modification.prepwork;

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;

/**
 * A pattern variable in a field's initializer: the initializer is analysed without an enclosing statement, so there
 * is no outer scope to limit the variable to. The prep analyzer asserted that there was one.
 */
public class TestPatternVariableInFieldInitializer extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.List;
            class X {
                static final Object O = List.of("x");
                static final List<?> L = O instanceof List<?> l ? l : null;
                final String s = O instanceof String t && !t.isEmpty() ? t : "";
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime).doPrimaryType(X);
        X.fields().forEach(f -> assertTrue(f.analysisOfInitializer().haveAnalyzedValueFor(VariableDataImpl.VARIABLE_DATA),
                "the initializer of " + f + " is analysed"));
    }
}
