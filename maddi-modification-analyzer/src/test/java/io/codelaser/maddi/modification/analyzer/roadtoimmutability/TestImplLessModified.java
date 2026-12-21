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

package io.codelaser.maddi.modification.analyzer.roadtoimmutability;

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

import java.io.IOException;
import java.util.Map;

/**
 * CodeLaser/maddi-mod#168, the book's §030: an abstract method without an implementation is modifying in an open world
 * ({@code Configuration.implLessModified}), unless no implementation can be added: an effectively private or a sealed type. On by default
 * ({@code NOIMPLLESSMODIFIED} opts out). In a
 * closed world it never runs, and modifies nothing.
 */
public class TestImplLessModified extends BookTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import io.codelaser.maddi.annotation.NotModified;
            import java.util.List;
            public class X {
                interface Open { void increment(); void add(List<String> list); }
                private interface Hidden { void increment(); void add(List<String> list); }
                interface Contracted { @NotModified void increment(); void add(@NotModified List<String> list); }
                interface Immutables { void set(String s, int i); }
                sealed interface Sealed permits Only { void increment(); void add(List<String> list); }
                static final class Only implements Sealed {
                    public void increment() { }
                    public void add(List<String> list) { }
                }
                sealed interface SealedNone permits Base { void touch(List<String> list); }
                static abstract non-sealed class Base implements SealedNone { }
            }
            """;

    @Test
    public void openWorld() throws IOException {
        Map<String, String> actual = verdicts("a.b.X", INPUT, false, true);
        assertVerdicts(actual,
                "Open.increment() = @Modified",
                "Open.add(list) = @Modified",
                "Hidden.increment() = @NotModified",
                "Hidden.add(list) = @NotModified",
                "Contracted.increment() = @NotModified",
                "Contracted.add(list) = @NotModified",
                "Immutables.set(s) = @NotModified",
                "Immutables.set(i) = @NotModified",
                "Sealed.increment() = @NotModified",
                "Sealed.add(list) = @NotModified",
                "SealedNone.touch(list) = @Modified");
    }

    @Test
    public void defaultIsOn() {
        assertTrue(new IteratingAnalyzerImpl.ConfigurationBuilder().build().implLessModified()
                   || System.getenv("NOIMPLLESSMODIFIED") != null);
    }

    @Test
    public void closedWorld() throws IOException {
        Map<String, String> actual = verdicts("a.b.X", INPUT, true, true);
        assertVerdicts(actual,
                "Open.increment() = @NotModified",
                "Open.add(list) = @NotModified",
                "Hidden.increment() = @NotModified");
    }
}
