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

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Map;

/**
 * CodeLaser/maddi-mod#156: an indexed getter of a List hands out an element, and is graded by the list's element
 * type, as an indexed getter of an array is by its component type. Before, it was graded by the List itself, so it
 * was always {@code @Dependent}.
 */
public class TestListElementGetter extends BookTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            public class X {
                static class Strings {
                    private final List<String> list = new ArrayList<>();
                    private final String[] array = new String[3];
                    public String get(int i) { return list.get(i); }
                    public String getFromArray(int i) { return array[i]; }
                    public void add(String s) { list.add(s); }
                }
                static class Builders {
                    private final List<StringBuilder> list = new ArrayList<>();
                    public StringBuilder get(int i) { return list.get(i); }
                    public void add(StringBuilder sb) { list.add(sb); }
                }
                static class Generic<T> {
                    private final ArrayList<T> list = new ArrayList<>();
                    public T get(int i) { return list.get(i); }
                    public void add(T t) { list.add(t); }
                }
                static class StringList extends ArrayList<String> { }
                static class Sub {
                    private final StringList list = new StringList();
                    public String get(int i) { return list.get(i); }
                }
            }
            """;

    @Test
    public void test() throws IOException {
        Map<String, String> actual = verdicts("a.b.X", INPUT);
        assertVerdicts(actual,
                "Strings.get() = @NotModified @Independent",
                "Strings.getFromArray() = @NotModified @Independent",
                "Builders.get() = @NotModified !@Independent !@Independent(hc=true)",
                "Generic.get() = @NotModified @Independent(hc=true)",
                "Sub.get() = @NotModified @Independent");
    }
}
