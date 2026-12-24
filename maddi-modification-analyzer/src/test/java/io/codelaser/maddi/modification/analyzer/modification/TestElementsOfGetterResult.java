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
 * A stream's elements are handed to a function that modifies them, and the stream's source is itself a call's result:
 * a getter's ('c.items().stream()') or an element ('c.items().get(i).stream()'). Both the field and the parameter are
 * modified, as with the source in a local variable. The reachability pass went down the chain through 'stream()' and
 * 'filter()' and stopped at the getter, whose result is the container rather than a view of its content
 * (ShadowModificationPass.elementSources, gate NOCALLRESULTELEMENTSOURCE).
 */
public class TestElementsOfGetterResult extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.List;
            public class NAME {
                record Holder(List<List<StringBuilder>> items) { }
                static class Use {
                    static void use(Holder c, int i) { BODY }
                }
            }
            """;

    @Test
    public void modified() {
        test("Direct", true, "c.items().stream().forEach(l -> l.clear());");
        test("Filter", true, "c.items().stream().filter(l -> l != null).forEach(l -> l.clear());");
        test("Element", true, "c.items().get(i).stream().forEach(sb -> sb.setLength(0));");
        // these two were right before
        test("Local", true, "var r = c.items(); r.stream().forEach(l -> l.clear());");
        test("NoStream", true, "c.items().forEach(l -> l.clear());");
    }

    @Test
    public void unmodified() {
        test("ReadOnly", false, "c.items().stream().forEach(l -> l.size());");
        test("Fresh", false, "List.of(new StringBuilder(c.items().toString())).stream().forEach(sb -> sb.setLength(0));");
    }

    private void test(String name, boolean modified, String body) {
        TypeInfo X = javaInspector.parse("a.b." + name, INPUT.replace("NAME", name).replace("BODY", body));
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(20)
                .setModificationViaReachability(true).build()).analyze(ao);
        boolean parameter = X.findSubType("Use").findUniqueMethod("use", 2).parameters().getFirst().isModified();
        boolean field = X.findSubType("Holder").getFieldByName("items", true).isModified();
        assertEquals("parameter " + modified + ", field " + modified, "parameter " + parameter + ", field " + field, body);
    }
}
