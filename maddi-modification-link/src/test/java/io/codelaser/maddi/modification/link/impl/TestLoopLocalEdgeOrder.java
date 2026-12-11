
package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertNotNull;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/**
 * A local of a loop body and a local assigned on both branches inside it, the shape of Guava's
 * {@code Stats.meanOf(double...)}. Run with {@code CLOSUREDIGEST=meanOf} under {@code EDGEORDER=links} and without,
 * the closures of the loop statement differed: one order had a group representative more, without members.
 */
public class TestLoopLocalEdgeOrder extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            public class C {
                static boolean isFinite(double d) { return d > -1e300 && d < 1e300; }
                static double nonFinite(double previousMean, double value) {
                    if (isFinite(previousMean)) return value;
                    if (isFinite(value) || previousMean == value) return previousMean;
                    return Double.NaN;
                }
                public static double meanOf(double... values) {
                    double mean = values[0];
                    for (int index = 1; index < values.length; index++) {
                        double value = values[index];
                        if (isFinite(value) && isFinite(mean)) {
                            mean += (value - mean) / (index + 1);
                        } else {
                            mean = nonFinite(mean, value);
                        }
                    }
                    return mean;
                }
            }
            """;

    @Test
    public void test() {
        TypeInfo c = javaInspector.parse("a.b.C", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(c);
        LinkComputerImpl lc = new LinkComputerImpl(javaInspector);
        c.methodStream().forEach(m -> assertNotNull(lc.doMethod(m)));
    }
}
