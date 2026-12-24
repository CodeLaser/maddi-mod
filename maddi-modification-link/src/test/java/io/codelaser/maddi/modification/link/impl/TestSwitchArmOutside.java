package io.codelaser.maddi.modification.link.impl;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CodeLaser/maddi-mod#285: a switch expression with an arm per class, each making an object of another class, trino's
 * TranslationMap.translate. The parts of one arm's object were linked to those of every other's.
 */
public class TestSwitchArmOutside extends CommonTest {

    private final boolean before = ExpressionVisitor.switchArmOutside;
    private final boolean fewBefore = ExportCollapse.FEW_CREATED;

    @AfterEach
    public void reset() {
        ExpressionVisitor.switchArmOutside = before;
        ExportCollapse.FEW_CREATED = fewBefore;
    }

    private static String source(String pkg, int arms) {
        StringBuilder types = new StringBuilder();
        StringBuilder entries = new StringBuilder();
        StringBuilder methods = new StringBuilder();
        for (int i = 0; i < arms; i++) {
            types.append("static class T%d implements Tree { Tree l, r; }\n".formatted(i));
            types.append("static class I%1$d implements Ir { int t; Ir a%1$d, b%1$d; java.util.List<Ir> args%1$d; Ir given%1$d; public void touch() { t++; } I%1$d(Ir a, Ir b, Ir g) { a%1$d = a; b%1$d = b; given%1$d = g; args%1$d = java.util.List.of(a, b); } }\n".formatted(i));
            entries.append("case T%d e -> tr(e, given);\n".formatted(i));
            methods.append("Ir tr(T%1$d e, Ir given) { return new I%1$d(tr(e.l, given), tr(e.r, given), given); }\n".formatted(i));
        }
        return "package " + pkg + ";\nclass X {\n interface Tree { }\n interface Ir { void touch(); }\n" + types
               + "Ir tr(Tree x, Ir given) { return switch (x) {\n" + entries + "default -> throw new RuntimeException(); }; }\n"
               + methods + "}\n";
    }

    // trino's: what is found in a map, or else made of the parts, by methods that come back to the switch
    private static String recursive(String pkg, int arms) {
        StringBuilder types = new StringBuilder();
        StringBuilder entries = new StringBuilder();
        StringBuilder methods = new StringBuilder();
        for (int i = 0; i < arms; i++) {
            types.append("static class T%1$d implements Tree { int t; public void touch() { t++; } Tree l, r; T%1$d(Tree l, Tree r) { this.l = l; this.r = r; } Tree l() { return l; } Tree r() { return r; } }\n".formatted(i));
            types.append("static class I%1$d implements Ir { int t; public void touch() { t++; } Ir a%1$d, b%1$d; java.util.List<Ir> args%1$d; I%1$d(Ir a, Ir b) { this.a%1$d = a; this.b%1$d = b; this.args%1$d = java.util.List.of(a, b); } }\n".formatted(i));
            entries.append("case T%d e -> tr(e);\n".formatted(i));
            methods.append("Ir tr(T%1$d e) { return new I%1$d(tr(e.l()), tr(e.r())); }\n".formatted(i));
        }
        return "package " + pkg + ";\nclass X {\n interface Tree { void touch(); }\n interface Ir { void touch(); }\n" + types
               + "java.util.Map<Tree, Ir> map;\nIr tr(Tree x) { Ir f = map.get(x); if (f != null) return f; return switch (x) {\n"
               + entries + "default -> throw new RuntimeException(); }; }\n" + methods + "}\n";
    }

    private record Computed(String links, long work) {
    }

    private Computed compute(String pkg, String source, boolean outside) {
        ExpressionVisitor.switchArmOutside = outside;
        TypeInfo X = javaInspector.parse(pkg + ".X", source);
        new PrepAnalyzer(runtime).doPrimaryType(X);
        X.subTypes().forEach(t -> t.constructorAndMethodStream().filter(m -> !m.isAbstract())
                .forEach(m -> store(new LinkComputerImpl(javaInspector), m)));
        MethodInfo tr = X.methods().getFirst();
        Computed computed = null;
        // as in an analysis: in the second round the summaries of the arms' methods are there
        for (int round = 0; round < 3; round++) {
            LinkComputerImpl linkComputer = new LinkComputerImpl(javaInspector,
                    new LinkComputer.Options.Builder().setTrackObjectCreations(true).build());
            linkComputer.recordWork();
            X.methods().forEach(m -> store(linkComputer, m));
            computed = new Computed(tr.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                    MethodLinkedVariablesImpl.class).toString(), linkComputer.workOf().get(tr.fullyQualifiedName()).work());
        }
        return computed;
    }

    private static void store(LinkComputerImpl linkComputer, MethodInfo methodInfo) {
        methodInfo.analysis().overwrite(MethodLinkedVariablesImpl.METHOD_LINKS, linkComputer.doMethod(methodInfo));
    }

    @DisplayName("what comes from outside stays, the parts of different arms are not linked")
    @Test
    public void links() {
        assertEquals("""
                [-, -] --> tr.given0→Λtr.given1,tr.given0←Λ1:given,tr.given0≺oc:10-14:10-25|13-32,\
                tr.given0≺oc:11-14:11-25|14-32,tr.given1→Λtr.given0,tr.given1←Λ1:given,tr.given1≺oc:10-14:10-25|13-32,\
                tr.given1≺oc:11-14:11-25|14-32,tr←oc:10-14:10-25|13-32,tr←oc:11-14:11-25|14-32\
                """, compute("a.b", source("a.b", 2), true).links);
    }

    @DisplayName("50 arms, far from the ceiling")
    @Test
    public void work() {
        long work = compute("a.c", recursive("a.c", 50), true).work;
        assertTrue(work < 100_000, "work " + work);
        long eight = compute("a.d", recursive("a.d", 8), false).work;
        assertTrue(eight > work, "without it, 8 arms take " + eight + ", 50 with it " + work);
    }

    private static java.util.Set<String> created(String links) {
        return java.util.regex.Pattern.compile("oc:[^,\\]*]+").matcher(links).results()
                .map(java.util.regex.MatchResult::group).collect(java.util.stream.Collectors.toSet());
    }

    @DisplayName("a summary with many created objects names two")
    @Test
    public void fewCreated() {
        ExportCollapse.FEW_CREATED = false;
        String all = compute("a.e", source("a.e", 12), true).links;
        assertEquals(12, created(all).size());
        ExportCollapse.FEW_CREATED = true;
        String few = compute("a.f", source("a.f", 12), true).links;
        assertEquals(2, created(few).size());
        // the result is still a new object, and has what was given
        assertTrue(few.contains("tr←oc:"), few);
        assertTrue(few.contains("tr.given11←Λ1:given"), few);
        // eight or fewer: as they are
        assertEquals(8, created(compute("a.g", source("a.g", 8), true).links).size());
    }
}
