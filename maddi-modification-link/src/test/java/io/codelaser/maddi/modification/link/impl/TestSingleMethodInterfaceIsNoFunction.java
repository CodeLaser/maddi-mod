package io.codelaser.maddi.modification.link.impl;

import static io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.METHOD_LINKS;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/*
 CodeLaser/maddi-mod#225. An interface with one abstract method that is not declared a function, implemented by
 a class with fields: 'E' below, langchain4j's 'interface JsonSchemaElement { String description(); }'. A method that
 returns its argument of that type was read as one that applies a supplier, and what the argument is linked to
 became what the fields of the result are assigned from (in langchain4j's polymorphicSchemaFrom: a key of the map
 the element is stored in, which then shared a group with the fields).
 */
public class TestSingleMethodInterfaceIsNoFunction extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            class X {
                interface E { String d(); }
                static class S implements E {
                    E ap; String d; List<String> req = new ArrayList<>();
                    public String d() { return d; }
                }
                static E pass(E s, String p) {
                    if (!(s instanceof S o)) { return s; }
                    if (o.req.contains(p)) { return o; }
                    S r = new S(); r.ap = o.ap; r.d = o.d; r.req.add(p);
                    return r;
                }
                static E use(Class<?> key, Map<Class<?>, E> known, String p) {
                    E a = known.get(key);
                    E b = pass(a, p);
                    return b;
                }
            }
            """;

    @DisplayName("an object of a one-method interface passed through a method is not a supplier applied")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        LinkComputerImpl tlc = new LinkComputerImpl(javaInspector);
        tlc.doPrimaryType(X);
        MethodInfo use = X.findUniqueMethod("use", 3);
        String links = String.valueOf(use.analysis().getOrNull(METHOD_LINKS, MethodLinkedVariablesImpl.class));
        System.out.println("SAMOBJECT\t" + links);
        // SAMBYUSE=leaf,shallow is the default since 8c0917f7f (decision 27); SAMBYUSE=none restores the structural test
        String samByUse = System.getenv("SAMBYUSE");
        if (samByUse == null || samByUse.contains("leaf") || samByUse.contains("all") || samByUse.contains("1")) {
            // the result is one of the map's values, or made from one; read as a supplier's result it was
            // 'use←1:known*.§<$$>s[-2]', assigned from the values as a whole, with 'use.ap←Λ1:known*.§<$$>s[-2].ap'
            assertTrue(links.contains("use∈1:known*.§<$$>s[-2]"), links);
            assertFalse(links.contains("use←1:known"), links);
            assertFalse(links.contains("←Λ"), links);
        } else if (samByUse.contains("none")) {
            assertTrue(links.contains("←Λ"), links); // the supplier reading
        }
    }
}
