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

package io.codelaser.maddi.modification.common.defaults;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.analysis.Property;
import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.type.NullableState;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.inspection.api.integration.JavaInspector;
import io.codelaser.maddi.inspection.resource.SourceSetImpl;
import io.codelaser.maddi.modification.common.CommonTest;

/**
 * CodeLaser/maddi-mod#48 A1: {@code @Nullable(onlyIfNull = ..)} on a method becomes
 * {@link PropertyImpl#NULLABLE_ONLY_IF_NULL} next to the nullable return.
 */
public class TestNullableOnlyIfNull {

    private JavaInspector javaInspector;
    private ContractReader contractReader;

    @BeforeEach
    public void beforeEach() throws IOException {
        javaInspector = CommonTest.javaInspectorFactory().withSources(SourceSetImpl.testProtocolSourceSet());
        contractReader = new ContractReader(javaInspector.runtime());
    }

    @Test
    public void test() {
        TypeInfo x = javaInspector.parse(Map.of("a.X", """
                        package a;
                        import io.codelaser.maddi.annotation.Nullable;
                        import java.util.Collection;
                        public class X {
                            @Nullable(onlyIfNull = 0)
                            public static String join(Collection<?> c, String sep) { return null; }
                            @Nullable(onlyIfNull = {0, 1})
                            public static String either(String a, String b) { return null; }
                            @Nullable
                            public static String plain(String a) { return null; }
                            @Nullable(onlyIfNull = 3)
                            public static String outOfRange(String a) { return null; }
                        }
                        """), new JavaInspector.ParseOptions.Builder().setFailFast(true).setIgnoreModule(true).build())
                .parseResult().findType("a.X");
        assertEquals(Set.of("0"), onlyIfNull(x.findUniqueMethod("join", 2)));
        assertEquals(Set.of("0", "1"), onlyIfNull(x.findUniqueMethod("either", 2)));
        assertNull(onlyIfNull(x.findUniqueMethod("plain", 1)));
        assertNull(onlyIfNull(x.findUniqueMethod("outOfRange", 1)), "an index past the parameters is ignored");
        Map<Property, Value> join = contractReader.contracts(x.findUniqueMethod("join", 2));
        assertEquals(NullableState.NULLABLE,
                ((Value.Nullability) join.get(PropertyImpl.NULLABILITY_METHOD)).state());
    }

    private Set<String> onlyIfNull(MethodInfo mi) {
        Value v = contractReader.contracts(mi).get(PropertyImpl.NULLABLE_ONLY_IF_NULL);
        return v == null ? null : ((Value.SetOfStrings) v).set();
    }
}
