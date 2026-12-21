package io.codelaser.maddi.modification.analyzer.modification;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.IteratingAnalyzer;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * CodeLaser/maddi-mod#218, plan (a) step 1: the escape routes of a constructed holder. A constructor call modifies an
 * argument only when the constructor's body modifies the parameter; a later modification of the new object reaches
 * the argument through the object's links. So every route by which 'new Box(a)' can escape must keep those links,
 * or the argument reads unmodified where it is not. Each driver below builds the holder, lets it escape and modifies
 * it, here or in a callee: its 'a' is modified. The controls only read: unmodified.
 * <p>
 * Measured 2026-12-15, the same with and without the #218 rule (NOCONSTRUCTORBODYONLY): in one pass nothing marks a
 * constructor parameter from its field, so the links are the only route, and they lose the object in 11 drivers:
 * <ul>
 *     <li>an element of a container, modified after a read from it: localList, localMap, array, singleton, viaOut
 *     (a modification of an element read from a container does not reach its known elements, #26; fixed);</li>
 *     <li>a holder in a holder, modified by the outer one's method or through its getter: outerField, outerGetter
 *     (fixed: the new object's temporary and the group's other members are spelled alike, NORESPELLTEMP);</li>
 *     <li>captured by a lambda or an anonymous class, or handed to one: lambda, anonymous, consumer, viaTask (#43;
 *     fixed).</li>
 * </ul>
 * Production reaches all of them through the reachability pass's field-to-parameter edge, and with it the three
 * controls, which only read. The expectations pin both as they are; IDEAL is where both should end up.
 */
public class TestConstructorArgumentEscapes extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            import java.util.function.*;
            class X {
                static class Box {
                    private final List<String> lines;
                    Box(List<String> lines) { this.lines = lines; }
                    void add(String s) { lines.add(s); }
                    int size() { return lines.size(); }
                }
                static class Outer {
                    private final Box box;
                    Outer(Box box) { this.box = box; }
                    Box box() { return box; }
                    void add(String s) { box.add(s); }
                }
                static class Holder {
                    private Box box;
                    void set(List<String> a) { box = new Box(a); }
                    void use() { box.add("x"); }
                }
                static Box shared;

                static void local(List<String> a) { Box b = new Box(a); b.add("x"); }
                static void inline(List<String> a) { new Box(a).add("x"); }
                static void localList(List<String> a) {
                    List<Box> l = new ArrayList<>(); l.add(new Box(a)); l.get(0).add("x");
                }
                static void localMap(List<String> a) {
                    Map<String, Box> m = new HashMap<>(); m.put("k", new Box(a)); m.get("k").add("x");
                }
                static void array(List<String> a) { Box[] arr = { new Box(a) }; arr[0].add("x"); }
                static void singleton(List<String> a) { Collections.singletonList(new Box(a)).get(0).add("x"); }
                static void optional(List<String> a) { Optional.of(new Box(a)).get().add("x"); }
                static void outerField(List<String> a) { Outer o = new Outer(new Box(a)); o.add("x"); }
                static void outerGetter(List<String> a) { Outer o = new Outer(new Box(a)); o.box().add("x"); }
                static void outerLocal(List<String> a) { Box b = new Box(a); Outer o = new Outer(b); o.add("x"); }
                static void outerDirect(List<String> a) { Outer o = new Outer(new Box(a)); o.box.add("x"); }
                static void lambda(List<String> a) { Box b = new Box(a); Runnable r = () -> b.add("x"); r.run(); }
                static void anonymous(List<String> a) {
                    Box b = new Box(a);
                    Runnable r = new Runnable() { public void run() { b.add("x"); } };
                    r.run();
                }
                static void consumer(List<String> a) { Consumer<Box> c = bx -> bx.add("x"); c.accept(new Box(a)); }

                static Box wrap(List<String> a) { return new Box(a); }
                static void viaReturn(List<String> a) { wrap(a).add("x"); }
                static void put(List<String> a, List<Box> out) { out.add(new Box(a)); }
                static void viaOut(List<String> a) { List<Box> o = new ArrayList<>(); put(a, o); o.get(0).add("x"); }
                static Runnable task(List<String> a) { Box b = new Box(a); return () -> b.add("x"); }
                static void viaTask(List<String> a) { task(a).run(); }
                static void toShared(List<String> a) { shared = new Box(a); }
                static void useShared() { shared.add("x"); }
                static void viaHolder(List<String> a) { Holder h = new Holder(); h.set(a); h.use(); }

                static int readLocal(List<String> a) { Box b = new Box(a); return b.size(); }
                static int readOuter(List<String> a) { return new Outer(new Box(a)).box().size(); }
                static int readList(List<String> a) { List<Box> l = new ArrayList<>(); l.add(new Box(a)); return l.get(0).size(); }
            }
            """;

    private static final List<String> DRIVERS = List.of("local", "inline", "localList", "localMap", "array",
            "singleton", "optional", "outerField", "outerGetter", "outerLocal", "outerDirect", "lambda", "anonymous", "consumer", "viaReturn",
            "viaOut", "viaTask", "toShared", "viaHolder", "readLocal", "readOuter", "readList");

    static final String IDEAL = "local=M inline=M localList=M localMap=M array=M singleton=M optional=M"
                                + " outerField=M outerGetter=M outerLocal=M outerDirect=M lambda=M anonymous=M consumer=M"
                                + " viaReturn=M viaOut=M viaTask=M toShared=M viaHolder=M readLocal=U readOuter=U"
                                + " readList=U";

    /*
     Since 2026-12-15 (WriteLinksAndModification, ExpressionVisitor): the holder in a holder (respellTemporaries,
     modifiedAsGroupSibling: NORESPELLTEMP), a field of a co-element and the object graph of a container's elements
     (modifiedElementFields: NOCOELEMENTFIELD), an array initializer's elements (NOINITIALIZERLINKS), a field of a
     captured local (LinkComputerImpl.fieldOfCaptured: NOCAPTUREDFIELDS), a known lambda applied through a standard
     SAM (ExpressionVisitor.appliedLambdaParameters: NOAPPLIEDLAMBDA), a lambda returned by a callee and run in a
     chain (NOSAMCHAINMARKS). One pass now agrees with production on every route.
     */
    private static final String ONE_PASS = "local=M inline=M localList=M localMap=M array=M singleton=M optional=M"
                                           + " outerField=M outerGetter=M outerLocal=M outerDirect=M lambda=M"
                                           + " anonymous=M consumer=M viaReturn=M viaOut=M viaTask=M toShared=M"
                                           + " viaHolder=M readLocal=U readOuter=U readList=U";

    /*
     Production (the pass, ShadowModificationPass): the same as one pass since #263 (constructorBodyOnly,
     seedStatementLevelParameterModifications). With gate SHADOWCTORVERDICT the constructor's verdict marks every
     argument, the read controls too.
     */
    private static final String PRODUCTION_VERDICT = "local=M inline=M localList=M localMap=M array=M singleton=M"
                                                     + " optional=M outerField=M outerGetter=M outerLocal=M"
                                                     + " outerDirect=M lambda=M anonymous=M consumer=M viaReturn=M"
                                                     + " viaOut=M viaTask=M toShared=M viaHolder=M readLocal=M"
                                                     + " readOuter=M readList=M";
    private static final String PRODUCTION = System.getenv("SHADOWCTORVERDICT") != null ? PRODUCTION_VERDICT
            : ONE_PASS;

    @Test
    public void onePass() {
        assertEquals(ONE_PASS, run(new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(30)
                .setFinishPessimistically(true).build()));
    }

    @Test
    public void production() {
        assertEquals(PRODUCTION, run(new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(30)
                .setModificationViaReachability(true).setFinishPessimistically(true).build()));
    }

    private String run(IteratingAnalyzer.Configuration configuration) {
        TypeInfo x = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(x);
        new IteratingAnalyzerImpl(javaInspector, configuration).analyze(ao);
        return DRIVERS.stream().map(n -> {
            MethodInfo m = x.findUniqueMethod(n, 1);
            return n + "=" + (m.parameters().getFirst().isUnmodified() ? "U" : "M");
        }).collect(Collectors.joining(" "));
    }
}
