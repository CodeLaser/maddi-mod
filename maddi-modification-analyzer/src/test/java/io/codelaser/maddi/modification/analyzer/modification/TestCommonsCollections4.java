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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.List;

import org.apache.commons.collections4.CollectionUtils;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.element.SourceSet;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.inspection.resource.SourceSetImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.prepwork.io.LoadAnalysisResults;

/**
 * CodeLaser/maddi-mod#56: the side-loaded commons-collections4 hints (libs/commonscollections4). A collection or map
 * only tested for emptiness, or read through MapUtils' getters, is not modified; one CollectionUtils.addAll writes
 * into is. The hints are preloaded here as a consumer would ({@code --preload-analysis-results-dirs}).
 */
public class TestCommonsCollections4 extends CommonTest {

    // relative to this module's directory, the working directory of its tests
    private static final String SIDE_LOADED = "../../maddi/maddi-aapi-archive/src/main/resources/io/codelaser/maddi/"
                                              + "aapi/archive/analyzedPackageFiles/libs/commonscollections4";

    @Override
    protected List<SourceSet> extraClassPathParts() {
        return List.of(SourceSetImpl.sourceSetOf(CollectionUtils.class));
    }

    @BeforeEach
    public void preload() throws IOException {
        int loaded = new LoadAnalysisResults(runtime, runtime.stringTypeInfo().compilationUnit().sourceSet()).go(List.of(SIDE_LOADED));
        assertTrue(loaded > 0, "no commons-collections4 results loaded from " + SIDE_LOADED);
    }

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import org.apache.commons.collections4.CollectionUtils;
            import org.apache.commons.collections4.MapUtils;
            import java.util.List;
            import java.util.Map;
            class X {
                int guard(List<Integer> ids, int dflt) {
                    if (CollectionUtils.isEmpty(ids)) return dflt;
                    return ids.size();
                }
                boolean any(List<Integer> ids, List<Integer> others) {
                    return CollectionUtils.isNotEmpty(ids) && CollectionUtils.containsAny(ids, others);
                }
                String read(Map<String, Object> map, String key) {
                    return MapUtils.isNotEmpty(map) ? MapUtils.getString(map, key) : null;
                }
                void add(List<String> list, String s) {
                    CollectionUtils.addAll(list, new String[]{s});
                }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10)
                .setModificationViaReachability(true)
                .build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String m : List.of("guard", "any", "read", "add")) {
            var params = X.findUniqueMethod(m, 2).parameters();
            sb.append(m).append('=').append(params.get(0).isUnmodified() ? "U" : "M")
                    .append(params.get(1).isUnmodified() ? "U" : "M").append(' ');
        }
        assertEquals("guard=UU any=UU read=UU add=MU ", sb.toString());
    }
}
