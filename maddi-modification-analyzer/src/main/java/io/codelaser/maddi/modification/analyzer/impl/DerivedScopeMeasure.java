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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.codelaser.maddi.cst.api.analysis.PropertyValueMap;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.impl.analysis.AnalysisAccessRecorder;
import io.codelaser.maddi.cst.impl.analysis.AnalysisAccessRecorder.Owner;
import io.codelaser.maddi.cst.impl.analysis.AnalysisAccessRecorder.Recording;

/*
 DIAGNOSTIC, gate DERIVEDSCOPE=measure (CodeLaser/maddi-mod#271, step 0 of the exact read tracking design). Changes
 nothing in the analysis; it predicts what a scoped re-derivation would have to redo at a MODREACH round that clears
 the derived family, and checks the prediction against what the full clear then changes.

 Every computation that writes derived values is a unit: the link computation of a method (the link cache's
 recording), the field analyzer per field (and in the cycle-breaking sweep), the type analyzers per type, the shallow
 type analyzer per type and the abstract-method fold per method. A unit accumulates its recordings
 (AnalysisAccessRecorder) since the last clear: a decided value is not written again, and the run that decided it
 read what the later runs, returning early, do not. Its inputs are the slots it read and never wrote, each with the
 latest value read; its outputs the slots it wrote. Unit C precedes unit D when D read a slot C wrote. At the round (after MODREACH wrote its verdicts, before the clear):
   seeds: units that read a slot which now holds another value, units whose own output the pass overwrote (#272),
   and units without a usable recording;
   the strongly connected components of the precedence graph; the closure downstream of the seeds.
 At the end of the re-derivation that follows, every slot a unit wrote, and every derived-family slot, is compared
 with its value at the round:
   a changed slot whose writers are all outside the closure is a MISS: a read that the recordings do not see;
   a changed derived slot that no unit wrote is UNATTRIBUTED: a writer that is not a unit;
   the component estimate: walking the components in topological order, a component is dirty when it holds a seed
   or reads a changed slot written outside it. Its units are what the scoped re-derivation would redo.
 */
final class DerivedScopeMeasure {
    private static final Logger LOGGER = LoggerFactory.getLogger(DerivedScopeMeasure.class);
    // DERIVEDSCOPE=measure: the diagnostic below; DERIVEDSCOPE=1: the exact scoped re-derivation of MODREACH rounds
    // after the first (ExactRederivation, #271). Both record the units.
    static final boolean MEASURE = "measure".equals(System.getenv("DERIVEDSCOPE"));
    static final boolean SCOPE = "1".equals(System.getenv("DERIVEDSCOPE")) || "all".equals(System.getenv("DERIVEDSCOPE"));
    // DERIVEDSCOPE=all scopes the first MODREACH round too: it reaches the giant component on a corpus, but in a unit
    // test it is the round that weakens, so this is how the tests exercise the exact path
    static final int FIRST_SCOPED_ROUND = "all".equals(System.getenv("DERIVEDSCOPE")) ? 1 : 2;
    static final boolean ENABLED = MEASURE || SCOPE;

    record Unit(char kind, Info info) {
        @Override
        public String toString() {
            return kind + ":" + info;
        }
    }

    record SlotKey(Owner owner, Object key) {
        @Override
        public boolean equals(Object o) {
            return o instanceof SlotKey s && s.owner == owner && s.key == key;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(owner) * 31 + System.identityHashCode(key);
        }
    }

    static final class Acc {
        final Map<SlotKey, Object> inputs = new HashMap<>();
        final Set<SlotKey> outputs = new java.util.HashSet<>();
        String unusable;

        synchronized void add(Recording r) {
            // for the link cache a recording that rewrote a slot it had read ("reproduced", "moved under a view") is
            // unusable; for the dependencies it is a unit refining its own output. Only a whole-map read (or an
            // abandoned recording) hides what was read: such a unit counts as reading everything (a seed)
            String why = r.unusable();
            if (why != null && unusable == null && !why.startsWith("reproduced:") && !why.startsWith("moved under")) {
                unusable = why;
            }
            r.forEachSlot((owner, key, value, written) -> {
                SlotKey sk = new SlotKey(owner, key);
                if (written) {
                    outputs.add(sk);
                    inputs.remove(sk);
                } else if (!outputs.contains(sk)) {
                    inputs.put(sk, value);
                }
            });
        }
    }

    static final Map<Unit, Acc> UNITS = new ConcurrentHashMap<>();
    // the units' inputs right before the MODREACH pass: a seed is a unit whose input the pass changed. A unit keeps
    // the last value it read of a slot its later runs no longer read; compared with now, that is no seed
    static Map<SlotKey, Object> beforeModReach;

    /** right before the MODREACH pass of a round */
    static synchronized void beforeModReach() {
        if (!ENABLED) return;
        Map<SlotKey, Object> map = new HashMap<>();
        for (Acc acc : UNITS.values()) {
            // absent is a value too (a null computeIfAbsent result is not stored): undecided -> decided is a change
            for (SlotKey sk : acc.inputs.keySet()) {
                if (!map.containsKey(sk)) map.put(sk, AnalysisAccessRecorder.now(sk.owner, sk.key));
            }
            // #272: a slot the unit wrote and the pass then overwrites (TypeModIndyAnalyzerImpl's unmodifiedParameter,
            // upgraded by writeVerdicts) is no input of the unit, but the unit's other outputs followed from it
            for (SlotKey sk : acc.outputs) {
                if (!map.containsKey(sk)) map.put(sk, AnalysisAccessRecorder.now(sk.owner, sk.key));
            }
        }
        beforeModReach = map;
    }

    /* AnalysisAccessRecorder.unchanged; a SetOfMethodInfo (modificationCauses) has no equality of its own */
    static boolean sameOrBothAbsent(SlotKey sk, Object then, Object now) {
        if (then == null || now == null) return then == now;
        return same(sk, then, now);
    }

    static boolean same(SlotKey sk, Object then, Object now) {
        if (AnalysisAccessRecorder.unchanged(sk.owner, sk.key, then, now)) return true;
        return then instanceof io.codelaser.maddi.cst.api.analysis.Value.SetOfMethodInfo a
               && now instanceof io.codelaser.maddi.cst.api.analysis.Value.SetOfMethodInfo b
               && a.methodInfoSet().equals(b.methodInfoSet());
    }
    private static Pending pending;
    private static int roundCounter;

    private DerivedScopeMeasure() {
    }

    static void reset() {
        if (!ENABLED) return;
        AnalysisAccessRecorder.arm();
        UNITS.clear();
        pending = null;
        roundCounter = 0;
    }

    /** the analysis is over: the recordings must not hold on to its model (TestAnalysedModelRelease) */
    static synchronized void analysisEnded() {
        if (!ENABLED) return;
        UNITS.clear();
        beforeModReach = null;
        pending = null;
    }

    /** a full clear of the derived family: every unit starts again from absent, so do its recordings (DERIVEDSCOPE=1) */
    static void clearedAll() {
        if (SCOPE) UNITS.clear();
    }

    static Recording begin() {
        return ENABLED ? AnalysisAccessRecorder.start() : null;
    }

    static void end(Recording recording, char kind, Info info, boolean completed) {
        if (recording == null) return;
        if (completed) {
            AnalysisAccessRecorder.stop(recording);
            add(kind, info, recording);
        } else {
            AnalysisAccessRecorder.abandon(recording);
        }
    }

    /** a stopped recording of a unit, e.g. the link cache's */
    static void add(char kind, Info info, Recording recording) {
        if (!ENABLED) return;
        UNITS.computeIfAbsent(new Unit(kind, info), _ -> new Acc()).add(recording);
    }

    private record Pending(int round, List<Unit> units, List<Acc> recordings, Map<SlotKey, int[]> writers,
                           Map<SlotKey, int[]> readers, Map<SlotKey, Object> snapshot, Set<SlotKey> derivedNoWriter,
                           boolean[] seed, boolean[] closure, int[] component, int components,
                           Map<Owner, String> names) {
    }

    /** at a MODREACH round that clears the derived family: after the verdicts, before the clear */
    static synchronized void round(List<Info> analysisOrder, Set<String> derivedKeys) {
        if (!MEASURE) return;
        finish("next round");
        int round = ++roundCounter;
        Map<Owner, String> names = new IdentityHashMap<>();
        List<Unit> units = new ArrayList<>();
        List<Acc> recordings = new ArrayList<>();
        int linkWithout = 0;
        for (Info info : analysisOrder) {
            name(names, info);
            if (info instanceof MethodInfo mi) {
                for (ParameterInfo pi : mi.parameters()) name(names, pi);
                if (!UNITS.containsKey(new Unit('L', mi))) linkWithout++;
            }
        }
        UNITS.forEach((u, r) -> {
            units.add(u);
            recordings.add(r);
        });
        int n = units.size();
        Map<SlotKey, List<Integer>> writersL = new HashMap<>();
        Map<SlotKey, List<Integer>> readersL = new HashMap<>();
        boolean[] seed = new boolean[n];
        Map<String, Integer> seedReasons = new TreeMap<>();
        for (int i = 0; i < n; i++) {
            int ii = i;
            Acc r = recordings.get(i);
            if (r.unusable != null) {
                seed[i] = true;
                seedReasons.merge("unusable " + r.unusable, 1, Integer::sum);
            }
            for (SlotKey sk : r.outputs) {
                writersL.computeIfAbsent(sk, _ -> new ArrayList<>()).add(ii);
                if (!seed[ii] && beforeModReach != null && beforeModReach.containsKey(sk)
                    && !sameOrBothAbsent(sk, beforeModReach.get(sk), AnalysisAccessRecorder.now(sk.owner, sk.key))) {
                    seed[ii] = true;
                    seedReasons.merge("own output " + AnalysisAccessRecorder.nameOf(sk.key), 1, Integer::sum);
                }
            }
            for (Map.Entry<SlotKey, Object> e : r.inputs.entrySet()) {
                SlotKey sk = e.getKey();
                readersL.computeIfAbsent(sk, _ -> new ArrayList<>()).add(ii);
                boolean known = beforeModReach == null || beforeModReach.containsKey(sk);
                Object then = beforeModReach == null ? e.getValue() : beforeModReach.get(sk);
                if (!seed[ii] && known
                    && !sameOrBothAbsent(sk, then, AnalysisAccessRecorder.now(sk.owner, sk.key))) {
                    seed[ii] = true;
                    seedReasons.merge("read " + AnalysisAccessRecorder.nameOf(sk.key), 1, Integer::sum);
                }
            }
        }
        Map<SlotKey, int[]> writers = toArrays(writersL);
        Map<SlotKey, int[]> readers = toArrays(readersL);
        // snapshot: every written slot, and every derived-family slot of the analysis order
        Map<SlotKey, Object> snapshot = new HashMap<>();
        for (SlotKey sk : writers.keySet()) snapshot.put(sk, AnalysisAccessRecorder.now(sk.owner, sk.key));
        Set<SlotKey> derivedNoWriter = new java.util.HashSet<>();
        for (Info info : analysisOrder) {
            snapshotDerived(info.analysis(), derivedKeys, writers, snapshot, derivedNoWriter);
            if (info instanceof MethodInfo mi) {
                for (ParameterInfo pi : mi.parameters()) {
                    snapshotDerived(pi.analysis(), derivedKeys, writers, snapshot, derivedNoWriter);
                }
            }
        }
        // successors of unit i: the readers of the slots it wrote
        List<int[]> succ = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            Set<Integer> s = new java.util.HashSet<>();
            for (SlotKey sk : recordings.get(i).outputs) {
                int[] rs = readers.get(sk);
                if (rs != null) for (int j : rs) if (j != i) s.add(j);
            }
            succ.add(s.stream().mapToInt(Integer::intValue).toArray());
        }
        int[] component = new int[n];
        int components = tarjan(succ, component);
        // closure downstream of the seeds, without any cut-off
        boolean[] closure = seed.clone();
        ArrayDeque<Integer> queue = new ArrayDeque<>();
        for (int i = 0; i < n; i++) if (seed[i]) queue.add(i);
        while (!queue.isEmpty()) {
            int i = queue.poll();
            for (int j : succ.get(i)) {
                if (!closure[j]) {
                    closure[j] = true;
                    queue.add(j);
                }
            }
        }
        int[] size = new int[components];
        boolean[] seedComponent = new boolean[components];
        for (int i = 0; i < n; i++) {
            size[component[i]]++;
            if (seed[i]) seedComponent[component[i]] = true;
        }
        int seeds = 0, inClosure = 0, inSeedComponents = 0, links = 0;
        for (int i = 0; i < n; i++) {
            if (seed[i]) seeds++;
            if (closure[i]) inClosure++;
            if (seedComponent[component[i]]) inSeedComponents++;
            if (units.get(i).kind() == 'L') links++;
        }
        List<Integer> largest = new ArrayList<>();
        for (int s : size) largest.add(s);
        largest.sort((a, b) -> b - a);
        int largestSeeded = 0;
        for (int c = 0; c < components; c++) if (seedComponent[c]) largestSeeded = Math.max(largestSeeded, size[c]);
        LOGGER.info("DERIVEDSCOPE round {}: {} units ({} link computations, {} methods without a usable link "
                    + "recording); {} components, largest {}; {} seeds, largest seeded component {}, {} units in "
                    + "seeded components, {} in the closure downstream of the seeds; {} written slots, {} "
                    + "derived slots without a writing unit", round, n, links, linkWithout, components,
                largest.subList(0, Math.min(8, largest.size())), seeds, largestSeeded, inSeedComponents, inClosure,
                writers.size(), derivedNoWriter.size());
        LOGGER.info("DERIVEDSCOPE round {} seed reasons: {}", round, seedReasons);
        anatomy(round, units, recordings, writers, component, size);
        beforeModReach = null;
        UNITS.clear(); // the clear starts a new phase: the units accumulate afresh
        pending = new Pending(round, units, recordings, writers, readers, snapshot, derivedNoWriter, seed, closure,
                component, components, names);
    }

    /** at the end of the re-derivation that followed the round: compare */
    static synchronized void finish(String when) {
        if (!MEASURE || pending == null) return;
        Pending p = pending;
        pending = null;
        int n = p.units.size();
        Set<SlotKey> changed = new java.util.HashSet<>();
        p.snapshot.forEach((sk, then) -> {
            if (!same(sk, then, AnalysisAccessRecorder.now(sk.owner, sk.key))) {
                changed.add(sk);
            }
        });
        int misses = 0, unattributed = 0, changedDerived = 0;
        Map<String, Integer> missKeys = new TreeMap<>();
        List<String> examples = new ArrayList<>();
        for (SlotKey sk : changed) {
            int[] ws = p.writers.get(sk);
            if (ws == null) {
                unattributed++;
                if (examples.size() < 40) examples.add("UNATTRIBUTED " + describe(p, sk));
                continue;
            }
            boolean any = false;
            for (int w : ws) if (p.closure[w]) any = true;
            if (!any) {
                misses++;
                missKeys.merge(AnalysisAccessRecorder.nameOf(sk.key), 1, Integer::sum);
                if (examples.size() < 40) {
                    StringBuilder sb = new StringBuilder("MISS " + describe(p, sk) + " written by");
                    for (int w : ws) sb.append(' ').append(p.units.get(w));
                    examples.add(sb.toString());
                }
            }
        }
        for (SlotKey sk : p.derivedNoWriter) if (changed.contains(sk)) changedDerived++;
        // components in topological order: Tarjan numbers them sinks first
        boolean[] dirty = new boolean[p.components];
        for (int i = 0; i < n; i++) if (p.seed[i]) dirty[p.component[i]] = true;
        for (int i = 0; i < n; i++) {
            int ci = p.component[i];
            for (SlotKey sk : p.recordings.get(i).inputs.keySet()) {
                if (dirty[ci]) break;
                if (!changed.contains(sk)) continue;
                int[] ws = p.writers.get(sk);
                if (ws == null) {
                    dirty[ci] = true; // a changed input no unit wrote
                    break;
                }
                for (int w : ws) {
                    if (w != i && p.component[w] != ci) {
                        dirty[ci] = true;
                        break;
                    }
                }
            }
        }
        // a changed slot written only by units in clean components: the estimate would not have redone it
        int cleanChanged = 0;
        for (SlotKey sk : changed) {
            int[] ws = p.writers.get(sk);
            if (ws == null) continue;
            boolean anyDirty = false;
            for (int w : ws) if (dirty[p.component[w]]) anyDirty = true;
            if (!anyDirty) {
                cleanChanged++;
                if (examples.size() < 60) examples.add("CLEAN-CHANGED " + describe(p, sk));
            }
        }
        int dirtyUnits = 0, dirtyLinks = 0, links = 0;
        for (int i = 0; i < n; i++) {
            boolean l = p.units.get(i).kind() == 'L';
            if (l) links++;
            if (dirty[p.component[i]]) {
                dirtyUnits++;
                if (l) dirtyLinks++;
            }
        }
        LOGGER.info("DERIVEDSCOPE round {} checked at {}: {} of {} snapshot slots changed ({} derived without a writing "
                    + "unit); MISSES {} {}; UNATTRIBUTED {}; estimate: {} of {} units dirty ({} of {} link "
                    + "computations); changed with only clean writers {}", p.round, when, changed.size(),
                p.snapshot.size(), changedDerived, misses, missKeys, unattributed, dirtyUnits, n, dirtyLinks, links,
                cleanChanged);
        for (String e : examples) LOGGER.info("DERIVEDSCOPE round {} {}", p.round, e);
    }

    /*
     the largest component: its units by kind, its internal edges by the property read, and how large its largest
     part stays when the edges through one property (and then through the properties so far, cumulatively) go
     */
    private static void anatomy(int round, List<Unit> units, List<Acc> accs, Map<SlotKey, int[]> writers,
                                int[] component, int[] size) {
        int giant = 0;
        for (int c = 1; c < size.length; c++) if (size[c] > size[giant]) giant = c;
        if (size.length == 0 || size[giant] < 2) return;
        int[] local = new int[units.size()];
        List<Integer> members = new ArrayList<>();
        Map<Character, Integer> kinds = new TreeMap<>();
        for (int i = 0; i < units.size(); i++) {
            if (component[i] == giant) {
                local[i] = members.size();
                members.add(i);
                kinds.merge(units.get(i).kind(), 1, Integer::sum);
            } else {
                local[i] = -1;
            }
        }
        int m = members.size();
        // internal edges, per property: from[k], to[k], key[k]
        List<int[]> edges = new ArrayList<>();
        List<String> edgeKeys = new ArrayList<>();
        Map<String, Integer> byKey = new HashMap<>();
        for (int b = 0; b < m; b++) {
            int j = members.get(b);
            for (SlotKey sk : accs.get(j).inputs.keySet()) {
                int[] ws = writers.get(sk);
                if (ws == null) continue;
                String k = AnalysisAccessRecorder.nameOf(sk.key);
                for (int w : ws) {
                    if (w == j || local[w] < 0) continue;
                    edges.add(new int[]{local[w], b});
                    edgeKeys.add(k);
                    byKey.merge(k, 1, Integer::sum);
                }
            }
        }
        List<Map.Entry<String, Integer>> sorted = new ArrayList<>(byKey.entrySet());
        sorted.sort((x, y) -> y.getValue() - x.getValue());
        LOGGER.info("DERIVEDSCOPE round {} largest component: {} units {}; internal edges by property read: {}",
                round, m, kinds, sorted);
        Set<String> cumulative = new java.util.HashSet<>();
        StringBuilder alone = new StringBuilder();
        StringBuilder cum = new StringBuilder();
        for (int t = 0; t < Math.min(12, sorted.size()); t++) {
            String k = sorted.get(t).getKey();
            alone.append(' ').append(k).append('=').append(largestWithout(m, edges, edgeKeys, Set.of(k)));
            cumulative.add(k);
            cum.append(" -").append(k).append('=').append(largestWithout(m, edges, edgeKeys, cumulative));
        }
        LOGGER.info("DERIVEDSCOPE round {} largest part without the edges of one property:{}", round, alone);
        LOGGER.info("DERIVEDSCOPE round {} largest part without the edges of these properties, cumulative:{}", round,
                cum);
    }

    private static int largestWithout(int m, List<int[]> edges, List<String> edgeKeys, Set<String> without) {
        List<List<Integer>> adj = new ArrayList<>(m);
        for (int i = 0; i < m; i++) adj.add(new ArrayList<>());
        for (int e = 0; e < edges.size(); e++) {
            if (without.contains(edgeKeys.get(e))) continue;
            adj.get(edges.get(e)[0]).add(edges.get(e)[1]);
        }
        List<int[]> succ = new ArrayList<>(m);
        for (List<Integer> a : adj) succ.add(a.stream().distinct().mapToInt(Integer::intValue).toArray());
        int[] comp = new int[m];
        int nc = tarjan(succ, comp);
        int[] sz = new int[nc];
        int max = 0;
        for (int i = 0; i < m; i++) max = Math.max(max, ++sz[comp[i]]);
        return max;
    }

    private static String describe(Pending p, SlotKey sk) {
        String owner = p.names.getOrDefault(sk.owner, sk.owner.getClass().getSimpleName());
        String then = abbreviate(p.snapshot.get(sk));
        String now = abbreviate(AnalysisAccessRecorder.now(sk.owner, sk.key));
        return AnalysisAccessRecorder.nameOf(sk.key) + " of " + owner + ": " + then + " -> " + now;
    }

    private static String abbreviate(Object o) {
        String s = String.valueOf(o);
        return s.length() > 160 ? s.substring(0, 160) + "..." : s;
    }

    private static void name(Map<Owner, String> names, Info info) {
        if (info.analysis() instanceof Owner o) names.put(o, info.toString());
        if (info instanceof io.codelaser.maddi.cst.api.info.TypeInfo ti) {
            for (FieldInfo fi : ti.fields()) if (fi.analysis() instanceof Owner o) names.put(o, fi.toString());
        }
    }

    private static void snapshotDerived(PropertyValueMap analysis, Set<String> derivedKeys,
                                        Map<SlotKey, int[]> writers, Map<SlotKey, Object> snapshot,
                                        Set<SlotKey> derivedNoWriter) {
        if (!(analysis instanceof Owner owner)) return;
        analysis.propertyValueStream().forEach(pv -> {
            if (!derivedKeys.contains(pv.property().key())) return;
            SlotKey sk = new SlotKey(owner, pv.property());
            snapshot.putIfAbsent(sk, AnalysisAccessRecorder.now(owner, pv.property()));
            if (!writers.containsKey(sk)) derivedNoWriter.add(sk);
        });
    }

    private static Map<SlotKey, int[]> toArrays(Map<SlotKey, List<Integer>> map) {
        Map<SlotKey, int[]> out = new HashMap<>(map.size() * 2);
        map.forEach((k, v) -> out.put(k, v.stream().mapToInt(Integer::intValue).toArray()));
        return out;
    }

    // iterative Tarjan; components are numbered in reverse topological order (sinks first)
    static int tarjan(List<int[]> succ, int[] component) {
        int n = succ.size();
        int[] index = new int[n];
        int[] low = new int[n];
        boolean[] onStack = new boolean[n];
        java.util.Arrays.fill(index, -1);
        int[] stack = new int[n];
        int sp = 0;
        int counter = 0, comps = 0;
        int[] callStack = new int[n];
        int[] edgeIndex = new int[n];
        for (int root = 0; root < n; root++) {
            if (index[root] >= 0) continue;
            int csp = 0;
            callStack[csp++] = root;
            index[root] = low[root] = counter++;
            stack[sp++] = root;
            onStack[root] = true;
            edgeIndex[root] = 0;
            while (csp > 0) {
                int v = callStack[csp - 1];
                int[] s = succ.get(v);
                if (edgeIndex[v] < s.length) {
                    int w = s[edgeIndex[v]++];
                    if (index[w] < 0) {
                        index[w] = low[w] = counter++;
                        stack[sp++] = w;
                        onStack[w] = true;
                        edgeIndex[w] = 0;
                        callStack[csp++] = w;
                    } else if (onStack[w]) {
                        low[v] = Math.min(low[v], index[w]);
                    }
                } else {
                    csp--;
                    if (csp > 0) {
                        int parent = callStack[csp - 1];
                        low[parent] = Math.min(low[parent], low[v]);
                    }
                    if (low[v] == index[v]) {
                        int w;
                        do {
                            w = stack[--sp];
                            onStack[w] = false;
                            component[w] = comps;
                        } while (w != v);
                        comps++;
                    }
                }
            }
        }
        return comps;
    }
}
