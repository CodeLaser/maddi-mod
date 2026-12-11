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

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.apache.commons.cli.ParseException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import io.codelaser.maddi.util.corpus.Corpora;

/**
 * The source run of commons-configuration 1.4 that the {@code libs/commonsconfiguration} hints are composed from
 * (COMMONSCONFIGURATION.md §Regenerating). One checkout in test-oss, {@code commons-configuration-1.4}, at tag
 * CONFIGURATION_1_4. Main sources only; its dependencies (commons-collections, -lang, -logging, -digester, -beanutils,
 * -codec, -jxpath, the servlet API) are read from their jars. {@code COMMONS_CONFIGURATION_RESULTS_DIR=<dir>} writes
 * the results, into {@code <dir>/1.4}.
 */
@Tag("slow")
public class TestCommonsConfiguration {

    @BeforeAll
    public static void beforeAll() {
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).setLevel(Level.INFO);
        ((ch.qos.logback.classic.Logger) LoggerFactory
                .getLogger("io.codelaser.maddi.modification.link.impl.linkgraph.RedundantLinks")).setLevel(Level.ERROR);
    }

    @Test
    public void version14() throws IOException, ParseException {
        String sources = Corpora.oss("commons-configuration-1.4").requireDir("src/java").toString();
        // from the commonsConfigurationCompile configuration of maddi-run-analysis
        String classPath = System.getProperty("maddi.test.commonsConfigurationClasspath");
        String resultsDir = System.getenv("COMMONS_CONFIGURATION_RESULTS_DIR");
        if (resultsDir != null) System.setProperty("maddi.workCeiling", "30000000");
        List<String> args = new ArrayList<>(List.of(
                "--source=" + sources
                , "--jmod=java.base:java.naming:java.xml:java.sql:java.desktop"
                , "--classpath=" + classPath
                , "--analysis-steps=prep,modification"
                , "--preload-analysis-results-dirs=" + Main.PRELOAD_DEFAULT));
        if (resultsDir != null) args.add("--analysis-results-dir=" + Path.of(resultsDir, "1.4"));
        int exitValue = Main.execute(args.toArray(new String[0]));
        assertEquals(Main.EXIT_OK, exitValue, "exit value of maddi's Main on commons-configuration 1.4");
    }
}
