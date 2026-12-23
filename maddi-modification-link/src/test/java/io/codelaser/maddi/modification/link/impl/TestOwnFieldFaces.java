package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/**
 * CodeLaser/maddi-mod#297: a slot of a parameter array, read through a local after a conditional write, is still the
 * parameter's. Opt-out NOOWNFIELDFACES=1.
 */
public class TestOwnFieldFaces extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.HashMap;
            import java.util.Map;
            class X {
                static class S { int i; }
                static class FM { S[] s = new S[3]; S get(int i) { return s[i]; } }
                final Map<Integer, S> phi = new HashMap<>();
                S last;
                void conditional(FM[] ms, Integer k, boolean c) { if (c) { ms[0] = new FM(); } FM m = ms[0]; S v = m.get(1); phi.put(k, v); }
                void conditionalField(FM[] ms, boolean c) { if (c) { ms[0] = new FM(); } FM m = ms[0]; last = m.get(1); }
                void direct(FM[] ms, Integer k, boolean c) { FM m = ms[0]; S v = m.get(1); phi.put(k, v); }
            }
            """;

    @DisplayName("a conditional write to a slot does not hide the parameter")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        new LinkComputerImpl(javaInspector).doPrimaryType(X);
        // without: 'conditional' has '0:ms*[0]∩this.phi*..' only, which is no dependence
        assertEquals("""
                conditional [0:ms*[0].s≺0:ms*[0],0:ms*[0].s~this.phi*.§<$$>s[-2], 1:k∈this.phi*.§<$$>s[-1], -] --> -
                conditionalField [0:ms*[0].s≺0:ms*[0],0:ms*[0].s∋this*.last, -] --> -
                direct [0:ms[0].s≺0:ms[0],0:ms[0].s~this.phi*.§<$$>s[-2], 1:k∈this.phi*.§<$$>s[-1], -] --> -\
                """, X.methods().stream().map(m -> m.name() + " " + m.analysis()
                        .getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS, MethodLinkedVariablesImpl.class))
                .collect(Collectors.joining("\n")));
    }
}
