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

package io.codelaser.maddi.modification.analyzer.field;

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
 * A final field whose initializer creates an array of an immutable element type holds an object that can change: its
 * cells. The reachability pass looked at the type that is constructed, 'int' for 'new int[128]', and upgraded the field
 * to unmodified, whatever wrote to it. Seen in the C# corpus markdig, CompactPrefixTree._asciiRootMap.
 */
public class TestFinalArrayFieldModified extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            class X {
                private final int[] written = new int[128];
                private final String[] strings = new String[4];
                private final int[][] nested = new int[4][4];
                private final int[] read = new int[128];
                private final int[] none = new int[0];
                void add(int i, String s) { written[i] = i; strings[i] = s; nested[i][i] = i; }
                int get(int i) { return written[i] + read[i] + none.length + strings[i].length() + nested[i][i]; }
            }
            """;

    private String fields(boolean reachability) {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                .setModificationViaReachability(reachability).build()).analyze(ao);
        return X.fields().stream().map(f -> f.name() + "=" + (f.isUnmodified() ? "U" : "M"))
                .collect(Collectors.joining(" "));
    }

    private static final String EXPECTED = "written=M strings=M nested=M read=U none=U";

    @Test
    public void reachability() {
        assertEquals(EXPECTED, fields(true));
    }

    @Test
    public void fixpoint() {
        assertEquals(EXPECTED, fields(false));
    }
}
