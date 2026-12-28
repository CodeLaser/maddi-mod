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

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;

/*
 The group made for an array element and the element face of the array's group hold one object. Pairs of methods
 that differ only in which variable names the groups: their summaries must agree (CodeLaser/maddi-mod#175).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class TestRepElementIdentity extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            class C {
                static double[] swapSame(double[] in) {
                    double[] doubles = in;
                    double[] d = doubles;
                    double t = doubles[0];
                    doubles[0] = doubles[1];
                    doubles[1] = t;
                    return doubles;
                }
                static double[] swapOther(double[] in) {
                    double[] d = in;
                    double[] doubles = d;
                    double t = doubles[0];
                    doubles[0] = doubles[1];
                    doubles[1] = t;
                    return doubles;
                }
                static Object[] storeSame(Object[] in, Object x) {
                    Object[] a = in;
                    Object[] b = a;
                    a[0] = x;
                    Object y = a[0];
                    return new Object[]{y};
                }
                static Object[] storeOther(Object[] in, Object x) {
                    Object[] b = in;
                    Object[] a = b;
                    a[0] = x;
                    Object y = a[0];
                    return new Object[]{y};
                }
                static Object readSame(Object[] in, Object x) {
                    Object[] a = in;
                    Object[] b = a;
                    a[0] = x;
                    return a[0];
                }
                static Object readOther(Object[] in, Object x) {
                    Object[] b = in;
                    Object[] a = b;
                    a[0] = x;
                    return a[0];
                }
                static Object chainSame(Object[] in, Object x) {
                    Object[] a = in;
                    Object[] b = a;
                    a[0] = x;
                    return b[0];
                }
                static Object[] mutual(Object[] a, Object[] b) {
                    Object[] a2 = a;
                    Object[] b2 = b;
                    a[0] = b;
                    b[0] = a;
                    return a2;
                }
                static Object[] selfHolding(Object[] a) {
                    Object[] b = a;
                    b[0] = a;
                    Object[] c = (Object[]) b[0];
                    c[1] = c[0];
                    return c;
                }
                static Object alias(Object x) {
                    Object[] a = new Object[1];
                    a[0] = x;
                    Object[] b = a;
                    return b[0];
                }
                static Object aliasFirst(Object x) {
                    Object[] a = new Object[1];
                    Object[] b = a;
                    a[0] = x;
                    return b[0];
                }
                static Object aliasRewritten(Object x, Object y) {
                    Object[] a = new Object[1];
                    a[0] = x;
                    Object[] b = a;
                    b[0] = y;
                    return b[0];
                }
                static Object chainOther(Object[] in, Object x) {
                    Object[] b = in;
                    Object[] a = b;
                    a[0] = x;
                    return b[0];
                }
            }
            """;

    private Map<String, String> cache;

    private String mlv(String name) {
        if (cache == null) {
            TypeInfo c = javaInspector.parse("a.b.C", INPUT);
            new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(c);
            LinkComputerImpl lc = new LinkComputerImpl(javaInspector);
            cache = new HashMap<>();
            c.recursiveSubTypeStream().flatMap(TypeInfo::constructorAndMethodStream).forEach(m -> {
                MethodLinkedVariables mlv = lc.doMethod(m);
                cache.put(m.name(), mlv + "  MOD[" + mlv.sortedModifiedString() + "]");
            });
        }
        return cache.get(name);
    }

    /*
     Gate ELEMSIB: the 'Other' side of each pair, where the rep names do not coincide. Its summary holds what the
     'Same' side (names coinciding, '$__sv_a[0]' both the rep made for 'a[0]' and element 0 of '$__sv_a') got from
     the coincidence, plus the links that side loses ('0:in*∋1:x', '1:x∈0:in*', ...). That the two sides become equal
     needs rep names that cannot coincide, which TestReassignedLocalFaces does not survive yet: not asserted here.
     */
    @Test
    public void chain() {
        Assumptions.assumeTrue(!Gate.isSet("NOELEMSIB"));
        assertEquals("[0:in*∋1:x,0:in*[0]←1:x, 1:x∈0:in*,1:x→0:in*[0]] --> chainOther∈0:in*,chainOther←0:in*[0],chainOther←1:x"
                     + "  MOD[a.b.C.chainOther(Object[],Object):0:in]", mlv("chainOther"));
    }

    // two groups holding each other's element faces: expanding them must not recurse forever (guava's
    // IterablesTest.testMergeSorted_single overflowed the stack)
    @Test
    public void mutual() {
        Assumptions.assumeTrue(!Gate.isSet("NOELEMSIB"));
        // an overflow is caught by the link computer, which then leaves the return unlinked
        assertTrue(mlv("mutual").contains("--> mutual←0:a*,"), mlv("mutual"));
    }

    // an array that holds itself: the array and its element in one group made the expansion mirror one element
    // deeper every round (guava IterablesTest.testMergeSorted_single); the identity stays a plain edge
    // One pair has one link, and '∈' is kept: that the array itself is returned is lost (#256)
    @Test
    public void selfHolding() {
        Assumptions.assumeTrue(!Gate.isSet("NOELEMSIB"));
        assertEquals("[0:a*[0][0]∈0:a*[0],0:a*[0][1]∈0:a*[0]] --> selfHolding←0:a*,selfHolding←0:a*[0],"
                     + "selfHolding∋0:a*[0][0],selfHolding∋0:a*[0][1],selfHolding[0]∈0:a*,selfHolding[1]∈0:a*,selfHolding.§m≡0:a*.§m,selfHolding.§m≡0:a*[0].§m  MOD[a.b.C.selfHolding(Object[]):0:a]",
                mlv("selfHolding"));
    }

    @Test
    public void read() {
        Assumptions.assumeTrue(!Gate.isSet("NOELEMSIB"));
        // #255, opt-out NOCHAINELEMENT: the result is x, through the local 'a'
        String x = !Gate.isSet("NOCHAINELEMENT") ? ",readOther←1:x" : "";
        assertEquals("[0:in*∋1:x,0:in*[0]←1:x, 1:x∈0:in*,1:x→0:in*[0]] --> readOther∈0:in*,readOther←0:in*[0]" + x
                     + "  MOD[a.b.C.readOther(Object[],Object):0:in]", mlv("readOther"));
    }

    @Test
    public void store() {
        Assumptions.assumeTrue(!Gate.isSet("NOELEMSIB"));
        // the returned array holds y = in[0] = x: it shares content with in, and holds in[0] and x
        String x = !Gate.isSet("NOCHAINELEMENT") ? ",storeOther[0]←1:x" : ""; // #255
        assertEquals("[0:in*∋1:x,0:in*[0]←1:x, 1:x∈0:in*,1:x→0:in*[0]] --> storeOther~0:in*,"
                     + "storeOther∋0:in*[0],storeOther∋1:x,storeOther[0]∈0:in*,storeOther[0]←0:in*[0]" + x
                     + "  MOD[a.b.C.storeOther(Object[],Object):0:in]", mlv("storeOther"));
    }

    @Test
    public void swap() {
        Assumptions.assumeTrue(!Gate.isSet("NOELEMSIB"));
        assertEquals("[0:in*[0]←0:in*[1],0:in*[1]←0:in*[0]] --> swapOther←0:in*,swapOther∋0:in*[0],swapOther∋0:in*[1],"
                     + "swapOther[0]←0:in*[1],swapOther[1]←0:in*[0]"
                     + "  MOD[a.b.C.swapOther(double[]):0:in]", mlv("swapOther"));
    }

    // a slot read through another name of the array has what the slot was given
    @Test
    public void readThroughAlias() {
        Assumptions.assumeTrue(!Gate.isSet("NOELEMSIB"));
        for (String name : List.of("alias", "aliasFirst")) {
            assertTrue(mlv(name).contains(name + "←0:x"), mlv(name));
        }
        // written through the other name: not the old value
        assertFalse(mlv("aliasRewritten").contains("aliasRewritten←0:x"), mlv("aliasRewritten"));
    }
}
