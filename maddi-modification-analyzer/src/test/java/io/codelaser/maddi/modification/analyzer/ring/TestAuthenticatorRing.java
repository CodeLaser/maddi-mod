package io.codelaser.maddi.modification.analyzer.ring;

import io.codelaser.maddi.callgraph.ComputeAnalysisOrder;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.graph.G;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

/*
 The ring left on Jenkins with LATESTWINSCOUNTS after collapse (2026-12-02): QueueItemAuthenticator's four bridge
 methods, authenticate/authenticate2 on an Item and on a Task, each delegating to the others by what a subclass
 overrides, with toSpring/fromSpring wrapping the result (TestWrapUnwrapRing's shape) and a new WaitingItem made from
 the task. On Jenkins the return value's 'delegate.delegate[.delegate]' facts rotate with period 3.
 */
@EnabledIfEnvironmentVariable(named = "LINKCHURN", matches = ".+", disabledReason = "CodeLaser/maddi-mod#158: a reproduction that prints; run with LATESTWINSCOUNTS=1 LINKCHURN=1")
public class TestAuthenticatorRing extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.security.Principal;
            import javax.security.auth.x500.X500Principal;
            import javax.security.auth.kerberos.KerberosPrincipal;
            public class Q {
                interface Acegi {
                    Object principal();
                    static Acegi fromSpring(Principal a) {
                        if (a == SYSTEM2) return SYSTEM;
                        if (a instanceof KerberosPrincipal) return new AcegiAnon((KerberosPrincipal) a);
                        if (a instanceof X500Principal) return new AcegiUpat((X500Principal) a);
                        if (a instanceof SpringImpl) return ((SpringImpl) a).delegate;
                        return new Acegi() {
                            @Override public Object principal() { return a.getName(); }
                        };
                    }
                    default Principal toSpring() { return new SpringImpl(this); }
                }
                static final class SpringImpl implements Principal {
                    final Acegi delegate;
                    SpringImpl(Acegi delegate) { this.delegate = delegate; }
                    @Override public String getName() { return String.valueOf(delegate.principal()); }
                }
                static class AcegiUpat implements Acegi {
                    private final X500Principal delegate;
                    AcegiUpat(X500Principal delegate) { this.delegate = delegate; }
                    @Override public Object principal() { return delegate.getName(); }
                }
                static class AcegiAnon implements Acegi {
                    private final KerberosPrincipal delegate;
                    AcegiAnon(KerberosPrincipal delegate) { this.delegate = delegate; }
                    @Override public Object principal() { return delegate.getName(); }
                }
                static final Principal SYSTEM2 = new X500Principal("CN=SYSTEM");
                static final Acegi SYSTEM = new AcegiUpat((X500Principal) SYSTEM2);

                interface Task { }
                static class Item {
                    final Task task;
                    Item(Task task) { this.task = task; }
                }
                static final class WaitingItem extends Item {
                    WaitingItem(Task task) { super(task); }
                }

                abstract static class Authenticator {
                    abstract boolean overrides(int which);
                    Principal authenticate2(Item item) {
                        if (overrides(1)) {
                            return authenticate2(item.task);
                        } else if (overrides(2)) {
                            Acegi a = authenticate(item.task);
                            return a != null ? a.toSpring() : null;
                        } else if (overrides(3)) {
                            Acegi a = authenticate(item);
                            return a != null ? a.toSpring() : null;
                        }
                        throw new UnsupportedOperationException();
                    }
                    Principal authenticate2(Task task) {
                        if (overrides(4)) {
                            return authenticate2(new WaitingItem(task));
                        } else if (overrides(3)) {
                            Acegi a = authenticate(new WaitingItem(task));
                            return a != null ? a.toSpring() : null;
                        } else if (overrides(2)) {
                            Acegi a = authenticate(task);
                            return a != null ? a.toSpring() : null;
                        }
                        throw new UnsupportedOperationException();
                    }
                    Acegi authenticate(Item item) {
                        Principal a = authenticate2(item);
                        return a != null ? Acegi.fromSpring(a) : null;
                    }
                    Acegi authenticate(Task task) {
                        Principal a = authenticate2(task);
                        return a != null ? Acegi.fromSpring(a) : null;
                    }
                }
            }
            """;

    @Test
    public void test() {
        TypeInfo x = javaInspector.parse("a.b.Q", INPUT);
        G<Info> graph = prepAnalyzer.doPrimaryTypesReturnGraph(Set.of(x));
        List<Info> ao = new ComputeAnalysisOrder().go(graph);
        IteratingAnalyzerImpl a = new IteratingAnalyzerImpl(javaInspector,
                new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(60).build());
        a.analyze(ao, graph);
        System.out.println("RING certified=" + a.certifiedWithoutFrozenValues());
    }
}
