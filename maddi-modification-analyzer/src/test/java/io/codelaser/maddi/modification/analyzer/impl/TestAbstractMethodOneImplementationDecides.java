package io.codelaser.maddi.modification.analyzer.impl;

import static io.codelaser.maddi.cst.impl.analysis.PropertyImpl.FLUENT_METHOD;
import static io.codelaser.maddi.cst.impl.analysis.PropertyImpl.INDEPENDENT_METHOD;
import static io.codelaser.maddi.cst.impl.analysis.PropertyImpl.INDEPENDENT_PARAMETER;
import static io.codelaser.maddi.cst.impl.analysis.PropertyImpl.UNMODIFIABLE_VIEW_METHOD;
import static io.codelaser.maddi.cst.impl.analysis.ValueImpl.BoolImpl.FALSE;
import static io.codelaser.maddi.cst.impl.analysis.ValueImpl.BoolImpl.TRUE;
import static io.codelaser.maddi.cst.impl.analysis.ValueImpl.IndependentImpl.DEPENDENT;
import static io.codelaser.maddi.cst.impl.analysis.ValueImpl.IndependentImpl.INDEPENDENT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.analysis.Property;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;

/**
 * An abstract method's verdict is the least of its implementations'. One implementation with the least verdict decides,
 * whichever comes first; an undecided one makes it wait only when there is none.
 */
public class TestAbstractMethodOneImplementationDecides extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.List;
            class X {
                interface I { List<String> get(List<String> in); }
                static class A implements I { public List<String> get(List<String> in) { return in; } }
                static class B implements I { public List<String> get(List<String> in) { return in; } }
            }
            """;

    private MethodInfo get(TypeInfo X, String type) {
        return X.findSubType(type).findUniqueMethod("get", 1);
    }

    private MethodInfo prepared() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        prepWork(X);
        // prepwork decides some of these itself
        for (String type : List.of("I", "A", "B")) {
            MethodInfo get = get(X, type);
            for (Property p : List.of(INDEPENDENT_METHOD, FLUENT_METHOD, UNMODIFIABLE_VIEW_METHOD)) {
                get.analysis().removeIf(p::equals);
            }
            get.parameters().getFirst().analysis().removeIf(INDEPENDENT_PARAMETER::equals);
        }
        return get(X, "I");
    }

    private void fold(MethodInfo abstractMethod) {
        new AbstractMethodAnalyzerImpl(new IteratingAnalyzerImpl.ConfigurationBuilder().build(), new AtomicInteger(),
                new ArrayList<>(), new EventualCluster(), new ContractResolution(runtime))
                .go(false, List.of(abstractMethod));
    }

    @Test
    public void theLeastVerdictDecidesA() {
        theLeastVerdictDecides("A");
    }

    @Test
    public void theLeastVerdictDecidesB() {
        theLeastVerdictDecides("B");
    }

    private void theLeastVerdictDecides(String decided) {
        MethodInfo abstractGet = prepared();
        MethodInfo get = get(abstractGet.primaryType(), decided);
        get.analysis().set(INDEPENDENT_METHOD, DEPENDENT);
        get.parameters().getFirst().analysis().set(INDEPENDENT_PARAMETER, DEPENDENT);
        get.analysis().set(FLUENT_METHOD, FALSE);
        get.analysis().set(UNMODIFIABLE_VIEW_METHOD, FALSE);

        fold(abstractGet);

        assertEquals(DEPENDENT, abstractGet.analysis().getOrNull(INDEPENDENT_METHOD, ValueImpl.IndependentImpl.class));
        assertEquals(DEPENDENT, abstractGet.parameters().getFirst().analysis()
                .getOrNull(INDEPENDENT_PARAMETER, ValueImpl.IndependentImpl.class));
        assertEquals(FALSE, abstractGet.analysis().getOrNull(FLUENT_METHOD, ValueImpl.BoolImpl.class));
        assertEquals(FALSE, abstractGet.analysis().getOrNull(UNMODIFIABLE_VIEW_METHOD, ValueImpl.BoolImpl.class));
    }

    @Test
    public void otherwiseAnUndecidedOneMakesItWaitA() {
        otherwiseAnUndecidedOneMakesItWait("A");
    }

    @Test
    public void otherwiseAnUndecidedOneMakesItWaitB() {
        otherwiseAnUndecidedOneMakesItWait("B");
    }

    private void otherwiseAnUndecidedOneMakesItWait(String decided) {
        MethodInfo abstractGet = prepared();
        MethodInfo get = get(abstractGet.primaryType(), decided);
        get.analysis().set(INDEPENDENT_METHOD, INDEPENDENT);
        get.parameters().getFirst().analysis().set(INDEPENDENT_PARAMETER, INDEPENDENT);
        get.analysis().set(FLUENT_METHOD, TRUE);
        get.analysis().set(UNMODIFIABLE_VIEW_METHOD, TRUE);

        fold(abstractGet);

        assertNull(abstractGet.analysis().getOrNull(INDEPENDENT_METHOD, ValueImpl.IndependentImpl.class));
        assertNull(abstractGet.parameters().getFirst().analysis()
                .getOrNull(INDEPENDENT_PARAMETER, ValueImpl.IndependentImpl.class));
        assertNull(abstractGet.analysis().getOrNull(FLUENT_METHOD, ValueImpl.BoolImpl.class));
        assertNull(abstractGet.analysis().getOrNull(UNMODIFIABLE_VIEW_METHOD, ValueImpl.BoolImpl.class));
    }
}
