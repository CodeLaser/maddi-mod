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

package io.codelaser.maddi.run.kotlinmain;

import io.codelaser.maddi.run.config.ShippedAnalysisResults;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.codelaser.maddi.cst.api.element.SourceSet;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.runtime.RuntimeImpl;
import io.codelaser.maddi.inspection.kotlin.KotlinInspector;
import io.codelaser.maddi.inspection.mixed.MixedProjectInspector;
import io.codelaser.maddi.inspection.resource.InputConfigurationImpl;
import io.codelaser.maddi.run.config.util.JsonStreaming;
import io.codelaser.maddi.util.corpus.Corpora;

/**
 * The second Kotlin corpus, and the one that exercises what {@link TestCoilJvmSlice} cannot.
 *
 * <p>Where coil is Kotlin Multiplatform — forcing a hand-assembled configuration covering one flattened
 * source set — detekt is a plain multi-module Kotlin/JVM Gradle build. That means two firsts:
 * <ol>
 *   <li>its {@code inputConfiguration.json} comes from the <b>{@code --compile-log}</b> route, so
 *   {@code ParseKotlincList} + {@code CompileListToSourceSets} are exercised against a real build for the
 *   first time: 32 {@code kotlinc} invocations become <b>31 source sets</b> linked by output identity, with
 *   82 library jars and generated-source directories (buildConfig, kotlin-dsl accessors) picked up;</li>
 *   <li>it is a genuine <b>multi-source-set</b> parse — {@code detekt-core} alone depends on 18 others —
 *   whereas coil is one set, so cross-source-set resolution in dependency order is under test here.</li>
 * </ol>
 * Roughly 1,000 {@code .kt} files against coil's 101. detekt has no compiled Java at all (its nine
 * {@code .java} files are test <i>resources</i>).
 */
@Tag("slow")
public class TestDetektCorpus {
    private static final Logger LOGGER = LoggerFactory.getLogger(TestDetektCorpus.class);

    private static final String CORPUS = "detekt";

    /** A floor, not an exact count, so a detekt version bump does not make this brittle. */
    private static final int PRIMARY_TYPE_FLOOR = 1_000;
    private static final int SOURCE_SET_FLOOR = 25;

    private static Path config() {
        return Corpora.oss(CORPUS).requireCompleteConfig();
    }

    private static InputConfigurationImpl read(Path config) throws IOException {
        return JsonStreaming.objectMapper().readValue(config.toFile(), InputConfigurationImpl.class);
    }

    /**
     * The pure-Kotlin path over the whole multi-module project. This is the one that says whether the front
     * end handles a real Kotlin codebase at scale, and it is deliberately independent of the Java-stub
     * machinery below.
     */
    @Test
    public void parsesViaTheKotlinInspector() throws IOException {
        Path config = config();
        KotlinInspector inspector = new KotlinInspector(new RuntimeImpl());
        inspector.initialize(read(config));

        Map<SourceSet, List<TypeInfo>> bySourceSet = inspector.parseFromConfiguration();
        int primaryTypes = bySourceSet.values().stream().mapToInt(List::size).sum();
        LOGGER.info("detekt: {} primary type(s) over {} source set(s)", primaryTypes, bySourceSet.size());
        assertTrue(bySourceSet.size() >= SOURCE_SET_FLOOR,
                "expected at least " + SOURCE_SET_FLOOR + " source sets, got " + bySourceSet.size());
        assertTrue(primaryTypes >= PRIMARY_TYPE_FLOOR,
                "expected at least " + PRIMARY_TYPE_FLOOR + " primary types, got " + primaryTypes);
    }

    /**
     * The mixed parse, which is what the shipping CLI runs. detekt has no Java source sets, so no Java stub is
     * generated or compiled — that step exists only so javac can resolve Kotlin types for Java source, and
     * there is none. It is still the stricter path: the openjdk inspector owns the shared core, and every
     * library type the Kotlin front end touches is loaded from bytecode through it.
     */
    @Test
    public void parsesViaTheMixedProjectInspector() throws IOException {
        Path config = config();
        MixedProjectInspector.Result result = new MixedProjectInspector().parse(read(config));
        LOGGER.info("detekt, mixed parse: {} Kotlin + {} Java type(s)",
                result.getKotlinTypes().size(), result.getJavaTypes().size());
        assertTrue(result.getKotlinTypes().size() >= PRIMARY_TYPE_FLOOR);
        assertEquals(List.of(), result.getJavaTypes(), "detekt has no compiled Java sources");
    }

    /**
     * The <b>annotated APIs for the JDK</b>. Without them every library type is an unknown, and the analysis
     * cannot conclude anything positive about a type built on one — which is exactly what happened the first
     * time this ran: {@code @FinalFields=1320, @Mutable=428} and not one immutable type. Since #137 these are the
     * shipped results a default run loads (the JDK's, and libs.jar's, Kotlin and kotlinx among them), as in the Java
     * corpus tests ({@code TestFernflower} et al.).
     */
    private static final List<String> JDK_ANNOTATED_APIS = ShippedAnalysisResults.available(TestDetektCorpus.class);

    /**
     * Prep <b>and</b> the iterating modification/immutability analysis, over the whole project — the first time
     * the modification analyzer has run on Kotlin. It converges in seven iterations over ~9,200 elements,
     * ending in certification.
     *
     * <p>The immutability assertion is the point. With the JDK annotated APIs loaded the verdicts are
     * {@code @Immutable=676, @Immutable(hc=true)=137, @FinalFields=517, @Mutable=418}; without them the first
     * two are <b>zero</b> and almost everything piles up in {@code @FinalFields}. A corpus run that quietly
     * lost the AAPI would still converge, still report thousands of verdicts, and still look like a success —
     * so the floor below is what makes that visible.
     *
     * <p>The isolated elements are prep failures, all one cause today
     * ({@code Trying to overwrite a value for property variableData}); their ceiling keeps the fault-tolerant
     * run honest, since one that skipped half the corpus would otherwise also look like a success.
     */
    @Test
    public void runsModificationAnalysis() throws IOException {
        Path config = config();
        RunMixedPrepAnalyzer.Summary summary =
                new RunMixedPrepAnalyzer().go(read(config), true, JDK_ANNOTATED_APIS);
        LOGGER.info("detekt modification: {} primary type(s), analysis order {}, {} isolated by prep,"
                    + " {} immutable type(s)", summary.primaryTypes(), summary.analysisOrderSize(),
                summary.prepErrors(), summary.immutableTypes());
        assertTrue(summary.primaryTypes() >= PRIMARY_TYPE_FLOOR,
                "expected at least " + PRIMARY_TYPE_FLOOR + " primary types, got " + summary.primaryTypes());
        assertTrue(summary.analysisOrderSize() > 5_000,
                "expected a substantial analysis order, got " + summary.analysisOrderSize());
        assertTrue(summary.prepErrors() < 50,
                "prep isolated " + summary.prepErrors() + " elements; that is no longer a tail");
        assertTrue(summary.immutableTypes() > 300,
                "expected the JDK annotated APIs to yield immutable types, got " + summary.immutableTypes()
                + "; zero means they were not loaded");

        // ⭐ THE RATCHET. The floors above answer "did this run at all"; they cannot see a regression of
        // several hundred placeholders, which is the quantity this campaign actually moves (6,057 -> 4,704
        // over a month). Two-sided on purpose — see CensusRatchet: an improvement must be recorded here in
        // the commit that earns it, because a bound nobody tightens stops measuring.
        //
        // Measured 2026-09-25 (a jump elvis as a branch of a value `if`; a property initializer only a statement can
        // hold, in the constructor), on the pinned detekt checkout, in a --rerun slowTest whose roll-call was read: 8
        // placeholders in 6 of 1,384 types and 6 of 7,759 members; 641 immutable types, 0 isolated by prep. Previous:
        // 10 / 8 / 8 (the innermost implicit receiver wins; `a?.m[k]` guarded whole; unary operator calls; a `try` as a
        // lambda's value; no `$default` constructor for an annotation); 15 / 13 / 13 (a value class's member as its static
        // `name-impl`; `Destructured.componentN()` as the body kotlinc inlines); 18 / 15 / 15 (a local extension function's receiver inside a nested receiver lambda; a Java static through a
        // nested class or a static import); 25 / 18 / 20 (`val a = IntArray(n) { v }` as kotlinc's filling loop); 28 / 20 / 22 (a bound extension reference as
        // the lambda binding its receiver); 31 / 21 / 24 (`f(a, x ?: return)`: a jump in
        // argument position, where nothing before it can observe the move);
        // 33 / 23 / 26, measured 2026-09-24 (a delegate's `by` expression converted where kotlinc initializes it, so it reads
        // constructor parameters; implicit receivers typed by a smart cast or a type parameter), on the pinned detekt
        // checkout, in a --rerun slowTest whose roll-call was read: 33 placeholders in 23 of 1,384 types and 26 of
        // 7,761 members (+2: the synthetic instance initializers those delegates are now converted in); 641 immutable
        // types, 0 isolated by prep. Previous: 37 / 26 / 30 (a primitive's infix members as Java operators); 39 / 28 / 32 (a delegated
        // EXTENSION property: accessors taking the receiver, passed as `thisRef`); 45 / 30 / 35 (a jump as a
        // function's expression body: `= throw E()`, `= x ?: throw E()`); 49 / 34 / 39 (`a[i] = v` / `a[i]`
        // through a MEMBER extension operator, an instance method of the declaring object); 57 / 35 / 40 (a `by lazy` read against the class-file `kotlin.Lazy`); 67 / 40 / 50
        // (a member on a smart-cast or type-parameter receiver, looked up on the component that declares it); 74 / 44 / 54
        // (`AutoCloseable.use`, whose facade is in another JVM package; a function-typed property called like a
        // method; a receiver-typed parameter invoked with its receiver implicit; 1 revealed inside a `use { }` it had
        // swallowed); 79 / 47 / 59 (intrinsics spelled as calls: `a.get(i)`/`a.set(i, v)` on a JVM array,
        // `s.plus(x)`, a primitive member on a boxed receiver); 85 / 50 / 64 (a vararg callee called with an omitted default or a parameter after the vararg,
        // bound as kotlinc binds it; `$default` for a vararg function; members 7,756 -> 7,759 are the new
        // `$default`s); 95 / 56 / 71 (values named through a type:
        // an enum constant or nested object behind a qualifier chain or an import, a companion's `@JvmField`/`const`
        // as the outer class's static field, `String.format`); 117 / 69 / 85 (suspend
        // functions in their JVM shape: a trailing `Continuation`, and every call passing one); 140 / 75 / 95 (a
        // destructured value evaluated once; `val (a, b) = x ?: return`; `new T[n]`); 154 / 77 / 100 (block-bodied computed getters; accessor bodies lowered as function bodies;
        // `return if` and a lambda's result `if`); 166 / 84 / 112 (for-loop destructuring, array `size`,
        // boolean `==`, `..<`); 193 / 94 / 122 (array loads and stores,
        // extension index operators, `String.get`); 213 / 95 / 124 (captured types,
        // `map.keys`/`entries`, enum `entries`); 277 / 134 / 176 (local functions); 323 / 143 / 190 (`?: continue/break/return@label` and `x = y ?: return`; `throw` as a
        // lambda's result; annotated expressions); 358 / 160 / 218 (class literals, Java library statics); 444 / 176 / 258 (companion `invoke`,
        // `arrayOf`); 467 / 197 / 280 (destructured
        // lambda parameters); 591 / 208 / 302 (library companions);
        // 657 / 233 / 348
        // (top-level properties of another file or a library); 755 / 288 / 412 (members of a
        // primitive); 849 / 297 / 433 (`super` dispatch, Java
        // default constructors, implicit extension properties); 1,045 / 359 / 566 (context parameters); 1,083 / 360 / 586 (nested and
        // smart-cast receivers); 1,351 / 371 / 621 (member extensions); 2,256 / 434 / 864 and 667 (implicit-receiver members); 3,434 / 579 / 1,609 and 668 (class-file shells, extension
        // references); 4,701 (property references); 4,704 at 29e951ea1; 4,744 at fbe6b138a. 5 on 2026-11-17 (maddi
        // efd63f995/bbddaca99: reified `T::class`, import aliases, `Number.toLong()`, companion supertypes). 3 at maddi
        // 19e5fcec3 (a library `var`'s facade setter: kotlinx.html's `id = …`; `Result.getOrNull()`): all in Gradle build logic.
        // 1 at maddi 74b3f8f11, with the configuration recording build-logic's kotlinc plugin options (kotlin-dsl's
        // sam-with-receiver and assignment, applied to that module only): a configuration invoked as a function
        // (maddi#221).
        CensusRatchet.noWorseThan("detekt placeholders", summary.placeholders(), 0);
        CensusRatchet.noWorseThan("detekt elements isolated by prep", summary.prepErrors(), 0);
        // Re-baselined deliberately, twice, each time because more code was READ, never because a lowering was
        // found wrong (gap doc §7.26, §7.27): 668 -> 667 (three transitive moves), 667 -> 665 (OutputReport and
        // CheckstyleOutputReport, through the interface's aggregate over its implementations -- the class alone,
        // reproduced verbatim, does not move, and the member-extension row of TestLoweredShapesVsJava agrees);
        // 665 -> 666 (IgnoreAnnotatedKt up, once its one reader resolved; NOT explained -- §7.32).
        // 666 -> 667 (local functions, §7.38): chains that ran through an unread local function were UNDETERMINED
        // and now resolve. Analyzer and FunCoroutineLaunchesTraverseHelper down (both reveals), AnalysisFacade,
        // Detekt and PathFilters up (PathFilters through the Iterable.any contract).
        // 667 -> 666 (§7.44): UtilityClassConstructor, a reveal -- its `it.isPublic == publicModifier` was a
        // placeholder, and reading it passes the field's constructors to unannotated library members.
        // 666 -> 641 (2026-09-24, NOT a Kotlin change: the engine commits merged at e78616190 -- type independence
        // walking interfaces, Iterable @ImmutableContainer(hc = true) -- measured on that merge with no front-end
        // change). About twenty holders of a Collection/List/Map moved IMMUTABLE_HC -> FINAL_FIELDS (ConfigSpec,
        // RuleSet, Issue, the *Spec interfaces); TestCollectionHoldersVsJava shows Java's twins get FINAL_FIELDS too.
        // 641 -> 636 (2026-09-28, the analyzer tier's construction fixes, A/B on the verdict dump): every mover is a
        // verdict the Java twin gives too. Finding, PluginsHolder, DefaultAnalysisResult hold a passed collection
        // or object and have an `init { require(…) }` block: their fields' links were UNDECIDED in the block's data
        // and cycle breaking wrote @Independent optimistically; since CodeLaser/maddi#84 the block's links are merged and they read
        // @Dependent, FINAL_FIELDS like KeepCtor's Java twin. Alias (`vararg val values: String`, CodeLaser/maddi#86): the stored
        // array is the caller's. DetektCollector, XmlEscapeSymbols (CodeLaser/maddi#85): initializers reading a constructor
        // parameter now run in the constructor, which stores what they build from it. RuleSetProvider follows its
        // implementations. ValuesWithReasonDefault is unstable across runs (636/637; @FinalFields at the 641 baseline,
        // @Immutable(hc=true) in one of three runs since), inside the tolerance -- not counted as a mover.
        // 636 -> 645 (2026-12-28, maddi-mod#336): 647 before maddi 87edcbd22, which runs the reachability pass for Kotlin
        // by default, as for Java. With the pass, counting nested types: Config.$0 and AbstractYamlConfigValidator up; down are
        // Builder (its build() is @Dependent, as ReportsSpecBuilder's hands out its own mutable collection),
        // ClassloaderAware (closeLoaderIfNeeded() closes the class loader) and InstanceOfCheckForExceptionKt (a
        // constant passed to a library function without annotated API; probably too cautious, not traced).
        CensusRatchet.noWorseThanAtLeast("detekt immutable types", summary.immutableTypes(), 645);
    }
}
