package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.ArrayList;
import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.vf.CanonicalVirtuals;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.Link;
import io.codelaser.maddi.modification.prepwork.variable.Links;

/**
 * A real field re-owned to a type that does not have it is that type's one field of that name, with one type, the
 * closest common supertype of the declarations below it (CodeLaser/maddi-mod#251, option A). Per declaration,
 * 'MutableList.delegate' was an ArrayList or a List depending on which branch came first.
 */
public class TestOneRealField extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            class X {
                interface MutableList<E> { int size(); }
                static class ArrayListAdapter<E> implements MutableList<E> {
                    final ArrayList<E> delegate;
                    ArrayListAdapter(ArrayList<E> d) { delegate = d; }
                    public int size() { return delegate.size(); }
                }
                static class RandomAccessListAdapter<E> implements MutableList<E> {
                    final List<E> delegate;
                    RandomAccessListAdapter(List<E> d) { delegate = d; }
                    public int size() { return delegate.size(); }
                }
                static <E> MutableList<E> wrapList(Iterable<E> iterable) {
                    if (iterable instanceof ArrayList) return new ArrayListAdapter<>((ArrayList<E>) iterable);
                    if (iterable instanceof RandomAccess) return new RandomAccessListAdapter<>((List<E>) iterable);
                    return null;
                }
                static <E> MutableList<E> wrapListReversed(Iterable<E> iterable) {
                    if (iterable instanceof RandomAccess) return new RandomAccessListAdapter<>((List<E>) iterable);
                    if (iterable instanceof ArrayList) return new ArrayListAdapter<>((ArrayList<E>) iterable);
                    return null;
                }
            }
            """;

    @Test
    public void test() {
        assumeTrue(CanonicalVirtuals.ONE_REAL_FIELD);
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        new LinkComputerImpl(javaInspector).doPrimaryType(X);

        List<FieldInfo> one = delegates(X.findUniqueMethod("wrapList", 1));
        List<FieldInfo> two = delegates(X.findUniqueMethod("wrapListReversed", 1));
        assertEquals(1, one.size(), one.toString());
        assertEquals(1, two.size(), two.toString());
        assertSame(one.getFirst(), two.getFirst());
        assertEquals("a.b.X.MutableList", one.getFirst().owner().fullyQualifiedName());
        assertEquals("java.util.List", one.getFirst().type().typeInfo().fullyQualifiedName());
    }

    @Language("java")
    private static final String DTO = """
            package a.b;
            class X {
                static class BaseDto { String id; }
                static class OrderDto extends BaseDto { }
                static class CustomerDto extends BaseDto { }
                interface Holder { }
                static class OrderHolder implements Holder {
                    final OrderDto delegate;
                    OrderHolder(OrderDto d) { delegate = d; }
                }
                static class CustomerHolder implements Holder {
                    final CustomerDto delegate;
                    CustomerHolder(CustomerDto d) { delegate = d; }
                }
                static Holder hold(Object o) {
                    if (o instanceof OrderDto od) return new OrderHolder(od);
                    if (o instanceof CustomerDto cd) return new CustomerHolder(cd);
                    return null;
                }
            }
            """;

    /*
     fields that only share a name are not one field: OrderDto and CustomerDto join to BaseDto, which no declaration
     has; the two stay two fields, distinct although of one name on Holder
     */
    @Test
    public void unrelatedTypesStayApart() {
        assumeTrue(CanonicalVirtuals.ONE_REAL_FIELD);
        TypeInfo X = javaInspector.parse("a.b.X", DTO);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        new LinkComputerImpl(javaInspector).doPrimaryType(X);

        List<FieldInfo> fields = delegates(X.findUniqueMethod("hold", 1));
        assertEquals(List.of("a.b.X.CustomerDto", "a.b.X.OrderDto"),
                fields.stream().map(f -> f.type().typeInfo().fullyQualifiedName()).sorted().toList(), fields.toString());
        assertNotEquals(fields.get(0), fields.get(1));
    }

    private static List<FieldInfo> delegates(MethodInfo mi) {
        MethodLinkedVariablesImpl mlv = mi.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                MethodLinkedVariablesImpl.class);
        List<FieldInfo> found = new ArrayList<>();
        List<Links> all = new ArrayList<>(mlv.ofParameters());
        all.add(mlv.ofReturnValue());
        for (Links links : all) {
            for (Link link : links) {
                collect(link.from(), found);
                collect(link.to(), found);
            }
        }
        return found.stream().distinct().toList();
    }

    private static void collect(Variable v, List<FieldInfo> found) {
        if (v instanceof FieldReference fr) {
            if ("delegate".equals(fr.fieldInfo().name()) && found.stream().noneMatch(f -> f == fr.fieldInfo())) {
                found.add(fr.fieldInfo());
            }
            if (fr.scopeVariable() != null) collect(fr.scopeVariable(), found);
        }
    }
}
