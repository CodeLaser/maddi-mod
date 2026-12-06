package io.codelaser.maddi.modification.analyzer.nullability;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import java.util.TreeMap;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * An element of an array returned by a call, {@code names()[0]}, has no array variable: it is its own primary
 * (CodeLaser/maddi-mod#197). Since then the link engine names it by its evaluated form ({@code this.names[0]}, the
 * getter inlined) while the statement still reads {@code names()[0]}, and {@link Types#sameVariable} recursed into
 * the missing array: an NPE in {@code MethodWalker.guard} (timefold, TestJavaToCSharpTimefoldFacts).
 */
public class TestElementOfCallResult extends NullabilityFixtures {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            class EC {
                private final String[] names = new String[2];
                String[] names() { return names; }
                String[] fresh(int n) { return new String[n]; }
                String first() {
                    String s = names()[0];
                    return s;
                }
                String firstDirect() { return names()[0]; }
                String firstOfField() {
                    String s = names[0];
                    return s;
                }
                String firstOfFieldDirect() { return names[0]; }
                String firstOfFresh() {
                    String s = fresh(2)[0];
                    return s;
                }
                int length() {
                    String s = names()[1];
                    return s.length();
                }
            }
            """;

    /*
     'names()[0]' is an element of what names() returns, as the field's 'names[0]' is an element of the field: both
     nullable. Before, the element of a call's result had no node and read non-null (gate NOCALLELEMENT).
     */
    @DisplayName("an element of a call's result: no crash, and nullable as an element of the field is")
    @Test
    public void elementOfCallResult() {
        Report report = run("a.b.EC", INPUT, Policy.KOTLIN);
        Map<String, String> s = new TreeMap<>();
        report.verdicts().forEach((info, pt) -> s.put(info.fullyQualifiedName(), k(pt)));
        assertEquals("String?[]", s.get("a.b.EC.names()"), s.toString());
        assertEquals("String?", s.get("a.b.EC.firstOfField()"), s.toString());
        assertEquals("String?", s.get("a.b.EC.firstOfFieldDirect()"), s.toString());
        assertEquals("String?", s.get("a.b.EC.first()"), s.toString());
        assertEquals("String?", s.get("a.b.EC.firstDirect()"), s.toString());
        assertEquals("String?", s.get("a.b.EC.firstOfFresh()"), s.toString());
    }
}
