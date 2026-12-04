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

package io.codelaser.maddi.modification.analyzer.method;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * Option C of the O4 work (2026-09-26): a union over implementations that is only held down by implementations
 * delegating back into the union itself. The CST's Element.variables(d): ReturnStatementImpl returns
 * 'expression.variables(d)', leaves and containers build a fresh Stream. With the DEPENDENT default of the
 * undecided abstract method, every delegating implementation read @Dependent, and the union confirmed it.
 */
public class TestDelegatingUnion extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.stream.Stream;
            class X {
                interface Node { Stream<String> names(); }
                static final class Leaf implements Node {
                    private final String name;
                    Leaf(String name) { this.name = name; }
                    @Override public Stream<String> names() { return Stream.of(name); }
                }
                static final class Wrap implements Node {
                    private final Node inner;
                    Wrap(Node inner) { this.inner = inner; }
                    @Override public Stream<String> names() { return inner.names(); }
                }
                static final class Guarded implements Node {
                    private final Node inner;
                    private final boolean skip;
                    Guarded(Node inner, boolean skip) { this.inner = inner; this.skip = skip; }
                    @Override public Stream<String> names() {
                        if (skip) return Stream.of();
                        return inner.names();
                    }
                }
                static final class Maybe implements Node {
                    private final Node inner;
                    Maybe(Node inner) { this.inner = inner; }
                    @Override public Stream<String> names() { return inner == null ? Stream.of() : inner.names(); }
                }
                static final class Pair implements Node {
                    private final Node left;
                    private final Node right;
                    Pair(Node left, Node right) { this.left = left; this.right = right; }
                    @Override public Stream<String> names() { return Stream.concat(left.names(), right.names()); }
                }
            }
            """;

    private static String independent(MethodInfo methodInfo) {
        return String.valueOf(methodInfo.analysis().getOrNull(PropertyImpl.INDEPENDENT_METHOD,
                ValueImpl.IndependentImpl.class));
    }

    @DisplayName("delegating implementations do not hold the union down")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).build()).analyze(ao);
        String all = List.of("Node", "Leaf", "Wrap", "Guarded", "Maybe", "Pair").stream()
                .map(t -> t + "=" + independent(X.findSubType(t).findUniqueMethod("names", 0)))
                .reduce((a, b) -> a + " " + b).orElseThrow();
        System.out.println("### " + all);
        assertEquals("Node=@Independent Leaf=@Independent Wrap=@Independent Guarded=@Independent Maybe=@Independent"
                     + " Pair=@Independent",
                all);
    }

    @Language("java")
    private static final String VETO = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            class Y {
                interface Node { List<String> names(); }
                static final class Holder implements Node {
                    private final List<String> names = new ArrayList<>();
                    @Override public List<String> names() { return names; }
                }
                static final class Wrap implements Node {
                    private final Node inner;
                    Wrap(Node inner) { this.inner = inner; }
                    @Override public List<String> names() { return inner.names(); }
                }
            }
            """;

    /*
     Fails at HEAD febe5d66d as well (found 2026-09-26): Wrap returns its own field's list and is computed @Independent
     while the union is correctly @Dependent -- the implementation is decided before the union and cannot come down.
     An optimistic (unsound) independence, pre-existing; kept as the reproducer.
     */
    @Disabled("pre-existing: a delegating implementation decided @Independent before its @Dependent union")
    @DisplayName("veto: one implementation exposing its own mutable field keeps the union and the delegator dependent")
    @Test
    public void veto() {
        TypeInfo Y = javaInspector.parse("a.b.Y", VETO);
        List<Info> ao = prepWork(Y);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).build()).analyze(ao);
        String all = List.of("Node", "Holder", "Wrap").stream()
                .map(t -> t + "=" + independent(Y.findSubType(t).findUniqueMethod("names", 0)))
                .reduce((a, b) -> a + " " + b).orElseThrow();
        assertEquals("Node=@Dependent Holder=@Dependent Wrap=@Dependent", all);
    }

    @Language("java")
    private static final String PARAMETER = """
            package a.b;
            import java.util.HashMap;
            import java.util.Map;
            class Z {
                interface Tree { void killAll(Map<String, String> model); }
                static final class Unix implements Tree {
                    private final Map<String, String> env = new HashMap<>();
                    @Override public void killAll(Map<String, String> model) {
                        for (Map.Entry<String, String> e : model.entrySet()) {
                            if (e.getValue().equals(env.get(e.getKey()))) env.remove(e.getKey());
                        }
                    }
                }
                static final class Remote implements Tree {
                    private final Tree proxy;
                    Remote(Tree proxy) { this.proxy = proxy; }
                    @Override public void killAll(Map<String, String> model) { proxy.killAll(model); }
                }
                static void kill(Tree tree, Map<String, String> model) { tree.killAll(model); }
            }
            """;

    private static String parameter(MethodInfo methodInfo, int i) {
        var pi = methodInfo.parameters().get(i);
        return pi.analysis().getOrNull(PropertyImpl.INDEPENDENT_PARAMETER, ValueImpl.IndependentImpl.class)
               + "/" + (pi.isUnmodified() ? "unmodified" : "modified");
    }

    /*
     The parameter's twin of option C (jenkins ProcessTree.Remote.killAll, 2026-12-04): an implementation that only
     hands the parameter on, at its own position, to a method of the family has, for that parameter, exactly the
     union's independence. Folded in, it fed the union its own DEPENDENT default; the union confirmed it, and the
     abstract method's summary tied the map to the receiver ('0:model.§m≡this.§m'), so that a modification of the
     tree reached a map that is only read.
     */
    @DisplayName("an implementation handing a parameter on into the family does not hold the parameter's union down")
    @Test
    public void parameter() {
        TypeInfo Z = javaInspector.parse("a.b.Z", PARAMETER);
        List<Info> ao = prepWork(Z);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).build()).analyze(ao);
        String all = List.of("Tree", "Unix", "Remote").stream()
                .map(t -> t + "=" + parameter(Z.findSubType(t).findUniqueMethod("killAll", 1), 0))
                .reduce((a, b) -> a + " " + b).orElseThrow();
        System.out.println("### " + all + " kill=" + parameter(Z.findUniqueMethod("kill", 2), 1));
        assertEquals("Tree=@Independent/unmodified Unix=@Independent/unmodified Remote=@Independent/unmodified", all);
        assertEquals("@Independent/unmodified", parameter(Z.findUniqueMethod("kill", 2), 1));
    }

    @Language("java")
    private static final String SUPERTYPE = """
            package a.b;
            class W {
                interface Sink { void write(byte[] b); }
                interface ByteSink extends Sink { @Override void write(byte[] b); }
                static final class Wrap implements ByteSink {
                    private final Sink out;
                    Wrap(Sink out) { this.out = out; }
                    @Override public void write(byte[] b) { out.write(b); }
                }
                static final class Keep implements Sink {
                    private byte[] last;
                    @Override public void write(byte[] b) { last = b; }
                }
            }
            """;

    /*
     A call to a method the abstract method overrides is no call into its union: Wrap hands b to a Sink, whose
     implementations (Keep) are outside ByteSink.write's union, and Keep keeps b (Guava's ByteArrayDataInput.readFully
     calling DataInput.readFully, 2026-12-04).
     */
    @DisplayName("a parameter handed to the supertype's method is counted")
    @Test
    public void supertype() {
        TypeInfo W = javaInspector.parse("a.b.W", SUPERTYPE);
        List<Info> ao = prepWork(W);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).build()).analyze(ao);
        String all = List.of("ByteSink", "Wrap").stream()
                .map(t -> t + "=" + parameter(W.findSubType(t).findUniqueMethod("write", 1), 0).split("/")[0])
                .reduce((a, b) -> a + " " + b).orElseThrow();
        System.out.println("### " + all);
        assertEquals("ByteSink=@Dependent Wrap=@Dependent", all);
    }
}
