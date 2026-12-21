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
 * CodeLaser/maddi-mod#282: a lambda implementing a source functional interface is one of its implementations, as an
 * anonymous class is. The CST gives a lambda's method no overrides, so before, an interface implemented only by
 * lambdas had none: non-modifying in a closed world whatever the lambdas do ({@code ByLambdaAdd}), modifying in an
 * open world (#168) whatever they do ({@code ByLambda}). A method reference implements it through its target
 * (PropertyImpl.METHOD_REFERENCE_IMPLEMENTATIONS): static {@code X::addTo}, bound {@code h::bump} (the functional
 * object holds h, which bump modifies), unbound {@code List::clear} (parameter 0 is the receiver) and
 * {@code ArrayList::new}. A library interface keeps its contract ({@code java.util.function.Consumer}).
 */
public class TestLambdaImplementation extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.List;
            import java.util.function.Consumer;
            public class X {
                public interface ByLambda { void apply(List<String> list); }
                public interface ByLambdaAdd { void apply(List<String> list); }
                public interface ByBoth { void apply(List<String> list); }
                public interface ByNested { void apply(List<String> list); }
                public interface ByMethodRef { void apply(List<String> list); }
                public interface ByAnon { void apply(List<String> list); }
                public interface ByNone { void apply(List<String> list); }
                public interface ByStaticAdd { void apply(List<String> list); }
                public interface ByBound { void apply(List<String> list); }
                public interface ByUnbound { void apply(List<String> list); }
                public interface ByUnboundQuery { int apply(List<String> list); }
                public interface ByCtor { Object apply(List<String> list); }
                static class Holder { int n; void bump(List<String> l) { n += l.size(); } }
                static void addTo(List<String> l) { l.add("s"); }
                static void refs(ByStaticAdd a, ByBound b, ByUnbound c, ByUnboundQuery d, ByCtor e) { }
                static void refCaller(Holder h) {
                    refs(X::addTo, h::bump, List::clear, List::size, java.util.ArrayList::new);
                }
                static void use(ByLambda a, ByLambdaAdd b, ByBoth c, ByMethodRef d, ByAnon e, Consumer<List<String>> f) { }
                static void useNested(Runnable r) { r.run(); }
                static void useBoth(ByBoth c) { }
                static void ignore(List<String> l) { }
                static void caller() {
                    use(l -> System.out.println(l.size()), l -> l.add("x"), l -> System.out.println(l), X::ignore,
                        new ByAnon() { public void apply(List<String> l) { System.out.println(l.size()); } },
                        l -> l.add("y"));
                    useBoth(l -> l.clear());
                    useNested(() -> { ByNested n = l -> l.add("z"); });
                }
            }
            """;

    private String run(boolean closedWorld) {
        TypeInfo x = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(x);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(30).setModificationViaReachability(true).setFinishPessimistically(true)
                .setOwnershipClosedWorld(closedWorld).build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String n : List.of("ByLambda", "ByLambdaAdd", "ByBoth", "ByNested", "ByMethodRef", "ByAnon", "ByNone",
                "ByStaticAdd", "ByBound", "ByUnbound", "ByUnboundQuery", "ByCtor")) {
            MethodInfo mi = x.findSubType(n).findUniqueMethod("apply", 1);
            int impls = count(mi, PropertyImpl.IMPLEMENTATIONS);
            int refs = count(mi, PropertyImpl.METHOD_REFERENCE_IMPLEMENTATIONS);
            sb.append(n).append(' ').append(impls).append('+').append(refs)
                    .append(mi.isModifying() ? " modifying" : " non-modifying")
                    .append(mi.parameters().getFirst().isUnmodified() ? " unmodified" : " modified").append("; ");
        }
        return sb.toString();
    }

    private static int count(MethodInfo mi, io.codelaser.maddi.cst.api.analysis.Property property) {
        int n = 0;
        for (MethodInfo ignored : mi.analysis().getOrDefault(property,
                ValueImpl.SetOfMethodInfoImpl.EMPTY).methodInfoSet()) n++;
        return n;
    }

    @DisplayName("open world: a lambda implementation decides, as an anonymous class does")
    @Test
    public void openWorld() {
        assertEquals("ByLambda 1+0 non-modifying unmodified; ByLambdaAdd 1+0 non-modifying modified; "
                     + "ByBoth 2+0 non-modifying modified; ByNested 1+0 non-modifying modified; "
                     + "ByMethodRef 0+1 non-modifying unmodified; ByAnon 1+0 non-modifying unmodified; "
                     + "ByNone 0+0 modifying modified; ByStaticAdd 0+1 non-modifying modified; "
                     + "ByBound 0+1 modifying unmodified; ByUnbound 0+1 non-modifying modified; "
                     + "ByUnboundQuery 0+1 non-modifying unmodified; ByCtor 0+1 non-modifying unmodified; ", run(false));
    }

    @DisplayName("closed world: a lambda implementation runs, and modifies what it modifies")
    @Test
    public void closedWorld() {
        assertEquals("ByLambda 1+0 non-modifying unmodified; ByLambdaAdd 1+0 non-modifying modified; "
                     + "ByBoth 2+0 non-modifying modified; ByNested 1+0 non-modifying modified; "
                     + "ByMethodRef 0+1 non-modifying unmodified; ByAnon 1+0 non-modifying unmodified; "
                     + "ByNone 0+0 non-modifying unmodified; ByStaticAdd 0+1 non-modifying modified; "
                     + "ByBound 0+1 modifying unmodified; ByUnbound 0+1 non-modifying modified; "
                     + "ByUnboundQuery 0+1 non-modifying unmodified; ByCtor 0+1 non-modifying unmodified; ", run(true));
    }

    @Language("java")
    private static final String TYPE_VARIABLE = """
            package a.b;
            import java.util.*;
            public class Y {
                public interface EtA<V> { Object t(String k, V v); }
                public interface EtR<V> { Object t(String k, V v); }
                static class H {
                    Object transform(String k, List<String> values) { values.add(k); return k; }
                    EtA<List<String>> a() {
                        return new EtA<>() { public Object t(String k, List<String> v) { return transform(k, v); } };
                    }
                    EtR<List<String>> r() { return this::transform; }
                }
            }
            """;

    @DisplayName("a parameter of a type variable: a method reference modifies it as an anonymous class does")
    @Test
    public void typeVariable() {
        TypeInfo y = javaInspector.parse("a.b.Y", TYPE_VARIABLE);
        List<Info> ao = prepWork(y);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(30).setModificationViaReachability(true).setFinishPessimistically(true).build())
                .analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String n : List.of("EtA", "EtR")) {
            MethodInfo t = y.findSubType(n).findUniqueMethod("t", 2);
            sb.append(n).append(t.isModifying() ? " modifying" : " non-modifying")
                    .append(t.parameters().get(1).isUnmodified() ? " unmodified" : " modified").append("; ");
        }
        assertEquals("EtA non-modifying modified; EtR non-modifying modified; ", sb.toString());
    }
}
