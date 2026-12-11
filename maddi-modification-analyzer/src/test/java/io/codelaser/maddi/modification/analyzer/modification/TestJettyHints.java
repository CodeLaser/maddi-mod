/*
 * maddi: a modification analyzer for duplication detection and immutability.
 * Copyright 2020-2026, CodeLaser BV, https://github.com/CodeLaser/maddi
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.codelaser.maddi.modification.analyzer.modification;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.element.SourceSet;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.inspection.resource.SourceSetImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * The jetty hints (libs/jetty, JETTY.md): jetty-server and jetty-webapp 7.3.0, called from code that uses them. Each
 * method of X exercises one correction of the table in JETTY.md, or a verdict maddi computes right on its own.
 */
public class TestJettyHints extends CommonTest {

    @Override
    protected List<SourceSet> extraClassPathParts() {
        return List.of(SourceSetImpl.sourceSetOf(org.eclipse.jetty.server.Server.class),
                SourceSetImpl.sourceSetOf(org.eclipse.jetty.webapp.WebAppContext.class),
                SourceSetImpl.sourceSetOf(org.eclipse.jetty.util.Loader.class),
                SourceSetImpl.sourceSetOf(org.eclipse.jetty.io.Buffer.class),
                SourceSetImpl.sourceSetOf(org.eclipse.jetty.http.HttpFields.class),
                SourceSetImpl.sourceSetOf(org.eclipse.jetty.servlet.ServletHandler.class),
                SourceSetImpl.sourceSetOf(org.eclipse.jetty.security.SecurityHandler.class),
                SourceSetImpl.sourceSetOf(org.eclipse.jetty.xml.XmlParser.class),
                SourceSetImpl.sourceSetOf(org.eclipse.jetty.continuation.Continuation.class),
                SourceSetImpl.sourceSetOf(javax.servlet.Servlet.class));
    }

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import javax.servlet.http.HttpServletRequest;
            import javax.servlet.http.HttpSession;
            import org.eclipse.jetty.server.*;
            import org.eclipse.jetty.server.handler.ContextHandler;
            import org.eclipse.jetty.server.handler.StatisticsHandler;
            import org.eclipse.jetty.webapp.Descriptor;
            import org.eclipse.jetty.webapp.StandardDescriptorProcessor;
            import org.eclipse.jetty.webapp.WebAppContext;
            class X {
                // getters that only read (corrected), and the AtomicLong statistics (JDK hints)
                boolean read(Request r, ContextHandler c) throws Exception { return r.isSecure() && c.getResource("/x") != null; }
                long stats(StatisticsHandler h, AbstractConnector c) { return h.getRequests() + c.getConnections(); }
                // a getter that fills a field on first use stays modifying
                Object lazy(Request r) { return r.getTimeStampBuffer(); }
                // the session manager writes the session (bug F) and the request (bug E)
                void access(SessionManager m, HttpSession s) { m.access(s, false); }
                HttpSession create(SessionManager m, HttpServletRequest r) { return m.newHttpSession(r); }
                // the connector is written by setServer (bug H), and by the inherited setter (bug G)
                void connector(Server server, Connector c) { server.addConnector(c); }
                void size(Connector c) { c.setRequestBufferSize(8192); }
                // the visitors, called through reflection, write the context and the descriptor (bug H); process is
                // IterativeDescriptorProcessor's, whose TLD visitors also add to the processor's own listener list
                void process(StandardDescriptorProcessor p, WebAppContext w, Descriptor d) throws Exception { p.process(w, d); }
                // getRequest returns its argument when it is a Request (hint corrected by hand, JETTY.md)
                void handled(HttpServletRequest r) { Request.getRequest(r).setHandled(true); }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(true).build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String name : List.of("read", "stats", "lazy", "access", "create", "connector", "size", "process", "handled")) {
            MethodInfo m = X.methods().stream().filter(mi -> mi.name().equals(name)).findFirst().orElseThrow();
            sb.append(name).append('=');
            m.parameters().forEach(p -> sb.append(p.isUnmodified() ? "U" : "M"));
            sb.append(' ');
        }
        // what jetty's source does, parameter by parameter
        assertEquals("read=UU stats=UU lazy=M access=UM create=MM connector=MM size=M process=MMM handled=M ", sb.toString(),
                "per parameter of X's methods: U unmodified, M modified. Expected: what jetty's source does. "
                + "Actual: what the analysis computes with the jetty hints");
    }
}
