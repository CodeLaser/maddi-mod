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
 * open world (#168) whatever they do ({@code ByLambda}). A method reference is not yet one ({@code ByMethodRef}),
 * and a library interface keeps its contract ({@code java.util.function.Consumer}).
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
        for (String n : List.of("ByLambda", "ByLambdaAdd", "ByBoth", "ByNested", "ByMethodRef", "ByAnon", "ByNone")) {
            MethodInfo mi = x.findSubType(n).findUniqueMethod("apply", 1);
            int impls = count(mi);
            sb.append(n).append(' ').append(impls).append(mi.isModifying() ? " modifying" : " non-modifying")
                    .append(mi.parameters().getFirst().isUnmodified() ? " unmodified" : " modified").append("; ");
        }
        return sb.toString();
    }

    private static int count(MethodInfo mi) {
        int n = 0;
        for (MethodInfo ignored : mi.analysis().getOrDefault(PropertyImpl.IMPLEMENTATIONS,
                ValueImpl.SetOfMethodInfoImpl.EMPTY).methodInfoSet()) n++;
        return n;
    }

    @DisplayName("open world: a lambda implementation decides, as an anonymous class does")
    @Test
    public void openWorld() {
        assertEquals("ByLambda 1 non-modifying unmodified; ByLambdaAdd 1 non-modifying modified; "
                     + "ByBoth 2 non-modifying modified; ByNested 1 non-modifying modified; "
                     + "ByMethodRef 0 modifying modified; ByAnon 1 non-modifying unmodified; "
                     + "ByNone 0 modifying modified; ", run(false));
    }

    @DisplayName("closed world: a lambda implementation runs, and modifies what it modifies")
    @Test
    public void closedWorld() {
        assertEquals("ByLambda 1 non-modifying unmodified; ByLambdaAdd 1 non-modifying modified; "
                     + "ByBoth 2 non-modifying modified; ByNested 1 non-modifying modified; "
                     + "ByMethodRef 0 non-modifying unmodified; ByAnon 1 non-modifying unmodified; "
                     + "ByNone 0 non-modifying unmodified; ", run(true));
    }
}
