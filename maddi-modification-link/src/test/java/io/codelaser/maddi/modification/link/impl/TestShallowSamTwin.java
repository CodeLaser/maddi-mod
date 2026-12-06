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

package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.info.TypeParameter;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;

/**
 * The same class twice on a class path. In maddi's own tree, IntelliJ's util-8.jar carries
 * kotlin.jvm.functions.Function0 as the stdlib does, and the stdlib's TypeInfo came out with no methods and the
 * util-8 copy's {@code invoke()} as its single abstract method. Linking {@code synchronized(Object, Function0)}
 * shallowly then asked for the SAM's type in the functional type's hierarchy, got null, and
 * ParameterizedTypeImpl.expandSToU threw. Here the twin is built by hand: a member-less {@code F} whose SAM is the
 * real {@code F.get()}. Its type parameter is translated by position (NOSAMTWIN), so the result of {@code call}
 * still comes out of {@code f}.
 */
public class TestShallowSamTwin extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            public class X {
                interface F<R> { R get(); }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        TypeInfo f = X.findSubType("F");
        MethodInfo get = f.findUniqueMethod("get", 0);

        // the twin: same name, own type parameter, no methods, the other copy's SAM
        TypeInfo twin = runtime.newTypeInfo(X, "F");
        TypeParameter r = runtime.newTypeParameter(0, "R", twin);
        r.builder().setTypeBounds(List.of()).commit();
        twin.builder().setTypeNature(runtime.typeNatureInterface())
                .setParentClass(runtime.objectParameterizedType())
                .setAccess(runtime.accessPublic())
                .addOrSetTypeParameter(r)
                .setSingleAbstractMethod(get)
                .commit();

        // interface User { <T> T call(F<T> f); }, with F the twin
        TypeInfo user = runtime.newTypeInfo(X, "User");
        MethodInfo call = runtime.newMethod(user, "call", runtime.methodTypeAbstractMethod());
        TypeParameter t = runtime.newTypeParameter(0, "T", call);
        t.builder().setTypeBounds(List.of()).commit();
        ParameterizedType tType = runtime.newParameterizedType(t, 0, null);
        call.builder().addTypeParameter(t)
                .setSource(runtime.noSource())
                .setAccess(runtime.accessPublic())
                .setReturnType(tType);
        call.builder().addParameter("f", runtime.newParameterizedType(twin, List.of(tType))).builder()
                .setVarArgs(false).commit();
        call.builder().commit();
        user.builder().setTypeNature(runtime.typeNatureInterface())
                .setParentClass(runtime.objectParameterizedType())
                .setAccess(runtime.accessPublic())
                .addMethod(call)
                .setSingleAbstractMethod(call)
                .commit();

        LinkComputer linkComputer = new LinkComputerImpl(javaInspector, LinkComputer.Options.FORCE_SHALLOW);
        assertEquals("[-] --> call←Λ0:f*", linkComputer.doMethod(call).toString());
    }
}
