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



import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

public class TestArraySlotWriteLeavesElements extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package a.b;
            public class X {
                static class Conn { int n; void set() { n++; } }
                static void setAll(Conn[] cs) { for (Conn c : cs) c.set(); }
                static void setFirst(Conn[] cs) { cs[0].set(); }
                static void fieldFirst(Conn[] cs) { cs[0].n = 3; }
                static void fieldLoop(Conn[] cs) { for (Conn c : cs) c.n++; }
                static void fillNull(Conn[] cs) { cs[0] = null; }
                static void mixed(Conn[] cs) { cs[0].set(); cs[1] = null; }
                static void mixed2(Conn[] cs) { cs[1] = null; cs[0].n = 2; }
                static void nested(Conn[] cs) { fillNull(cs); }
                static void nested2(Conn[] cs) { setAll(cs); }
                static void swap(Conn[] cs) { Conn t = cs[0]; cs[0] = cs[1]; cs[1] = t; }
                static void local(Conn[] cs) { Conn t = cs[0]; t.set(); }
                static void viaFill(Conn c) { Conn[] a = {c}; fillNull(a); }
                static void viaSwap(Conn c) { Conn[] a = {c, c}; swap(a); }
                static void viaNested(Conn c) { Conn[] a = {c}; nested(a); }
                static void viaNested2(Conn c) { Conn[] a = {c}; nested2(a); }
                static void viaField(Conn c) { Conn[] a = {c}; fieldFirst(a); }
                static void viaFieldLoop(Conn c) { Conn[] a = {c}; fieldLoop(a); }
                static void viaMixed(Conn c) { Conn[] a = {c}; mixed(a); }
                static void viaMixed2(Conn c) { Conn[] a = {c}; mixed2(a); }
                static void viaLocal(Conn c) { Conn[] a = {c}; local(a); }
                static void intoParam(Conn c, Conn[] a) { a[0] = c; fillNull(a); }
            }
            """;

    /*
     #234, ruling (b) (Bart, 2026-12-13): assigning to a slot modifies the array, not the object that was in it. The
     engine's half (WriteLinksAndModification.modifiesArrayContent; the reachability pass has its own, off here): a
     callee modifies what the caller put into the array only when it modifies an object in a slot, itself or through
     a callee it hands the array on to. Gate NOARRAYCONTENTONLY: any callee with a body that modifies the array.
     */
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(false).build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String name : new String[]{"viaFill", "viaSwap", "viaNested", "viaNested2", "viaField", "viaFieldLoop",
                "viaMixed", "viaMixed2", "viaLocal", "intoParam"}) {
            MethodInfo m = X.methods().stream().filter(mi -> mi.name().equals(name)).findFirst().orElseThrow();
            sb.append(name).append('=').append(m.parameters().getFirst().isUnmodified() ? "U" : "M").append(' ');
        }
        // slots only: fillNull, swap, and nested, which hands the array to fillNull
        String slots = System.getenv("NOARRAYCONTENTONLY") == null ? "U" : "M";
        assertEquals("viaFill=" + slots + " viaSwap=" + slots + " viaNested=" + slots + " viaNested2=M viaField=M "
                     + "viaFieldLoop=M viaMixed=M viaMixed2=M viaLocal=M intoParam=" + slots + " ", sb.toString());
        // the arrays themselves are modified either way
        for (String name : new String[]{"fillNull", "swap", "nested", "setAll", "fieldFirst"}) {
            assertFalse(X.findUniqueMethod(name, 1).parameters().getFirst().isUnmodified(), name);
        }
    }
}
