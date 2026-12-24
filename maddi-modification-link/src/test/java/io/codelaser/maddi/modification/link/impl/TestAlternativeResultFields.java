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

import java.util.ArrayList;
import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/**
 * CodeLaser/maddi-mod#246: a call result that is one of several values, with facts about its fields. A callee that
 * returns a shared constant or a new object holding its argument ('return EMPTY' / 'return new Regular(elements)',
 * Guava's ImmutableList.asImmutableList) has the summary 'r ← EMPTY, r.array ← 0:elements': two facts about two
 * different returns. In the caller they composed through the result into a link between the argument and EMPTY
 * ('0:elements.§$s ≺ X.EMPTY', '0:elements.§m ≡ X.EMPTY.array.§m'), which no execution makes.
 * <p>
 * Wanted (the opt-in gate PARTIALALT did this, until the graph on variables went; last in 7239edc81): the caller keeps the facts side by side: the result may be EMPTY, its
 * array may be EMPTY's or the argument; a store into the result's array reaches both, a read of it comes from either;
 * the argument and EMPTY are not linked. Each case pins what is, and names what is wanted.
 */
public class TestAlternativeResultFields extends CommonTest {
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            public class X {
                static final class Reg {
                    final Object[] array;
                    Reg(Object[] array) { this.array = array; }
                }
                static final Reg EMPTYR = new Reg(new Object[1]);
                static Reg pick(Object[] e, boolean c) {
                    if (c) {
                        return EMPTYR;
                    } else {
                        return new Reg(e);
                    }
                }
                static void write(Object[] e, boolean c, Object x) {
                    Reg r = pick(e, c);
                    r.array[0] = x;
                }
                static Object[] read(Object[] e, boolean c) {
                    Reg r = pick(e, c);
                    return r.array;
                }
                static void writeLocal(Reg a, Reg b, boolean c, Object x) {
                    Reg r = c ? a : b;
                    r.array[0] = x;
                }
                static void writeLocalNew(Object[] e, boolean c, Object x) {
                    Reg r = c ? EMPTYR : new Reg(e);
                    r.array[0] = x;
                }
                static Object[] read2(Object[] e, boolean c) {
                    return pick(e, c).array;
                }
                static abstract class IList1<E> {
                    static <E> IList1<E> of() { return (IList1<E>) EMPTY1; }
                    static <E> IList1<E> of(E e1) { return new Singleton1<>(e1); }
                    static <E> IList1<E> asList2(Object[] elements, int length) {
                        if (length == 0) {
                            return of();
                        } else if (length == 1) {
                            @SuppressWarnings("unchecked") E only = (E) Objects.requireNonNull(elements[0]);
                            return of(only);
                        } else {
                            Object[] e2 = length < elements.length ? Arrays.copyOf(elements, length) : elements;
                            return new Regular1<>(e2);
                        }
                    }
                    static <E> IList1<E> asList1(Object[] elements) { return asList2(elements, elements.length); }
                }
                static final class Regular1<E> extends IList1<E> {
                    final Object[] array;
                    Regular1(Object[] array) { this.array = array; }
                }
                static final class Singleton1<E> extends IList1<E> {
                    final E element;
                    Singleton1(E element) { this.element = element; }
                }
                static final Regular1<Object> EMPTY1 = new Regular1<>(new Object[0]);
                static abstract class IList2<E> {
                    static <E> IList2<E> of() { return (IList2<E>) EMPTY2; }
                    static <E> IList2<E> of(E e1) { return new Singleton2<>(e1); }
                    static <E> IList2<E> asList2(Object[] elements, int length) {
                        if (length == 0) {
                            return of();
                        } else {
                            Object[] e2 = length < elements.length ? Arrays.copyOf(elements, length) : elements;
                            return new Regular2<>(e2);
                        }
                    }
                    static <E> IList2<E> asList1(Object[] elements) { return asList2(elements, elements.length); }
                }
                static final class Regular2<E> extends IList2<E> {
                    final Object[] array;
                    Regular2(Object[] array) { this.array = array; }
                }
                static final class Singleton2<E> extends IList2<E> {
                    final E element;
                    Singleton2(E element) { this.element = element; }
                }
                static final Regular2<Object> EMPTY2 = new Regular2<>(new Object[0]);
                static abstract class IList3<E> {
                    static <E> IList3<E> of() { return (IList3<E>) EMPTY3; }
                    static <E> IList3<E> of(E e1) { return new Singleton3<>(e1); }
                    static <E> IList3<E> asList2(Object[] elements, int length) {
                        if (length == 0) {
                            return of();
                        } else if (length == 1) {
                            @SuppressWarnings("unchecked") E only = (E) Objects.requireNonNull(elements[0]);
                            return of(only);
                        } else {
                            return new Regular3<>(elements);
                        }
                    }
                    static <E> IList3<E> asList1(Object[] elements) { return asList2(elements, elements.length); }
                }
                static final class Regular3<E> extends IList3<E> {
                    final Object[] array;
                    Regular3(Object[] array) { this.array = array; }
                }
                static final class Singleton3<E> extends IList3<E> {
                    final E element;
                    Singleton3(E element) { this.element = element; }
                }
                static final Regular3<Object> EMPTY3 = new Regular3<>(new Object[0]);
            }
            """;

    private static void check(String name, String now, String wanted, List<String> lines) {
        String m = name.contains("/") ? name.substring(0, name.indexOf('/')) : name;
        int n = name.contains("/") ? Integer.parseInt(name.substring(name.indexOf('/') + 1)) : 1;
        String actual = lines.stream().filter(l -> l.startsWith(m + " ")).skip(n - 1).findFirst().orElse("none");
        assertEquals(now, actual, name + "; wanted for #246: " + wanted);
    }

    @Test
    public void test() {
        TypeInfo c = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(c);
        LinkComputerImpl lc = new LinkComputerImpl(javaInspector);
        List<String> lines = new ArrayList<>();
        c.recursiveSubTypeStream().flatMap(TypeInfo::constructorAndMethodStream).forEach(m -> {
            var mlv = lc.doMethod(m);
            lines.add(m.name() + " " + mlv + "  MOD[" + mlv.sortedModifiedString() + "]");
        });
        check("write", !Gate.isSet("NOELEMSIB") ? "write [0:e*→X.EMPTYR.array,0:e*∋2:x,0:e*[0]≤X.EMPTYR,0:e*[0]←2:x, -, 2:x≤X.EMPTYR,2:x∈X.EMPTYR.array,2:x∈0:e*,2:x→0:e*[0]] --> -  MOD[a.b.X.write(Object[],boolean,Object):0:e]" : "write [0:e*→X.EMPTYR.array,0:e*[0]≤X.EMPTYR,0:e*[0]←2:x, -, 2:x≤X.EMPTYR] --> -  MOD[a.b.X.write(Object[],boolean,Object):0:e]",
                "write [0:e*∋2:x, -, 2:x∈X.EMPTYR.array,2:x∈0:e*] --> -  MOD[a.b.X.write(Object[],boolean,Object):0:e]", lines);
        check("read", "read [0:e→X.EMPTYR.array, -] --> read←X.EMPTYR.array,read←0:e,read.§m≡0:e.§m  MOD[]",
                "read [-, -] --> read←X.EMPTYR.array,read←0:e,read.§m≡X.EMPTYR.array.§m,read.§m≡0:e.§m  MOD[]", lines);
        check("writeLocal", !Gate.isSet("NOELEMSIB") ? "writeLocal [0:a*.array∋1:b*.array[0],0:a*.array∋3:x,0:a*.array[0]∈0:a*.array,0:a*.array[0]∈1:b*.array,0:a*.array[0]≤1:b*,0:a*≈1:b*, 1:b*.array∋0:a*.array[0],1:b*.array∋3:x,1:b*.array[0]∈0:a*.array,1:b*.array[0]∈1:b*.array,1:b*.array[0]≤0:a*,1:b*≈0:a*, -, 3:x∈0:a*.array,3:x→0:a*.array[0],3:x∈1:b*.array,3:x→1:b*.array[0],3:x≤0:a*,3:x≤1:b*] --> -  MOD[a.b.X.writeLocal(a.b.X.Reg,a.b.X.Reg,boolean,Object):0:a, a.b.X.writeLocal(a.b.X.Reg,a.b.X.Reg,boolean,Object):1:b]" : "writeLocal [0:a*.array∋3:x,0:a*≈1:b*, 1:b*.array∋3:x,1:b*≈0:a*, -, 3:x∈0:a*.array,3:x∈1:b*.array,3:x≤0:a*,3:x≤1:b*] --> -  MOD[a.b.X.writeLocal(a.b.X.Reg,a.b.X.Reg,boolean,Object):0:a, a.b.X.writeLocal(a.b.X.Reg,a.b.X.Reg,boolean,Object):1:b]",
                "writeLocal [0:a*.array∋3:x,0:a*≈1:b*, 1:b*.array∋3:x,1:b*≈0:a*, -, 3:x∈0:a*.array,3:x∈1:b*.array,3:x≤0:a*,3:x≤1:b*] --> -  MOD[a.b.X.writeLocal(a.b.X.Reg,a.b.X.Reg,boolean,Object):0:a, a.b.X.writeLocal(a.b.X.Reg,a.b.X.Reg,boolean,Object):1:b]", lines);
        // a conditional in the method itself ('r = c ? EMPTYR : new Reg(e)') is not covered: a value made in the
        // statement exempts the recipient (TestNullGraph countedFillGuava reads the group), so both arms agree
        // #212 RESPELLSCOPE (default): EMPTYR's array, written through 'r.array' after 'Reg r = c ? EMPTYR : ..', is
        // modified, and its modification face is spelled through it
        // #118: 'e → EMPTYR.array', r is EMPTYR or holds e: not wanted, as in read2 below
        check("writeLocalNew", respell(!Gate.isSet("NOELEMSIB") ? "writeLocalNew [0:e*→X.EMPTYR.array*,0:e*∋2:x,0:e*[0]≤X.EMPTYR*,0:e*[0]←2:x,0:e*.§m≡X.EMPTYR*.array.§m, -, 2:x≤X.EMPTYR*,2:x∈0:e*,2:x→0:e*[0]] --> -  MOD[a.b.X.EMPTYR, a.b.X.writeLocalNew(Object[],boolean,Object):0:e]" : "writeLocalNew [0:e*[0]≤X.EMPTYR*,0:e*[0]←2:x,0:e*.§m≡X.EMPTYR*.array.§m, -, 2:x≤X.EMPTYR*] --> -  MOD[a.b.X.EMPTYR, a.b.X.writeLocalNew(Object[],boolean,Object):0:e]"),
                "writeLocalNew [0:e*[0]≤X.EMPTYR*,0:e*[0]←2:x,0:e*.§m≡X.EMPTYR*.array.§m, -, 2:x≤X.EMPTYR*] --> -  MOD[a.b.X.EMPTYR, a.b.X.writeLocalNew(Object[],boolean,Object):0:e]", lines);
        // since #243 (ExpressionVisitor, NOEXPRSCOPEPART) 'pick(e, c).array' is the call result's field that pick's
        // summary links, as 'r.array' after 'Reg r = pick(e, c)': read's summary, no longer 'X.pick(e,c)@33-16.array'
        // (#212). The wanted alternative still reads '≺X.EMPTYR' where read has '←X.EMPTYR.array'.
        check("read2", "read2 [0:e→X.EMPTYR.array, -] --> read2←X.EMPTYR.array,read2←0:e,read2.§m≡0:e.§m  MOD[]",
                "read2 [-, -] --> read2≺X.EMPTYR,read2←0:e,read2.§m≡0:e.§m  MOD[]", lines);
        check("asList1/1", "asList1 [0:elements.§$s≺X.EMPTY1] --> asList1.array←0:elements,asList1.array∋asList1.element,asList1.array[0]←0:elements[0],asList1.array[0]→asList1.element,asList1←X.EMPTY1,asList1.element∈0:elements,asList1.element←0:elements[0],asList1.array.§$s←0:elements.§$s,asList1.array.§m≡0:elements.§m  MOD[]",
                "asList1 [-] --> asList1.array←0:elements,asList1.array∋0:elements[0],asList1.array∋asList1.element,asList1.array←X.EMPTY1.array,asList1.array∋X.EMPTY1.array[0],asList1.array[0]∈asList1.array,asList1.array[0]∈0:elements,asList1.array[0]←0:elements[0],asList1.array[0]≡asList1.element,asList1.array[0]∈X.EMPTY1.array,asList1.array[0]←X.EMPTY1.array[0],asList1←X.EMPTY1,asList1.element∈0:elements,asList1.element←0:elements[0],asList1.element∈X.EMPTY1.array,asList1.element←X.EMPTY1.array[0],asList1.array.§$s←0:elements.§$s,asList1.array.§$s←X.EMPTY1.array.§$s,asList1.array.§m≡0:elements.§m,asList1.array.§m≡X.EMPTY1.array.§m  MOD[]", lines);
        check("asList1/2", "asList1 [0:elements.§$s≺X.EMPTY2] --> asList1.array←0:elements,asList1←X.EMPTY2,asList1.array.§$s←0:elements.§$s,asList1.array.§m≡0:elements.§m  MOD[]",
                "asList1 [-] --> asList1.array←0:elements,asList1.array←X.EMPTY2.array,asList1←X.EMPTY2,asList1.array.§$s←0:elements.§$s,asList1.array.§$s←X.EMPTY2.array.§$s,asList1.array.§m≡0:elements.§m,asList1.array.§m≡X.EMPTY2.array.§m  MOD[]", lines);
        check("asList1/3", "asList1 [-] --> asList1.array←0:elements,asList1.array∋asList1.element,asList1.array[0]←0:elements[0],asList1.array[0]→asList1.element,asList1←X.EMPTY3,asList1.element∈0:elements,asList1.element←0:elements[0],asList1.array.§m≡0:elements.§m  MOD[]",
                "asList1 [-] --> asList1.array←0:elements,asList1.array∋0:elements[0],asList1.array∋asList1.element,asList1.array←X.EMPTY3.array,asList1.array∋X.EMPTY3.array[0],asList1.array[0]∈asList1.array,asList1.array[0]∈0:elements,asList1.array[0]←0:elements[0],asList1.array[0]≡asList1.element,asList1.array[0]∈X.EMPTY3.array,asList1.array[0]←X.EMPTY3.array[0],asList1←X.EMPTY3,asList1.element∈0:elements,asList1.element←0:elements[0],asList1.element∈X.EMPTY3.array,asList1.element←X.EMPTY3.array[0],asList1.array.§m≡0:elements.§m,asList1.array.§m≡X.EMPTY3.array.§m  MOD[]", lines);
    }

    private static String respell(String s) {
        if (Gate.isSet("NORESPELLSCOPE")) return s;
        return s.replace("0:e*.§m≡X.EMPTYR*.array.§m", "0:e*.§m≡X.EMPTYR.array*.§m")
                .replace("MOD[a.b.X.EMPTYR, a.b.X.writeLocalNew", "MOD[a.b.X.EMPTYR, a.b.X.EMPTYR.array, a.b.X.writeLocalNew");
    }
}
