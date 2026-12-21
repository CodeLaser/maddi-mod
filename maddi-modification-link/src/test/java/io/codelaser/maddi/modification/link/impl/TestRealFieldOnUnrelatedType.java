package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.function.Function;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.vf.CanonicalVirtuals;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/**
 * A real field reached through a value typed by a type parameter is not a field of the type that declares the
 * parameter (CodeLaser/maddi-mod#252): 'o.customer', 'o' a T of Function&lt;T, R&gt; holding an Order, made a field
 * 'Function.customer' beside 'Order.customer', two variables of one name. The field stays its declaration.
 */
public class TestRealFieldOnUnrelatedType extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.List;
            class X {
                static final class Order {
                    private final String customer;
                    Order(String customer) { this.customer = customer; }
                    String customer() { return customer; }
                }
                List<String> customers(List<Order> orders) { return orders.stream().map(o -> o.customer()).toList(); }
            }
            """;

    @Test
    public void test() {
        assumeTrue(CanonicalVirtuals.REAL_FIELD_RELATED);
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        new LinkComputerImpl(javaInspector).doPrimaryType(X);
        FieldInfo customer = X.findSubType("Order").getFieldByName("customer", true);
        TypeInfo function = javaInspector.compiledTypesManager().getOrLoad(Function.class);
        assertSame(customer, CanonicalVirtuals.reowned(runtime, customer, function));
        // on a supertype that has no such field, the per-supertype rules still apply: not tested here
    }
}
