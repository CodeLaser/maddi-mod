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

package io.codelaser.maddi.modification.link.impl;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.variable.Link;
import io.codelaser.maddi.modification.prepwork.variable.Links;

/**
 * Measurement only, gate {@code COLLAPSEPROBE} (presence): what "collapse instead of delete" would keep at the export
 * of a summary (convergence-in-call-cycles.adoc, design rule "abstraction collapses, it does not delete"). It changes
 * nothing in the analysis.
 * <p>
 * Today the export deletes a link with an end that is a face of a created object ({@code oc:N.f}) or that goes round a
 * field cycle, and a modified or assigned variable that goes round a field cycle. Collapse would rewrite such an end
 * onto a name that stays: the face onto its marker {@code oc:N}, the cycling path onto its longest prefix that does
 * not go round. For every deleted link the probe computes that collapsed pair and classifies it:
 * <ul>
 *     <li><em>new</em>: the summary holds no link between the two collapsed ends; collapse adds a fact (counted once
 *     per distinct pair);</li>
 *     <li><em>absorbed</em>: the summary already links the two; collapse adds at most a weaker nature to a pair it has;</li>
 *     <li><em>trivial</em>: both ends collapse onto the same variable; nothing to keep;</li>
 *     <li><em>nested</em>: the offending variable sits inside an index, not on the end's own scope chain; collapse
 *     would need a deeper rewrite.</li>
 * </ul>
 * Values are kept per method, of its last link computation, so the report describes the summaries the run ended
 * with; the cumulative counts over all computations come with it. What the probe cannot see: what the new facts
 * would derive in the callers that import them.
 */
public final class CollapseProbe {
    // settable for tests
    public static boolean ON = System.getenv("COLLAPSEPROBE") != null;

    private CollapseProbe() {
    }

    // indexes into a method's row
    private static final int KEPT = 0, DEL_OC = 1, DEL_CYCLE = 2, NEW = 3, ABSORBED = 4, TRIVIAL = 5, NESTED = 6,
            MOD_DEL = 7, MOD_NEW = 8, ASSIGNED_DEL = 9, ASSIGNED_NEW = 10, WIDTH = 11;
    private static final String[] NAMES = {"kept links", "deleted (oc face)", "deleted (field cycle)",
            "collapse: new pairs", "collapse: absorbed", "collapse: trivial", "collapse: nested",
            "modified deleted", "modified: new prefixes", "assigned deleted", "assigned: new prefixes"};

    private static final Map<String, long[]> LAST = new ConcurrentHashMap<>();
    private static final LongAdder[] CUMULATIVE = new LongAdder[WIDTH];
    private static final LongAdder COMPUTATIONS = new LongAdder();

    static {
        for (int i = 0; i < WIDTH; i++) CUMULATIVE[i] = new LongAdder();
    }

    /** One method's export, collected by {@link LinkComputerImpl}; {@link #commit()} records it. */
    public static final class Export {
        private final String method;
        private final long[] row = new long[WIDTH];

        private Export(String method) {
            this.method = method;
        }

        /**
         * One place of the summary (the return value, a parameter): {@code full} before the export's deletions,
         * {@code kept} after.
         */
        public void links(Links full, Links kept) {
            Set<Link> keptSet = new HashSet<>();
            Set<List<Variable>> keptPairs = new HashSet<>();
            if (kept != null) {
                for (Link l : kept) {
                    keptSet.add(l);
                    keptPairs.add(pair(l.from(), l.to()));
                }
            }
            row[KEPT] += keptSet.size();
            if (full == null) return;
            Set<List<Variable>> newPairs = new HashSet<>();
            for (Link l : full) {
                if (keptSet.contains(l)) continue;
                boolean oc = l.from().variableStreamDescend().anyMatch(LinkComputerImpl::isFaceOfObjectCreation)
                             || l.to().variableStreamDescend().anyMatch(LinkComputerImpl::isFaceOfObjectCreation);
                boolean cycle = l.from().variableStreamDescend().anyMatch(LinkComputerImpl::goesRoundAFieldCycle)
                                || l.to().variableStreamDescend().anyMatch(LinkComputerImpl::goesRoundAFieldCycle);
                if (!oc && !cycle) continue; // removed by another rule of the export, not by deletion
                row[oc ? DEL_OC : DEL_CYCLE]++;
                Variable from = collapse(l.from());
                Variable to = collapse(l.to());
                if (from == null || to == null) {
                    row[NESTED]++;
                } else if (from.equals(to)) {
                    row[TRIVIAL]++;
                } else {
                    List<Variable> p = pair(from, to);
                    if (keptPairs.contains(p)) row[ABSORBED]++;
                    else newPairs.add(p);
                }
            }
            row[NEW] += newPairs.size();
        }

        /** The modified set ({@code modified} true) or the assigned set: {@code full} before the bound, {@code kept} after. */
        public void variables(boolean modified, Set<Variable> full, Set<Variable> kept) {
            Set<Variable> newPrefixes = new HashSet<>();
            int deleted = 0;
            for (Variable v : full) {
                if (kept.contains(v) || !LinkComputerImpl.goesRoundAFieldCycle(v)) continue;
                deleted++;
                Variable prefix = boundedPrefix(v);
                if (prefix != null && !kept.contains(prefix)) newPrefixes.add(prefix);
            }
            row[modified ? MOD_DEL : ASSIGNED_DEL] += deleted;
            row[modified ? MOD_NEW : ASSIGNED_NEW] += newPrefixes.size();
        }

        public void commit() {
            LAST.put(method, row);
            COMPUTATIONS.increment();
            for (int i = 0; i < WIDTH; i++) CUMULATIVE[i].add(row[i]);
        }
    }

    public static Export export(String method) {
        return new Export(method);
    }

    private static List<Variable> pair(Variable a, Variable b) {
        return List.of(a, b);
    }

    /*
     The collapsed name of one end: a face of a created object becomes its marker, a path that goes round a field
     cycle its longest prefix that does not. Null when the offending variable is not on the end's own scope chain
     (an index), which collapse at this level cannot rewrite.
     */
    private static Variable collapse(Variable v) {
        Variable w = v;
        if (LinkComputerImpl.isFaceOfObjectCreation(w)) w = Util.primary(w);
        if (LinkComputerImpl.goesRoundAFieldCycle(w)) w = boundedPrefix(w);
        if (w == null) return null;
        boolean nested = w.variableStreamDescend().anyMatch(x -> LinkComputerImpl.isFaceOfObjectCreation(x)
                                                                  || LinkComputerImpl.goesRoundAFieldCycle(x));
        return nested ? null : w;
    }

    // the longest prefix on the scope chain that does not go round a field cycle
    private static Variable boundedPrefix(Variable v) {
        Variable w = v;
        while (w != null && LinkComputerImpl.goesRoundAFieldCycle(w)) {
            w = w instanceof FieldReference fr ? fr.scopeVariable() : null;
        }
        return w;
    }

    /** The sums over the methods' last computations, by the names of the report. */
    public static Map<String, Long> totals() {
        Map<String, Long> map = new java.util.LinkedHashMap<>();
        for (int i = 0; i < WIDTH; i++) {
            final int k = i;
            map.put(NAMES[i], LAST.values().stream().mapToLong(r -> r[k]).sum());
        }
        return map;
    }

    public static String report() {
        long[] sum = new long[WIDTH];
        int affected = 0;
        for (long[] row : LAST.values()) {
            boolean any = false;
            for (int i = 0; i < WIDTH; i++) {
                sum[i] += row[i];
                if (i != KEPT && row[i] > 0) any = true;
            }
            if (any) affected++;
        }
        StringBuilder sb = new StringBuilder("COLLAPSEPROBE report: ").append(LAST.size()).append(" methods, ")
                .append(affected).append(" with a deletion; ").append(COMPUTATIONS.sum()).append(" computations");
        for (int i = 0; i < WIDTH; i++) {
            sb.append("\nCOLLAPSEPROBE ").append(NAMES[i]).append(": ").append(sum[i])
                    .append(" (cumulative ").append(CUMULATIVE[i].sum()).append(')');
        }
        List<Map.Entry<String, long[]>> top = new ArrayList<>(LAST.entrySet());
        top.removeIf(e -> e.getValue()[NEW] + e.getValue()[MOD_NEW] + e.getValue()[ASSIGNED_NEW] == 0);
        top.sort(Comparator.comparingLong((Map.Entry<String, long[]> e) -> -(e.getValue()[NEW]
                + e.getValue()[MOD_NEW] + e.getValue()[ASSIGNED_NEW])).thenComparing(Map.Entry::getKey));
        for (Map.Entry<String, long[]> e : top.subList(0, Math.min(25, top.size()))) {
            long[] r = e.getValue();
            sb.append("\nCOLLAPSEPROBE top ").append(e.getKey()).append(": kept ").append(r[KEPT])
                    .append(", deleted ").append(r[DEL_OC]).append(" oc + ").append(r[DEL_CYCLE]).append(" cycle")
                    .append(", new ").append(r[NEW]).append(", absorbed ").append(r[ABSORBED])
                    .append(", modified new ").append(r[MOD_NEW]).append(", assigned new ").append(r[ASSIGNED_NEW]);
        }
        return sb.toString();
    }

    public static void reset() {
        LAST.clear();
        COMPUTATIONS.reset();
        for (LongAdder a : CUMULATIVE) a.reset();
    }
}
