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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/**
 * A summary exports no path that reads a field on a scope that can never hold the field's type
 * (LinkComputerImpl.readsAnImpossibleField, gate KEEPIMPOSSIBLEFIELDS). The shape of guava's TypeToken: a callee
 * casts its 'Ty' and reads 'raw'; a caller hands it a final 'Cls', and the translation spells 'c.raw', re-owning
 * 'raw' to Cls. On guava, 89% of TypeToken.getSubtype's links were such paths (2026-12-01).
 */
public class TestImpossibleFieldPaths extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            class T {
                interface Ty { }
                static final class Cls implements Ty { }
                static final class ParamTy implements Ty {
                    final Ty owner; final Cls raw;
                    ParamTy(Ty owner, Cls raw) { this.owner = owner; this.raw = raw; }
                }
                static class Holder { Ty held; }
                static Cls rawOf(Ty t) { return ((ParamTy) t).raw; }
                static Ty ownerOf(Ty t) { return ((ParamTy) t).owner; }
                static Cls viaClass(Cls c) { return rawOf(c); }
                static Cls viaInterface(Ty t) { return rawOf(t); }
                static Ty viaHolder(Holder h) { return ownerOf(h.held); }
                static Cls viaClassChained(Cls c) { return viaInterface(c); }
                static class Open implements Ty { }
                static Cls viaOpen(Open o) { return rawOf(o); }
                static class Base { }
                static class Derived extends Base { Cls extra; }
                static Cls extraOf(Object o) { return ((Derived) o).extra; }
                static Cls viaBase(Base b) { return extraOf(b); }
            }
            """;

    @Test
    public void test() {
        TypeInfo T = javaInspector.parse("a.b.T", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(T);
        LinkComputer tlc = new LinkComputerImpl(javaInspector, LinkComputer.Options.PRODUCTION);
        tlc.doPrimaryType(T);
        // the callee's own path is possible: a Ty may be a ParamTy
        // a field read through the cast prints with it (#214, gate NOCASTPRINT)
        String raw = System.getenv("NOCASTPRINT") != null ? "0:t.raw" : "((ParamTy)0:t).raw";
        assertTrue(summary(T, "rawOf").contains(raw), summary(T, "rawOf"));
        // translated into the caller, the field is re-owned onto the scope's type, which does not declare it: no cast
        assertTrue(summary(T, "viaInterface").contains("0:t.raw"), summary(T, "viaInterface"));
        assertTrue(summary(T, "viaHolder").contains("0:h.held.owner"), summary(T, "viaHolder"));
        // an Open is not a ParamTy, and no subclass of Open is: both are classes, 'raw' is declared in the other
        assertFalse(summary(T, "viaOpen").contains("0:o.raw"), summary(T, "viaOpen"));
        // a subclass may be the class that declares the field
        assertTrue(summary(T, "viaBase").contains("0:b.extra"), summary(T, "viaBase"));
        // a Cls is final and declares no 'raw': 'c.raw' names no object, directly or through 'viaInterface',
        // whose 't.raw' is already re-owned to Ty
        assertFalse(summary(T, "viaClass").contains("0:c.raw"), summary(T, "viaClass"));
        assertFalse(summary(T, "viaClassChained").contains("0:c.raw"), summary(T, "viaClassChained"));
        assertFalse(LinkComputerImpl.KEEP_IMPOSSIBLE_FIELDS);
    }

    private static String summary(TypeInfo T, String name) {
        MethodInfo m = T.methods().stream().filter(mi -> mi.name().equals(name)).findFirst().orElseThrow();
        return String.valueOf(m.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                MethodLinkedVariablesImpl.class));
    }
}
