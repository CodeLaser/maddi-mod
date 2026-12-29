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

package io.codelaser.maddi.modification.prepwork.io;

import java.io.*;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.jar.JarEntry;
import java.util.jar.JarInputStream;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.parsers.json.JSONParser;
import org.parsers.json.Node;
import org.parsers.json.ast.Array;
import org.parsers.json.ast.JSONObject;
import org.parsers.json.ast.KeyValuePair;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.codelaser.maddi.cst.api.analysis.Codec;
import io.codelaser.maddi.cst.api.element.SourceSet;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.io.CodecImpl;
import io.codelaser.maddi.inspection.api.integration.JavaInspector;
import io.codelaser.maddi.modification.common.defaults.InheritedModification;

/**
 * Loads analysis-result ("annotated API") archives, applying each stored hint to the corresponding {@link Info}.
 * <p>
 * Loading is deliberately tolerant, so a single unusable hint never aborts a whole archive:
 * <ul>
 *   <li><b>module not on the classpath</b> &mdash; a primary type whose type cannot be resolved (its library is
 *       simply absent from this project's deliberately partial classpath) has all its hints skipped; counted in
 *       {@link #skippedPrimaryTypes()}.</li>
 *   <li><b>unresolvable member reference</b> &mdash; a hint that names a field/method/parameter this reader cannot
 *       resolve against the types actually loaded has that one element's hints dropped, with a warning, while the
 *       rest of the archive still loads; counted in {@link #skippedUnresolvableHints()}. This chiefly covers the
 *       in-flux {@code @GetSet}-on-an-interface analysis, where the writer emits a synthetic interface field (the
 *       backing field lives on the implementation, not the interface) that the reader cannot reconstruct. Resolving
 *       that disagreement is upstream immutability work; until then, dropping the individual hint keeps prep loading
 *       instead of failing every project that references such a type.</li>
 *   <li><b>type analysed from source</b> &mdash; a preload ({@link #go(List)}: the shipped results, a
 *       {@code --preload-analysis-results-dirs} entry) describes libraries. A primary type this run parses from
 *       source takes no hints from it, whichever version the archive describes: the run computes its own verdicts.
 *       Guava's corpus run loads {@code libs/guava} beside Guava's sources; with the hints written onto the
 *       source types, certification refused hundreds of downgrades and the run ended in an AssertionError
 *       (CodeLaser/maddi-mod#137). Counted in {@link #skippedSourceTypes()}. Restoring a run's own results
 *       (with the caller's codec: {@link #go(Codec, List)}, {@link #goDir}, {@link #goDirTolerant},
 *       {@code go(codec, content)}) does write onto source types.</li>
 * </ul>
 */
public class LoadAnalysisResults {
    public static final String ANALYZED_RESULTS_JDK = "../../maddi/maddi-aapi-archive/src/main/resources/io/codelaser/maddi/aapi/archive/analyzedPackageFiles/jdk";
    public static final String ANALYZED_RESULTS_LIBS = "../../maddi/maddi-aapi-archive/src/main/resources/io/codelaser/maddi/aapi/archive/analyzedPackageFiles/libs";
    // Keep in step with CompileAnalysisHints.LIBRARIES, which generates these directories: a library compiled
    // but not listed here is a file nobody reads (libs/support is exactly that).
    public static final List<String> ANALYZED_RESULTS = List.of(ANALYZED_RESULTS_JDK, ANALYZED_RESULTS_LIBS + "/test",
            ANALYZED_RESULTS_LIBS + "/log", ANALYZED_RESULTS_LIBS + "/kotlin", ANALYZED_RESULTS_LIBS + "/assertj",
            ANALYZED_RESULTS_LIBS + "/guava", ANALYZED_RESULTS_LIBS + "/hamcrest", ANALYZED_RESULTS_LIBS + "/junitparams",
            ANALYZED_RESULTS_LIBS + "/mockito", ANALYZED_RESULTS_LIBS + "/commonsio", ANALYZED_RESULTS_LIBS + "/jackson",
            ANALYZED_RESULTS_LIBS + "/jodatime", ANALYZED_RESULTS_LIBS + "/jetty",
            ANALYZED_RESULTS_LIBS + "/commonsconfiguration", ANALYZED_RESULTS_LIBS + "/commonsbeanutils",
            ANALYZED_RESULTS_LIBS + "/junit4");
    private static final Logger LOGGER = LoggerFactory.getLogger(LoadAnalysisResults.class);
    private final SourceSet sourceSetOfRequest; // for loading types
    private final Runtime runtime;
    // which property keys to decode; all by default. A SOURCE analysis' results carry internal properties (links,
    // methodLinks, ...) the prepwork codec has no decoder for, and a few whose decoding needs types still being
    // loaded (downcastParameter); a consumer that only wants the published verdicts -- ComposeAnalysisHints, which
    // writes hint sources from a source run -- restricts the load to those.
    private Predicate<String> propertyKeyFilter = _ -> true;

    public LoadAnalysisResults(Runtime runtime, SourceSet sourceSetOfRequest) {
        this.runtime = runtime;
        this.sourceSetOfRequest = Objects.requireNonNull(sourceSetOfRequest);
    }

    /** Decode only the properties whose key passes {@code filter}; the rest of each results file is skipped. */
    public LoadAnalysisResults setPropertyKeyFilter(Predicate<String> filter) {
        this.propertyKeyFilter = Objects.requireNonNull(filter);
        return this;
    }

    /**
     * The preload: the shipped results, a {@code --preload-analysis-results-dirs} entry ({@code ResultsLoader.load}).
     * It describes libraries, so a primary type this run parses from source takes nothing from it (class note).
     */
    public int go(List<String> directories) throws IOException {
        Codec codec = new PrepWorkCodec(runtime, sourceSetOfRequest).codec();
        boolean savedLibrariesOnly = librariesOnly;
        librariesOnly = true;
        try {
            return go(codec, directories);
        } finally {
            librariesOnly = savedLibrariesOnly;
        }
    }

    /**
     * Every entry of {@code directories} with the caller's codec. Not the preload: a caller restoring its own run's
     * output (TestKotlinAnalysisRoundTrip's restore codec) writes onto the types it parsed from source.
     */
    public int go(Codec codec, List<String> directories) throws IOException {
        int countPrimaryTypes = 0;
        for (String dir : directories) {
            if (dir.startsWith("resource:")) {
                String path = dir.substring(9);
                URL jarUrl = getClass().getResource(path);
                if (jarUrl == null) {
                    LOGGER.warn("Cannot find resource {}", dir);
                } else {
                    try {
                        countPrimaryTypes += processJsonJar(codec, jarUrl);
                    } catch (Throwable t) {
                        LOGGER.error("Caught an exception processing {}", jarUrl);
                        throw t;
                    }
                }
            } else {
                File directory = new File(dir);
                if (directory.canRead()) {
                    countPrimaryTypes += goDir(codec, directory);
                    LOGGER.info("Finished reading all json files in AAAPI {}", directory.getAbsolutePath());
                } else {
                    LOGGER.warn("Path '{}' is not a directory containing analyzed annotated API files", directory);
                }
            }
        }
        if (skippedSourceTypes > 0) {
            LOGGER.info("Skipped preloaded analysis hints for {} primary types this run analyses from source",
                    skippedSourceTypes);
        }
        if (skippedPrimaryTypes > 0) {
            LOGGER.info("Skipped analysis hints for {} primary types whose module is not on the classpath",
                    skippedPrimaryTypes);
        }
        if (skippedUnresolvableHints > 0) {
            // one line per load: the same archive skips the same hints every time (refactor server, 2026-10-22);
            // each element, with the decoder's reason, is at DEBUG
            LOGGER.warn("Skipped {} analysis hint(s) referencing an element not resolvable on the classpath, e.g. {}",
                    skippedUnresolvableHints, String.join(", ", firstSkippedUnresolvable));
        }
        return countPrimaryTypes;
    }

    private int processJsonJar(Codec codec, URL jarUrl) {
        int countPrimaryTypes = 0;
        try (InputStream inputStream = jarUrl.openStream();
             JarInputStream jis = new JarInputStream(inputStream)) {
            JarEntry jarEntry;
            while ((jarEntry = jis.getNextJarEntry()) != null) {
                String realName = jarEntry.getRealName();
                if (realName.endsWith(".json")) {
                    LOGGER.debug("Adding {}", realName);
                    try (ByteArrayOutputStream os = new ByteArrayOutputStream()) {
                        byte[] bytes = new byte[1024];
                        int read;
                        while ((read = jis.read(bytes, 0, bytes.length)) > 0) {
                            os.write(bytes, 0, read);
                        }
                        String content = os.toString();
                        try {
                            countPrimaryTypes += go(codec, content);
                        } catch (AnalysisResultsFormatException e) {
                            throw new AnalysisResultsFormatException(jarUrl + "!" + realName + ": " + e.getMessage(), e);
                        }
                    }
                }
            }
        } catch (IOException e) {
            LOGGER.error("Caught exception", e);
            throw new RuntimeException(e);
        }
        LOGGER.info("Loaded {} primary types from {}", countPrimaryTypes, jarUrl);
        return countPrimaryTypes;
    }

    public int goDir(JavaInspector javaInspector, File directory) throws IOException {
        Codec codec = new PrepWorkCodec(javaInspector.runtime(), sourceSetOfRequest).codec();
        return goDir(codec, directory);
    }

    public int goDir(Codec codec, File directory) throws IOException {
        if (!directory.isDirectory()) throw new UnsupportedEncodingException(directory + " is not a directory");
        try (Stream<Path> jsonFiles = Files.walk(directory.toPath(), 3)
                .filter(p -> p.toString().endsWith(".json"))) {
            int countPrimaryTypes = 0;
            for (Path jsonFile : jsonFiles.toList()) {
                countPrimaryTypes += go(codec, jsonFile);
            }
            return countPrimaryTypes;
        }
    }

    /**
     * checkpoint-restore variant (task #34): an unparseable or undecodable file (crash mid-write,
     * codec drift) is skipped and counted, never fatal — the resumed run re-analyzes what is missing.
     */
    public int goDirTolerant(Codec codec, File directory) throws IOException {
        if (!directory.isDirectory()) throw new UnsupportedEncodingException(directory + " is not a directory");
        try (Stream<Path> jsonFiles = Files.walk(directory.toPath(), 3)
                .filter(p -> p.toString().endsWith(".json"))
                // a checkpoint directory also holds the incremental state, which is not a results file
                .filter(p -> !IncrementalState.FILE_NAME.equals(p.getFileName().toString()))) {
            int countPrimaryTypes = 0;
            int skippedFiles = 0;
            for (Path jsonFile : jsonFiles.toList()) {
                try {
                    countPrimaryTypes += go(codec, jsonFile);
                } catch (IOException | RuntimeException | AssertionError | StackOverflowError e) {
                    // the first with its stack trace: a decode failure is a codec gap to fix, and its message alone
                    // (a NullPointerException) does not say where
                    if (skippedFiles == 0) LOGGER.warn("Skipping unreadable analysis file {}", jsonFile, e);
                    else LOGGER.warn("Skipping unreadable analysis file {}: {}", jsonFile, e.toString());
                    ++skippedFiles;
                }
            }
            if (skippedFiles > 0) {
                LOGGER.warn("Skipped {} unreadable analysis file(s) in {}", skippedFiles, directory);
            }
            return countPrimaryTypes;
        }
    }

    public int go(Codec codec, Path jsonFile) throws IOException {
        LOGGER.info("Parsing {}", jsonFile);
        String s = Files.readString(jsonFile);
        try {
            return go(codec, s);
        } catch (AnalysisResultsFormatException e) {
            throw new AnalysisResultsFormatException(jsonFile + ": " + e.getMessage(), e);
        }
    }

    /**
     * @throws AnalysisResultsFormatException when the content carries a {@link WriteAnalysisResults#FORMAT_VERSION
     *                                        format marker} of another version, or an element is not shaped as the
     *                                        format says (CodeLaser/maddi-mod#3). A content without a marker was written
     *                                        before the marker existed, and is read as version 0.
     */
    public int go(Codec codec, String content) {
        int absent = countIfNoPrimaryTypeOnClasspath(runtime, codec, content);
        if (absent > 0) {
            skippedPrimaryTypes += absent;
            return 0;
        }
        JSONParser parser = new JSONParser(content);
        parser.Root();
        Node root = parser.rootNode();
        if (!(root.getFirst() instanceof Array)) {
            throw new AnalysisResultsFormatException("expected an array of analysis results, found "
                                                     + root.getFirst().getClass().getSimpleName());
        }
        int countPrimaryTypes = 0;
        boolean first = true;
        for (JSONObject jo : root.getFirst().childrenOfType(JSONObject.class)) {
            if (first) {
                first = false;
                if (isFormatMarker(jo)) {
                    checkFormatMarker(jo);
                    continue;
                }
                LOGGER.debug("No format marker: reading as version 0 (written before the marker existed)");
            }
            if (processPrimaryType(codec, jo)) ++countPrimaryTypes;
            else ++skippedPrimaryTypes;
        }
        return countPrimaryTypes;
    }

    // a primary type's entry, as WriteAnalysisResults lays it out: at the start of a line, at indent 0
    private static final Pattern PRIMARY_TYPE = Pattern.compile("^\\{\"name\": \"T([^\"]+)\"", Pattern.MULTILINE);

    /*
     A file whose primary types are all absent from the classpath loads nothing: processSub skips each of them. Its
     JSON need not be parsed to find that out. This matters for a library's results that most projects do not use
     (libs/assertj's single file is close to 1 MB): the primary types' names are read from the text, and when not one
     of them resolves, the file is skipped whole. Returns the number of primary types so skipped; 0 when at least
     one resolves, or when the text does not have the writer's layout (then the parser decides, as before).
     */
    private static int countIfNoPrimaryTypeOnClasspath(Runtime runtime, Codec codec, String content) {
        Matcher m = PRIMARY_TYPE.matcher(content);
        int count = 0;
        while (m.find()) {
            Info info;
            try {
                info = codec.decodeInfoInContext(new CodecImpl.ContextImpl(), 'T', m.group(1));
            } catch (Codec.DecoderException de) {
                return 0;
            }
            // a copy loaded from a source set the request does not reach still takes the results (maddi-mod#37)
            if (info != null || !runtime.loadedCopies(m.group(1)).isEmpty()) return 0;
            ++count;
        }
        if (count > 0) LOGGER.debug("Skipping a results file of {} primary types, none on the classpath", count);
        return count;
    }

    // the format marker, the first element of a file written since CodeLaser/maddi-mod#3: {"format": "...", "version": n}

    private static boolean isFormatMarker(JSONObject jo) {
        return jo.size() > 1 && jo.get(1) instanceof KeyValuePair kv && "\"format\"".equals(kv.get(0).getSource());
    }

    private static void checkFormatMarker(JSONObject jo) {
        String format = CodecImpl.unquote(pair(jo, 1, "format", () -> "the format marker").get(2).getSource());
        String version = pair(jo, 3, "version", () -> "the format marker").get(2).getSource();
        if (!WriteAnalysisResults.FORMAT_NAME.equals(format)) {
            throw new AnalysisResultsFormatException("not an analysis-results file: format '" + format
                                                     + "', expected '" + WriteAnalysisResults.FORMAT_NAME + "'");
        }
        int v;
        try {
            v = Integer.parseInt(version);
        } catch (NumberFormatException e) {
            v = -1;
        }
        // version 1 lacks only the local types version 2 adds: it still loads (WriteAnalysisResults.FORMAT_VERSION)
        if (v < WriteAnalysisResults.MIN_READABLE_VERSION || v > WriteAnalysisResults.FORMAT_VERSION) {
            throw new AnalysisResultsFormatException("written in analysis-results format version " + version
                                                     + ", this reader reads versions "
                                                     + WriteAnalysisResults.MIN_READABLE_VERSION + " to "
                                                     + WriteAnalysisResults.FORMAT_VERSION
                                                     + ": regenerate the file with this release");
        }
    }

    /**
     * The key-value pair at {@code position} of {@code jo}, which the format says carries {@code key}. The parser's
     * children interleave punctuation with pairs, so the pairs sit at the odd positions. A missing or differently
     * keyed pair is format drift: reported as such, with the element it occurs in, rather than as a
     * ClassCastException (CodeLaser/maddi-mod#3). {@code where} is only built for that report: it is asked for each
     * element of every results file loaded.
     */
    private static KeyValuePair pair(JSONObject jo, int position, String key, Supplier<String> where) {
        if (jo.size() <= position || !(jo.get(position) instanceof KeyValuePair kv)) {
            throw new AnalysisResultsFormatException("expected \"" + key + "\" as entry " + (position / 2 + 1) + " of "
                                                     + where.get() + ", found " + (jo.size() <= position ? "nothing"
                    : jo.get(position).getClass().getSimpleName()));
        }
        String found = kv.get(0).getSource();
        if (!("\"" + key + "\"").equals(found)) {
            throw new AnalysisResultsFormatException("expected \"" + key + "\" as entry " + (position / 2 + 1) + " of "
                                                     + where.get() + ", found " + found);
        }
        return kv;
    }

    // number of primary types whose module is not on the classpath, so their hints were skipped
    private int skippedPrimaryTypes;

    // set while go(List) loads a preload: hints for a type parsed from source are skipped (class note)
    private boolean librariesOnly;
    private int skippedSourceTypes;

    public int skippedSourceTypes() {
        return skippedSourceTypes;
    }

    private boolean analysedFromSource(Info info) {
        return librariesOnly && info instanceof TypeInfo typeInfo && !typeInfo.compilationUnit().externalLibrary();
    }

    public int skippedPrimaryTypes() {
        return skippedPrimaryTypes;
    }

    // number of individual element hints dropped because they reference something this reader cannot resolve
    // (chiefly the in-flux @GetSet synthetic interface field); the surrounding archive still loads. See the class note.
    private int skippedUnresolvableHints;
    private final List<String> firstSkippedUnresolvable = new ArrayList<>();

    private void skippedUnresolvable(String name) {
        if (++skippedUnresolvableHints <= 3) firstSkippedUnresolvable.add("'" + name + "'");
    }

    public int skippedUnresolvableHints() {
        return skippedUnresolvableHints;
    }

    // number of copies beyond the first of a library type that took results: a library loaded in two versions (#37)
    private int decoratedExtraCopies;

    public int decoratedExtraCopies() {
        return decoratedExtraCopies;
    }

    /*
     Returns false if the primary type's hints are skipped whole (its module is not on the classpath).
     A library a project carries in two versions is loaded twice, one TypeInfo per jar, and the codec resolves the
     name to ONE of them, the copy nearest to sourceSetOfRequest. The code calling the other copy then saw the
     shallow defaults: on timefold-solver, whose test modules use Mockito 5.21.0 and 5.23.0, not one of 3,998
     Mockito calls reached a hinted member (CodeLaser/maddi-mod#37). So the entry is applied to every loaded copy.
     A member a version lacks is skipped with a warning, as for any other version mismatch. A copy loaded only after
     this load (lazily, during prep) is still missed: that needs results attached at load time.

     That holds for a LIBRARY's results. A source type's results are that type's own: when the name resolves, for
     sourceSetOfRequest, to a type parsed from source, the entry goes to that type only. Dedup restores a project's
     stored analysis one source-set directory at a time, and nacos's istio module vendors protobuf's generated
     com.google.protobuf.Any as source: its entry was also written onto the protobuf jar's Any, whose getBody()
     callers then read istio's nonModifyingMethod (found by the diagnose workspace, 2026-11-17). A library's entry
     never goes to a source copy either: in a preload that copy is counted as skipped, as before.

     And the results stored for ONE jar are that jar's: when sourceSetOfRequest is itself a library's source set
     and one of the copies is loaded from it, the entry goes to that copy only. nacos carries slf4j-api 1.7.26 and
     2.0.13; a store that keeps each copy's results under its own jar would otherwise restore 2.0.13's annotated
     Logger.warn onto the 1.7.26 copy, which the cold run decides shallowly. The fan-out is for hint files (a
     preload, or a request from a project source set).
     */
    private boolean processPrimaryType(Codec codec, JSONObject jo) {
        String name = primaryTypeName(jo);
        List<TypeInfo> copies = runtime.loadedCopies(name);
        if (copies.size() < 2) {
            return processSub(codec, new CodecImpl.ContextImpl(), jo, true, null);
        }
        if (!librariesOnly && sourceTypeOfRequest(codec, name)) {
            return processSub(codec, new CodecImpl.ContextImpl(), jo, true, null);
        }
        if (!librariesOnly && sourceSetOfRequest.externalLibrary()) {
            // one jar's own results, restored for that jar: its copy only
            TypeInfo own = copies.stream()
                    .filter(c -> sourceSetOfRequest.equals(c.compilationUnit().sourceSet())).findFirst().orElse(null);
            if (own != null) return processSub(codec, new CodecImpl.ContextImpl(), jo, true, own);
        }
        boolean any = false;
        int decorated = 0;
        for (TypeInfo copy : copies) {
            if (!copy.compilationUnit().externalLibrary()) {
                if (librariesOnly) ++skippedSourceTypes;
                any = true; // on the classpath: not counted as skipped for a missing module
                continue;
            }
            any |= processSub(codec, new CodecImpl.ContextImpl(), jo, true, copy);
            ++decorated;
        }
        decoratedExtraCopies += Math.max(0, decorated - 1);
        return any;
    }

    // does the name resolve, for the source set of request, to a type parsed from source?
    private static boolean sourceTypeOfRequest(Codec codec, String name) {
        if (name.isEmpty()) return false;
        try {
            return codec.decodeInfoInContext(new CodecImpl.ContextImpl(), 'T', name) instanceof TypeInfo typeInfo
                   && !typeInfo.compilationUnit().externalLibrary();
        } catch (Codec.DecoderException de) {
            return false; // processSub reports it
        }
    }

    // the fully qualified name of a primary type's entry, without its 'T'; "" when the entry is not shaped as expected
    // (processSub then reports it)
    private static String primaryTypeName(JSONObject jo) {
        if (jo.size() < 2 || !(jo.get(1) instanceof KeyValuePair kv) || kv.size() < 3) return "";
        String name = CodecImpl.unquote(kv.get(2).getSource());
        return name.length() > 1 && name.charAt(0) == 'T' ? name.substring(1) : "";
    }

    // Applies the hints for one element and recurses into its children. Returns false only for a primary type
    // (topLevel) whose own type is not on the classpath, so the caller counts it as skipped; a nested element that
    // cannot be applied is dropped in place (see the class note on tolerance) without failing its siblings.
    private boolean processSub(Codec codec, Codec.Context context, JSONObject jo, boolean topLevel, TypeInfo copy) {
        // the enclosing element, by its name: context.currentType() is a Codec.TypeAndSorted, whose toString lists
        // every member of its type
        Supplier<String> where = () -> topLevel ? "a primary type's element"
                : "a sub-element of " + context.peek(0);
        KeyValuePair nameKv = pair(jo, 1, "name", where);
        String fullyQualifiedWithType = CodecImpl.unquote(nameKv.get(2).getSource());
        if (fullyQualifiedWithType.isEmpty()) {
            throw new AnalysisResultsFormatException("empty \"name\" in " + where.get());
        }
        KeyValuePair dataKv = pair(jo, 3, "data", () -> "element " + fullyQualifiedWithType);
        if (!(dataKv.get(2) instanceof JSONObject dataJo)) {
            throw new AnalysisResultsFormatException("expected an object as \"data\" of element "
                                                     + fullyQualifiedWithType + ", found "
                                                     + dataKv.get(2).getClass().getSimpleName());
        }

        char type = fullyQualifiedWithType.charAt(0);
        String name = fullyQualifiedWithType.substring(1);

        Info info;
        try {
            // the copy, when processPrimaryType chose one: the codec would resolve the name to the nearest only
            info = copy != null ? copy : codec.decodeInfoInContext(context, type, name);
        } catch (Codec.DecoderException de) {
            // The element itself names something this reader cannot resolve against the loaded types (chiefly a
            // synthetic @GetSet interface field written by the in-flux immutability analyzer). Drop its hint and
            // carry on rather than aborting the whole archive. See the class note.
            LOGGER.debug("Skipping analysis hint for unresolvable element '{}': {}", name, de.getMessage());
            skippedUnresolvable(name);
            return !topLevel;
        }
        if (info == null) {
            if (topLevel) {
                // the module carrying this type is not on the classpath; skip its analysis hints entirely
                LOGGER.debug("Skipping analysis hints for {}: type not on the classpath", name);
                return false;
            }
            throw new UnsupportedOperationException("Cannot find " + name);
        }
        if (topLevel && copy == null && analysedFromSource(info)) {
            ++skippedSourceTypes;
            return true;
        }
        context.push(info);
        try {
            processData(codec, context, info, dataJo, propertyKeyFilter);
            // a hint for a method the type only inherits: mark that method, so a call of it looks at its receiver
            if (info instanceof TypeInfo typeInfo) InheritedModification.markListedMethods(typeInfo);
            if (jo.size() > 5) {
                if (!(jo.get(5) instanceof KeyValuePair subs)) {
                    throw new AnalysisResultsFormatException("expected \"sub\" or \"subs\" as entry 3 of element "
                                                             + fullyQualifiedWithType + ", found "
                                                             + jo.get(5).getClass().getSimpleName());
                }
                String subKey = subs.get(0).getSource();
                if ("\"sub\"".equals(subKey) && subs.get(2) instanceof JSONObject sub) {
                    processSub(codec, context, sub, false, null);
                } else if ("\"subs\"".equals(subKey) && subs.get(2) instanceof Array array) {
                    for (int i = 1; i < array.size(); i += 2) {
                        if (!(array.get(i) instanceof JSONObject sub)) {
                            throw new AnalysisResultsFormatException("expected an object in \"subs\" of element "
                                                                     + fullyQualifiedWithType + ", found "
                                                                     + array.get(i).getClass().getSimpleName());
                        }
                        processSub(codec, context, sub, false, null);
                    }
                } else {
                    throw new AnalysisResultsFormatException("expected \"sub\" (an object) or \"subs\" (an array) as "
                                                             + "entry 3 of element " + fullyQualifiedWithType
                                                             + ", found " + subKey);
                }
            }
        } catch (Codec.DecoderException de) {
            // A property of this element references something unresolvable (e.g. its @GetSet field). The property
            // group is decoded as a unit, so this element's hints are dropped; its siblings still load. See the
            // class note.
            LOGGER.debug("Skipping analysis hints for '{}': {}", name, de.getMessage());
            skippedUnresolvable(name);
            context.pop();
            return !topLevel;
        } catch (RuntimeException re) {
            LOGGER.error("Caught exception destreaming {}", name);
            throw re;
        }
        context.pop();
        return true;
    }

    private static void processData(Codec codec, Codec.Context context, Info info, JSONObject dataJo,
                                    Predicate<String> keyFilter) {
        List<Codec.EncodedPropertyValue> epvs = new ArrayList<>();
        for (int i = 1; i < dataJo.size(); i += 2) {
            if (dataJo.get(i) instanceof KeyValuePair kvp2) {
                String key = CodecImpl.unquote(kvp2.get(0).getSource());
                if (!keyFilter.test(key)) continue;
                epvs.add(new Codec.EncodedPropertyValue(key, new CodecImpl.D(kvp2.get(2))));
            }
        }
        // the decoder writes directly into info.analysis()! we must do this, because to properly
        // decode HCS, we need the value of HCT which occurs earlier in the same list
        codec.decode(context, info.analysis(), epvs.stream());
    }
}
