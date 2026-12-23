package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/** CodeLaser/maddi-mod#302: 'for (M[] row : value)' over an array of arrays: the row is an element of value. */
public class TestArrayRowLoop extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            class X {
                static class M { int i; }
                M[][] f;
                static void each(M[][] value) { for (M[] row : value) { row[0].i = 3; } }
                static void eachEach(M[][] value) { for (M[] row : value) { for (M m : row) { m.i = 3; } } }
                static void eachStore(M[][] value, M x) { for (M[] row : value) { row[0] = x; } }
                void eachFieldStore(M x) { for (M[] row : f) { row[0] = x; } }
                static M[] eachRow(M[][] value, M[] none) { for (M[] row : value) { return row; } return none; }
            }
            """;

    @DisplayName("what a loop over an array of arrays does to a row reaches the array")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        boolean before = LinkComputerImpl.SourceMethodComputer.ARRAY_ROW_LOOP;
        LinkComputerImpl.SourceMethodComputer.ARRAY_ROW_LOOP = true;
        try {
            new LinkComputerImpl(javaInspector).doPrimaryType(X);
        } finally {
            LinkComputerImpl.SourceMethodComputer.ARRAY_ROW_LOOP = before;
        }
        // without: no links at all, but for eachRow's 'none'
        assertEquals("""
                each [0:value*[0][0].i←$_ce1,0:value*[0][0]∈0:value*[0]] --> -
                eachEach [0:value*[0][0]∈0:value*[0],0:value*[0][0].i←$_ce4] --> -
                eachStore [0:value*∋∋1:x,0:value*[0]∋1:x,0:value*[0][0]∈0:value*[0], 1:x∈∈0:value*,1:x∈0:value*[0],1:x→0:value*[0][0]] --> -
                eachFieldStore [0:x∈∈this.f*,0:x∈this.f*[0],0:x→this.f*[0][0]] --> -
                eachRow [0:value∋1:none, 1:none∈0:value] --> eachRow∈0:value,eachRow←0:value[0],eachRow←1:none\
                """, X.methods().stream().map(m -> m.name() + " " + m.analysis()
                        .getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS, MethodLinkedVariablesImpl.class))
                .collect(Collectors.joining("\n")));
    }
}
