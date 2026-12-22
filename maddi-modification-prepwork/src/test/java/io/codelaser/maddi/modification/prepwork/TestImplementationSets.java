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

package io.codelaser.maddi.modification.prepwork;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;

/**
 * CodeLaser/maddi-mod#293: the implementations of a method are complete, and iterated in the same order, whatever the
 * order in which the types that hold them are prepped.
 */
public class TestImplementationSets extends CommonTest {

    private static List<TypeInfo> types(CommonTest test, String pkg, int count) {
        List<TypeInfo> types = new ArrayList<>();
        types.add(test.javaInspector.parse(pkg + ".I", "package " + pkg + ";\npublic interface I { int m(); }\n"));
        for (int i = 0; i < count; i++) {
            types.add(test.javaInspector.parse(pkg + ".X" + i, "package " + pkg + ";\nclass X" + i
                    + " implements I { public int m() { return " + i + "; } }\n"));
        }
        return types;
    }

    private void prep(Collection<TypeInfo> types, boolean parallel) {
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build())
                .doPrimaryTypesReturnComputeCallGraph(new LinkedHashSet<>(types), List.of(), _ -> false, parallel);
    }

    private static List<String> implementations(TypeInfo type) {
        List<String> names = new ArrayList<>();
        MethodInfo m = type.findUniqueMethod("m", 0);
        m.analysis().getOrDefault(PropertyImpl.IMPLEMENTATIONS, ValueImpl.SetOfMethodInfoImpl.EMPTY).methodInfoSet()
                .forEach(mi -> names.add(mi.typeInfo().simpleName()));
        return names;
    }

    @DisplayName("the order of the types does not decide the order of the implementations")
    @Test
    public void order() {
        List<TypeInfo> types = types(this, "a.b", 12); // 12 in 16 buckets: some share one
        prep(types, false);
        List<String> first = implementations(types.getFirst());
        assertEquals(12, first.size());
        // the types are kept, so the second prep only enters their methods again, in the opposite order
        prep(types.reversed(), false);
        assertEquals(first, implementations(types.getFirst()));
    }

    @DisplayName("a parallel prep loses no implementation")
    @Test
    public void complete() {
        for (int round = 0; round < 5; round++) {
            List<TypeInfo> types = types(this, "a.r" + round, 400);
            prep(types, true);
            assertEquals(400, implementations(types.getFirst()).size(), "round " + round);
        }
    }
}
