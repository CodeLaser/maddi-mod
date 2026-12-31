package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * CodeLaser/maddi-mod#118: an argument stored in a new object that a field then holds, with object creations tracked, as in a full
 * analysis.
 */
public class TestOwnerNames extends CommonTest {

    @Language("java")
    private static final String INPUT = """
                package PACKAGE;
                class X {
                    static class K { int i; }
                    static class Node { K key; Node next; Node(K k) { key = k; } Node() { } void set(K k) { key = k; } }
                    Node root; Node other;
                    void ctor(K k) { Node n = new Node(k); root = n; }
                    void ctorDirect(K k) { root = new Node(k); }
                    void field(K k) { Node n = new Node(); n.key = k; root = n; }
                    void setter(K k) { Node n = new Node(); n.set(k); root = n; }
                    void after(K k) { Node n = new Node(); root = n; n.key = k; }
                    void twoLocals(K k) { Node n = new Node(k); Node m = n; root = m; }
                    void twoFields(K k) { Node n = new Node(k); root = n; other = n; }
                    void alternatives(K k, Node a, Node b, boolean c) { Node n = c ? a : b; n.key = k; }
                    void altFields(K k, boolean c) { Node n = c ? root : other; n.key = k; }
                    void oneOf(K k, boolean c) { Node n = new Node(k); if (c) { root = n; } else { other = n; } }
                    void maybe(K k, boolean c) { Node n = new Node(k); if (c) { root = n; } }
                    K readAlt(Node a, Node b, boolean c) { Node n = c ? a : b; return n.key; }
                    void param(Node n, K k) { n.key = k; root = n; }
                    void paramTwo(Node n, K k) { n.key = k; Node m = n; root = n; }
                    void otherOrder(Node n, K k) { Node m = n; n.key = k; root = n; }
                    // the node comes from another method, as in gson's LinkedTreeMap
                    Node make() { Node n = new Node(); root = n; return n; }
                    Node get() { return root; }
                    Node store(Node p) { root = p; return p; }
                    Node findOrMake(boolean b) { Node n = root; if (b) return n; Node c = new Node(); root = c; return c; }
                    void putGet(K v) { Node n = get(); n.key = v; }
                    void putMake(K v) { Node n = make(); n.key = v; }
                    void putMakeDirect(K v) { make().key = v; }
                    void putStore(K v, Node q) { Node n = store(q); n.key = v; }
                    void putStoreNew(K v) { Node n = store(new Node()); n.key = v; }
                    void putFindOrMake(K v) { Node n = findOrMake(true); n.key = v; }
                }
                """;

    private final String before = WriteLinksAndModification.ownerNames;

    @AfterEach
    public void reset() {
        WriteLinksAndModification.ownerNames = before;
    }

    private String summaries(String pkg, String ownerNames) {
        WriteLinksAndModification.ownerNames = ownerNames;
        TypeInfo X = javaInspector.parse(pkg + ".X", INPUT.replace("PACKAGE", pkg));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        LinkComputer linkComputer = new LinkComputerImpl(javaInspector,
                new LinkComputer.Options.Builder().setRecurse(true).setTrackObjectCreations(true).build());
        return X.methods().stream().map(m -> m.name() + " " + linkComputer.doMethod(m) + "\n").collect(Collectors.joining());
    }

    @DisplayName("the created object counts as a second name: no name is chosen")
    @Test
    public void off() {
        assertEquals("""
                ctor [-] --> -
                ctorDirect [0:k→this*.root.key] --> -
                field [-] --> -
                setter [-] --> -
                after [-] --> -
                twoLocals [-] --> -
                twoFields [-] --> -
                alternatives [0:k→1:a*.key,0:k→2:b*.key, -, -, -] --> -
                altFields [0:k→this.other*.key,0:k→this.root*.key, -] --> -
                oneOf [-, -] --> -
                maybe [-, -] --> -
                readAlt [-, -, -] --> readAlt≺0:a,readAlt≺1:b
                param [0:n*.key←1:k,0:n*→this*.root, 1:k→0:n*.key] --> -
                paramTwo [0:n*.key←1:k,0:n*→this*.root, 1:k→0:n*.key] --> -
                otherOrder [0:n*.key←1:k,0:n*→this*.root, 1:k→0:n*.key] --> -
                make [] --> make→this*.root,make←oc:22-28
                get [] --> get←this.root
                store [0:p→this*.root] --> store→this*.root,store←0:p
                findOrMake [-] --> findOrMake←this*.root,findOrMake→this*.root,findOrMake←oc:25-75
                putGet [0:v→this.root*.key] --> -
                putMake [-] --> -
                putMakeDirect [-] --> -
                putStore [-, 1:q*.key←0:v,1:q*→this*.root] --> -
                putStoreNew [-] --> -
                putFindOrMake [-] --> -
                """, summaries("a.b", null));
    }

    @DisplayName("the created object is no name")
    @Test
    public void created() {
        assertEquals("""
                ctor [0:k→this*.root.key] --> -
                ctorDirect [0:k→this*.root.key] --> -
                field [0:k→this*.root.key] --> -
                setter [0:k*→this*.root.key] --> -
                after [0:k→this.root*.key] --> -
                twoLocals [0:k→this*.root.key] --> -
                twoFields [-] --> -
                alternatives [0:k→1:a*.key,0:k→2:b*.key, -, -, -] --> -
                altFields [0:k→this.other*.key,0:k→this.root*.key, -] --> -
                oneOf [0:k→this*.root.key,0:k→this*.other.key, -] --> -
                maybe [0:k→this*.root.key, -] --> -
                readAlt [-, -, -] --> readAlt≺0:a,readAlt≺1:b
                param [0:n*.key←1:k,0:n*→this*.root, 1:k→0:n*.key] --> -
                paramTwo [0:n*.key←1:k,0:n*→this*.root, 1:k→0:n*.key] --> -
                otherOrder [0:n*.key←1:k,0:n*→this*.root, 1:k→0:n*.key] --> -
                make [] --> make→this*.root,make←oc:22-28
                get [] --> get←this.root
                store [0:p→this*.root] --> store→this*.root,store←0:p
                findOrMake [-] --> findOrMake←this*.root,findOrMake→this*.root,findOrMake←oc:25-75
                putGet [0:v→this.root*.key] --> -
                putMake [-] --> -
                putMakeDirect [-] --> -
                putStore [-, 1:q*.key←0:v,1:q*→this*.root] --> -
                putStoreNew [0:v→this*.root.key] --> -
                putFindOrMake [-] --> -
                """, summaries("a.c", "1"));
    }

    @DisplayName("nor do two fields cancel each other out")
    @Test
    public void all() {
        assertEquals("""
                ctor [0:k→this*.root.key] --> -
                ctorDirect [0:k→this*.root.key] --> -
                field [0:k→this*.root.key] --> -
                setter [0:k*→this*.root.key] --> -
                after [0:k→this.root*.key] --> -
                twoLocals [0:k→this*.root.key] --> -
                twoFields [0:k→this*.other.key,0:k→this*.root.key] --> -
                alternatives [0:k→1:a*.key,0:k→2:b*.key, -, -, -] --> -
                altFields [0:k→this.other*.key,0:k→this.root*.key, -] --> -
                oneOf [0:k→this*.root.key,0:k→this*.other.key, -] --> -
                maybe [0:k→this*.root.key, -] --> -
                readAlt [-, -, -] --> readAlt≺0:a,readAlt≺1:b
                param [0:n*.key←1:k,0:n*→this*.root, 1:k→0:n*.key] --> -
                paramTwo [0:n*.key←1:k,0:n*→this*.root, 1:k→0:n*.key] --> -
                otherOrder [0:n*.key←1:k,0:n*→this*.root, 1:k→0:n*.key] --> -
                make [] --> make→this*.root,make←oc:22-28
                get [] --> get←this.root
                store [0:p→this*.root] --> store→this*.root,store←0:p
                findOrMake [-] --> findOrMake←this*.root,findOrMake→this*.root,findOrMake←oc:25-75
                putGet [0:v→this.root*.key] --> -
                putMake [0:v→ROOT.key] --> -
                putMakeDirect [0:v→this*.root.key] --> -
                putStore [0:v→1:q*.key,0:v→this*.root.key, 1:q*.key←0:v,1:q*→this*.root] --> -
                putStoreNew [0:v→this*.root.key] --> -
                putFindOrMake [0:v→ROOT.key] --> -
                """
                // 'n = make(); n.key = v' modifies the object in root, as in putGet: seen unless NOSTOREDINFIELD (#351)
                .replace("ROOT", WriteLinksAndModification.storedInField ? "this.root*" : "this*.root"),
                summaries("a.d", "all"));
    }

    @Language("java")
    private static final String ALTERNATIVES = """
            package PACKAGE;
            abstract class X<T> implements Iterable<T> {
                static class Tree<T> { T[] items; }
                Tree<T> tree; X<T> tail; static final X<?> EMPTY = null;
                static <T> X<T> empty() { return (X<T>) EMPTY; }
                static <T> X<T> of(Iterable<T> in) { if (in instanceof X) { X<T> h = (X<T>) in; Tree<T> t = h.tree; X<T> u = h.tail; return h; } return empty(); }
                X<T> orElse(Iterable<T> other) { return tree == null ? of(other) : this; }
                X<T> store(boolean c, X<T> a, Tree<T> v) { X<T> n = c ? a : this; n.tree = v; return n; }
            }
            """;

    @DisplayName("what the object itself holds is not in the other alternative (vavr's orElse); what is stored in it is in either")
    @Test
    public void alternatives() {
        WriteLinksAndModification.ownerNames = "all";
        TypeInfo X = javaInspector.parse("a.e.X", ALTERNATIVES.replace("PACKAGE", "a.e"));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        LinkComputer linkComputer = new LinkComputerImpl(javaInspector);
        String orElse = linkComputer.doMethod(X.findUniqueMethod("orElse", 1)).toString();
        assertEquals("[-]", orElse.substring(0, orElse.indexOf(" --> ")));
        String store = linkComputer.doMethod(X.findUniqueMethod("store", 3)).toString();
        assertEquals("[-, -, 2:v→this*.tree,2:v→1:a*.tree]", store.substring(0, store.indexOf(" --> ")));
    }

    @Language("java")
    private static final String OWN_PARTS = """
            package PACKAGE;
            import java.util.Comparator;
            import java.util.Iterator;
            class X<T> implements Iterable<T> {
                static final class Node<T> {
                    final Comparator<T> comparator; final Node<T> left; final T value;
                    Node(Comparator<T> c, Node<T> l, T v) { comparator = c; left = l; value = v; }
                }
                static <T> Node<T> emptyTree(Comparator<? super T> c) { return new Node<>((Comparator<T>) c, null, null); }
                private final Node<T> tree;
                X(Node<T> tree) { this.tree = tree; }
                public Iterator<T> iterator() { return null; }
                static <T> X<T> empty(Comparator<? super T> c) { return new X<>(emptyTree(c)); }
                static <T> X<T> of(Comparator<? super T> c, Iterable<? extends T> values) { if (values instanceof X && ((X<?>) values).tree.comparator == c) { return (X<T>) values; } return empty(c); }
                X<T> orElse(Iterable<? extends T> other) { return tree.left == null ? of(tree.comparator, other) : this; }
            }
            """;

    @DisplayName("nor is a part of what the object holds in the other alternative (vavr's LinkedHashSet.orElse)")
    @Test
    public void ownParts() {
        WriteLinksAndModification.ownerNames = "all";
        TypeInfo X = javaInspector.parse("a.f.X", OWN_PARTS.replace("PACKAGE", "a.f"));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        LinkComputer linkComputer = new LinkComputerImpl(javaInspector, new LinkComputer.Options.Builder()
                .setRecurse(true).setTrackObjectCreations(true).build());
        String orElse = linkComputer.doMethod(X.findUniqueMethod("orElse", 1)).toString();
        String parameter = orElse.substring(0, orElse.indexOf(" --> "));
        // the comparator that orElse passes on is there without OWNERNAMES too (#246)
        assertFalse(parameter.matches(".*[≤≥≺≻]this.*"), parameter);
    }
}
