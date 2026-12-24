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

package io.codelaser.maddi.modification.analyzer.impl;

import java.io.IOException;
import java.io.PrintWriter;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.codelaser.maddi.analysis.api.AnalysisValueFeed;
import io.codelaser.maddi.callgraph.ComputeAnalysisOrder;
import io.codelaser.maddi.cst.api.analysis.Message;
import io.codelaser.maddi.cst.api.element.ModuleInfo;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.ConsumptionEdgeRecorder;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.graph.G;
import io.codelaser.maddi.inspection.api.integration.JavaInspector;
import io.codelaser.maddi.modification.analyzer.CycleBreakingStrategy;
import io.codelaser.maddi.modification.analyzer.IteratingAnalyzer;
import io.codelaser.maddi.modification.analyzer.SingleIterationAnalyzer;
import io.codelaser.maddi.modification.analyzer.nullability.NullabilityPass;
import io.codelaser.maddi.modification.analyzer.ownership.OwnershipFeed;
import io.codelaser.maddi.modification.analyzer.ownership.OwnershipPass;
import io.codelaser.maddi.modification.analyzer.nullability.Policy;
import io.codelaser.maddi.modification.analyzer.nullability.World;
import io.codelaser.maddi.modification.analyzer.shadow.ShadowModificationPass;
import io.codelaser.maddi.modification.common.util.Culprits;
import io.codelaser.maddi.modification.common.util.TolerantWrite;
import io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl;
import io.codelaser.maddi.modification.link.vf.CanonicalVirtuals;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.LinkComputerImpl;

public class IteratingAnalyzerImpl extends CommonAnalyzerImpl implements IteratingAnalyzer {
    private static final Logger LOGGER = LoggerFactory.getLogger(IteratingAnalyzerImpl.class);
    /**
     * How many MODREACH rounds a run may take (CodeLaser/maddi-mod#19). Each round that writes anything clears the
     * derived family and re-derives it (~17 iterations on timefold); the reverse upgrades a round writes remove,
     * after that re-derivation, the summary entries they caused in callers, which were the seeds keeping other
     * frozen-FALSE nodes reached, so the next round finds those as reverse divergences: one hop up the caller
     * chain per round, contracting about tenfold (timefold: 1099, 114, 3). The joint fixpoint takes as many rounds
     * as the longest such chain plus one. The loop already stops at the first round that writes nothing; this is
     * only the safety bound. Default 10 (was 3, CodeLaser/maddi-mod#133): at 3 the maddi self-analysis stopped one
     * round short, LocalVariableImpl.typesReferenced keeping a frozen FALSE whose summary had re-derived to empty,
     * and with it the Element family's eventual verdict. {@code MODREACH_ROUNDS=n} to measure.
     */
    static final int MODREACH_MAX_ROUNDS = Integer.parseInt(System.getenv().getOrDefault("MODREACH_ROUNDS", "10"));

    /*
     The call cycles restart again after the first MODREACH round (#300). A summary's restart starts from the method's
     verdicts. At the first certification a method that the fixpoint judged modifying starts out modifying its object,
     and the members of a cycle can confirm that to each other for good; MODREACH, which then finds no modification,
     corrects the verdict, but reads the summaries again in its next round. A run whose first round was cut by the
     iteration cap restarts after MODREACH in any case, and was the more precise one. Opt-out NOLATECYCLERESTART;
     settable for tests.
     */
    static boolean lateCycleRestart = !Gate.isSet("NOLATECYCLERESTART");

    // gate NOLASTROUNDHOLD (#210): the last allowed reachability round writes its upgrades too, and the run counts as cut
    private static final boolean NO_LAST_ROUND_HOLD = System.getenv("NOLASTROUNDHOLD") != null;
    // gate KEEPITERATIONCUT (#300): a run once cut by the iteration cap finishes pessimistically whatever follows (A/B)
    private static final boolean KEEP_ITERATION_CUT = System.getenv("KEEPITERATIONCUT") != null;

    /*
     The ownership round (docs/roadmap/ownership.md, "Fed into the fixpoint"): with the ownership pass on, the
     parameters it finds handed over into an owned field stop counting as dependence, and the fixpoint re-derives.
     Bounded like MODREACH; gate NOOWNERSHIPFEED keeps the feed empty (the A/B baseline).
     */
    static final int OWNERSHIP_MAX_ROUNDS = Integer.parseInt(System.getenv().getOrDefault("OWNERSHIP_ROUNDS", "3"));
    private static final boolean NO_OWNERSHIP_FEED = Gate.isSet("NOOWNERSHIPFEED");

    private final JavaInspector javaInspector;
    private SingleIterationAnalyzer lastRun;
    private final List<Message> guardMessages = new ArrayList<>();
    // read-only diagnostic (no effect on the analysis): did this run reach a clean certified fixpoint, i.e. terminate
    // via a genuine certification with ZERO refused downgrades (no frozen optimistic values surviving)? A partial
    // (subset) analysis reproduces a whole-project run byte-for-byte only when this holds — the refuse-to-lower guard
    // is the sole starting-state-dependent step, so if it never fired the framework is confluent. See
    // ModificationAnalysisResource#incrementalAnalyze.
    private boolean certifiedWithoutFrozenValues;
    /*
     CodeLaser/maddi-mod#187, opt-out gate NOSEEDEDCAMEBACK: in a seeded analysis, an element the worklist reaches for
     the first time is cleared before its recompute, so writing its summary back always counts as a change, and wakes
     its neighbours, whose first visit does the same: the wave covered the whole connected component (Fineract: 97% of
     the order for a local-variable rename). An element that comes back to the values its dependents last saw wakes
     nobody (see quiet), as in MODREACH's scoped re-derivation (ScopedRederivation.cameBack). The verification pass
     over the scope stays: it certifies what the quiet elements' dependents did not re-read.
     */
    static final boolean SEEDED_CAMEBACK = !Gate.isSet("NOSEEDEDCAMEBACK");

    /* the scope of the last seeded analysis, see lastScope(); null after a cold one */
    private Set<Info> lastScope;
    // how many reachability rounds threw and were skipped: the run goes on with the fixpoint's verdicts, so without
    // this count a corpus A/B of a MODREACH change compares fixpoint verdicts on both sides (CodeLaser/maddi-mod#75)
    private int modReachFailures;

    private AnalysisValueFeed valueFeed;

    @Override
    public void setValueFeed(AnalysisValueFeed feed) {
        this.valueFeed = feed;
    }

    // task #35 phase C: consumption edges PERSISTED by a previous run (consumed element -> its
    // consumers), unioned into the worklist's wake relation. They close the value-mediated-flow
    // gap on resume: an edge discovered DURING the prior run (functional-interface application,
    // no syntactic call edge) is not in the fresh call graph, and in incremental mode there is no
    // verification pass to catch the resulting stale value — the persisted edge wakes the
    // consumer directly.
    private Map<Info, Set<Info>> externalWakeEdges;

    public void setExternalWakeEdges(Map<Info, Set<Info>> externalWakeEdges) {
        this.externalWakeEdges = externalWakeEdges;
    }

    // feed exceptions must never disturb the analysis
    private void feed(Consumer<AnalysisValueFeed> action) {
        if (valueFeed != null) {
            try {
                action.accept(valueFeed);
            } catch (RuntimeException | AssertionError | StackOverflowError t) {
                // encoding mid-iteration values can trip codec asserts (partially converged natures);
                // the checkpoint then simply lacks those types — resume re-analyzes them
                LOGGER.warn("AnalysisValueFeed threw; ignoring", t);
            }
        }
    }

    public IteratingAnalyzerImpl(JavaInspector javaInspector, Configuration configuration) {
        super(configuration, null, null);
        this.javaInspector = javaInspector;
    }

    public record ConfigurationImpl(int maxIterations,
                                    boolean stopWhenCycleDetectedAndNoImprovements,
                                    CycleBreakingStrategy cycleBreakingStrategy,
                                    boolean trackObjectCreations,
                                    boolean guardContracts,
                                    boolean faultTolerant,
                                    boolean warnNearMisses,
                                    NearMissPolicy nearMissPolicy,
                                    boolean modificationViaReachability,
                                    boolean flattenVariableData,
                                    Duration maxDuration,
                                    boolean nullability,
                                    boolean nullabilityOpenWorld,
                                    boolean ownership,
                                    boolean ownershipClosedWorld,
                                    boolean implLessModified,
                                    int maxReachabilityRounds,
                                    boolean finishPessimistically) implements Configuration {
    }

    /**
     * Builds the analyzer's configuration.
     * <p>
     * ⚠ {@code maxIterations} defaults to <b>1</b>: one pass over the analysis order, no fixpoint. Its verdicts are
     * provisional, and some are wrong in the safe direction. Within one pass an element can be analysed before a
     * verdict it depends on is decided, and an undecided callee parameter counts as modifying. For example, a
     * parameter handed to {@code super(..)} comes out modified when the super constructor stores it through a setter,
     * because that constructor's parameter is decided only at its type's step, later in the order
     * (CodeLaser/maddi-mod#179, {@code TestSuperConstructorSetter}). A caller that wants the analysis' verdicts sets
     * {@link #setMaxIterations}: the CLI's {@code RunAnalyzer} passes 10, the tests 10 to 30. A run that stops at the
     * limit before converging is not certified, and says so in the log.
     */
    public static class ConfigurationBuilder {
        private int maxIterations = 1; // one pass: see the class note
        private boolean stopWhenCycleDetectedAndNoImprovements;
        private boolean trackObjectCreations;
        private boolean guardContracts = true;
        private boolean faultTolerant;
        private boolean warnNearMisses;
        private boolean modificationViaReachability;
        private boolean flattenVariableData;
        private boolean nullability;
        private boolean nullabilityOpenWorld;
        private boolean ownership;
        private boolean ownershipClosedWorld;
        // CodeLaser/maddi-mod#168: on by default, the environment's NOIMPLLESSMODIFIED opts out
        private boolean implLessModified = !io.codelaser.maddi.modification.link.impl.Gate.isSet("NOIMPLLESSMODIFIED");
        private Duration maxDuration; // null = unlimited
        private NearMissPolicy nearMissPolicy = NearMissPolicy.STRICT;
        private CycleBreakingStrategy cycleBreakingStrategy = CycleBreakingStrategy.NONE;
        private int maxReachabilityRounds; // 0: the analyzer's default, MODREACH_MAX_ROUNDS
        private boolean finishPessimistically;

        /** See {@link Configuration#maxReachabilityRounds()}. */
        public ConfigurationBuilder setMaxReachabilityRounds(int maxReachabilityRounds) {
            this.maxReachabilityRounds = maxReachabilityRounds;
            return this;
        }

        /** See {@link Configuration#finishPessimistically()}. */
        public ConfigurationBuilder setFinishPessimistically(boolean finishPessimistically) {
            this.finishPessimistically = finishPessimistically;
            return this;
        }

        public ConfigurationBuilder setCycleBreakingStrategy(CycleBreakingStrategy cycleBreakingStrategy) {
            this.cycleBreakingStrategy = cycleBreakingStrategy;
            return this;
        }

        public ConfigurationBuilder setStopWhenCycleDetectedAndNoImprovements(boolean stopWhenCycleDetectedAndNoImprovements) {
            this.stopWhenCycleDetectedAndNoImprovements = stopWhenCycleDetectedAndNoImprovements;
            return this;
        }

        /**
         * The number of passes before the analysis gives up; each MODREACH or deferral round extends it. The default, 1,
         * gives provisional verdicts (class note). A converging analysis stops before the limit, so a generous value
         * costs nothing.
         */
        public ConfigurationBuilder setMaxIterations(int maxIterations) {
            this.maxIterations = maxIterations;
            return this;
        }

        public ConfigurationBuilder setTrackObjectCreations(boolean trackObjectCreations) {
            this.trackObjectCreations = trackObjectCreations;
            return this;
        }

        public ConfigurationBuilder setGuardContracts(boolean guardContracts) {
            this.guardContracts = guardContracts;
            return this;
        }

        public ConfigurationBuilder setFaultTolerant(boolean faultTolerant) {
            this.faultTolerant = faultTolerant;
            return this;
        }

        public ConfigurationBuilder setWarnNearMisses(boolean warnNearMisses) {
            this.warnNearMisses = warnNearMisses;
            return this;
        }

        public ConfigurationBuilder setNearMissPolicy(NearMissPolicy nearMissPolicy) {
            this.nearMissPolicy = nearMissPolicy;
            return this;
        }

        public ConfigurationBuilder setModificationViaReachability(boolean modificationViaReachability) {
            this.modificationViaReachability = modificationViaReachability;
            if (modificationViaReachability) this.trackObjectCreations = true; // E1 edges need it
            return this;
        }

        public ConfigurationBuilder setNullability(boolean nullability) {
            this.nullability = nullability;
            if (nullability) this.trackObjectCreations = true; // argument links at every call site
            return this;
        }

        public ConfigurationBuilder setNullabilityOpenWorld(boolean nullabilityOpenWorld) {
            this.nullabilityOpenWorld = nullabilityOpenWorld;
            return this;
        }

        public ConfigurationBuilder setOwnership(boolean ownership) {
            this.ownership = ownership;
            if (ownership) this.trackObjectCreations = true; // the creation markers are the evidence
            return this;
        }

        public ConfigurationBuilder setOwnershipClosedWorld(boolean ownershipClosedWorld) {
            this.ownershipClosedWorld = ownershipClosedWorld;
            return this;
        }

        /** See {@link Configuration#implLessModified()}. */
        public ConfigurationBuilder setImplLessModified(boolean implLessModified) {
            this.implLessModified = implLessModified;
            return this;
        }

        public ConfigurationBuilder setFlattenVariableData(boolean flattenVariableData) {
            this.flattenVariableData = flattenVariableData;
            return this;
        }

        /** The wall-clock budget of one analyze() call; {@code null} = unlimited. See {@link Configuration#maxDuration()}. */
        public ConfigurationBuilder setMaxDuration(Duration maxDuration) {
            this.maxDuration = maxDuration;
            return this;
        }

        public Configuration build() {
            return new ConfigurationImpl(maxIterations, stopWhenCycleDetectedAndNoImprovements, cycleBreakingStrategy,
                    trackObjectCreations, guardContracts, faultTolerant, warnNearMisses, nearMissPolicy,
                    modificationViaReachability, flattenVariableData, maxDuration, nullability,
                    nullabilityOpenWorld, ownership, ownershipClosedWorld, implLessModified, maxReachabilityRounds,
                    finishPessimistically);
        }
    }

    /**
     * P2.3b: remove the immutability-family values DERIVED from the pre-pass optimistic modification
     * values, so the re-derivation recomputes them from the corrected (frozen) modification verdicts.
     * Structural values (links, part-of-construction, get/set, HCT/HCS, final-field, fluent/identity,
     * not-null) are modification-independent and stay; the three modification properties are frozen.
     */
    private static int clearDerivedFamily(List<Info> analysisOrder) {
        Set<String> keys = derivedFamilyKeys();
        int[] cleared = {0};
        for (Info info : analysisOrder) {
            info.analysis().removeIf(p -> {
                boolean remove = keys.contains(p.key());
                if (remove) cleared[0]++;
                return remove;
            });
            if (info instanceof MethodInfo mi) {
                for (ParameterInfo pi : mi.parameters()) {
                    pi.analysis().removeIf(p -> {
                        boolean remove = keys.contains(p.key());
                        if (remove) cleared[0]++;
                        return remove;
                    });
                }
            }
        }
        return cleared[0];
    }

    /*
     CodeLaser/maddi-mod#285, on by default, opt-out NOTYPESFIRST. After the clear of the derived family, the next pass linked the
     methods against absent values, read as @Mutable, and the pass after it linked them again against the values that
     had come back: fernflower, 1,171 computations, 1,140 of them with the summary of before.

     Here the family is derived first, from the links that are there; then the methods whose inputs changed are linked.
     The old links were made with the values of before the clear, and a derived value never weakens, so one that rests
     on an old link may be too strong. Therefore: clear, and derive again from the new links. The same values: they and
     the links agree. Other values: link again. No agreement within the bound: cleared, and derived as with the opt-out.
     */
    private static final boolean TYPES_FIRST = !io.codelaser.maddi.modification.link.impl.Gate.isSet("NOTYPESFIRST");
    static volatile boolean typesFirst = TYPES_FIRST; // settable for tests
    private static final int TYPES_FIRST_ROUNDS = 5;
    private static final int TYPES_FIRST_PASSES = 30;

    /** the derived family has just been cleared; @return whether values and links agree (else the family is clear) */
    private boolean rederiveTypesFirst(List<Info> analysisOrder, SingleIterationAnalyzerImpl sia) {
        Set<String> keys = derivedKeysOfLinks();
        long start = System.currentTimeMillis();
        List<Object> before = null;
        try {
            for (int round = 1; round <= TYPES_FIRST_ROUNDS; round++) {
                sia.setPassScope(SingleIterationAnalyzerImpl.PassScope.ALL_BUT_LINKS);
                int passes = 0;
                do {
                    sia.go(analysisOrder, false, false);
                } while (sia.propertiesChanged() > 0 && ++passes < TYPES_FIRST_PASSES);
                List<Object> now = derivedValues(analysisOrder, keys);
                if (now.equals(before)) {
                    LOGGER.info("TYPESFIRST: values and links agree after {} round(s), {} ms", round,
                            System.currentTimeMillis() - start);
                    return true;
                }
                LOGGER.info("TYPESFIRST round {}: {} pass(es), {} value(s) differ from the round before", round,
                        passes + 1, before == null ? "-" : differences(before, now));
                if (before != null) logDifferences(analysisOrder, before, now);
                before = now;
                sia.setPassScope(SingleIterationAnalyzerImpl.PassScope.LINKS);
                sia.go(analysisOrder, false, false);
                sia.propertiesChanged();
                clearDerivedFamily(analysisOrder);
                if (EventualCluster.ENABLED) sia.eventualCluster().resetForRederivation();
            }
        } finally {
            sia.setPassScope(SingleIterationAnalyzerImpl.PassScope.ALL);
        }
        LOGGER.info("TYPESFIRST: no agreement after {} rounds; deriving from the cleared state", TYPES_FIRST_ROUNDS);
        return false;
    }

    // per element (a method's parameters after it) the values of the keys, in a fixed order
    private static List<Object> derivedValues(List<Info> analysisOrder, Set<String> keys) {
        List<Object> result = new ArrayList<>();
        for (Info info : analysisOrder) {
            result.add(derivedValues(info, keys));
            if (info instanceof MethodInfo mi) mi.parameters().forEach(pi -> result.add(derivedValues(pi, keys)));
        }
        return result;
    }

    private static Map<String, Object> derivedValues(Info info, Set<String> keys) {
        Map<String, Object> map = new TreeMap<>();
        // a link computation reads an absent independence as @Dependent
        info.analysis().propertyValueStream().filter(pv -> keys.contains(pv.property().key())
                                                           && !ValueImpl.IndependentImpl.DEPENDENT.equals(pv.value()))
                .forEach(pv -> map.put(pv.property().key(), pv.value()));
        return map;
    }

    private static int differences(List<Object> a, List<Object> b) {
        int n = 0;
        for (int i = 0; i < a.size(); i++) if (!a.get(i).equals(b.get(i))) n++;
        return n;
    }

    /*
     The values to compare: those a link computation can read. The values are derived from the links last, so they fit;
     whether the links fit the values depends on these alone. The eventual family and the unmodifiable views are read by
     no link computation; the immutability of what a field or parameter holds only by ReceiverLevel's rule; that of what
     a method returns only on library methods (ImmutableConstant), which are not derived here. These came and went
     between rounds, on a handful of elements in guava and some 40 in vavr.
     */
    private static Set<String> derivedKeysOfLinks() {
        Set<String> keys = derivedFamilyKeys();
        keys.removeAll(Set.of(PropertyImpl.EVENTUAL_METHOD.key(),
                PropertyImpl.EVENTUALLY_NON_MODIFYING_METHOD.key(),
                PropertyImpl.EVENTUALLY_UNMODIFIED_PARAMETER.key(),
                PropertyImpl.EVENTUALLY_IMMUTABLE_TYPE.key(),
                PropertyImpl.UNMODIFIABLE_VIEW_METHOD.key(),
                PropertyImpl.IMMUTABLE_METHOD.key()));
        if (!io.codelaser.maddi.modification.link.impl.ReceiverLevel.enabled()) {
            keys.remove(PropertyImpl.IMMUTABLE_FIELD.key());
            keys.remove(PropertyImpl.IMMUTABLE_PARAMETER.key());
        }
        return keys;
    }

    // the first 20 elements whose values moved between two rounds, in the order of derivedValues
    private static void logDifferences(List<Info> analysisOrder, List<Object> before, List<Object> now) {
        List<Info> elements = new ArrayList<>();
        for (Info info : analysisOrder) {
            elements.add(info);
            if (info instanceof MethodInfo mi) elements.addAll(mi.parameters());
        }
        int logged = 0;
        for (int i = 0; i < before.size() && logged < 20; i++) {
            if (before.get(i).equals(now.get(i))) continue;
            LOGGER.info("TYPESFIRST moved: {} {} -> {}", elements.get(i).fullyQualifiedName(), before.get(i), now.get(i));
            ++logged;
        }
    }

    private static Set<String> derivedFamilyKeys() {
        Set<String> keys = new HashSet<>(Set.of(
                PropertyImpl.IMMUTABLE_TYPE.key(),
                PropertyImpl.INDEPENDENT_TYPE.key(),
                PropertyImpl.CONTAINER_TYPE.key(),
                PropertyImpl.IMMUTABLE_FIELD.key(),
                PropertyImpl.INDEPENDENT_FIELD.key(),
                PropertyImpl.IMMUTABLE_METHOD.key(),
                PropertyImpl.INDEPENDENT_METHOD.key(),
                PropertyImpl.IMMUTABLE_PARAMETER.key(),
                PropertyImpl.INDEPENDENT_PARAMETER.key(),
                PropertyImpl.CONTAINER_METHOD.key(),
                PropertyImpl.CONTAINER_PARAMETER.key(),
                PropertyImpl.CONTAINER_FIELD.key(),
                PropertyImpl.UNMODIFIABLE_TYPE.key(),
                PropertyImpl.UNMODIFIABLE_VIEW_METHOD.key()));
        if (EventualCluster.ENABLED) {
            // EVENTUALCLUSTER: the eventual layer derives from modification exactly like the immutability
            // family. Computed pre-cutover, an abstract enm union freezes on optimistic TRUEs and survives
            // the downgrade (the measured Element.complexity race: honest 9-label vs stale 2-label union
            // depending on the run). Clear it with the family; contracts re-materialize on the next pass,
            // and the cluster ledger is reset alongside (the witnessed edges belong to cleared computations).
            keys.add(PropertyImpl.EVENTUAL_METHOD.key());
            keys.add(PropertyImpl.EVENTUALLY_NON_MODIFYING_METHOD.key());
            keys.add(PropertyImpl.EVENTUALLY_UNMODIFIED_PARAMETER.key());
            keys.add(PropertyImpl.EVENTUALLY_IMMUTABLE_TYPE.key());
        }
        return keys;
    }

    /**
     * The deferral round's clear: the four eventual-family properties ONLY — the immutability, independence
     * and container families keep their certified values (they are eventual-independent: the optimistic
     * contribution fires solely in {@code EVENTUALLY_IMMUTABLE_TYPE}'s derivation, see the
     * {@link EventualClusterContraction} javadoc), and the structural values were never touched. Both
     * writers ({@code TypeEventualAnalyzerImpl}, {@code AbstractMethodAnalyzerImpl}) re-run in the
     * re-derivation passes; contracts re-materialize exactly as after {@link #clearDerivedFamily}.
     */
    private static int clearEventualFamily(List<Info> analysisOrder) {
        Set<String> keys = Set.of(
                PropertyImpl.EVENTUAL_METHOD.key(),
                PropertyImpl.EVENTUALLY_NON_MODIFYING_METHOD.key(),
                PropertyImpl.EVENTUALLY_UNMODIFIED_PARAMETER.key(),
                PropertyImpl.EVENTUALLY_IMMUTABLE_TYPE.key());
        int[] cleared = {0};
        for (Info info : analysisOrder) {
            info.analysis().removeIf(p -> {
                boolean remove = keys.contains(p.key());
                if (remove) cleared[0]++;
                return remove;
            });
            if (info instanceof MethodInfo mi) {
                for (ParameterInfo pi : mi.parameters()) {
                    pi.analysis().removeIf(p -> {
                        boolean remove = keys.contains(p.key());
                        if (remove) cleared[0]++;
                        return remove;
                    });
                }
            }
        }
        return cleared[0];
    }

    /**
     * A/B equivalence signal for worklist/convergence experiments: the distribution of the key verdicts over
     * all analysis-order elements. Two runs with identical fingerprints (very likely) computed identical verdicts.
     */
    private static void logVerdictFingerprint(List<Info> analysisOrder) {
        Map<String, Integer> counts = new TreeMap<>();
        for (Info info : analysisOrder) {
            String key;
            if (info instanceof MethodInfo) {
                var v = info.analysis().getOrNull(PropertyImpl.NON_MODIFYING_METHOD,
                        ValueImpl.BoolImpl.class);
                key = "method.nonModifying=" + (v == null ? "?" : v);
            } else if (info instanceof FieldInfo) {
                var v = info.analysis().getOrNull(PropertyImpl.UNMODIFIED_FIELD,
                        ValueImpl.BoolImpl.class);
                key = "field.unmodified=" + (v == null ? "?" : v);
            } else if (info instanceof TypeInfo) {
                var v = info.analysis().getOrNull(PropertyImpl.IMMUTABLE_TYPE,
                        ValueImpl.ImmutableImpl.class);
                key = "type.immutable=" + (v == null ? "?" : v);
            } else {
                key = "other";
            }
            counts.merge(key, 1, Integer::sum);
        }
        LOGGER.info("Verdict fingerprint: {}", counts);
        if (System.getenv("VL2OTIER") != null) {
            LOGGER.info(LinkComputerImpl.vl2oTierStats());
        }
        // task #35 Phase A: consumption-edge sparsity report (CONSEDGES gate; GO/NO-GO for the
        // giant-SCC incremental design, see DESIGN-incremental-v2.md)
        if (ConsumptionEdgeRecorder.ENABLED) {
            LOGGER.info(ConsumptionEdgeRecorder.statistics());
        }
        String derivedDump = System.getenv("DERIVEDDUMP");
        if (derivedDump != null) {
            // #271: every derived-family and modification value of every element, for the exactness A/B of a scoped
            // re-derivation against the full clear
            Set<String> keys = new HashSet<>(derivedFamilyKeys());
            keys.addAll(List.of(PropertyImpl.NON_MODIFYING_METHOD.key(), PropertyImpl.UNMODIFIED_PARAMETER.key(),
                    PropertyImpl.UNMODIFIED_FIELD.key(), PropertyImpl.STRUCTURALLY_NON_MODIFYING_METHOD.key(),
                    PropertyImpl.STRUCTURALLY_UNMODIFIED_PARAMETER.key(),
                    PropertyImpl.STRUCTURALLY_UNMODIFIED_FIELD.key(), MethodLinkedVariablesImpl.METHOD_LINKS.key()));
            List<String> lines = new ArrayList<>();
            Consumer<Info> one = info -> info.analysis().propertyValueStream()
                    .filter(pv -> keys.contains(pv.property().key()))
                    .forEach(pv -> lines.add(info.fullyQualifiedName() + (info instanceof ParameterInfo pi
                            ? ":" + pi.index() : "") + " " + pv.property().key() + "=" + pv.value()));
            for (Info info : analysisOrder) {
                one.accept(info);
                if (info instanceof MethodInfo mi) mi.parameters().forEach(one);
            }
            Collections.sort(lines);
            try (PrintWriter pw = new PrintWriter(derivedDump)) {
                lines.forEach(pw::println);
            } catch (IOException e) {
                LOGGER.warn("DERIVEDDUMP failed: {}", e.getMessage());
            }
        }
        String dump = System.getenv("FPDUMP");
        if (dump != null) {
            try (PrintWriter pw = new PrintWriter(dump)) {
                for (Info info : analysisOrder) {
                    String v;
                    if (info instanceof MethodInfo) {
                        var b = info.analysis().getOrNull(PropertyImpl.NON_MODIFYING_METHOD,
                                ValueImpl.BoolImpl.class);
                        var gs = info.analysis().getOrNull(PropertyImpl.GET_SET_FIELD,
                                ValueImpl.GetSetValueImpl.class);
                        String getset = gs != null && gs.field() != null
                                ? " getset=" + gs.field().name() + (gs.setter() ? "(set)" : "(get)") : "";
                        // eventual-cluster diagnostic: the after-mark non-modification label (why a read-through
                        // accessor is excused after the mark) and the @Mark/@Only verdict, to see why an interface
                        // does or does not surface an eventual type-level verdict
                        var enm = info.analysis().getOrNull(PropertyImpl.EVENTUALLY_NON_MODIFYING_METHOD,
                                ValueImpl.SetOfStringsImpl.class);
                        String evNonMod = enm != null && !enm.set().isEmpty()
                                ? " eventuallyNonMod=" + new TreeSet<>(enm.set()) : "";
                        var evm = info.analysis().getOrNull(PropertyImpl.EVENTUAL_METHOD,
                                ValueImpl.EventualImpl.class);
                        String evMethod = evm != null && evm.isEventual() ? " eventual=" + evm : "";
                        // FPDUMP_PARAMS also adds the method's independence (the A/B corpus format stays unchanged)
                        String indMethod = System.getenv("FPDUMP_PARAMS") == null ? ""
                                : " independent=" + info.analysis().getOrNull(PropertyImpl.INDEPENDENT_METHOD,
                                ValueImpl.IndependentImpl.class);
                        // FPDUMP_STRUCT: the structural twin (#25), for an A/B of a structural rule (#117)
                        String structMethod = System.getenv("FPDUMP_STRUCT") == null ? ""
                                : " sNonModifying=" + info.analysis().getOrNull(
                                PropertyImpl.STRUCTURALLY_NON_MODIFYING_METHOD, ValueImpl.BoolImpl.class);
                        // FPDUMP_LINKS: the method's link summary too, to compare runs of different JVMs (#103)
                        String links = System.getenv("FPDUMP_LINKS") == null ? ""
                                : " links=" + info.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                                MethodLinkedVariablesImpl.class);
                        v = "method nonModifying=" + b + structMethod + getset + evNonMod + evMethod + indMethod + links
                            + dumpJudged((MethodInfo) info) + dumpCulprit(info);
                    } else if (info instanceof FieldInfo) {
                        var b = info.analysis().getOrNull(PropertyImpl.UNMODIFIED_FIELD,
                                ValueImpl.BoolImpl.class);
                        var ind = info.analysis().getOrNull(PropertyImpl.INDEPENDENT_FIELD,
                                ValueImpl.IndependentImpl.class);
                        var igm = info.analysis().getOrNull(PropertyImpl.IGNORE_MODIFICATIONS_FIELD,
                                ValueImpl.BoolImpl.class);
                        v = "field unmodified=" + b + " independent=" + ind + " ignoreMod=" + igm + dumpCulprit(info);
                    } else if (info instanceof TypeInfo) {
                        var b = info.analysis().getOrNull(PropertyImpl.IMMUTABLE_TYPE,
                                ValueImpl.ImmutableImpl.class);
                        var ev = info.analysis().getOrNull(PropertyImpl.EVENTUALLY_IMMUTABLE_TYPE,
                                ValueImpl.EventuallyImmutableImpl.class);
                        var ind = info.analysis().getOrNull(PropertyImpl.INDEPENDENT_TYPE,
                                ValueImpl.IndependentImpl.class);
                        v = "type immutable=" + b + " eventual=" + ev + " independent=" + ind;
                    } else continue;
                    pw.println(v + " " + info.fullyQualifiedName());
                    // FPDUMP_PARAMS: parameter-level lines (separate gate so the A/B corpus format is unchanged)
                    if (System.getenv("FPDUMP_PARAMS") != null
                        && info instanceof MethodInfo mi) {
                        for (ParameterInfo pi : mi.parameters()) {
                            var um = pi.analysis().getOrNull(
                                    PropertyImpl.UNMODIFIED_PARAMETER,
                                    ValueImpl.BoolImpl.class);
                            var ind = pi.analysis().getOrNull(
                                    PropertyImpl.INDEPENDENT_PARAMETER,
                                    ValueImpl.IndependentImpl.class);
                            var eup = pi.analysis().getOrNull(
                                    PropertyImpl.EVENTUALLY_UNMODIFIED_PARAMETER,
                                    ValueImpl.SetOfStringsImpl.class);
                            String evUnmod = eup != null && !eup.set().isEmpty()
                                    ? " eventuallyUnmod=" + new TreeSet<>(eup.set()) : "";
                            String structParam = System.getenv("FPDUMP_STRUCT") == null ? ""
                                    : " sUnmodified=" + pi.analysis().getOrNull(
                                    PropertyImpl.STRUCTURALLY_UNMODIFIED_PARAMETER, ValueImpl.BoolImpl.class);
                            pw.println("param unmodified=" + um + structParam + " independent=" + ind + evUnmod
                                       + dumpCulprit(pi) + " " + pi.fullyQualifiedName());
                        }
                    }
                }
            } catch (IOException e) {
                LOGGER.error("FPDUMP failed", e);
            }
        }
    }

    @Override
    public Set<Info> lastScope() {
        return lastScope;
    }

    @Override
    public List<Message> messages() {
        return Stream.concat(lastRun == null ? Stream.of() : lastRun.messages().stream(),
                guardMessages.stream()).toList();
    }

    /**
     * Did the last {@link #analyze} reach a clean certified fixpoint — terminating via a genuine certification with
     * zero refused downgrades? Read-only diagnostic, no effect on the analysis. A partial (subset) analysis is
     * byte-identical to a whole-project run exactly when this is true: the refuse-to-lower guard is the only step
     * whose outcome depends on the starting state, so if it never fired the analysis is confluent and a closure read
     * against its final boundary lands on the same fixpoint. False after a plateau / max-iterations stop.
     */
    public boolean certifiedWithoutFrozenValues() {
        return certifiedWithoutFrozenValues;
    }

    private Map<Info, String> priorSummaries;
    private boolean cutoffFellBack;

    // the feed of the last iterate() (the ownership round's, docs/roadmap/ownership.md): stored after the analysis
    private OwnershipFeed lastOwnershipFeed;
    // an incremental run found the stored feed stale, and fell back to the cold analysis (CodeLaser/maddi-mod#131)
    private boolean ownershipFeedFellBack;

    /** Whether the last {@link #analyze} was incremental and fell back to the cold analysis on a stale ownership feed. */
    public boolean ownershipFeedFellBack() {
        return ownershipFeedFellBack;
    }

    /** Whether the last seeded {@link #analyze} with prior summaries fell back to the cold analysis. */
    public boolean cutoffFellBack() {
        return cutoffFellBack;
    }

    /**
     * The early cutoff of a seeded analysis: the previous generation's {@link ElementSummary} of the seed's elements,
     * by element (null: none). The worklist then stays inside the seed until the seed is certified. When
     * no seed element with dependents outside the seed differs from its prior summary, the dependents' carried values
     * still hold and the run ends there. Otherwise (a seed element without a prior counts as different) the run falls
     * back to the cold analysis, every derived value cleared ({@link #cutoffFellBack()}): re-deriving only what the
     * change reaches, from carried values, settles elsewhere than a cold run does. Read by the next {@link #analyze}.
     */
    @Override
    public void setPriorSummaries(Map<Info, String> priorSummaries) {
        this.priorSummaries = priorSummaries;
    }

    /** How the link cache did in the last {@link #analyze}. */
    public LinkCacheStatistics linkCacheStatistics() {
        return lastSingleIterationAnalyzer == null ? LinkCacheStatistics.NONE
                : lastSingleIterationAnalyzer.linkCacheStatistics();
    }

    /** The reachability rounds of the last {@link #analyze} that threw, and whose verdicts were therefore not written. */
    public int modReachFailures() {
        return modReachFailures;
    }

    @Override
    public void analyze(List<Info> analysisOrder) {
        analyze(analysisOrder, null);
    }

    // Worklist narrowing: iterations 2+ only re-analyze changed elements + their dependents (reverse
    // dependency edges); requires the dependency graph. ON by default since the corpus proof (2026-07-17):
    // certified fixpoints on timefold + langchain4j, verdict dumps identical to full re-analysis.
    // Opt out with NOWORKLIST=1 (e.g. for baseline A/B runs).
    private static final boolean WORKLIST = System.getenv("NOWORKLIST") == null;

    // CodeLaser/maddi-mod#76: a MODREACH round that only strengthened re-derives through the worklist instead of
    // clearing the derived family. Gate NOINCREDERIVE restores the full clear (the A/B baseline).
    // #137: settle oscillating MODREACH elements at FALSE; NOMODREACHSETTLE restores the plain bounded rounds
    private static final boolean NO_MODREACH_SETTLE = Gate.isSet("NOMODREACHSETTLE");
    private static final boolean INCREMENTAL_REDERIVATION =
            !Gate.isSet("NOINCREDERIVE");

    @Override
    public void analyze(List<Info> analysisOrder, G<Info> dependencyGraph) {
        analyze(analysisOrder, dependencyGraph, null, null);
    }

    @Override
    public void analyze(List<Info> analysisOrder, G<Info> dependencyGraph,
                        Set<Info> initialDirty) {
        analyze(analysisOrder, dependencyGraph, initialDirty, null);
    }

    @Override
    public void analyze(List<Info> analysisOrder, G<Info> dependencyGraph,
                        Set<Info> initialDirty, Consumer<Info> beforeFirstRecompute) {
        ownershipFeedFellBack = false;
        if (io.codelaser.maddi.modification.link.impl.DispatchProbe.ON) {
            io.codelaser.maddi.modification.link.impl.DispatchProbe.reset();
        }
        if (io.codelaser.maddi.modification.link.impl.CollapseProbe.ON) {
            io.codelaser.maddi.modification.link.impl.CollapseProbe.reset();
        }
        long probeStart = System.nanoTime();
        DerivedScopeMeasure.reset();
        boolean frozenBefore = TolerantWrite.modificationPropertiesFrozen();
        TolerantWrite.insideAnalyze(true);
        CanonicalVirtuals.beginAnalysis();
        // the program's classes, for the dispatch cones of every layer (docs/design/dispatch-narrowing.md)
        io.codelaser.maddi.modification.link.impl.DispatchCone.beginAnalysis(analysisOrder);
        try {
            iterate(analysisOrder, dependencyGraph, initialDirty, beforeFirstRecompute);
            // the argument is the statistics object itself: the corpus tests that run through Main take it from the
            // logging event (LinkCacheRatchet)
            LOGGER.info("Link cache over the run: {}", linkCacheStatistics());
            if (SingleIterationAnalyzerImpl.LINK_RECHECK && lastSingleIterationAnalyzer != null) {
                // as the last passes ran: after MODREACH the modification properties are frozen, a link computation's
                // writes to them are refused, and it reads them back. iterate() released the freeze on its way out;
                // recomputing without it measured that difference (2026-11-10), not the analysis. The finally below
                // releases it again.
                TolerantWrite.freezeModificationProperties();
                lastSingleIterationAnalyzer.linkRecheck(analysisOrder);
            }
        } finally {
            TolerantWrite.insideAnalyze(false);
            if (System.getenv("MODWRITETRACE") != null) {
                LOGGER.info("MODWRITETRACE analyze() of {} element(s), seeded: {}; frozen on entry: {}, at iterate's "
                            + "exit: {}", analysisOrder.size(), initialDirty != null, frozenBefore,
                        TolerantWrite.modificationPropertiesFrozen());
            }
            // the MODREACH freeze is a JVM-wide static: whatever way iterate ends, an exception included, it must
            // not stay set for the code that runs before the next analyze() (TestWarmAnalysisWithCarry
            // .testFreezeDoesNotLeak pins the normal exits)
            TolerantWrite.unfreezeModificationProperties();
            // the virtual-field cache and the changed targets of the last pass are JVM-wide as well, and they hold
            // elements of this model: kept, they kept a model its owner had dropped reachable (TestAnalysedModelRelease)
            CanonicalVirtuals.endAnalysis();
            io.codelaser.maddi.modification.link.impl.DispatchCone.endAnalysis();
            TolerantWrite.resetChangedTargets();
            DerivedScopeMeasure.analysisEnded();
            if (io.codelaser.maddi.modification.link.impl.DispatchProbe.ON) {
                // stdout: a test class path may bind SLF4J to a logger that drops INFO (the Gradle plugin's)
                System.out.println("DISPATCHPROBE analyze() of " + analysisOrder.size() + " element(s): "
                                   + (System.nanoTime() - probeStart) / 1_000_000 + " ms\n"
                                   + io.codelaser.maddi.modification.link.impl.DispatchProbe.report());
            }
            if (io.codelaser.maddi.modification.link.impl.CollapseProbe.ON) {
                System.out.println("COLLAPSEPROBE analyze() of " + analysisOrder.size() + " element(s)\n"
                                   + io.codelaser.maddi.modification.link.impl.CollapseProbe.report());
            }
        }
        if (io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataCensus.ON) {
            io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataCensus.log("after modification",
                    analysisOrder.stream().filter(i -> i instanceof io.codelaser.maddi.cst.api.info.TypeInfo)
                            .map(i -> ((io.codelaser.maddi.cst.api.info.TypeInfo) i).primaryType()).distinct()
                            .toList());
        }
        if (configuration.nullability()) {
            // docs/design/nullability.md M3/B2: one-shot, over the converged link facts. The stored verdicts are the
            // Java annotations' (NullabilityDecorator): a parameter its method needs non-null is @NonNull, which
            // changes nothing at run time (CodeLaser/maddi#125)
            var policy = Policy.NULL_MARKED
                    .withPreconditionsNonNull();
            if (configuration.nullabilityOpenWorld()) {
                policy = policy.withWorld(World.OPEN);
            }
            feed(f -> f.stage("nullability"));
            var pass = new NullabilityPass(policy);
            NullabilityPass.write(pass.go(analysisOrder));
        }
        // @UtilityClass, @Singleton, @ExtensionClass (CodeLaser/maddi-mod#78): one-shot, over the converged
        // immutability and nullability verdicts; adds properties nothing in the analysis reads
        feed(f -> f.stage("utility classes"));
        List<Message> utilityClassViolations = UtilityClassPass.write(new UtilityClassPass().go(analysisOrder),
                analysisOrder);
        if (configuration.guardContracts()) guardMessages.addAll(utilityClassViolations);
        if (configuration.ownership()) {
            // the feed the analysis ended with, stored for an incremental run to start from (#131)
            if (lastOwnershipFeed != null) lastOwnershipFeed.write(analysisOrder);
            // docs/roadmap/ownership.md: one-shot, over the converged link facts; adds properties, changes none
            feed(f -> f.stage("ownership"));
            OwnershipPass.Report report = new OwnershipPass(configuration.ownershipClosedWorld()).go(analysisOrder);
            OwnershipPass.write(report);
            // why a method is not @Fresh, a parameter not @Borrowed, a field not @Owned: the IDE's explanation
            if (Culprits.ENABLED) OwnershipPass.writeCulprits(report);
            // stage 6: a contracted @Finalizer whose receiver is used after the call, with the guard's findings
            guardMessages.addAll(report.finalizerViolations());
            // a hand-written @Fresh, @Borrowed or @Owned the computed verdict does not uphold
            if (configuration.guardContracts()) guardMessages.addAll(OwnershipPass.contractViolations(report));
            // OWNERSHIP=<absolute path>: the census as a TSV (stage 4); any other value only turns the pass on
            String census = System.getenv("OWNERSHIP");
            if (census != null && census.startsWith("/")) OwnershipPass.writeTsv(report, java.nio.file.Path.of(census));
        }
    }

    // DIAGNOSTIC (LINKRECHECK): the analyzer of the last iterate(), for the recomputation after it
    private SingleIterationAnalyzerImpl lastSingleIterationAnalyzer;

    /**
     * DIAGNOSTIC: compute every source method's links again, after {@link #analyze} has returned, and compare with
     * what the analysis left (see SingleIterationAnalyzerImpl.linkRecheck). Overwrites variable data.
     *
     * @return the number of summaries and last-statement link sets that a recomputation does not reproduce
     */
    public int linkRecheck(List<Info> analysisOrder) {
        return lastSingleIterationAnalyzer.linkRecheck(analysisOrder);
    }

    private void iterate(List<Info> analysisOrder, G<Info> dependencyGraph,
                         Set<Info> initialDirty, Consumer<Info> beforeFirstRecompute) {
        // incremental (early-cutoff) mode: seed the worklist with initialDirty and stop the moment it runs dry,
        // WITHOUT the full verification / cycle-breaking passes — those re-touch the untouched (carried) elements
        // and would defeat the skip. See docs/design/analysis-rewiring.md and IteratingAnalyzer#analyze(List,G,Set).
        boolean incremental = initialDirty != null;
        // the freeze is JVM-wide static state from a previous analyze() under modificationViaReachability
        // (tests run several analyses per JVM): always start unfrozen
        TolerantWrite.unfreezeModificationProperties();
        // clear-before-recompute: the elements this run analysed, each cleared once, before its first analysis. NOT
        // pre-seeded with the seed: on the engine's INCREMENTAL path the seed carries values restored from the
        // checkpoint (the changed types' OLD values), which must be cleared like any carried element's; on fresh
        // source the clear is a no-op (docs/design/incremental-and-overlay.md §1, "stale values on the seed"). Also
        // the scope of the incremental verification pass and cycle breaking: see scopePass.
        Set<Info> everAnalyzed = incremental ? new HashSet<>() : Set.of();
        this.lastScope = incremental ? Collections.unmodifiableSet(everAnalyzed) : null;
        // the early cutoff (setPriorSummaries): the worklist stays inside the seed, and a seed element whose change
        // would reach outside it waits in 'pending' until the seed is certified; see the cutoff block below
        Map<Info, String> priors = priorSummaries;
        priorSummaries = null;
        boolean cutoff = incremental && priors != null;
        Set<Info> cutoffScope = cutoff ? Set.copyOf(initialDirty) : Set.of();
        Set<Info> pending = new HashSet<>();
        if (cutoff) cutoffFellBack = false;
        int iterations = 0;
        int maxIterations = configuration.maxIterations(); // extended per MODREACH re-derivation round
        int modReachRounds = 0; // P2.5: pass <-> re-derivation to joint fixpoint, bounded
        int reachabilityRounds = configuration.maxReachabilityRounds() > 0 ? configuration.maxReachabilityRounds()
                : MODREACH_MAX_ROUNDS;
        // docs/design/pessimistic-finish.md: was the run cut short by a cap, and what had not settled then
        boolean cutShort = false;
        boolean unsettledAll = false;
        Set<Info> unsettledSeeds = new HashSet<>();
        // #300: an iteration cut that a later certification covers does not weaken the verdicts. 'cutRechecked': at the
        // first certified stop after a cut, the steps that run over the settled state were re-armed (once per run);
        // 'cutCovered': no cut since; 'reachabilitySettled': the last MODREACH pass ran over a certified state and wrote
        // nothing
        boolean cutRechecked = false;
        boolean cutCovered = false;
        boolean reachabilitySettled = false;
        // #137: per element, the main modification value after each round that changed it; an element that went
        // FALSE, TRUE, FALSE is oscillating (its links depend on its own verdict) and is settled at FALSE
        Map<Info, List<Boolean>> modReachHistory = new HashMap<>();
        Set<Info> modReachSettled = new HashSet<>();
        ModReachReachLog reachLog = null; // MODREACH_REACHLOG: the pending re-derivation's measurement
        ScopedRederivation scoped = null; // MODREACH_SCOPED: the running scoped re-derivation
        ExactRederivation exact = null; // DERIVEDSCOPE=1: the running exact scoped re-derivation (#271)
        // seeded analysis (#187): per element, the values its dependents last saw; at first, those before its clear
        Map<Info, Map<String, String>> announced = new HashMap<>();
        Set<Info> incomplete = new HashSet<>(); // announced elements with values still absent after their clear
        int cameBackUnchanged = 0;
        int cutoffModReachRounds = 0; // the early cutoff's own rounds, over the seed: see cutoffModReach
        modReachFailures = 0;
        int eventualDeferralRounds = 0; // terminal-phase re-derivation of the eventual family, once
        SingleIterationAnalyzer singleIterationAnalyzer = new SingleIterationAnalyzerImpl(javaInspector, configuration);
        if (dependencyGraph != null && singleIterationAnalyzer instanceof SingleIterationAnalyzerImpl sia) {
            sia.setCallCycles(CallCycles.of(dependencyGraph));
            if (SingleIterationAnalyzerImpl.CYCLE_ORDER) sia.setCallOrder(CallCycles.order(dependencyGraph));
        }
        int ownershipRounds = 0;
        OwnershipFeed ownershipFeed = new OwnershipFeed();
        boolean feeding = configuration.ownership() && !NO_OWNERSHIP_FEED;
        if (feeding && singleIterationAnalyzer instanceof SingleIterationAnalyzerImpl siaFeed) {
            siaFeed.setOwnershipFeed(ownershipFeed);
            // incremental: the seed re-derives against the feed the cold run left (#131); checked at the end
            if (initialDirty != null) ownershipFeed.load(analysisOrder);
        }
        lastOwnershipFeed = feeding ? ownershipFeed : null;
        lastSingleIterationAnalyzer = singleIterationAnalyzer instanceof SingleIterationAnalyzerImpl impl ? impl : null;
        this.lastRun = singleIterationAnalyzer;
        // G43: the wall-clock budget starts here, and every pass and every element in it is checked against it
        AnalysisBudget budget = AnalysisBudget.start(configuration.maxDuration(), analysisOrder.size());
        if (budget != null && singleIterationAnalyzer instanceof SingleIterationAnalyzerImpl siaBudget) {
            siaBudget.setBudget(budget);
        }
        if (valueFeed != null && singleIterationAnalyzer instanceof SingleIterationAnalyzerImpl sia) {
            // wave-barrier feed (first pass only): intra-pass checkpoint protection for the multi-hour
            // cold first pass; the callback runs on the coordinator thread at the wave barrier
            sia.setWaveCompletedCallback((waveElements, wave) ->
                    feed(f -> f.waveCompleted(1, wave, waveElements)));
            // per-element progress tick: lets the feed advance INSIDE a giant single-SCC wave, where the
            // wave-barrier above fires only once (at the end). Method ref = no per-element allocation; feed()
            // keeps the exception-swallowing contract. Runs on parallel workers, so the feed must be cheap.
            sia.setElementCompletedCallback(() ->
                    feed(AnalysisValueFeed::elementCompleted));
        }
        // a stale warm-up window from a previous run on the same universe (the seeded incremental entry
        // point) would withhold this run's type-level writes: close it before the first iteration
        if (EventualCluster.ENABLED && singleIterationAnalyzer instanceof SingleIterationAnalyzerImpl sia0) {
            sia0.eventualCluster().closeWarmUpWindow();
        }
        boolean cycleBreakingActive = false;
        boolean cycleRestarted = false;
        int previousPropertiesChanged = Integer.MAX_VALUE;
        // reverse adjacency: dependersOf(Y) = { X | X depends on Y } — the elements to re-analyze when Y changes
        Map<Info, Set<Info>> dependersOf;
        if (WORKLIST && dependencyGraph != null) {
            // SYMMETRIC closure: the analyzers' true information flow runs along graph edges in BOTH
            // directions — the AbstractMethodAnalyzer derives an abstract method's verdicts from its
            // IMPLEMENTATIONS (graph edge impl -> abstract), the FieldAnalyzer reads its REFERRING methods
            // (graph edge reader -> field). One-directional reverse adjacency froze 88 abstract-method and
            // 23 field verdicts at conservative values (fpdump diffs, runs 16-18). Symmetric is a correct
            // superset wherever the graph has at least one edge per real dependency; tighten later if the
            // dirty-set growth ever matters (late-iteration sets are tiny).
            dependersOf = new HashMap<>();
            dependencyGraph.edgeStream().forEach(e -> {
                dependersOf.computeIfAbsent(e.to().t(), _ -> new HashSet<>()).add(e.from().t());
                dependersOf.computeIfAbsent(e.from().t(), _ -> new HashSet<>()).add(e.to().t());
            });
            // overrides may span source sets beyond the graph's vertex subset: keep the explicit relation
            for (Info info : analysisOrder) {
                if (info instanceof MethodInfo mi) {
                    for (MethodInfo overridden : mi.overrides()) {
                        dependersOf.computeIfAbsent(mi, _ -> new HashSet<>()).add(overridden);
                        dependersOf.computeIfAbsent(overridden, _ -> new HashSet<>()).add(mi);
                    }
                }
            }
            // a field's independence reads the callers of its type's private constructors and methods (#288)
            addPrivateCallers(analysisOrder, dependersOf);
            if (externalWakeEdges != null) {
                int added = 0;
                for (var e : externalWakeEdges.entrySet()) {
                    Set<Info> deps = dependersOf.computeIfAbsent(e.getKey(), _ -> new HashSet<>());
                    for (Info consumer : e.getValue()) {
                        if (deps.add(consumer)) added++;
                    }
                }
                LOGGER.debug("Unioned {} persisted consumption wake edge(s)", added);
            }
            LOGGER.debug("Worklist narrowing ACTIVE; symmetric reverse adjacency for {} elements", dependersOf.size());
        } else {
            dependersOf = null;
        }
        // the early cutoff asks a narrower question than the worklist: can an element OUTSIDE the seed see this seed
        // element's summary? The graph's edges run from the element that needs to the one it needs, so the readers
        // of Y are the sources of the edges into Y; and, the one reversed flow of a summary, an overridden (abstract)
        // method derives from its implementations. Not a field the element refers to: the field analyzer reads the
        // referring method's code, not its summary, and the field's modification is the cutoff's MODREACH round's.
        // The symmetric map counted a static method's callees as its dependents: an edit to a method nobody calls
        // fell back to the cold analysis (fernflower, DebugPrinter).
        Map<Info, Set<Info>> readersOf;
        if (cutoff && dependersOf != null) {
            readersOf = new HashMap<>();
            dependencyGraph.edgeStream().forEach(e -> {
                readersOf.computeIfAbsent(e.to().t(), _ -> new HashSet<>()).add(e.from().t());
                if (e.from().t() instanceof MethodInfo from && e.to().t() instanceof MethodInfo to
                    && from.overrides().contains(to)) {
                    readersOf.computeIfAbsent(from, _ -> new HashSet<>()).add(to);
                }
            });
            for (Info info : analysisOrder) {
                if (info instanceof MethodInfo mi) {
                    for (MethodInfo overridden : mi.overrides()) {
                        readersOf.computeIfAbsent(mi, _ -> new HashSet<>()).add(overridden);
                        readersOf.computeIfAbsent(overridden, _ -> new HashSet<>()).add(mi);
                    }
                }
            }
            addPrivateCallers(analysisOrder, readersOf);
            if (externalWakeEdges != null) {
                externalWakeEdges.forEach((k, v) -> readersOf.computeIfAbsent(k, _ -> new HashSet<>()).addAll(v));
            }
        } else {
            readersOf = null;
        }
        Set<Info> dirty = initialDirty; // null = analyze everything; a seed = incremental early-cutoff
        Set<Info> orderSet = Set.copyOf(analysisOrder);
        boolean verifying = false; // worklist ran dry -> one full pass certifies (0 changes = true fixpoint)
        // for the feed's passStarted: why the next pass runs, when its dirty set and flags do not say it
        String nextPassKind = incremental ? "incremental" : null;
        // strata-parallel first iteration (PARALLEL=n): dependency waves from the same call graph
        List<List<List<Info>>> firstIterationWaves;
        if (SingleIterationAnalyzerImpl.PARALLEL_THREADS > 1 && dependencyGraph != null
            && (incremental ? initialDirty.size() : analysisOrder.size())
               >= SingleIterationAnalyzerImpl.MIN_ELEMENTS_FOR_PARALLEL) {
            List<List<List<Info>>> waves = ComputeAnalysisOrder
                    .waves(dependencyGraph);
            // incremental: the seed's first pass runs as a cold first iteration does, over the seed only. The
            // sequential fallback recursed into the seed's cleared callees in another order, and tripped the link
            // computer's work ceiling twice as often as a cold run (fernflower: 150 against 71).
            firstIterationWaves = incremental ? restrictWaves(waves, initialDirty) : waves;
            LOGGER.debug("Computed {} first-iteration waves", firstIterationWaves.size());
        } else {
            firstIterationWaves = null;
        }
        while (true) {
            ++iterations;
            EventualCluster.ITERATION = iterations; // ECASSUME/ECSITE diagnostics AND the warm-up window arithmetic
            LOGGER.debug("{}, cycle breaking active? {}", highlight("Start iteration " + iterations),
                    cycleBreakingActive);
            TolerantWrite.resetChangeCounts();
            List<Info> subset;
            if (dirty == null) {
                subset = analysisOrder;
            } else {
                Set<Info> d = dirty;
                subset = analysisOrder.stream().filter(d::contains).toList();
                LOGGER.debug("Worklist: {} of {} elements dirty", subset.size(), analysisOrder.size());
            }
            if (budget != null) budget.startPass(iterations, subset.size());
            String passKind = nextPassKind != null ? nextPassKind
                    : dirty != null ? "worklist"
                    : iterations == 1 ? "first"
                    : verifying ? "verification" : "full";
            {
                String kind = passKind;
                nextPassKind = null;
                int it = iterations;
                int max = maxIterations;
                int size = subset.size();
                feed(f -> f.passStarted(it, max, kind, size, analysisOrder.size()));
            }
            if (incremental) {
                // clear-before-recompute: newly-dirtied elements (never analysed before in this run) may be carried
                // types whose stale cross-type-derived values must be cleared before the fresh, possibly-lowering
                // re-analysis. Fire the hook once per element, before it enters go().
                Set<Info> firstVisits = new HashSet<>();
                for (Info info : subset) {
                    if (everAnalyzed.add(info)) {
                        firstVisits.add(info);
                        // before the clear: what the element held, for the came-back test after the pass (#187)
                        if (SEEDED_CAMEBACK) announced.put(info, ScopedRederivation.snapshot(info));
                        if (beforeFirstRecompute != null) beforeFirstRecompute.accept(info);
                    }
                }
                // what a cold run does in its first iteration only, for the elements cleared just now
                if (iterations > 1) singleIterationAnalyzer.setFirstVisits(firstVisits);
            }
            if (scoped != null && dirty != null && !verifying) scoped.beforePass(subset);
            if (singleIterationAnalyzer instanceof SingleIterationAnalyzerImpl s) s.setFullPass(dirty == null || verifying);
            Instant start = Instant.now();
            singleIterationAnalyzer.go(subset, cycleBreakingActive, iterations == 1,
                    iterations == 1 ? firstIterationWaves : null);
            Instant end = Instant.now();
            Duration duration = Duration.between(start, end);
            LOGGER.debug("Duration of single iteration: {} min {} sec {} ms", duration.toMinutesPart(),
                    duration.toSecondsPart(), duration.toMillisPart());
            int propertiesChanged = singleIterationAnalyzer.propertiesChanged();
            {
                boolean fullPass = dirty == null;
                List<Info> analyzed = subset;
                int it = iterations;
                feed(f -> f.passCompleted(it, fullPass, analyzed));
            }
            // convergence diagnosis: which properties are still moving? (value-changing writes per property)
            Map<String, Long> changeCounts = TolerantWrite.changeCounts();
            String topChanges = changeCounts.entrySet().stream()
                    .filter(e -> !e.getKey().startsWith(TolerantWrite.RECOMPUTED))
                    .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
                    .limit(10)
                    .map(e -> e.getKey() + "=" + e.getValue())
                    .reduce((a, b) -> a + ", " + b).orElse("-");
            // per-iteration outputs that are recomputed, not converging (a write-once on a re-materialized body):
            // reported apart, so that they do not read as a property that keeps moving (CodeLaser/maddi-mod#12)
            String recomputed = changeCounts.entrySet().stream()
                    .filter(e -> e.getKey().startsWith(TolerantWrite.RECOMPUTED))
                    .map(e -> e.getKey().substring(TolerantWrite.RECOMPUTED.length()) + "=" + e.getValue())
                    .reduce((a, b) -> a + ", " + b).map(r -> "; recomputed: " + r).orElse("");
            LOGGER.debug("Iteration {} property changes (top 10): {}{}", iterations, topChanges, recomputed);
            if (ModReachReachLog.ENABLED) {
                System.out.println("MODREACH_REACH iteration " + iterations + " " + passKind + " " + subset.size()
                        + ": " + propertiesChanged + " changed, summaries "
                        + singleIterationAnalyzer.summaryChangedInfos().size() + "; " + topChanges + recomputed);
            }
            // under an active worklist, a zero-change SUBSET iteration is not a fixpoint certificate — only a
            // zero-change FULL pass is; route through the verification branch below instead of stopping here
            boolean done = propertiesChanged == 0 && (dependersOf == null || verifying);
            // the warm-up sweep (the hc-vs-FF race): type-level writes are withheld for two iterations after
            // a rederivation reset, and the withholding itself would otherwise stall the change count and
            // close the epoch INSIDE the window (the ide-daemon polarity fixture: converged in one post-reset
            // iteration, eventual family empty). Hold the epoch open on the window's own ITERATION arithmetic
            // — deterministic, unlike counting withheld writes, whose parallel-order-sensitive magnitude sent
            // the run bistable (R25/R26, questR-20260804).
            if (done && EventualCluster.ENABLED && !incremental
                && singleIterationAnalyzer instanceof SingleIterationAnalyzerImpl sia
                && sia.eventualCluster().typeLevelWarmUp()) {
                LOGGER.info("Warm-up window open at certification point: forcing a full next iteration");
                nextPassKind = "warm-up";
                done = false;
                dirty = null;
                previousPropertiesChanged = Integer.MAX_VALUE;
                // the verify-certify loop's own exit ("worklist dry + full verification pass clean") returns
                // WITHOUT the terminal machinery and does not consult this hold: it fired mid-window on the
                // seeded-analysis fixture and skipped TERMINAL_CERTIFIED, the deferral and the contraction.
                // Breaking 'verifying' re-arms the full-verification dance instead; when the window closes,
                // certification goes through the stop block above as designed.
                verifying = false;
            }
            // certification blind spot (PLAN-modification-reachability §9): refused downgrades are invisible
            // to the change count, so "no changes" can certify prematurely-frozen optimistic values. Surface
            // them; setting STRICTCERT (PRESENCE-only, any value — house convention for all engine gates)
            // additionally refuses certification (the run then ends at maxIterations, honestly uncertified).
            Map<String, Long> refused = TolerantWrite.refusedDowngrades();
            long refusedSum = refused.values().stream().mapToLong(Long::longValue).sum();
            if (done && !refused.isEmpty()) {
                LOGGER.error("Certification reached with {} refused downgrade attempt(s) — frozen optimistic "
                             + "values survive the fixpoint (see PLAN-modification-reachability): {}",
                        refusedSum, refused);
                if (System.getenv("STRICTCERT") != null) {
                    LOGGER.error("STRICTCERT=1: refusing certification");
                    done = false;
                }
            }
            // #195, gate CYCLERESTART: once, at the first certification point, every call cycle's summaries restart
            // from a common state (SingleIterationAnalyzerImpl.restartCallCycles); full passes follow. And once more
            // after the first MODREACH round, see lateCycleRestart
            if (done && !cycleRestarted && !incremental && SingleIterationAnalyzerImpl.CYCLE_RESTART
                && singleIterationAnalyzer instanceof SingleIterationAnalyzerImpl siaRestart) {
                cycleRestarted = true;
                siaRestart.restartCallCycles();
                nextPassKind = "cycle restart";
                dirty = null;
                verifying = false;
                previousPropertiesChanged = Integer.MAX_VALUE;
                maxIterations += configuration.maxIterations();
                continue;
            }
            // certification point. If types are still immutability-UNDECIDED, they are waiting on information
            // that will never arrive (external supers without values, call cycles): activate cycle breaking
            // for the remaining rounds and run one more full pass, so the fixpoint we certify includes the
            // broken-cycle conclusions. Opt-out NOCYCLEBREAKING=1.
            if (done && !cycleBreakingActive && System.getenv("NOCYCLEBREAKING") == null) {
                // incremental: the scope this run touched, see scopePass
                long undecided = (incremental ? scopePass(everAnalyzed, analysisOrder) : analysisOrder).stream()
                        .filter(i -> i instanceof TypeInfo t
                                     && t.analysis().getOrNull(
                                PropertyImpl.IMMUTABLE_TYPE,
                                ValueImpl.ImmutableImpl.class) == null)
                        .count();
                if (undecided > 0) {
                    LOGGER.info("Certification point, but {} types immutability-undecided: activating cycle breaking",
                            undecided);
                    cycleBreakingActive = true;
                    nextPassKind = "cycle breaking";
                    {
                        int it = iterations;
                        feed(f -> f.phase(AnalysisValueFeed.Phase
                                .CYCLE_BREAKING_ACTIVATED, it));
                    }
                    // one more FULL pass, now with cycle breaking; incremental: over the scope
                    dirty = incremental ? new HashSet<>(scopePass(everAnalyzed, analysisOrder)) : null;
                    if (dependersOf != null) verifying = true;
                    previousPropertiesChanged = propertiesChanged;
                    continue;
                }
            }
            // plateau: the change count no longer meaningfully decreases (an oscillation floor); further full
            // re-analyses only pay for the same flips again. Opt-in via stopWhenCycleDetectedAndNoImprovements.
            // Irrelevant under an active worklist: the verify-certify loop reaches a machine-checked fixpoint
            // (and a subset iteration's change count is not comparable to the previous iteration's anyway).
            boolean plateau = dependersOf == null
                              && configuration.stopWhenCycleDetectedAndNoImprovements()
                              && System.getenv("NOPLATEAU") == null
                              && iterations >= 3 && propertiesChanged >= 0.95 * previousPropertiesChanged;
            if (cutoff && done) {
                // the early cutoff: the seed is certified on its own (its verification pass and cycle breaking ran
                // over it alone). Its dependents' carried values were computed against its previous generation:
                // when no seed element with dependents outside the seed moved, they still hold, and the run is done.
                // When one moved, re-deriving what it reaches from carried values settles elsewhere than a cold run
                // (an order the cold schedule never follows; measured on fernflower), so the run falls back to the
                // cold analysis: every derived value cleared, everything analysed again.
                boolean modReachOutside = false;
                if (configuration.modificationViaReachability() && cutoffModReachRounds < MODREACH_MAX_ROUNDS) {
                    cutoffModReachRounds++;
                    Set<Info> rederive = cutoffModReach(singleIterationAnalyzer, analysisOrder, cutoffScope,
                            orderSet, cutoffModReachRounds, configuration);
                    if (rederive == null) {
                        modReachOutside = true;
                    } else if (!rederive.isEmpty()) {
                        // re-derive the seed with modification frozen, then certify it again, as a cold run does
                        LOGGER.info("Early cutoff: re-deriving the seed after MODREACH changed {} of its element(s)",
                                rederive.size());
                        nextPassKind = "re-derivation after MODREACH (early cutoff)";
                        dirty = new HashSet<>(cutoffScope);
                        verifying = false;
                        cycleBreakingActive = false;
                        previousPropertiesChanged = Integer.MAX_VALUE;
                        maxIterations += configuration.maxIterations();
                        continue;
                    }
                }
                cutoff = false;
                int moved = modReachOutside ? 1 : 0;
                for (Info c : pending) {
                    Info mc = mapToOrderElement(c, orderSet);
                    Info element = mc == null ? c : mc;
                    String prior = priors.get(element);
                    String now = ElementSummary.of(element);
                    if (prior != null && prior.equals(now)) continue;
                    if (moved++ < 10) {
                        // the culprit: why the re-analysed element has a static side effect, the run before may not
                        Object culprit = element.analysis().getOrNull(PropertyImpl.STATIC_SIDE_EFFECTS_CULPRIT_METHOD,
                                ValueImpl.CulpritImpl.class);
                        // at INFO: a fall-back is rare, and this line is the only one that names its cause (#128)
                        LOGGER.info("Early cutoff: {} moved;\n  prior: {}\n  now:   {}{}", c, prior, now,
                                culprit == null ? "" : "\n  static side effect: " + culprit);
                    }
                }
                LOGGER.info("Early cutoff: the seed is certified after {} iteration(s); {} of {} seed element(s) with "
                            + "dependents outside the seed moved", iterations, moved, pending.size());
                if (moved > 0) {
                    cutoffFellBack = true;
                    LOGGER.info("Early cutoff: falling back to the cold analysis of all {} element(s)",
                            analysisOrder.size());
                    if (beforeFirstRecompute != null) analysisOrder.forEach(beforeFirstRecompute);
                    // the cutoff's MODREACH froze the modification properties; the cold run decides them afresh
                    TolerantWrite.unfreezeModificationProperties();
                    iterate(analysisOrder, dependencyGraph, null, null);
                    return;
                }
            }
            if (iterations == maxIterations || done || plateau) {
                if (!done && !plateau) {
                    // cut by the iteration cap: every element counts as unsettled. On guava the readers' closure of
                    // what the last pass changed already reached 75-100% of the elements, and still missed a reader
                    // of a field (MoreFilesTest.root(), 2026-12-14): the remainder is not worth a wrong verdict.
                    cutShort = true;
                    unsettledAll = true;
                    cutCovered = false;
                    if (cutRechecked) LOGGER.info("Cut again by the iteration cap: the finish stays pessimistic");
                } else if (done && unsettledAll && !cutRechecked && !incremental && !KEEP_ITERATION_CUT) {
                    // the passes went on after the cut and now certify. What an uncut run does once, over the settled
                    // state, the cut round may have done over provisional values: do it again
                    cutRechecked = true;
                    cutCovered = true;
                    eventualDeferralRounds = 0;
                    ownershipRounds = 0;
                    LOGGER.info("Certified after a cut by the iteration cap: repeating the steps over the settled state");
                }
                // clean iff we terminate via a genuine certification (not plateau / maxIterations) with no frozen
                // optimistic values; re-evaluated on each terminal pass, so a MODREACH re-derivation that continues
                // overwrites it and the final pass wins.
                certifiedWithoutFrozenValues = done && refusedSum == 0;
                if (reachLog != null) {
                    reachLog.report();
                    reachLog = null;
                }
                if (scoped != null) {
                    LOGGER.info("MODREACH round {}: scoped re-derivation, {}", modReachRounds, scoped.summary());
                    scoped = null;
                }
                if (exact != null) {
                    LOGGER.info("MODREACH round {}: exact scoped re-derivation, {}", modReachRounds, exact.summary());
                    exact = null;
                }
                LOGGER.info("Stop iterating after {} iterations, done? {}{}", iterations, done,
                        plateau ? " (plateau: " + propertiesChanged + " vs " + previousPropertiesChanged + ")" : "");
                // incremental: not yet. Its rounds clear and re-derive the derived family over the whole order, which
                // is the cold run; scoping it is the next step (docs/design/incremental-and-overlay.md §3 item 3)
                if (configuration.modificationViaReachability() && modReachRounds < reachabilityRounds
                    && !incremental) {
                    // PLAN §14 P2.3: post-convergence single-writer cutover. One-shot reachability
                    // over the converged link artifacts becomes the authority for the three
                    // modification properties: frozen optimistic TRUEs downgrade, undecided nodes
                    // decide (TRUE only with a constructible in-edge frontier, §10.1). Then FREEZE:
                    // Bool's legal overwrite direction is FALSE->TRUE, so any later writer — incl.
                    // cycle breaking's NO_INFORMATION_IS_NON_MODIFYING — could undo a downgrade.
                    // P2.5: re-derivation moves METHOD_LINKS (immutability feeds linking), so the
                    // pass re-runs after each re-derivation until a round writes nothing (joint
                    // fixpoint; guava measured 2 second-round downgrades, fernflower 0), bounded.
                    modReachRounds++;
                    reachabilitySettled = false;
                    {
                        int round = modReachRounds;
                        feed(f -> f.stage("MODREACH round " + round));
                    }
                    try {
                        DerivedScopeMeasure.beforeModReach();
                        var pass = new ShadowModificationPass(configuration.closedWorld(), configuration.implLessModified());
                        var report = pass.go(analysisOrder);
                        // MODREACH_DEBUG (presence-only): dump the reverse-divergence class — fixpoint says
                        // modified, reachability finds no modifying frontier. Zero on the certified corpora;
                        // any population is a fixpoint pessimism to root-cause (PLAN §14; dogfood: 231).
                        if (System.getenv("MODREACH_DEBUG") != null) {
                            report.reverseDivergences().stream()
                                    .map(Object::toString).sorted()
                                    .forEach(d -> System.out.println("MODREACH_REVERSE " + d));
                        }
                        // MODREACH_EXPLAIN=<substring>[,<substring>...]: print the BFS chain (node <- cause <- ... <- seed)
                        // for every reached node (method receiver, parameter, FIELD) whose FQN contains the substring
                        String explain = System.getenv("MODREACH_EXPLAIN");
                        if (explain != null) {
                            for (Object node : report.reached()) {
                                if (node instanceof Info info
                                    && Arrays.stream(explain.split(","))
                                            .anyMatch(part -> !part.isBlank()
                                                              && info.fullyQualifiedName().contains(part))) {
                                    System.out.println("MODREACH_EXPLAIN " + report.explain(node));
                                }
                            }
                        }
                        // the cutover is the authority over what the analyzer COMPUTES, never over what the
                        // author DECLARES: a bodiless method's computed value is the disjunction over its
                        // implementations, which is exactly the path by which this pass reaches it. The same
                        // holds for that method's PARAMETERS, folded over the implementations' parameter at the
                        // same index. UNMODIFIED_FIELD has no such case: see writeVerdicts' javadoc.
                        if (!NO_MODREACH_SETTLE) pass.settleFalse(modReachSettled);
                        // #210: no round would check what the last one's upgrades lead to. When it has nothing but
                        // upgrades it writes nothing: the state it ran over is certified, each reached element is
                        // FALSE in it, and the few verdicts not upgraded are at most too weak
                        boolean hold = done && modReachRounds == reachabilityRounds && !NO_LAST_ROUND_HOLD;
                        var counts = pass.writeVerdicts(analysisOrder, report, contracted(singleIterationAnalyzer),
                                hold);
                        if (hold && counts.onlyUpgraded()) {
                            LOGGER.info("MODREACH round {}, the last allowed: {} element(s) could be upgraded, left as "
                                        + "they are", modReachRounds, counts.changed().size());
                            counts = ShadowModificationPass.WriteCounts.NOTHING_WRITTEN;
                        } else if (hold) {
                            counts = pass.writeVerdicts(analysisOrder, report, contracted(singleIterationAnalyzer));
                        }
                        TolerantWrite.freezeModificationProperties();
                        int newlySettled = 0;
                        for (Info c : counts.changed()) {
                            Boolean v = modificationValue(c);
                            if (v == null) continue;
                            List<Boolean> history = modReachHistory.computeIfAbsent(c, _ -> new ArrayList<>());
                            history.add(v);
                            int n = history.size();
                            if (!NO_MODREACH_SETTLE && n >= 3 && !history.get(n - 1) && history.get(n - 2)
                                && !history.get(n - 3) && modReachSettled.add(c)) {
                                newlySettled++;
                            }
                        }
                        if (newlySettled > 0) {
                            LOGGER.info("MODREACH round {}: {} oscillating element(s) settled at FALSE (#137)",
                                    modReachRounds, newlySettled);
                        }
                        // MODREACH_ROUNDLOG (presence-only): each round's write counts and changed elements, with the
                        // value now written; tells a long propagation chain from an oscillation (#133)
                        if (System.getenv("MODREACH_ROUNDLOG") != null) {
                            int logRound = modReachRounds;
                            System.out.println("MODREACH_ROUND " + logRound + " " + counts.summary());
                            counts.changed().stream().map(c -> "MODREACH_ROUND " + logRound + " changed "
                                                               + roundLogValue(c) + " " + c.fullyQualifiedName())
                                    .sorted().forEach(System.out::println);
                        }
                        if (modReachRounds == reachabilityRounds && !counts.changed().isEmpty()) {
                            // cut by the round cap: no round checks the re-derivation that follows
                            cutShort = true;
                            for (Info c : counts.changed()) {
                                Info owner = c instanceof ParameterInfo pi ? pi.methodInfo() : c;
                                Info mc = mapToOrderElement(owner, orderSet);
                                unsettledSeeds.add(mc == null ? owner : mc);
                            }
                            // the re-derivation below runs, but no round checks it: a frozen verdict may now
                            // disagree with the summary it re-derives (#133)
                            LOGGER.warn("MODREACH: round {} still wrote {} change(s); bound reached, the modification "
                                        + "properties may not be at their joint fixpoint", modReachRounds,
                                    counts.changed().size());
                        }
                        if (lateCycleRestart && modReachRounds == 1 && !counts.changed().isEmpty()) {
                            cycleRestarted = false; // once more, at the next certification point
                        }
                        LOGGER.debug("MODREACH round {}: {}", modReachRounds, counts.summary());
                        LOGGER.debug("MODREACH round {}: {}", modReachRounds, report.summary());
                        if (INCREMENTAL_REDERIVATION && !counts.weakened() && !counts.changed().isEmpty()
                            && dependersOf != null) {
                            // CodeLaser/maddi-mod#76: this round only strengthened (FALSE->TRUE, null->TRUE). What was
                            // derived from the old values can only strengthen in turn, which the controlled overwrite
                            // allows, so nothing needs clearing: the worklist re-derives from the changed elements and
                            // their dependents, and the full verification pass still certifies. A full clear cost a
                            // whole re-derivation (12-13 full iterations) for a round of 5 or 23 upgrades.
                            Set<Info> seeds = new HashSet<>();
                            for (Info c : counts.changed()) {
                                Info owner = c instanceof ParameterInfo pi
                                        ? pi.methodInfo() : c;
                                Info mc = mapToOrderElement(owner, orderSet);
                                if (mc != null) seeds.add(mc);
                                Set<Info> deps = dependersOf.get(owner);
                                if (deps != null) {
                                    for (Info d : deps) {
                                        Info md = mapToOrderElement(d, orderSet);
                                        if (md != null) seeds.add(md);
                                    }
                                }
                            }
                            LOGGER.debug("MODREACH round {}: only strengthened; re-deriving {} element(s) from {} "
                                        + "changed, without clearing", modReachRounds, seeds.size(),
                                    counts.changed().size());
                            if (ModReachReachLog.ENABLED) {
                                reachLog = ModReachReachLog.start(modReachRounds + " (worklist)", counts.changed(),
                                        analysisOrder, dependersOf, i -> mapToOrderElement(i, orderSet));
                            }
                            // the eventual family is write-once: the deferral round re-derives it over the new state
                            eventualDeferralRounds = 0;
                            nextPassKind = "re-derivation after MODREACH round " + modReachRounds;
                            dirty = seeds;
                            verifying = false;
                            previousPropertiesChanged = Integer.MAX_VALUE;
                            maxIterations += configuration.maxIterations();
                            continue;
                        }
                        if (DerivedScopeMeasure.SCOPE && modReachRounds >= DerivedScopeMeasure.FIRST_SCOPED_ROUND && dependersOf != null
                            && counts.downgraded() + counts.decidedFalse() + counts.decidedTrue()
                               + counts.reverseUpgraded() > 0) {
                            // #271: after the first round, re-derive only the components of units whose recorded
                            // reads the round changed (ExactRederivation); the first round's seeds reach the
                            // giant component, so it keeps the full clear below
                            Set<Info> seeds = new java.util.LinkedHashSet<>();
                            exact = ExactRederivation.start(derivedFamilyKeys(), i -> mapToOrderElement(i, orderSet),
                                    seeds);
                            if (EventualCluster.ENABLED
                                && singleIterationAnalyzer instanceof SingleIterationAnalyzerImpl sia) {
                                // its caches read the cleared verdicts outside the recordings; the deferral round
                                // re-derives the eventual family over the settled state in any case
                                sia.eventualCluster().resetForRederivation();
                            }
                            LOGGER.info("MODREACH round {}: weakened; exact scoped re-derivation of {} element(s)",
                                    modReachRounds, seeds.size());
                            eventualDeferralRounds = 0;
                            nextPassKind = "exact scoped re-derivation after MODREACH round " + modReachRounds;
                            cycleBreakingActive = false;
                            dirty = seeds;
                            verifying = false;
                            previousPropertiesChanged = Integer.MAX_VALUE;
                            maxIterations += configuration.maxIterations();
                            continue;
                        }
                        if (ScopedRederivation.ENABLED && dependersOf != null
                            && counts.downgraded() + counts.decidedFalse() + counts.decidedTrue()
                               + counts.reverseUpgraded() > 0) {
                            Set<Info> seeds = new HashSet<>();
                            for (Info c : counts.changed()) {
                                Info owner = c instanceof ParameterInfo pi ? pi.methodInfo() : c;
                                Info mc = mapToOrderElement(owner, orderSet);
                                if (mc != null) seeds.add(mc);
                                for (Info d : dependersOf.getOrDefault(owner, Set.of())) {
                                    Info md = mapToOrderElement(d, orderSet);
                                    if (md != null) seeds.add(md);
                                }
                            }
                            LOGGER.info("MODREACH round {}: weakened; scoped re-derivation from {} element(s), {} "
                                        + "changed", modReachRounds, seeds.size(), counts.changed().size());
                            if (ModReachReachLog.ENABLED) {
                                reachLog = ModReachReachLog.start(modReachRounds + " (scoped)", counts.changed(),
                                        analysisOrder, dependersOf, i -> mapToOrderElement(i, orderSet));
                            }
                            scoped = new ScopedRederivation(derivedFamilyKeys());
                            eventualDeferralRounds = 0;
                            nextPassKind = "scoped re-derivation after MODREACH round " + modReachRounds;
                            cycleBreakingActive = false;
                            dirty = seeds;
                            verifying = false;
                            previousPropertiesChanged = Integer.MAX_VALUE;
                            maxIterations += configuration.maxIterations();
                            continue;
                        }
                        if (counts.downgraded() + counts.decidedFalse() + counts.decidedTrue()
                            + counts.reverseUpgraded() > 0) {
                            // P2.3b: the immutability family was derived from the pre-pass optimistic
                            // values; clear it and re-derive with modification frozen. Cycle breaking
                            // re-stages at its own certification point; the terminal phase (and
                            // certification) lands after the re-derivation converges — the §14 order.
                            if (ModReachReachLog.ENABLED) {
                                reachLog = ModReachReachLog.start("" + modReachRounds, counts.changed(),
                                        analysisOrder, dependersOf, i -> mapToOrderElement(i, orderSet));
                            }
                            DerivedScopeMeasure.round(analysisOrder, derivedFamilyKeys());
                            DerivedScopeMeasure.clearedAll();
                            int cleared = clearDerivedFamily(analysisOrder);
                            if (EventualCluster.ENABLED
                                && singleIterationAnalyzer instanceof SingleIterationAnalyzerImpl sia) {
                                sia.eventualCluster().resetForRederivation();
                            }
                            LOGGER.debug("MODREACH cleared {} derived values; re-deriving with modification frozen",
                                    cleared);
                            if (typesFirst && singleIterationAnalyzer instanceof SingleIterationAnalyzerImpl sia) {
                                rederiveTypesFirst(analysisOrder, sia);
                            }
                            eventualDeferralRounds = 0; // the eventual family was cleared too: re-arm the deferral
                            nextPassKind = "re-derivation after MODREACH round " + modReachRounds;
                            cycleBreakingActive = false;
                            dirty = null;
                            verifying = false;
                            previousPropertiesChanged = Integer.MAX_VALUE;
                            maxIterations += configuration.maxIterations();
                            continue;
                        }
                        LOGGER.info("MODREACH joint fixpoint after {} round(s)", modReachRounds);
                        reachabilitySettled = done;
                        DerivedScopeMeasure.finish("the joint fixpoint");
                    } catch (RuntimeException | AssertionError | StackOverflowError e) {
                        modReachFailures++;
                        LOGGER.error("MODREACH pass failed; modification properties keep their "
                                     + "fixpoint values (unfrozen)", e);
                    }
                }
                // An incremental run started from the stored feed: the carried values were derived with it. An edit
                // anywhere may change it without moving a summary (a caller that now keeps its argument), so the pass
                // recomputes it; a different feed sends the run to the cold analysis, as a moved summary does (#131)
                if (feeding && incremental) {
                    feed(f -> f.stage("ownership feed check"));
                    Map<ParameterInfo, FieldInfo> now = new OwnershipPass(configuration.ownershipClosedWorld())
                            .go(analysisOrder).handedOver();
                    if (!now.equals(ownershipFeed.handedOver())) {
                        ownershipFeedFellBack = true;
                        LOGGER.info("Incremental: the ownership feed moved ({} stored, {} now); falling back to the "
                                    + "cold analysis of all {} element(s)", ownershipFeed.handedOver().size(),
                                now.size(), analysisOrder.size());
                        if (beforeFirstRecompute != null) analysisOrder.forEach(beforeFirstRecompute);
                        // what the seed derived from the stale feed only ever strengthened, and a controlled
                        // overwrite never weakens: without the caller's clear hook it would survive the cold run
                        DerivedScopeMeasure.clearedAll();
                        clearDerivedFamily(analysisOrder);
                        TolerantWrite.unfreezeModificationProperties();
                        iterate(analysisOrder, dependencyGraph, null, null);
                        return;
                    }
                }
                // The OWNERSHIP round: over the settled state (links final, modification frozen), the ownership pass
                // finds the parameters handed over into an owned field; fed back, they stop counting as dependence.
                // Grown only: a strengthening, re-derived through the worklist as MODREACH's (#76). Shrunk: what was
                // derived from the old feed may be too strong, so the derived family is cleared. Still changing at the
                // bound: the feed is dropped and the family re-derived without it, the sound fallback.
                if (configuration.ownership() && !NO_OWNERSHIP_FEED && !incremental
                    && ownershipRounds <= OWNERSHIP_MAX_ROUNDS) {
                    ownershipRounds++;
                    {
                        int round = ownershipRounds;
                        feed(f -> f.stage("ownership round " + round));
                    }
                    Set<ParameterInfo> changed = new HashSet<>();
                    OwnershipFeed.Delta delta;
                    if (ownershipRounds > OWNERSHIP_MAX_ROUNDS) {
                        delta = ownershipFeed.isEmpty() ? OwnershipFeed.Delta.UNCHANGED : OwnershipFeed.Delta.SHRUNK;
                        if (delta != OwnershipFeed.Delta.UNCHANGED) {
                            LOGGER.warn("Ownership feed still changing after {} round(s): dropped", OWNERSHIP_MAX_ROUNDS);
                            ownershipFeed.clear();
                        }
                    } else {
                        OwnershipPass.Report report = new OwnershipPass(configuration.ownershipClosedWorld())
                                .go(analysisOrder);
                        delta = ownershipFeed.update(report.handedOver(), changed);
                    }
                    LOGGER.info("Ownership round {}: {} parameter(s) handed over, {}", ownershipRounds,
                            ownershipFeed.handedOver().size(), delta);
                    if (delta == OwnershipFeed.Delta.GROWN && dependersOf != null) {
                        Set<Info> seeds = new HashSet<>();
                        for (ParameterInfo pi : changed) {
                            FieldInfo field = ownershipFeed.fieldOf(pi);
                            for (Info owner : field == null ? List.<Info>of(pi.methodInfo())
                                    : List.of(pi.methodInfo(), field, field.owner())) {
                                Info mc = mapToOrderElement(owner, orderSet);
                                if (mc != null) seeds.add(mc);
                                Set<Info> deps = dependersOf.get(owner);
                                if (deps != null) {
                                    for (Info dep : deps) {
                                        Info md = mapToOrderElement(dep, orderSet);
                                        if (md != null) seeds.add(md);
                                    }
                                }
                            }
                        }
                        eventualDeferralRounds = 0;
                        nextPassKind = "re-derivation after ownership round " + ownershipRounds;
                        dirty = seeds;
                        verifying = false;
                        previousPropertiesChanged = Integer.MAX_VALUE;
                        maxIterations += configuration.maxIterations();
                        continue;
                    }
                    if (delta != OwnershipFeed.Delta.UNCHANGED) {
                        DerivedScopeMeasure.clearedAll();
                        int cleared = clearDerivedFamily(analysisOrder);
                        if (EventualCluster.ENABLED
                            && singleIterationAnalyzer instanceof SingleIterationAnalyzerImpl sia) {
                            sia.eventualCluster().resetForRederivation();
                        }
                        LOGGER.debug("Ownership round {}: cleared {} derived values", ownershipRounds, cleared);
                        eventualDeferralRounds = 0;
                        nextPassKind = "re-derivation after ownership round " + ownershipRounds;
                        cycleBreakingActive = false;
                        dirty = null;
                        verifying = false;
                        previousPropertiesChanged = Integer.MAX_VALUE;
                        maxIterations += configuration.maxIterations();
                        continue;
                    }
                    ownershipRounds = OWNERSHIP_MAX_ROUNDS + 1; // settled: no further round
                }
                // The DEFERRAL round (docs/design/eventual-info-hierarchy.md §"The deferral round"): the eventual
                // walks' outputs are write-once, so WHICH iteration a walk first succeeds in is frozen into
                // the verdicts and the assumption ledger — and that timing is sensitive to any run-to-run
                // perturbation while its inputs (links, enm state) are still settling (the measured 39↔53
                // bistability; the Part A'' lesson generalized). Here, at the terminal certification point,
                // the entire eventual family is cleared and re-derived over the SETTLED state: links are
                // final, modification is frozen (MODREACH), the immutability family is certified. The
                // re-derivation's evolution is then a function of the fixpoint alone — the contraction runs
                // on a ledger with a single possible shape. Opt-out EVENTUALDEFER=0 for A/B archaeology.
                // Skipped under incremental early-cutoff (carried values must not be re-touched).
                if (EventualCluster.ENABLED && !incremental && eventualDeferralRounds < 1
                    && !"0".equals(System.getenv("EVENTUALDEFER"))
                    && singleIterationAnalyzer instanceof SingleIterationAnalyzerImpl sia) {
                    eventualDeferralRounds++;
                    if (ModReachReachLog.ENABLED) {
                        reachLog = ModReachReachLog.start("eventual", List.of(), analysisOrder, dependersOf,
                                i -> mapToOrderElement(i, orderSet));
                    }
                    int cleared = clearEventualFamily(analysisOrder);
                    sia.eventualCluster().resetForRederivation();
                    // the warm-up window opens HERE only: the terminal epoch re-derives the whole family and
                    // is where the hc-vs-FF write-once race lives; the MODREACH resets' interim epochs get
                    // cleared again anyway, and seeded runs must never see the certification-gate hold
                    sia.eventualCluster().openWarmUpWindow();
                    LOGGER.info("EVENTUAL deferral: cleared {} eventual value(s) at the terminal "
                                + "certification point; re-deriving over the settled state", cleared);
                    nextPassKind = "eventual re-derivation";
                    dirty = null;
                    verifying = false;
                    previousPropertiesChanged = Integer.MAX_VALUE;
                    maxIterations += configuration.maxIterations();
                    continue;
                }
                try {
                    {
                        var terminal = done
                                ? AnalysisValueFeed.Phase.TERMINAL_CERTIFIED
                                : plateau
                                ? AnalysisValueFeed.Phase.TERMINAL_PLATEAU
                                : AnalysisValueFeed.Phase.TERMINAL_MAX_ITERATIONS;
                        int it = iterations;
                        feed(f -> f.phase(terminal, it));
                    }
                    // EXPERIMENTAL (EVENTUALCLUSTER): the greatest-fixpoint contraction. The optimistic seed may
                    // have concluded a member eventually immutable by assuming an unproven candidate; retract any
                    // member whose assumption did not hold, iterating to the fixpoint. Off the gate the assumption
                    // ledger is empty and this is a no-op; runs before the fingerprint/guard so both see the
                    // contracted state.
                    if (EventualCluster.ENABLED
                        && singleIterationAnalyzer instanceof SingleIterationAnalyzerImpl sia) {
                        EventualClusterContraction.retract(analysisOrder, sia.eventualCluster());
                    }
                    // refused downgrades are no sign of the cut: the passes after it are the uncut run's, which refuses
                    // the same ones (Exposed: 64 either way, and every verdict equal)
                    if (unsettledAll && cutCovered && done
                        && (reachabilitySettled || !configuration.modificationViaReachability())) {
                        LOGGER.info("The cut by the iteration cap is covered by the certification after it");
                        unsettledAll = false;
                        cutShort = !unsettledSeeds.isEmpty(); // a cut by the reachability round cap keeps its mark
                    }
                    if (cutShort && configuration.finishPessimistically() && !PessimisticFinish.DISABLED) {
                        feed(f -> f.stage("pessimistic finish"));
                        PessimisticFinish.go(analysisOrder, dependencyGraph, unsettledAll, unsettledSeeds,
                                contracted(singleIterationAnalyzer));
                    }
                    logVerdictFingerprint(analysisOrder);
                    if (configuration.guardContracts() || configuration.warnNearMisses()
                        || Culprits.ENABLED) {
                        // values are final now: verify user-written contracts, and/or warn on near-misses
                        feed(f -> f.stage("contract checks"));
                        new GuardAnalyzerImpl(javaInspector.runtime(), configuration, guardMessages).go(analysisOrder);
                    }
                } finally {
                    // the MODREACH freeze is analyze()-scoped: the values are final once we return, and the
                    // static must not leak into other analyzer instances in this JVM (tests drive
                    // SingleIterationAnalyzerImpl directly and never pass through analyze())
                    TolerantWrite.unfreezeModificationProperties();
                }
                return;
            }
            previousPropertiesChanged = propertiesChanged;
            if (dependersOf != null) {
                // union in the summary-consumption edges the link computer discovered: a consumer re-runs
                // when a summary it ACTUALLY READ changes. Catches value-mediated flows (functional-
                // interface application) with no syntactic call-graph edge — the measured source of the
                // verification passes' residue (timefold: 142 modified-set changes per full pass).
                for (Map.Entry<MethodInfo,
                        Set<MethodInfo>> e
                        : singleIterationAnalyzer.consumedSummaries().entrySet()) {
                    Info consumer = mapToOrderElement(e.getKey(), orderSet);
                    if (consumer == null) continue;
                    for (MethodInfo consumed : e.getValue()) {
                        dependersOf.computeIfAbsent(consumed, _ -> new HashSet<>()).add(consumer);
                        if (readersOf != null) readersOf.computeIfAbsent(consumed, _ -> new HashSet<>()).add(consumer);
                    }
                }
                // v2: only SUMMARY changes propagate — dependents cannot observe element-internal changes.
                // The changed element itself IS re-run: a self-recursive method's summary feeds its own next
                // analysis, and the call graph does not guarantee a self-edge (v2's first cut excluded self and
                // froze recursive methods at their early conservative verdicts).
                if (exact != null) {
                    // #271: the recordings decide what runs next, not the dependency graph
                    if (verifying) {
                        exact.verificationFound(propertiesChanged, singleIterationAnalyzer.summaryChangedInfos());
                        verifying = false;
                    }
                    Set<Info> next = exact.afterPass(subset);
                    if (next.isEmpty()) next = exact.whenDry();
                    if (next.isEmpty()) {
                        LOGGER.info("Exact scoped re-derivation dry after {} iterations; running a full verification "
                                    + "pass", iterations);
                        dirty = null;
                        verifying = true;
                    } else {
                        dirty = next;
                    }
                    continue;
                }
                Set<Info> changed = singleIterationAnalyzer.summaryChangedInfos();
                if (scoped != null) {
                    // a re-derived element that came back where it was before its clear wakes nobody
                    ScopedRederivation sr = scoped;
                    Map<Info, Boolean> cameBack = new HashMap<>();
                    changed = changed.stream()
                            .filter(c -> !cameBack.computeIfAbsent(mapToOrderElement(c, orderSet), sr::cameBack))
                            .collect(java.util.stream.Collectors.toUnmodifiableSet());
                    scoped.afterPass();
                }
                // #187: an element whose values are those it last announced to its dependents, or a part of them (the
                // rest still undecided after its clear), wakes nobody; an incomplete one runs again itself
                Set<Info> settling = new HashSet<>();
                Set<Info> next = new HashSet<>();
                if (!announced.isEmpty()) {
                    Map<Info, Boolean> quiet = new HashMap<>();
                    Set<Info> completed = new HashSet<>();
                    Set<Info> all = changed;
                    changed = all.stream()
                            .filter(c -> !quiet.computeIfAbsent(mapToOrderElement(c, orderSet),
                                    mc -> quiet(mc, announced, settling, incomplete, completed)))
                            .collect(java.util.stream.Collectors.toUnmodifiableSet());
                    cameBackUnchanged += all.size() - changed.size();
                    next.addAll(settling);
                    // a member's values may be the type's to decide (a parameter at the type step, #179): the
                    // owning type of an incomplete member runs as well
                    for (Info e : settling) {
                        if (!(e instanceof TypeInfo) && e.typeInfo() != null) {
                            Info owner = mapToOrderElement(e.typeInfo(), orderSet);
                            if (owner != null) next.add(owner);
                        }
                    }
                    for (Info c : all) {
                        if (!completed.contains(mapToOrderElement(c, orderSet))) continue;
                        for (Info d : dependersOf.getOrDefault(c, Set.of())) {
                            Info md = mapToOrderElement(d, orderSet);
                            if (md != null && everAnalyzed.contains(md)) next.add(md);
                        }
                    }
                }
                for (Info c : changed) {
                    // an anonymous-class/lambda method is a graph vertex but NOT an analysis-order element:
                    // it only recomputes when its ENCLOSING method re-runs. Unmapped, such dirty elements
                    // were silently dropped by the subset filter — THE residue the verification passes kept
                    // finding (timefold: ~160 $N.test(...) methods rewriting their summaries per full pass).
                    Info mc = mapToOrderElement(c, orderSet);
                    if (mc != null) next.add(mc);
                    boolean confined = cutoff && mc != null && cutoffScope.contains(mc);
                    Set<Info> deps = dependersOf.get(c); // adjacency stays keyed by the raw vertex
                    if (deps != null) {
                        for (Info d : deps) {
                            Info md = mapToOrderElement(d, orderSet);
                            if (md == null) continue;
                            if (confined && !cutoffScope.contains(md)) {
                                // outside the seed: only a reader waits for the comparison; a callee does not see it
                                if (readersOf == null || readersOf.getOrDefault(c, Set.of()).contains(d)) {
                                    pending.add(c);
                                }
                            } else {
                                next.add(md);
                            }
                        }
                    }
                }
                dirty = next;
                if (verifying) {
                    if (propertiesChanged == 0) {
                        // certified: a FULL iteration changed nothing — this is the true fixpoint, regardless
                        // of any dependency-edge kinds the worklist's reverse adjacency might miss
                        LOGGER.info("Stop iterating after {} iterations: worklist dry + full verification pass clean",
                                iterations);
                        logVerdictFingerprint(analysisOrder);
                        if (configuration.guardContracts() || configuration.warnNearMisses()) {
                            feed(f -> f.stage("contract checks"));
                            new GuardAnalyzerImpl(javaInspector.runtime(), configuration, guardMessages).go(analysisOrder);
                        }
                        return;
                    }
                    // the full pass found changes the worklist missed: resume narrowing from them
                    LOGGER.info("Verification pass found {} changes; resuming worklist", propertiesChanged);
                    // residue diagnosis: WHO changed on a settled state? (adjacency-gap root-causing)
                    Set<Info> residue = singleIterationAnalyzer.summaryChangedInfos();
                    LOGGER.info("Verification-pass residue ({} elements): {}", residue.size(), residue.stream()
                            .map(Info::fullyQualifiedName).sorted().limit(12)
                            .reduce((a, b) -> a + ", " + b).orElse("-"));
                    verifying = false;
                } else if (dirty.isEmpty() || propertiesChanged == 0) {
                    if (incremental) {
                        // incremental: the seeded worklist is dry. What a cold run does next over the whole order --
                        // a verification pass, then cycle breaking at the certification point -- runs over the
                        // SCOPE: the elements this run analysed, the seed and what the worklist pulled in. Those
                        // the worklist never reached keep their values and are not re-touched. Without this, part
                        // of the cold result was never reached (TestWarmAnalysisAfterPartialReparse).
                        List<Info> scope = scopePass(everAnalyzed, analysisOrder);
                        LOGGER.info("Incremental worklist dry after {} iterations; verification pass over the {} "
                                    + "element(s) of this run's scope ({} first visit(s) came back unchanged)",
                                iterations, scope.size(), cameBackUnchanged);
                        dirty = new HashSet<>(scope);
                        verifying = true;
                        nextPassKind = "incremental verification";
                        LOGGER.debug("Run again, properties changed {}", propertiesChanged);
                        continue;
                    }
                    // worklist dry (or a zero-change subset round): do NOT stop yet — run one full pass to
                    // certify (or catch missed dependencies)
                    LOGGER.info("Worklist empty/quiet after {} iterations; running a full verification pass", iterations);
                    dirty = null;
                    verifying = true;
                }
            }
            LOGGER.debug("Run again, properties changed {}", propertiesChanged);
            // TODO any strategy, e.g. after 3 iterations, activate cycle breaking
        }
    }

    /*
     The MODREACH cutover's one exception (see ShadowModificationPass.writeVerdicts): a bodiless method, or its
     parameter, whose computed value an authored contract decides.
     */
    /** The main modification property's value of a MODREACH element, null when undecided or not one. */
    private static Boolean modificationValue(Info info) {
        io.codelaser.maddi.cst.api.analysis.Property property = switch (info) {
            case MethodInfo _ -> PropertyImpl.NON_MODIFYING_METHOD;
            case ParameterInfo _ -> PropertyImpl.UNMODIFIED_PARAMETER;
            case FieldInfo _ -> PropertyImpl.UNMODIFIED_FIELD;
            default -> null;
        };
        if (property == null) return null;
        ValueImpl.BoolImpl v = info.analysis().getOrNull(property, ValueImpl.BoolImpl.class);
        return v == null ? null : v.isTrue();
    }

    private static String roundLogValue(Info info) {
        io.codelaser.maddi.cst.api.analysis.Property property = switch (info) {
            case MethodInfo _ -> PropertyImpl.NON_MODIFYING_METHOD;
            case ParameterInfo _ -> PropertyImpl.UNMODIFIED_PARAMETER;
            case FieldInfo _ -> PropertyImpl.UNMODIFIED_FIELD;
            default -> null;
        };
        if (property == null) return "?";
        Object v = info.analysis().getOrNull(property, ValueImpl.BoolImpl.class);
        return property.key() + "=" + v;
    }

    private static Predicate<Info> contracted(SingleIterationAnalyzer singleIterationAnalyzer) {
        return singleIterationAnalyzer instanceof SingleIterationAnalyzerImpl s
                ? info -> switch (info) {
            // maddi-mod#124: a bodiless equals/hashCode/toString/compareTo is contracted by Object's declaration
            case MethodInfo mi -> mi.isAbstract()
                    && (s.contractResolution().resolve(mi, PropertyImpl.NON_MODIFYING_METHOD).decided()
                        || AbstractMethodAnalyzerImpl.isObjectQueryRedeclaration(mi));
            // a bodiless method's parameter: its contract, or Object's (#124); one of a method with a body: an
            // explicit @NotModified(contract = true) (#125)
            case ParameterInfo pi -> pi.methodInfo().isAbstract()
                    ? s.contractResolution().resolve(pi, PropertyImpl.UNMODIFIED_PARAMETER).decided()
                      || AbstractMethodAnalyzerImpl.isObjectQueryRedeclaration(pi.methodInfo())
                    : io.codelaser.maddi.modification.prepwork.Util.explicitNotModifiedContractOnBody(pi);
            default -> false;
        }
                : _ -> false;
    }

    /*
     The early cutoff's MODREACH round. The prior summaries come from a cold run, whose modification properties
     MODREACH decided after the loop; a seed certified without it compares one regime with another, and moves. So the
     reachability runs over the whole order (the carried link artifacts outside the seed, the fresh ones inside), as a
     cold run's does. A write outside the seed means the change reaches beyond it: the cutoff fails (null). Otherwise
     the writes are the seed's own, frozen as a cold run freezes them, and the seed to re-derive is returned: empty
     when the round wrote nothing, and the comparison can go ahead.
     */
    private static Set<Info> cutoffModReach(SingleIterationAnalyzer singleIterationAnalyzer, List<Info> analysisOrder,
                                            Set<Info> cutoffScope, Set<Info> orderSet, int round,
                                            Configuration configuration) {
        var pass = new ShadowModificationPass(configuration.closedWorld(), configuration.implLessModified());
        var report = pass.go(analysisOrder);
        var counts = pass.writeVerdicts(analysisOrder, report, contracted(singleIterationAnalyzer));
        TolerantWrite.freezeModificationProperties();
        LOGGER.debug("Early cutoff: MODREACH round {}: {}", round, counts.summary());
        Set<Info> rederive = new HashSet<>();
        for (Info c : counts.changed()) {
            Info owner = c instanceof ParameterInfo pi ? pi.methodInfo() : c;
            Info mc = mapToOrderElement(owner, orderSet);
            if (mc == null || !cutoffScope.contains(mc)) {
                LOGGER.info("Early cutoff: MODREACH changed {} outside the seed", c);
                return null;
            }
            rederive.add(mc);
        }
        if (!rederive.isEmpty() && counts.weakened()) {
            clearDerivedFamily(analysisOrder.stream().filter(cutoffScope::contains).toList());
        }
        return rederive;
    }

    // the waves with only the elements of the seed, empty units and waves dropped: a wave stays a barrier
    private static List<List<List<Info>>> restrictWaves(
            List<List<List<Info>>> waves, Set<Info> seed) {
        return waves.stream()
                .map(wave -> wave.stream().map(unit -> unit.stream().filter(seed::contains).toList())
                        .filter(unit -> !unit.isEmpty()).toList())
                .filter(wave -> !wave.isEmpty())
                .toList();
    }

    /*
     #187, seeded analysis: true when the element's dependents need not run. Its values are those it last announced
     (at first, those it held before its clear), or a part of them, the rest still undecided: absent is no value a
     dependent can read differently. Such an element that is incomplete goes into 'settling', to run again itself.
     When it is complete again, it goes into 'completed': the dependents this run analysed meanwhile may have read the
     absence, and run again; the others still hold the values it announced.
     Otherwise its current values are announced, and the caller wakes its dependents. An element without an
     announcement (never cleared in this run) is not quiet.
     */
    private static boolean quiet(Info orderElement, Map<Info, Map<String, String>> announced, Set<Info> settling,
                                 Set<Info> incomplete, Set<Info> completed) {
        Map<String, String> last = orderElement == null ? null : announced.get(orderElement);
        if (last == null) return false;
        Map<String, String> now = ScopedRederivation.snapshot(orderElement);
        if (now.equals(last)) {
            // complete again: a dependent analysed in the meantime may have read the absent values
            if (incomplete.remove(orderElement)) completed.add(orderElement);
            return true;
        }
        if (now.entrySet().stream().allMatch(e -> e.getValue().equals(last.get(e.getKey())))) {
            settling.add(orderElement);
            incomplete.add(orderElement);
            return true;
        }
        incomplete.remove(orderElement);
        announced.put(orderElement, now);
        return false;
    }

    /*
     The scope of an incremental run, in analysis order: every element it analysed (the seed, and every element the
     worklist pulled in, which everAnalyzed collects as the clear-before-recompute fires). A cold run's full passes run
     over this instead.
     */
    private static List<Info> scopePass(Set<Info> everAnalyzed, List<Info> analysisOrder) {
        return analysisOrder.stream().filter(everAnalyzed::contains).toList();
    }

    /**
     * Map an element to its analysis-order element: an anonymous-class or lambda method (and its members)
     * is not itself an order element — walk up through the enclosing methods until one is.
     */
    private static Info mapToOrderElement(Info info, Set<Info> orderSet) {
        Info c = info;
        int guard = 0;
        while (c != null && !orderSet.contains(c) && guard++ < 10) {
            /*
            A MODULE DESCRIPTOR IS NOT AN ORDER ELEMENT, AND ASKING IT FOR ITS TYPE THROWS.
            ModuleInfoImpl.typeInfo() is an UnsupportedOperationException, not a null, so the walk below
            terminated the analysis rather than the loop: every corpus carrying a module-info.java failed
            MODIFICATION_ANALYSIS outright -- measured on timefold, which has ten of them, where it took
            structure.demoteDeclaredTypes and its suggestion half down with it.
            Dropping it is the correct answer and not merely the safe one: a module descriptor declares no
            member, so no value analysis depends on it and nothing downstream can be lost by leaving it out
            of the dirty set.
             */
            if (c instanceof ModuleInfo) return null;
            TypeInfo t =
                    c instanceof TypeInfo ti ? ti : c.typeInfo();
            c = t == null ? null : t.enclosingMethod();
        }
        return c != null && orderSet.contains(c) ? c : null;
    }

    // the callers of a private constructor or method wake the fields whose independence they decide (#288)
    private static void addPrivateCallers(List<Info> analysisOrder, Map<Info, Set<Info>> wakes) {
        if (PrivateCallers.OFF) return;
        Set<Info> orderSet = Set.copyOf(analysisOrder);
        Map<TypeInfo, Set<MethodInfo>> perType = new HashMap<>();
        for (Info info : analysisOrder) {
            if (!(info instanceof FieldInfo fieldInfo) || fieldInfo.isStatic() || !fieldInfo.access().isPrivate()) continue;
            for (MethodInfo caller : perType.computeIfAbsent(fieldInfo.owner(), PrivateCallers::of)) {
                Info element = mapToOrderElement(caller, orderSet);
                if (element != null) wakes.computeIfAbsent(element, _ -> new HashSet<>()).add(fieldInfo);
            }
        }
    }

    /*
     FPDUMP_CULPRIT (with CULPRITS): the cause chain MODREACH recorded for a modified element, its steps as
     'file:line text' separated by ' | ', so that two runs can be compared on why, not only on what.
     */
    // FPDUMP_JUDGED: what the independence of the method and of its parameters is decided on, see LinkToField.judged
    private static String dumpJudged(MethodInfo methodInfo) {
        if (System.getenv("FPDUMP_JUDGED") == null) return "";
        var mlv = methodInfo.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                MethodLinkedVariablesImpl.class);
        if (mlv == null) return "";
        io.codelaser.maddi.modification.common.AnalysisHelper helper = new io.codelaser.maddi.modification.common.AnalysisHelper();
        StringBuilder sb = new StringBuilder(" judged=");
        if (mlv.ofReturnValue() != null) sb.append(LinkToField.judged(mlv.ofReturnValue(), methodInfo, helper));
        for (var ofParameter : mlv.ofParameters()) sb.append(LinkToField.judged(ofParameter, methodInfo, helper));
        return sb.toString();
    }

    private static String dumpCulprit(Info info) {
        if (System.getenv("FPDUMP_CULPRIT") == null) return "";
        var culprit = info.analysis().getOrNull(PropertyImpl.MODIFIED_CULPRIT, ValueImpl.CulpritImpl.class);
        if (culprit == null || culprit.steps().isEmpty()) return "";
        return " culprit=[" + culprit.steps().stream()
                .map(st -> st.uri().substring(st.uri().lastIndexOf('/') + 1) + ':' + st.line() + ' ' + st.text())
                .collect(java.util.stream.Collectors.joining(" | ")) + "]";
    }
}
