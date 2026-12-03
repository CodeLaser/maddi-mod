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

package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A local holding an array element whose array is a call result, {@code Token last = path.tokens()[n]}, then a call
 * on a field of that local. The element's DependentVariable has no array variable ({@code arrayVariable()} is null),
 * Util.primary returned null for it, and the link computation threw NullPointerException (Objects.requireNonNull in
 * LinksImpl's constructor).
 */
public class TestPrimaryOfElementOfCallResult extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.Iterator;
            import java.util.List;
            class X {
                static class Token {
                    private final List<Long> ids = new ArrayList<>();
                    List<Long> getIds() { return ids; }
                }
                interface Path { Token[] tokens(); }

                static void iterateLast(Path path) {
                    Token last = path.tokens()[path.tokens().length - 1];
                    Iterator<Long> it = last.getIds().iterator();
                    it.next();
                }

                static void iterateLastField(Path path) {
                    Token last = path.tokens()[path.tokens().length - 1];
                    Iterator<Long> it = last.ids.iterator();
                    it.next();
                }
            }
            """;

    @Test
    public void linkingDoesNotThrow() {
        TypeInfo x = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(x);
        LinkComputerImpl lc = new LinkComputerImpl(javaInspector);
        List<String> failures = new ArrayList<>();
        for (MethodInfo mi : x.recursiveSubTypeStream().flatMap(TypeInfo::methodStream).toList()) {
            try {
                lc.doMethod(mi);
            } catch (RuntimeException | AssertionError e) {
                StackTraceElement top = e.getStackTrace().length == 0 ? null : e.getStackTrace()[0];
                failures.add(mi.name() + ": " + e + " at " + top);
            }
        }
        assertTrue(failures.isEmpty(), "methods of a.b.X whose linking threw:\n" + String.join("\n", failures));
    }
}
