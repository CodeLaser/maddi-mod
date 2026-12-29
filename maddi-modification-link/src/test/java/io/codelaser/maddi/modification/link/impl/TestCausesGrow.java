package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.VariableCauses;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Opt-out NOCAUSESGROW: in a group of methods that call each other, the modification causes of a method can come back to the same states pass
 * after pass. They grow then, so that this ends. The states are written by hand here: in an analysis it depends on the timing.
 */
public class TestCausesGrow extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package a.b;
            class X {
                int i;
                void m() { a(); b(); }
                void a() { i = 1; }
                void b() { i = 2; }
                void c() { i = 3; }
            }
            """;

    private final boolean before = LinkComputerImpl.CAUSES_GROW;

    @AfterEach
    public void reset() {
        LinkComputerImpl.CAUSES_GROW = before;
    }

    // what a pass writes, one letter per cause; then the causes of m after that pass
    private List<String> causesAfter(boolean on, String... passes) {
        LinkComputerImpl.CAUSES_GROW = on;
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        MethodInfo m = X.findUniqueMethod("m", 0);
        LinkComputerImpl linkComputer = new LinkComputerImpl(javaInspector);
        List<String> result = new ArrayList<>();
        for (String pass : passes) {
            LinkComputerImpl.CausesSnapshot before = LinkComputerImpl.CausesSnapshot.of(m);
            Set<MethodInfo> causes = new java.util.HashSet<>();
            for (String name : pass.split("")) causes.add(X.findUniqueMethod(name, 0));
            Value.SetOfMethodInfo ofMethod = new ValueImpl.SetOfMethodInfoImpl();
            causes.forEach(ofMethod::add);
            m.analysis().overwrite(Util.MODIFICATION_CAUSES, ofMethod);
            m.analysis().overwrite(Util.VARIABLE_CAUSES,
                    new VariableCauses(Map.of(runtime.newThis(X.asParameterizedType()), Set.copyOf(causes))));
            linkComputer.causesChanged(m, before);
            LinkComputerImpl.CausesSnapshot now = LinkComputerImpl.CausesSnapshot.of(m);
            String names = names(now.methodCauses().methodInfoSet());
            assertEquals(names, names(now.variableCauses().map().values().iterator().next()));
            result.add(names);
        }
        return result;
    }

    private static String names(Iterable<MethodInfo> methods) {
        List<String> names = new ArrayList<>();
        methods.forEach(mi -> names.add(mi.name()));
        return String.join("", names.stream().sorted().toList());
    }

    private static final String[] ALTERNATING = {"a", "b", "a", "b", "a", "b", "a", "b"};

    @DisplayName("the second time that a state comes back, the causes grow, and then they stay")
    @Test
    public void on() {
        assertEquals(List.of("a", "b", "a", "b", "ab", "ab", "ab", "ab"), causesAfter(true, ALTERNATING));
    }

    @DisplayName("without it, they alternate")
    @Test
    public void off() {
        assertEquals(List.of(ALTERNATING), causesAfter(false, ALTERNATING));
    }

    @DisplayName("causes that change without coming back are left alone, also when they shrink")
    @Test
    public void converging() {
        String[] passes = {"abc", "ab", "a", "ac", "c", "c"};
        assertEquals(List.of(passes), causesAfter(true, passes));
    }
}
