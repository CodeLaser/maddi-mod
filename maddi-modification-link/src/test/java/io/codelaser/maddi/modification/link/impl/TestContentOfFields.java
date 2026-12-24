package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * CodeLaser/maddi-mod#205, guava's {@code LocalCache.put}: the value goes into a new object made by an abstract method, and
 * that object is stored by an abstract setter. The interfaces speak of their content, the classes of their fields.
 */
public class TestContentOfFields extends CommonTest {

    private final boolean before = ContentOfFields.enabled;

    @AfterEach
    public void reset() {
        ContentOfFields.enabled = before;
    }

    @Language("java")
    private static final String ONE = """
            package PACKAGE;
            class X {
                interface Ref<V> { V get(); boolean isActive(); }
                static class Strong<V> implements Ref<V> {
                    V referent; int count; static Object last;
                    Strong(V v) { referent = v; }
                    public V get() { return referent; }
                    public boolean isActive() { return true; }
                }
                interface Entry<V> { Ref<V> getRef(); void setRef(Ref<V> r); }
                interface Strength { <V> Ref<V> make(Entry<V> e, V value); }
                static class StrongS implements Strength { public <V> Ref<V> make(Entry<V> e, V value) { return new Strong<>(value); } }
                static class M { static final int MAX = 3; int i; M next; }
                static class Of { Entry<M> entry; void keep(Ref<M> r) { entry.setRef(r); } }
                static class S<V> {
                    Entry<V> root; Entry<V>[] table; Strength strength;
                    void setter(V a) { root.setRef(new Strong<>(a)); }
                    void setterLocal(V a) { Strong<V> s = new Strong<>(a); root.setRef(s); }
                    void factory(V a) { Ref<V> r = strength.make(root, a); root.setRef(r); }
                    void element(int i, V a) { Entry<V> e = table[i]; e.setRef(strength.make(e, a)); }
                }
            }
            """;

    @Language("java")
    private static final String TWO = """
            package PACKAGE;
            class X {
                interface Ref<K, V> { V get(); Entry<K, V> entry(); boolean isActive(); }
                static class Strong<W, L> implements Ref<L, W> {
                    W referent;
                    Strong(W v) { referent = v; }
                    public W get() { return referent; }
                    public Entry<L, W> entry() { return null; }
                    public boolean isActive() { return true; }
                }
                interface Entry<K, V> { Ref<K, V> getRef(); void setRef(Ref<K, V> r); K key(); }
                interface Strength { <K, V> Ref<K, V> make(Entry<K, V> e, V value); }
                static class StrongS implements Strength { public <K, V> Ref<K, V> make(Entry<K, V> e, V value) { return new Strong<>(value); } }
                static class S<K, V> {
                    Entry<K, V> root; Entry<K, V>[] table; Strength strength;
                    void setter(V a) { root.setRef(new Strong<>(a)); }
                    void setterLocal(V a) { Strong<V, K> s = new Strong<>(a); root.setRef(s); }
                    void factory(V a) { Ref<K, V> r = strength.make(root, a); root.setRef(r); }
                    void element(int i, V a) { Entry<K, V> e = table[i]; e.setRef(strength.make(e, a)); }
                }
            }
            """;

    private static void store(LinkComputerImpl linkComputer, TypeInfo X, String... types) {
        Stream.of(types).flatMap(n -> X.findSubType(n).constructorAndMethodStream())
                .forEach(m -> m.analysis().overwrite(MethodLinkedVariablesImpl.METHOD_LINKS, linkComputer.doMethod(m)));
    }

    private String links(String pkg, String source, boolean on) {
        ContentOfFields.enabled = on;
        TypeInfo X = javaInspector.parse(pkg + ".X", source.replace("PACKAGE", pkg));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        LinkComputerImpl linkComputer = new LinkComputerImpl(javaInspector);
        // the implementations first, then the abstract methods, then their callers: a verdict once written stays
        store(linkComputer, X, "Strong", "StrongS");
        // what the analyzer computes from the implementations: the setter keeps the content of its argument
        X.findSubType("Entry").findUniqueMethod("setRef", 1).parameters().getFirst().analysis().overwrite(
                PropertyImpl.INDEPENDENT_PARAMETER, new ValueImpl.IndependentImpl(1, Map.of(-1, 0), List.of()));
        store(linkComputer, X, "Entry", "Strength");
        return Stream.concat(X.findSubType("Strength").methods().stream(), X.findSubType("S").methods().stream())
                .map(m -> m.name() + " " + linkComputer.doMethod(m) + "\n").collect(Collectors.joining());
    }

    @DisplayName("one type parameter: the field is the content")
    @Test
    public void one() {
        assertEquals("""
                make [0:e*.§m≡this*.§m, -] --> make.§m≡this*.§m,make.§v←1:value
                setter [0:a→this.root*.§v] --> -
                setterLocal [0:a→this.root*.§v] --> -
                factory [0:a→this.root*.§v] --> -
                element [-, 1:a→this.table*[0:i]*.§v,1:a≤this.table*] --> -
                """, links("a.b", ONE, true));
    }

    @DisplayName("two type parameters, in another order in the class: the field is one half of the pair")
    @Test
    public void two() {
        assertEquals("""
                make [0:e*.§m≡this*.§m, -] --> make.§m≡this*.§m,make.§<$$>.§$~2←1:value
                setter [0:a→this.root*.§<$$>.§$~2] --> -
                setterLocal [0:a→this.root*.§<$$>.§$~2] --> -
                factory [0:a→this.root*.§<$$>.§$~2] --> -
                element [-, 1:a≤this.table*,1:a→this.table*[0:i]*.§<$$>.§$~2] --> -
                """, links("a.c", TWO, true));
    }

    @DisplayName("without it, the value is lost")
    @Test
    public void off() {
        assertEquals("""
                make [0:e*.§m≡this*.§m, -] --> make.§m≡this*.§m
                setter [-] --> -
                setterLocal [-] --> -
                factory [-] --> -
                element [-, -] --> -
                make [0:e*.§m≡this*.§m, -] --> make.§m≡this*.§m
                setter [-] --> -
                setterLocal [-] --> -
                factory [-] --> -
                element [-, -] --> -
                """, links("a.d", ONE, false) + links("a.e", TWO, false));
    }

    @DisplayName("the content is a class with fields of its own: no pair, a static field has no place in the links of r")
    @Test
    public void classAsContent() {
        ContentOfFields.enabled = true;
        TypeInfo X = javaInspector.parse("a.h.X", ONE.replace("PACKAGE", "a.h"));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        LinkComputerImpl linkComputer = new LinkComputerImpl(javaInspector);
        X.findSubType("Entry").findUniqueMethod("setRef", 1).parameters().getFirst().analysis().overwrite(
                PropertyImpl.INDEPENDENT_PARAMETER, new ValueImpl.IndependentImpl(1, Map.of(-1, 0), List.of()));
        store(linkComputer, X, "Entry");
        assertEquals("[0:r*.§v→this.entry*.§v] --> -", linkComputer.doMethod(X.findSubType("Of").findUniqueMethod("keep", 1)).toString());
    }

    private String unknownImplementations(String pkg, String source) {
        ContentOfFields.enabled = true;
        TypeInfo X = javaInspector.parse(pkg + ".X", source.replace("PACKAGE", pkg));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        return new LinkComputerImpl(javaInspector).doMethod(X.findSubType("Strength").findUniqueMethod("make", 2))
                .ofReturnValue().toString();
    }

    @DisplayName("before the implementations are known, the argument may be kept: a caller's first verdict stays")
    @Test
    public void firstIteration() {
        assertEquals("make.§m≡this.§m,make.§v←1:value", unknownImplementations("a.f", ONE));
        assertEquals("make.§m≡this.§m,make.§<$$>.§$~2←1:value", unknownImplementations("a.g", TWO));
    }

    @Language("java")
    private static final String CONTAINER = """
            package PACKAGE;
            import java.util.Optional;
            import java.util.concurrent.atomic.AtomicReference;
            import java.util.concurrent.atomic.AtomicReferenceArray;
            class X {
                static class M { int i; }
                static class N { M m; }
                static class S {
                    AtomicReference<N> ref; AtomicReferenceArray<N> array;
                    void fresh(M a) { N n = new N(); n.m = a; ref.set(n); }
                    void freshElement(int i, M a) { N n = new N(); n.m = a; array.set(i, n); }
                    void read(M a) { N n = ref.get(); n.m = a; }
                    void local(M a) { N n = new N(); n.m = a; }
                    N either(Optional<N> o, M a) { N n = o.orElseGet(() -> { N k = new N(); k.m = a; return k; }); return n; }
                    void eitherStored(Optional<N> o, M a, M b) { N n = o.orElseGet(() -> { N k = new N(); k.m = a; return k; }); n.m = b; }
                    void arrow(int k, M a) { N n; switch (k) { case 1 -> n = ref.get(); default -> { n = new N(); } } n.m = a; ref.set(n); }
                    void loop(M a) { for (N n = ref.get(); n != null; n = ref.get()) { if (n.m == null) { n.m = a; return; } } }
                }
            }
            """;

    private String containerLinks(String pkg, boolean on) {
        ContentOfFields.enabled = on;
        String before = WriteLinksAndModification.ownerNames;
        try {
            WriteLinksAndModification.ownerNames = "all";
            TypeInfo X = javaInspector.parse(pkg + ".X", CONTAINER.replace("PACKAGE", pkg));
            new PrepAnalyzer(runtime).doPrimaryType(X);
            LinkComputerImpl linkComputer = new LinkComputerImpl(javaInspector);
            return X.findSubType("S").methods().stream()
                    .map(m -> m.name() + " " + linkComputer.doMethod(m) + "\n").collect(Collectors.joining());
        } finally {
            WriteLinksAndModification.ownerNames = before;
        }
    }

    // either, eitherStored: 'o.orElseGet(() -> new N(a))' is the content of o or holds a, not both; a does not go into o
    // (#246). b, stored afterwards, may well be in o.
    @DisplayName("the object goes into an AtomicReference: its field is a field of the content")
    @Test
    public void container() {
        assertEquals("""
                fresh [-] --> -
                freshElement [-, -] --> -
                read [0:a→this.ref*.§v.m] --> -
                local [-] --> -
                either [-, -] --> either.m←0:o.§t.m,either.m←1:a,either←0:o.§t
                eitherStored [-, -, 2:b→0:o*.§t.m] --> -
                arrow [-, -] --> -
                loop [0:a→this.ref*.§v.m] --> -
                """, containerLinks("a.j", false));
        assertEquals("""
                fresh [0:a→this.ref*.§v.m] --> -
                freshElement [-, 1:a→this.array*.§e.m] --> -
                read [0:a→this.ref*.§v.m] --> -
                local [-] --> -
                either [-, -] --> either.m←0:o.§t.m,either.m←1:a,either←0:o.§t
                eitherStored [-, -, 2:b→0:o*.§t.m] --> -
                arrow [-, 1:a→this.ref*.§v.m] --> -
                loop [0:a→this.ref*.§v.m] --> -
                """, containerLinks("a.i", true));
    }
}
