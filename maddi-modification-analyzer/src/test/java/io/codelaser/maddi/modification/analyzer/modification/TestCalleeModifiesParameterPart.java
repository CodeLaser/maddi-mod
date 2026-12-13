package io.codelaser.maddi.modification.analyzer.modification;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/*
 CodeLaser/maddi-mod#242. A callee that modifies a part of its parameter ('fill(Box b) { b.add(..) }' writes into
 'b.lines') modifies the caller's variable that the argument holds in that part ('fill(new Box(a))': a). The call
 marked the argument as a whole object only, and the link to 'a' runs through its field.
 */
public class TestCalleeModifiesParameterPart extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            class X {
                static final class Box {
                    private final String[] lines;
                    private int count;
                    Box(String[] lines) { this.lines = lines; }
                    public void add(String s) { lines[count++] = s; }
                    public String first() { return lines[0]; }
                }
                static void fill(Box b) { b.add("y"); }
                static String read(Box b) { return b.first(); }
                static Box wrap(String[] a) { return new Box(a); }
                void fillInstance(Box b) { b.add("y"); }

                static void passAdd(String[] a) { fill(new Box(a)); }
                static void passAddLocal(String[] a) { Box b = new Box(a); fill(b); }
                static void passWrapped(String[] a) { fill(wrap(a)); }
                void passInstance(String[] a) { fillInstance(new Box(a)); }
                static void localAdd(String[] a) { Box b = new Box(a); b.add("x"); }
                static void directAdd(String[] a) { new Box(a).add("z"); }
                static void passRead(String[] a) { read(new Box(a)); }
                static void passReadLocal(String[] a) { Box b = new Box(a); read(b); }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(20).build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String name : List.of("passAdd", "passAddLocal", "passWrapped", "passInstance", "localAdd", "directAdd",
                "passRead", "passReadLocal")) {
            MethodInfo m = X.findUniqueMethod(name, 1);
            sb.append(name).append(": ").append(m.parameters().getFirst().isUnmodified()).append('\n');
        }
        // the first four were 'true' (gate NOPARAMETERFIELDS)
        assertEquals("""
                passAdd: false
                passAddLocal: false
                passWrapped: false
                passInstance: false
                localAdd: false
                directAdd: false
                passRead: true
                passReadLocal: true
                """, sb.toString());
    }
}
