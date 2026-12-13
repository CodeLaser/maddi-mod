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
 CodeLaser/maddi-mod#189. A copy of a parameter stored into a field of another object ('p.after = new Slice(value)')
 gave 'p.after.text ← value.text' (a String) and 'p.after.start ← value.start' (an int), and from them 'p ≈ value'.
 The assignment modifies 'p', and the modification crossed '≈' into 'value'. The two share an immutable value and a
 copied int, one field further down than the rule on immutable shares looked.
 */
public class TestCopyStoredInAnotherObjectsField extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            public class P {
                static final class Slice {
                    String text; int start;
                    Slice(String t, int s) { text = t; start = s; }
                    Slice(Slice o) { text = o.text; start = o.start; }
                }
                static final class Props { Slice after; }
                static final class Bag { java.util.List<String> items; Bag(Bag o) { items = o.items; } }
                static final class BagProps { Bag after; }
                Props direct;
                BagProps bags;
                Slice own;
                Props getDirect() { if (direct == null) direct = new Props(); return direct; }

                void setDirect(Slice value) { getDirect().after = new Slice(value); }
                void setField(Slice value) { Props p = direct; p.after = new Slice(value); }
                void setNoCopy(Slice value) { getDirect().after = value; }
                void setFieldNoCopy(Slice value) { Props p = direct; p.after = value; }
                void setOwn(Slice value) { this.own = new Slice(value); }
                // the copy shares a mutable list with its source, and the list is modified through the copy
                void shareAndModify(Bag value) { BagProps p = bags; p.after = new Bag(value); p.after.items.add("x"); }
            }
            """;

    @Test
    public void test() {
        TypeInfo P = javaInspector.parse("a.b.P", INPUT);
        List<Info> ao = prepWork(P);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String name : List.of("setDirect", "setField", "setNoCopy", "setFieldNoCopy", "setOwn",
                "shareAndModify")) {
            MethodInfo m = P.findUniqueMethod(name, 1);
            sb.append(name).append(": ").append(m.parameters().getFirst().isUnmodified()).append('\n');
        }
        // the first two were 'false' (gates NOVALUEONLYLINKS for setDirect, NODEEPIMMUTABLESHARES for setField)
        assertEquals("""
                setDirect: true
                setField: true
                setNoCopy: true
                setFieldNoCopy: true
                setOwn: true
                shareAndModify: false
                """, sb.toString());
    }
}
