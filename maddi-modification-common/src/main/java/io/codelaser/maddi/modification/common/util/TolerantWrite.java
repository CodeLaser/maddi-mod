package io.codelaser.maddi.modification.common.util;

import io.codelaser.maddi.cst.api.analysis.Property;
import io.codelaser.maddi.cst.api.analysis.PropertyValueMap;
import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.impl.analysis.AnalysisAccessRecorder;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Iteration-tolerant property write. The controlled-overwrite policy only allows strengthening (e.g.
 * unmodified false→true, @Mutable→@FinalFields); an attempted WEAKENING across analyzer iterations (a premature
 * optimistic conclusion contradicted once callee summaries on a call cycle become available) threw and — under
 * per-element fault isolation — cost the element its whole analysis, while still leaving the stale strong value
 * in place. This helper keeps the stronger existing value and logs, which strictly dominates the crash.
 * <p>
 * OPEN DESIGN QUESTION (real-world corpus, timefold-solver): whether the iterating analyzer should instead allow
 * the weakening direction for the evidence-accumulating properties (UNMODIFIED_*, NON_MODIFYING_METHOD,
 * IMMUTABLE_TYPE), making 'modified'/'@Mutable' absorbing. That changes verdicts and is not decided here.
 */
public final class TolerantWrite {
    private static final Logger LOGGER = LoggerFactory.getLogger(TolerantWrite.class);

    private TolerantWrite() {
    }

    // convergence diagnosis: successful (value-changing) writes per property key, reset per iteration by the
    // iterating analyzer. Covers every setAllowControlledOverwrite in link+analyzer (they all route through
    // here); plain set() sites (write-once) do not oscillate and are not counted.
    private static final ConcurrentHashMap<String, LongAdder>
            CHANGES = new ConcurrentHashMap<>();

    public static Map<String, Long> changeCounts() {
        Map<String, Long> result = new TreeMap<>();
        CHANGES.forEach((k, v) -> result.put(k, v.sum()));
        return result;
    }

    public static void resetChangeCounts() {
        CHANGES.clear();
        REFUSED_DOWNGRADES.clear();
    }

    // certification blind spot (PLAN-modification-reachability §9): a REFUSED downgrade returns false =
    // "no change" = invisible to the verification passes, so a fixpoint can certify prematurely-frozen
    // optimistic values. Count refusals per property so the iterating analyzer can surface (and, under
    // STRICTCERT=1, refuse) such a certification.
    private static final ConcurrentHashMap<String, LongAdder>
            REFUSED_DOWNGRADES = new ConcurrentHashMap<>();

    public static Map<String, Long> refusedDowngrades() {
        Map<String, Long> result = new TreeMap<>();
        REFUSED_DOWNGRADES.forEach((k, v) -> result.put(k, v.sum()));
        return result;
    }

    /** convergence diagnosis for write sites that do not go through this class (plain set() + counter) */
    /**
     * Prefix of a {@link #count counted} key that is a per-iteration output recomputed on a re-materialized body,
     * not a converging property: the iterating analyzer reports such counts apart from the property changes.
     */
    public static final String RECOMPUTED = "recomputed:";

    public static void count(String key) {
        CHANGES.computeIfAbsent(key, _ -> new LongAdder()).increment();
    }

    /**
     * Write-once {@code set()} with the same diagnosis/worklist bookkeeping as the controlled-overwrite path.
     * Without target attribution here, the worklist missed dependents of the abstract-method batch's decisions
     * (run13: 138 verdicts more conservative than the full-re-analysis baseline).
     */
    public static <V extends Value> void setOnce(PropertyValueMap analysis, Property property, V value,
                                                 Object context) {
        traceOutside(property, context);
        if (MODIFICATION_FROZEN && MODIFICATION_PROPERTIES.contains(property.key())) return;
        String propBefore = propBefore(analysis, property, context);
        analysis.set(property, value);
        if (propBefore != null) LOGGER.info("PROPTRACE once {} {}: {} -> {}", context, property.key(), propBefore, value);
        CHANGES.computeIfAbsent(property.key(), _ -> new LongAdder()).increment();
        if (context != null && !(context instanceof String) && !INTERNAL_PROPERTIES.contains(property.key())) {
            CHANGED_TARGETS.add(context);
        }
    }

    /*
     EXPERIMENT (CodeLaser/maddi-mod#158), gate LATESTWINSCOUNTS (presence). PropertyValueMap.overwrite reports
     '!value.equals(previous)'. Where the value's equals() is key-only (methodLinks, a field's links) and the write
     replaces an equal value with other content, that is false: the value is replaced, the pass does not count a
     change, and the target's dependents are not woken. A verification pass then certifies while summaries still
     move (guava's TypeResolver group). With the gate, such a replacement is a change. Off until measured.
     */
    private static final boolean LATEST_WINS_COUNTS = System.getenv("LATESTWINSCOUNTS") != null;

    /** Bookkeeping for a deliberate overwrite made outside this class: counts it and wakes the target's dependents. */
    /**
     * The write of an ANALYSIS-ORDER recomputation (the method's slot in the main loop, or the link computer's
     * own doType slot): the latest computation wins over an equal-keyed stored value with different content.
     * <p>
     * The engine converges downward from a pessimistic start: an undecided callee reads DEPENDENT, a source
     * abstract method's links read {@code it.§m ≡ this.§m} before its independence is folded, and the first
     * computation of every caller carries that pessimism as EXTRA link content. The "equal primary, richer
     * wins" retention of {@link #setAllowControlledOverwrite} (introduced against the on-demand arrival-order
     * fork, docs/design/eventual-info-hierarchy.md §"The retention round") then kept that early, richer value
     * for good, and independence never re-derived upward (EC O4: {@code SwitchEntryImpl.variableStreamDoNotDescend}
     * stayed {@code @Dependent} with its callees decided {@code @Independent}). The slot recomputes in full
     * context, in analysis order, every iteration: its value is a function of the current state, not of the
     * arrival pattern, so it may replace the stored one in either direction. On-demand writes (recurseMethod,
     * a lambda's per-touch recomputation) keep the richer-wins rule: their context varies per toucher.
     * <p>
     * A different key (other primaries) still goes through the ordinary rules, including the refusal of a
     * growing modified set ({@code overwriteAllowed}).
     *
     * @return true when the stored value changed (counted, and the context is a changed target)
     */
    public static <V extends Value> boolean setLatestWins(PropertyValueMap analysis,
                                                          Property property,
                                                          V value,
                                                          Object context) {
        String traceBefore;
        synchronized (analysis) {
            boolean unread = mergedWrites && analysis instanceof AnalysisAccessRecorder.Owner;
            V current = stored(analysis, property, value, unread);
            if (current == null || !current.equals(value)) {
                return setAllowControlledOverwrite(analysis, property, value, context);
            }
            if (current == value || current.sameContent(value)) {
                if (unread) analysis.haveAnalyzedValueFor(property); // nothing is written: the old value is an input
                return false;
            }
            traceBefore = MLTRACE ? String.valueOf(current) : null;
            if (RETAINTRACE) System.out.println("RT latest " + context);
            String propBefore = propTraced(context) ? String.valueOf(current) : null;
            if (!analysis.overwrite(property, value) && !LATEST_WINS_COUNTS) return false;
            if (propBefore != null) LOGGER.info("PROPTRACE latest {} {}: {} -> {}", context, property.key(), propBefore, value);
        }
        CHANGES.computeIfAbsent(property.key(), _ -> new LongAdder()).increment();
        if (context != null && !(context instanceof String) && !INTERNAL_PROPERTIES.contains(property.key())) {
            CHANGED_TARGETS.add(context);
        }
        if (traceBefore != null) {
            LOGGER.info("MLTRACE latest {}\n  old={}\n  new={}", context, traceBefore, value);
        }
        return true;
    }

    /*
     A value written with a plain overwrite that dependents read: counted, and the context is a changed target, so
     that the worklist re-analyses the readers (maddi-mod #224: the modification causes, whose set value has no
     equality of its own; LinkComputerImpl compares the contents).
     */
    public static void markChanged(Property property, Object context) {
        CHANGES.computeIfAbsent(property.key(), _ -> new LongAdder()).increment();
        if (context != null && !(context instanceof String) && !INTERNAL_PROPERTIES.contains(property.key())) {
            CHANGED_TARGETS.add(context);
        }
    }

    // element-INTERNAL (statement-level) properties: their changes are invisible to dependents and must not
    // propagate through the worklist (a ParameterInfo context can reach here via UNMODIFIED_VARIABLE)
    private static final Set<String> INTERNAL_PROPERTIES =
            Set.of("unmodifiedVariable", "structurallyUnmodifiedVariable", "downcastVariable",
                    "variablesLinkedToObject", "linkedVariablesArguments");

    // worklist support: the targets (Info / ParameterInfo contexts) of value-CHANGING writes this iteration.
    // Captures writes that land on an element OTHER than the one currently being processed (the link computer's
    // on-demand recursion writing a callee's METHOD_LINKS) — counter-delta attribution alone misses those.
    private static final Set<Object> CHANGED_TARGETS =
            Collections.synchronizedSet(new HashSet<>());

    public static Set<Object> changedTargets() {
        synchronized (CHANGED_TARGETS) {
            return new HashSet<>(CHANGED_TARGETS);
        }
    }

    public static void resetChangedTargets() {
        CHANGED_TARGETS.clear();
    }

    // gate MLTRACE=1: log old->new on every value-CHANGING methodLinks write of an existing value. Diagnostic
    // for the non-idempotent summary tail (~36 methods rewrite their methodLinks on every full pass over a
    // settled state, blocking certification); the value diff shows which slot/face is unstable.
    private static final boolean MLTRACE = System.getenv("MLTRACE") != null;

    // PROPTRACE=<substring>[,<substring>...]: log every write that changes a property of an element whose name
    // contains one of the substrings, and every refused downgrade on it, with the old and the new value (#271)
    private static final String[] PROP_TRACE = System.getenv("PROPTRACE") == null ? null
            : System.getenv("PROPTRACE").split(",");

    private static boolean propTraced(Object context) {
        if (PROP_TRACE == null || context == null) return false;
        String s = String.valueOf(context);
        for (String t : PROP_TRACE) if (s.contains(t)) return true;
        return false;
    }

    private static String propBefore(PropertyValueMap analysis, Property property, Object context) {
        if (!propTraced(context)) return null;
        Value current = analysis.getOrNull(property, Value.class); // getOrDefault asserts that there is a default
        return current == null ? "<absent>" : String.valueOf(current);
    }

    // gate RETAINTRACE=1 (bistability forensics, docs/design/eventual-info-hierarchy.md §"The trace round"):
    // the composed dogfood's 24↔10 flip happens with byte-identical engine event traces — the divergence
    // is WHICH equals()-equal value/instance is RETAINED. Log, for methodLinks: (a) every FIRST write
    // per element ("RT first"), because presence/absence of methodLinks on the statement translate()
    // methods is where the two worlds visibly fork; (b) every equal-value keep where the incoming object
    // is a DIFFERENT INSTANCE ("RT keepEq"), with both toStrings only when they differ. Diffing two runs'
    // RETAINTRACE streams names the first divergent retention decision.
    private static final boolean RETAINTRACE = System.getenv("RETAINTRACE") != null;

    // gate UNMODOWN=1: allow the true->false / weakening direction for the evidence-accumulating modification
    // properties (see the downgrade branch below); OFF by default pending the verdict A/B
    private static final boolean UNMODOWN = System.getenv("UNMODOWN") != null;
    private static final Set<String> EVIDENCE_ACCUMULATING = Set.of(
            "unmodifiedVariable", "unmodifiedParameter", "unmodifiedField", "nonModifyingMethod",
            "structurallyUnmodifiedVariable", "structurallyUnmodifiedParameter", "structurallyUnmodifiedField",
            "structurallyNonModifyingMethod");

    // single-writer discipline for the modification reachability cutover (PLAN-modification-reachability
    // §14 P2.3): once the pass has written its verdicts, no other writer may touch the three element-level
    // modification properties — Bool's legal overwrite direction is FALSE->TRUE, so a re-derivation writer
    // could silently undo a pass downgrade. Set by the iterating analyzer after the pass, RESET at the
    // start of every analyze() (JVM-wide static; tests run several analyses per JVM).
    private static volatile boolean MODIFICATION_FROZEN;
    private static final Set<String> MODIFICATION_PROPERTIES = Set.of(
            "unmodifiedParameter", "unmodifiedField", "nonModifyingMethod",
            // their structural twins (#25), written by the same pass
            "structurallyUnmodifiedParameter", "structurallyUnmodifiedField", "structurallyNonModifyingMethod");

    // diagnostic, MODWRITETRACE: who writes a modification property outside IteratingAnalyzer.analyze(), where the
    // freeze of the analysis before may or may not still be set (the first 12 distinct call sites, with the state)
    private static final boolean MODWRITETRACE = System.getenv("MODWRITETRACE") != null;
    private static volatile boolean OUTSIDE_ANALYZE = true;
    private static final Set<String> TRACED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public static void insideAnalyze(boolean inside) {
        OUTSIDE_ANALYZE = !inside;
    }

    private static void traceOutside(Property property, Object context) {
        if (!MODWRITETRACE || !OUTSIDE_ANALYZE || !MODIFICATION_PROPERTIES.contains(property.key())) return;
        StackTraceElement[] st = Thread.currentThread().getStackTrace();
        StringBuilder sb = new StringBuilder();
        for (int i = 3; i < Math.min(st.length, 14); i++) sb.append("\n    at ").append(st[i]);
        String key = sb.toString();
        if (TRACED.size() < 12 && TRACED.add(key)) {
            org.slf4j.LoggerFactory.getLogger(TolerantWrite.class).info("MODWRITETRACE {} on {} outside analyze, "
                    + "frozen={}{}", property.key(), context, MODIFICATION_FROZEN, key);
        }
    }

    public static void freezeModificationProperties() {
        MODIFICATION_FROZEN = true;
    }

    public static void unfreezeModificationProperties() {
        MODIFICATION_FROZEN = false;
    }

    public static boolean modificationPropertiesFrozen() {
        return MODIFICATION_FROZEN;
    }

    /*
     CodeLaser/maddi-mod#285, opt-in gate MERGEDWRITES. The check of the old value before a write counted as a read of
     the link cache's recording; followed by the write, it made the recording "reproduced", hence unusable: after the
     first computation of a method, whose variables have no verdict yet, and after each one that raises a verdict.
     A write that goes through leaves the new value, whatever was there, and repeated with the same value it changes
     nothing. So the value left behind, which the recording keeps for a written slot, is all that has to be checked.
     When it does not go through (refused, or nothing to change), the old value is an input, and the ordinary path
     reads it; so does the richer-wins retention of an equal value. A computation that uses the old value to make the
     new one has read it itself.
     */
    public static volatile boolean mergedWrites = System.getenv("MERGEDWRITES") != null; // settable for tests

    // under the caller's lock on the map; null when there is no value; unread: not recorded
    @SuppressWarnings("unchecked")
    private static <V extends Value> V stored(PropertyValueMap analysis, Property property, V value, boolean unread) {
        if (unread) return (V) ((AnalysisAccessRecorder.Owner) analysis).peek(property);
        return analysis.haveAnalyzedValueFor(property) ? analysis.getOrDefault(property, value) : null;
    }

    // under the caller's lock on the map; true when the value was written
    private static boolean mergeUnread(PropertyValueMap analysis, Property property, Value value) {
        if (!(analysis instanceof AnalysisAccessRecorder.Owner owner)) return false;
        Value current = (Value) owner.peek(property);
        if (current != null && (current.equals(value) || !current.overwriteAllowed(value))) return false;
        analysis.overwrite(property, value);
        return true;
    }

    public static <V extends Value> boolean setAllowControlledOverwrite(PropertyValueMap analysis,
                                                                        Property property,
                                                                        V value) {
        return setAllowControlledOverwrite(analysis, property, value, "?");
    }

    public static <V extends Value> boolean setAllowControlledOverwrite(PropertyValueMap analysis,
                                                                        Property property,
                                                                        V value,
                                                                        Object context) {
        traceOutside(property, context);
        if (MODIFICATION_FROZEN && MODIFICATION_PROPERTIES.contains(property.key())) return false;
        boolean changed;
        String traceBefore;
        String propBefore;
        // the check-then-act below must be atomic per element map: without the lock, a concurrent write between
        // the downgrade pre-check and the set can surface the UnsupportedOperationException this guard exists
        // to prevent (which would fault-fail the element). Same monitor as PropertyValueMapImpl's own methods.
        synchronized (analysis) {
            traceBefore = MLTRACE && "methodLinks".equals(property.key())
                          && analysis.haveAnalyzedValueFor(property)
                    ? String.valueOf(analysis.getOrDefault(property, value)) : null;
            if (RETAINTRACE && "methodLinks".equals(property.key()) && !analysis.haveAnalyzedValueFor(property)) {
                System.out.println("RT first " + context);
            }
            propBefore = propBefore(analysis, property, context);
            boolean merged = mergedWrites && mergeUnread(analysis, property, value);
            if (!merged && analysis.haveAnalyzedValueFor(property)) {
                V current = analysis.getOrDefault(property, value);
                if (current != value && current.equals(value)
                    && value.strictlyRicherThan(current)) {
                    // Content-aware retention for values whose equality is deliberately key-only
                    // (methodLinks: LinksImpl equality is primary-only): an incoming value EQUAL to the
                    // current one but strictly RICHER (Value.strictlyRicherThan — e.g. rich links replacing
                    // an all-empty placeholder) overwrites it, so the retained content is a function of the
                    // value SET, not the arrival order. Without this, whichever equal value arrives first
                    // freezes — the measured fork of the composed-dogfood 24↔10 bistability
                    // (docs/design/eventual-info-hierarchy.md §"The retention round").
                    if (RETAINTRACE) System.out.println("RT upgrade " + context);
                    boolean upgraded = analysis.overwrite(property, value) || LATEST_WINS_COUNTS;
                    if (propBefore != null) {
                        LOGGER.info("PROPTRACE richer {} {}: {} -> {}", context, property.key(), propBefore, value);
                    }
                    if (upgraded) {
                        CHANGES.computeIfAbsent(property.key(), _ -> new LongAdder())
                                .increment();
                        if (context != null && !(context instanceof String) && !INTERNAL_PROPERTIES.contains(property.key())) {
                            CHANGED_TARGETS.add(context);
                        }
                    }
                    return upgraded;
                }
                if (RETAINTRACE && "methodLinks".equals(property.key())
                    && current != value && current.equals(value)) {
                    String cs = String.valueOf(current);
                    String vs = String.valueOf(value);
                    System.out.println(cs.equals(vs)
                            ? "RT keepEq " + context
                            : "RT keepEq* " + context + "\n  kept=" + cs + "\n  drop=" + vs);
                }
                if (!current.equals(value) && !current.overwriteAllowed(value)) {
                    if (UNMODOWN && EVIDENCE_ACCUMULATING.contains(property.key())) {
                        // EXPERIMENT (gate UNMODOWN=1): for the UNMODIFIED_* family, modification evidence only
                        // accumulates across iterations — 'modified' (false) is absorbing, so the legal refinement
                        // direction is true->false, OPPOSITE to Bool's default policy. Apply the downgrade.
                        LOGGER.debug("Downgrading {} {} -> {} on {}", property.key(), current, value, context);
                        boolean downgraded = analysis.overwrite(property, value);
                        if (downgraded) {
                            CHANGES.computeIfAbsent(property.key(), _ -> new LongAdder())
                                    .increment();
                            if (context != null && !(context instanceof String) && !INTERNAL_PROPERTIES.contains(property.key())) {
                                CHANGED_TARGETS.add(context);
                            }
                        }
                        return downgraded;
                    }
                    LOGGER.warn("Keeping {}={}, refusing downgrade to {} on {}", property.key(), current, value, context);
                    if (propBefore != null) {
                        LOGGER.info("PROPTRACE refused {} {}: {} -> {}", context, property.key(), propBefore, value);
                    }
                    REFUSED_DOWNGRADES.computeIfAbsent(property.key(),
                            _ -> new LongAdder()).increment();
                    return false;
                }
            }
            changed = merged || analysis.setAllowControlledOverwrite(property, value);
        }
        if (changed) {
            CHANGES.computeIfAbsent(property.key(), _ -> new LongAdder()).increment();
            if (context != null && !(context instanceof String) && !INTERNAL_PROPERTIES.contains(property.key())) {
                CHANGED_TARGETS.add(context);
            }
            if (propBefore != null) LOGGER.info("PROPTRACE set {} {}: {} -> {}", context, property.key(), propBefore, value);
            if (traceBefore != null) {
                // MLTRACE: only value-CHANGING rewrites of an EXISTING methodLinks value (first-time writes
                // are not instability)
                LOGGER.info("MLTRACE {}\n  old={}\n  new={}", context, traceBefore, value);
            }
        }
        return changed;
    }
}
