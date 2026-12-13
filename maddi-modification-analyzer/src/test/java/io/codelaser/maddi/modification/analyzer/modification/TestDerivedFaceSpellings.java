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


import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * A summary rebuilt from a group's records takes every spelling of a member through the result's fields, not the
 * first one. {@code new R(0.0, x, this)} gives {@code rv.yIntercept ← this.x} and {@code rv.inverse ← this}:
 * {@code this.x} is {@code rv.inverse.x} too, and {@code rv.inverse.x → rv.yIntercept} follows. With the first
 * spelling only, the link was there when the group of {@code this} was made before that of {@code this.x} and
 * absent otherwise, so it followed the order of the statement's edges ({@code EDGEORDER=links} against the
 * usual order; found in Guava's {@code LinearTransformation}, where the two lazy {@code inverse()} getters then
 * had different closures). {@code FIRSTDERIVEDFACE=1} gives the old result: absent in the usual order.
 */
public class TestDerivedFaceSpellings extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package a.b;
            public abstract class X {
                public abstract X inverse();
                public abstract double slope();
                static final class R extends X {
                    final double slope;
                    final double yIntercept;
                    X inverse;
                    R(double slope, double yIntercept) { this.slope = slope; this.yIntercept = yIntercept; this.inverse = null; }
                    R(double slope, double yIntercept, X inverse) { this.slope = slope; this.yIntercept = yIntercept; this.inverse = inverse; }
                    @Override public double slope() { return slope; }
                    @Override
                    public X inverse() {
                        X result = inverse;
                        return (result == null) ? inverse = createInverse() : result;
                    }
                    private X createInverse() {
                        if (slope != 0.0) {
                            return new R(1.0 / slope, -1.0 * yIntercept / slope, this);
                        } else {
                            return new V(yIntercept, this);
                        }
                    }
                }
                static final class V extends X {
                    final double x;
                    X inverse;
                    V(double x) { this.x = x; this.inverse = null; }
                    V(double x, X inverse) { this.x = x; this.inverse = inverse; }
                    @Override public double slope() { throw new IllegalStateException(); }
                    @Override
                    public X inverse() {
                        X result = inverse;
                        return (result == null) ? inverse = createInverse() : result;
                    }
                    private X createInverse() { return new R(0.0, x, this); }
                }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(true).build()).analyze(ao);
        for (String type : List.of("R", "V")) {
            var m = X.findSubType(type).findUniqueMethod("createInverse", 0);
            String links = String.valueOf(m.analysis().getOrNull(
                    io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.METHOD_LINKS,
                    io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.class));
            String own = type.equals("R") ? "yIntercept" : "x";
            String other = type.equals("R") ? "x" : "yIntercept";
            assertTrue(links.contains("createInverse.inverse." + own + "←this." + own), type + ": " + links);
            assertTrue(links.contains("createInverse.inverse." + own + "→createInverse." + other),
                    type + ", the result's field holds what the field of its inverse holds: " + links);
        }
    }
}
