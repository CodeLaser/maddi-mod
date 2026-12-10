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
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * {@code @IgnoreModifications} on a field tells the analysis that writes to that field do not count as modifications
 * (definitions.md, "Static side effects"). The typical use is a cache filled lazily: the class stays non-modifying
 * from the outside.
 * <p>
 * The bug, in both modes (with and without modification reachability), until a disclaimed field stopped the
 * modification from reaching its scopes (Util.modifiedVariableAndScopes, gate NODISCLAIMEDSCOPES): on an array field, an element write {@code cache[i] = info} still
 * makes the method modifying ({@code ArrayCache.lookup}, and its caller {@code ArrayCache.year}, both read {@code M}).
 * In the default mode the callers {@code ArrayCache.year} and {@code PlainArray.year} also read {@code NM}, the
 * latter wrongly, until the bug of TestModifyingCallFieldAccess was fixed. That fix made {@code MethodAnnotated.year}
 * read {@code M}: the summary of a disclaimed callee still carried its {@code this.cache} to the caller
 * (MethodModification, gate NOCALLEEDISCLAIMER).
 * The same for a modifying call on a disclaimed list field ({@code ListCache.lookup}, {@code seen.add(i)}).
 * On a plain field the annotation works ({@code ScalarCache.hash} is non-modifying). Without the annotation the array
 * write is rightly a modification ({@code PlainArray.lookup}).
 * <p>
 * The work-around, {@code @IgnoreModifications} on the method that fills the cache ({@code MethodAnnotated.lookup}),
 * leaves that method modifying but makes its caller non-modifying ({@code MethodAnnotated.year}).
 * <p>
 * Found in joda-time 2.15.0: {@code BasicChronology.iYearInfoCache} and {@code CachedDateTimeZone.iInfoCache} are
 * such caches. Through {@code getYearInfo}, every date-field getter ({@code LocalDate.getYear} and the like) is
 * computed modifying.
 */
public class TestIgnoreModificationsArrayField extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import io.codelaser.maddi.annotation.rare.IgnoreModifications;
            public class X {
                static final class Info { final int year; Info(int y) { year = y; } }
                static final class ArrayCache {
                    @IgnoreModifications private final Info[] cache = new Info[16];
                    Info lookup(int y) {
                        Info i = cache[y & 15];
                        if (i == null || i.year != y) { i = new Info(y); cache[y & 15] = i; }
                        return i;
                    }
                    int year(int y) { return lookup(y).year; }
                }
                static final class PlainArray {
                    private final Info[] cache = new Info[16];
                    Info lookup(int y) {
                        Info i = cache[y & 15];
                        if (i == null || i.year != y) { i = new Info(y); cache[y & 15] = i; }
                        return i;
                    }
                    int year(int y) { return lookup(y).year; }
                }
                static final class MethodAnnotated {
                    private final Info[] cache = new Info[16];
                    @IgnoreModifications Info lookup(int y) {
                        Info i = cache[y & 15];
                        if (i == null || i.year != y) { i = new Info(y); cache[y & 15] = i; }
                        return i;
                    }
                    int year(int y) { return lookup(y).year; }
                }
                static final class ListCache {
                    @IgnoreModifications private final java.util.List<Info> seen = new java.util.ArrayList<>();
                    Info lookup(int y) { Info i = new Info(y); seen.add(i); return i; }
                }
                static final class ScalarCache {
                    @IgnoreModifications private int hash;
                    int hash(int y) { if (hash == 0) hash = y; return hash; }
                }
            }
            """;

    @Test
    public void defaultMode() {
        run(false);
    }

    @Test
    public void modificationReachability() {
        run(true);
    }

    private void run(boolean modificationViaReachability) {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(modificationViaReachability).build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String[] tm : new String[][]{{"ArrayCache", "lookup"}, {"ArrayCache", "year"}, {"PlainArray", "lookup"},
                {"PlainArray", "year"}, {"MethodAnnotated", "lookup"}, {"MethodAnnotated", "year"},
                {"ScalarCache", "hash"}, {"ListCache", "lookup"}}) {
            boolean nm = X.findSubType(tm[0]).findUniqueMethod(tm[1], 1).isNonModifying();
            sb.append(tm[0]).append('.').append(tm[1]).append('=').append(nm ? "NM" : "M").append(' ');
        }
        // what the definitions say: ArrayCache's two methods and ScalarCache.hash are non-modifying (NM), because
        // their only write is to an @IgnoreModifications field; PlainArray's are modifying (M).
        // MethodAnnotated.lookup stays M: the method-level annotation spares its callers, not the method itself.
        // Today the analysis computes ArrayCache.lookup=M ArrayCache.year=M: the bug.
        assertEquals("ArrayCache.lookup=NM ArrayCache.year=NM PlainArray.lookup=M PlainArray.year=M "
                     + "MethodAnnotated.lookup=M MethodAnnotated.year=NM ScalarCache.hash=NM "
                     + "ListCache.lookup=NM ", sb.toString(),
                "per method, NonModifying or Modifying. Expected: what the source code does. Actual: what the analysis computes, modReach=" + modificationViaReachability);
    }
}
