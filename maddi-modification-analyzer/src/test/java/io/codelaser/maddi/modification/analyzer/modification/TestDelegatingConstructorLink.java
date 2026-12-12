package io.codelaser.maddi.modification.analyzer.modification;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl;

/**
 * CodeLaser/maddi-mod#150: a constructor that delegates with {@code this(..)} to the constructor storing an argument
 * in a field must link that argument to the field, as the storing constructor does; so must an explicit
 * {@code super(..)}. Both with the reachability pass, where the issue was found, and without: there the fixpoint
 * missed even mkV, because a callee summary with a modified set and no links ({@code fix()}: this, this.p) was taken
 * for empty and its modifications were not carried over to the receiver; and mkSub, because the inherited field's
 * {@code this{Base}.p} was not translated onto the receiver with the callee's own {@code this}.
 */
public class TestDelegatingConstructorLink extends CommonTest {


    @Language("java")
    private static final String INPUT = """
            package a.b;
            class X {
                static final class Proc { private int n; void set(int v) { n = v; } }
                static final class V {
                    private final int i;
                    private final Proc p;
                    V(int i, Proc p) { this.i = i; this.p = p; }
                    void fix() { if (p != null) p.set(i); }
                }
                static final class W {
                    private final Proc p;
                    W(int i, Proc p) { this(i, p, 0); }
                    W(int i, Proc p, int x) { this.p = p; }
                    void fix() { if (p != null) p.set(1); }
                }
                static class Base {
                    protected final Proc p;
                    Base(Proc p) { this.p = p; }
                }
                static final class Sub extends Base {
                    Sub(int i, Proc p) { super(p); }
                    void fix() { if (p != null) p.set(2); }
                }
                static final class User {
                    private final Proc proc;
                    User(Proc proc) { this.proc = proc; }
                    int mkV() { new V(1, proc).fix(); return 0; }
                    int mkW() { new W(1, proc).fix(); return 0; }
                    int mkSub() { new Sub(1, proc).fix(); return 0; }
                }
            }
            """;

    @Test
    public void reachability() {
        test(true);
    }

    @Test
    public void fixpoint() {
        test(false);
    }

    private void test(boolean reachability) {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10)
                .setModificationViaReachability(reachability)
                .build()).analyze(ao);
        // the delegating constructors carry the storing constructor's link, as the storing constructors themselves
        // do: 1:p→this*.p, without '*' on p. A constructor call applies only what the callee's body does to a
        // parameter (#218, ec944c95a); storing p in a field that is modified later is carried by the link and by
        // the parameter's own verdict, not by the summary's modified set
        assertEquals("[-, 1:p→this*.p] --> -", links(X.findSubType("W").findConstructor(2)));
        assertEquals("[-, 1:p→this*.p] --> -", links(X.findSubType("Sub").findConstructor(2)));
        TypeInfo user = X.findSubType("User");
        String actual = "mkV=" + user.findUniqueMethod("mkV", 0).isNonModifying()
                        + " mkW=" + user.findUniqueMethod("mkW", 0).isNonModifying()
                        + " mkSub=" + user.findUniqueMethod("mkSub", 0).isNonModifying();
        assertEquals("mkV=false mkW=false mkSub=false", actual);
    }

    private static String links(MethodInfo methodInfo) {
        return String.valueOf(methodInfo.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                MethodLinkedVariablesImpl.class));
    }
}
