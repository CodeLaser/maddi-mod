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
import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * An object written by a method of its inner class: the SAX content handler {@code C.H} is an inner class of
 * {@code C}, and its {@code startElement} increments the field {@code n} of the enclosing {@code C}.
 * {@code C.handleDirectly()} calls it directly; {@code C.load(r)} registers it with a SAX parser, which calls it back
 * while parsing. Both modify the {@code C}.
 * <p>
 The direct call is pinned in both modes ({@code direct*}); on 2026-12-15 it comes out modified in both.
 * <p>
 * KNOWN BUG (#231), the whole-input tests are disabled until it is fixed (they fail in both modes, with and without
 * modification reachability): the analysis computes {@code c} as unmodified when the JDK's parser calls the handler
 * back ({@code viaParser}). Until 2026-12 also when the handler was called directly with modification reachability
 * on.
 * <p>
 * Found in commons-configuration 1.4: {@code XMLPropertiesConfiguration.load(Reader)} and
 * {@code XMLPropertyListConfiguration.load(Reader)} parse with an inner-class handler that calls {@code setProperty}
 * on the configuration; both came out leaving the configuration unmodified.
 *
 * <p>Runs in two modes, with and without modification reachability. maddi's library analysis runs with it on
 * ({@code AnalysisEngineImpl}, unless {@code MODREACH=0}), so the hints are made in that mode. On maddi-mod devel
 * 2b5666086 the analysis computes, with modification reachability on: viaParser's c unmodified and direct's c
 * unmodified, the bug; off: viaParser's c unmodified, the bug; direct's c modified, correct.
 */
public class TestModificationByInnerClassMethod extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.io.Reader;
            import javax.xml.parsers.SAXParserFactory;
            import org.xml.sax.*;
            import org.xml.sax.helpers.DefaultHandler;
            public class X {
                static class C {
                    int n;
                    class H extends DefaultHandler {
                        @Override public void startElement(String u, String l, String q, Attributes a) { n++; }
                    }
                    void load(Reader r) throws Exception {
                        XMLReader x = SAXParserFactory.newInstance().newSAXParser().getXMLReader();
                        x.setContentHandler(new H());
                        x.parse(new InputSource(r));
                    }
                    void handleDirectly() { new H().startElement(null, null, null, null); }
                }
                static void viaParser(C c, Reader r) throws Exception { c.load(r); }
                static void direct(C c) { c.handleDirectly(); }
            }
            """;

    @Disabled("KNOWN BUG (#231), both modes: an inner-class object handed to a library that calls it back (viaParser) leaves the enclosing object unmodified")
    @Test
    public void defaultMode() {
        run(false);
    }

    @Disabled("KNOWN BUG (#231), both modes: an inner-class object handed to a library that calls it back (viaParser) leaves the enclosing object unmodified")
    @Test
    public void modificationReachability() {
        run(true);
    }

    @Test
    public void directDefaultMode() {
        run(false, List.of("direct"), "direct=M ");
    }

    @Test
    public void directModificationReachability() {
        run(true, List.of("direct"), "direct=M ");
    }

    private void run(boolean modificationViaReachability) {
        run(modificationViaReachability, List.of("viaParser", "direct"), "viaParser=MM direct=M ");
    }

    private void run(boolean modificationViaReachability, List<String> names, String expected) {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(modificationViaReachability).build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String name : names) {
            MethodInfo m = X.methods().stream().filter(mi -> mi.name().equals(name)).findFirst().orElseThrow();
            sb.append(name).append('=').append(m.parameters().stream().map(p -> p.isUnmodified() ? "U" : "M")
                    .collect(Collectors.joining())).append(' ');
        }
        // what the source does
        assertEquals(expected, sb.toString(),
                "per method, each parameter U unmodified or M modified. Expected: what the source code does. "
                + "Actual: what the analysis computes, modification reachability "
                + (modificationViaReachability ? "on" : "off"));
    }
}
