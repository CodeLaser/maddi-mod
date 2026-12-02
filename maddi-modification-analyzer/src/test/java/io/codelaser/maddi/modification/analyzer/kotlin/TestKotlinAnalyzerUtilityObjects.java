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

package io.codelaser.maddi.modification.analyzer.kotlin;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;

/**
 * CodeLaser/maddi-mod#78 on Kotlin {@code object}s: stateful, a {@code @Singleton}; stateless and only called, a
 * {@code @UtilityClass}; stateless but a value (it implements {@code Comparator}), a {@code @Singleton}. The shapes of
 * the Kotlin IDE demo.
 */
public class TestKotlinAnalyzerUtilityObjects extends CommonKotlinAnalyzerTest {

    @Language("kotlin")
    private static final String KOTLIN = """
            package k
            object Clock {
                private var ticks = 0L
                fun tick(): Long = ++ticks
            }
            object Checks {
                fun requirePositive(i: Int): Int {
                    require(i > 0) { "not positive: $i" }
                    return i
                }
                fun orDefault(s: String?, dflt: String): String = s ?: dflt
            }
            object ListTools {
                fun sortInPlace(list: MutableList<String>) { list.sort() }
                fun first(list: List<String>): String = list[0]
            }
            object ByLength : Comparator<String> {
                override fun compare(a: String, b: String): Int = a.length.compareTo(b.length)
            }
            class User {
                fun use(xs: MutableList<String>): Int {
                    xs.sortWith(ByLength)
                    ListTools.sortInPlace(xs)
                    return Checks.requirePositive(Clock.tick().toInt())
                }
            }
            """;

    @Language("kotlin")
    private static final String STRINGS = """
            package k
            fun String.reversed2(): String = StringBuilder(this).reverse().toString()
            fun String.isPalindrome(): Boolean = this == reversed2()
            fun String.twice(): String = this + this
            """;

    @Language("kotlin")
    private static final String MIXED = """
            package k
            fun String.twice2(): String = this + this
            fun count(xs: List<Int>): Int = xs.size
            """;

    @Test
    public void fileFacades() {
        Analyzed a = analyze(List.of("Strings.kt", STRINGS, "Mixed.kt", MIXED), List.of());
        String result = a.kotlinTypes().stream().filter(t -> t.packageName().equals("k"))
                .map(t -> t.simpleName() + "=" + verdict(t)).sorted()
                .collect(Collectors.joining("\n", "", "\n"));
        assertEquals("""
                MixedKt=UtilityClass
                StringsKt=ExtensionClass(of=String)
                """, result);
    }

    @Test
    public void objects() {
        Analyzed a = analyze(List.of("X.kt", KOTLIN), List.of());
        String result = a.kotlinTypes().stream().filter(t -> t.packageName().equals("k"))
                .map(t -> t.simpleName() + "=" + verdict(t)).sorted()
                .collect(Collectors.joining("\n", "", "\n"));
        assertEquals("""
                ByLength=Singleton
                Checks=UtilityClass
                Clock=Singleton
                ListTools=UtilityClass
                User=-
                """, result);
    }

    private static String verdict(TypeInfo t) {
        Set<TypeInfo> of = t.analysis().getOrDefault(PropertyImpl.EXTENSION_CLASS, ValueImpl.SetOfTypeInfoImpl.EMPTY)
                .typeInfoSet();
        if (!of.isEmpty()) return "ExtensionClass(of=" + of.iterator().next().simpleName() + ")";
        if (t.analysis().getOrDefault(PropertyImpl.UTILITY_CLASS, ValueImpl.BoolImpl.FALSE).isTrue()) {
            return "UtilityClass";
        }
        if (t.analysis().getOrDefault(PropertyImpl.SINGLETON, ValueImpl.BoolImpl.FALSE).isTrue()) return "Singleton";
        return "-";
    }
}
