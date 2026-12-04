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

package io.codelaser.maddi.modification.analyzer.ownership;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.util.List;
import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * CodeLaser/maddi-mod#203: every reason a field is not owned, not only the first. A field with several obstacles
 * lists them all; the verdicts and the first reason do not change.
 */
public class TestAllOwnershipReasons extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;

            public class X {
                static class Many {
                    List<String> list = new ArrayList<>();
                    void set(List<String> l) { list = l; }
                    List<String> get() { return list; }
                }
                static class One {
                    private final List<String> list = new ArrayList<>();
                    List<String> get() { return list; }
                }
                static class Owned {
                    private final List<String> list = new ArrayList<>();
                    int size() { return list.size(); }
                }
            }
            """;

    @DisplayName("every reason a field is not owned, in the order of the rules, the first one first")
    @Test
    public void test() throws IOException {
        AnalyzerBundle bundle = buildAnalyzerBundle();
        TypeInfo x = bundle.javaInspector().parse("a.b.X", INPUT);
        List<Info> analysisOrder = bundle.prepAnalyzer().doPrimaryType(x);
        new IteratingAnalyzerImpl(bundle.javaInspector(), new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(true).setTrackObjectCreations(true).build())
                .analyze(analysisOrder);

        OwnershipPass.Report first = new OwnershipPass(false).go(analysisOrder);
        OwnershipPass.Report all = new OwnershipPass(false, true).go(analysisOrder);
        assertTrue(first.notOwnedAll().isEmpty(), "only when asked for");
        assertEquals(first.owned(), all.owned(), "the verdicts do not change");
        assertEquals(first.notOwnedWhy(), all.notOwnedWhy(), "nor does the first reason");

        FieldInfo many = x.findSubType("Many").getFieldByName("list", true);
        FieldInfo one = x.findSubType("One").getFieldByName("list", true);
        FieldInfo owned = x.findSubType("Owned").getFieldByName("list", true);
        assertEquals(OwnershipPass.Owned.OWNED, all.owned().get(owned));
        assertNull(all.notOwnedAll().get(owned));

        assertEquals("NOT_PRIVATE[list]", kinds(List.of(first.notOwnedWhy().get(many))));
        assertEquals("NOT_PRIVATE[list] ASSIGNED_FROM_PARAMETER[list,set,l] RETURNED[list,get]",
                kinds(all.notOwnedAll().get(many)));
        assertSame(all.notOwnedWhy().get(many), all.notOwnedAll().get(many).getFirst());
        assertEquals("RETURNED[list,get]", kinds(all.notOwnedAll().get(one)), "one reason is one reason");
    }

    private static String kinds(List<OwnershipPass.Reason> reasons) {
        return reasons.stream().map(r -> r.kind() + r.elements().stream().map(TestAllOwnershipReasons::name)
                .collect(Collectors.joining(",", "[", "]"))).collect(Collectors.joining(" "));
    }

    private static String name(Info info) {
        return info instanceof MethodInfo m ? m.name() : info.simpleName();
    }
}
