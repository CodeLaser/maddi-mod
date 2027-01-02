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
 * CodeLaser/maddi-mod#190: a concrete class that is a list and implements an interface with setters. Its char and String
 * fields were reported modified; assigning them modifies the object, not what they hold.
 */
public class TestSettersOfConcreteList extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            class X {
                interface IF { char getFencedChar(); void setFencedChar(char value); String getInfo(); void setInfo(String value); }
                static class CC extends AbstractList<String> implements IF {
                    private char fencedChar;
                    private String info;
                    public char getFencedChar() { return fencedChar; }
                    public void setFencedChar(char value) { fencedChar = value; }
                    public String getInfo() { return info; }
                    public void setInfo(String value) { info = value; }
                    @Override public String get(int index) { throw new IndexOutOfBoundsException(); }
                    @Override public int size() { return 0; }
                }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                .setModificationViaReachability(true).build()).analyze(ao);
        TypeInfo CC = X.findSubType("CC");
        assertEquals("fencedChar unmodified, info unmodified", CC.fields().stream()
                .map(f -> f.name() + (f.isUnmodified() ? " unmodified" : " modified")).collect(Collectors.joining(", ")));
        assertEquals("setFencedChar, setInfo", CC.methods().stream().filter(m -> !m.isNonModifying())
                .map(m -> m.name()).sorted().collect(Collectors.joining(", ")));
    }
}
