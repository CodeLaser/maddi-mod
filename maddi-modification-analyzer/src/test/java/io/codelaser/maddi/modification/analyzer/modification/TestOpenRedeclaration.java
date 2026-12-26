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
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * CodeLaser/maddi-mod#313: an abstract re-declaration without implementations is modifying in an open world (#168), but
 * says nothing about the method it overrides, where the known implementations decide. Opt-in, OPENREDECLARATION.
 */
@EnabledIfEnvironmentVariable(named = "OPENREDECLARATION", matches = ".+")
public class TestOpenRedeclaration extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import io.codelaser.maddi.annotation.Modified;
            import java.util.*;
            class X {
                static abstract class Deque {
                    abstract List<String> delegate();
                    abstract void fill(List<String> in);
                    String first() { return delegate().get(0); }
                }
                static class Impl extends Deque {
                    final List<String> l = new ArrayList<>();
                    List<String> delegate() { return l; }
                    void fill(List<String> in) { }
                }
                static abstract class BlockingDeque extends Deque {
                    @Override abstract List<String> delegate();
                    @Override abstract void fill(List<String> in);
                }

                // only re-declarations: as open as before
                static abstract class None { abstract void m(); }
                static abstract class None2 extends None { @Override abstract void m(); }

                // the implementation below the re-declaration modifies
                static abstract class Top { abstract void m(); }
                static abstract class Middle extends Top { @Override abstract void m(); }
                static class Bottom extends Middle { int i; @Override void m() { i++; } }

                // a contract on the re-declaration is a statement about the method
                static abstract class Base { abstract void m(); }
                static class BaseImpl extends Base { @Override void m() { } }
                static abstract class Contracted extends Base { @Modified @Override abstract void m(); }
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
        for (String type : List.of("Deque", "Impl", "BlockingDeque", "None", "None2", "Top", "Middle", "Base",
                "Contracted")) {
            X.findSubType(type).methods().forEach(m -> {
                sb.append(type).append('.').append(m.name()).append(" nonModifying=").append(m.isNonModifying());
                m.parameters().forEach(p -> sb.append(' ').append(p.name()).append('=').append(p.isUnmodified()));
                sb.append('\n');
            });
        }
        assertEquals("""
                Deque.delegate nonModifying=true
                Deque.fill nonModifying=true in=true
                Deque.first nonModifying=true
                Impl.delegate nonModifying=true
                Impl.fill nonModifying=true in=true
                BlockingDeque.delegate nonModifying=false
                BlockingDeque.fill nonModifying=false in=false
                None.m nonModifying=false
                None2.m nonModifying=false
                Top.m nonModifying=false
                Middle.m nonModifying=false
                Base.m nonModifying=false
                Contracted.m nonModifying=false
                """, sb.toString());
    }
}
