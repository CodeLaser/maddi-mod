package io.codelaser.maddi.modification.analyzer.shadow;

import static io.codelaser.maddi.inspection.resource.SourceSetImpl.testProtocolSourceSet;
import static io.codelaser.maddi.modification.prepwork.io.LoadAnalysisResults.ANALYZED_RESULTS;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import io.codelaser.maddi.cst.api.element.SourceSet;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.inspection.api.integration.JavaInspector;
import io.codelaser.maddi.inspection.api.parser.Summary;
import io.codelaser.maddi.inspection.resource.SourceSetImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.analyzer.impl.ModAnalyzerForTesting;
import io.codelaser.maddi.modification.analyzer.impl.SingleIterationAnalyzerImpl;
import io.codelaser.maddi.modification.common.CloneBenchCorpus;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.io.LoadAnalysisResults;

/**
 * PLAN-modification-reachability phase 1: the shadow diff over the clone-bench corpus (testarchive,
 * main branch) — real-world snippets, analyzed per primary type exactly like TestCloneBench,
 * but with trackObjectCreations (the shadow's E1 needs LINKED_VARIABLES_ARGUMENTS) and without
 * writing analyzed sources. Aggregates divergences (frozen optimistic TRUE, shadow says modified)
 * for classification, and reverse divergences (frozen modified, shadow unreached), which indicate
 * shadow-pass gaps.
 */
@Tag("slow")
public class TestShadowCloneBench extends CommonTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(TestShadowCloneBench.class);
    private final JavaInspector.ParseOptions parseOptions = new JavaInspector.ParseOptions.Builder().build();

    public TestShadowCloneBench() {
        super("jmod:java.desktop",
                "jmod:java.compiler",
                "jmod:java.datatransfer",
                "jmod:java.sql",
                "jmod:java.logging",
                "jmod:java.instrument",
                "jmod:java.rmi",
                "jmod:java.management");
    }

    private static final String[] DIRS = {"bubblesort_for_withunit", "collections_layered",
            "dowhile_pure_compiles", "dowhile_pure_selected_withunit",
            "foreach_pure_compiles", "foreach_selection1_withunit",
            "fors_pure_compiles", "fors_pure_selected_withunit",
            "switch_fors_compiles", "switch_fors_selected_withunit",
            "switch_pure_compiles", "switch_pure_selected_withunit",
            "try_pure_compiles", "try_wr_compiles",
            "while_pure_compiles", "while_pure_selected_withunit"
    };

    @Override
    @BeforeEach
    public void beforeEach() throws IOException {
        // Skip, do not fail, when the corpus is not checked out -- the same contract the test-oss corpus tests
        // honour (see Corpora). Asserting instead made an absent corpus indistinguishable from a real
        // regression, so `slowTest` reported a failure on every machine without the sibling checkout, and the
        // proving ground could not be used to validate an engine change at all.
        CloneBenchCorpus.assumeAvailable();
        List<SourceSet> dirSets = new ArrayList<>();
        for (String dir : DIRS) {
            Path srcDir = CloneBenchCorpus.sourceDirectory(dir);
            dirSets.add(new SourceSetImpl.Builder()
                    .setName(dir)
                    .setSourceDirectories(List.of(srcDir))
                    .setUri(srcDir.toUri())
                    .build());
        }
        List<String> jdkModules = Arrays.stream(jmods)
                .map(s -> s.startsWith("jmod:") ? s.substring("jmod:".length()) : s).toList();
        javaInspector = io.codelaser.maddi.modification.common.CommonTest.javaInspectorWithExtras(
                dirSets.getFirst(), dirSets.subList(1, dirSets.size()), jdkModules);
        dirSets.forEach(SourceSet::computePriorityDependencies);
        runtime = javaInspector.runtime();
        javaInspector.setParameterNames(true);
        javaInspector.onlyPreload();
        new LoadAnalysisResults(javaInspector.runtime(), testProtocolSourceSet()).go(ANALYZED_RESULTS);
        prepAnalyzer = new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build());
        analyzer = new SingleIterationAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().build());
    }

    private record TypeResult(TypeInfo typeInfo, ShadowModificationPass.Report report,
                              List<String> divergences, List<String> reverseExplained) {
    }

    @Test
    public void test() throws Exception {
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).setLevel(Level.WARN);
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger("graph-algorithm")).setLevel(Level.WARN);

        Summary summary = javaInspector.parse(parseOptions);
        List<TypeInfo> types = summary.types().stream()
                .filter(TypeInfo::isPrimaryType)
                .filter(t -> {
                    URI uri = t.compilationUnit().uri();
                    return uri != null && uri.getPath() != null
                           && uri.getPath().endsWith(".java") && !uri.getPath().endsWith("_t.java");
                })
                .toList();
        LOGGER.warn("Parsed {} types to analyze", types.size());

        int parallelism = Integer.getInteger("clonebench.parallelism",
                Math.max(1, Math.min(Runtime.getRuntime().availableProcessors(), 4)));
        AtomicInteger counter = new AtomicInteger();
        ConcurrentLinkedQueue<TypeInfo> queue = new ConcurrentLinkedQueue<>(types);
        ConcurrentLinkedQueue<TypeResult> results = new ConcurrentLinkedQueue<>();

        List<Callable<Void>> workers = new ArrayList<>();
        for (int w = 0; w < parallelism; w++) {
            workers.add(() -> {
                PrepAnalyzer prep = new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build());
                ModAnalyzerForTesting an = new SingleIterationAnalyzerImpl(javaInspector,
                        new IteratingAnalyzerImpl.ConfigurationBuilder().setTrackObjectCreations(true).build());
                TypeInfo typeInfo;
                while ((typeInfo = queue.poll()) != null) {
                    int count = counter.incrementAndGet();
                    LOGGER.info("Analyzing #{}, {}", count, typeInfo);
                    List<Info> analysisOrder = prep.doPrimaryType(typeInfo);
                    an.go(analysisOrder);
                    ShadowModificationPass.Report report = new ShadowModificationPass().go(analysisOrder);
                    if (!report.divergences().isEmpty() || !report.reverseDivergences().isEmpty()) {
                        List<String> divs = report.divergences().stream()
                                .map(d -> d + " [" + (report.cause().containsKey(d.info()) ? "propagated" : "seed")
                                     + "] || " + report.explain(d.info())).toList();
                        List<String> revs = report.reverseDivergences().stream()
                                .map(ShadowModificationPass.Divergence::toString).toList();
                        results.add(new TypeResult(typeInfo, report, divs, revs));
                    }
                    accumulate(report);
                }
                return null;
            });
        }
        List<Future<Void>> futures;
        try (ExecutorService exec = Executors.newFixedThreadPool(parallelism)) {
            futures = exec.invokeAll(workers);
        }
        for (Future<Void> future : futures) {
            try {
                future.get();
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof AssertionError ae) throw ae;
                if (cause instanceof Exception ex) throw ex;
                throw new RuntimeException(cause);
            }
        }

        System.out.println("SHADOWBENCH types=" + counter.get()
                           + " methods=" + totalMethods + " seeds=" + totalSeeds + " edges=" + totalEdges
                           + " missingArgLinks=" + totalMissingArgLinks
                           + " unprojectedReceivers=" + totalUnprojectedReceivers);
        List<TypeResult> sorted = results.stream()
                .sorted(Comparator.comparing(tr -> tr.typeInfo().fullyQualifiedName())).toList();
        int totalDiv = 0, totalRev = 0;
        Map<String, Integer> byProperty = new TreeMap<>();
        Map<String, Integer> byClass = new TreeMap<>();
        for (TypeResult tr : sorted) {
            totalDiv += tr.divergences().size();
            totalRev += tr.reverseExplained().size();
            tr.report().divergences().forEach(d -> {
                byProperty.merge(d.property(), 1, Integer::sum);
                byClass.merge(tr.report().cause().containsKey(d.info()) ? "propagated" : "seed", 1, Integer::sum);
            });
            String src = tr.typeInfo().compilationUnit().uri().getPath();
            String shortSrc = src.substring(src.indexOf("testarchive"));
            tr.divergences().forEach(d -> System.out.println("SHADOWBENCH DIV [" + shortSrc + "] " + d));
            tr.reverseExplained().forEach(d -> System.out.println("SHADOWBENCH REV [" + shortSrc + "] " + d));
        }
        System.out.println("SHADOWBENCH totals: " + totalDiv + " divergences " + byProperty + " " + byClass
                           + ", " + totalRev + " reverse, in " + sorted.size() + " of " + counter.get() + " types");

        // the phase-1 baseline (2026-07-19, engine at kotlin 5d70b47f): every divergence is a
        // frozen optimistic TRUE the reachability evidence contradicts — directly in the frozen
        // method's own converged summary ("seed": the refused-downgrade class the STRICTCERT
        // counter measures), or via multi-hop propagation (the deep-capture-chain class). A change
        // in these numbers means the engine or the pass moved: re-baseline and reclassify, don't
        // just bump. Re-baselined 2026-07-19 from {1,6,272}/{71,208} when the pass gained the
        // statement-level field-modification seed channel (mirror of FieldAnalyzerImpl's
        // UNMODIFIED_VARIABLE read, closing the 8 fernflower reverse divergences): +2 fields
        // (TestData.expected/.other modified via a local in an anonymous execute()) +2 downstream
        // constructor parameters, all classified seed = refused downgrades.
        // Re-baselined AGAIN 2026-07-19 (precision fixes, TestElementFlowWidening diagnosis): E3
        // now uses the engine's own nature filter (relevantLinkForModification — content-tier
        // element flow is not modification transfer) and the closure no longer propagates THROUGH
        // immutable-typed nodes. The seed class was untouched (212 = genuine refused downgrades,
        // each in the method's own summary); the propagated class collapsed 71 -> 12 (59 were
        // shadow artifacts). Fernflower: 971 -> 452 divergences, 0 reverse throughout.
        // Re-baselined 2026-08-06 for design A (110695ece, 2026-07-22, "primitive seeding + reverse
        // upgrade"): the pass no longer seeds walkable methods' receiver-rooted summary entries (the
        // channel that re-imported recursion pessimism), and that commit's own doctrine change —
        // "reverse = pass bug" RETIRED — was certified on the dogfood + three corpora but this pinned
        // diff was never updated (bisect 2026-08-06: {224, 0 reverse} -> {874, 263 reverse} exactly at
        // 110695ece; later commits drift 874 -> 855). The 263 reverse are frozen-modified verdicts whose
        // report-mode evidence formerly came from the retired summary-seed channel (iterator-remove ☷,
        // lambda/method-ref receivers, array-element writes in loops); the seed class collapsed
        // 212 -> 41 and propagated grew 12 -> 814 for the same reason: the summary evidence moved out
        // of the seeds and into what the diff now counts as propagation-visible.
        // ⭐ Re-baselined 2026-09-22 for the conditional-expression fix in ExpressionVisitor
        // (`inlineConditional` and a switch entry's arrow arm both rebuilt their Result with the two-arg
        // constructor, discarding `modified` for everything inside — including the condition, which is not
        // conditional at all; see TestModificationInConditionalExpression). A/B on this corpus, same
        // 9,319 types, nothing else changed:
        //     divergences 855 -> 848   {nonModifyingMethod 16 -> 11, unmodifiedField 27 -> 26,
        //                               unmodifiedParameter 812 -> 811}   {propagated 814 -> 803, seed 41 -> 45}
        //     reverse      263 -> 273   types with a divergence 969 -> 972
        // Both directions are one story: the main analysis found 17 modifications it used to drop. Seven the
        // shadow pass had already found, closing a divergence; ten it does not reach, opening a reverse. The
        // ten are five near-clones x two methods, all of the shape
        // `l == null ? emptyList() : Collections.unmodifiableList(l)` — and what marks them modified is the
        // ARCHIVE (`unmodifiableList` carries @Independent[M] and no @NotModified, so its argument is
        // modified), not the fix. ⚠ If that hint is ever corrected, these ten go away again.
        // ⭐ Re-baselined 2026-09-24 (issue CodeLaser/maddi#51), bisected on this corpus, same 9,319 types:
        //   aa730a3bf (the pass no longer carries whole-object modification across an assigned-from link with a
        //   VIRTUAL end -- the engine's own relevantLinkForModification rule):
        //     divergences 847 -> 718   {nonModifyingMethod 11 -> 7, unmodifiedParameter 810 -> 685}
        //                              {propagated 803 -> 684, seed 44 -> 34}
        //     reverse      273 -> 285
        //   the hidden-content commits after it (acfcba8c6..7db3d7140): divergences 718 -> 708, all
        //   unmodifiedParameter 685 -> 675 in the seed class (34 -> 24); reverse unchanged.
        // The 129 closed divergences were the pass's false positives through hidden-content faces. The 12 new
        // reverse divergences are one shape: an Object/Serializable/Properties argument that reaches a
        // modification only through a link with a virtual end -- `new Properties(defaults)` then `p.load(in)`,
        // `oos.writeObject(o)` (no hint for ObjectOutputStream, so its parameter reads @Modified). The pass now
        // says unmodified, which is the semantically right answer; the engine stays conservative. One of the
        // twelve, Function17545720.flushIfPossible(Object o) (`((Flushable) o).flush()`), IS a modification: the
        // pass misses it through the cast, and did so at unit scale before aa730a3bf too (not this change).
        // ⭐ Re-baselined 2026-09-28, the first shadow run after the four-thread merge into devel (31 engine
        // commits, 7db3d7140..164c81db6: the fork/join linker 0d755fabd, latest-wins method links f747b2105,
        // the composition rules f4f19205e, the eventual-walk fix 6666426bd, and the CodeLaser/maddi#64 archive hints). A/B on
        // this corpus (7db3d7140 in a detached worktree reproduces {708, 285} exactly), same 9,319 types:
        //     divergences 708 -> 712   {unmodifiedParameter 675 -> 679}   {propagated 684 -> 688}
        //     reverse      285 -> 282   (5 closed, 2 opened)
        // Closed reverse, five: four are the iterator-remove shape design A left frozen-modified and the pass
        // did not reach (ArrayList_RetainAll.retainAll_iterator and its $3.accept, HashSet_RetainAll
        // .retainAllContainsRemove_canonical, Function1642250.deleteAnnotations: `iter = param.iterator();
        // … iter.remove()`) -- the `iterator.§m ☷{remove}` link the first computation dropped and CodeLaser/maddi#15's
        // latest-wins now keeps, so both sides read it; the fifth (Function22541204.printCaughtExceptions,
        // `t.printStackTrace(writer)`) is the archive: printStackTrace's PrintWriter is @Independent[M] since
        // 2ab65eaa6 (CodeLaser/maddi#64), and both sides read the hint.
        // Opened reverse, two, one shape: a local that is the parameter in one branch and a fresh, modified
        // object in the other (Function22818474.encodePapPassword: `userPassBytes = userPass` vs
        // `userPassBytes = new byte[128]; arraycopy(…, userPassBytes, …)`; Function23679178.executeAutoitFile:
        // `parameters = (Vector) params[0]` vs `parameters.add(param)`). The fork/join is branch-insensitive:
        // the join carries the fresh object's modification to the parameter. The pass's unmodified is the
        // semantically right answer; the engine stays conservative.
        // Opened divergences, four, one shape already in the list (GitConfigFileReader.configDirectory and
        // friends: `new File(parent, name)` then `mkdirs()`, propagated through File.<init>'s parent): the
        // parameter now reaches it through a local re-assigned inside a loop's branch (`curOutDir = outputDir;
        // while (…) { if (dir) { curOutDir = new File(curOutDir, n); curOutDir.mkdirs(); continue; } … }`,
        // Function13420786/14877116/16000974/17499276), a link the fork/join now produces.
        // ⭐ Re-baselined 2026-10-09 for CodeLaser/maddi-mod#7: libs/test and libs/log (and the side-loaded libraries) are
        // compiled with the committed jdk results preloaded, as libs/kotlin was since 1272c2146, so the defaults of
        // their UNCONTRACTED members see String, CharSequence and the collections as immutable/containers. A/B on
        // this corpus, same 9,319 types, hints reverted and re-applied around one run each:
        //     divergences 712 -> 706   {unmodifiedField 26 -> 23, unmodifiedParameter 679 -> 676}   {propagated 688 -> 685, seed 24 -> 21}
        //     reverse      282 -> 279   (3 closed, 0 opened)
        // Every mover is a JUnit shape (libs/test): the three seeds are `expected`/`expectedList` fields handed to
        // an assertion by a test case's `$N.execute()` (ArrayList_AddAt, ArrayList_RetainAll, ArrayList_RetainAll_Copy),
        // with their constructor parameters propagated; the three closed reverse are `testNativeVersion()`-style
        // nonModifyingMethod verdicts (Map_Compute_RV, Map_ComputeIfPresent_RV, Map_Merge_RV). The assertion's
        // parameters now default to unmodified, as the runtime default would have given them.
        // ⭐ Re-baselined 2026-10-10 for maddi adb077200 (Collections.unmodifiable* hinted @NotModified on their
        // argument): reverse 279 -> 269, divergences unchanged. A/B on JavaUtil.json alone, everything else equal.
        // All ten closed are one shape, five clones of Function519090N_file1956686: getParameterPositions returns
        // `Collections.unmodifiableList(integerList)`, and setParameter iterates over that result. Both are
        // nonModifyingMethod; the pass now agrees, and the fixpoint's FALSE is the pessimism. The receiver-chain
        // rules of the same day (CodeLaser/maddi-mod#24 R1/R2) move nothing on this corpus (A/B: identical lists).
        // ⭐ Re-baselined 2026-10-10 for maddi c9c882e98 (String.format/formatted, PrintStream.format/printf and
        // System.Logger.log do not modify their Object... arguments; CodeLaser/maddi-mod#24 R4). A/B against the
        // run just above, only the hint changed: divergences 706 -> 701 {unmodifiedField 23 -> 20,
        // unmodifiedParameter 676 -> 674} {propagated 685 -> 683, seed 21 -> 18}, reverse 269 -> 262. Every mover
        // is closed and is a formatting shape: ArrayList_AddAt.TestCase's fields handed to a message format by
        // $5.apply, and printAscii(String, Object[]):1:args; reverse byteArrayToHex(byte[]) (String.format of an
        // element), print(double[][]) and print(double[],int,int) (printf, five clones) and TpchResultComparator.main.
        // ⭐ Re-baselined 2026-10-12 for maddi-mod 4448c786 (a library's own function types ignore modifications:
        // File.listFiles(FileFilter), File.list(FilenameFilter), ...). A/B against the previous results with gate
        // LIBFNCUSTOM: divergences unchanged (701, same lists), reverse 262 -> 271. All nine new ones are one shape, a
        // FileFilter/FilenameFilter parameter passed to listFiles and to a recursive call of its own method
        // (listAllFiles, delTree, findFiles, ...): the fixpoint's frozen "modified" is the recursion's pessimism, as
        // it was before; the pass no longer seeds it from listFiles, so the disagreement became visible.
        // ⭐ Re-baselined 2026-10-12 for maddi 596b3e03d (hints from the library-call census: java.io.File @Immutable,
        // exception causes, Files' option varargs, OutputStream.write's bytes @NotModified). Divergences 701 -> 62
        // {nonModifyingMethod 7 -> 1, unmodifiedField 20 -> 12, unmodifiedParameter 674 -> 49} {propagated 683 -> 44,
        // seed 18 unchanged}: all 639 that closed were the PASS seeding a File from a wrong hint -- "non-analyzed
        // @Modified parameter" of FileInputStream(File), new File(File,String), ... -- where the fixpoint already said
        // unmodified. No new divergence. Reverse 271 -> 272 (9 closed, 10 new): the closed ones are file-deleting
        // helpers (cleanTempFiles, createFiles, dispose(), ...) whose fixpoint verdict became unmodified now that
        // File.delete() modifies the file system and not the object; the new ones are the fixpoint's own
        // pessimism, no longer echoed by the pass: recursion over File parameters (compare, deleteDirectory,
        // scanDir, deleteFile) and chainExceptionCause's oldt, stored into a modified exception by initCause.
        // ⭐ Re-baselined 2026-10-20 for maddi-mod b265dc8f (CodeLaser/maddi-mod#55: a caller's summary no longer
        // seeds a walkable callee's parameter). devel before it (22f816d0) already measured 328 reverse and 62
        // divergences, on the Mac and on laser1; that 272 -> 328 drift came in with devel's engine commits after
        // d85e0c94 (#52's unmodifiable views and #54's §m chains are the candidates) and is NOT classified here.
        // 5512762c (#55's array-expression guard) is neutral: switched off, the same 328, and no pass failure.
        // b265dc8f, A/B against 22f816d0: reverse 328 -> 331, three java.io.File jarPath parameters (File is
        // @Immutable); divergences 62 -> 56, all six the caller-summary channel: two String parameters
        // (writer__setOutputFolders), Map_Merge(_RV)'s String value, update(URL) charged by its anonymous
        // Runnable; Map_ComputeIfPresent(_RV)'s map stays a divergence, now through Map.remove.
        // ⭐ Re-baselined 2026-10-24 for the ws/maddi-bug commits #58-#60 (af7d0243, bf20ff11, dfea2a11, d79cd437):
        // reverse 331 -> 317, 14 closed and none opened, divergences unchanged (56, same lists). Measured on the Mac
        // with maddi b8f892a7b: maddi-mod 2119d556 gives 331, ea82c893 317; maddi 81ce53bec and e28e7f511 (JDK hints
        // for the unmodifiable views, the boolean simplifier) and maddi-mod 0fe28364 (#54, #55, #62-#64) are neutral.
        // All 14 are nonModifyingMethod and one shape, a for-each over a field's collection that calls the
        // elements' methods: fireModifiedListeners, notifyObservers(Object), stopAll, pauseAll, close, flush,
        // cleanUp, triggerAction(String), isSizeEqualsOrLargerThan(int) (in two corpora), ...
        // ⭐ Re-baselined 2026-10-30 after the maddi slowTest gate 41058945355 (maddi 14cfe0495, maddi-mod 7e8805c8):
        // reverse 317 -> 348 (42 opened, 11 closed), divergences 56 -> 48. Two fresh runs on the Mac at the gate's
        // tuple are identical, and the old tuple (maddi e28e7f511, maddi-mod 607c00a8) still gives 317. Bisected
        // over devel's first-parent states, each mover attributed to the step where it appears:
        //   maddi-mod f2cf4e92 then 4a10ec58 (#65, own static state; 310 -> 392 -> 329): 19 opened, all
        //     nonModifyingMethod on a method that writes its own class's static state (emitTab's `static FileWriter
        //     out`, poissonRand's static seeds, sendHeader, createHttpResponse, ...). The engine's @Modified is
        //     right; the pass does not model static state.
        //   maddi 2d18e29b9 (merge of ws/maddi-bug, the java.lang query hints 16eeb29c2): 7 opened, Process and
        //     ClassLoader parameters (getResultOfProcess, waitAndCapture, readArgFile, Service.load, ...).
        //   maddi ee2c275e1 (JDK hints: the queries are @NotModified): 13 opened, ZipFile, JarFile, FileOutputStream,
        //     NetworkInterface and Socket parameters; 2 closed (getInput/OutputFileDescriptor's stream). Divergences
        //     7 opened (JarFile/Manifest/ClassLoader/InputStream readers) and 15 closed (createCookieHeader's
        //     URLConnection in nine clones, ZipEntry, JarEntry, Attributes).
        //   maddi 14cfe0495 (Iterator.hasNext @Modified): 1 divergence closed, AppendKeywords' Iterator.
        //   Not pinned to a commit: between 10-24 12:25 and 10-25 08:15, 2 reverse opened (two main(String[])
        //     args), 9 closed (for-each/while over a collection parameter: ArrayList_AddAt_Copy, Map_Foreach,
        //     toNameClassMap, listToString, cutVectors, ...), 1 divergence opened (Function739845.listeners); by
        //     10-27 one more closed; and one opened between maddi 2d18e29b9 and 35184db60 (getFileAsString's Charset).
        // ⭐ Re-baselined 2026-11-11 after the maddi slowTest gate 42980371461 (maddi c16436110, maddi-mod b458d03ab):
        // reverse 348 -> 327, 21 closed and none opened; divergences 48 -> 47. Measured on the Mac with maddi
        // ws/maddi-bug; maddi-mod b75a81c81 still gives 348 there, so the movers are maddi-mod's. Bisected over
        // devel's first-parent states:
        //   maddi-mod fca7d9f6 (merged in 2365b3c5, StaticSideEffects: the group's fixpoint counts every growth of
        //     a set): 17 closed, all nonModifyingMethod (poissonRand, normalRand, cauchyRand, gammaRand,
        //     sendHeader x3, createHttpResponse x2, emitTab x3, search, checkDirectory, main, utterBS, Determinant),
        //     among them the static-state writers #65 opened (10-30 note above): the fixpoint's static side effects
        //     no longer miss a set that grew in the group's last pass.
        //   maddi-mod 4477b1bc (merged in 4571f425, #100: modifying an element a getter hands out modifies the
        //     owner): the divergence nonModifyingMethod Function739845.onChange() [propagated] closed.
        //   maddi-mod 0ac292e6 (merged in da15d6f1, #102: MODREACH projects a cast receiver): 4 closed, all
        //     unmodifiedParameter of an Object closed or flushed through a cast (flushIfPossible(Object),
        //     safelyClose(Object,InputStream), close(Object) x2): the pass now reaches what the fixpoint modifies.
        //   maddi-mod dba3db0f (#101) is neutral: reverted, the same 327 and 47.
        // ⭐ Re-baselined 2026-11-12 for DEEPWALK on by default (maddi-mod ws/maddi-bug, CodeLaser/maddi#202): reverse
        // 327 -> 328, 1 opened and none closed; divergences unchanged (47, same lists). The opened one is
        // nonModifyingMethod Function16064515_file1957227.getReferenceId(String), which only reads: two for-each
        // loops over HashSets out of map fields, String.equals and a read-only getUuid. The fixpoint keeps it
        // modifying; the pass no longer imports that through the deep-only summary entry, so the pass is right.
        // NODEEPWALK=1 gives 327 again.
        // ⭐ Re-baselined 2026-11-21 after the maddi slowTest gate 44885559618 (maddi 5d911d486, maddi-mod cf819f77, 141
        // reverse): measured at maddi-mod 9eb374ab, reverse 328 -> 143, divergences 47 -> 41 {unmodifiedField 13 -> 16,
        // unmodifiedParameter 34 -> 25} {propagated 37 -> 33, seed 10 -> 8}. Twice on laser3, identical; the pass sees
        // MORE than at the baseline (seeds 21401 -> 21627, edges 11937 -> 12099), so nothing closed for lack of reach.
        // Bisected over devel's first-parent states, each with the maddi devel of its time:
        //   maddi-mod 24afee10 (merge of ws/maddi-null, #127: a recursive method keeps its library callees' summaries,
        //     87f2ed38; a call back into the recursion marks nothing while its verdict is undecided, f00f2078):
        //     reverse 335 -> 151. A/B at 9eb374ab with NONARROWRECURSION=1: 143 -> 327, divergences 41 -> 33.
        //     188 reverse closed (131 nonModifyingMethod, 57 unmodifiedParameter), all the recursion's own pessimism the
        //     10-12 note already named: deleteDirectory / recursiveFileDelete / findFiles over a File, getMethod up the
        //     superclass chain, setParameter(String,Object) calling itself, qsort / quickSort, dfsVisit's graph, ...
        //     4 reverse opened, the fixpoint now seeing a library callee inside a recursive method: setEnable(Container)'s
        //     c.getComponents()[i].setEnabled, displayInterfaceInformation(NetworkInterface) x2, hashRabin(Serializable).
        //     ⚠ 10 divergences opened, the gap f00f2078 documents ("the fixpoint alone does not revisit the skipped
        //     mark, pinned"): modification that only the recursive call carries. mergeSort(src, dest, srcMap, dstMap, ...)
        //     calls itself as mergeSort(dest, src, dstMap, srcMap, ...), so src and srcMap are written (x2 clones, 4); and
        //     findFiles(File, List files) adds to its list and recurses as findFiles(c, procFiles) / srcPathFiles /
        //     supportFiles, so those three fields are modified (x2 clones, 6). The reachability pass finds all ten, and
        //     it is the production verdict (MODREACH defaults on); the frozen fixpoint alone loses them. 2 divergences
        //     closed: recursivelyGetFiles' extension and getClassesByPackageFile's recursive, the pass's own seeds.
        //   maddi-mod 4ea84450 then cd305e24 (shallow links; a returned view's face): reverse 348 -> 345 -> 335.
        //   ebbae3c3 -> 8df45807 (11-12 .. 11-13, ws/maddi-null #112-#119, ownership stages, dispatch union on): reverse
        //     328 -> 341, divergences 47 -> 34, 13 closed and none opened, the fixpoint now modifying what the pass
        //     already did: StringBuffer/StringBuilder appends (appendByteAsHexString, getBeforeSign, runShellCommand's
        //     two builders, reportCsvContent), Scanner/InputStreamReader over a stream (loadWords,
        //     readLinesFromInputStream), Console.readLine, Map.remove in alternativeComputeIfPresent2 (x2),
        //     URLConnection.getHeaderFields, Manifest.getMainAttributes, MidiEvent.getMessage.
        //   1bdd8970 .. cf819f77: reverse 151 -> 145 -> 141, divergences 42 -> 41 (read(InputStream)'s Scanner closed).
        //   maddi-mod ca738802 (OVERLAPBYTYPE default on, #134): reverse 141 -> 143 (NOOVERLAPBYTYPE=1 gives 141). Both
        //     opened are fixpoint pessimism, the pass is right: invertIndexToClusterToSequence(HashMap targetHash) and
        //     createTreatmentToTargetSequenceIndex(HashMap values) only read the map; the sets they add to are fresh,
        //     held by a fresh map.
        //   2026-11-30, the slowTest gate at maddi-mod 3ec1f8af: reverse 143 -> 213. f5e48414 (#152, a tentative
        //     element carries its modification to the container) met a '~' the closure derived at the wrong array
        //     depth ('copy[i][j] = matrix[i][j]' gave 'copy ~ matrix', so 'copy[i] ∈? matrix'): 70 opened, all arrays
        //     copied, transposed or packed row by row (transpose(double[][]), packArrays(double[],double[]), ...).
        //     The depth rule of LinkComputerImpl.sharesAtElementDepth (gate NOARRAYDEPTHSHARE) closes all 70. One
        //     more closed between 9a251885 and 3ec1f8af, createTreatmentToTargetSequenceIndex(HashMap values) of the
        //     OVERLAPBYTYPE pair above: 143 -> 142, divergences unchanged (41, the same lists).
        //   2026-12-02, maddi 25c735639 (#56, JDK hints for java.nio, java.sql, java.text): reverse 142 -> 143, +2 -1.
        //     Closed: generateAnimationCommand(ArrayList animations), a read the new hints now see. Opened, twice (the
        //     function in switch_fors_compiles and _selected_withunit): currentRowToString(ResultSet rs), which only
        //     calls getters. The ResultSet getters were hinted, ResultSetMetaData was not: meta.getColumnCount() and
        //     meta.getColumnType() read modifying, and the metadata from rs.getMetaData() carried that to rs. With
        //     ResultSetMetaData hinted read-only (all of its methods), both close: 143 -> 141.
        //   2026-12-07, after the maddi slowTest gate 47852269626 (maddi d23a529b5, maddi-mod 08ffd1348, 143 reverse).
        //     maddi-mod 776ba348d (Stage 6, VFIDENT=position) moved 141 -> 143, +3 -1 (bisected 12-06). Closed:
        //     buildStatement(PreparedStatement, Object[]):1:parameters. Opened: convertToHexValue(byte[]),
        //     bytesToHexString(byte[]), hashToString(byte[]), all 'for (byte b : arr) formatter.format(fmt, b)':
        //     position identity gave the loop variable its 'b ∈ arr.§$s' link, and the fixpoint's '∋' rule carried
        //     b's modification (Formatter.format's Object... is @Modified) to arr. The immutable-element cut
        //     (WriteLinksAndModification.canBeModified, gate NOIMMUTABLEELEMENTCUT) closes exactly those
        //     three: 143 -> 140, A/B on the Mac at the same commit, nothing else moves (divergences identical).
        //   2026-12-09, the cut on every fixpoint link (maddi-mod 796ec98e8, csharp TestDemoGoNoGo.parityWithJava):
        //     140 -> 138, divergences unchanged (13 + 23; propagated 30, seed 6). Closed: Map_Foreach
        //     .forEachUsingEntrySet(Map,BiConsumer):0:map and .jdk_version(Map,BiConsumer):0:map, a Map<String,
        //     String> whose entry's key and value go to action.accept: a link other than '∋' carried the Strings'
        //     modification to map (the reachability pass already cut it).
        //   2026-12-29, maddi-mod eef375360 (maddi 1d8cead83 with the fix of CodeLaser/maddi-mod#335; the test had not
        //     come to its counts since that crash): 138 -> 115, 76 closed and 53 opened; divergences 30 -> 37, 9 closed
        //     and 16 opened. Attributed by switching off, one at a time, every rule added since 2026-12-09, on the 122
        //     files that moved (they give the same lines alone as in the corpus), and with older hints on the corpus.
        //     The two largest closings were confirmed on the whole corpus.
        //     Closed, the two sides now agree:
        //       53 NOIMMUTABLESTOREDCUT (3c1d17db8): 'oos.writeObject(o)' and 'new InputStreamReader(in, charset)' do
        //          not modify o and charset because the stream they are stored next to is modified (the fixpoint moved).
        //       19 NORECEIVERVIEWLOCAL (f3e61ec03, #249): 'Enumeration e = map.keys(); e.nextElement()' reaches map
        //          through the view in the local (the pass moved).
        //        3 the hint that Method.invoke modifies its target (maddi 7505b6ef0): callGetter, callSetter, setProperty.
        //        1 NOTEMPDROP (64c0ea2ae, #268): PropertiesLoaderUtils.loadAllProperties:1:classLoader.
        //     Opened:
        //       45 NOFUNCTIONPARAMETERIGNORED (ea518d124, #160): a FileFilter, Runnable, BiFunction, .. parameter ignores
        //          modifications, and 12 test methods that pass one on. The pass is right, by that rule.
        //        3 NOPARAMLOCAL (1b034fe4a, #9): concat(Object toArray, int, Object[] arrs) twice, concatSameType; arrs
        //          is only read, the pass is right. Also closed by NOHELDBYNEW and by NODROPOLDVALUE.
        //        2 NOHELDBYNEW (eaf301643, #263): buildStatement(PreparedStatement, Object[]):1:parameters, only read, the
        //          pass is right (also closed by NODOWNCASTCUT); notifyObservers(Object):0:arg, not judged: the hint of
        //          Observer.update says nothing about its argument.
        //        1 NOCALLSONLY (55d177441): the field xchangeElementContents, only read, the pass is right.
        //        2 NOLAMBDAIMPLEMENTATION (bc000c9c2, #282): ArrayList_AddAt.$5 and .$8.apply(TestMethod):0:method, an
        //          interface that only lambdas implement; they modify the list they are handed, not themselves, so the
        //          pass is right. Bisected: the switch closes the two at the merge that opened them (032bc551d), no
        //          longer at eef375360, where another rule gives the fixpoint the same verdict.
        //   2026-12-29, maddi-mod 6d546911b (CodeLaser/maddi-mod#141, gate NOFUNCTIONFIELDIGNORED): 115 -> 119,
        //     divergences unchanged. Opened: the fields Map_Compute.concatWithKey, Map_Merge.concatFunction and the same
        //     two in the _RV classes, 'final BiFunction<..> concatWithKey = (k, v) -> k + v': calling the function in a
        //     final field does not modify it. Only the pass has the rule, and it is right: the lambdas modify nothing.
        //     With the gate, the list is that of the entry above.
        //   2026-12-31, the opt-ins of CodeLaser/maddi-mod#347, #349 and #351 by default: 119 -> 118, divergences unchanged.
        //     Closed: Map_Foreach.forEachUsingMapForEach(Map, BiConsumer):0:map, 'map.forEach(action)'. The pass had it
        //     unmodified, and now the fixpoint does too: what the action does is up to the caller (NOSTOREDTOFUNCTION).
        Assertions.assertEquals(118, totalRev,
                "reverse divergences are expected since design A (110695ece) retired the "
                + "walkable-summary seed channel; re-baseline deliberately, and reclassify");
        // Re-baselined 2026-09-22 for the RECEIVER-DISCLAIMER rule (@IgnoreModifications on a parameter now
        // disclaims what that object DOES to the arguments it is handed, not only the object itself; see
        // MethodModification.go's receiverDisclaimed and its mirror in ShadowModificationPass). Exactly ONE
        // divergence disappears, and it classifies cleanly: unmodifiedParameter 812 -> 811, entirely in the
        // SEED class (41 -> 40), with propagated (814) and the 263 reverse divergences untouched. That is the
        // shape the change predicts — the pass was SEEDING a boundary callee's @Modified parameter at a call
        // site whose receiver is disclaimed, where MethodModification (which filters the receiver out of its
        // own modified set) was not; the two now agree, so the disagreement is gone. Direction matters here:
        // gating only the engine side took this to 814, i.e. MORE disagreement, which is how the missing
        // mirror was found in the first place.
        // Both fixes above apply together, measured on this corpus with both present.
        // 2026-10-20, maddi-mod b265dc8f (#55): unmodifiedParameter 49 -> 43, {propagated 44 -> 46, seed 18 -> 10};
        // classified with the reverse re-baseline above.
        // 2026-10-30: unmodifiedField 12 -> 13, unmodifiedParameter 43 -> 34, {propagated 46 -> 38, seed 10};
        // classified with the reverse re-baseline above.
        // 2026-11-11: nonModifyingMethod 1 -> 0 {propagated 38 -> 37}, #100's onChange(); classified above.
        // 2026-11-21: unmodifiedField 13 -> 16, unmodifiedParameter 34 -> 25 {propagated 37 -> 33, seed 10 -> 8};
        // classified with the reverse re-baseline above (#127's ten, the 11-13 closings).
        // 2026-12-02, maddi-mod 92a4fa42 (CodeLaser/maddi-mod#186, a field modified through a block's local is read at
        // the end of every block): unmodifiedField 16 -> 14, unmodifiedParameter 25 -> 23 {propagated 33 -> 31, seed
        // 8 -> 6}, 4 closed and none opened, reverse unchanged (A/B with the commit reverted: same 143 REV lines). One
        // shape, twice (ArrayList_RetainAll and its _Copy): `testCase.other.retainAll(...)` inside the loop over the
        // test cases modifies TestData.other (seed), and so TestData.<init>'s `other` (propagated); the fixpoint read
        // only the method's last statement, where the loop's local is gone, and now agrees with the pass.
        // 2026-12-07: unmodifiedField 14 -> 13 {propagated 31 -> 30}, one closed. Present with NOIMMUTABLEELEMENTCUT=1
        // as well, so it came in at or before maddi-mod 08ffd1348 (the gate's tuple, whose reverse assertion failed
        // first and hid it). ⚠ Not bisected or classified yet.
        // 2026-12-09, maddi-mod a5419d967 (a callee's own parameter no longer enters its caller's modified set, gate
        // NOFOREIGNPARAMETER): unmodifiedParameter 23 -> 17 {seed 6 -> 0}, reverse unchanged; A/B with the gate at the
        // same commit, nothing else moves. Closed, all in collections_layered: the SAM parameters of ArrayList_AddAll
        // .TwoListConsumer.implementation (0:list, 1:other), ArrayList_AddAt.TestMethod.apply (0:list),
        // ArrayList_Contains.ListElementPredicate.implementation (0:list), ArrayList_ContainsAll.TwoListPredicate
        // .implementation (0:list, 1:other). The pass seeded them from callers' summaries, which listed them.
        // 2026-12-29, maddi-mod eef375360: nonModifyingMethod 0 -> 15, unmodifiedField 13 -> 12, unmodifiedParameter
        // 17 -> 10 {propagated 30 -> 22, seed 0 -> 15}; attributed as the reverse re-baseline above.
        // Opened, 16: the 15 seeds are methods of anonymous classes that modify a captured parameter, 'new Runnable() {
        // run() { closeBuffer(buffer) } }' (NOCAPTUREDPARAMETER, c907320b6, #324): the pass is right, the fixpoint does not
        // have the rule. isEmpty(Object):0:data is the target of Method.invoke (the hint of maddi 7505b6ef0).
        // Closed, 9: digestInputStream, addFileToClassPath, classLoaderFromPath, OrderedProperties.read, sha256Digester, an
        // argument that a constructor modifies (NOCONSTRUCTORARGUMENTS, 30e3d5fe0, #218); the jarFile of two
        // getImplementationVersion (hints, maddi f3cc0bd85); toString(double[][],int,int):0:A (NOCONSUMEDLINKED, b242eca76,
        // #278); the field synthesizer (NOREUSETAIL, 893881f0b, #262).
        Assertions.assertEquals(
                Map.of("nonModifyingMethod", 15, "unmodifiedField", 12, "unmodifiedParameter", 10),
                byProperty);
        Assertions.assertEquals(Map.of("propagated", 22, "seed", 15), byClass);
    }

    private volatile int totalMethods, totalSeeds, totalEdges, totalMissingArgLinks, totalUnprojectedReceivers;

    private synchronized void accumulate(ShadowModificationPass.Report r) {
        totalMethods += r.methods();
        totalSeeds += r.seeds();
        totalEdges += r.edgeCount();
        totalMissingArgLinks += r.callSitesWithoutArgumentLinks();
        totalUnprojectedReceivers += r.unprojectedReceivers();
    }
}
