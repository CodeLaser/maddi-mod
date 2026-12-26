/*
 * maddi: a modification analyzer for duplication detection and immutability.
 * Copyright 2020-2026, CodeLaser BV, https://github.com/CodeLaser/maddi
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.codelaser.maddi.modification.analyzer.modification;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.expression.ConstructorCall;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;

/**
 * CodeLaser/maddi-mod#39, guava's Forwarding shape. {@code delegate()} is abstract, and its only implementation is an
 * anonymous class returning a parameter it captured from the enclosing method. The captured parameter is the anonymous
 * object's state (its synthetic final field): the implementation is dependent, so the abstract method is, and the
 * mutators that go through {@code delegate()} modify.
 * <p>
 * Before the fix the implementation read {@code @Independent} (the independence rule judged links to fields of
 * {@code this} only), the fold made {@code ForwardingDeque.delegate()} independent, and {@code push} and {@code pop}
 * non-modifying: unsound as a library hint.
 */
public class TestCapturedDelegate extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.Deque;
            import java.util.ArrayDeque;
            class X {
                abstract static class ForwardingDeque<E> {
                    protected abstract Deque<E> delegate();
                    public void push(E e) { delegate().push(e); }
                    public E pop() { return delegate().pop(); }
                    public E peek() { return delegate().peek(); }
                }
                static <T> ForwardingDeque<T> wrap(Deque<T> delegate) {
                    return new ForwardingDeque<T>() {
                        @Override
                        protected Deque<T> delegate() {
                            return delegate;
                        }
                    };
                }
                static <T> ForwardingDeque<T> wrapLocal(Deque<T> source) {
                    Deque<T> copy = new ArrayDeque<>(source);
                    return new ForwardingDeque<T>() {
                        @Override
                        protected Deque<T> delegate() {
                            return copy;
                        }
                        public void clearIt() { copy.clear(); }
                        public int sizeIt() { return copy.size(); }
                    };
                }
            }
            """;

    private TypeInfo analyzed;

    private TypeInfo analyze() {
        if (analyzed == null) {
            analyzed = javaInspector.parse("a.b.X", INPUT);
            List<Info> ao = prepWork(analyzed);
            new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                    .setMaxIterations(10)
                    .build()).analyze(ao);
        }
        return analyzed;
    }

    private static MethodInfo method(TypeInfo typeInfo, String name) {
        return typeInfo.methods().stream().filter(m -> m.name().equals(name)).findFirst().orElseThrow();
    }

    private static TypeInfo anonymousClassIn(MethodInfo methodInfo) {
        AtomicReference<TypeInfo> anon = new AtomicReference<>();
        methodInfo.methodBody().visit(e -> {
            if (e instanceof ConstructorCall cc && cc.anonymousClass() != null) anon.set(cc.anonymousClass());
            return true;
        });
        return anon.get();
    }

    private static String independent(MethodInfo methodInfo) {
        return String.valueOf(methodInfo.analysis().getOrNull(PropertyImpl.INDEPENDENT_METHOD,
                ValueImpl.IndependentImpl.class));
    }

    private static String links(MethodInfo mi) {
        MethodLinkedVariables mlv = mi.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                MethodLinkedVariablesImpl.class);
        return String.valueOf(mlv);
    }

    @DisplayName("an anonymous delegate() returning a captured parameter is dependent, so the mutators modify")
    @Test
    public void capturedParameter() {
        TypeInfo X = analyze();
        MethodInfo anonDelegate = method(anonymousClassIn(method(X, "wrap")), "delegate");
        assertEquals("[] --> delegate←0:delegate", links(anonDelegate), "the captured parameter reaches the summary");
        assertEquals("@Dependent", independent(anonDelegate));

        TypeInfo fd = X.findSubType("ForwardingDeque");
        assertEquals("@Dependent", independent(method(fd, "delegate")), "the fold over the one implementation");
        assertEquals("push=false pop=false peek=true",
                "push=" + method(fd, "push").isNonModifying()
                + " pop=" + method(fd, "pop").isNonModifying()
                + " peek=" + method(fd, "peek").isNonModifying());
    }

    /*
     CodeLaser/maddi-mod#43, the creation site, with a captured loop variable: fernflower's
     SFormsFastMapDirect.entryList() returns anonymous entries whose getValue() returns the map's own set, and
     StackVarsProcessor.replaceSingleVar modifies those sets (FastSparseSet.complement). The returned list holds the
     map's content, so it is not independent of the map, and the caller modifies the map.
     */
    @Language("java")
    private static final String ENTRIES = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            import java.util.Map;
            class Y {
                static class Bits {
                    final int[] data = new int[4];
                    void complement(Bits other) { data[0] &= ~other.data[0]; }
                }
                static class BitsMap {
                    private final Bits[] elements = new Bits[4];
                    List<Map.Entry<Integer, Bits>> entryList() {
                        List<Map.Entry<Integer, Bits>> list = new ArrayList<>();
                        int key = 0;
                        for (final Bits ent : elements) {
                            if (ent != null) {
                                final int k = key;
                                list.add(new Map.Entry<>() {
                                    // captured in a field initializer, as fernflower writes it
                                    private final Bits val = ent;
                                    public Integer getKey() { return k; }
                                    public Bits getValue() { return val; }
                                    public Bits setValue(Bits value) { throw new UnsupportedOperationException(); }
                                });
                            }
                            key++;
                        }
                        return list;
                    }
                }
                static class NamedEntry implements Map.Entry<Integer, Bits> {
                    final int k; final Bits v;
                    NamedEntry(int k, Bits v) { this.k = k; this.v = v; }
                    public Integer getKey() { return k; }
                    public Bits getValue() { return v; }
                    public Bits setValue(Bits value) { throw new UnsupportedOperationException(); }
                }
                static class BitsMap2 {
                    private final Bits[] elements = new Bits[4];
                    List<Map.Entry<Integer, Bits>> entryList() {
                        List<Map.Entry<Integer, Bits>> list = new ArrayList<>();
                        int key = 0;
                        for (final Bits ent : elements) {
                            if (ent != null) list.add(new NamedEntry(key, ent));
                            key++;
                        }
                        return list;
                    }
                }
                static void complementAll2(BitsMap2 map, Bits other) {
                    for (Map.Entry<Integer, Bits> e : map.entryList()) e.getValue().complement(other);
                }
                static class Holder { final java.util.Deque<String> d; Holder(java.util.Deque<String> d) { this.d = d; } }
                static Holder hold(java.util.Deque<String> d) { return new Holder(d); }
                static void complementAll(BitsMap map, Bits other) {
                    for (Map.Entry<Integer, Bits> e : map.entryList()) e.getValue().complement(other);
                }
            }
            """;

    @DisplayName("an anonymous object holds what it captured: entries over the map's own sets are the map's content")
    @Test
    public void capturedLoopVariable() {
        TypeInfo Y = javaInspector.parse("a.b.Y", ENTRIES);
        List<Info> ao = prepWork(Y);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).build()).analyze(ao);
        MethodInfo entryList = method(Y.findSubType("BitsMap"), "entryList");
        assertEquals("[] --> entryList.§e<$$>s∩this.elements.§$s", links(entryList));
        assertEquals("@Dependent", independent(entryList), "the entries hold the map's sets");
        // the same as with a named entry class holding the set in a field (the control)
        assertEquals("@Dependent", independent(method(Y.findSubType("BitsMap2"), "entryList")));
        // CodeLaser/maddi-mod#147: a modification of an entry's value, through Map.Entry.getValue() on an element of
        // the returned list, reaches the map across the overlap link (∩): an entry may hold one of the map's sets.
        // fernflower's replaceSingleVar has this shape.
        assertFalse(method(Y, "complementAll").parameters().getFirst().isUnmodified(), "complement writes the map's sets");
        assertFalse(method(Y, "complementAll2").parameters().getFirst().isUnmodified(), "the control, a named entry class");
    }

    // The two sides of the same shape the engine did not cover (CodeLaser/maddi-mod#43): a captured LOCAL does not
    // reach the summary's links (the statement-level link 'delegate ← copy' is not built, pinned as it is), so that
    // delegate() read independent until its return statement was judged directly (TypeModIndyAnalyzerImpl.
    // returnedCapturedLocals, TestReturnCapturedLocal), while a modification of the local is the method's
    // (copyModificationsIntoMethod's closure set); and the creation site 'new ForwardingDeque<T>() {...}' does not
    // link the new object to what it captured, so wrap's result is independent of its parameter.
    @DisplayName("a captured local, not in the links but judged; the creation site is fixed")
    @Test
    public void capturedLocal() {
        TypeInfo X = analyze();
        MethodInfo wrapLocal = method(X, "wrapLocal");
        TypeInfo anon = anonymousClassIn(wrapLocal);
        assertEquals("[] --> -", links(method(anon, "delegate")), "the captured local is not in the summary");
        assertEquals("@Dependent", independent(method(anon, "delegate")), "the captured local is the object's state");
        assertEquals("clearIt=false sizeIt=true",
                "clearIt=" + method(anon, "clearIt").isNonModifying()
                + " sizeIt=" + method(anon, "sizeIt").isNonModifying(), "the modification side is right");

        // the creation site is fixed: the anonymous object's modification component is that of what it captured
        MethodInfo wrap = method(X, "wrap");
        assertEquals("[-] --> wrap.§m≡0:delegate.§m", links(wrap), "the new object holds the captured parameter");
        // as for a named class holding it in a field: a static method's parameter is judged against a receiver, and
        // there is none (TestCapturedDelegate's Y.hold, 'hold.d←0:d,hold.d.§m≡0:d.§m', reads @Independent too)
        assertEquals("@Independent", String.valueOf(wrap.parameters().getFirst().analysis()
                .getOrNull(PropertyImpl.INDEPENDENT_PARAMETER, ValueImpl.IndependentImpl.class)));
    }
}
