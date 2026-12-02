package io.codelaser.maddi.modification.analyzer;

import static io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.METHOD_LINKS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.analysis.PropertyValueMap;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.link.impl.LinkComputerImpl;
import io.codelaser.maddi.modification.prepwork.ClearDerived;
import io.codelaser.maddi.modification.prepwork.io.AnalysisFingerprint;

/**
 * CodeLaser/maddi-mod#171: a consumer that runs the link computer over an analysis order, clears the order
 * ({@code ClearDerived}) and then analyses it gets a cold analysis' verdicts only when it also clears what the link
 * computer wrote outside the order ({@link LinkComputer#clearWritten()}): the summaries of the callees in other types.
 */
public class TestLinkFirstThenAnalyze extends CommonTest {

    // B is outside the analysis order: the order is A's only. A's methods call into B.
    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            public class A {
                static class B {
                    private final List<String> items = new ArrayList<>();
                    static B make(String s) { B b = new B(); b.items.add(s); return b; }
                    List<String> items() { return items; }
                    B copy() { B b = new B(); b.items.addAll(items); return b; }
                }
                private final B b1;
                private final B b2;
                A(String s) { b1 = B.make(s); b2 = b1.copy(); }
                List<String> first() { return b1.items(); }
                B second() { return b2.copy(); }
            }
            """;

    private enum Mode {COLD, LINKED, LINKED_CLEARED}

    private List<String> run(Mode mode) throws Exception {
        beforeEach();
        TypeInfo A = javaInspector.parse("a.b.A", INPUT);
        List<Info> all = prepWork(A);
        TypeInfo B = A.findSubType("B");
        List<Info> order = all.stream().filter(i -> !isInside(i, B)).toList();
        if (mode != Mode.COLD) {
            LinkComputer lc = new LinkComputerImpl(javaInspector, LinkComputer.Options.PRODUCTION);
            for (Info info : order) {
                if (info instanceof MethodInfo mi) mi.analysis().getOrCreate(METHOD_LINKS, () -> lc.doMethod(mi));
            }
            order.forEach(ClearDerived::element);
            if (mode == Mode.LINKED_CLEARED) lc.clearWritten();
        }
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(20).build()).analyze(order);
        List<String> lines = new ArrayList<>();
        for (Info info : order) {
            lines.add(dump(info.fullyQualifiedName(), info.analysis()));
            if (info instanceof MethodInfo mi) {
                mi.parameters().forEach(pi -> lines.add(dump(pi.fullyQualifiedName(), pi.analysis())));
            }
        }
        return lines;
    }

    private static boolean isInside(Info info, TypeInfo type) {
        TypeInfo owner = switch (info) {
            case TypeInfo ti -> ti;
            case MethodInfo mi -> mi.typeInfo();
            case io.codelaser.maddi.cst.api.info.FieldInfo fi -> fi.owner();
            default -> null;
        };
        return owner != null && (owner == type || owner.isEnclosedIn(type));
    }

    private static String dump(String name, PropertyValueMap map) {
        return name + " " + map.propertyValueStream()
                .filter(pv -> AnalysisFingerprint.ANALYZER_OUTPUT_ONLY.test(pv.property()))
                .map(pv -> pv.property().key() + "=" + pv.value())
                .collect(Collectors.toCollection(TreeSet::new));
    }

    @Test
    public void test() throws Exception {
        List<String> cold = run(Mode.COLD);
        List<String> linked = run(Mode.LINKED);
        List<String> cleared = run(Mode.LINKED_CLEARED);
        // the leak: B's summaries, computed with PRODUCTION's created-object tracking, are taken as computed
        assertNotEquals(String.join("\n", cold), String.join("\n", linked));
        assertEquals(String.join("\n", cold), String.join("\n", cleared));
    }
}
