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
 * A null passed to a method leaves it, in its result or in a field it writes, only the way the method's own code lets
 * it: a check in between ('checkNotNull(x)') stops it, although the links connect the argument to the field directly
 * (CodeLaser/maddi-mod#336: guava's Types.GenericArrayTypeImpl.componentType, SingletonImmutableSet.element).
 */
public class TestCheckedInCallee extends NullabilityFixtures {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            class C {
                static class Node { int i; void set(int j) { i = j; } }
                static <T> T checkNotNull(T reference) {
                    if (reference == null) { throw new NullPointerException(); }
                    return reference;
                }
                // every implementation checks
                static abstract class Checks { abstract Node used(Node n); }
                static final class Checks1 extends Checks { Node used(Node n) { checkNotNull(n); return n; } }
                static final class Checks2 extends Checks { Node used(Node n) { return checkNotNull(n); } }
               
                static final class CheckedField {
                    final Node checkedField;
                    CheckedField(Checks c, Node n) { this.checkedField = c.used(n); }
                }
                // one implementation does not
                static abstract class Mixed { abstract Node used(Node n); }
                static final class Mixed1 extends Mixed { Node used(Node n) { return checkNotNull(n); } }
                static final class Mixed2 extends Mixed { Node used(Node n) { return n; } }
                // guava's JavaVersion: an enum, one constant forwarding to another
                enum Version {
                    V1 { @Override Node used(Node n) { checkNotNull(n); if (n.i > 3) { return new Node(); } return n; } },
                    V2 { @Override Node used(Node n) { return checkNotNull(n); } },
                    V3 { @Override Node used(Node n) { return V2.used(n); } };
                    static final Version CURRENT;
                    static { if (System.nanoTime() > 3) { CURRENT = V1; } else { CURRENT = V3; } }
                    abstract Node used(Node n);
                }
                static final class VersionField {
                    private final Node versionField;
                    VersionField(Node n) { this.versionField = Version.CURRENT.used(n); }
                    Node get() { return versionField; }
                }
                static final class MixedField {
                    final Node mixedField;
                    MixedField(Mixed c, Node n) { this.mixedField = c.used(n); }
                }
                // the check is in the constructor, reached through a factory with an element of an array
                static abstract class Coll<E> {
                    static <E> Coll<E> of(E e) { return new Single<>(e); }
                    static <E> Coll<E> loose(E e) { return new Loose<>(e); }
                }
                static final class Single<E> extends Coll<E> {
                    final E single;
                    Single(E e) { this.single = checkNotNull(e); }
                }
                static final class Loose<E> extends Coll<E> {
                    final E loose;
                    Loose(E e) { this.loose = e; }
                }
                static final class Serialized {
                    private final Object[] value;
                    Serialized(Object[] value) { this.value = value; }
                    Object readResolve() { return Coll.of(value[0]); }
                    Object looseResolve() { return Coll.loose(value[0]); }
                    Coll<Object> local() { Coll<Object> c = Coll.of(value[0]); return c; }
                }
                static void nulls(Checks c, Mixed m) {
                    new CheckedField(c, null);
                    new MixedField(m, null);
                    new VersionField(null);
                    new Serialized(new Object[]{null});
                }
            }
            """;

    private Map<String, String> fields() {
        TypeInfo t = javaInspector.parse("a.b.C", INPUT);
        List<Info> ao = prepWork(t);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setNullability(true).setMaxIterations(20).build()).analyze(ao);
        Report report = new NullabilityPass(Policy.KOTLIN).go(ao);
        System.out.println(explain(report));
        return report.verdicts().entrySet().stream()
                .filter(e -> label(e.getKey()).matches("checkedField|mixedField|versionField|single|loose|value"))
                .collect(Collectors.toMap(e -> label(e.getKey()), e -> k(e.getValue())));
    }

    @Test
    public void test() {
        Map<String, String> fields = fields();
        System.out.println("FIELDS " + new java.util.TreeMap<>(fields));
        assertEquals("Node", fields.get("checkedField"), "every implementation checks");
        assertEquals("Node", fields.get("versionField"), "every implementation checks, or forwards to one that does");
        assertEquals("Node?", fields.get("mixedField"), "one implementation returns its argument unchecked");
        assertEquals("Object?[]", fields.get("value"), "an array with a null");
        assertEquals("E!", fields.get("single"), "checked in the constructor");
        assertEquals("E?", fields.get("loose"), "not checked in the constructor");
    }
}
