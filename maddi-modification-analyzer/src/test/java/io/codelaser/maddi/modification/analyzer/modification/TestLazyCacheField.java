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

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.prepwork.callgraph.LazyCacheField;

/**
 * hashCode, equals, compareTo and toString are queries by contract (CodeLaser/maddi#208, maddi-mod#124).
 * <ul>
 *     <li>A lazily cached hash (fernflower's {@code VarVersion}, the {@code String.hashCode()} copy-to-local form) is
 *     a memo: its field is disclaimed as {@code @IgnoreModifications} would, so hashCode is non-modifying, and a key
 *     looked up in a {@code HashMap} is rightly unmodified. A hashCode that writes anything else stays modifying.</li>
 *     <li>A bodiless re-declaration of equals/hashCode in an interface takes Object's contract, whatever an
 *     implementation does.</li>
 * </ul>
 */
public class TestLazyCacheField extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            class X {
                static class VarVersion {
                    final int var;
                    final int version;
                    private int hashCode = -1;
                    VarVersion(int var, int version) { this.var = var; this.version = version; }
                    @Override public int hashCode() {
                        if (hashCode == -1) hashCode = this.var * 3 + this.version;
                        return hashCode;
                    }
                    @Override public boolean equals(Object o) {
                        return o instanceof VarVersion v && v.var == var && v.version == version;
                    }
                }
                static class StrLike {
                    private final String s;
                    private int hash;
                    StrLike(String s) { this.s = s; }
                    @Override public int hashCode() {
                        int h = hash;
                        if (h == 0 && !s.isEmpty()) {
                            h = s.hashCode();
                            hash = h;
                        }
                        return h;
                    }
                }
                static class Counter {
                    private int calls;
                    @Override public int hashCode() {
                        calls++;
                        return 3;
                    }
                }
                static class Lookup {
                    private final Map<VarVersion, String> map = new HashMap<>();
                    String get(VarVersion pair) { return map.get(pair); }
                }
                interface Keyed {
                    boolean equals(Object o);
                    int hashCode();
                    String name();
                }
                static class CountingKey implements Keyed {
                    private int n;
                    @Override public boolean equals(Object o) { n++; return o == this; }
                    @Override public int hashCode() { return 1; }
                    @Override public String name() { return "k"; }
                }
                static class ClearingKey implements Keyed {
                    @Override public boolean equals(Object o) {
                        if (o instanceof List<?> list) list.clear();
                        return o == this;
                    }
                    @Override public int hashCode() { return 2; }
                    @Override public String name() { return "c"; }
                }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10)
                .setModificationViaReachability(true)
                .build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String typeName : List.of("VarVersion", "StrLike", "Counter", "Keyed", "CountingKey",
                "ClearingKey")) {
            TypeInfo t = X.findSubType(typeName);
            for (FieldInfo f : t.fields()) {
                sb.append(typeName).append('.').append(f.name()).append(" ignoreMod=").append(f.isIgnoreModifications())
                        .append('\n');
            }
            for (String name : List.of("hashCode", "equals")) {
                t.methodStream().filter(m -> m.name().equals(name)).forEach(m -> {
                    sb.append(typeName).append('.').append(name).append(" nonModifying=").append(m.isNonModifying());
                    m.parameters().forEach(p -> sb.append(' ').append(p.name()).append('=').append(p.isUnmodified()));
                    sb.append('\n');
                });
            }
        }
        MethodInfo get = X.findSubType("Lookup").findUniqueMethod("get", 1);
        sb.append("Lookup.get pair=").append(get.parameters().getFirst().isUnmodified()).append('\n');
        assertEquals("""
                VarVersion.var ignoreMod=false
                VarVersion.version ignoreMod=false
                VarVersion.hashCode ignoreMod=true
                VarVersion.hashCode nonModifying=true
                VarVersion.equals nonModifying=true o=true
                StrLike.s ignoreMod=false
                StrLike.hash ignoreMod=true
                StrLike.hashCode nonModifying=true
                Counter.calls ignoreMod=false
                Counter.hashCode nonModifying=false
                Keyed.hashCode nonModifying=true
                Keyed.equals nonModifying=true o=true
                CountingKey.n ignoreMod=false
                CountingKey.hashCode nonModifying=true
                CountingKey.equals nonModifying=false o=true
                ClearingKey.hashCode nonModifying=true
                ClearingKey.equals nonModifying=true o=false
                Lookup.get pair=true
                """, sb.toString());
    }

    // maddi-mod#136: a lazily created view (gson's LinkedTreeMap.entrySet) is a memo of its slot only
    @Language("java")
    private static final String INPUT_VIEW = """
            package a.b;
            import java.util.*;
            class Y {
                static class Tree<K, V> extends AbstractMap<K, V> {
                    private final Map<K, V> store = new HashMap<>();
                    private EntrySet entrySet;
                    private List<V> copy;
                    private final List<V> items = new ArrayList<>();
                    class EntrySet extends AbstractSet<Map.Entry<K, V>> {
                        @Override public int size() { return store.size(); }
                        @Override public Iterator<Map.Entry<K, V>> iterator() { return store.entrySet().iterator(); }
                        @Override public void clear() { Tree.this.store.clear(); }
                    }
                    @Override public Set<Map.Entry<K, V>> entrySet() {
                        EntrySet result = entrySet;
                        if (result == null) {
                            result = entrySet = new EntrySet();
                        }
                        return result;
                    }
                    List<V> copy() {
                        if (copy == null) copy = new ArrayList<>(items);
                        return copy;
                    }
                    void clearViaView() { entrySet().clear(); }
                }
                static int count(Tree<String, String> tree) {
                    int n = 0;
                    for (Map.Entry<String, String> e : tree.entrySet()) n++;
                    return n;
                }
            }
            """;

    @Test
    public void views() {
        TypeInfo Y = javaInspector.parse("a.b.Y", INPUT_VIEW);
        List<Info> ao = prepWork(Y);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10)
                .setModificationViaReachability(true)
                .build()).analyze(ao);
        TypeInfo tree = Y.findSubType("Tree");
        StringBuilder sb = new StringBuilder();
        for (String f : List.of("entrySet", "copy")) {
            FieldInfo fi = tree.getFieldByName(f, true);
            sb.append(f).append(" lazy=").append(LazyCacheField.isLazyCacheField(fi))
                    .append(" ignoreMod=").append(fi.isIgnoreModifications()).append('\n');
        }
        for (String m : List.of("entrySet", "copy", "clearViaView")) {
            sb.append(m).append(" nonModifying=").append(tree.findUniqueMethod(m, 0).isNonModifying()).append('\n');
        }
        sb.append("count tree=").append(Y.findUniqueMethod("count", 1).parameters().getFirst().isUnmodified())
                .append('\n');
        assertEquals("""
                entrySet lazy=true ignoreMod=false
                copy lazy=false ignoreMod=false
                entrySet nonModifying=true
                copy nonModifying=false
                clearViaView nonModifying=false
                count tree=true
                """, sb.toString());
    }

    // maddi-mod#264: a cached value of a boxed type, or a value held in a field of a wider type
    @Language("java")
    private static final String INPUT_BOXED = """
            package a.b;
            import java.util.*;
            class Z {
                static class Account {
                    private Integer personId;
                    private String reference;
                    private int code;
                    private Integer id;
                    private Integer patientId;
                    private Object typedValue;
                    private Object unknown;
                    private Object pool;
                    private Integer unguarded;
                    private Integer withSetter;
                    Account(Integer personId, String reference) { this.personId = personId; this.reference = reference; }
                    Integer getPersonId() { return personId; }
                    int getCode() {
                        if (code == 0) { code = personId; }
                        return code;
                    }
                    Integer getId() {
                        if (id == null) { id = personId; }
                        return id;
                    }
                    Integer getPatientId() {
                        if (patientId == null) { patientId = getPersonId(); }
                        return patientId;
                    }
                    Object getTypedValue() {
                        if (typedValue == null) { typedValue = Long.valueOf(reference); }
                        return typedValue;
                    }
                    static Object convert(String s) { return new StringBuilder(s); }
                    Object getUnknown() {
                        if (unknown == null) { unknown = convert(reference); }
                        return unknown;
                    }
                    Object getPool() {
                        if (pool == null) { pool = new ArrayList<String>(); }
                        return pool;
                    }
                    Integer getUnguarded() {
                        unguarded = personId;
                        return unguarded;
                    }
                    Integer getWithSetter() {
                        if (withSetter == null) { withSetter = personId; }
                        return withSetter;
                    }
                    void setWithSetter(Integer i) { withSetter = i; }
                }
                // guava's ImmutableRangeSet.AsSet.size()
                static abstract class Sized {
                    abstract int size();
                }
                static class Ranges extends Sized {
                    private final List<String> ranges;
                    private transient Integer size;
                    Ranges(List<String> ranges) { this.ranges = ranges; }
                    @Override int size() {
                        Integer result = size;
                        if (result == null) {
                            long total = 0;
                            for (String range : ranges) {
                                total += range.length();
                                if (total >= Integer.MAX_VALUE) break;
                            }
                            result = size = Math.toIntExact(total);
                        }
                        return result;
                    }
                }
                static int callSize(Sized sized) { return sized.size(); }
                static Object callId(Account account) { return account.getId(); }
            }
            """;

    @Test
    public void boxed() {
        TypeInfo Z = javaInspector.parse("a.b.Z", INPUT_BOXED);
        List<Info> ao = prepWork(Z);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10)
                .setModificationViaReachability(true)
                .build()).analyze(ao);
        TypeInfo account = Z.findSubType("Account");
        TypeInfo ranges = Z.findSubType("Ranges");
        StringBuilder sb = new StringBuilder();
        for (String f : List.of("code", "id", "patientId", "typedValue", "unknown", "pool", "unguarded", "withSetter")) {
            FieldInfo fi = account.getFieldByName(f, true);
            String getter = "get" + Character.toUpperCase(f.charAt(0)) + f.substring(1);
            sb.append(f).append(" lazy=").append(LazyCacheField.isLazyCacheField(fi))
                    .append(" ignoreMod=").append(fi.isIgnoreModifications())
                    .append(" getter nonModifying=").append(account.findUniqueMethod(getter, 0).isNonModifying())
                    .append('\n');
        }
        sb.append("Ranges.size nonModifying=").append(ranges.findUniqueMethod("size", 0).isNonModifying()).append('\n');
        sb.append("Sized.size nonModifying=")
                .append(Z.findSubType("Sized").findUniqueMethod("size", 0).isNonModifying()).append('\n');
        for (String m : List.of("callSize", "callId")) {
            sb.append(m).append(" param=").append(Z.findUniqueMethod(m, 1).parameters().getFirst().isUnmodified())
                    .append('\n');
        }
        // unknown, pool: possibly, and certainly, newly created state (#136); withSetter: a second writer
        assertEquals("""
                code lazy=true ignoreMod=true getter nonModifying=true
                id lazy=true ignoreMod=true getter nonModifying=true
                patientId lazy=true ignoreMod=true getter nonModifying=true
                typedValue lazy=true ignoreMod=false getter nonModifying=true
                unknown lazy=false ignoreMod=false getter nonModifying=false
                pool lazy=false ignoreMod=false getter nonModifying=false
                unguarded lazy=false ignoreMod=false getter nonModifying=false
                withSetter lazy=false ignoreMod=false getter nonModifying=false
                Ranges.size nonModifying=true
                Sized.size nonModifying=true
                callSize param=true
                callId param=true
                """, sb.toString());
    }

    // maddi-mod#316: more shapes of a lazily created view, from guava
    @Language("java")
    private static final String INPUT_SHAPES = """
            package a.b;
            import java.util.*;
            class S {
                static class W {
                    private final List<String> l; private final Owner o;
                    W(List<String> l, Owner o) { this.l = l; this.o = o; }
                }
                static class Owner {
                    private final List<String> list = new ArrayList<>();
                    private List<String> changing = new ArrayList<>();
                    private V ternary;
                    private V ternaryField;
                    private V wrongBranch;
                    private V ternaryElsewhere;
                    private V fieldArg;
                    private W thisAndField;
                    private V changingArg;
                    private List<String> copyOfField;
                    private Integer size;
                    class V {
                        private final List<String> l;
                        V() { this.l = null; }
                        V(List<String> l) { this.l = l; }
                        void clear() { list.clear(); }
                    }
                    V ternary() { V r = ternary; return r == null ? ternary = new V() : r; }
                    V ternaryField() { return (ternaryField == null) ? (ternaryField = new V()) : ternaryField; }
                    V wrongBranch() { V r = wrongBranch; return r == null ? r : (wrongBranch = new V()); }
                    V ternaryElsewhere() { V r = ternaryElsewhere; return list == null ? ternaryElsewhere = new V() : r; }
                    V fieldArg() { if (fieldArg == null) { fieldArg = new V(list); } return fieldArg; }
                    W thisAndField() { W r = thisAndField; return r == null ? thisAndField = new W(list, this) : r; }
                    V changingArg() { if (changingArg == null) { changingArg = new V(changing); } return changingArg; }
                    void change() { changing = new LinkedList<>(); }
                    List<String> copyOfField() { return copyOfField == null ? copyOfField = new ArrayList<>(list) : copyOfField; }
                    Integer size() { return size == null ? size = list.size() : size; }
                    void clearViaView() { ternary().clear(); }
                }
            }
            """;

    @Test
    public void shapes() {
        TypeInfo S = javaInspector.parse("a.b.S", INPUT_SHAPES);
        List<Info> ao = prepWork(S);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10)
                .setModificationViaReachability(true)
                .build()).analyze(ao);
        TypeInfo owner = S.findSubType("Owner");
        StringBuilder sb = new StringBuilder();
        for (String f : List.of("ternary", "ternaryField", "wrongBranch", "ternaryElsewhere", "fieldArg", "thisAndField",
                "changingArg", "copyOfField", "size")) {
            sb.append(f).append(" lazy=").append(LazyCacheField.isLazyCacheField(owner.getFieldByName(f, true)))
                    .append(" nonModifying=").append(owner.findUniqueMethod(f, 0).isNonModifying()).append('\n');
        }
        sb.append("clearViaView nonModifying=").append(owner.findUniqueMethod("clearViaView", 0).isNonModifying())
                .append('\n');
        // copyOfField: newly created state, whatever it is created from (#136)
        assertEquals("""
                ternary lazy=true nonModifying=true
                ternaryField lazy=true nonModifying=true
                wrongBranch lazy=false nonModifying=false
                ternaryElsewhere lazy=false nonModifying=false
                fieldArg lazy=true nonModifying=true
                thisAndField lazy=true nonModifying=true
                changingArg lazy=false nonModifying=false
                copyOfField lazy=false nonModifying=false
                size lazy=true nonModifying=true
                clearViaView nonModifying=false
                """, sb.toString());
    }

    // maddi-mod#314: the author marks the field as a cache; the value comes from a factory method
    @Language("java")
    private static final String LAZY_INIT = """
            package com.google.errorprone.annotations.concurrent;
            public @interface LazyInit { }
            """;

    @Language("java")
    private static final String INPUT_LAZY_INIT = """
            package a.b;
            import com.google.errorprone.annotations.concurrent.LazyInit;
            import java.util.*;
            class L {
                private final Map<String, String> map = new HashMap<>();
                @LazyInit private Set<String> marked;
                private Set<String> unmarked;
                @LazyInit private Set<String> withSetter;
                @LazyInit private Set<String> unguarded;
                @LazyInit Set<String> packagePrivate;
                @LazyInit Set<String> writtenElsewhere;
                @LazyInit protected Set<String> isProtected;
                Set<String> packagePrivateUnmarked;
                @LazyInit private L reverse;
                private V otherObject;
                class V { }
                Set<String> keys() { return map.keySet(); }
                Set<String> marked() { Set<String> r = marked; return r == null ? marked = keys() : r; }
                Set<String> unmarked() { Set<String> r = unmarked; return r == null ? unmarked = keys() : r; }
                Set<String> withSetter() { if (withSetter == null) { withSetter = keys(); } return withSetter; }
                void setWithSetter(Set<String> s) { withSetter = s; }
                Set<String> unguarded() { unguarded = keys(); return unguarded; }
                Set<String> packagePrivate() { if (packagePrivate == null) { packagePrivate = keys(); } return packagePrivate; }
                Set<String> writtenElsewhere() { if (writtenElsewhere == null) { writtenElsewhere = keys(); } return writtenElsewhere; }
                Set<String> isProtected() { if (isProtected == null) { isProtected = keys(); } return isProtected; }
                Set<String> packagePrivateUnmarked() {
                    if (packagePrivateUnmarked == null) { packagePrivateUnmarked = keys(); }
                    return packagePrivateUnmarked;
                }
                L createReverse() { return new L(); }
                L reverse() {
                    L result = reverse;
                    if (result == null) { result = reverse = createReverse(); result.reverse = this; }
                    return result;
                }
                static L someL;
                V otherObject() { if (otherObject == null) { someL.otherObject = new V(); } return otherObject; }
                int size() { return marked().size(); }
                void clear() { marked().clear(); }
            }
            """;

    @Language("java")
    private static final String INPUT_OTHER = "package a.b; class Other { void set(L l) { l.writtenElsewhere = null; } }";

    @Test
    public void lazyInit() {
        var parsed = javaInspector.parse(java.util.Map.of("com.google.errorprone.annotations.concurrent.LazyInit",
                LAZY_INIT, "a.b.L", INPUT_LAZY_INIT, "a.b.Other", INPUT_OTHER), javaInspector.failFast()).parseResult();
        TypeInfo L = parsed.findType("a.b.L");
        List<Info> ao = prepAnalyzer.doPrimaryTypes(java.util.Set.of(L, parsed.findType("a.b.Other")));
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10)
                .setModificationViaReachability(true)
                .build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String f : List.of("marked", "unmarked", "withSetter", "unguarded", "packagePrivate", "writtenElsewhere",
                "isProtected", "packagePrivateUnmarked", "reverse", "otherObject")) {
            sb.append(f).append(" lazy=").append(LazyCacheField.isLazyCacheField(L.getFieldByName(f, true)))
                    .append(" nonModifying=").append(L.findUniqueMethod(f, 0).isNonModifying()).append('\n');
        }
        for (String m : List.of("size", "clear")) {
            sb.append(m).append(" nonModifying=").append(L.findUniqueMethod(m, 0).isNonModifying()).append('\n');
        }
        assertEquals("""
                marked lazy=true nonModifying=true
                unmarked lazy=false nonModifying=false
                withSetter lazy=false nonModifying=false
                unguarded lazy=false nonModifying=false
                packagePrivate lazy=true nonModifying=true
                writtenElsewhere lazy=false nonModifying=false
                isProtected lazy=false nonModifying=false
                packagePrivateUnmarked lazy=false nonModifying=false
                reverse lazy=true nonModifying=true
                otherObject lazy=false nonModifying=false
                size nonModifying=true
                clear nonModifying=false
                """, sb.toString());
    }
}
