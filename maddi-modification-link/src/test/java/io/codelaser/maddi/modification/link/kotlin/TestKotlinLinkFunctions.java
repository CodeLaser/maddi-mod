package io.codelaser.maddi.modification.link.kotlin;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.expression.Lambda;

/*
 Function types and lambdas. A Kotlin function type is kotlin.jvm.functions.FunctionN: the Java twins that take a
 Function1 or a java.util.function type link exactly as Kotlin does (CodeLaser/maddi-mod#13). What Kotlin's
 lambdas can do and Java's cannot: return from the enclosing function (CodeLaser/maddi#65) and assign an enclosing `var` (CodeLaser/maddi#72, now a
 Ref holder, whose write reaches the creator since CodeLaser/maddi#94).
 */
public class TestKotlinLinkFunctions extends CommonKotlinLinkTest {

    @Language("kotlin")
    private static final String KOTLIN = """
            package k
            class X {
                fun apply(f: (StringBuilder) -> Unit, s: StringBuilder) { f(s) }
                fun applyR(f: (StringBuilder) -> StringBuilder, s: StringBuilder): StringBuilder = f(s)
                fun applyConsumer(f: (StringBuilder) -> Unit, s: StringBuilder) { f(s) }
                fun applyFunction(f: (StringBuilder) -> StringBuilder, s: StringBuilder): StringBuilder = f(s)
                fun find(xs: List<StringBuilder>): StringBuilder? { xs.forEach { if (it.isEmpty()) return it }; return null }
                fun findMap(xs: List<StringBuilder>): StringBuilder? { xs.map { if (it.isEmpty()) return it; it.length }; return null }
                fun findNested(xss: List<List<StringBuilder>>): StringBuilder? { xss.forEach { xs -> xs.forEach { if (it.isEmpty()) return it } }; return null }
                fun captured(xs: List<StringBuilder>): StringBuilder? { var r: StringBuilder? = null; xs.forEach { r = it }; return r }
                // a function value: forEach stays the stdlib call (a literal in place is lowered into a loop, maddi-mod#145)
                fun capturedFn(xs: List<StringBuilder>): StringBuilder? { var r: StringBuilder? = null; val f: (StringBuilder) -> Unit = { r = it }; xs.forEach(f); return r }
            }
            """;

    @Language("java")
    private static final String JAVA = """
            package j;
            import java.util.List;
            import java.util.function.Consumer;
            import java.util.function.Function;
            import kotlin.Unit;
            import kotlin.jvm.functions.Function1;
            class X {
                void apply(Function1<StringBuilder, Unit> f, StringBuilder s) { f.invoke(s); }
                StringBuilder applyR(Function1<StringBuilder, StringBuilder> f, StringBuilder s) { return f.invoke(s); }
                void applyConsumer(Consumer<StringBuilder> f, StringBuilder s) { f.accept(s); }
                StringBuilder applyFunction(Function<StringBuilder, StringBuilder> f, StringBuilder s) { return f.apply(s); }
                StringBuilder find(List<StringBuilder> xs) { for (StringBuilder x : xs) { if (x.isEmpty()) return x; } return null; }
                StringBuilder captured(List<StringBuilder> xs) { StringBuilder r = null; for (StringBuilder x : xs) { r = x; } return r; }
                StringBuilder capturedRef(List<StringBuilder> xs) { kotlin.jvm.internal.Ref.ObjectRef<StringBuilder> r = new kotlin.jvm.internal.Ref.ObjectRef<>(); r.element = null; xs.forEach(x -> { r.element = x; }); return r.element; }
                StringBuilder capturedRef1(List<StringBuilder> xs) { kotlin.jvm.internal.Ref.ObjectRef<StringBuilder> r = new kotlin.jvm.internal.Ref.ObjectRef<>(); r.element = xs.get(0); return r.element; }
                StringBuilder capturedLoopInit(List<StringBuilder> xs, StringBuilder a) { StringBuilder r = a; for (StringBuilder x : xs) { r = x; } return r; }
                StringBuilder capturedRefInit(List<StringBuilder> xs, StringBuilder a) { kotlin.jvm.internal.Ref.ObjectRef<StringBuilder> r = new kotlin.jvm.internal.Ref.ObjectRef<>(); r.element = a; xs.forEach(x -> { r.element = x; }); return r.element; }
                StringBuilder[] capturedArr(List<StringBuilder> xs) { StringBuilder[] r = new StringBuilder[1]; xs.forEach(x -> { r[0] = x; }); return r; }
            }
            """;

    private static Parsed p;

    @BeforeAll
    public static void beforeAll() {
        p = link(KOTLIN, JAVA);
    }

    /* Kotlin's `f(s)` is `f.invoke(s)` on a Function1, and links as the Java code calling the same interface */
    @Test
    public void functionTypeAsJavaFunction1() {
        p.assertSameAsJava("apply");
        p.assertSameAsJava("applyR");
        assertEquals("[0:f*↗$_afi0, -] --> -", p.kotlinLinks("apply"));
    }

    /*
     Kotlin's function types are STANDARD functional interfaces to the engine, like java.util.function
     (CodeLaser/maddi-mod#13, formerly CodeLaser/maddi#80; `FunctionTypes`, gate KFNCUSTOM restores the custom path). The argument is
     not modified and the call is an applied-functional-interface link, resolved where the lambda is known; the
     result comes FROM the applied function. Before, `s` read as modified and flowing into `f`'s hidden content, and
     `applyFunction`'s result pointed into `f`.
     */
    @Test
    public void functionTypeVersusJavaUtilFunction() {
        assertEquals("[0:f*↗$_afi0, -] --> -", p.javaLinks("applyConsumer"));
        p.assertSameAsJava("applyConsumer");
        assertEquals("[0:f*↗$_afi0, -] --> applyFunction←$_afi0,applyFunction↖Λ0:f*", p.javaLinks("applyFunction"));
        p.assertSameAsJava("applyFunction");
    }

    /*
     `return it` inside forEach returns from `find` (CodeLaser/maddi-mod#11, formerly CodeLaser/maddi#65). The lambda links its
     parameter to find's return variable ('0:it → find'), and applying it to the elements of xs lifts that to
     'find ∈ xs.§$s', as the Java loop's `return x` does. Before, the value went to the lambda's own (Unit) return
     variable and `find` read as linked to nothing: an independence claim on it would have been wrong. The two
     sides differ only in the number of the `null` constant's marker.
     Since maddi-mod#145 a `forEach` with a literal in place is lowered into the loop kotlinc inlines, so `find` links
     exactly as the Java loop does, the `∩` on the `null` constant included.
     */
    @Test
    public void nonLocalReturn() {
        assertEquals("[0:xs.§es∋$_ce2] --> find∩$_ce2,find←$_ce2,find∈0:xs.§es", p.javaLinks("find"));
        assertEquals("[0:xs.§es∋$_ce3] --> find∩$_ce3,find←$_ce3,find∈0:xs.§es", p.kotlinLinks("find"));
    }

    /*
     Through two lambdas (exitLevels() == 2: the inner `return it` leaves both forEach lambdas): the inner
     application lifts '0:it → findNested' onto the outer lambda's parameter ('0:xs.§$s ∋ findNested'), and the outer
     application translates that face onto the elements of xss.

     ⛔ Through a FUNCTION-shaped application (`map`: the lambda has a result): Kotlin's `map` is a static extension,
     so the lifting engine has no object whose elements the lambda is applied to (CodeLaser/maddi#78 territory: the same
     reason `xs.map { it }` links its result to nothing), and the returned value is lost. Still unsound; pinned.
     */
    @Test
    public void nonLocalReturnShapes() {
        // two nested loops since maddi-mod#145: the return lands in the flattened elements of xss
        assertEquals("[-] --> findNested∩$_ce5,findNested←$_ce5,findNested≤0:xss.§ess",
                p.kotlinLinks("findNested"));
        assertEquals("[-] --> -", p.kotlinLinks("findMap"));
    }

    /*
     The lambda assigns the enclosing `var r`: a Ref holder, `r.element = it`, as kotlinc compiles it (CodeLaser/maddi#72). A lambda's
     write through a captured holder -- a Ref field, an array element -- now reaches its creator (CodeLaser/maddi#94): the lambda's
     summary keeps its parameter's link to the closure variable, and a Consumer applied to a collection's elements
     stores one of them there. The Java holder forms link as the `for` loop does. A loop may not run, so it keeps the
     earlier value (`←$_ce0`, #72 4a), as the holder forms do (`←1:a`), at the price of an over-approximate parameter
     link (`0:xs.§$s∋$_ce0`, `1:a∈0:xs.§$s`).
     */
    @Test
    public void varAssignedInLambda() {
        assertEquals("[0:xs.§es∋$_ce0] --> captured←$_ce0,captured∈0:xs.§es", p.javaLinks("captured"));
        assertEquals("[-] --> capturedRef1∈0:xs.§es", p.javaLinks("capturedRef1"));
        assertEquals("[0:xs.§es∋$_ce1] --> capturedRef←$_ce1,capturedRef∈0:xs.§es,capturedRef.§m~0:xs.§m",
                p.javaLinks("capturedRef"));
        assertEquals("[-] --> capturedArr~0:xs.§es,capturedArr[0]∈0:xs.§es,capturedArr[0].§m~0:xs.§m", p.javaLinks("capturedArr"));
        assertEquals("[0:xs.§es∋1:a, 1:a∈0:xs.§es] --> capturedLoopInit←1:a,capturedLoopInit∈0:xs.§es," +
                     "capturedLoopInit.§m≡1:a.§m", p.javaLinks("capturedLoopInit"));
        assertEquals("[0:xs.§es∋1:a,0:xs.§m~1:a.§m, 1:a∈0:xs.§es,1:a.§m~0:xs.§m] --> capturedRefInit←1:a," +
                     "capturedRefInit∈0:xs.§es,capturedRefInit.§m←1:a.§m,capturedRefInit.§m~0:xs.§m",
                p.javaLinks("capturedRefInit"));
    }

    /*
     Kotlin's `forEach` is the stdlib's static extension CollectionsKt.forEach(Iterable, Function1<T, Unit>). Its
     derived contract roots the consumer at the receiver parameter as Java's Iterable.forEach roots it at 'this'
     (`0:$receiver.§ts⊇Λ1:action`), the call applies it with the first argument as the object, and a Unit-returning
     Function1 lifts as a Consumer (CodeLaser/maddi#94). A literal in place is lowered into a loop (maddi-mod#145), so the
     call is kept here with a function value: `capturedFn`.
     */
    @Test
    public void kotlinForEachIsContracted() {
        List<String> lambdaLinks = new ArrayList<>();
        p.kotlin("capturedFn").methodBody().visit(e -> {
            if (e instanceof Lambda l) lambdaLinks.add(p.links(l.methodInfo()));
            return true;
        });
        assertEquals("[[0:it.§m≡r*.element.§m,0:it→r*.element] --> -]", lambdaLinks.toString());
        assertEquals("[0:xs.§es∋$_ce1] --> capturedFn.§m~0:xs.§m,capturedFn←$_ce1,capturedFn∈0:xs.§es",
                p.kotlinLinks("capturedFn"));
    }
}
