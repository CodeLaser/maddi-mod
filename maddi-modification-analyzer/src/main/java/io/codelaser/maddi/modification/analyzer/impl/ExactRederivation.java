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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.codelaser.maddi.cst.api.analysis.PropertyValueMap;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.impl.analysis.AnalysisAccessRecorder;
import io.codelaser.maddi.modification.analyzer.impl.DerivedScopeMeasure.Acc;
import io.codelaser.maddi.modification.analyzer.impl.DerivedScopeMeasure.SlotKey;
import io.codelaser.maddi.modification.analyzer.impl.DerivedScopeMeasure.Unit;

/**
 * Gate {@code DERIVEDSCOPE=1}, maddi-mod#271 step 2: the re-derivation after a MODREACH round (after the first) that
 * weakened, scoped by what the units of the analysis actually read, instead of clearing the derived family of the
 * whole order.
 * <p>
 * A unit (a method's link computation, a field's or a type's analyzers, the abstract-method fold of one method; see
 * {@link DerivedScopeMeasure}) has the slots it read and the slots it wrote since the last clear. Unit C precedes unit
 * D when D read a slot C wrote; the strongly connected components of that graph are re-derived as a whole.
 * <ul>
 * <li>Seeds: the units that read a slot the MODREACH pass changed, or wrote one that it overwrote, or that have no
 * usable recording. Their components are cleared: every derived-family slot their units wrote is removed, as the full
 * clear removes it, and the units' elements run.</li>
 * <li>After each pass, a unit that wrote a slot wakes every reader whose recorded value of that slot is not its value
 * now. A reader in a cleared component runs again; a reader in a component not yet cleared has that component cleared
 * and run. A slot that comes back with the value its readers saw wakes nobody: the cut-off between components.</li>
 * <li>When the worklist is dry, a cleared slot that did not come back wakes its readers the same way; then the full
 * verification pass certifies, as after every re-derivation. Any change it still finds is a scoping miss, logged.</li>
 * </ul>
 */
final class ExactRederivation {
    private static final Logger LOGGER = LoggerFactory.getLogger(ExactRederivation.class);

    private final Set<String> keys;
    private final Function<Info, Info> toOrder;
    private final List<Unit> units = new ArrayList<>();
    private final Map<Unit, Integer> index = new HashMap<>();
    private final List<Integer> componentOf = new ArrayList<>();
    private final List<List<Integer>> members = new ArrayList<>();
    private final List<Boolean> cleared = new ArrayList<>();
    private final Map<Info, List<Integer>> unitsOfElement = new HashMap<>();
    private final Map<SlotKey, Set<Integer>> readers = new HashMap<>();
    private final Map<SlotKey, Object> last = new HashMap<>();
    private final Set<SlotKey> clearedSlots = new HashSet<>();
    private final Map<Integer, Map<SlotKey, Object>> wokenFor = new HashMap<>();
    private final Set<SlotKey> boundary = new HashSet<>();
    private final int initialComponents;
    private int seeds;
    private int componentsCleared;
    private int unitsCleared;
    private int slotsCleared;
    private int wakes;
    private int passes;
    private int missed;
    private int missTraced;

    private ExactRederivation(Set<String> keys, Function<Info, Info> toOrder) {
        this.keys = keys;
        this.toOrder = toOrder;
        DerivedScopeMeasure.UNITS.forEach((u, _) -> {
            index.put(u, units.size());
            units.add(u);
        });
        int n = units.size();
        for (int i = 0; i < n; i++) {
            Acc acc = acc(i);
            for (SlotKey sk : acc.inputs.keySet()) readers.computeIfAbsent(sk, _ -> new HashSet<>()).add(i);
            for (SlotKey sk : acc.outputs) last.put(sk, now(sk));
            element(i);
        }
        List<int[]> succ = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            Set<Integer> s = new HashSet<>();
            for (SlotKey sk : acc(i).outputs) {
                Set<Integer> rs = readers.get(sk);
                if (rs != null) for (int j : rs) if (j != i) s.add(j);
            }
            succ.add(s.stream().mapToInt(Integer::intValue).toArray());
        }
        int[] component = new int[n];
        initialComponents = DerivedScopeMeasure.tarjan(succ, component);
        for (int c = 0; c < initialComponents; c++) {
            members.add(new ArrayList<>());
            cleared.add(false);
        }
        for (int i = 0; i < n; i++) {
            componentOf.add(component[i]);
            members.get(component[i]).add(i);
        }
    }

    /** right after a MODREACH round that weakened: clear the seeded components; the elements to run first */
    static ExactRederivation start(Set<String> keys, Function<Info, Info> toOrder, Set<Info> out) {
        ExactRederivation x = new ExactRederivation(keys, toOrder);
        Map<SlotKey, Object> before = DerivedScopeMeasure.beforeModReach;
        DerivedScopeMeasure.beforeModReach = null;
        Set<Integer> seeded = new LinkedHashSet<>();
        for (int i = 0; i < x.units.size(); i++) {
            Acc acc = x.acc(i);
            boolean seed = acc.unusable != null;
            if (!seed && before != null) {
                for (SlotKey sk : acc.inputs.keySet()) {
                    if (before.containsKey(sk) && !same(sk, before.get(sk), now(sk))) {
                        seed = true;
                        break;
                    }
                }
                if (!seed) {
                    for (SlotKey sk : acc.outputs) {
                        if (before.containsKey(sk) && !same(sk, before.get(sk), now(sk))) {
                            seed = true;
                            break;
                        }
                    }
                }
            }
            if (before == null) seed = true; // no snapshot: nothing to scope by
            if (seed) {
                x.seeds++;
                seeded.add(x.componentOf.get(i));
            }
        }
        for (int c : seeded) x.clearComponent(c, out);
        LOGGER.info("DERIVEDSCOPE exact: {} units in {} components; {} seed units; cleared {} components, {} units, {} "
                    + "slots; {} elements to run", x.units.size(), x.initialComponents, x.seeds, x.componentsCleared,
                x.unitsCleared, x.slotsCleared, out.size());
        return x;
    }

    /** after a pass of the re-derivation over these elements: the elements to run next */
    Set<Info> afterPass(List<Info> ran) {
        passes++;
        registerNewUnits();
        Set<Info> next = new LinkedHashSet<>();
        List<Integer> ranUnits = new ArrayList<>();
        for (Info e : ran) {
            List<Integer> us = unitsOfElement.get(e);
            if (us != null) ranUnits.addAll(us);
        }
        // the readers index follows what the units read now
        for (int i : ranUnits) {
            for (SlotKey sk : acc(i).inputs.keySet()) readers.computeIfAbsent(sk, _ -> new HashSet<>()).add(i);
        }
        Set<SlotKey> candidates = new HashSet<>();
        for (int i : ranUnits) {
            for (SlotKey sk : acc(i).outputs) {
                candidates.add(sk);
                Object now = now(sk);
                // a slot not seen at the round may be on an owner the computation created (an expression's analysis,
                // rebuilt by every run of the Kotlin delegating constructor's links): new each pass, it re-ran its unit
                // forever, and kept every such owner. Its readers are woken below; only a slot seen at the round
                // re-runs its own unit
                if (!last.containsKey(sk)) continue;
                if (!same(sk, last.get(sk), now)) {
                    if (TRACE || TRACE_VERIFY && verifyPass && missTraced++ < 300) {
                        LOGGER.info("DERIVEDSCOPE exact pass {}: {} wrote {} of {}: {} -> {}", passes, units.get(i),
                                AnalysisAccessRecorder.nameOf(sk.key()), sk.owner(), abbreviate(last.get(sk)),
                                abbreviate(now));
                    }
                    last.put(sk, now);
                    // a unit refining its own output (a recursive summary) runs again, as the worklist does
                    Info e = element(i);
                    if (e != null) next.add(e);
                }
            }
        }
        wake(candidates, next, false);
        verifyPass = false;
        return next;
    }

    /** the worklist is dry: a cleared slot that did not come back wakes its readers */
    Set<Info> whenDry() {
        Set<Info> next = new LinkedHashSet<>();
        // a copy: clearing a component while waking adds to the cleared slots
        List<SlotKey> slots = new ArrayList<>(clearedSlots);
        slots.addAll(boundary);
        boundary.clear();
        wake(slots, next, true);
        return next;
    }

    /** the full verification pass after the worklist found changes: the scope missed them */
    void verificationFound(int changes, Set<Info> where) {
        missed += changes;
        verifyPass = true;
        LOGGER.info("DERIVEDSCOPE exact: the verification pass found {} change(s) outside the scope, in {}", changes,
                where.stream().map(Info::fullyQualifiedName).sorted().limit(12).toList());
    }

    String summary() {
        return seeds + " seed units, " + componentsCleared + " of " + initialComponents + " components cleared ("
               + unitsCleared + " of " + units.size() + " units, " + slotsCleared + " slots), " + wakes + " wakes, "
               + passes + " passes, " + missed + " change(s) found by verification";
    }

    /*
     A reader in a component not yet cleared is woken only when the worklist is dry (cross): before that, the slot may
     still be on its way through intermediate values. Comparing after every pass pulled in clean components for values
     that did not last: on Guava's second round, 385 seeded components grew to 4,690 in 81 passes.
     */
    private void wake(java.util.Collection<SlotKey> slots, Set<Info> next, boolean cross) {
        for (SlotKey sk : slots) {
            Set<Integer> rs = readers.get(sk);
            if (rs == null) continue;
            Object now = now(sk);
            for (int r : rs) {
                Acc ra = acc(r);
                if (!ra.inputs.containsKey(sk) || same(sk, ra.inputs.get(sk), now)) continue;
                // once per value: a run that stores no new recording (a link-cache hit, a degraded computation) leaves
                // the recorded value as it was, and woke its unit every pass (TestKotlinAnalyzerDegradedCompanion)
                Map<SlotKey, Object> seen = wokenFor.computeIfAbsent(r, _ -> new HashMap<>());
                if (seen.containsKey(sk) && same(sk, seen.get(sk), now)) continue;
                seen.put(sk, now);
                int c = componentOf.get(r);
                if (cleared.get(c)) {
                    Info e = element(r);
                    if (e != null && next.add(e)) wakes++;
                } else if (cross) {
                    clearComponent(c, next);
                } else {
                    seen.remove(sk); // not woken yet: compare again when dry
                    boundary.add(sk);
                }
            }
        }
    }

    private void clearComponent(int c, Set<Info> out) {
        if (cleared.get(c)) return;
        cleared.set(c, true);
        componentsCleared++;
        for (int i : members.get(c)) {
            Unit u = units.get(i);
            for (SlotKey sk : acc(i).outputs) {
                if (!keys.contains(AnalysisAccessRecorder.nameOf(sk.key()))) continue;
                if (sk.owner() instanceof PropertyValueMap pvm) {
                    Object key = sk.key();
                    pvm.removeIf(p -> p == key);
                    clearedSlots.add(sk);
                    slotsCleared++;
                }
            }
            // its recordings start again with the unit, as after the full clear
            DerivedScopeMeasure.UNITS.put(u, new Acc());
            unitsCleared++;
            Info e = element(i);
            if (e != null) out.add(e);
        }
    }

    // a unit that first ran in the re-derivation: its own component, re-derived from the start
    private void registerNewUnits() {
        for (Unit u : DerivedScopeMeasure.UNITS.keySet()) {
            if (index.containsKey(u)) continue;
            int i = units.size();
            index.put(u, i);
            units.add(u);
            int c = members.size();
            members.add(new ArrayList<>(List.of(i)));
            cleared.add(true);
            componentOf.add(c);
            element(i);
        }
    }

    private Info element(int i) {
        Unit u = units.get(i);
        Info e = toOrder.apply(u.info());
        if (e != null) {
            List<Integer> us = unitsOfElement.computeIfAbsent(e, _ -> new ArrayList<>());
            if (us.isEmpty() || us.getLast() != i && !us.contains(i)) us.add(i);
        }
        return e;
    }

    private Acc acc(int i) {
        Acc acc = DerivedScopeMeasure.UNITS.get(units.get(i));
        return acc == null ? EMPTY : acc;
    }

    private static final Acc EMPTY = new Acc();
    // diagnostic: every slot a re-derivation pass changed
    // DERIVEDSCOPETRACE=verify: only the changes of a verification pass that found some (the scoping misses)
    private static final String TRACE_MODE = System.getenv("DERIVEDSCOPETRACE");
    private static final boolean TRACE = TRACE_MODE != null && !"verify".equals(TRACE_MODE);
    private static final boolean TRACE_VERIFY = TRACE_MODE != null;
    private boolean verifyPass;

    private static String abbreviate(Object o) {
        String s = String.valueOf(o);
        return s.length() > 200 ? s.substring(0, 200) + "..." : s;
    }

    private static Object now(SlotKey sk) {
        return AnalysisAccessRecorder.now(sk.owner(), sk.key());
    }

    private static boolean same(SlotKey sk, Object a, Object b) {
        return DerivedScopeMeasure.sameOrBothAbsent(sk, a, b);
    }
}
