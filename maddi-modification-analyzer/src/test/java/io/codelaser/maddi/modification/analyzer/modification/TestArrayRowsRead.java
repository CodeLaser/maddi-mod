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

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * Arrays read row by row into a fresh array (TestShadowCloneBench, the gate of 2026-11-30: 70 reverse divergences
 * opened by #152): writing into a row of the fresh array modifies that row, never the parameter the values were
 * read from. Values shared two dimensions deep ({@code copy[i][j] = matrix[i][j]}) do not make the rows shared
 * ({@code copy ~ matrix}), so a fresh row is no tentative element of the parameter (LinkComputerImpl
 * sharesAtElementDepth, gate NOARRAYDEPTHSHARE).
 */
public class TestArrayRowsRead extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            class X {
                static double[][] packArrays(double[] x, double[] y) {
                    double[][] res = new double[x.length][2];
                    for (int i = 0; i < res.length; i++) { res[i][0] = x[i]; res[i][1] = y[i]; }
                    return res;
                }
                static double[][] copy(double[][] matrix) {
                    int nc = matrix.length; int nr = matrix[0].length;
                    double[][] copy = new double[nc][nr];
                    for (int i = 0; i < nc; i++) { for (int j = 0; j < nr; j++) { copy[i][j] = matrix[i][j]; } }
                    return copy;
                }
                static double[][] transpose(double[][] m1) {
                    double[][] m3 = new double[m1[0].length][m1.length];
                    for (int i = 0; i < m1.length; i++) for (int j = 0; j < m1[i].length; j++) m3[j][i] = m1[i][j];
                    return m3;
                }
                static String[][] transposeStrings(String[][] data) {
                    String[][] t = new String[data[0].length][data.length];
                    for (int i = 0; i < data.length; i++) for (int j = 0; j < data[i].length; j++) t[j][i] = data[i][j];
                    return t;
                }
            }
            """;

    @Test
    public void reachability() {
        test(true);
    }

    @Test
    public void fixpoint() {
        test(false);
    }

    private void test(boolean reachability) {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10)
                .setModificationViaReachability(reachability)
                .build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (MethodInfo m : X.methods()) {
            for (ParameterInfo p : m.parameters()) {
                sb.append(m.name()).append(':').append(p.name()).append('=').append(p.isUnmodified()).append('\n');
            }
        }
        assertEquals("""
                packArrays:x=true
                packArrays:y=true
                copy:matrix=true
                transpose:m1=true
                transposeStrings:data=true
                """, sb.toString());
    }
}
