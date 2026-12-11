package io.codelaser.maddi.run.openjdkmain;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.apache.commons.cli.ParseException;
import org.joda.convert.FromString;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import io.codelaser.maddi.util.corpus.Corpora;

/**
 * Source runs of joda-time, the runs the {@code libs/jodatime} hints are composed from (JODATIME.md
 * §Regenerating). Two checkouts in test-oss: {@code joda-time} at tag v2.15.0 and {@code joda-time-1.6} at tag
 * v1.6.0 (a git worktree of the same clone). Main sources only: the subject is the library's public API.
 * {@code JODA_RESULTS_DIR=<dir>} writes the results, into {@code <dir>/2.15.0} and {@code <dir>/1.6}.
 */
@Tag("slow")
public class TestJodaTime {

    @BeforeAll
    public static void beforeAll() {
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).setLevel(Level.INFO);
        ((ch.qos.logback.classic.Logger) LoggerFactory
                .getLogger("io.codelaser.maddi.modification.link.impl.linkgraph.RedundantLinks")).setLevel(Level.ERROR);
    }

    @Test
    public void version2() throws IOException, ParseException, URISyntaxException {
        Path source = Corpora.oss("joda-time").requireDir("src/main/java");
        // joda-convert is an optional compile dependency of 2.x: @FromString / @ToString on the value types
        String jodaConvert = Path.of(FromString.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                .toString();
        run(source, jodaConvert, "2.15.0");
    }

    @Test
    public void version16() throws IOException, ParseException {
        Path source = Corpora.oss("joda-time-1.6").requireDir("JodaTime/src/java");
        run(source, null, "1.6");
    }

    private static void run(Path source, String classPath, String version) throws IOException, ParseException {
        String resultsDir = System.getenv("JODA_RESULTS_DIR");
        if (resultsDir != null) System.setProperty("maddi.workCeiling", "30000000");
        List<String> args = new ArrayList<>(List.of(
                "--source=" + source
                , "--jmod=java.base"
                , "--analysis-steps=prep,modification"
                , "--preload-analysis-results-dirs=" + Main.PRELOAD_DEFAULT));
        if (classPath != null) args.add("--classpath=" + classPath);
        if (resultsDir != null) args.add("--analysis-results-dir=" + Path.of(resultsDir, version));
        int exitValue = Main.execute(args.toArray(new String[0]));
        assertEquals(Main.EXIT_OK, exitValue, "exit value of maddi's Main on joda-time " + version);
    }
}
