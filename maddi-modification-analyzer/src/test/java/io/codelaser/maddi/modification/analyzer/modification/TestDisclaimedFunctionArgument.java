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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.link.impl.MethodModification;

/**
 * The book's §080: a disclaimed function is not a modification by the method that applies it, but what the function does
 * to its argument is still for the caller that supplies the function.
 */
public class TestDisclaimedFunctionArgument extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import io.codelaser.maddi.annotation.rare.IgnoreModifications;
            import java.util.*;
            import java.util.function.*;
            class X {
                static void okEach(List<StringBuilder> list, @IgnoreModifications Consumer<StringBuilder> f) {
                    for (StringBuilder s : list) f.accept(s);
                }
                static void okOne(StringBuilder sb, @IgnoreModifications Consumer<StringBuilder> f) { f.accept(sb); }
                static void okPassesOn(List<StringBuilder> list, @IgnoreModifications Consumer<StringBuilder> f) { okEach(list, f); }
                static void okReads(List<StringBuilder> list) { okEach(list, s -> s.length()); }
                static void modClears(List<StringBuilder> list) { okEach(list, s -> s.setLength(0)); }
                static void modClearsOne(StringBuilder sb) { okOne(sb, s -> s.setLength(0)); }
                // not annotated: the default of #160 disclaims the function only, never lost
                static void okPlain(List<StringBuilder> list, Consumer<StringBuilder> f) { for (StringBuilder s : list) f.accept(s); }
                static void modClearsPlain(List<StringBuilder> list) { okPlain(list, s -> s.setLength(0)); }
                static void modClearsIndirectly(List<StringBuilder> list) { okPassesOn(list, s -> s.setLength(0)); }
            }
            """;

    private final boolean before = MethodModification.DISCLAIMED_FUNCTION;

    @AfterEach
    public void reset() {
        MethodModification.DISCLAIMED_FUNCTION = before;
    }

    @DisplayName("the caller that supplies the function answers for what it does")
    @Test
    public void with() {
        assertEquals("", wrong(true));
    }

    @DisplayName("without it, these modifications are lost")
    @Test
    public void without() {
        assertEquals("modClears, modClearsIndirectly, modClearsOne", wrong(false));
    }

    // the methods whose first parameter has another verdict than their name says
    private String wrong(boolean gate) {
        MethodModification.DISCLAIMED_FUNCTION = gate;
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                .setModificationViaReachability(true).build()).analyze(ao);
        return ao.stream().filter(i -> i instanceof MethodInfo mi && mi.name().matches("(ok|mod)[A-Z].*"))
                .map(i -> (MethodInfo) i)
                .filter(mi -> mi.name().startsWith("ok") != mi.parameters().getFirst().isUnmodified())
                .map(MethodInfo::name).sorted().collect(Collectors.joining(", "));
    }
}
