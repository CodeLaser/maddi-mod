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
                alternatives [-, 1:a*≈2:b*, 2:b*≈1:a*, -] --> -
                altFields [-, -] --> -
                oneOf [-, -] --> -
                maybe [-, -] --> -
                readAlt [0:a≈1:b, 1:b≈0:a, -] --> readAlt≺0:a,readAlt≺1:b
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
                alternatives [-, 1:a*≈2:b*, 2:b*≈1:a*, -] --> -
                altFields [-, -] --> -
                oneOf [0:k→this*.root.key,0:k→this*.other.key, -] --> -
                maybe [0:k→this*.root.key, -] --> -
                readAlt [0:a≈1:b, 1:b≈0:a, -] --> readAlt≺0:a,readAlt≺1:b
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
                alternatives [0:k→1:a*.key,0:k→2:b*.key, 1:a*≈2:b*, 2:b*≈1:a*, -] --> -
                altFields [0:k→this.other*.key,0:k→this.root*.key, -] --> -
                oneOf [0:k→this*.root.key,0:k→this*.other.key, -] --> -
                maybe [0:k→this*.root.key, -] --> -
                readAlt [0:a≈1:b, 1:b≈0:a, -] --> readAlt≺0:a,readAlt≺1:b
                param [0:n*.key←1:k,0:n*→this*.root, 1:k→0:n*.key] --> -
                paramTwo [0:n*.key←1:k,0:n*→this*.root, 1:k→0:n*.key] --> -
                otherOrder [0:n*.key←1:k,0:n*→this*.root, 1:k→0:n*.key] --> -
                make [] --> make→this*.root,make←oc:22-28
                get [] --> get←this.root
                store [0:p→this*.root] --> store→this*.root,store←0:p
                findOrMake [-] --> findOrMake←this*.root,findOrMake→this*.root,findOrMake←oc:25-75
                putGet [0:v→this.root*.key] --> -
                putMake [0:v→this*.root.key] --> -
                putMakeDirect [0:v→this*.root.key] --> -
                putStore [0:v→1:q*.key,0:v→this*.root.key, 1:q*.key←0:v,1:q*→this*.root] --> -
                putStoreNew [0:v→this*.root.key] --> -
                putFindOrMake [0:v→this*.root.key] --> -
                """, summaries("a.d", "all"));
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
        assertEquals("[-, 1:a*≈this*,1:a*.§m≡this*.§m, 2:v→this*.tree,2:v→1:a*.tree]", store.substring(0, store.indexOf(" --> ")));
    }
}
