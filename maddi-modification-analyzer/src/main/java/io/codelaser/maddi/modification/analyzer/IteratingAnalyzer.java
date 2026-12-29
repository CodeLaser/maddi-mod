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

package io.codelaser.maddi.modification.analyzer;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import io.codelaser.maddi.analysis.api.AnalysisValueFeed;
import io.codelaser.maddi.callgraph.DependencyGraph;
import io.codelaser.maddi.cst.api.analysis.Message;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.graph.G;
import io.codelaser.maddi.modification.link.LinkComputer;

public interface IteratingAnalyzer {

    interface Configuration {
        default LinkComputer.Options linkComputerOptions() {
            return new LinkComputer.Options.Builder()
                    .setRecurse(true)
                    .setTrackObjectCreations(trackObjectCreations())
                    .setNullConstantReturns(nullability())
                    .build();
        }

        int maxIterations();

        /**
         * The number of MODREACH pass / re-derivation rounds ({@link #modificationViaReachability()}); 0 keeps the
         * analyzer's default (env {@code MODREACH_ROUNDS}, 10). A run whose last allowed round still changed a verdict
         * is cut short: see {@link #finishPessimistically()}.
         */
        default int maxReachabilityRounds() {
            return 0;
        }

        /**
         * When the run is cut short by a cap ({@link #maxIterations()}, {@link #maxReachabilityRounds()}), the
         * verdicts of the elements that had not settled, and every verdict still undecided, go to their weak end:
         * modified, dependent, mutable (docs/design/pessimistic-finish.md). A certified run is not touched. Off by
         * default, as the tests' default of one pass is provisional by design; the engine switches it on.
         */
        default boolean finishPessimistically() {
            return false;
        }

        // the alternative is: set all to non-modifying
        boolean stopWhenCycleDetectedAndNoImprovements();

        boolean trackObjectCreations();

        /**
         * PLAN-modification-reachability §14 P2.3: after the fixpoint terminates, run the one-shot
         * modification reachability pass as the single authoritative writer of NON_MODIFYING_METHOD /
         * UNMODIFIED_PARAMETER / UNMODIFIED_FIELD — downgrading every frozen optimistic TRUE the
         * reachability evidence contradicts and deciding undecided nodes (TRUE only where the node's
         * entire in-edge frontier was constructible, §10.1). The three properties are frozen against
         * later writers from that point on (single-writer discipline). Requires
         * {@link #trackObjectCreations()} (E1 edges read LINKED_VARIABLES_ARGUMENTS). Default off.
         */
        default boolean modificationViaReachability() {
            return false;
        }

        CycleBreakingStrategy cycleBreakingStrategy();

        /** When true (the default), verify user-written contracts against computed values after the fixed
         *  point, emitting explanatory findings; see {@link GuardAnalyzer}. */
        boolean guardContracts();

        /**
         * When true, emit advisory WARN findings for types that narrowly miss a property — e.g. a type that
         * would satisfy {@code @Container} but for a single modifying parameter. The mirror image of the guard:
         * no contract is written, the computed property is decided FALSE, but one culprit away from holding.
         * Off by default (opt-in for refactoring surveys), so ordinary runs are unaffected. See
         * {@link GuardAnalyzer} and {@link #nearMissPolicy()}.
         */
        default boolean warnNearMisses() {
            return false;
        }

        /** Thresholds gating {@link #warnNearMisses()}; only consulted when that is true. */
        default NearMissPolicy nearMissPolicy() {
            return NearMissPolicy.STRICT;
        }

        /**
         * When true, a failure (exception, assertion, stack overflow) while analyzing one {@code Info} is recorded
         * as an ERROR finding — category {@code analyzer-crash} / {@code link-crash} — and analysis continues with
         * the remaining {@code Info}s, instead of aborting the whole run. The offending {@code Info} is not retried
         * in later iterations. Default false, so tests and direct callers keep their fail-fast behaviour; the
         * production runners and the real-code survey turn it on. Mirrors {@code PrepAnalyzer.Options.faultTolerant}.
         */
        boolean faultTolerant();

        /**
         * When true, evict the regenerable statement-level {@code VariableData} of each method once a
         * pass has consumed it: the method's last-statement VD is replaced with a back-reference-free
         * snapshot and the intermediate statements' VD is dropped, so the O(statements×variables)
         * container chain becomes collectible — bounding the standing heap on a single unsplittable
         * giant SCC (the 3M-line target). A method re-entering the worklist has its VD regenerated from
         * the body before re-linking. Off by default: consumers that read intermediate statements' VD
         * after analysis would see it gone (see {@code DESIGN-vardata-flatten.md}); not compatible with
         * {@link #modificationViaReachability()} (the shadow pass reads all statements).
         */
        default boolean flattenVariableData() {
            return false;
        }

        /**
         * Prepare the link artifacts the nullability pass reads (docs/design/nullability.md, M3): a returned null
         * stays in the method summary ({@code LinkComputer.Options.nullConstantReturns}) and every call site
         * records its argument links ({@link #trackObjectCreations()}). Off by default: the first changes
         * METHOD_LINKS.
         */
        default boolean nullability() {
            return false;
        }

        /**
         * With {@link #nullability()}: the analysed code has callers the analysis does not see (a library), so a
         * parameter callable from outside is not non-null merely because no analysed call passes null to it
         * ({@code World.OPEN}). Off: the analysed calls are all the calls (an application).
         */
        default boolean nullabilityOpenWorld() {
            return false;
        }

        /**
         * After the fixpoint (and after nullability), run the ownership pass once over the converged link facts
         * (maddi-mod docs/roadmap/ownership.md): it writes {@code FRESH_METHOD} and changes no other property. Needs
         * {@link #trackObjectCreations()}, whose creation markers are its evidence. Off by default.
         */
        default boolean ownership() {
            return false;
        }

        /**
         * The ownership pass's world (stage 5, transfer): closed when the analysed sources are an application, whose
         * public methods and constructors are called only from those sources, so that their call sites are all known.
         * Open (the default) for a library: only private callees transfer (a package is not closed: anyone can add a class to it).
         */
        default boolean ownershipClosedWorld() {
            return false;
        }

        /**
         * The world of the modification analysis (CodeLaser/maddi-mod#168): closed when the analysed sources are an
         * application, so that an abstract method no analysed class implements never runs and modifies nothing. Open
         * (the default) for a library, where such a method is modifying, as the book's §030 has it. The same switch
         * as {@link #ownershipClosedWorld()}: one world per run.
         */
        default boolean closedWorld() {
            return ownershipClosedWorld();
        }

        /**
         * CodeLaser/maddi-mod#168: in an open world ({@link #closedWorld()} off), a source abstract method no analysed
         * class implements is modifying, unless no implementation can be added (a sealed or effectively private type).
         * On by default; the builder takes the environment's {@code NOIMPLLESSMODIFIED} to turn it off.
         */
        default boolean implLessModified() {
            return true;
        }

        /**
         * The wall-clock budget of one {@link #analyze} call; {@code null} (the default) is unlimited. When the run
         * outlives it, the analyzer throws {@link AnalysisBudgetExceededException} naming the pass and the element
         * count it reached. Checked before every element of every pass, not at pass boundaries only, because a pass
         * can be the whole problem: the OpenSearch {@code G43} run spent 1 h 40 min in its first pass, where
         * {@link #maxIterations()} can never fire.
         */
        default Duration maxDuration() {
            return null;
        }
    }

    /**
     * Thresholds gating container near-miss warnings ({@link Configuration#warnNearMisses()}). A type is a
     * container near-miss only when it has at least {@code minParameterSlots} parameter slots (one per parameter
     * of a non-private constructor/method), at most {@code maxBlockingSlots} of them are modified, and — for a
     * blocking slot on an <em>abstract</em> method — the modification is attributable to between 1 and
     * {@code maxBlockingImplementations} implementations out of at least {@code minImplementations}. For the
     * type-level {@code @Immutable}/{@code @Independent} near-misses, the surface is the field count (at least
     * {@code minFields}) and {@code maxBlockingSlots} caps the blocking fields. The absolute caps plus the surface
     * floors keep this to the compelling "one culprit" cases; see the design note in {@code docs/design/guard-mode-analysis.md}.
     */
    record NearMissPolicy(int minParameterSlots, int maxBlockingSlots, int minImplementations,
                          int maxBlockingImplementations, int minFields) {
        /** The strict defaults: a single blocking member, on a surface of at least 7 parameter slots / 3 fields,
         *  attributable to a single implementation out of at least 3. */
        public static final NearMissPolicy STRICT = new NearMissPolicy(7, 1, 3, 1, 3);
    }

    /**
     * The analysis in the given order, without a dependency graph. As many passes as the configuration's
     * {@code maxIterations}, which defaults to one: a single pass gives provisional verdicts
     * ({@code IteratingAnalyzerImpl.ConfigurationBuilder}).
     */
    void analyze(List<Info> analysisOrder);

    /**
     * Register a streaming consumer of established analysis values (see {@link AnalysisValueFeed}).
     * Optional; call before {@link #analyze}. Default: no-op for implementations without streaming.
     */
    default void setValueFeed(AnalysisValueFeed feed) {
        // no-op
    }

    /**
     * Like {@link #analyze(List)}, additionally providing the dependency graph (edge from X to Y = X depends
     * on Y, as built by ComputeCallGraph). Worklist narrowing (default ON; opt out with NOWORKLIST=1) then makes iterations 2+ only re-analyze elements
     * that changed in the previous iteration plus their dependents (reverse edges) — the worklist narrowing.
     */
    default void analyze(List<Info> analysisOrder, G<Info> dependencyGraph) {
        analyze(analysisOrder, dependencyGraph, null);
    }

    /**
     * The early cutoff of the next seeded {@link #analyze}: the previous generation's summaries of the seed's
     * elements, by element; see {@code IteratingAnalyzerImpl.setPriorSummaries}. Default: ignored.
     */
    default void setPriorSummaries(Map<Info, String> priorSummaries) {
        // no-op
    }

    /**
     * Incremental entry point for the early-cutoff skip (docs/design/analysis-rewiring.md). When {@code initialDirty} is
     * non-null, iteration 1 analyses only those elements (instead of the whole order), the worklist propagates from
     * them through the dependency graph on summary change, and — crucially — the run <em>stops when the worklist is
     * dry</em>, with no full verification/cycle-breaking pass (which would re-touch the carried, untouched elements
     * and defeat the skip). Elements the worklist never reaches keep whatever analysis they already hold (their
     * carried values). {@code null} ⇒ the normal full analysis.
     */
    default void analyze(List<Info> analysisOrder, G<Info> dependencyGraph,
                         Set<Info> initialDirty) {
        analyze(analysisOrder, dependencyGraph, initialDirty, null);
    }

    /**
     * As {@link #analyze(List, io.codelaser.maddi.graph.G, java.util.Set)}, with a clear-before-recompute hook.
     * In incremental mode the worklist discovers the dirty frontier dynamically: a <em>carried</em> type is pulled in
     * only when a dependency's summary changes. Before such a type is re-analysed, its carried cross-type-derived
     * values must be cleared, or the monotonic overwrite guard rejects a value the fresh analysis <em>lowers</em>
     * (unlike a normal run, where iteration 1 computes the value from nothing and later iterations only refine it
     * upward). {@code beforeFirstRecompute} is invoked once per element, the first time it is about to be analysed
     * <em>after</em> the seed round (the seed is fresh, never carried, so it is skipped). The driver's callback clears
     * the {@code CROSS_TYPE_DERIVED} tier of a carried element (and drops it from its carried set). {@code null} ⇒ no
     * hook. Only consulted when {@code initialDirty != null}.
     */
    default void analyze(List<Info> analysisOrder, G<Info> dependencyGraph,
                         Set<Info> initialDirty, Consumer<Info> beforeFirstRecompute) {
        analyze(analysisOrder, DependencyGraph.of(dependencyGraph), initialDirty, beforeFirstRecompute);
    }

    /**
     * As {@link #analyze(List, io.codelaser.maddi.graph.G, java.util.Set, java.util.function.Consumer)}, on any
     * implementation of the graph (CodeLaser/maddi-mod#338); null for an analysis without one. The other methods with
     * a graph end up here.
     */
    void analyze(List<Info> analysisOrder, DependencyGraph dependencyGraph,
                 Set<Info> initialDirty, Consumer<Info> beforeFirstRecompute);

    /** Findings (warnings/errors about the analyzed code) collected across all iterations; empty before analyze(). */
    List<Message> messages();

    /**
     * After a seeded {@link #analyze(List, io.codelaser.maddi.graph.G, java.util.Set, java.util.function.Consumer)}:
     * the elements it analysed, the seed and whatever the worklist pulled in; {@link #messages()} are about these
     * only. Null after a cold analysis.
     */
    default Set<Info> lastScope() {
        return null;
    }
}
