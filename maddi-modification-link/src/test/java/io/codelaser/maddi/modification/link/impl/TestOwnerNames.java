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
                    void param(Node n, K k) { n.key = k; root = n; }
                    void paramTwo(Node n, K k) { n.key = k; Node m = n; root = n; }
                    void otherOrder(Node n, K k) { Node m = n; n.key = k; root = n; }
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
                param [0:n*.key←1:k,0:n*→this*.root, 1:k→0:n*.key] --> -
                paramTwo [0:n*.key←1:k,0:n*→this*.root, 1:k→0:n*.key] --> -
                otherOrder [0:n*.key←1:k,0:n*→this*.root, 1:k→0:n*.key] --> -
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
                param [0:n*.key←1:k,0:n*→this*.root, 1:k→0:n*.key] --> -
                paramTwo [0:n*.key←1:k,0:n*→this*.root, 1:k→0:n*.key] --> -
                otherOrder [0:n*.key←1:k,0:n*→this*.root, 1:k→0:n*.key] --> -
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
                alternatives [-, 1:a*≈2:b*, 2:b*≈1:a*, -] --> -
                altFields [-, -] --> -
                oneOf [0:k→this*.root.key,0:k→this*.other.key, -] --> -
                maybe [0:k→this*.root.key, -] --> -
                param [0:n*.key←1:k,0:n*→this*.root, 1:k→0:n*.key] --> -
                paramTwo [0:n*.key←1:k,0:n*→this*.root, 1:k→0:n*.key] --> -
                otherOrder [0:n*.key←1:k,0:n*→this*.root, 1:k→0:n*.key] --> -
                """, summaries("a.d", "all"));
    }
}
