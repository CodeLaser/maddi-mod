package io.codelaser.maddi.modification.analyzer.modification;

import java.util.List;
import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.link.impl.MethodModification;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * CodeLaser/maddi-mod#26: a function that modifies its argument, handed to a method in the sources. The object is modified
 * when that method applies the function to what the object holds; not when it keeps the function, or applies it to an
 * argument of the same call.
 */
public class TestFunctionToSourceMethod extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            import java.util.function.Consumer;
            class X {
                interface Visitable<T> { void visit(Consumer<T> c); }
                static class One<T> implements Visitable<T> {
                    private T t;
                    One(T t) { this.t = t; }
                    @Override public void visit(Consumer<T> c) { c.accept(t); }
                    void visitAgain(Consumer<T> c) { visit(c); }
                    void visitOther(T other, Consumer<T> c) { c.accept(other); }
                }
                static class Many<T> {
                    private final List<T> ts = new ArrayList<>();
                    void loop(Consumer<T> c) { for (T t : ts) { c.accept(t); } }
                    void library(Consumer<T> c) { ts.forEach(c); }
                    void lambda(Consumer<T> c) { ts.forEach(t -> c.accept(t)); }
                    void reference(Consumer<T> c) { ts.forEach(c::accept); }
                }
                static class Bus<T> {
                    private final List<Consumer<T>> listeners = new ArrayList<>();
                    private Consumer<T> last;
                    void subscribe(Consumer<T> c) { listeners.add(c); }
                    void set(Consumer<T> c) { last = c; }
                }
                interface Unknown<T> { void visit(Consumer<T> c); }

                static void viaInterface(Visitable<StringBuilder> v) { v.visit(sb -> sb.append("x")); }
                static void viaClass(One<StringBuilder> v) { v.visit(sb -> sb.append("x")); }
                static void viaSecond(One<StringBuilder> v) { v.visitAgain(sb -> sb.append("x")); }
                static void viaLoop(Many<StringBuilder> v) { v.loop(sb -> sb.append("x")); }
                static void viaLibrary(Many<StringBuilder> v) { v.library(sb -> sb.append("x")); }
                static void viaLambda(Many<StringBuilder> v) { v.lambda(sb -> sb.append("x")); }
                static void viaReference(Many<StringBuilder> v) { v.reference(sb -> sb.append("x")); }
                static void viaUnknown(Unknown<StringBuilder> v) { v.visit(sb -> sb.append("x")); }

                static void reads(One<StringBuilder> v) { v.visit(sb -> sb.length()); }
                static void other(One<StringBuilder> v, StringBuilder o) { v.visitOther(o, sb -> sb.append("x")); }
                static void subscribe(Bus<StringBuilder> v) { v.subscribe(sb -> sb.append("x")); }
                static void set(Bus<StringBuilder> v) { v.set(sb -> sb.append("x")); }
            }
            """;

    private final boolean before = MethodModification.SOURCE_ELEMENT_FUNCTION;

    @AfterEach
    public void reset() {
        MethodModification.SOURCE_ELEMENT_FUNCTION = before;
    }

    private String parameters(boolean on) {
        MethodModification.SOURCE_ELEMENT_FUNCTION = on;
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(30)
                .setModificationViaReachability(true).build()).analyze(ao);
        return X.methods().stream().map(m -> m.name() + m.parameters().stream()
                .map(p -> p.isUnmodified() ? " unmodified" : " modified").collect(Collectors.joining()) + "\n")
                .collect(Collectors.joining());
    }

    // subscribe, set: the bus itself changes, whatever the function does
    @DisplayName("a modifying function handed to a method in the sources")
    @Test
    public void on() {
        assertEquals("""
                viaInterface modified
                viaClass modified
                viaSecond modified
                viaLoop modified
                viaLibrary modified
                viaLambda modified
                viaReference modified
                viaUnknown modified
                reads unmodified
                other unmodified modified
                subscribe modified
                set modified
                """, parameters(true));
    }

    // viaReference: found by the deep verdict of c::accept, CodeLaser/maddi-mod#310. viaLoop, viaLambda: found because loop and
    // lambda count as modifying; with STOREDTOFUNCTION (CodeLaser/maddi-mod#349) they do not, and it is up to the caller, which is
    // what is switched off here
    @DisplayName("without it, the modification is missed")
    @Test
    public void off() {
        assertEquals("""
                viaInterface unmodified
                viaClass unmodified
                viaSecond unmodified
                viaLoop %1$s
                viaLibrary unmodified
                viaLambda %1$s
                viaReference modified
                viaUnknown modified
                reads unmodified
                other unmodified modified
                subscribe modified
                set modified
                """.formatted(Gate.isSet("NOSTOREDTOFUNCTION") ? "modified" : "unmodified"), parameters(false));
    }
}
