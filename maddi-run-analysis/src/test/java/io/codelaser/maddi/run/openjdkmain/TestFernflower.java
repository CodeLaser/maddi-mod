package io.codelaser.maddi.run.openjdkmain;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;

import org.apache.commons.cli.ParseException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import io.codelaser.maddi.util.corpus.Corpora;

/**
 * The SMALL corpus (~500 source files vs timefold's ~3,500 types): fast full-chain feedback for engine
 * work (parallelism A/Bs, worklist experiments) where a timefold round costs ~40 minutes.
 */
@Tag("slow")
public class TestFernflower {

    @BeforeAll
    public static void beforeAll() {
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).setLevel(Level.INFO);
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger("io.codelaser.maddi.shallow")).setLevel(Level.DEBUG);
        // corpus-scale noise (multi-GB of captured output over many elements x iterations)
        ((ch.qos.logback.classic.Logger) LoggerFactory
                .getLogger("io.codelaser.maddi.modification.link.impl.linkgraph.RedundantLinks")).setLevel(Level.ERROR);
    }

    private static void assumeCorpus() {
        // Ask the locator, do NOT test the file here: only the locator honours
        // -Dmaddi.corpus.required, which slowTest sets so that an absent corpus FAILS instead of
        // skipping. A hand-written assumeTrue reported the same green as a run that analysed the
        // whole corpus -- TestGuava skipped in 9 ms with no guava on disk and the build said
        // SUCCESSFUL (measured 2026-09-30).
        Corpora.oss("fernflower").requireConfig();
    }

    @Test
    public void test() throws IOException, ParseException {
        assumeCorpus();
        try (LinkCacheRatchet linkCache = new LinkCacheRatchet()) {
            int exitValue = Main.execute(new String[]{
                    "--input-configuration=" + Corpora.oss("fernflower").config()
                    , "--analysis-steps=modification"
                    , "--preload-analysis-results-dirs=" + Main.PRELOAD_DEFAULT
            });
            assertEquals(Main.EXIT_OK, exitValue);
            linkCache.check(0.75); // 81% on 2026-12-16, 1% with the cache broken
        }
    }
}
