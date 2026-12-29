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
import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.link.impl.Gate;

/**
 * A call on an object that has just been made, or on the result of another call: does it modify what that object holds?
 * {@code new B(m).build()} (CodeLaser/maddi-mod#318), {@code iterator().next()} (CodeLaser/maddi-mod#317).
 */
public class TestCallReachesHeldObject extends CommonTest {

    @Language("java")
    private static final String NEW = """
            package a.b;
            class X {
                static class M { int j; void inc() { j++; } }
                interface Run { void run(); }
                static class B {
                    final M m;
                    M other;
                    int n;
                    Run r;
                    B(M m) { this.m = m; }
                    int build() { if (n == 0) n = 3; return n; }
                    int viaThis() { n = 4; return this.build(); }
                    B with(int k) { this.n = k; return this; }
                    B copy() { this.other = this.m; return this; }
                    int touch() { m.inc(); return 1; }
                    int indirect() { n = 1; return touch(); }
                    int escapes() { n = 1; return help(this); }
                    void lambda() { n = 1; r = () -> m.inc(); r.run(); }
                    void touchOther() { if (other != null) other.inc(); }
                    static int help(B b) { b.m.inc(); return 1; }
                }
                static class Base {
                    final M m;
                    int n;
                    Base(M m) { this.m = m; }
                    int template() { n = 1; return hook(); }
                    int hook() { return 0; }
                }
                static class Derived extends Base {
                    Derived(M m) { super(m); }
                    @Override int hook() { m.inc(); return 1; }
                }
                static class Plain extends Base {
                    Plain(M m) { super(m); }
                }
                static int okBuild(M m) { return new B(m).build(); }
                static int okThis(M m) { return new B(m).viaThis(); }
                static int okChain(M m) { return new B(m).with(3).build(); }
                static int okPlain(M m) { return new Plain(m).template(); }
                static int modTouch(M m) { return new B(m).touch(); }
                static int modIndirect(M m) { return new B(m).indirect(); }
                static int modEscapes(M m) { return new B(m).escapes(); }
                static void modLambda(M m) { new B(m).lambda(); }
                static void modCopied(M m) { new B(m).copy().touchOther(); }
                static int modHook(M m) { return new Derived(m).template(); }
            }
            """;

    @Language("java")
    private static final String RESULT = """
            package a.b;
            import java.util.*;
            import java.util.function.BiFunction;
            import java.util.function.Function;
            class X {
                static abstract class It<E> { abstract E next(); }
                static class Removing extends It<String> {
                    final List<String> els;
                    Removing(List<String> e) { els = e; }
                    @Override String next() { return els.remove(0); }
                }
                static class Reading extends It<String> {
                    final List<String> seen;
                    int p;
                    Reading(List<String> e) { seen = e; }
                    @Override String next() { return seen.get(p++); }
                }
                static class Both extends It<String> {
                    final List<String> kept;
                    int p;
                    Both(List<String> e) { kept = e; }
                    @Override String next() { p++; return ""; }
                    void clear() { kept.clear(); }
                    private void helper() { kept.clear(); }
                    void viaHelper() { p = 1; helper(); }
                    void viaLocal() { p = 1; List<String> k = kept; k.clear(); }
                    void escapes() { p = 1; help(this); }
                    static void help(Both b) { b.kept.clear(); }
                    int mentions() { p = 1; return kept.size(); }
                }
                static class Hook {
                    final List<String> held;
                    int p;
                    Hook(List<String> e) { held = e; }
                    int template() { p = 1; return hook() + held.size(); }
                    int hook() { return 0; }
                    int quiet() { p = 1; return calm() + held.size(); }
                    int calm() { return 0; }
                    void lambda() { p = 1; Runnable r = () -> held.clear(); r.run(); }
                    void other() { held.clear(); }
                }
                static class SubHook extends Hook {
                    SubHook(List<String> e) { super(e); }
                    @Override int hook() { held.clear(); return 1; }
                    @Override int calm() { return 2; }
                }
                static class D {
                    final List<String> l5 = new ArrayList<>();
                    Hook hook() { return new Hook(l5); }
                    Hook some(boolean b) { if (b) return new SubHook(l5); return new Hook(l5); }
                    int modOverride(boolean b) { return some(b).template(); }
                    int okExact() { return hook().template(); } // a Hook, not a SubHook
                    int okOverride() { return hook().quiet(); }
                    void modInLambda() { hook().lambda(); }
                }
                static class F {
                    final Function<String, String> f;
                    int calls;
                    F(Function<String, String> g) { f = g; }
                    String call(String s) { calls++; return f.apply(s); }
                }
                // vavr's Multimap.ContainerType, AbstractMultimap.put: an object that calls the functions it holds
                static final class Kind {
                    private final BiFunction<List<String>, String, List<String>> add;
                    Kind(BiFunction<List<String>, String, List<String>> a) { add = a; }
                    List<String> add(List<String> list, String s) { return add.apply(list, s); }
                }
                static abstract class Multi<M> {
                    private final Kind kind;
                    protected final List<String> list;
                    Multi(Kind k, List<String> l) { kind = k; list = l; }
                    abstract M create(List<String> l);
                    M put(String s) { List<String> n = kind.add(list, s); see(this); return (M) (n == list ? this : create(n)); }
                    static void see(Object o) { }
                }
                static class HashMulti extends Multi<HashMulti> {
                    private final Kind kind2;
                    HashMulti(Kind k, List<String> l) { super(k, l); kind2 = k; }
                    @Override HashMulti create(List<String> l) { return new HashMulti(kind2, l); }
                }
                static class K {
                    private final Kind own;
                    K(Kind o) { own = o; }
                    HashMulti empty() { return new HashMulti(own, new ArrayList<>()); }
                    HashMulti okKind(String s) { return empty().put(s); }
                }
                static class G {
                    final Function<String, String> own;
                    G(Function<String, String> o) { own = o; }
                    F make() { return new F(own); }
                    String okFunction() { return make().call("a"); }
                }
                static class R {
                    final List<String> l1 = new ArrayList<>();
                    final List<String> l2 = new ArrayList<>();
                    final List<String> l3 = new ArrayList<>();
                    Removing removing() { return new Removing(l1); }
                    It<String> removingAsIt() { return new Removing(l1); }
                    Reading reading() { return new Reading(l2); }
                    Both both() { return new Both(l3); }
                    String modFirst() { return removing().next(); }
                    String modFirstAsIt() { return removingAsIt().next(); }
                    String okReading() { return reading().next(); }
                    String okBoth() { return both().next(); }
                }
                static class C {
                    final List<String> l4 = new ArrayList<>();
                    Both both() { return new Both(l4); }
                    void modClear() { both().clear(); }
                    void modHelper() { both().viaHelper(); }
                    void modLocal() { both().viaLocal(); }
                    void modEscapes() { both().escapes(); }
                    int okMentions() { return both().mentions(); }
                }
            }
            """;

    private List<Info> analyze(String input) {
        TypeInfo X = javaInspector.parse("a.b.X", input);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                .setModificationViaReachability(true).setFinishPessimistically(true).build()).analyze(ao);
        return ao;
    }

    // the methods whose name starts with ok or mod, with the verdict: the name says what is expected
    private static String verdicts(List<Info> ao, boolean parameter) {
        return ao.stream().filter(i -> i instanceof MethodInfo mi && mi.name().matches("(ok|mod)[A-Z].*"))
                .map(i -> (MethodInfo) i)
                .map(mi -> mi.name() + "=" + ((parameter ? mi.parameters().getFirst().isUnmodified()
                        : mi.isNonModifying()) ? "ok" : "mod"))
                .sorted().collect(Collectors.joining("\n"));
    }

    @Test
    public void onNewObject() {
        assertEquals("""
                modCopied=mod
                modEscapes=mod
                modHook=mod
                modIndirect=mod
                modLambda=mod
                modTouch=mod
                okBuild=ok
                okChain=ok
                okPlain=ok
                okThis=ok""", verdicts(analyze(NEW), true));
    }

    // opt-in: without the gate, the three 'mod' methods are non-modifying
    @EnabledIfEnvironmentVariable(named = "FIELDOFRESULT", matches = ".+")
    @Test
    public void onResultOfCall() {
        List<Info> ao = analyze(RESULT);
        assertEquals("""
                modClear=mod
                modEscapes=mod
                modFirst=mod
                modFirstAsIt=mod
                modHelper=mod
                modInLambda=mod
                modLocal=mod
                modOverride=mod
                okBoth=ok
                okExact=ok
                okFunction=ok
                okKind=%s
                okMentions=ok
                okOverride=ok
                okReading=ok""".formatted(Gate.isSet("NOFUNCTIONFIELDIGNORED") ? "mod" : "ok"), verdicts(ao, false));
        TypeInfo R = ao.stream().filter(i -> i instanceof TypeInfo ti && "R".equals(ti.simpleName()))
                .map(i -> (TypeInfo) i).findFirst().orElseThrow();
        assertEquals("[false, true, true]", R.fields().stream().map(f -> f.isUnmodified()).toList().toString());
    }
}
