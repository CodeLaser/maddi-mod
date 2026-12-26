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

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * A captured local variable is state of the object that captures it, as a captured parameter is (CodeLaser/maddi-mod#39):
 * guava's test of ForwardingExecutorService implements {@code delegate()} by returning a local of the test method, and
 * {@code shutdown() { delegate().shutdown(); }} came out non-modifying (seen with CodeLaser/maddi-mod#313).
 */
public class TestReturnCapturedLocal extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            class X {
                static abstract class ByLocal {
                    abstract List<String> delegate();
                    void clear() { delegate().clear(); }
                    int size() { return delegate().size(); }
                }
                static ByLocal byLocal() {
                    List<String> list = new ArrayList<>();
                    return new ByLocal() { @Override List<String> delegate() { return list; } };
                }
                static abstract class ByParameter {
                    abstract List<String> delegate();
                    void clear() { delegate().clear(); }
                }
                static ByParameter byParameter(List<String> list) {
                    return new ByParameter() { @Override List<String> delegate() { return list; } };
                }
                static abstract class Immutable {
                    abstract String delegate();
                }
                static Immutable immutable() {
                    String s = "a".repeat(3);
                    return new Immutable() { @Override String delegate() { return s; } };
                }
                static abstract class Own {
                    abstract List<String> delegate();
                    void clear() { delegate().clear(); }
                }
                static Own own() {
                    List<String> list = new ArrayList<>();
                    return new Own() {
                        @Override List<String> delegate() { List<String> copy = new ArrayList<>(list); return copy; }
                    };
                }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(true).setFinishPessimistically(true)
                .build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String type : List.of("ByLocal", "ByParameter", "Immutable", "Own")) {
            X.findSubType(type).methods().forEach(m -> sb.append(type).append('.').append(m.name())
                    .append(" nonModifying=").append(m.isNonModifying()).append(' ')
                    .append(m.analysis().getOrDefault(PropertyImpl.INDEPENDENT_METHOD,
                            ValueImpl.IndependentImpl.DEPENDENT)).append('\n'));
        }
        assertEquals("""
                ByLocal.delegate nonModifying=true @Dependent
                ByLocal.clear nonModifying=false @Independent
                ByLocal.size nonModifying=true @Independent
                ByParameter.delegate nonModifying=true @Dependent
                ByParameter.clear nonModifying=false @Independent
                Immutable.delegate nonModifying=true @Independent
                Own.delegate nonModifying=true @Independent
                Own.clear nonModifying=true @Independent
                """, sb.toString());
    }
}
