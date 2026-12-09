package io.codelaser.maddi.modification.analyzer.method;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;

/**
 * @Identity asks that every VALUE link of the return value (≡, ←) points to the parameter
 * (TypeModIndyAnalyzerImpl.isValueLink, gate NOIDENTITYVALUELINKS; TestIdentityThroughTryData, maddi-mod#211). A link
 * of another nature describes the returned object: the parameter, stored as an element of a field's list, is still
 * the parameter. A second value, the field on one branch, is not.
 */
public class TestIdentityValueLinks extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            public class X {
                private final List<StringBuilder> seen = new ArrayList<>();
                private StringBuilder other = new StringBuilder();
                public StringBuilder remember(StringBuilder sb) {
                    seen.add(sb);
                    return sb;
                }
                public StringBuilder either(StringBuilder sb, boolean b) {
                    return b ? sb : other;
                }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        analyzer.go(ao);
        assertTrue(X.findUniqueMethod("remember", 1).isIdentity(), "remember: the parameter, also an element of seen");
        assertFalse(X.findUniqueMethod("either", 2).isIdentity(), "either: the parameter or the field");
    }
}
