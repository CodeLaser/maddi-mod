package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/** CodeLaser/maddi-mod#289: an element at an index that is a constant in a local. */
public class TestConstantIndex extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            class X {
                static class M { int i; }
                static void write(M x, M[] p, M[] q, boolean b) {
                    int k = 5;
                    M[] arr = p;
                    if (b) { arr = q; }
                    M old = arr[k];
                    arr[k] = x;
                }
                static void writeLit(M x, M[] p, M[] q, boolean b) {
                    M[] arr = p;
                    if (b) { arr = q; }
                    M old = arr[5];
                    arr[5] = x;
                }
                static void writeKey(M x, M[] p, M[] q, boolean b, int k) {
                    M[] arr = p;
                    if (b) { arr = q; }
                    M old = arr[k];
                    arr[k] = x;
                }
                static void alias(M x, M[] p, M[] q, boolean b, int key) {
                    int k = key;
                    M[] arr = p;
                    if (b) { arr = q; }
                    M old = arr[k];
                    arr[k] = x;
                }
                static void arrayAlias(M x, M[] p, M[] q, boolean b) {
                    M[] arr = p;
                    if (b) { arr = q; }
                    M[] z = arr;
                    M old = z[0];
                    arr[0] = x;
                }
                static M keepsOld(M x, M[] p, int key) { int k = key; M old = p[k]; p[k] = x; return old; }
                static void otherIndex(M x, M y, M[] p, int key) { int k = key; p[key] = y; k = 7; p[k] = x; }
                static M keepsOldKey(M x, M[] p, int key) { M old = p[key]; p[key] = x; return old; }
                static M keepsOldLit(M x, M[] p, int key) { M old = p[5]; p[5] = x; return old; }
                static void next(M x, M y, M[] p, int key) { int k = key; p[key] = y; k = k + 1; p[k] = x; }
                static void nextInc(M x, M y, M[] p, int key) { int k = key; p[key] = y; k++; p[k] = x; }
                static void nextArr(M x, M y, M[] p, M[] q, boolean b, int key) { M[] arr = p; if (b) { arr = q; } int k = key; arr[key] = y; k = k + 1; arr[k] = x; }
                static void nextArrInc(M x, M y, M[] p, M[] q, boolean b, int key) { M[] arr = p; if (b) { arr = q; } int k = key; arr[key] = y; k++; arr[k] = x; }
                static M nextRead(M x, M y, M[] p, int key) { int k = key; p[key] = y; k = k + 1; p[k] = x; return p[key]; }
                static M nextReadLocal(M x, M y, int key) { M[] l = new M[9]; int k = key; l[key] = y; k = k + 1; l[k] = x; return l[key]; }
                static M nextReadLocalInc(M x, M y, int key) { M[] l = new M[9]; int k = key; l[key] = y; k++; l[k] = x; return l[key]; }
                static M plusOther(M x, M y, int key, int j) { M[] l = new M[9]; int k = key; l[j] = y; k += j; l[k] = x; return l[j]; }
                // computed on one path only
                static String maybeS(String[] a, boolean c) { String y = a[0]; if (c) { y += "x"; } return y; }
                static String maybeS2(String s, boolean c) { String y = s; if (c) { y += "x"; } return y; }
                static String maybeS3(String s, boolean c) { String y = s; if (c) { y = y + "x"; } return y; }
                static int maybeI(int s, boolean c) { int y = s; if (c) { y += 9; } return y; }
                static M maybeM(M s, boolean c) { M y = s; if (c) { y = new M(); } return y; }
                // the array is an expression: the element has no array variable
                M[] entries() { return new M[3]; }
                M exprBase(M x, int key) { M old = entries()[key]; entries()[key] = x; int k = key; M again = entries()[k]; entries()[k] = old; return again; }
                static void aliasSimple(M x, M[] p, int key) { int k = key; M old = p[k]; p[k] = x; }
                static void mixed(M x, M[] p, int key, boolean b) { int k = key; if (b) { k = 5; } p[k] = x; }
                static void three(M x, M[] p, int key) { int k = 0; if (key == 1) { k = 1; } else if (key == 2) { k = 2; } p[k] = x; }
                static void subtract(M x, M[] p, int key) { int k = key; k -= 1000; p[k] = x; }
                static void increment(M x, M[] p, int key) { int k = key; k++; p[k] = x; }
                private final M[][] elements = new M[3][];
                private M[] grow(int index) { M[] n = new M[10]; elements[index] = n; return n; }
                // fernflower's SFormsFastMapDirect
                void putInternal(int key, M value) {
                    int index = 0;
                    int k = key;
                    if (k < 0) { index = 2; k = -k; } else if (k >= 1000) { index = 1; k -= 1000; }
                    M[] arr = elements[index];
                    if (k >= arr.length) { arr = grow(index); }
                    M old = arr[k];
                    arr[k] = value;
                }
                static void plus(M x, M[] p, int key) { int k = key; k = k + 1; p[k] = x; }
            }
            """;

    @DisplayName("a constant index in a local, a compound assignment")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        new LinkComputerImpl(javaInspector).doPrimaryType(X);
        String summaries = X.methods().stream().filter(m -> !"grow".equals(m.name()) && !"entries".equals(m.name())).map(m -> m.name() + " " + m.analysis()
                .getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS, MethodLinkedVariablesImpl.class))
                .collect(Collectors.joining("\n"));
        // write, writeLit, writeKey, alias: x goes into p or q, however the index is named
        // still imprecise: 'mixed' names element 5, though the index can also be the key
        // next.., plusOther: 'k = k + 1', 'k++' and 'k += j' end the equality of k with key, and make none with j
        assertEquals("""
                write [0:x∈1:p*,0:x∈2:q*, 1:p*∋0:x,1:p*~2:q*, 2:q*∋0:x,2:q*~1:p*, -] --> -
                writeLit [0:x∈1:p*,0:x∈2:q*, 1:p*∋0:x,1:p*~2:q*, 2:q*∋0:x,2:q*~1:p*, -] --> -
                writeKey [0:x∈1:p*,0:x∈2:q*, 1:p*∋0:x,1:p*~2:q*, 2:q*∋0:x,2:q*~1:p*, -, -] --> -
                alias [0:x∈1:p*,0:x∈2:q*, 1:p*∋0:x,1:p*~2:q*, 2:q*∋0:x,2:q*~1:p*, -, -] --> -
                arrayAlias [0:x∈1:p*,0:x∈2:q*, 1:p*~2:q*, 2:q*~1:p*, -] --> -
                keepsOld [0:x∈1:p*, 1:p*∋0:x, -] --> keepsOld∈1:p*
                otherIndex [0:x∈2:p*,0:x→2:p*[7], 1:y∈2:p*,1:y→2:p*[3:key], 2:p*∋0:x,2:p*∋1:y,2:p*[7]←0:x,2:p*[3:key]←1:y, -] --> -
                keepsOldKey [0:x∈1:p*,0:x→1:p*[2:key], 1:p*∋0:x,1:p*[2:key]←0:x, -] --> keepsOldKey∈1:p*,keepsOldKey←1:p*[2:key]
                keepsOldLit [0:x∈1:p*,0:x→1:p*[5], 1:p*∋0:x,1:p*[5]←0:x, -] --> keepsOldLit∈1:p*,keepsOldLit←1:p*[5]
                next [0:x∈2:p*, 1:y∈2:p*,1:y→2:p*[3:key], 2:p*∋0:x,2:p*∋1:y,2:p*[3:key]←1:y, -] --> -
                nextInc [0:x∈2:p*, 1:y∈2:p*,1:y→2:p*[3:key], 2:p*∋0:x,2:p*∋1:y,2:p*[3:key]←1:y, -] --> -
                nextArr [0:x∈2:p*,0:x∈3:q*, 1:y∈2:p*,1:y∈3:q*, 2:p*∋0:x,2:p*∋1:y,2:p*~3:q*, 3:q*∋0:x,3:q*∋1:y,3:q*~2:p*, -, -] --> -
                nextArrInc [0:x∈2:p*,0:x∈3:q*, 1:y∈2:p*,1:y∈3:q*, 2:p*∋0:x,2:p*∋1:y,2:p*~3:q*, 3:q*∋0:x,3:q*∋1:y,3:q*~2:p*, -, -] --> -
                nextRead [0:x∈2:p*, 1:y∈2:p*,1:y→2:p*[3:key], 2:p*∋0:x,2:p*∋1:y,2:p*[3:key]←1:y, -] --> nextRead∈2:p*,nextRead←2:p*[3:key]
                nextReadLocal [-, -, -] --> nextReadLocal←1:y
                nextReadLocalInc [-, -, -] --> nextReadLocalInc←1:y
                plusOther [-, -, -, -] --> plusOther←1:y
                maybeS [-, -] --> maybeS∈0:a,maybeS←0:a[0]
                maybeS2 [-, -] --> maybeS2←0:s
                maybeS3 [-, -] --> maybeS3←0:s
                maybeI [-, -] --> maybeI←0:s
                maybeM [-, -] --> maybeM←0:s
                exprBase [0:x→entries()[1:key], -] --> -
                aliasSimple [0:x∈1:p*, 1:p*∋0:x, -] --> -
                mixed [0:x∈1:p*,0:x→1:p*[5], 1:p*∋0:x,1:p*[5]←0:x, -, -] --> -
                three [0:x∈1:p*, 1:p*∋0:x, -] --> -
                subtract [0:x∈1:p*, 1:p*∋0:x, -] --> -
                increment [0:x∈1:p*, 1:p*∋0:x, -] --> -
                putInternal [-, 1:value∈∈this.elements*] --> -
                plus [0:x∈1:p*, 1:p*∋0:x, -] --> -\
                """, summaries);
    }
}
