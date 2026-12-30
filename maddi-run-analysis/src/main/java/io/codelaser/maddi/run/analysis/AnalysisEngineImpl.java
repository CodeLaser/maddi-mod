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

package io.codelaser.maddi.run.analysis;

import java.io.File;
import java.io.IOException;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.codelaser.maddi.aapi.parser.AnalysisHints;
import io.codelaser.maddi.aapi.parser.AnalysisHintsCompiler;
import io.codelaser.maddi.aapi.parser.AnalysisHintsComposer;
import io.codelaser.maddi.analysis.api.AnalysisEngine;
import io.codelaser.maddi.analysis.api.AnalysisProblem;
import io.codelaser.maddi.analysis.api.HintsSpec;
import io.codelaser.maddi.analysis.api.ModificationOptions;
import io.codelaser.maddi.analysis.api.ModificationOutcome;
import io.codelaser.maddi.analysis.api.ModificationRequest;
import io.codelaser.maddi.analysis.api.NullabilityTarget;
import io.codelaser.maddi.analysis.api.PrepOutcome;
import io.codelaser.maddi.analysis.api.PrepRequest;
import io.codelaser.maddi.callgraph.ComputeCallGraph;
import io.codelaser.maddi.callgraph.DependencyGraph;
import io.codelaser.maddi.cst.api.analysis.Codec;
import io.codelaser.maddi.cst.api.analysis.Message;
import io.codelaser.maddi.cst.api.analysis.Property;
import io.codelaser.maddi.cst.api.element.Element;
import io.codelaser.maddi.cst.api.element.SourceSet;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.InfoMapView;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.output.Qualification;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.impl.analysis.ConsumptionEdgeRecorder;
import io.codelaser.maddi.cst.impl.analysis.LinkFacts;
import io.codelaser.maddi.cst.impl.analysis.NullabilityFacts;
import io.codelaser.maddi.inspection.api.integration.JavaInspector;
import io.codelaser.maddi.inspection.api.integration.JavaInspectorFactory;
import io.codelaser.maddi.modification.analyzer.CheckpointWriter;
import io.codelaser.maddi.modification.analyzer.IteratingAnalyzer;
import io.codelaser.maddi.modification.analyzer.impl.ElementSummary;
import io.codelaser.maddi.modification.analyzer.impl.EventualCluster;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.analyzer.impl.StaticSideEffectAnalyzerImpl;
import io.codelaser.maddi.modification.analyzer.nullability.NullabilityPass;
import io.codelaser.maddi.modification.analyzer.nullability.Policy;
import io.codelaser.maddi.modification.analyzer.shadow.ShadowModificationPass;
import io.codelaser.maddi.modification.common.AnalyzerException;
import io.codelaser.maddi.modification.common.defaults.ShallowMethodAnalyzer;
import io.codelaser.maddi.modification.common.util.Culprits;
import io.codelaser.maddi.modification.link.impl.LinkFactsImpl;
import io.codelaser.maddi.modification.link.io.LinkCodec;
import io.codelaser.maddi.modification.prepwork.CarryDerived;
import io.codelaser.maddi.modification.prepwork.ClearDerived;
import io.codelaser.maddi.modification.prepwork.MethodAnalyzer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.io.AnalysisFingerprint;
import io.codelaser.maddi.modification.prepwork.io.DecoratorImpl;
import io.codelaser.maddi.modification.prepwork.io.IncrementalState;
import io.codelaser.maddi.modification.prepwork.io.LoadAnalysisResults;
import io.codelaser.maddi.modification.prepwork.io.PrepWorkCodec;
import io.codelaser.maddi.modification.prepwork.io.WriteAnalysisResults;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;
import io.codelaser.maddi.util.Trie;

/**
 * The implementation of {@link AnalysisEngine}, registered for {@link java.util.ServiceLoader} both in
 * {@code module-info.java} ({@code provides}) and in {@code META-INF/services} (class-path callers: the build
 * plugins' workers, the IDE daemon).
 * <p>
 * The bodies are the ones the run drivers held before split stage 3, moved rather than rewritten: the prep and
 * modification blocks of run-openjdk's {@code RunAnalyzer}, including its experimental environment gates, which
 * run only when {@link ModificationOptions#environmentGates()} asks for them.
 */
public class AnalysisEngineImpl implements AnalysisEngine {
    private static final Logger LOGGER = LoggerFactory.getLogger(AnalysisEngineImpl.class);

    @Override
    public String name() {
        return "maddi-run-analysis";
    }

    // ---- prep

    @Override
    public PrepOutcome prep(PrepRequest request) {
        // a main method's union over main implementations only (PrepAnalyzer.Options.testImplementationsCount; the
        // default counts test code as main code): --no-test-implementations / test-implementations=false, which the
        // runners put on the request; TESTIMPLEMENTATIONS=0 as the environment fallback
        boolean testImplementationsCount = !Boolean.FALSE.equals(request.testImplementationsCount())
                                           && !"0".equals(System.getenv("TESTIMPLEMENTATIONS"));
        PrepAnalyzer prepAnalyzer = request.faultTolerant() == null && testImplementationsCount
                ? new PrepAnalyzer(request.runtime())
                : new PrepAnalyzer(request.runtime(), new PrepAnalyzer.Options.Builder()
                        .setFaultTolerant(Boolean.TRUE.equals(request.faultTolerant()))
                        .setTestImplementationsCount(testImplementationsCount).build());
        ComputeCallGraph ccg = prepAnalyzer.doPrimaryTypesReturnComputeCallGraph(request.primaryTypes(),
                request.moduleInfos(), request.externalsToAccept(), request.parallel(), List.of(), null,
                request.callGraphContributions());
        return new PrepOutcome(ccg, problems(prepAnalyzer.exceptions()));
    }

    private static List<AnalysisProblem> problems(List<AnalyzerException> exceptions) {
        return exceptions.stream()
                .map(ae -> new AnalysisProblem(ae.getInfo(), ae.getCause() == null ? ae : ae.getCause()))
                .toList();
    }

    @Override
    public NullabilityFacts nullabilityFacts(List<Info> order, NullabilityTarget target) {
        // both targets have no platform type: what the pass does not call nullable is non-null (Policy.KOTLIN); the
        // C# printer reads a library's declarations from what the analyzer stored, as TestJavaToCSharp*Facts do. C#
        // also takes the parameter preconditions as non-null, which changes nothing at run time (its ! does not
        // throw); Kotlin does not, where the NPE would move from the method's body to the call (CodeLaser/maddi#125)
        return switch (target) {
            case KOTLIN -> new NullabilityPass(Policy.KOTLIN).go(order);
            case RUST -> new NullabilityPass(Policy.rust()).go(order);
            case CSHARP -> new NullabilityPass(Policy.KOTLIN.withPreconditionsNonNull()).go(order)
                    .orElse(NullabilityFacts.STORED);
        };
    }

    @Override
    public LinkFacts linkFacts(List<Info> order) {
        // read off the METHOD_LINKS the modification run left on the CST: valid only after it, in the same process
        return new LinkFactsImpl(order);
    }

    @Override
    public String outputDump(Runtime runtime, TypeInfo primaryType) {
        return AnalysisFingerprint.normalize(AnalysisFingerprint.dump(runtime, primaryType,
                AnalysisFingerprint.ANALYZER_OUTPUT_ONLY), AnalysisFingerprint.DEFAULT);
    }

    @Override
    public Set<Property> bookkeepingProperties() {
        // prep's per-variable data is the analysis' working state, not a result: it prints object identities, so
        // a client that showed or stored it would see a different value on every run of the same code
        return Set.of(PrepAnalyzer.PREPPED, VariableDataImpl.VARIABLE_DATA, MethodAnalyzer.VARIABLES_OF_ENCLOSING_METHOD);
    }

    // ---- modification

    @Override
    public ModificationOutcome modification(ModificationRequest request) throws IOException {
        // The feature switches are process-wide statics of the analyzer; a request that names one sets it for
        // this run only and puts the previous value back, as the tests that toggled them directly always did.
        ModificationOptions o = request.options();
        boolean sseBefore = StaticSideEffectAnalyzerImpl.ENABLED;
        boolean clusterBefore = EventualCluster.ENABLED;
        boolean culpritsBefore = Culprits.ENABLED;
        if (o.staticSideEffects() != null) StaticSideEffectAnalyzerImpl.ENABLED = o.staticSideEffects();
        if (o.eventualCluster() != null) EventualCluster.ENABLED = o.eventualCluster();
        if (o.culprits() != null) Culprits.ENABLED = o.culprits();
        try {
            return modificationWithSwitchesSet(request);
        } finally {
            StaticSideEffectAnalyzerImpl.ENABLED = sseBefore;
            EventualCluster.ENABLED = clusterBefore;
            Culprits.ENABLED = culpritsBefore;
        }
    }

    private ModificationOutcome modificationWithSwitchesSet(ModificationRequest request) throws IOException {
        ModificationOptions o = request.options();
        JavaInspector javaInspector = request.javaInspector();
        List<Info> order = request.order();

        IteratingAnalyzerImpl.ConfigurationBuilder builder = new IteratingAnalyzerImpl.ConfigurationBuilder();
        if (o.maxIterations() != null) builder.setMaxIterations(o.maxIterations());
        if (o.maxReachabilityRounds() != null) builder.setMaxReachabilityRounds(o.maxReachabilityRounds());
        // DIAGNOSTIC (#158): MAXITER=<n> replaces the pass budget of the first round; every later round (a MODREACH
        // re-derivation) adds the same budget again (convergence-in-call-cycles.adoc, open question 3)
        String maxIter = System.getenv("MAXITER");
        if (maxIter != null) builder.setMaxIterations(Integer.parseInt(maxIter.trim()));
        // DIAGNOSTIC, as MAXITER: MAXREACHROUNDS=<n> overrides ModificationOptions.maxReachabilityRounds, the cap on
        // the MODREACH pass / re-derivation rounds (docs/design/pessimistic-finish.md)
        String maxReachRounds = System.getenv("MAXREACHROUNDS");
        if (maxReachRounds != null) builder.setMaxReachabilityRounds(Integer.parseInt(maxReachRounds.trim()));
        // a run cut short by either cap finishes on the weak side: a cap may weaken verdicts, never strengthen them
        builder.setFinishPessimistically(true);
        if (o.stopWhenCycleDetectedAndNoImprovements() != null) {
            builder.setStopWhenCycleDetectedAndNoImprovements(o.stopWhenCycleDetectedAndNoImprovements());
        }
        if (o.environmentGates()) {
            // SHADOWDIFF (phase-1 reachability diff, PLAN §13) needs LINKED_VARIABLES_ARGUMENTS,
            // which only trackObjectCreations produces; note track-on shifts some verdicts
            // (P2.1 measured: nil cost, 0.12% churn on fernflower)
            builder.setTrackObjectCreations(System.getenv("SHADOWDIFF") != null);
            // MODREACH (PLAN §14 P2.3a, presence-only house convention): post-convergence
            // reachability pass becomes the single writer of the three modification
            // properties; implies trackObjectCreations
            // UNGATED 2026-08-01 alongside EVENTUALCLUSTER: the eventual layer needs the honest,
            // post-cutover modification state (without it the abstract-union race returns);
            // MODREACH=0 is the opt-out
            builder.setModificationViaReachability(!"0".equals(System.getenv("MODREACH")));
        } else {
            if (o.trackObjectCreations() != null) builder.setTrackObjectCreations(o.trackObjectCreations());
            if (o.modificationViaReachability() != null) {
                builder.setModificationViaReachability(o.modificationViaReachability());
            }
        }
        if (o.faultTolerant() != null) builder.setFaultTolerant(o.faultTolerant());
        if (o.warnNearMisses() != null) builder.setWarnNearMisses(o.warnNearMisses());
        // after the gates: nullability needs trackObjectCreations, which SHADOWDIFF's gate would turn off again
        if (Boolean.TRUE.equals(o.nullability())) builder.setNullability(true);
        // docs/roadmap/ownership.md: the ownership pass, experimental; after the gates for the same reason
        if (o.environmentGates() && System.getenv("OWNERSHIP") != null) builder.setOwnership(true);
        // stage 5: an application, whose public callees are called only from the analysed sources
        if (o.environmentGates() && "closed".equals(System.getenv("OWNERSHIP_WORLD"))) builder.setOwnershipClosedWorld(true);
        // the options' own switches, which the IDE daemon sets (it runs without the environment gates)
        if (Boolean.TRUE.equals(o.ownership())) builder.setOwnership(true);
        if (Boolean.TRUE.equals(o.ownershipClosedWorld())) builder.setOwnershipClosedWorld(true);
        IteratingAnalyzer analyzer = new IteratingAnalyzerImpl(javaInspector, builder.build());
        if (request.valueFeed() != null) {
            analyzer.setValueFeed(request.valueFeed());
        }

        String checkpointDir = o.environmentGates() ? System.getenv("CHECKPOINT") : null;
        boolean checkpoint = checkpointDir != null && !checkpointDir.isBlank();
        if (checkpoint) {
            // task #34: CHECKPOINT=<dir> writes pass-boundary deltas so a crashed multi-hour run can
            // resume; CHECKPOINT_RESTORE (presence, with CHECKPOINT set) preloads the directory first —
            // the verify-certify sweep of the resumed run is the soundness net. Value-carrying gates,
            // FPDUMP convention.
            if (System.getenv("CHECKPOINT_RESTORE") != null) {
                try {
                    int loaded = new LoadAnalysisResults(javaInspector.runtime(), javaInspector.mainSources())
                            .goDirTolerant(new LinkCodec(javaInspector).restoreCodec(), new File(checkpointDir));
                    LOGGER.info("CHECKPOINT_RESTORE: preloaded {} primary types from {}", loaded, checkpointDir);
                } catch (IOException | RuntimeException e) {
                    LOGGER.error("CHECKPOINT_RESTORE failed, continuing cold: {}", e.toString());
                }
            }
            var linkCodec = new LinkCodec(javaInspector);
            analyzer.setValueFeed(new CheckpointWriter(javaInspector.runtime(), linkCodec::codec,
                    new File(checkpointDir)));
            LOGGER.info("CHECKPOINT: writing pass-boundary deltas to {}", checkpointDir);
        }
        // what the carry could not bring along, as it names a declaration that is gone: analysed again (#353)
        Set<Info> notCarried = new HashSet<>();
        Set<TypeInfo> notCarriedFrom = new HashSet<>();
        if (request.carryFrom() != null) {
            InfoMapView view = javaInspector.lastRewireInfoMap();
            if (view == null) throw new IllegalArgumentException("carryFrom without a re-parse that rewired");
            for (TypeInfo oldType : request.carryFrom()) {
                Set<Info> ofType = CarryDerived.primaryType(oldType, view);
                if (!ofType.isEmpty()) {
                    notCarried.addAll(ofType);
                    notCarriedFrom.add(oldType);
                }
            }
            // the carry was the memo's last reader: let the previous generation go
            view.releaseRewireMemo();
            LOGGER.info("Carried the analyzer output of {} rewired primary type(s); {} element(s) name something that is "
                        + "gone, and are analysed again", request.carryFrom().size(), notCarried.size());
        }
        // a seeded request is a warm analysis of the objects an earlier analysis left; the environment gate is the
        // CLI's INCREMENTAL=<checkpoint dir>, a cold parse with restored values
        Set<Info> initialDirty = request.seed() != null ? request.seed()
                : o.environmentGates() ? incrementalSeed(request, analyzer) : null;
        if (initialDirty != null && !notCarried.isEmpty()) {
            initialDirty = new HashSet<>(initialDirty);
            initialDirty.addAll(notCarried);
        }

        DependencyGraph graph = request.graph();
        if (initialDirty != null) {
            // clear-before-recompute: a dirtied element's carried cross-type-derived values
            // must not block the fresh, possibly-lowering re-analysis
            // (statement- and variable-level values included: see ClearDerived)
            Consumer<Info> clearHook = ClearDerived::element;
            if (request.seedPrevious() != null) {
                Set<TypeInfo> previous = new HashSet<>(request.seedPrevious());
                previous.addAll(notCarriedFrom);
                analyzer.setPriorSummaries(ElementSummary.ofTypes(previous));
            }
            analyzer.analyze(order, graph, initialDirty, clearHook);
        } else if (graph != null) {
            analyzer.analyze(order, graph, null, null); // graph enables worklist narrowing (default ON, NOWORKLIST=1 opts out)
        } else {
            analyzer.analyze(order);
        }

        // phase-1 shadow diff (PLAN §13): one-shot reachability over the converged artifacts,
        // no writes; names the frozen optimistic values the evidence contradicts (§9.4 cross-read)
        if (o.environmentGates() && System.getenv("SHADOWDIFF") != null) {
            try {
                var report = new ShadowModificationPass().go(order);
                LOGGER.info("SHADOWDIFF {}", report.summary());
                // cause chain appended: distinguishes direct refused-downgrades from the E2/E6
                // union-over-implementations conservatism (§7.2) when classifying
                report.divergences().stream()
                        .sorted(Comparator.comparing(Object::toString))
                        .forEach(d -> LOGGER.info("SHADOWDIFF DIV {} || {}", d, report.explain(d.info())));
                // reverse = the pass missed something frozen-modified: a shadow-pass gap, must be
                // triaged to zero before the pass can gate phase 2 (its own soundness contract)
                report.reverseDivergences().forEach(d -> LOGGER.info("SHADOWDIFF REV {}", d));
            } catch (RuntimeException | AssertionError | StackOverflowError e) {
                LOGGER.error("SHADOWDIFF failed: {}", e.toString());
            }
        }
        // CODECAUDIT: what of this analysis a stored copy would bring back (CodecAudit)
        if (o.environmentGates() && System.getenv("CODECAUDIT") != null) {
            try {
                new CodecAudit().run(javaInspector, javaInspector.mainSources(), request.primaryTypes());
            } catch (RuntimeException | AssertionError | StackOverflowError e) {
                LOGGER.error("CODECAUDIT failed", e);
            }
        }
        List<Message> messages = analyzer.messages();

        int fpSets = 0;
        if (o.storeFingerprints()) {
            // analysisFingerprint: store each source set's rollup for incremental early-cutoff (docs/design/analysis-rewiring.md)
            fpSets = AnalysisFingerprint.storePerSourceSet(javaInspector.runtime(), request.primaryTypes()).size();
            LOGGER.info("Stored analysis fingerprints for {} source set(s)", fpSets);
        }
        // task #35 phase C: a checkpointed run leaves per-type OUTPUT fingerprints + the
        // recorded consumption edges (CHECKPOINT arms the recorder) so the next run can seed
        // the early-cutoff worklist with changed types + their DIRECT consumers
        if (checkpoint) {
            try {
                IncrementalState.capture(javaInspector.runtime(), request.primaryTypes(),
                                ConsumptionEdgeRecorder.edgesSnapshot())
                        .save(new File(checkpointDir));
            } catch (IOException | RuntimeException e) {
                LOGGER.warn("Cannot save incremental state: {}", e.toString());
            }
        }
        // a seeded analysis' messages are about its scope only: say which elements that is
        Set<Info> scope = analyzer.lastScope();
        return new ModificationOutcome(messages, fpSets, scope == null ? null : Set.copyOf(scope));
    }

    /**
     * task #35 phase C/D: INCREMENTAL=<dir of a prior CHECKPOINT run> — restore that run's
     * values, detect changed primary types by SOURCE fingerprint, seed the early-cutoff
     * worklist with the changed types' elements, and union the persisted consumption edges
     * into the wake relation. Unchanged elements keep their carried (restored) values; the
     * run stops when the worklist is dry. Value-carrying gate, FPDUMP convention.
     *
     * @return the seed, or null for a cold run
     */
    private static Set<Info> incrementalSeed(ModificationRequest request, IteratingAnalyzer analyzer)
            throws IOException {
        String incrementalDir = System.getenv("INCREMENTAL");
        if (incrementalDir == null || incrementalDir.isBlank()) return null;
        JavaInspector javaInspector = request.javaInspector();
        try {
            var state = IncrementalState.load(new File(incrementalDir));
            if (state.sourceFingerprints().isEmpty()) {
                LOGGER.warn("INCREMENTAL: no usable state in {}; running cold", incrementalDir);
                return null;
            }
            int loaded = new LoadAnalysisResults(javaInspector.runtime(), javaInspector.mainSources())
                    .goDirTolerant(new LinkCodec(javaInspector).restoreCodec(), new File(incrementalDir));
            Set<String> changed = state.changedTypes(request.primaryTypes());
            Set<Info> initialDirty = new HashSet<>();
            int unrestored = 0;
            Map<String, TypeInfo> typesByFqn = new HashMap<>();
            for (var info : request.order()) {
                var pt = info.typeInfo() == null ? null : info.typeInfo().primaryType();
                if (pt == null) continue;
                typesByFqn.putIfAbsent(pt.fullyQualifiedName(), pt);
                if (changed.contains(pt.fullyQualifiedName())) {
                    initialDirty.add(info);
                } else if (info.analysis().isEmpty()) {
                    // the restore's decode tail: an element with NO carried values stays
                    // null (no verification pass in incremental mode). Re-analyzing them
                    // (INCREMENTAL_FILL, presence gate) floods the worklist far past the
                    // tail itself (measured: slower than a cold run on fernflower) — the
                    // real fix is restore coverage (the shared codec fix list). Default:
                    // fast resume, holes counted here and reported.
                    unrestored++;
                    if (System.getenv("INCREMENTAL_FILL") != null) initialDirty.add(info);
                }
            }
            Map<Info, Set<Info>> wake = new HashMap<>();
            state.consumers().forEach((consumedFqn, consumerFqns) -> {
                var consumedType = typesByFqn.get(consumedFqn);
                if (consumedType == null) return;
                Set<Info> consumers = new HashSet<>();
                for (String c : consumerFqns) {
                    var t = typesByFqn.get(c);
                    if (t != null) consumers.add(t);
                }
                if (!consumers.isEmpty()) wake.put(consumedType, consumers);
            });
            if (analyzer instanceof IteratingAnalyzerImpl iai) {
                iai.setExternalWakeEdges(wake);
            }
            LOGGER.info("INCREMENTAL: restored {} type files, {} changed primary type(s), "
                        + "{} dirty seed element(s) ({} unrestored), {} wake-edge sources",
                    loaded, changed.size(), initialDirty.size(), unrestored, wake.size());
            return initialDirty;
        } catch (RuntimeException e) {
            LOGGER.error("INCREMENTAL setup failed; running cold: {}", e.toString());
            return null;
        }
    }

    // ---- results IO

    @Override
    public ResultsLoader resultsLoader(Runtime runtime, SourceSet sourceSetOfRequest) {
        LoadAnalysisResults loader = new LoadAnalysisResults(runtime, sourceSetOfRequest);
        return new ResultsLoader() {
            private Codec prepWorkCodec;

            @Override
            public int load(List<String> directories) throws IOException {
                return loader.go(directories);
            }

            @Override
            public int loadContent(String content) {
                if (prepWorkCodec == null) prepWorkCodec = new PrepWorkCodec(runtime, sourceSetOfRequest).codec();
                return loader.go(prepWorkCodec, content);
            }
        };
    }

    @Override
    public void writeResults(Runtime runtime, String targetDirectory, Trie<TypeInfo> types) throws IOException {
        new WriteAnalysisResults(runtime).write(targetDirectory, types);
    }

    @Override
    public void writeResultsWithLinks(Runtime runtime, JavaInspector javaInspector, SourceSet sourceSetOfRequest,
                                      File targetDirectory, Trie<TypeInfo> types) throws IOException {
        new WriteAnalysisResults(runtime).write(targetDirectory, types,
                new LinkCodec(javaInspector, sourceSetOfRequest).codec());
    }

    // ---- analysis hints

    @Override
    public HintsCompiler hintsCompiler(JavaInspectorFactory javaInspectorFactory) {
        AnalysisHintsCompiler compiler = new AnalysisHintsCompiler(javaInspectorFactory);
        return spec -> compiler.go(toAnalysisHints(spec));
    }

    static AnalysisHints toAnalysisHints(HintsSpec spec) {
        return new AnalysisHints.Builder()
                .setLibraryName(spec.libraryName())
                .setHintsPath(spec.hintsPath())
                .setPackagePrefix(spec.packagePrefix())
                .setPreloadAnalysisResultsDirs(spec.preloadAnalysisResultsDirs())
                .setAnalysisResultsDir(spec.analysisResultsDir())
                .setUpdatedHintsPath(spec.updatedHintsPath())
                .build();
    }

    @Override
    public HintsComposer hintsComposer(JavaInspector javaInspector, Function<SourceSet, String> destinationPackage,
                                       Predicate<Info> accept) {
        AnalysisHintsComposer composer = new AnalysisHintsComposer(javaInspector, destinationPackage, accept);
        return new HintsComposer() {
            @Override
            public Collection<TypeInfo> compose(Collection<TypeInfo> primaryTypes) {
                return composer.compose(primaryTypes);
            }

            @Override
            public Map<Element, Element> translateFromDollarToReal() {
                return composer.translateFromDollarToReal();
            }

            @Override
            public void write(Collection<TypeInfo> apiTypes, File base, Qualification.Decorator decorator)
                    throws IOException {
                composer.write(apiTypes, base, decorator);
            }
        };
    }

    @Override
    public Qualification.Decorator decorator(Runtime runtime, SourceSet sourceSetOfRequest,
                                             Map<Element, Element> translationMap) {
        return translationMap == null ? new DecoratorImpl(runtime, sourceSetOfRequest)
                : new DecoratorImpl(runtime, sourceSetOfRequest, translationMap);
    }

    @Override
    public void applyShallowDefaults(Runtime runtime, Collection<MethodInfo> methods) {
        ShallowMethodAnalyzer shallow = new ShallowMethodAnalyzer(runtime, Element::annotations);
        methods.forEach(shallow::analyze);
    }
}
