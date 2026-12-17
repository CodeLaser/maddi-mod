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
package io.codelaser.maddi.modification.analyzer.idgraph;

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.expression.ConstructorCall;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;

/**
 * Guava's Iterators.partitionImpl: {@code array[count] = iterator.next()} in a loop, the array returned as a list. The
 * slot is an element of the array and has the iterator's element; as two vertices (REPNAMES, #175) the list lost the
 * iterator's elements, with nullability on only.
 */
public class TestFilledSlotIsOneVertex {

    @Test
    public void test() throws Exception {
        next(false);
    }

    @Test
    public void withNullability() throws Exception {
        next(true);
    }

    private static void next(boolean nullability) throws Exception {
        TypeInfo x = Inputs.analyze("PARTITION", nullability, () -> { });
        MethodInfo[] next = new MethodInfo[1];
        x.findUniqueMethod("partition", 3).methodBody().visit(e -> {
            if (e instanceof ConstructorCall cc && cc.anonymousClass() != null) {
                next[0] = cc.anonymousClass().findUniqueMethod("next", 0);
            }
            return true;
        });
        Value.Independent independent = next[0].analysis()
                .getOrDefault(PropertyImpl.INDEPENDENT_METHOD, ValueImpl.IndependentImpl.DEPENDENT);
        assertTrue(independent.isIndependentHc(), "next() hands out the iterator's elements: " + independent);
    }
}
