package io.codelaser.maddi.modification.analyzer.modification;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.intellij.lang.annotations.Language;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * A method that modifies nothing itself, but hands a field to methods of the analysis order, is no seed of the
 * reachability pass: its mark stands or falls with the methods it calls (ShadowModificationPass.edgesFromCallsOnly).
 * vavr's HashArrayMappedTrie.LeafList: removeElement, mergeNodes, the constructor's parameter and the field 'tail' kept
 * each other modified once the links between them were complete (CodeLaser/maddi-mod#118).
 */
public class TestModifiesOnlyThroughCalls extends CommonTest {

    // %s: the body of touch, which the constructor of Cons calls on its argument
    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.Objects;
            public class X {
                static abstract class Leaf<K> {
                    int touched;
                    abstract K key();
                    abstract int size();
                    int touch() { %s }
                }
                static final class Single<K> extends Leaf<K> {
                    final K key;
                    Single(K key) { this.key = key; }
                    K key() { return key; }
                    int size() { return 1; }
                }
                static final class Cons<K> extends Leaf<K> {
                    final K key;
                    final int size;
                    final Leaf<K> tail;
                    Cons(K key, Leaf<K> tail) {
                        this.key = key;
                        this.size = 1 + tail.size() + tail.touch();
                        this.tail = tail;
                    }
                    K key() { return key; }
                    int size() { return size; }
                    static <K> Leaf<K> merge(Leaf<K> leaf1, Leaf<K> leaf2) {
                        if (leaf2 == null) return leaf1;
                        if (leaf1 instanceof Single) return new Cons<>(leaf1.key(), leaf2);
                        Leaf<K> result = leaf1;
                        Leaf<K> tail = leaf2;
                        while (tail instanceof Cons) {
                            Cons<K> list = (Cons<K>) tail;
                            result = new Cons<>(list.key, result);
                            tail = list.tail;
                        }
                        return new Cons<>(tail.key(), result);
                    }
                    Leaf<K> remove(K k) {
                        if (Objects.equals(k, this.key)) return tail;
                        Leaf<K> leaf1 = new Single<>(key);
                        Leaf<K> leaf2 = tail;
                        boolean found = false;
                        while (!found && leaf2 != null) {
                            if (Objects.equals(k, leaf2.key())) found = true;
                            else leaf1 = new Cons<>(leaf2.key(), leaf1);
                            leaf2 = leaf2 instanceof Cons ? ((Cons<K>) leaf2).tail : null;
                        }
                        return merge(leaf1, leaf2);
                    }
                }
            }
            """;

    private TypeInfo analyze(String touch) {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT.formatted(touch));
        List<Info> order = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(30).setModificationViaReachability(true).build()).analyze(order);
        return X.findSubType("Cons");
    }

    @DisplayName("nothing modifies: no circle of marks remains")
    @Test
    public void nothingModifies() {
        TypeInfo cons = analyze("return 0;");
        assertTrue(cons.findUniqueMethod("remove", 1).isNonModifying());
        MethodInfo merge = cons.findUniqueMethod("merge", 2);
        assertFalse(merge.parameters().get(0).isModified());
        assertFalse(merge.parameters().get(1).isModified());
        assertFalse(cons.findConstructor(2).parameters().get(1).isModified());
        assertFalse(cons.getFieldByName("tail", true).isModified());
    }

    @DisplayName("the constructor modifies what it is given: the methods that hand it the field modify")
    @Test
    public void constructorModifies() {
        TypeInfo cons = analyze("return ++touched;");
        assertTrue(cons.findConstructor(2).parameters().get(1).isModified());
        MethodInfo merge = cons.findUniqueMethod("merge", 2);
        assertTrue(merge.parameters().get(0).isModified());
        assertTrue(merge.parameters().get(1).isModified());
        assertTrue(cons.getFieldByName("tail", true).isModified());
        assertTrue(cons.findUniqueMethod("remove", 1).isModifying());
    }
}
