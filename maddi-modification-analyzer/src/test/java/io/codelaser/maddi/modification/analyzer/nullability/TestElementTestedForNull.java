package io.codelaser.maddi.modification.analyzer.nullability;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * A method that assigns its parameter reads it, afterwards and before, with the nulls it can hold: the links speak of a
 * local of the same name there (CodeLaser/maddi-mod#336). The first is guava's AbstractInvocationHandler.invoke.
 */
public class TestElementTestedForNull extends NullabilityFixtures {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.lang.reflect.InvocationHandler;
            import java.lang.reflect.Method;
            import java.lang.reflect.Proxy;
            abstract class C implements InvocationHandler {
                private static final Object[] NO_ARGS = {};
                @Override
                public final Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                    if (args == null) {
                        args = NO_ARGS;
                    }
                    if (args.length == 0 && method.getName().equals("hashCode")) {
                        return hashCode();
                    }
                    if (args.length == 1 && method.getName().equals("equals")
                            && method.getParameterTypes()[0] == Object.class) {
                        Object arg = args[0];
                        if (arg == null) {
                            return false;
                        }
                        if (proxy == arg) {
                            return true;
                        }
                        return isProxyOfSameInterfaces(arg, proxy.getClass()) && equals(Proxy.getInvocationHandler(arg));
                    }
                    if (args.length == 0 && method.getName().equals("toString")) {
                        return toString();
                    }
                    return handleInvocation(proxy, method, args);
                }
                protected abstract Object handleInvocation(Object proxy, Method method, Object[] args) throws Throwable;
                static int plain(String s, boolean b) {
                    String before = s;
                    if (b) { s = "x"; }
                    String after = s;
                    if (s != null) { String known = s; return known.length(); }
                    return (before == null ? 0 : 1) + (after == null ? 0 : 1);
                }
                static class Node { Node next; }
                static Node field(Node n) {
                    if (n == null) { n = new Node(); }
                    Node nullableField = n.next;
                    return nullableField == null ? n : nullableField;
                }
                static int element(String[] as, String[] bs) {
                    if (as == null) { as = bs; }
                    String first = as[0];
                    if (as[1] != null) { String second = as[1]; return second.length(); }
                    return first == null ? 0 : 1;
                }
                static void nulls() { plain(null, true); field(new Node()); element(new String[]{null, null}, new String[]{"a", "b"}); }
                @Override public boolean equals(Object obj) { return super.equals(obj); }
                @Override public int hashCode() { return super.hashCode(); }
                @Override public String toString() { return super.toString(); }
                private static boolean isProxyOfSameInterfaces(Object arg, Class<?> proxyClass) {
                    return proxyClass.isInstance(arg) || (Proxy.isProxyClass(arg.getClass())
                            && java.util.Arrays.equals(arg.getClass().getInterfaces(), proxyClass.getInterfaces()));
                }
            }
            """;

    @Test
    public void test() {
        TypeInfo t = javaInspector.parse("a.b.C", INPUT);
        List<Info> ao = prepWork(t);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setNullability(true).setMaxIterations(20).build()).analyze(ao);
        Report report = new NullabilityPass(Policy.KOTLIN).go(ao);
        System.out.println(explain(report));
        Map<String, String> locals = report.locals().entrySet().stream()
                .collect(Collectors.toMap(e -> e.getKey().name(), e -> k(e.getValue())));
        System.out.println("LOCALS " + locals + " asserted " + report.asserted().stream().map(l -> l.name()).toList());
        assertEquals("Object?", locals.get("arg"));
        assertEquals("String?", locals.get("before"));
        assertEquals("String?", locals.get("after"));
        assertEquals("String", locals.get("known"));
        assertEquals("Node?", locals.get("nullableField"));
        assertEquals("String?", locals.get("first"));
        assertEquals("String", locals.get("second"));
    }
}
