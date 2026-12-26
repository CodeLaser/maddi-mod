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

import static io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.METHOD_LINKS;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.Objects;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.ObjIntConsumer;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.codelaser.maddi.cst.api.analysis.Message;
import io.codelaser.maddi.cst.api.analysis.PropertyValueMap;
import io.codelaser.maddi.cst.api.element.Element;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.InfoOrder;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.statement.Statement;
import io.codelaser.maddi.cst.impl.analysis.AnalysisAccessRecorder;
import io.codelaser.maddi.cst.impl.analysis.ConsumptionEdgeRecorder;
import io.codelaser.maddi.cst.impl.analysis.MessageImpl;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.inspection.api.integration.JavaInspector;
import io.codelaser.maddi.modification.analyzer.*;
import io.codelaser.maddi.modification.common.defaults.ShallowTypeAnalyzer;
import io.codelaser.maddi.modification.common.util.TolerantWrite;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.LinkComputerImpl;
import io.codelaser.maddi.modification.link.impl.ReceiverLevel;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.variable.Link;
import io.codelaser.maddi.modification.prepwork.variable.Links;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;
import io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl;
import io.codelaser.maddi.modification.prepwork.variable.VariableData;
import io.codelaser.maddi.modification.prepwork.variable.VariableInfo;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;

public class SingleIterationAnalyzerImpl implements SingleIterationAnalyzer, ModAnalyzerForTesting {
    private static final Logger LOGGER = LoggerFactory.getLogger(SingleIterationAnalyzerImpl.class);

    private final LinkComputer linkComputer;
    private final FieldAnalyzer fieldAnalyzer;
    private final TypeModIndyAnalyzer typeModIndyAnalyzer;

    /** The ownership round's feed (docs/roadmap/ownership.md): read by the independence of fields and parameters. */
    void setOwnershipFeed(io.codelaser.maddi.modification.analyzer.ownership.OwnershipFeed ownershipFeed) {
        ((FieldAnalyzerImpl) fieldAnalyzer).setOwnershipFeed(ownershipFeed);
        ((TypeModIndyAnalyzerImpl) typeModIndyAnalyzer).setOwnershipFeed(ownershipFeed);
    }

    /** CodeLaser/maddi-mod#158: see LinkComputer.setCallCycles */
    void setCallCycles(Map<MethodInfo, Integer> cycleOf) {
        linkComputer.setCallCycles(cycleOf);
        this.callCycles = Map.copyOf(cycleOf);
    }

    private Map<MethodInfo, Integer> callCycles = Map.of();

    /*
     CodeLaser/maddi-mod#195, gate CYCLERESTART (experiment). A call cycle can have more than one self-consistent set
     of summaries: guava's TypeResolver.resolveType/resolveTypes/resolveWildcardType/... certified with
     'resolveTypes∋?oc:154-12' in one pass order and 'resolveTypes∋oc:154-12' in another, each written once and
     reproduced unchanged by every later pass (MLTRACE: no rewrite in either). Which one is reached depends on which
     member stood in shallow for which while the cycle was first computed: the order of the parallel passes. At the
     certification point the cycle's summaries are cleared and recomputed here from that common start: on one
     thread, members in name order, rounds until no member changes (bounded). The passes that follow then start
     from a fixpoint that does not depend on the order before.
     */
    // default since 12-19: CYCLERESTART=seidel (with CYCLEORDER and CYCLEFREEZE=all, Guava is identical in every pass
    // order); CYCLERESTART=off: no restart, CYCLERESTART=1: the name-order restart below
    private static final String CYCLE_RESTART_MODE = System.getenv("CYCLERESTART") == null ? "seidel"
            : System.getenv("CYCLERESTART");
    static final boolean CYCLE_RESTART = !"off".equals(CYCLE_RESTART_MODE);
    /*
     CYCLERESTART=jacobi: the restart above still lets one member stand in shallow for itself, deep inside its own
     first computation (the first in name order), and lands on the weaker fixpoint. Here every member starts from its
     own shallow summary, and each round computes every member from the values of the round before, writing them all
     after the round: no nested computation of a member, and no member treated differently from the others. The
     result is a function of the cycle, not of any order.
     */
    static final boolean CYCLE_RESTART_JACOBI = "jacobi".equals(CYCLE_RESTART_MODE)
                                                || "seidel".equals(CYCLE_RESTART_MODE);
    // CYCLERESTART=seidel: the same start, but within a round the members are computed in name order and each one's
    // value is seen by the members after it (Gauss-Seidel); still one thread, still no nested computation
    static final boolean CYCLE_RESTART_SEIDEL = "seidel".equals(CYCLE_RESTART_MODE);
    private static final int CYCLE_RESTART_ROUNDS = CYCLE_RESTART_JACOBI ? 24 : 8;
    /*
     #195, CYCLEFREEZE (with CYCLERESTART): the members of a cycle the restart settled keep the restart's value; the
     ordinary passes after it do not recompute their links. Those passes recompute a member with the shallow stand-in
     for whichever member is in progress on the same thread, which made the result depend on the pass order (the
     restart itself is identical in every order). CYCLEFREEZE=all freezes the unsettled cycles too, at their last
     round.
     */
    // default since 12-19: all; CYCLEFREEZE=off: no freeze
    private static final String CYCLE_FREEZE = System.getenv("CYCLEFREEZE") == null ? "all"
            : "off".equals(System.getenv("CYCLEFREEZE")) ? null : System.getenv("CYCLEFREEZE");
    private final Set<MethodInfo> frozenByRestart = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /*
     #195, CYCLEORDER (with CYCLERESTART=seidel|jacobi): the restart walks every strongly connected component of the
     call graph callees first, from the first call cycle on: a component that is a cycle, or calls one recomputed
     here, is recomputed — a single method once, a cycle in rounds. Without it the cycles restart in name order, and
     a cycle reads the summaries of the methods between it and the cycles it depends on as the passes before the
     restart left them (TypeToken.getSubtype's cycle read resolveTypeArgsForSubclass, computed on the TypeResolver
     cycle's values before its restart).
     */
    // default since 12-19; gate NOCYCLEORDER: the cycles restart in name order
    static final boolean CYCLE_ORDER = System.getenv("NOCYCLEORDER") == null;
    private CallCycles.Order callOrder;

    void setCallOrder(CallCycles.Order order) {
        this.callOrder = order;
    }

    /** @return the number of methods whose summary was recomputed */
    int restartCallCycles() {
        // #285: which methods go straight to their shallow summary may not depend on the passes before the restart
        linkComputer.forgetTrips();
        restarted = true;
        if (CYCLE_ORDER && CYCLE_RESTART_JACOBI && callOrder != null) return restartInCallOrder();
        Map<Integer, List<MethodInfo>> byCycle = new java.util.TreeMap<>();
        callCycles.forEach((m, c) -> byCycle.computeIfAbsent(c, _ -> new java.util.ArrayList<>()).add(m));
        List<List<MethodInfo>> cycles = byCycle.values().stream()
                .map(ms -> ms.stream().filter(m -> !linkComputer.settledShallow(m))
                        .sorted(InfoOrder.INSTANCE).toList())
                .filter(ms -> !ms.isEmpty())
                .sorted(java.util.Comparator.comparing(List::getFirst, InfoOrder.INSTANCE))
                .toList();
        int recomputed = 0;
        int unsettled = 0;
        for (List<MethodInfo> members : cycles) {
            for (MethodInfo m : members) {
                m.analysis().removeIf(p -> p == METHOD_LINKS);
                linkRecordings.remove(m);
                summaryHistory.remove(m);
            }
            if (CYCLE_RESTART_JACOBI) {
                RestartOutcome o = jacobiSettles(members, null, 1);
                jacobiRoundCounts.merge(o.settled() ? o.rounds() : -1, 1, Integer::sum);
                jacobiHash = 31 * jacobiHash + o.hash();
                if (!o.settled()) unsettled++;
                if (CYCLE_FREEZE != null && (o.settled() || "all".equals(CYCLE_FREEZE))) frozenByRestart.addAll(members);
                recomputed += members.size() * o.rounds();
                continue;
            }
            boolean changed = true;
            for (int round = 0; changed && round < CYCLE_RESTART_ROUNDS; round++) {
                changed = false;
                for (MethodInfo m : members) {
                    MethodLinkedVariables mlv = restartMethod(m);
                    recomputed++;
                    if (TolerantWrite.setLatestWins(m.analysis(), METHOD_LINKS, mlv, m)) changed = true;
                    changedInfos.add(m);
                    summaryChangedInfos.add(m);
                }
            }
            if (changed) unsettled++;
        }
        if (CYCLE_RESTART_JACOBI) {
            LOGGER.info("CYCLERESTART jacobi: rounds per cycle {}, summaries hash {}", jacobiRoundCounts, jacobiHash);
        }
        LOGGER.info("CYCLERESTART: {} call cycle(s), {} summary computation(s), {} cycle(s) not settled in {} rounds",
                cycles.size(), recomputed, unsettled, CYCLE_RESTART_ROUNDS);
        return recomputed;
    }
    /*
     The restart in call order runs in waves: a component's wave is one more than the highest wave of the restarted
     components it calls, so the components of one wave read nothing another one of them writes, and a wave runs in
     parallel (PARALLEL_THREADS) with a barrier before the next. The values are those of the sequential walk; the
     counts and the summaries hash are combined in component order. Opt-out SEQRESTART: one thread, component order.
     */
    private static final boolean SEQ_RESTART = Gate.isSet("SEQRESTART");

    private record RestartItem(int index, List<MethodInfo> members, boolean cycle) {
    }

    private record RestartOutcome(int rounds, boolean settled, long hash) {
    }

    private int restartInCallOrder() {
        Set<MethodInfo> affected = new HashSet<>();
        Map<MethodInfo, Integer> waveOf = new HashMap<>();
        List<List<RestartItem>> waves = new ArrayList<>();
        int index = 0;
        for (List<MethodInfo> component : callOrder.components()) {
            boolean cycle = component.size() > 1;
            List<MethodInfo> members = component.stream().filter(m -> !linkComputer.settledShallow(m))
                    .filter(m -> m.analysis().haveAnalyzedValueFor(METHOD_LINKS) || cycle)
                    .sorted(InfoOrder.INSTANCE).toList();
            if (members.isEmpty()) continue;
            int wave = -1;
            for (MethodInfo m : members) {
                for (MethodInfo callee : callOrder.calls().getOrDefault(m, Set.of())) {
                    if (affected.contains(callee) && !members.contains(callee)) {
                        wave = Math.max(wave, waveOf.get(callee));
                    }
                }
            }
            boolean callsAffected = wave >= 0;
            if (!cycle && !callsAffected) continue;
            int myWave = SEQ_RESTART ? index : wave + 1;
            while (waves.size() <= myWave) waves.add(new ArrayList<>());
            waves.get(myWave).add(new RestartItem(index++, members, cycle));
            for (MethodInfo m : members) waveOf.put(m, myWave);
            affected.addAll(members);
        }
        long t0 = System.nanoTime();
        RestartOutcome[] outcomes = new RestartOutcome[index];
        int threads = SEQ_RESTART ? 1 : PARALLEL_THREADS;
        linkComputer.setLockComputeDisabled(true);
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (List<RestartItem> wave : waves) {
                if (wave.isEmpty()) continue;
                List<Future<?>> futures = new ArrayList<>(wave.size());
                for (RestartItem item : wave) {
                    futures.add(pool.submit(() -> {
                        outcomes[item.index()] = restartItem(item, sequentialCycleRounds || threads == 1 ? null : pool, threads);
                    }));
                }
                joinAll(futures);
            }
        } finally {
            linkComputer.setLockComputeDisabled(false);
        }
        int recomputed = 0;
        int unsettled = 0;
        int cycles = 0;
        int singles = 0;
        for (List<RestartItem> wave : waves) {
            for (RestartItem item : wave) {
                RestartOutcome o = outcomes[item.index()];
                if (item.cycle()) {
                    cycles++;
                    recomputed += item.members().size() * o.rounds();
                    if (!o.settled()) unsettled++;
                    jacobiRoundCounts.merge(o.settled() ? o.rounds() : -1, 1, Integer::sum);
                } else {
                    singles++;
                    recomputed++;
                }
            }
        }
        // the hash of the cycles' summaries, in component order, as the sequential walk combined it
        boolean[] isCycle = new boolean[index];
        waves.forEach(w -> w.forEach(item -> isCycle[item.index()] = item.cycle()));
        for (int i = 0; i < index; i++) {
            if (isCycle[i]) jacobiHash = 31 * jacobiHash + outcomes[i].hash();
        }
        LOGGER.info("CYCLERESTART jacobi: rounds per cycle {}, summaries hash {}", jacobiRoundCounts, jacobiHash);
        LOGGER.info("CYCLERESTART in call order: {} call cycle(s), {} single method(s) between them, {} summary "
                    + "computation(s), {} cycle(s) not settled in {} rounds; {} wave(s) on {} thread(s), {} ms", cycles,
                singles, recomputed, unsettled, CYCLE_RESTART_ROUNDS, waves.stream().filter(w -> !w.isEmpty()).count(),
                threads, (System.nanoTime() - t0) / 1_000_000);
        return recomputed;
    }

    private RestartOutcome restartItem(RestartItem item, ExecutorService pool, int threads) {
        List<MethodInfo> members = item.members();
        if (item.cycle()) {
            for (MethodInfo m : members) {
                m.analysis().removeIf(p -> p == METHOD_LINKS);
                linkRecordings.remove(m);
                summaryHistory.remove(m);
            }
            RestartOutcome o = jacobiSettles(members, pool, threads);
            if (CYCLE_FREEZE != null && (o.settled() || "all".equals(CYCLE_FREEZE))) frozenByRestart.addAll(members);
            return o;
        }
        MethodInfo m = members.getFirst();
        if (faultTolerant && failed.contains(m)) return new RestartOutcome(1, true, 0); // as in a pass: left alone
        replaceSummary(m, restartMethod(m));
        linkRecordings.remove(m);
        changedInfos.add(m);
        summaryChangedInfos.add(m);
        return new RestartOutcome(1, true, 0);
    }

    private long jacobiHash;
    private final Map<Integer, Integer> jacobiRoundCounts = new java.util.TreeMap<>();

    // CYCLETRACE=<fqn substring>: print the Jacobi rounds of the cycles with a matching member
    private static final String CYCLE_TRACE = System.getenv("CYCLETRACE");

    /*
     A round's value replaces the one before outright: through TolerantWrite, a summary whose modified set grows is
     refused (MethodLinkedVariablesImpl.overwriteAllowed), so the shallow start, which modifies nothing, kept every
     member that modifies something at its shallow links, round after round.
     */
    private static void replaceSummary(MethodInfo m, MethodLinkedVariables value) {
        m.analysis().removeIf(p -> p == METHOD_LINKS);
        TolerantWrite.setAllowControlledOverwrite(m.analysis(), METHOD_LINKS, value, m);
    }

    /*
     A method's summary in the restart, with the fault tolerance of a pass (analyzeInfo): a method that fails is
     reported and keeps its shallow summary, also in the rounds that follow. One failing method in a call cycle ended
     the whole analysis: trino, after 50 minutes.
     */
    private MethodLinkedVariables restartMethod(MethodInfo m) {
        if (faultTolerant && failed.contains(m)) return linkComputer.doMethodShallow(m);
        try {
            freshAttempt(m);
            return linkComputer.doMethod(m);
        } catch (RuntimeException | AssertionError | StackOverflowError e) {
            LOGGER.error("Caught exception restarting {}", m, e);
            if (!faultTolerant) throw e;
            markFailed(m, e);
            return linkComputer.doMethodShallow(m);
        }
    }

    /*
     #210: DEGRADED_ANALYSIS_METHOD tells the readers that the method's per-call data is missing. The link computer sets
     it when a computation hits the work ceiling, and nothing took it away: a method that hit the ceiling once, in a
     pass before the restart, stayed pessimistic for good, although a later computation completed (trino: 8 to 17
     methods). From the restart on (which forgets the trips too), the mark goes before a computation, and the
     computation sets it again when it has to stop. Not for a method that was marked before the first pass: prepwork
     could not finish its type. Opt-out: KEEPDEGRADED.
     */
    private static final boolean KEEP_DEGRADED = Gate.isSet("KEEPDEGRADED");
    private volatile boolean restarted;
    private final Set<MethodInfo> markedBeforeFirstPass = ConcurrentHashMap.newKeySet();

    private void freshAttempt(MethodInfo m) {
        if (KEEP_DEGRADED || !restarted || failed.contains(m) || markedBeforeFirstPass.contains(m)) return;
        if (isDegraded(m)) m.analysis().removeIf(p -> p == PropertyImpl.DEGRADED_ANALYSIS_METHOD);
    }

    private static boolean isDegraded(MethodInfo m) {
        return m.analysis().getOrDefault(PropertyImpl.DEGRADED_ANALYSIS_METHOD, ValueImpl.BoolImpl.FALSE).isTrue();
    }

    private void markFailed(Info info, Throwable e) {
        failed.add(info);
        // degradation marker (task #36): consumers relying on per-call data must go pessimistic here
        if (info instanceof MethodInfo mi) {
            // atomically: a linker thread may be marking it at the same time
            mi.analysis().getOrCreate(PropertyImpl.DEGRADED_ANALYSIS_METHOD, () -> ValueImpl.BoolImpl.TRUE);
        }
        messages.add(crashFinding(info, e));
    }

    /*
     One Jacobi round: every member's next summary, read from the summaries of the round before, which stay in place
     until all are computed. So the members run in parallel, the slowest of the round before first, with the values of
     the sequential round. The calling thread is one of the pool's own: it computes members itself, and waits only for
     those another thread has already started, never for one still in the queue. Opt-out SEQCYCLEROUNDS.
     */
    static boolean sequentialCycleRounds = Gate.isSet("SEQCYCLEROUNDS"); // package, not final: TestCycleRestartParallel

    private List<MethodLinkedVariables> jacobiRound(List<MethodInfo> members, long[] nanos, ExecutorService pool,
                                                    int threads) {
        int n = members.size();
        if (pool == null || n == 1) return new ArrayList<>(members.stream().map(this::restartMethod).toList());
        Integer[] order = new Integer[n];
        Arrays.setAll(order, i -> i);
        Arrays.sort(order, java.util.Comparator.comparingLong((Integer i) -> -nanos[i])); // stable
        List<java.util.concurrent.FutureTask<MethodLinkedVariables>> tasks = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            int index = i;
            tasks.add(new java.util.concurrent.FutureTask<>(() -> {
                long t = System.nanoTime();
                try {
                    return restartMethod(members.get(index));
                } finally {
                    nanos[index] = System.nanoTime() - t;
                }
            }));
        }
        AtomicInteger claim = new AtomicInteger();
        Runnable work = () -> {
            for (int k = claim.getAndIncrement(); k < n; k = claim.getAndIncrement()) tasks.get(order[k]).run();
        };
        for (int helper = 1; helper < Math.min(threads, n); helper++) pool.submit(work);
        work.run();
        joinAll(new ArrayList<>(tasks));
        List<MethodLinkedVariables> result = new ArrayList<>(n);
        for (var task : tasks) result.add(task.resultNow());
        return result;
    }

    private RestartOutcome jacobiSettles(List<MethodInfo> members, ExecutorService pool, int threads) {
        boolean trace = CYCLE_TRACE != null && members.stream().anyMatch(m -> m.fullyQualifiedName().contains(CYCLE_TRACE));
        if (trace) System.out.println("CYCLETRACE cycle " + members.size() + " " + members);
        for (MethodInfo m : members) {
            MethodLinkedVariables shallow = linkComputer.doMethodShallow(m);
            if (trace) System.out.println("CYCLETRACE r0 " + m.fullyQualifiedName() + " " + shallow);
            replaceSummary(m, shallow);
        }
        int jacobiRounds = 0;
        long[] nanos = new long[members.size()];
        boolean changed = true;
        while (changed && jacobiRounds < CYCLE_RESTART_ROUNDS) {
            jacobiRounds++;
            List<MethodLinkedVariables> next = CYCLE_RESTART_SEIDEL ? null
                    : jacobiRound(members, nanos, pool, threads);
            changed = false;
            for (int i = 0; i < members.size(); i++) {
                MethodInfo m = members.get(i);
                if (CYCLE_RESTART_SEIDEL) {
                    if (next == null) next = new java.util.ArrayList<>();
                    next.add(restartMethod(m));
                }
                MethodLinkedVariables before = m.analysis().getOrNull(METHOD_LINKS, MethodLinkedVariablesImpl.class);
                boolean same = before != null && before.sameContent(next.get(i));
                if (trace && !same) {
                    System.out.println("CYCLETRACE r" + jacobiRounds + " " + m.fullyQualifiedName() + " equals="
                                       + (before != null && before.equals(next.get(i))) + " " + next.get(i));
                    if (before != null) System.out.println("CYCLETRACE was " + m.fullyQualifiedName() + " " + before);
                }
                if (!same) {
                    replaceSummary(m, next.get(i));
                    changed = true;
                }
                changedInfos.add(m);
                summaryChangedInfos.add(m);
            }
        }
        if (changed) LOGGER.info("CYCLERESTART not settled: {} members, {}", members.size(), members.getFirst().fullyQualifiedName());
        long h = 0;
        for (MethodInfo m : members) {
            h = 31 * h + String.valueOf(m.analysis().getOrNull(METHOD_LINKS, MethodLinkedVariablesImpl.class)).hashCode();
        }
        return new RestartOutcome(jacobiRounds, !changed, h);
    }

    private final TypeImmutableAnalyzer typeImmutableAnalyzer;
    private final TypeIndependentAnalyzer typeIndependentAnalyzer;
    private final ShallowTypeAnalyzer shallowTypeAnalyzer;
    private final TypeContainerAnalyzer typeContainerAnalyzer;
    private final TypeEventualAnalyzer typeEventualAnalyzer;
    private final StaticSideEffectAnalyzerImpl staticSideEffectAnalyzer;
    private final ExternalEffectsAnalyzerImpl externalEffectsAnalyzer;
    private final SourceContractMaterializer sourceContractMaterializer;
    private final ContractResolution contractResolution;
    private final DynamicImmutabilityInference dynamicImmutabilityInference;
    private final AbstractMethodAnalyzer abstractMethodAnalyzer;
    // EXPERIMENTAL greatest-fixpoint oracle (EVENTUALCLUSTER), exposed so IteratingAnalyzerImpl's post-convergence
    // contraction phase can read the assumption ledger it accumulated
    private final EventualCluster eventualCluster;
    private final AtomicInteger propertiesChanged;
    private final List<Message> messages;
    private final boolean faultTolerant;
    private final Set<Info> failed = ConcurrentHashMap.newKeySet();
    // VariableData flatten-snapshot (Configuration.flattenVariableData; DESIGN-vardata-flatten.md):
    // runtime rebuilds a method's VD via prepwork on regeneration; the set tracks methods whose
    // intermediate-statement VD has been dropped, so a re-link regenerates it first.
    private final Runtime runtime;
    private final boolean flattenVariableData;
    private final Set<MethodInfo> flattenedMethods = ConcurrentHashMap.newKeySet();

    // Parallel per-element loop: iterations 2+ on a fixed pool, iteration 1 via call-graph strata waves.
    // DEFAULT ON since the 3-corpus proof (2026-07-17: certified + verdict-exact at 8 threads): min(8,
    // cores-2) threads. Override with PARALLEL=<n>; PARALLEL=1 = sequential. Small runs (the suites) stay
    // sequential via MIN_ELEMENTS_FOR_PARALLEL — no pool overhead, no order sensitivity in pinned counts.
    static final int PARALLEL_THREADS = parallelThreads(); // package: IteratingAnalyzerImpl gates wave computation
    // MINPARALLEL=<n> lowers it, to run a small test's passes in parallel (a reproducer of an order-dependent result)
    static final int MIN_ELEMENTS_FOR_PARALLEL = Gate.get("MINPARALLEL") == null ? 256
            : Integer.parseInt(Gate.get("MINPARALLEL"));
    // EXPERIMENT (#82, #91): once cycle breaking is active, run every pass sequentially. Cycle breaking decides
    // the still-undecided (an independence, an immutability) at the moment an element is reached; in a parallel
    // pass that moment depends on thread timing, and so does the verdict (guava, 8 threads: 6-10 FPDUMP lines
    // differ between runs, 0 sequentially). Opt-in while measuring.
    static final boolean SEQUENTIAL_CYCLE_BREAKING = Gate.isSet("SEQCYCLEBREAKING");
    // DIAGNOSTIC (#158): SEQLATERPASSES runs every pass after the first sequentially; the first keeps its waves.
    // guava, 3 JVMs: identical verdict and link dumps with it (22 min a run), 3 different ones without (6 min).
    static final boolean SEQUENTIAL_LATER_PASSES = Gate.isSet("SEQLATERPASSES");
    // CBSWEEP (#82): the deterministic alternative to SEQCYCLEBREAKING that keeps the loop parallel; see goInternal.
    // The default since it measured identical outputs on the oracles and corpora, and converges jenkins; NOCBSWEEP
    // turns it off.
    static final boolean CYCLE_BREAKING_SWEEP = !Gate.isSet("NOCBSWEEP");

    // LINKCHURN=<pass>: from that pass of an analysis on, every method whose summary write changed it (#23)
    // LINKCHURNFULL=<fqn substring>: with LINKCHURN, the whole value written, for the methods that match
    private static final String LINK_CHURN_FULL = Gate.get("LINKCHURNFULL");
    private static final int LINK_CHURN = Gate.get("LINKCHURN") == null ? 0 : Integer.parseInt(Gate.get("LINKCHURN"));
    private final AtomicInteger churnPass = new AtomicInteger();
    private static final int MAX_SWEEP_ROUNDS = 25;

    // DIAGNOSTIC (#91): PARSHUFFLE=<seed> submits each parallel pass's elements (and each first-iteration wave's
    // units) in a seeded random order. The order is arbitrary under PARALLEL anyway; this moves the thread timing
    // on purpose, to expose verdicts that depend on it without needing machine load.
    private static final Long PARALLEL_SHUFFLE_SEED = parseShuffleSeed();

    private static Long parseShuffleSeed() {
        String s = System.getenv("PARSHUFFLE");
        if (s == null || s.isBlank()) return null;
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return (long) s.trim().hashCode();
        }
    }

    private int shufflePass;

    private <T> List<T> submissionOrder(List<T> list) {
        if (PARALLEL_SHUFFLE_SEED == null) return list;
        List<T> copy = new ArrayList<>(list);
        Collections.shuffle(copy, new Random(PARALLEL_SHUFFLE_SEED * 31 + shufflePass++));
        return copy;
    }

    private static int parallelThreads() {
        String s = System.getenv("PARALLEL");
        if (s == null) {
            // fully qualified: the CST Runtime is imported in this file
            return Math.max(1, Math.min(8, java.lang.Runtime.getRuntime().availableProcessors() - 2));
        }
        try {
            return Math.max(1, Integer.parseInt(s.trim()));
        } catch (NumberFormatException e) {
            LOGGER.warn("Cannot parse PARALLEL={}, running sequentially", s);
            return 1;
        }
    }
    // worklist support: elements whose analysis changed in the most recent go() (see SingleIterationAnalyzer)
    private final Set<Info> changedInfos = Collections.synchronizedSet(new HashSet<>());
    private final Set<Info> summaryChangedInfos = Collections.synchronizedSet(new HashSet<>());

    // wave-barrier hook (AnalysisValueFeed.waveCompleted): fired on the coordinator thread after each
    // strata wave's join, with that wave's element set. Set by IteratingAnalyzerImpl when a feed exists.
    private ObjIntConsumer<Collection<Info>> waveCompletedCallback;

    public void setWaveCompletedCallback(ObjIntConsumer<Collection<Info>> callback) {
        this.waveCompletedCallback = callback;
    }

    // per-element hook (AnalysisValueFeed.elementCompleted): fired once as each element's processElement
    // finishes, on the (parallel) worker thread — must be cheap + thread-safe. Gives intra-wave progress
    // when a giant SCC is one wave. Set by IteratingAnalyzerImpl when a feed exists.
    private Runnable elementCompletedCallback;

    public void setElementCompletedCallback(Runnable callback) {
        this.elementCompletedCallback = callback;
    }

    // G43: the run's wall-clock budget, checked before every element (the workers included); null = unlimited.
    // Set by IteratingAnalyzerImpl, which names each pass on it before calling go().
    private AnalysisBudget budget;
    private final AtomicInteger elementsDoneInPass = new AtomicInteger();

    /*
    CodeLaser/maddi-mod#76: a method's links are a deterministic function of the analysis values its computation
    reads. Each computation is recorded (AnalysisAccessRecorder); a later pass skips it when every value read is
    unchanged and every value written is still in place: recomputing would write the same values again. Most of a
    re-derivation pass after MODREACH's clear, and of every late fixpoint pass, is exactly that. NOLINKCACHE
    computes every time; LINKCACHECHECK computes anyway on a hit and reports a hit whose result would differ.
     */
    private static final boolean LINK_CACHE = !Gate.isSet("NOLINKCACHE");
    private static final boolean LINK_CACHE_CHECK = Gate.isSet("LINKCACHECHECK");
    private static final String NOT_STORED = "not stored: ";
    private final Map<MethodInfo, AnalysisAccessRecorder.Recording> linkRecordings =
            new ConcurrentHashMap<>();
    private final AtomicInteger linkCacheHits = new AtomicInteger();
    /*
     RELINKSTATS=1: per pass, the link computations of methods, their thread CPU time, and how many of them wrote
     nothing new (the summary came out as it was): the work the iteration spent re-deriving what it already had.
     Diagnostic only.
     */
    private static final boolean RELINK_STATS = Gate.isSet("RELINKSTATS");
    // MISSTRACE=<property>[,<property>...]: a link cache miss on one of those properties prints the slot, its
    // recorded and its current value
    private static final java.util.Set<String> MISS_TRACE = System.getenv("MISSTRACE") == null ? null
            : java.util.Set.of(System.getenv("MISSTRACE").split(","));
    private final java.util.concurrent.atomic.AtomicLong relinkCount = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong relinkNanos = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong relinkSameCount = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong relinkSameNanos = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong relinkPass = new java.util.concurrent.atomic.AtomicLong();
    // RELINKSTATS: per miss reason ("new" with the reason the previous recording was not stored): computations,
    // unchanged summaries, their CPU nanoseconds; cumulative, printed at the end of each pass
    private final Map<String, java.util.concurrent.atomic.AtomicLongArray> relinkByCause = new ConcurrentHashMap<>();
    private final Map<Info, String> relinkLastNotStored = new ConcurrentHashMap<>();
    private static final java.lang.management.ThreadMXBean RELINK_MX =
            RELINK_STATS ? java.lang.management.ManagementFactory.getThreadMXBean() : null;
    private final Map<String, AtomicInteger> linkCacheMisses = new ConcurrentHashMap<>();
    private LinkCacheStatistics linkCacheStatistics = LinkCacheStatistics.NONE; // the passes so far
    private final AtomicInteger linkCacheCheckFailures = new AtomicInteger();
    private final AtomicInteger linkCacheCheckMoved = new AtomicInteger();
    // per pass: why a method's links were computed rather than taken from the cache; shown on the slow-element line
    private final Map<Info, String> linkOutcome = new ConcurrentHashMap<>();
    // LINKCACHECHECK: hits that are recomputed, to compare with the recording they would have replaced
    private final Set<MethodInfo> linkCheckPending = ConcurrentHashMap.newKeySet();

    /*
     EXPERIMENT (CodeLaser/maddi-mod#158), gate SETTLEOSCILLATION (presence): a safety net under the fixpoint. A
     method's summary that comes back to a value it had left twice already, within OSCILLATION_PASSES passes, is not
     converging: the group it is in alternates between a few states (guava's recursive TypeResolver group, period 2
     or 4), each pass counts changes, and the analysis runs to its iteration limit and ends on whichever state it
     stood on. Such a method is settled: its links are the shallow ones from the next pass on, exactly what a
     work-ceiling trip gives (degradation marker included), a value that does not depend on the other members of
     the group. Decided at the end of a pass, on the coordinator, for all the methods the pass found, in name order.
     The history holds changing writes only; the first iteration starts it afresh.
     */
    private static final boolean SETTLE_OSCILLATION = Gate.isSet("SETTLEOSCILLATION");
    private static final int OSCILLATION_PASSES = 16;
    private static final int OSCILLATION_HISTORY = 12;
    // per method: {pass, fingerprint} of its last changing summary writes
    private final Map<MethodInfo, java.util.ArrayDeque<long[]>> summaryHistory = new ConcurrentHashMap<>();
    private final Set<MethodInfo> oscillating = ConcurrentHashMap.newKeySet();

    private void recordSummaryWrite(MethodInfo methodInfo, MethodLinkedVariables mlv) {
        // the whole value: toString() leaves out the modified, assigned and deep-only sets, and a summary whose
        // modified set shrinks pass after pass while its links stay is converging, not coming back
        StringBuilder sb = new StringBuilder(String.valueOf(mlv));
        if (mlv instanceof io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl impl) {
            for (Set<? extends io.codelaser.maddi.cst.api.variable.Variable> set
                    : List.of(impl.modified(), impl.assigned(), impl.deepOnlyModified())) {
                sb.append('|');
                set.stream().map(String::valueOf).sorted().forEach(v -> sb.append(v).append(','));
            }
        }
        String text = sb.toString();
        long fingerprint = ((long) text.hashCode() << 32) ^ text.length();
        long pass = churnPass.get();
        java.util.ArrayDeque<long[]> history = summaryHistory.computeIfAbsent(methodInfo,
                _ -> new java.util.ArrayDeque<>());
        synchronized (history) {
            int seen = 0;
            for (long[] entry : history) {
                if (entry[1] == fingerprint && entry[0] >= pass - OSCILLATION_PASSES) ++seen;
            }
            history.addLast(new long[]{pass, fingerprint});
            if (history.size() > OSCILLATION_HISTORY) history.removeFirst();
            if (seen >= 2) oscillating.add(methodInfo);
        }
    }

    /*
     Which methods a pass catches coming back depends on thread timing: of guava's TypeResolver group, one run
     caught 6 and another 10, other ones, and the oracle differed (noise 1792 against 1784). So what is settled is
     not the method caught but its call cycle, all of it: a set the sources decide. A method caught that is in no
     call cycle only relays what a cycle hands it, and settles by itself once that cycle is; it is settled alone
     only when it is still coming back OSCILLATION_PASSES passes after it was first caught.
     */
    private final Map<MethodInfo, Integer> firstCaught = new ConcurrentHashMap<>();

    private void settleOscillating() {
        if (oscillating.isEmpty()) return;
        int pass = churnPass.get();
        Set<MethodInfo> toSettle = new HashSet<>();
        Set<Integer> cycles = new HashSet<>();
        for (MethodInfo methodInfo : oscillating) {
            Integer cycle = callCycles.get(methodInfo);
            if (cycle != null) {
                cycles.add(cycle);
            } else if (pass - firstCaught.computeIfAbsent(methodInfo, _ -> pass) >= OSCILLATION_PASSES) {
                toSettle.add(methodInfo);
            }
        }
        oscillating.clear();
        if (!cycles.isEmpty()) {
            callCycles.forEach((methodInfo, cycle) -> {
                if (cycles.contains(cycle)) toSettle.add(methodInfo);
            });
        }
        toSettle.removeIf(linkComputer::settledShallow);
        if (toSettle.isEmpty()) return;
        List<MethodInfo> methods = toSettle.stream()
                .sorted(InfoOrder.INSTANCE).toList();
        for (MethodInfo methodInfo : methods) {
            linkComputer.settleShallow(methodInfo);
            linkRecordings.remove(methodInfo);
            summaryHistory.remove(methodInfo);
            firstCaught.remove(methodInfo);
            changedInfos.add(methodInfo);
            summaryChangedInfos.add(methodInfo);
            propertiesChanged.incrementAndGet();
        }
        LOGGER.info("Oscillating summaries: {} method(s) settled at their shallow links in pass {}: {}",
                methods.size(), pass, methods.stream().map(MethodInfo::fullyQualifiedName)
                        .reduce((x, y) -> x + ", " + y).orElse(""));
    }

    void setBudget(AnalysisBudget budget) {
        this.budget = budget;
    }

    public static final String ANALYZER_CRASH = "analyzer-crash";
    public static final String LINK_CRASH = "link-crash";

    public SingleIterationAnalyzerImpl(JavaInspector javaInspector, IteratingAnalyzer.Configuration configuration) {
        this.propertiesChanged = new AtomicInteger();
        this.messages = Collections.synchronizedList(new ArrayList<>());
        this.faultTolerant = configuration.faultTolerant();
        // sv-integration gave LinkComputerImpl a TestVisitor parameter; production passes null
        linkComputer = new LinkComputerImpl(javaInspector, configuration.linkComputerOptions(), propertiesChanged,
                null);
        if (LINK_CACHE) AnalysisAccessRecorder.arm();
        Runtime runtime = javaInspector.runtime();
        fieldAnalyzer = new FieldAnalyzerImpl(runtime, configuration, propertiesChanged, messages);
        ContractResolution contractResolution = new ContractResolution(runtime);
        typeModIndyAnalyzer = new TypeModIndyAnalyzerImpl(configuration, propertiesChanged, messages,
                contractResolution);
        // EXPERIMENTAL greatest-fixpoint oracle for the eventual cluster (gated on EVENTUALCLUSTER), shared so the
        // immutable analyzer's supertype step, the independence analyzer's exposure excusal and the eventual
        // analyzer's cross-reference step agree on membership
        this.eventualCluster = new EventualCluster();
        // the independent analyzer is built first: the immutable analyzer asks it for after-mark independence,
        // because the dependence cap in computeImmutableType would otherwise fire before the AfterMark relaxation
        typeIndependentAnalyzer = new TypeIndependentAnalyzerImpl(runtime, configuration, propertiesChanged, messages,
                eventualCluster);
        // ONE resolution, shared: the materializer seeds from it and the abstract-method folds skip on it, so a
        // disagreement between the two would mean a contract seeded and then folded over (or the reverse). The
        // immutable analyzer's interface walk honours it too: a contracted abstract method is not re-folded.
        this.contractResolution = contractResolution;
        typeImmutableAnalyzer = new TypeImmutableAnalyzerImpl(typeIndependentAnalyzer, configuration,
                propertiesChanged, messages, eventualCluster, contractResolution);
        shallowTypeAnalyzer = new ShallowTypeAnalyzer(runtime, Element::annotations, false, false);
        typeContainerAnalyzer = new TypeContainerAnalyzerImpl(configuration, propertiesChanged, messages);
        typeEventualAnalyzer = new TypeEventualAnalyzerImpl(runtime, typeImmutableAnalyzer, configuration, propertiesChanged, messages, eventualCluster);
        staticSideEffectAnalyzer = new StaticSideEffectAnalyzerImpl(propertiesChanged, runtime.objectTypeInfo());
        externalEffectsAnalyzer = new ExternalEffectsAnalyzerImpl(propertiesChanged);
        sourceContractMaterializer = new SourceContractMaterializer(runtime, propertiesChanged, contractResolution);
        dynamicImmutabilityInference = new DynamicImmutabilityInference(propertiesChanged);
        abstractMethodAnalyzer = new AbstractMethodAnalyzerImpl(configuration, propertiesChanged, messages,
                eventualCluster, contractResolution,
                new io.codelaser.maddi.modification.common.defaults.ShallowMethodAnalyzer(runtime, Element::annotations));
        this.runtime = runtime;
        this.flattenVariableData = configuration.flattenVariableData();
    }

    @Override
    public int propertiesChanged() {
        return propertiesChanged.get();
    }

    /** The greatest-fixpoint oracle (EVENTUALCLUSTER), for the post-convergence contraction phase. */
    public EventualCluster eventualCluster() {
        return eventualCluster;
    }

    /**
     * The shared contract adjudication, for the MODREACH cutover writer: the pass must not downgrade a property
     * the author has DECLARED on a bodiless method. See {@code ShadowModificationPass.writeVerdicts}.
     */
    public ContractResolution contractResolution() {
        return contractResolution;
    }

    @Override
    public Map<MethodInfo, Set<MethodInfo>> consumedSummaries() {
        return linkComputer.consumedSummaries();
    }

    @Override
    public Set<Info> changedInfos() {
        return Set.copyOf(changedInfos);
    }

    @Override
    public Set<Info> summaryChangedInfos() {
        return Set.copyOf(summaryChangedInfos);
    }

    @Override
    public List<Message> messages() {
        // the iteration's own analyzers, plus the shallow analyzer used for abstract types
        return Stream.concat(messages.stream(), shallowTypeAnalyzer.messages().stream()).toList();
    }

    @Override
    public void go(List<Info> analysisOrder) {
        go(analysisOrder, false, true);
    }

    @Override
    public void go(List<Info> analysisOrder, boolean activateCycleBreaking, boolean firstIteration) {
        go(analysisOrder, activateCycleBreaking, firstIteration, null);
    }

    @Override
    public void go(List<Info> analysisOrder, boolean activateCycleBreaking, boolean firstIteration,
                   List<List<List<Info>>> firstIterationWaves) {
        try {
            // #251 option A: every field declaration is known before the first link (gate ONEREALFIELD)
            for (Info info : analysisOrder) {
                if (info instanceof TypeInfo ti) {
                    io.codelaser.maddi.modification.link.vf.CanonicalVirtuals.registerFieldDeclarations(runtime, ti);
                }
            }
            if (firstIteration) {
                for (Info info : analysisOrder) {
                    if (info instanceof MethodInfo mi && isDegraded(mi)) markedBeforeFirstPass.add(mi);
                }
            }
            goInternal(analysisOrder, activateCycleBreaking, firstIteration, firstIterationWaves);
        } finally {
            firstVisits = Set.of();
        }
    }

    // whether the next pass covers the whole order (or, incremental, the whole scope): only such a pass may sweep
    private boolean fullPass = true;

    public void setFullPass(boolean fullPass) {
        this.fullPass = fullPass;
    }

    // see SingleIterationAnalyzer.setFirstVisits; read by processElement, possibly from worker threads
    private volatile Set<Info> firstVisits = Set.of();

    /*
     The shallow analysis of an abstract type's field reads the
     field type's immutability and independence as they stand, and writes only upwards. Once (the first iteration, or
     a seeded run's first visit), a cold run reads its field types before they are decided, and MODREACH's
     clearDerivedFamily later removes what it wrote with no pass to write it again; a seeded run reads the carried,
     final values. The two disagree (fernflower's Statement.cancellationManager, endpoints: immutableField only
     warm), and the early cutoff falls back. Every visit, both read the values the field types settle on.
     NOSHALLOWFIELDEVERY restores the once-only behaviour.
     */
    private static final boolean SHALLOW_FIELD_EVERY_VISIT = System.getenv("NOSHALLOWFIELDEVERY") == null;

    @Override
    public void setFirstVisits(Set<Info> firstVisits) {
        this.firstVisits = firstVisits == null ? Set.of() : Set.copyOf(firstVisits);
    }

    /*
     CodeLaser/maddi-mod#259. The annotations of an abstract type, written before any method is linked. Linking a
     caller has ShallowMethodAnalyzer compute the called abstract method's values, once, and it reads the owner's
     container, immutable and independent values. When the type was analyzed only at its first abstract method, those
     depended on whether a caller came before it, which varies between runs on several threads. The type's analysis
     reads nothing but its own annotations, so it can go first.
     */
    private void analyzeAbstractTypesFirst(List<Info> analysisOrder, boolean firstIteration, Set<TypeInfo> abstractTypes) {
        Set<Info> visits = firstVisits;
        if (!firstIteration && visits.isEmpty()) return;
        for (Info info : analysisOrder) {
            if (info instanceof MethodInfo methodInfo && methodInfo.isAbstract()
                && (firstIteration || visits.contains(info)) && abstractTypes.add(info.typeInfo())) {
                try {
                    shallowTypeAnalyzer.analyze(info.typeInfo());
                } catch (RuntimeException | AssertionError e) {
                    // processElement tries again, and reports it at the method
                    abstractTypes.remove(info.typeInfo());
                }
            }
        }
    }

    private void goInternal(List<Info> analysisOrder, boolean activateCycleBreaking, boolean firstIteration,
                            List<List<List<Info>>> firstIterationWaves) {
        if (firstIteration) {
            churnPass.set(0);
            summaryHistory.clear();
            firstCaught.clear();
        }
        churnPass.incrementAndGet();
        io.codelaser.maddi.modification.link.impl.DispatchProbe.count("passes");
        linkComputer.reset();
        elementsDoneInPass.set(0);
        changedInfos.clear();
        summaryChangedInfos.clear();
        TolerantWrite.resetChangedTargets();
        // flatten-snapshot: before this pass re-links any method whose intermediate VD was dropped,
        // regenerate its full per-statement VD from the body (quiescent: before the parallel loop).
        if (flattenVariableData && !flattenedMethods.isEmpty()) regenerateFlattened(analysisOrder);
        // first iteration only; concurrent for the strata-parallel path
        Set<TypeInfo> abstractTypes = ConcurrentHashMap.newKeySet();
        analyzeAbstractTypesFirst(analysisOrder, firstIteration, abstractTypes);

        // CBSWEEP (#82): under cycle breaking, the per-element loop runs WITHOUT it, and the defaults are applied
        // afterwards in a sequential sweep over the fields and types, in analysis order, and only on a full pass
        // whose loop changed nothing. That state is the fixpoint without cycle breaking, the same whatever the
        // thread timing, and a sequential sweep over it decides the same defaults in every run.
        boolean sweepMode = activateCycleBreaking && CYCLE_BREAKING_SWEEP;
        boolean loopCycleBreaking = activateCycleBreaking && !sweepMode;
        // and the type analyzers leave the loop for the sequential second type pass: the eventual family is
        // write-once, and its assumption ledger records whether a candidate already had its verdict when a member
        // leaned on it. In a parallel loop that depends on thread timing (guava: CaseFormat.$0/$1 retracted by
        // cascade at 8 threads, kept sequentially).
        typesInSecondPassOnly = sweepMode;
        long startLoop = System.currentTimeMillis();
        if (PARALLEL_THREADS > 1 && firstIteration && firstIterationWaves != null
            && analysisOrder.size() >= MIN_ELEMENTS_FOR_PARALLEL) {
            int units = firstIterationWaves.stream().mapToInt(List::size).sum();
            int elements = firstIterationWaves.stream().flatMap(List::stream).mapToInt(List::size).sum();
            if (elements != analysisOrder.size()) {
                // defensive: the waves must cover exactly the analysis order's element set
                LOGGER.warn("Wave element count {} != analysis order size {}; falling back to sequential",
                        elements, analysisOrder.size());
                for (Info info : analysisOrder) {
                    processElement(info, loopCycleBreaking, true, abstractTypes);
                }
            } else {
                LOGGER.debug("Strata-parallel FIRST iteration: {} threads, {} waves, {} units, {} elements",
                        PARALLEL_THREADS, firstIterationWaves.size(), units, elements);
                linkComputer.setLockComputeDisabled(true);
                try (ExecutorService pool =
                             Executors.newFixedThreadPool(PARALLEL_THREADS)) {
                    int waveIndex = 0;
                    for (List<List<Info>> wave : firstIterationWaves) {
                        waveIndex++;
                        List<Future<?>> futures = new ArrayList<>(wave.size());
                        for (List<Info> unit : submissionOrder(wave)) {
                            futures.add(pool.submit(() -> {
                                for (Info info : unit) {
                                    processElement(info, loopCycleBreaking, true, abstractTypes);
                                }
                            }));
                        }
                        joinAll(futures); // barrier per wave: the next wave's callees are complete
                        if (waveCompletedCallback != null) {
                            // workers quiescent at the barrier; the callback (guarded by the iterating
                            // analyzer's feed wrapper) must not slow the pass beyond its own throttle
                            List<Info> waveElements = wave.stream().flatMap(List::stream).toList();
                            waveCompletedCallback.accept(waveElements, waveIndex);
                        }
                        // flatten happens per-method in processElement (Phase 5), not at the barrier:
                        // a giant SCC is one wave, so a barrier fires only at its end, after the peak.
                    }
                } finally {
                    linkComputer.setLockComputeDisabled(false);
                }
            }
        } else if (PARALLEL_THREADS > 1 && !firstIteration
                   && analysisOrder.size() >= MIN_ELEMENTS_FOR_PARALLEL
                   && !(activateCycleBreaking && SEQUENTIAL_CYCLE_BREAKING) && !SEQUENTIAL_LATER_PASSES) {
            LOGGER.debug("Parallel iteration: {} threads over {} elements", PARALLEL_THREADS, analysisOrder.size());
            List<Future<?>> futures = new ArrayList<>(analysisOrder.size());
            Map<Info, Long> elementMillis = new ConcurrentHashMap<>();
            // A seeded (incremental) analysis clears the links of its seed (ClearDerived) and then runs this
            // pass with callees still unlinked: computing a callee's links under its analysis monitor
            // (getOrCreate) nests monitors in call order, and two workers entering a call cycle from different
            // ends deadlock. Same lock-free recursion as the first-iteration waves; a no-op when every callee
            // already has its links (the cold case).
            linkComputer.setLockComputeDisabled(true);
            try (ExecutorService pool =
                         Executors.newFixedThreadPool(PARALLEL_THREADS)) {
                for (Info info : submissionOrder(analysisOrder)) {
                    futures.add(pool.submit(() -> {
                        long t0 = System.nanoTime();
                        try {
                            processElement(info, loopCycleBreaking, false, abstractTypes);
                        } finally {
                            elementMillis.put(info, (System.nanoTime() - t0) / 1_000_000);
                        }
                    }));
                }
            } finally { // close() awaits completion of all submitted tasks
                linkComputer.setLockComputeDisabled(false);
            }
            joinAll(futures);
            logSlowest("parallel", elementMillis, linkOutcome);
            linkOutcome.clear();
        } else {
            // the same "slowest elements" line the parallel branch prints: the sequential first iteration is
            // the one every corpus probe runs, and it had no per-element figure at all
            Map<Info, Long> elementMillis = new HashMap<>();
            for (Info info : analysisOrder) {
                long t0 = System.nanoTime();
                processElement(info, loopCycleBreaking, firstIteration, abstractTypes);
                elementMillis.put(info, (System.nanoTime() - t0) / 1_000_000);
            }
            logSlowest("sequential", elementMillis, linkOutcome);
            linkOutcome.clear();
        }
        if (passScope == PassScope.LINKS) return;
        long endLoop = System.currentTimeMillis();
        // derived rather than collected during the loop: same content as before, in deterministic
        // analysisOrder order, independent of parallel completion order
        List<MethodInfo> abstractMethods = analysisOrder.stream()
                .filter(info -> info instanceof MethodInfo mi && !failed.contains(info)
                                && Util.unionOverImplementations(mi))
                .map(info -> (MethodInfo) info)
                .toList();
        List<TypeInfo> typesInOrder = analysisOrder.stream()
                .filter(info -> info instanceof TypeInfo && !failed.contains(info))
                .map(info -> (TypeInfo) info)
                .toList();

        long startAbstract = System.currentTimeMillis();
        int changesBeforeAbstract = propertiesChanged.get();
        try {
            Set<Info> visits = firstVisits;
            if (firstIteration || visits.isEmpty()) {
                abstractMethodAnalyzer.go(firstIteration, abstractMethods);
            } else {
                // a seeded run: an abstract method visited for the first time gets the first-iteration treatment
                abstractMethodAnalyzer.go(false, abstractMethods.stream().filter(mi -> !visits.contains(mi)).toList());
                abstractMethodAnalyzer.go(true, abstractMethods.stream().filter(visits::contains).toList());
            }
        } catch (RuntimeException | AssertionError | StackOverflowError e) {
            LOGGER.error("Caught exception in the abstract-method analyzer", e);
            if (!faultTolerant) throw e;
            // batch step — attribute to the first abstract method so the finding is at least locatable
            if (!abstractMethods.isEmpty()) messages.add(crashFinding(abstractMethods.getFirst(), e));
        } finally {
            // batch step: coarse attribution, any change dirties all abstract methods of this round
            if (propertiesChanged.get() > changesBeforeAbstract) changedInfos.addAll(abstractMethods);
        }

        long startSecondPass = System.currentTimeMillis();
        boolean sweep = sweepMode && fullPass && propertiesChanged.get() == 0;
        boolean typeCycleBreaking = sweepMode ? sweep : activateCycleBreaking;
        // CBSWEEP: a sweep repeats in place until it changes nothing. Type-level conclusions feed each other (an
        // implementor's verdict gives its interface the mark labels); one round per pass made every link of such a
        // chain cost a worklist drain plus a full pass, and the dogfood ran out of iterations (120) mid-epoch.
        int sweepRound = 0;
        // The fields are swept before the types. A field whose independence waits only for its content type's
        // immutability must not take the optimistic default (INDEPENDENT) yet: that type is usually decided in the
        // type pass of the same round, and a field once INDEPENDENT is not revisited: a field of an @Immutable(hc=true)
        // interface type whose implementations hand out their content came out INDEPENDENT, not INDEPENDENT_HC
        // (TestSweepFieldWaitsForContentType). Such fields wait
        // while rounds make progress; when the rounds stop with fields still waiting, one last round decides them.
        boolean waitForContentType = true;
        boolean again;
        do {
            int changesBeforeRound = propertiesChanged.get();
            int waiting = 0;
            if (sweep) {
                if (sweepRound == 0) LOGGER.debug("Cycle-breaking sweep over {} elements", analysisOrder.size());
                for (Info info : analysisOrder) {
                    if (!(info instanceof FieldInfo fieldInfo) || faultTolerant && failed.contains(info)) continue;
                    int changesBefore = propertiesChanged.get();
                    AnalysisAccessRecorder.Recording unit = DerivedScopeMeasure.begin();
                    boolean done = false;
                    try {
                        if (fieldAnalyzer.go(fieldInfo, true, waitForContentType)) ++waiting;
                        done = true;
                    } catch (RuntimeException | AssertionError | StackOverflowError e) {
                        LOGGER.error("Caught exception (cycle-breaking sweep) on {}", fieldInfo, e);
                        if (!faultTolerant) throw e;
                        failed.add(fieldInfo);
                        messages.add(crashFinding(fieldInfo, e));
                    } finally {
                        DerivedScopeMeasure.end(unit, 'B', fieldInfo, done);
                        if (propertiesChanged.get() > changesBefore) changedInfos.add(fieldInfo);
                    }
                }
            }
            /*
            run once more, because the abstract method analyzer may have resolved independence and modification values
            for abstract methods.
             */
            for (TypeInfo typeInfo : typesInOrder) {
                if (faultTolerant && failed.contains(typeInfo)) continue;
                int changesBefore2 = propertiesChanged.get();
                try {
                    runTypeAnalyzers(typeCycleBreaking, typeInfo);
                } catch (RuntimeException | AssertionError | StackOverflowError e) {
                    LOGGER.error("Caught exception (2nd type pass) on {}", typeInfo, e);
                    if (!faultTolerant) throw e;
                    failed.add(typeInfo);
                    messages.add(crashFinding(typeInfo, e));
                } finally {
                    if (propertiesChanged.get() > changesBefore2) changedInfos.add(typeInfo);
                }
            }
            again = sweep && propertiesChanged.get() > changesBeforeRound && ++sweepRound < MAX_SWEEP_ROUNDS;
            if (!again && sweep && waitForContentType && waiting > 0) {
                // settled (or out of rounds) with fields still waiting: one more round, which decides them
                waitForContentType = false;
                again = true;
            }
        } while (again);
        if (sweepRound > 0) LOGGER.debug("Cycle-breaking sweep: {} extra round(s)", sweepRound);
        long end = System.currentTimeMillis();
        LOGGER.debug("Phase timing: main loop {} ms, abstract batch {} ms, 2nd type pass {} ms",
                endLoop - startLoop, startSecondPass - startAbstract, end - startSecondPass);
        if (RELINK_STATS) {
            LOGGER.info("RELINKSTATS pass={} computed={} cpuMs={} sameSummary={} sameCpuMs={} cacheHits={}",
                    relinkPass.incrementAndGet(), relinkCount.getAndSet(0), relinkNanos.getAndSet(0) / 1_000_000,
                    relinkSameCount.getAndSet(0), relinkSameNanos.getAndSet(0) / 1_000_000,
                    linkCacheEnabled() ? linkCacheHits.get() : -1);
            relinkByCause.entrySet().stream()
                    .sorted((x, y) -> Long.compare(y.getValue().get(3), x.getValue().get(3))).limit(40)
                    .forEach(e -> LOGGER.info("RELINKCAUSE pass={} cause={} computed={} same={} cpuMs={} sameCpuMs={}",
                            relinkPass.get(), e.getKey(), e.getValue().get(0), e.getValue().get(1),
                            e.getValue().get(2) / 1_000_000, e.getValue().get(3) / 1_000_000));
            io.codelaser.maddi.cst.impl.analysis.AnalysisAccessRecorder.drainReadSites().entrySet().stream()
                    .sorted(Map.Entry.<String, Long>comparingByValue().reversed()).limit(25)
                    .forEach(e -> LOGGER.info("READSITE pass={} {} {}", relinkPass.get(), e.getValue(), e.getKey()));
        }
        if (linkCacheEnabled()) {
            Map<String, Integer> misses = new TreeMap<>();
            linkCacheMisses.forEach((k, v) -> misses.put(k, v.get()));
            // INFO since 2026-12-06: on a large run the recordings were most of what still grew in the heap, and
            // whether they paid for it was invisible
            int hits = linkCacheHits.getAndSet(0);
            long slots = linkRecordings.values().stream().mapToLong(AnalysisAccessRecorder.Recording::size).sum();
            LOGGER.info("Link cache: {} hit(s), {} check failure(s), {} moved input(s), {} recording(s) of {} slot(s) "
                        + "kept; misses by first changed property {}", hits,
                    linkCacheCheckFailures.getAndSet(0), linkCacheCheckMoved.getAndSet(0), linkRecordings.size(),
                    slots, misses);
            linkCacheMisses.clear();
            Map<String, Integer> notStored = new TreeMap<>();
            misses.forEach((k, v) -> {
                if (k.startsWith(NOT_STORED)) notStored.put(k.substring(NOT_STORED.length()), v);
            });
            misses.keySet().removeIf(k -> k.startsWith(NOT_STORED));
            linkCacheStatistics = linkCacheStatistics.plus(new LinkCacheStatistics(hits, misses, notStored));
        }
        unionInWriteTargets();
        if (SETTLE_OSCILLATION) settleOscillating();
    }

    /*
     Per-iteration diagnostics go to DEBUG: a server analysing one file at a time printed a handful of lines per
     analysis, nearly all of them zero or a few milliseconds. An element slower than SLOW_ELEMENT_MS is still worth
     seeing in a production log, so those stay at INFO. Env MADDI_SLOW_ELEMENT_MS overrides the threshold.
     */
    private static final long SLOW_ELEMENT_MS = slowElementMs();

    private static long slowElementMs() {
        String v = System.getenv("MADDI_SLOW_ELEMENT_MS");
        if (v != null) {
            try {
                return Long.parseLong(v.trim());
            } catch (NumberFormatException e) {
                LOGGER.warn("MADDI_SLOW_ELEMENT_MS={} is not a number; using 5000", v);
            }
        }
        return 5_000L;
    }

    private static void logSlowest(String mode, Map<Info, Long> elementMillis, Map<Info, String> outcome) {
        List<Map.Entry<Info, Long>> sorted = elementMillis.entrySet().stream()
                .sorted(Map.Entry.<Info, Long>comparingByValue().reversed())
                .toList();
        // the bracket says why a slow method was linked again: the cache's first changed read, "context", "new",
        // "first" (first iteration), or why its computation was not stored
        String slow = sorted.stream().takeWhile(e -> e.getValue() >= SLOW_ELEMENT_MS)
                .map(e -> e.getKey().fullyQualifiedName() + "=" + e.getValue() + "ms"
                          + (outcome.get(e.getKey()) == null ? "" : "[" + outcome.get(e.getKey()) + "]"))
                .reduce((a, b) -> a + ", " + b).orElse(null);
        if (slow != null) {
            LOGGER.info("Slow elements (at least {} ms, {}, {} elements): {}", SLOW_ELEMENT_MS, mode,
                    elementMillis.size(), slow);
        }
        if (LOGGER.isDebugEnabled()) {
            String slowest = sorted.stream().limit(10)
                    .map(e -> e.getKey().fullyQualifiedName() + "=" + e.getValue() + "ms")
                    .reduce((a, b) -> a + ", " + b).orElse("-");
            LOGGER.debug("Slowest elements ({}, {} elements): {}", mode, elementMillis.size(), slowest);
        }
    }

    // ---- VariableData flatten-snapshot helpers (DESIGN-vardata-flatten.md) --------------------------
    // Both regenerate and flatten run only at pass boundaries in go(), where the workers are quiescent,
    // so neither races the parallel FieldAnalyzer reads of another method's last-statement VariableData.

    private void regenerateFlattened(List<Info> subset) {
        PrepAnalyzer prep = new PrepAnalyzer(runtime);
        for (Info info : subset) {
            if (info instanceof MethodInfo mi && flattenedMethods.remove(mi)) {
                clearAllVariableData(mi);
                try {
                    prep.doMethod(mi);
                } catch (RuntimeException | AssertionError | StackOverflowError e) {
                    LOGGER.error("VariableData regeneration failed for {}", mi, e);
                }
            }
        }
    }

    /** Called concurrently from processElement, once per method, right after its link is written. */
    private void flattenMethod(MethodInfo mi) {
        if (failed.contains(mi) || !flattenedMethods.add(mi)) return;
        try {
            if (!flattenOneMethod(mi)) flattenedMethods.remove(mi); // nothing flattened: don't track
        } catch (RuntimeException | AssertionError | StackOverflowError e) {
            LOGGER.error("VariableData flatten failed for {}; keeping full VD", mi, e);
            flattenedMethods.remove(mi);
        }
    }

    /** @return true iff the method's VariableData was flattened (false = abstract/empty, do not track). */
    private boolean flattenOneMethod(MethodInfo mi) {
        if (mi.methodBody() == null) return false;
        List<Statement> statements = mi.methodBody().statements();
        if (statements.isEmpty()) return false;
        Statement last = statements.getLast(); // its VD is the method's consumed (last-block) VariableData
        VariableData consumed = VariableDataImpl.of(last);
        if (!(consumed instanceof VariableDataImpl vdi)) return false;
        VariableDataImpl flat = vdi.flattened();
        setVariableData(last.analysis(), flat);
        if (VariableDataImpl.of(mi) != null) setVariableData(mi.analysis(), flat); // same anchor, method level
        // consumers read only the last statement; drop the rest (recursing into sub-blocks)
        walkStatements(statements, s -> {
            if (s != last) clearVariableData(s.analysis());
        });
        return true;
    }

    private void clearAllVariableData(MethodInfo mi) {
        clearVariableData(mi.analysis());
        if (mi.methodBody() != null) {
            walkStatements(mi.methodBody().statements(), s -> clearVariableData(s.analysis()));
        }
    }

    private static void walkStatements(List<Statement> statements, Consumer<Statement> action) {
        for (Statement s : statements) {
            action.accept(s);
            s.subBlockStream().forEach(b -> walkStatements(b.statements(), action));
        }
    }

    private static void setVariableData(PropertyValueMap analysis, VariableDataImpl flat) {
        // ATOMIC single put (PropertyValueMapImpl.overwrite is synchronized): a parallel FieldAnalyzer
        // reading this statement's VD via the equally-synchronized getOrNull sees the old chained VD or
        // the new flattened one — never a transient null, as a removeIf-then-set would leave.
        analysis.overwrite(VariableDataImpl.VARIABLE_DATA, flat);
    }

    private static void clearVariableData(PropertyValueMap analysis) {
        analysis.removeIf(p -> p == VariableDataImpl.VARIABLE_DATA);
    }

    private static void joinAll(List<Future<?>> futures) {
        for (Future<?> future : futures) {
            try {
                future.get();
            } catch (ExecutionException e) {
                // only reachable when !faultTolerant (processElement rethrows); preserve that contract
                if (e.getCause() instanceof RuntimeException re) throw re;
                if (e.getCause() instanceof Error error) throw error;
                throw new RuntimeException(e.getCause());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(e);
            }
        }
    }

    /** the link cache over all passes of this analyzer */
    LinkCacheStatistics linkCacheStatistics() {
        return linkCacheStatistics;
    }

    private boolean linkCacheEnabled() {
        return LINK_CACHE && !flattenVariableData;
    }

    /**
     * @return true when the method's previous link computation can stand for this one (see LINK_CACHE). Under
     * LINKCACHECHECK, a hit is recomputed, and its recording compared afterwards in linkCacheStore.
     */
    private boolean linkCacheHit(MethodInfo methodInfo, boolean firstIteration) {
        if (!linkCacheEnabled()) return false;
        if (firstIteration) {
            linkOutcome.put(methodInfo, "first");
            return false;
        }
        AnalysisAccessRecorder.Recording previous = linkRecordings.get(methodInfo);
        String change = previous == null ? "new" : linkCacheChange(previous);
        if (change != null) {
            if (MISS_TRACE != null && MISS_TRACE.contains(change)) {
                LOGGER.info("MISSTRACE {} {}", methodInfo, previous.firstChangeDetail(linkCacheContext()));
            }
            linkCacheMisses.computeIfAbsent(change, _ -> new AtomicInteger()).incrementAndGet();
            linkOutcome.put(methodInfo, change);
            return false;
        }
        linkCacheHits.incrementAndGet();
        if (LINK_CACHE_CHECK) {
            linkCheckPending.add(methodInfo);
            return false;
        }
        return true;
    }

    /*
    the state outside the analysis maps that a link computation depends on: a frozen modification property refuses
    the computation's write without reading the map; ReceiverLevel and DispatchCone are gates that tests switch at runtime. The
    recursion-prevention stack is not part of it: a hit replaces a top-level computation, which always starts from
    an empty stack, and nested on-demand computations recorded inside it see the same stack each time.
     */
    private static Object linkCacheContext() {
        return linkCacheContext(TolerantWrite.modificationPropertiesFrozen());
    }

    private static Object linkCacheContext(boolean frozen) {
        return List.of(frozen, ReceiverLevel.enabled(),
                io.codelaser.maddi.modification.link.impl.DispatchCone.enabled());
    }

    /*
     CodeLaser/maddi-mod#285, on by default, opt-out NOFREEZEHITS. At the freeze of the modification properties every method was
     linked again, nearly always to the same summary. The freeze only refuses writes: when the verdicts a recording
     from before it left behind are still there, a frozen computation leaves them there too. The other way round does
     not hold: a frozen computation did not record the writes it was refused.
     */
    private static final boolean FREEZE_HITS = !Gate.isSet("NOFREEZEHITS");

    private static String linkCacheChange(AnalysisAccessRecorder.Recording recording) {
        String change = recording.firstChange(linkCacheContext());
        return FREEZE_HITS && "context".equals(change) && TolerantWrite.modificationPropertiesFrozen()
                ? recording.firstChange(linkCacheContext(false)) : change;
    }

    private void linkCacheStore(MethodInfo methodInfo, AnalysisAccessRecorder.Recording recording, boolean completed) {
        if (!completed) {
            linkOutcome.merge(methodInfo, "not completed", (a, b) -> a + ", " + b);
            AnalysisAccessRecorder.abandon(recording);
            linkRecordings.remove(methodInfo);
            return;
        }
        AnalysisAccessRecorder.stop(recording);
        DerivedScopeMeasure.add('L', methodInfo, recording);
        recording.setContext(linkCacheContext());
        if (recording.unusable() != null) {
            linkCacheMisses.computeIfAbsent(NOT_STORED + recording.unusable(), _ -> new AtomicInteger())
                    .incrementAndGet();
            linkOutcome.merge(methodInfo, NOT_STORED + recording.unusable(), (a, b) -> a + ", " + b);
            if (RELINK_STATS) relinkLastNotStored.put(methodInfo, recording.unusable());
        } else if (RELINK_STATS) {
            relinkLastNotStored.remove(methodInfo);
        }
        AnalysisAccessRecorder.Recording previous = recording.unusable() == null
                ? linkRecordings.put(methodInfo, recording) : linkRecordings.remove(methodInfo);
        if (linkCheckPending.remove(methodInfo) && previous != null) {
            // variablesLinkedToObject lands on a call expression the computation itself creates (LinkComputerImpl:
            // "write-once on a fresh expression"), so every computation writes a slot no other one can see
            String difference = previous.differenceFrom(recording,
                    Set.of(LinkComputerImpl.VARIABLES_LINKED_TO_OBJECT.key()));
            if (difference != null && difference.contains("first changed read")) {
                // an input the hit had seen was rewritten before the computation read it: by another thread in this
                // pass (a callee's links), so the skip stands for a computation run a moment earlier, and the next
                // pass sees the change. Not the cache's doing: the same inputs did not give another output
                linkCacheCheckMoved.incrementAndGet();
                LOGGER.info("LINKCACHECHECK moved: an input of {} changed during the check: {}", methodInfo,
                        difference);
            } else if (difference != null && difference.contains("(on an owner new to it); same reads")) {
                // same inputs; the output lands on an object this computation made itself (a call expression it
                // creates, as for variablesLinkedToObject): the skipped run's own object holds its own copy
                linkCacheCheckMoved.incrementAndGet();
                LOGGER.info("LINKCACHECHECK fresh owner: {} writes onto an object it creates: {}", methodInfo,
                        difference);
            } else if (difference != null && methodInfo.analysis()
                    .getOrDefault(PropertyImpl.DEGRADED_ANALYSIS_METHOD, ValueImpl.BoolImpl.FALSE).isTrue()) {
                // it ended in its shallow summary, and after LinkComputer.forgetTrips a computation runs up to the
                // work ceiling again first: it leaves other statement data, which the readers skip for such a method
                linkCacheCheckMoved.incrementAndGet();
                LOGGER.info("LINKCACHECHECK degraded: {}: {}", methodInfo, difference);
            } else if (difference != null) {
                linkCacheCheckFailures.incrementAndGet();
                LOGGER.warn("LINKCACHECHECK: a cache hit on {} would differ from its computation: {}", methodInfo,
                        difference);
            }
        }
    }

    /*
     What a pass computes (CodeLaser/maddi-mod#285, IteratingAnalyzerImpl.rederiveTypesFirst): everything; or all but
     the methods' links; or the methods' links alone. Set between passes, read by processElement on the workers.
     */
    enum PassScope {ALL, ALL_BUT_LINKS, LINKS}

    private volatile PassScope passScope = PassScope.ALL;

    void setPassScope(PassScope passScope) {
        this.passScope = passScope;
    }

    // CBSWEEP: set per pass in goInternal, before the loop starts; read by processElement on the workers
    private volatile boolean typesInSecondPassOnly;

    private void processElement(Info info, boolean activateCycleBreaking, boolean firstIteration,
                                Set<TypeInfo> abstractTypes) {
        // G43: OUTSIDE the fault-tolerant try below — a spent budget is not this element's crash, and must not be
        // recorded as a finding and swallowed. On a pool worker it reaches the caller through joinAll.
        AnalysisBudget b = budget;
        if (b != null) b.check(elementsDoneInPass.get());
        if (faultTolerant && failed.contains(info)) return; // an earlier iteration already crashed on this one
        int changesBefore = propertiesChanged.get();
        // task #35 Phase A: attribute all analysis() touches during this element to it (CONSEDGES gate)
        ConsumptionEdgeRecorder.setCurrent(info);
        try {
            if (info instanceof MethodInfo methodInfo) {
                sourceContractMaterializer.materialize(methodInfo);
                if ((firstIteration || firstVisits.contains(info)) && methodInfo.isAbstract()
                    && abstractTypes.add(info.typeInfo())) {
                    AnalysisAccessRecorder.Recording unit = DerivedScopeMeasure.begin();
                    boolean done = false;
                    try {
                        shallowTypeAnalyzer.analyze(info.typeInfo());
                        done = true;
                    } finally {
                        DerivedScopeMeasure.end(unit, 'S', info.typeInfo(), done);
                    }
                }
                if (passScope != PassScope.ALL_BUT_LINKS
                    && (!firstIteration || !methodInfo.analysis().haveAnalyzedValueFor(METHOD_LINKS))
                    && !frozenByRestart.contains(methodInfo)
                    && !linkCacheHit(methodInfo, firstIteration)) {
                    AnalysisAccessRecorder.Recording recording = linkCacheEnabled() ? AnalysisAccessRecorder.start() : null;
                    boolean completed = false;
                    long relinkStart = RELINK_STATS ? RELINK_MX.getCurrentThreadCpuTime() : 0L;
                    try {
                        freshAttempt(methodInfo);
                        MethodLinkedVariables mlv = linkComputer.doMethod(methodInfo);
                        long relinkTime = RELINK_STATS ? RELINK_MX.getCurrentThreadCpuTime() - relinkStart : 0L;
                        // methodLinks IS the method's summary: pass the target so the change reaches
                        // summaryChangedInfos and dirties dependents (the 3-arg overload's "?" context did not,
                        // leaving the worklist 0-dirty after a verification pass found methodLinks changes)
                        // This is the method's analysis-order SLOT: for a source method the latest computation wins
                        // over an equal-keyed value with other content (TolerantWrite.setLatestWins). A source
                        // abstract method's links are a pure function of its CURRENT independence (the union over
                        // implementations): the DEPENDENT default before the fold decides -- first iteration, and
                        // again after MODREACH's clearDerivedFamily -- gives 'it.§m ≡ this.§m' + content, the
                        // decided 'except' gives the sparser 'it.§m ☷{remove} this.§m'; and every caller's first
                        // computation carries that pessimism as extra links. "Equal primary, richer wins" kept the
                        // early value for good (EC O4, booleanIterator; dogfood: 29 methods stuck @Dependent).
                        // A library method's shallow links are a function of its annotations: ordinary retention.
                        boolean source = !methodInfo.typeInfo().compilationUnit().externalLibrary();
                        boolean written;
                        if (SETTLE_OSCILLATION && linkComputer.settledShallow(methodInfo)) {
                            // the settled value replaces whatever state the method stood on, whatever the rules
                            // for an ordinary overwrite say (a modified set may only shrink)
                            MethodLinkedVariables current = methodInfo.analysis().getOrNull(METHOD_LINKS,
                                    io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.class);
                            written = current == null || !current.sameContent(mlv);
                            if (written) {
                                methodInfo.analysis().overwrite(METHOD_LINKS, mlv);
                                TolerantWrite.count(METHOD_LINKS.key());
                                summaryChangedInfos.add(methodInfo);
                            }
                        } else {
                            written = source
                                    ? TolerantWrite.setLatestWins(methodInfo.analysis(), METHOD_LINKS, mlv, methodInfo)
                                    : TolerantWrite.setAllowControlledOverwrite(methodInfo.analysis(), METHOD_LINKS,
                                    mlv, methodInfo);
                            if (written && SETTLE_OSCILLATION && source && !firstIteration) {
                                recordSummaryWrite(methodInfo, mlv);
                            }
                        }
                        if (written) propertiesChanged.incrementAndGet();
                        if (RELINK_STATS) {
                            relinkCount.incrementAndGet();
                            relinkNanos.addAndGet(relinkTime);
                            if (!written) {
                                relinkSameCount.incrementAndGet();
                                relinkSameNanos.addAndGet(relinkTime);
                            }
                            String cause = linkOutcome.getOrDefault(methodInfo, "?");
                            // MISSTRACE: the outcome of each traced miss, to pair with its MISSTRACE line
                            if (MISS_TRACE != null && MISS_TRACE.contains(cause)) {
                                LOGGER.info("MISSOUTCOME {} {} {}", methodInfo, cause, written ? "differs" : "same");
                            }
                            if (cause.equals("new")) cause = "new after " + relinkLastNotStored.getOrDefault(methodInfo, "?");
                            if (relinkPass.get() == 1) cause = "pass2 " + cause;
                            java.util.concurrent.atomic.AtomicLongArray a = relinkByCause.computeIfAbsent(cause,
                                    _ -> new java.util.concurrent.atomic.AtomicLongArray(4));
                            a.incrementAndGet(0);
                            a.addAndGet(2, relinkTime);
                            if (!written) {
                                a.incrementAndGet(1);
                                a.addAndGet(3, relinkTime);
                            }
                        }
                        if (written && LINK_CHURN > 0 && churnPass.get() >= LINK_CHURN) {
                            System.out.println("LINKCHURN pass=" + churnPass.get() + ' '
                                               + Integer.toHexString(String.valueOf(mlv).hashCode()) + ' '
                                               + methodInfo.fullyQualifiedName());
                            if (LINK_CHURN_FULL != null && methodInfo.fullyQualifiedName().contains(LINK_CHURN_FULL)
                                && mlv instanceof io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl impl) {
                                System.out.println("LINKCHURNFULL pass=" + churnPass.get() + ' '
                                                   + methodInfo.fullyQualifiedName() + "\n  links=" + mlv
                                                   + "\n  modified=" + impl.modified().stream().map(String::valueOf).sorted().toList()
                                                   + "\n  assigned=" + impl.assigned().stream().map(String::valueOf).sorted().toList()
                                                   + "\n  deepOnly=" + impl.deepOnlyModified().stream().map(String::valueOf).sorted().toList());
                            }
                        }
                        // flatten-snapshot Phase 5: this method is fully linked (summary written), so flatten
                        // its last-statement VD and drop the intermediates RIGHT HERE — concurrently, inside
                        // the giant SCC wave, which is the only place the peak can actually be bounded. Safe
                        // because the last-statement replacement is an atomic overwrite (a parallel
                        // FieldAnalyzer read sees the old chained or new flattened VD, both valid) and nothing
                        // cross-method reads this method's intermediate statements.
                        if (flattenVariableData) flattenMethod(methodInfo);
                        FieldLinkTrace.afterMethod(methodInfo, churnPass.get());
                        completed = true;
                    } finally {
                        if (recording != null) linkCacheStore(methodInfo, recording, completed);
                    }
                }
            } else if (passScope == PassScope.LINKS) {
                return; // see the finally block for the bookkeeping
            } else if (info instanceof FieldInfo fieldInfo) {
                sourceContractMaterializer.materialize(fieldInfo);
                // after materialization (a contract wins over inference) and before fieldAnalyzer.go, which is
                // the first consumer of IMMUTABLE_FIELD via DynamicImmutability
                AnalysisAccessRecorder.Recording unit = DerivedScopeMeasure.begin();
                boolean done = false;
                try {
                    dynamicImmutabilityInference.infer(fieldInfo);
                    if (fieldInfo.owner().isAbstract()
                        && (SHALLOW_FIELD_EVERY_VISIT || firstIteration || firstVisits.contains(info))) {
                        shallowTypeAnalyzer.analyzeField(fieldInfo);
                    }
                    fieldAnalyzer.go(fieldInfo, activateCycleBreaking);
                    done = true;
                } finally {
                    DerivedScopeMeasure.end(unit, 'F', fieldInfo, done);
                }
            } else if (info instanceof TypeInfo typeInfo) {
                if (!typesInSecondPassOnly) runTypeAnalyzers(activateCycleBreaking, typeInfo);
            }
        } catch (RuntimeException | AssertionError | StackOverflowError e) {
            LOGGER.error("Caught exception processing {}", info, e);
            if (!faultTolerant) throw e;
            markFailed(info, e);
        } finally {
            ConsumptionEdgeRecorder.clearCurrent();
            // under PARALLEL the delta can over-attribute (another thread's change lands in the window);
            // a superset of changed elements is safe for the worklist
            if (propertiesChanged.get() > changesBefore) changedInfos.add(info);
            elementsDoneInPass.incrementAndGet();
            // intra-wave progress tick (in finally: a fault-tolerant crash still counts as processed)
            Runnable ec = elementCompletedCallback;
            if (ec != null) ec.run();
        }
    }

    /*
     DIAGNOSTIC LINKRECHECK: after an analysis has ended, compute every source method's links again, one at a time and
     past the link cache, and compare with what the analysis left: the summary, and per variable the links at the
     method's last statement, which the field analyzer reads and no summary shows. A difference is state that the
     certified end of the analysis does not reproduce (fernflower 2026-11-10: a field's links differ between runs
     while every summary agrees). The recomputation overwrites the variable data, so this is for diagnostic runs.
     */
    static final boolean LINK_RECHECK = Gate.isSet("LINKRECHECK");

    /** @return the number of methods whose summary or last-statement links a recomputation does not reproduce */
    int linkRecheck(List<Info> analysisOrder) {
        int methods = 0;
        int summaries = 0;
        int variableData = 0;
        for (Info info : analysisOrder) {
            if (!(info instanceof MethodInfo methodInfo) || methodInfo.isAbstract()
                || methodInfo.typeInfo().compilationUnit().externalLibrary()
                || methodInfo.methodBody() == null || methodInfo.methodBody().isEmpty()
                || failed.contains(info)) continue;
            Map<String, String> before = linksAtLastStatement(methodInfo);
            MethodLinkedVariables stored = methodInfo.analysis().getOrNull(METHOD_LINKS,
                    io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.class);
            MethodLinkedVariables again;
            try {
                again = linkComputer.doMethod(methodInfo);
            } catch (RuntimeException | AssertionError | StackOverflowError e) {
                LOGGER.warn("LINKRECHECK {}: the recomputation failed: {}", methodInfo, e.toString());
                continue;
            }
            ++methods;
            if (!String.valueOf(stored).equals(String.valueOf(again))) {
                ++summaries;
                LOGGER.warn("LINKRECHECK summary of {} differs:\n  stored     {}\n  recomputed {}", methodInfo, stored, again);
            }
            Map<String, String> after = linksAtLastStatement(methodInfo);
            boolean summaryDiffers = !String.valueOf(stored).equals(String.valueOf(again));
            if (summaryDiffers || !before.equals(after)) {
                // is the computation a function of the stored state at all? Five more, on the same inputs: more than
                // one distinct result means it is not (iteration order of a hash set, say); one result that is not
                // the stored one means the stored one was never recomputed after an input changed. The link cache's
                // own verdict tells whether it would have skipped this method.
                Set<String> distinct = new HashSet<>();
                distinct.add(again + " " + after);
                for (int i = 0; i < 5; ++i) {
                    MethodLinkedVariables more = linkComputer.doMethod(methodInfo);
                    distinct.add(more + " " + linksAtLastStatement(methodInfo));
                }
                AnalysisAccessRecorder.Recording recording = linkRecordings.get(methodInfo);
                String cache = recording == null ? "no recording"
                        : String.valueOf(linkCacheChange(recording));
                LOGGER.warn("LINKRECHECK {}: 6 recomputations give {} distinct result(s), the stored one {} among them;"
                            + " link cache: first changed input = {}", methodInfo, distinct.size(),
                        distinct.contains(stored + " " + before) ? "is" : "is not", cache);
            }
            if (!before.equals(after)) {
                ++variableData;
                StringBuilder sb = new StringBuilder();
                Set<String> names = new TreeSet<>(before.keySet());
                names.addAll(after.keySet());
                int shown = 0;
                for (String name : names) {
                    String b = before.get(name);
                    String a = after.get(name);
                    if (Objects.equals(a, b)) continue;
                    if (++shown > 6) {
                        sb.append("\n  ...");
                        break;
                    }
                    sb.append("\n  ").append(name).append("\n    stored     ").append(b)
                            .append("\n    recomputed ").append(a);
                }
                LOGGER.warn("LINKRECHECK variable data of {} differs:{}", methodInfo, sb);
            }
        }
        LOGGER.info("LINKRECHECK {} method(s) recomputed: {} summaries differ, {} differ in the links at the last "
                    + "statement", methods, summaries, variableData);
        return summaries + variableData;
    }

    private static Map<String, String> linksAtLastStatement(MethodInfo methodInfo) {
        Map<String, String> map = new TreeMap<>();
        VariableData vd = VariableDataImpl.of(methodInfo.methodBody().lastStatement());
        if (vd == null) return map;
        for (VariableInfo vi : vd.variableInfoIterable()) {
            Links links = vi.linkedVariables();
            String value;
            if (links == null) {
                value = "no links";
            } else {
                Set<String> sorted = new TreeSet<>();
                for (Link l : links) sorted.add(String.valueOf(l));
                value = sorted.toString();
            }
            map.put(vi.variable().fullyQualifiedName(), value);
        }
        return map;
    }

    private void unionInWriteTargets() {
        // union in the write-target attribution: writes that landed on elements other than the one being
        // processed (the link computer's on-demand recursion writing a callee's METHOD_LINKS)
        for (Object target : TolerantWrite.changedTargets()) {
            // ParameterInfo extends Info but is not an analysis-order element: attribute to its method
            Info info = target instanceof ParameterInfo pi ? pi.methodInfo()
                    : target instanceof Info i ? i : null;
            if (info != null) {
                changedInfos.add(info);
                summaryChangedInfos.add(info); // targets carry only summary-level properties (see TolerantWrite)
            }
        }
        // the one reader is done, and the next pass resets anyway: a static set left full after the last pass held
        // the elements of the finished analysis alive, and with them its whole model (a server keeps loading new ones)
        TolerantWrite.resetChangedTargets();
    }

    /**
     * Turn an analysis/link crash on one {@code Info} into a located ERROR finding, so a single bad element is
     * isolated (not fatal) and surfaces through the normal {@code messages()} / {@code ErrorReport} channel.
     * The category distinguishes a failure originating in the link module from one in the analyzer proper.
     */
    private static Message crashFinding(Info info, Throwable t) {
        String category = isLinkCrash(t) ? LINK_CRASH : ANALYZER_CRASH;
        String detail = t.getClass().getSimpleName() + (t.getMessage() == null ? "" : ": " + t.getMessage());
        return MessageImpl.error(info, category,
                "analysis crashed on " + info.fullyQualifiedName() + " — " + detail
                + " (isolated; this element was not fully analyzed)");
    }

    private static boolean isLinkCrash(Throwable t) {
        return Arrays.stream(t.getStackTrace())
                .anyMatch(ste -> ste.getClassName().startsWith("io.codelaser.maddi.modification.link."));
    }

    private void runTypeAnalyzers(boolean activateCycleBreaking, TypeInfo typeInfo) {
        AnalysisAccessRecorder.Recording unit = DerivedScopeMeasure.begin();
        boolean done = false;
        try {
            runTypeAnalyzers0(activateCycleBreaking, typeInfo);
            done = true;
        } finally {
            DerivedScopeMeasure.end(unit, 'T', typeInfo, done);
        }
    }

    private void runTypeAnalyzers0(boolean activateCycleBreaking, TypeInfo typeInfo) {
        typeModIndyAnalyzer.go(typeInfo, activateCycleBreaking);
        typeIndependentAnalyzer.go(typeInfo, activateCycleBreaking);
        typeImmutableAnalyzer.go(typeInfo, activateCycleBreaking);
        typeContainerAnalyzer.go(typeInfo);
        typeEventualAnalyzer.go(typeInfo, activateCycleBreaking);
        staticSideEffectAnalyzer.go(typeInfo, activateCycleBreaking); // additive, writes only its own
        externalEffectsAnalyzer.go(typeInfo, activateCycleBreaking); // additive, writes only its own
    }
}
