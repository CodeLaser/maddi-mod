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

package io.codelaser.maddi.modification.prepwork.objectcreation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.inspection.api.integration.JavaInspector;
import io.codelaser.maddi.modification.prepwork.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.VariableData;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;

public class TestTrack1 extends CommonTest {

    @Language("java")
    private static final String INPUT1 = """
            package a.b;
            import org.slf4j.Logger;
            import org.slf4j.LoggerFactory;
            import java.util.ArrayList;
            import java.util.LinkedList;
            import java.util.List;
            public class X<T> {
                private static final Logger LOGGER = LoggerFactory.getLogger(X.class);
                public List<T> makeList() {
                    return new LinkedList<>();
                }
                public List<T> makeList2() {
                    List<T> list = new LinkedList<>();
                    LOGGER.info("List {}", list);
                    return list;
                }
                public List<T> makeList3(boolean b) {
                    if(b) {
                        List<T> list = new LinkedList<>();
                        LOGGER.info("List {}", list);
                        return list;
                    }
                    return null;
                }
                public List<T> makeList4(boolean b) {
                    if(b) {
                        List<T> list = new LinkedList<>();
                        LOGGER.info("List {}", list);
                        return list;
                    }
                    return new ArrayList<>();
                }
            }
            """;

    @DisplayName("basics")
    @Test
    public void test1() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT1, new JavaInspector.ParseOptions.Builder()
                .setIgnoreModule(true).build());
        PrepAnalyzer analyzer = new PrepAnalyzer(runtime,
                new PrepAnalyzer.Options.Builder().setTrackObjectCreations(true).build());
        {
            MethodInfo makeList = X.findUniqueMethod("makeList", 0);
            analyzer.doMethod(makeList);
            VariableData vdMethod = VariableDataImpl.of(makeList);
            assertNotNull(vdMethod);
            // both parsers now infer the diamond type argument (openjdk via the resolved new-expression type)
            // the full name ends in the origin, the primary type of the 'new' (#182; NOOCORIGIN drops it)
            String expect = "a.b.X.makeList(), oc:10-16:java.util.LinkedList<T>@a.b.X";
            assertEquals(expect, vdMethod.knownVariableNamesToString());
        }
        {
            MethodInfo makeList = X.findUniqueMethod("makeList4", 1);
            analyzer.doMethod(makeList);
            VariableData vdMethod = VariableDataImpl.of(makeList);
            assertNotNull(vdMethod);
            String expect = """
                    a.b.X.LOGGER, a.b.X.makeList4(boolean), a.b.X.makeList4(boolean):0:b, \
                    oc:27-28:java.util.LinkedList<T>@a.b.X, oc:31-16:java.util.ArrayList<T>@a.b.X\
                    """;
            assertEquals(expect, vdMethod.knownVariableNamesToString());
        }
    }
}
