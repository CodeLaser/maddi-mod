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

package io.codelaser.maddi.run.openjdkmain;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import org.apache.commons.cli.ParseException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import io.codelaser.maddi.util.corpus.Corpora;

/**
 * The source run of jetty 7.3.0.v20110203 that the {@code libs/jetty} hints are composed from (JETTY.md
 * §Regenerating). One checkout in test-oss, {@code jetty-7.3.0}, at tag jetty-7.3.0.v20110203. The hints cover
 * jetty-server and jetty-webapp; the run also reads the main sources of the eight jetty modules those two are built
 * on, so that a call into them is analysed rather than taken as modifying by default. Main sources only.
 * {@code JETTY_RESULTS_DIR=<dir>} writes the results, into {@code <dir>/7.3.0}.
 */
@Tag("slow")
public class TestJetty {

    static final List<String> MODULES = List.of("jetty-util", "jetty-io", "jetty-http", "jetty-continuation",
            "jetty-jmx", "jetty-xml", "jetty-server", "jetty-security", "jetty-servlet", "jetty-webapp");

    @BeforeAll
    public static void beforeAll() {
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).setLevel(Level.INFO);
        ((ch.qos.logback.classic.Logger) LoggerFactory
                .getLogger("io.codelaser.maddi.modification.link.impl.linkgraph.RedundantLinks")).setLevel(Level.ERROR);
    }

    @Test
    public void version73() throws IOException, ParseException {
        String sources = MODULES.stream()
                .map(m -> Corpora.oss("jetty-7.3.0").requireDir(m + "/src/main/java").toString())
                .collect(Collectors.joining(File.pathSeparator));
        // servlet-api 2.5 and slf4j-api, from the jettyCompile configuration of maddi-run-analysis
        String classPath = System.getProperty("maddi.test.jettyClasspath");
        String resultsDir = System.getenv("JETTY_RESULTS_DIR");
        if (resultsDir != null) System.setProperty("maddi.workCeiling", "30000000");
        List<String> args = new ArrayList<>(List.of(
                "--source=" + sources
                , "--jmod=java.base:java.management:java.naming:java.xml"
                , "--classpath=" + classPath
                , "--analysis-steps=prep,modification"
                , "--preload-analysis-results-dirs=" + Main.PRELOAD_DEFAULT));
        if (resultsDir != null) args.add("--analysis-results-dir=" + Path.of(resultsDir, "7.3.0"));
        int exitValue = Main.execute(args.toArray(new String[0]));
        assertEquals(Main.EXIT_OK, exitValue, "exit value of maddi's Main on jetty 7.3.0");
    }
}
