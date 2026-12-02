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
 CodeLaser/maddi-mod#158, the ring left on Jenkins with LATESTWINSCOUNTS and RVCOMPLETE (2026-12-02), reduced with
 TestScratchSubset to BasicHeaderAuthenticator's own six elements: authenticate2 and authenticate call each other,
 converting with toSpring/fromSpring, whose summaries are FIXED (computed outside the analysed set). Two stages
 mimic that: first everything but the bridge, then the bridge alone. With fromSpring analysed together with the
 bridge the ring does not appear (TestAuthenticatorRing).
 */
@EnabledIfEnvironmentVariable(named = "LINKCHURN", matches = ".+", disabledReason = "CodeLaser/maddi-mod#158: a reproduction that prints; run with LATESTWINSCOUNTS=1 RVCOMPLETE=1 LINKCHURN=1")
public class TestBridgeRing extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.security.Key;
            import javax.crypto.spec.SecretKeySpec;
            import javax.security.auth.kerberos.KerberosKey;
            public class B {
                interface Acegi {
                    Object principal();
                    Object credentials();
                    static Acegi fromSpring(Key a) {
                        java.util.Objects.requireNonNull(a);
                        if (a == ACL.SYSTEM2) return ACL.SYSTEM;
                        if (a instanceof KerberosKey) return new AcegiAnon((KerberosKey) a);
                        if (a instanceof SecretKeySpec) return new AcegiUpat((SecretKeySpec) a);
                        if (a instanceof SpringImpl) return ((SpringImpl) a).delegate;
                        return new Acegi() {
                            @Override public Object principal() { return a.getAlgorithm(); }
                            @Override public Object credentials() { return a.toString(); }
                            public Object details() { return a.hashCode(); }
                            public boolean authenticated() { return a.getEncoded() != null; }
                        };
                    }
                    default Key toSpring() { return new SpringImpl(this); }
                }
                static final class SpringImpl implements Key {
                    final Acegi delegate;
                    SpringImpl(Acegi delegate) { this.delegate = delegate; }
                    @Override public String getAlgorithm() { return String.valueOf(delegate.principal()); }
                    @Override public String getFormat() { return String.valueOf(delegate.credentials()); }
                    @Override public byte[] getEncoded() { return null; }
                }
                static class AcegiUpat implements Acegi {
                    private final SecretKeySpec delegate;
                    AcegiUpat(SecretKeySpec delegate) { this.delegate = delegate; }
                    @Override public Object principal() { return delegate.getAlgorithm(); }
                    @Override public Object credentials() { return delegate.getFormat(); }
                }
                static class AcegiAnon implements Acegi {
                    private final KerberosKey delegate;
                    AcegiAnon(KerberosKey delegate) { this.delegate = delegate; }
                    @Override public Object principal() { return delegate.getAlgorithm(); }
                    @Override public Object credentials() { return delegate.getFormat(); }
                }
                static final class ACL {
                    static Key SYSTEM2;
                    static Acegi SYSTEM;
                }
                abstract static class Bridge {
                    abstract boolean overrides(int which);
                    public Key authenticate2(StringBuilder req, String user) {
                        if (overrides(1)) {
                            return authenticate2(req.toString(), user);
                        } else if (overrides(2)) {
                            Acegi a = authenticate(req, user);
                            return a != null ? a.toSpring() : null;
                        }
                        throw new UnsupportedOperationException();
                    }
                    public Key authenticate2(String req, String user) {
                        if (overrides(3)) {
                            return authenticate2(new StringBuilder(req), user);
                        } else if (overrides(2)) {
                            Acegi a = authenticate(new StringBuilder(req), user);
                            return a != null ? a.toSpring() : null;
                        }
                        throw new UnsupportedOperationException();
                    }
                    public Acegi authenticate(StringBuilder req, String user) {
                        Key a = authenticate2(req, user);
                        return a != null ? Acegi.fromSpring(a) : null;
                    }
                }
            }
            """;

    @Test
    public void test() {
        TypeInfo b = javaInspector.parse("a.b.B", INPUT);
        G<Info> graph = prepAnalyzer.doPrimaryTypesReturnGraph(Set.of(b));
        List<Info> ao = new ComputeAnalysisOrder().go(graph);
        List<Info> rest = ao.stream().filter(i -> !i.fullyQualifiedName().startsWith("a.b.B.Bridge")).toList();
        List<Info> only = ao.stream().filter(i -> i.fullyQualifiedName().startsWith("a.b.B.Bridge")).toList();
        IteratingAnalyzerImpl first = new IteratingAnalyzerImpl(javaInspector,
                new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(60).build());
        if (System.getenv("RING_STAGE1") != null) first.analyze(rest, graph);
        System.out.println("RING stage1 certified=" + first.certifiedWithoutFrozenValues());
        for (Info i : rest) {
            if (i instanceof io.codelaser.maddi.cst.api.info.MethodInfo mi
                && (mi.name().equals("fromSpring") || mi.name().equals("toSpring"))) {
                System.out.println("RING fixed " + mi.name() + " = " + mi.analysis().getOrNull(
                        io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.METHOD_LINKS,
                        io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.class));
            }
        }
        IteratingAnalyzerImpl second = new IteratingAnalyzerImpl(javaInspector,
                new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(40).build());
        second.analyze(only, graph);
        System.out.println("RING certified=" + second.certifiedWithoutFrozenValues());
        for (Info i : rest) {
            if (i instanceof io.codelaser.maddi.cst.api.info.MethodInfo mi
                && (mi.name().equals("fromSpring") || mi.name().equals("toSpring"))) {
                System.out.println("RING after " + mi.name() + " = " + mi.analysis().getOrNull(
                        io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.METHOD_LINKS,
                        io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.class));
            }
        }
    }
}
