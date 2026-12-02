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

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * CodeLaser/maddi-mod#186: a field read through an element of an array or a list, inside a loop, and modified there
 * ({@code item.container.end()}), read unmodified; outside a loop, or with the element a parameter, modified. Found on
 * Markdig's {@code MarkdownParser.ProcessInlines}. Any block does it, an {@code if}'s too (H8). Every holder's
 * {@code container} is modified.
 */
public class TestFieldOfElementInLoop extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            public class P {
                static class Box {
                    private final List<String> list = new ArrayList<>();
                    void end() { list.clear(); }
                }
                static class H1 { final Box container; H1(Box c) { container = c; } }
                static class H3 { final Box container; H3(Box c) { container = c; } }
                static class F3 { final Box container; F3(Box c) { container = c; } }
                static class H5 { final Box container; H5(Box c) { container = c; } }
                static class H6 { final Box container; H6(Box c) { container = c; } }
                static class H7 { final Box container; H7(Box c) { container = c; } }
                static class H8 { final Box container; H8(Box c) { container = c; } }

                static void h1(H1[] blocks, int n) { while (n != 0) { H1 item = blocks[n - 1]; item.container.end(); n--; } }
                static void h3(H3 item, int n) { while (n != 0) { item.container.end(); n--; } }
                static void f3(F3[] blocks) { F3 item = blocks[0]; item.container.end(); }
                static void h5(H5[] blocks) { for (int i = 0; i < blocks.length; i++) { H5 item = blocks[i]; item.container.end(); } }
                static void h6(List<H6> blocks, int n) { while (n != 0) { H6 item = blocks.get(0); item.container.end(); n--; } }
                static void h7(H7[] blocks, int n) { while (n != 0) { H7 item = blocks[n - 1]; Box c = item.container; c.end(); n--; } }
                static void h8(H8[] blocks) { if (blocks.length > 0) { H8 item = blocks[0]; item.container.end(); } }
            }
            """;

    private static final String EXPECTED = """
            F3=false
            H1=false
            H3=false
            H5=false
            H6=false
            H7=false
            H8=false
            """;

    @Test
    public void fixpoint() {
        assertEquals(EXPECTED, run(false));
    }

    @Test
    public void reachability() {
        assertEquals(EXPECTED, run(true));
    }

    private String run(boolean modReach) {
        TypeInfo P = javaInspector.parse("a.b.P", INPUT);
        List<Info> ao = prepWork(P);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10)
                .setModificationViaReachability(modReach)
                .build()).analyze(ao);
        return P.subTypes().stream().filter(t -> !t.simpleName().equals("Box"))
                .map(t -> t.simpleName() + "=" + t.getFieldByName("container", true).isUnmodified())
                .sorted().collect(Collectors.joining("\n", "", "\n"));
    }
}
