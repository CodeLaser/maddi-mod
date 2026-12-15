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
package io.codelaser.maddi.modification.analyzer.tier;

import io.codelaser.maddi.modification.analyzer.IteratingAnalyzer;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The Java inputs of the link and analyzer test suites, read from the test sources: every text block that declares a
 * package and a type. Each input is moved to a package of its own, 'tier.&lt;class&gt;_&lt;id&gt;.&lt;package&gt;', so that one
 * inspector can hold several. The id is a hash of the input's text: it stays when other inputs are added or removed.
 */
public final class TierInputs {

    /** the JDK modules beyond the lean default class path that the inputs' own test classes need */
    public static final String[] JMODS = {"jmod:java.logging", "jmod:java.desktop"};
    public record Input(String module, String testClass, String id, String text, String fqn) {
        public String key() {
            return module + "\t" + testClass + "\t" + id;
        }
    }

    private static final Pattern TEXT_BLOCK = Pattern.compile("\"\"\"[ \\t]*\\n(.*?)\"\"\"", Pattern.DOTALL);
    private static final Pattern PACKAGE = Pattern.compile("^\\s*package\\s+([\\w.]+)\\s*;", Pattern.MULTILINE);
    private static final Pattern TYPE = Pattern.compile(
            "^(?:public\\s+|final\\s+|abstract\\s+|sealed\\s+|static\\s+)*(class|interface|record|enum)\\s+(\\w+)",
            Pattern.MULTILINE);

    private TierInputs() {
    }

    /** The root of maddi-mod, from the analyzer module's working directory. */
    public static Path repositoryRoot() {
        return Path.of(System.getProperty("user.dir")).getParent();
    }

    public static List<Input> all() throws IOException {
        Path root = repositoryRoot();
        Set<Path> tracked = tracked(root);
        List<Input> inputs = new ArrayList<>();
        for (String m : List.of("maddi-modification-link", "maddi-modification-analyzer")) {
            List<Path> files;
            try (Stream<Path> s = Files.walk(root.resolve(m).resolve("src/test/java"))) {
                files = s.filter(p -> p.getFileName().toString().startsWith("Test")
                                      && p.toString().endsWith(".java")
                                      && (tracked == null || tracked.contains(root.relativize(p))))
                        .sorted().toList();
            }
            String module = m.substring("maddi-modification-".length());
            for (Path f : files) {
                String cls = f.getFileName().toString().replace(".java", "");
                inputs.addAll(inputsOf(module, cls, Files.readString(f)));
            }
        }
        return inputs;
    }

    // the first 8 hex digits of the input's SHA-256: stable when other inputs come and go; an edited input is another
    static String id(String text) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d, 0, 4);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The analyzer configuration production runs with (the CLI and the IDE daemon, maddi-dist WarmAnalysisService):
     * 30 passes, modification via reachability, a capped run finishing on the weak side, and the nullability pass
     * (the daemon runs it always, the CLI for a translation). The tiers pin what a user sees. The bare default builder is one provisional pass without reachability: no production run computes its
     * verdicts.
     */
    static IteratingAnalyzer.Configuration productionConfiguration() {
        return new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(30)
                .setModificationViaReachability(!"0".equals(System.getenv("MODREACH")))
                .setFinishPessimistically(true)
                .setNullability(true)
                .build();
    }

    /*
     The test sources git tracks: an untracked scratch test in a working copy must not enter the map, or the committed
     ratchet asks a clean checkout for an input it does not have. Null when git cannot tell (no repository): all files.
     */
    private static Set<Path> tracked(Path root) {
        try {
            Process process = new ProcessBuilder("git", "ls-files", "maddi-modification-link/src/test/java",
                    "maddi-modification-analyzer/src/test/java").directory(root.toFile()).redirectErrorStream(true).start();
            Set<Path> files = new HashSet<>();
            try (var reader = process.inputReader()) {
                reader.lines().forEach(line -> files.add(Path.of(line)));
            }
            return process.waitFor() == 0 && !files.isEmpty() ? files : null;
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    static List<Input> inputsOf(String module, String cls, String source) {
        List<Input> list = new ArrayList<>();
        Matcher m = TEXT_BLOCK.matcher(source);
        Set<String> ids = new HashSet<>();
        while (m.find()) {
            String text;
            try {
                text = m.group(1).stripIndent().translateEscapes();
            } catch (RuntimeException e) {
                continue;
            }
            Matcher pm = PACKAGE.matcher(text);
            Matcher tm = TYPE.matcher(text);
            if (!pm.find() || !tm.find() || !text.contains(";")) continue;
            String id = id(text);
            if (!ids.add(id)) continue; // the same input twice in one test class
            String pkg = pm.group(1);
            String fresh = "tier." + cls.toLowerCase() + "_" + id + "." + pkg;
            String renamed = text.replace("package " + pkg + ";", "package " + fresh + ";")
                    .replace(pkg + ".", fresh + ".");
            list.add(new Input(module, cls, id, renamed, fresh + "." + tm.group(2)));
        }
        return list;
    }
}
