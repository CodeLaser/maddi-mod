package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.modification.common.AnalysisHelper;
import io.codelaser.maddi.modification.link.impl.translate.VariableTranslationMap;
import io.codelaser.maddi.modification.link.vf.CanonicalVirtuals;
import static io.codelaser.maddi.modification.link.impl.ExpressionVisitor.EMPTY;
import static io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.METHOD_LINKS;
import static io.codelaser.maddi.modification.prepwork.variable.impl.VariableInfoImpl.DOWNCAST_VARIABLE;
import static io.codelaser.maddi.modification.prepwork.variable.impl.VariableInfoImpl.UNMODIFIED_VARIABLE;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.codelaser.maddi.cst.api.analysis.Codec;
import io.codelaser.maddi.cst.api.analysis.Property;
import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.element.Element;
import io.codelaser.maddi.cst.api.expression.EnclosedExpression;
import io.codelaser.maddi.cst.api.expression.Cast;
import io.codelaser.maddi.cst.api.expression.And;
import io.codelaser.maddi.cst.api.expression.Assignment;
import io.codelaser.maddi.cst.api.expression.ConstructorCall;
import io.codelaser.maddi.cst.api.expression.Lambda;
import io.codelaser.maddi.cst.api.expression.Expression;
import io.codelaser.maddi.cst.api.expression.InlineConditional;
import io.codelaser.maddi.cst.api.expression.Or;
import io.codelaser.maddi.cst.api.expression.SwitchExpression;
import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.expression.NullConstant;
import io.codelaser.maddi.cst.api.expression.VariableExpression;
import io.codelaser.maddi.cst.api.info.InfoMapView;
import io.codelaser.maddi.cst.api.info.InfoOrder;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.statement.*;
import io.codelaser.maddi.cst.api.translate.TranslationMap;
import io.codelaser.maddi.cst.api.variable.*;
import io.codelaser.maddi.cst.impl.analysis.AnalysisAccessRecorder;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.graph.util.TimedLogger;
import io.codelaser.maddi.inspection.api.integration.JavaInspector;
import io.codelaser.maddi.modification.common.defaults.InheritedModification;
import io.codelaser.maddi.modification.common.defaults.ShallowMethodAnalyzer;
import io.codelaser.maddi.modification.common.util.OwnStaticState;
import io.codelaser.maddi.modification.common.util.TolerantWrite;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.link.impl.graph.DegradedAnalysisException;
import io.codelaser.maddi.modification.link.impl.graph.IncrementalFixpointEngine;
import io.codelaser.maddi.modification.link.impl.linkgraph.FollowGraph;
import io.codelaser.maddi.modification.link.impl.linkgraph.Graph;
import io.codelaser.maddi.modification.link.impl.linkgraph.LinkGraph;
import io.codelaser.maddi.modification.link.impl.localvar.IntermediateVariable;
import io.codelaser.maddi.modification.link.impl.localvar.MarkerVariable;
import io.codelaser.maddi.modification.link.impl.translate.TranslateConstants;
import io.codelaser.maddi.modification.link.vf.VirtualFieldComputer;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.VariableCauses;
import io.codelaser.maddi.modification.prepwork.variable.*;
import io.codelaser.maddi.modification.prepwork.variable.impl.LinkEndInterner;
import io.codelaser.maddi.modification.prepwork.variable.impl.LinksImpl;
import io.codelaser.maddi.modification.prepwork.variable.impl.ReturnVariableImpl;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableInfoImpl;
import io.codelaser.maddi.modification.prepwork.callgraph.LazyCacheField;

/*
convention:
The LINKS are written to each method, regardless of whether they're empty or not.
They act as a marker for computation as well.
Links of a parameter are only written when non-empty.

Synchronization: ensure that each thread runs in its own instance of this class, as we're not synchronizing.
Secondary synchronization takes place in PropertyValueMapImpl.getOrCreate().
 */

public class LinkComputerImpl implements LinkComputer, LinkComputerRecursion {
    private static final Logger LOGGER = LoggerFactory.getLogger(LinkComputerImpl.class);
    private static final TimedLogger TIMED = new TimedLogger(LOGGER, 1000L);
    private static final String GRAPH_DUMP = Gate.get("GRAPHDUMP");

    // GRAPHDUMP=<part of a method's name>[;<part>]
    static final boolean LOCAL_LEFTOVER = Gate.isSet("LOCALLEFTOVER");
    static final java.util.concurrent.atomic.AtomicLong LOCAL_LEFTOVERS = new java.util.concurrent.atomic.AtomicLong();

    static {
        if (LOCAL_LEFTOVER) java.lang.Runtime.getRuntime().addShutdownHook(new Thread(() ->
                System.out.println("LOCALLEFTOVERTOTALS " + LOCAL_LEFTOVERS.get())));
    }

    private static boolean graphDump(MethodInfo methodInfo) {
        if (GRAPH_DUMP == null) return false;
        String fqn = methodInfo.fullyQualifiedName();
        return Arrays.stream(GRAPH_DUMP.split(";")).anyMatch(fqn::contains);
    }
    private static final boolean CLOSURE_DIGEST = Gate.isSet("CLOSUREDIGEST");
    private static final boolean SV_CANON_DIGEST = Gate.isSet("SVCANONDIGEST");
    private final long degradedAtStart = DegradedAnalysisException.THROWN.get();

    // CLOSUREDIGEST: a method abandoned (work ceiling, ..., or any exception): none of its statements is compared,
    // 'A' line
    private static final boolean RAW_DIGEST = Gate.isSet("RAWDIGEST");

    private static String rawDigest(String printedEdges) {
        long h = 1125899906842597L;
        for (String line : java.util.Arrays.stream(printedEdges.split(" / |\n")).map(String::strip).sorted().toList()) {
            for (int i = 0; i < line.length(); i++) h = 31 * h + line.charAt(i);
            h = 31 * h + '\n';
        }
        return Long.toHexString(h);
    }

    private static void abandoned(MethodInfo methodInfo) {
        if (CLOSURE_DIGEST) {
            System.out.println("CLOSUREDIGEST\t" + methodInfo.fullyQualifiedName() + "\t*\t0\t0\t-\tA");
        }
    }

    public static final PropertyImpl VARIABLES_LINKED_TO_OBJECT = new PropertyImpl("variablesLinkedToObject",
            ValueImpl.VariableBooleanMapImpl.EMPTY);
    public static final boolean NO_UNION_CAUSES = Util.NO_UNION_CAUSES;
    public static final Property MODIFICATION_CAUSES = Util.MODIFICATION_CAUSES;

    // task #37 measurement (gate VL2OTIER=1): how much of the VL2O blast radius comes from
    // content-tier links (∈ ∋ ~ ⊆ ⊇ ≤ ≥ ∩ ...) vs the assignment tier (← →)? Content-tier
    // inclusion inherits modification semantics into a type-aliasing question (over-rejection
    // in extract-interface); measure before filtering.
    static final boolean VL2O_TIER = Gate.isSet("VL2OTIER");
    static final LongAdder VL2O_ASSIGNMENT_TIER = new LongAdder();
    static final LongAdder VL2O_CONTENT_TIER = new LongAdder();

    public static String vl2oTierStats() {
        return "VL2O tier stats: assignment=" + VL2O_ASSIGNMENT_TIER.sum()
               + ", content-only-adds=" + VL2O_CONTENT_TIER.sum();
    }

    public static final PropertyImpl LINKED_VARIABLES_ARGUMENTS = new PropertyImpl("linkedVariablesArguments",
            ListOfLinksImpl.EMPTY);
    /*
     The argument links of 'super(..)' / 'this(..)', on the statement (#218): read by the reachability pass only
     (ShadowModificationPass.handleBlock). Not under LINKED_VARIABLES_ARGUMENTS: the nullability walker reads that at
     every call site, and links it never had at an explicit constructor invocation changed its verdicts
     (TestTolerance, #93's 'this(new Function[] { rightMapping }, ..)').
     */
    public static final PropertyImpl LINKED_VARIABLES_SUPER_ARGUMENTS = new PropertyImpl(
            "linkedVariablesSuperArguments", ListOfLinksImpl.EMPTY);

    public record ListOfLinksImpl(List<Links> list) implements ListOfLinks {
        public static final ListOfLinks EMPTY = new ListOfLinksImpl(List.of());

        // carried onto a rewired call site (CarryDerived): each argument's Links, onto the new generation's objects;
        // see LinksImpl.rewire
        @Override
        public Value rewire(InfoMapView infoMap) {
            return new ListOfLinksImpl(list.stream().map(l -> l == null ? null : (Links) l.rewire(infoMap)).toList());
        }

        @Override
        public Codec.EncodedValue encode(Codec codec, Codec.Context context) {
            return null;
        }

        @Override
        public boolean isDefault() {
            return list.isEmpty();
        }

        @Override
        public boolean overwriteAllowed(Value newValue) {
            // TODO
            return true;
        }

        // equals sees the primaries only; the link cache (#76), and LINKCACHECHECK with it, must see the links. Under
        // ARGUMENTLINKSUNRECORDED only: before it, every other list made the recording unusable
        @Override
        public boolean sameContent(Value other) {
            if (!ExpressionVisitor.ARGUMENT_LINKS_UNRECORDED) return equals(other);
            if (!(other instanceof ListOfLinksImpl o) || o.list.size() != list.size()) return false;
            for (int i = 0; i < list.size(); i++) {
                Links mine = list.get(i);
                Links theirs = o.list.get(i);
                if (mine == null ? theirs != null : theirs == null || !mine.sameContent(theirs)) return false;
            }
            return true;
        }

        // NO strictlyRicherThan here, deliberately (docs/design/eventual-info-hierarchy.md §"The edge hunt"):
        // record equality delegates to List.equals over Links (PRIMARY-ONLY), so re-derived call-site
        // argument links with the same primaries are "equal" — but canonical-max retention has the
        // WRONG POLARITY for this value: a smeared conservative fallback (derived while the callee
        // summary was incomplete) has MORE content than the precise full-context mapping, and the set
        // of derivations seen varies per run (exploration noise), so a max over it is neither precise
        // nor deterministic. This value is element-internal per-visit scratch state, never persisted;
        // its write sites (ExpressionVisitor) use LAST-WRITE-WINS instead — the final write is the
        // settled-state derivation, identical across runs.

    }

    public interface TestVisitor {
        void visit(String statementIndex, Graph graph);
    }

    private final Options options;
    private final JavaInspector javaInspector;
    private final RecursionPrevention recursionPrevention;
    private final ShallowMethodLinkComputer shallowMethodLinkComputer;

    private final ShallowMethodAnalyzer shallowMethodAnalyzer;
    private static final boolean NO_TEMP_DROP = Gate.isSet("NOTEMPDROP");
    private final AtomicInteger propertiesChanged;
    private final AtomicInteger countSourceMethods = new AtomicInteger();
    private final VirtualFieldComputer virtualFieldComputer;
    private final TestVisitor testVisitor;

    // for testing
    public LinkComputerImpl(JavaInspector javaInspector) {
        this(javaInspector, Options.TEST, new AtomicInteger(), null);
    }

    // for testing
    public LinkComputerImpl(JavaInspector javaInspector, TestVisitor testVisitor) {
        this(javaInspector, Options.TEST, new AtomicInteger(), testVisitor);
    }

    // for testing
    public LinkComputerImpl(JavaInspector javaInspector, Options options) {
        this(javaInspector, options, new AtomicInteger(), null);
    }

    public LinkComputerImpl(JavaInspector javaInspector, Options options, AtomicInteger propertiesChanged,
                            TestVisitor testVisitor) {
        this.recursionPrevention = new RecursionPrevention(options.recurse());
        this.javaInspector = javaInspector;
        this.options = options;
        this.virtualFieldComputer = new VirtualFieldComputer(javaInspector);
        this.shallowMethodLinkComputer = new ShallowMethodLinkComputer(javaInspector.runtime(), virtualFieldComputer);
        this.shallowMethodAnalyzer = new ShallowMethodAnalyzer(javaInspector.runtime(), Element::annotations);
        this.propertiesChanged = propertiesChanged;
        this.testVisitor = testVisitor;
    }

    // parallel first iteration: LOCK on an absent METHOD_LINKS degrades to shallow (see LinkComputer)
    private volatile boolean lockComputeDisabled;

    // worklist support (see LinkComputer.recordSummaryConsumption): NOT cleared by reset() — dependencies
    // persist across iterations, and a subset iteration only re-records what it actually re-computes
    private final Map<MethodInfo, Set<MethodInfo>> consumedSummaries =
            new ConcurrentHashMap<>();

    @Override
    public void recordSummaryConsumption(MethodInfo consumer, MethodInfo consumed) {
        consumedSummaries.computeIfAbsent(consumer, _ -> ConcurrentHashMap.newKeySet())
                .add(consumed);
    }

    @Override
    public Map<MethodInfo, Set<MethodInfo>> consumedSummaries() {
        return consumedSummaries;
    }

    // ExportCollapse.OBJECT_LEVEL: the methods whose summary moved up to object level. NOT cleared by reset(): going back
    // and forth between the two forms would keep summaries from settling
    private final Set<MethodInfo> atObjectLevel = ConcurrentHashMap.newKeySet();

    private final Set<MethodInfo> settledShallow = ConcurrentHashMap.newKeySet();

    @Override
    public void settleShallow(MethodInfo methodInfo) {
        settledShallow.add(methodInfo);
    }

    @Override
    public boolean settledShallow(MethodInfo methodInfo) {
        return settledShallow.contains(methodInfo);
    }

    // CodeLaser/maddi-mod#307, see SourceMethodComputer.oldFieldValues. Settable for tests
    static volatile boolean oldFieldValue = !Gate.isSet("NOOLDFIELDVALUE");

    /*
     CodeLaser/maddi-mod#285, on by default since 2026-12-23, opt-out NOTRIPMEMORY: a method that ran into the work
     ceiling twice in a row goes straight
     to its shallow summary from then on. Each pass that finds one of its inputs changed computed it again up to the
     ceiling, for a result that is thrown away: on fernflower 8 methods, 6 to 11 times each, a third of all link work, and
     none ever came through. Twice, because the first computation may stand on the defaults of callees not yet computed.
     Settable for tests.
     */
    static volatile boolean tripMemory = !Gate.isSet("NOTRIPMEMORY");
    private static final int TRIPS_BEFORE_GIVING_UP = 2;
    private final Map<MethodInfo, Integer> tripsInARow = new ConcurrentHashMap<>();
    // the same for the attempt that follows a trip, with the callees at object level (ExportCollapse.OBJECTS_ON_TRIP)
    private final Map<MethodInfo, Integer> objectTripsInARow = new ConcurrentHashMap<>();

    @Override
    public void forgetTrips() {
        tripsInARow.clear();
        objectTripsInARow.clear();
    }

    private volatile Map<MethodInfo, Integer> callCycles = Map.of();

    @Override
    public void setCallCycles(Map<MethodInfo, Integer> cycleOf) {
        this.callCycles = Map.copyOf(cycleOf);
    }

    @Override
    public boolean sameCallCycle(MethodInfo a, MethodInfo b) {
        Map<MethodInfo, Integer> map = callCycles;
        if (map.isEmpty()) return false;
        Integer ca = map.get(a);
        return ca != null && ca.equals(map.get(b));
    }

    @Override
    public void setLockComputeDisabled(boolean disabled) {
        this.lockComputeDisabled = disabled;
    }

    @Override
    public boolean lockComputeDisabled() {
        return lockComputeDisabled;
    }

    @Override
    public int propertiesChanged() {
        return propertiesChanged.get();
    }

    @Override
    public List<String> reuseMismatches() {
        return List.copyOf(reuseMismatches);
    }

    // Options.checkReuse: what the reuse check found, over all methods (#262)
    private final List<String> reuseMismatches = java.util.Collections.synchronizedList(new ArrayList<>());

    @Override
    public void reset() {
        this.diagPass.incrementAndGet();
        this.provisionalDemand.clear();
        this.countSourceMethods.set(0);
        this.propertiesChanged.set(0);
    }

    @Override
    public void doPrimaryType(TypeInfo primaryType) {
        io.codelaser.maddi.modification.link.vf.CanonicalVirtuals.registerFieldDeclarations(javaInspector.runtime(), primaryType);
        doType(primaryType);
    }

    // NOT getOrCreate (docs/design/eventual-info-hierarchy.md §"The retention round"): getOrCreate SKIPS
    // the slot computation when an on-demand recursion already wrote this method's links — but that
    // early value was computed in a DIFFERENT context (callees in-progress fell back to shallow), and
    // WHICH methods get computed on-demand varies run-to-run with the engine's exploration noise (a
    // measured bistability fork, 39↔53, was exactly one reordered on-demand first-write of
    // Expression.<init>(int)). The analysis-order SLOT always recomputes in full context and
    // content-aware retention (Value.strictlyRicherThan, in TolerantWrite) decides — the stored value
    // is a function of the slot computation, not of the on-demand arrival pattern.
    private void doType(TypeInfo typeInfo) {
        typeInfo.subTypes().forEach(this::doType);
        typeInfo.constructorAndMethodStream().forEach(mi ->
                writeSummary(mi, doMethod(mi)));
    }

    @Override
    public void doAnonymousType(TypeInfo typeInfo) {
        doType(typeInfo);
    }

    // every method this link computer wrote a summary onto (clearWritten, CodeLaser/maddi-mod#171)
    private final Set<MethodInfo> written = ConcurrentHashMap.newKeySet();

    @Override
    public boolean writeSummary(MethodInfo methodInfo, MethodLinkedVariables mlv) {
        written.add(methodInfo);
        return TolerantWrite.setAllowControlledOverwrite(methodInfo.analysis(), METHOD_LINKS, mlv, methodInfo);
    }

    // a callee's summary as ExpressionVisitor takes it: the stored one, else computed and stored (and recorded)
    @Override
    public MethodLinkedVariables getOrCreateSummary(MethodInfo methodInfo) {
        return methodInfo.analysis().getOrCreate(METHOD_LINKS, () -> {
            written.add(methodInfo);
            return doMethod(methodInfo);
        });
    }

    @Override
    public int clearWritten() {
        int n = 0;
        for (MethodInfo methodInfo : written) {
            if (methodInfo.typeInfo().compilationUnit().externalLibrary()) {
                methodInfo.analysis().removeIf(p -> p == METHOD_LINKS);
            } else {
                io.codelaser.maddi.modification.prepwork.ClearDerived.element(methodInfo);
            }
            n++;
        }
        written.clear();
        return n;
    }

    // gate NOSUPERARGUMENTS (also in ShadowModificationPass): the argument links of 'super(..)' stay on the call made
    // for the visit, as before #218
    private static final boolean NO_SUPER_ARGUMENTS = System.getenv("NOSUPERARGUMENTS") != null;
    // MLVDUMP=<fqn substring> in the environment: print every computed summary of the matching methods (diagnostic)
    private static final String MLV_DUMP = System.getenv("MLVDUMP");
    @Override
    public MethodLinkedVariables doMethod(MethodInfo method) {
        // one object per link end within this method's links: the private doMethod opens the LinkEndInterner scope
        try {
            TypeInfo typeInfo = method.typeInfo();
            boolean placeholder = placeholderWithImplementations(method);
            boolean shallow = options.forceShallow() || method.isAbstract() || typeInfo.compilationUnit().externalLibrary()
                              || placeholder;
            // a source placeholder's properties come from the analyzer, not from the shallow method analyzer's defaults
            MethodLinkedVariables result = doMethod(method, shallow, false, !placeholder);
            if (MLV_DUMP != null && method.fullyQualifiedName().contains(MLV_DUMP)) {
                System.out.println("MLVDUMP " + method.fullyQualifiedName() + " " + result + " modified="
                                   + result.modified());
            }
            return result;
        } catch (RuntimeException | AssertionError | StackOverflowError e) {
            LOGGER.error("Caught exception computing {}", method, e);
            abandoned(method);
            throw e;
        }
    }

    /*
     A throw-only placeholder with implementations (Util.unionOverImplementations) is summarised as an abstract method
     is, from its properties: its modification and independence are its implementations' union, and its throwing body
     links nothing, so a call through it ('left.copy()' in fernflower's AssignmentExprent.copy, Exprent.copy a
     placeholder) linked its result to nothing. Gate NOPLACEHOLDERINDEPENDENCE (also in TypeModIndyAnalyzerImpl).
     */
    private static final boolean NO_PLACEHOLDER_INDEPENDENCE = Gate.isSet("NOPLACEHOLDERINDEPENDENCE");

    private static boolean placeholderWithImplementations(MethodInfo method) {
        return !NO_PLACEHOLDER_INDEPENDENCE && !method.isAbstract() && Util.unionOverImplementations(method)
               // only for what it returns: a primitive result links nothing, and the body route keeps a parameter's
               // @NotModified(contract = true) over the union (#125, TestParameterContractOnBody)
               && method.hasReturnValue() && !method.returnType().isPrimitiveExcludingVoid()
               && method.parameters().stream().noneMatch(Util::explicitNotModifiedContractOnBody);
    }

    /*
    NOTE: While it is possible (and part of the overall analyzer's strategy) to re-run the LinkComputer on
    certain methods, recurseMethod() never forces a re-run. You should explicitly call doMethod().
     */
    private static final boolean NO_ABSTRACT_DEMAND = Gate.isSet("NOABSTRACTDEMAND");

    @Override
    public MethodLinkedVariables recurseMethod(MethodInfo method) {
        MethodLinkedVariables alreadyDone = method.analysis().getOrNull(METHOD_LINKS, MethodLinkedVariablesImpl.class);
        if (alreadyDone != null) return alreadyDone;
        MethodLinkedVariables provisional = provisionalDemand.get(method);
        if (provisional != null) {
            ++IN_PROGRESS_FALLBACKS.get()[0]; // what is built on it is provisional as well
            return provisional;
        }
        try {
            TypeInfo typeInfo = method.typeInfo();
            boolean placeholder = placeholderWithImplementations(method);
            // an abstract method on demand is summarised from its properties, as doMethod(MethodInfo) does: computed as a
            // body, it stored '[-] --> -' with modified=[], which the summary's modified set (it can only shrink) then
            // kept against the shallow [this] for good; whether that happened depended on the pass order (#195,
            // Guava's Network.incidentNodes). Gate NOABSTRACTDEMAND: as before.
            boolean shallow = options.forceShallow() || typeInfo.compilationUnit().externalLibrary() || placeholder
                              || !NO_ABSTRACT_DEMAND && method.isAbstract();
            if (shallow) return doMethod(method, shallow, true, !placeholder);
            int[] fallbacks = IN_PROGRESS_FALLBACKS.get();
            int before = fallbacks[0];
            MethodLinkedVariables mlv = doMethod(method, false, false, true);
            if (MLV_DUMP != null && method.fullyQualifiedName().contains(MLV_DUMP)) {
                System.out.println("MLVDUMP-demand " + method.fullyQualifiedName() + " " + mlv + " modified="
                                   + mlv.modified() + " provisional=" + (fallbacks[0] != before));
            }
            if (fallbacks[0] == before) {
                if (writeSummary(method, mlv)) {
                    propertiesChanged.incrementAndGet();
                }
            } else {
                provisionalDemand.put(method, mlv);
            }
            return mlv;
        } catch (RuntimeException | AssertionError | StackOverflowError e) {
            LOGGER.error("Caught exception recursively computing {}", method, e);
            abandoned(method);
            throw e;
        }
    }

    /*
     An on-demand computation (recurseMethod) during which a method on this thread's computation stack had to stand in
     shallow (it was in progress: a recursive group) is PROVISIONAL: the caller uses it, but it is not the method's
     methodLinks. Stored, it stayed for good: a full computation of the method finds more modified variables, and
     methodLinks' modified set may only shrink (MethodLinkedVariablesImpl.overwriteAllowed), so every later
     analysis-order result was refused as a downgrade, and not counted as a change. Which member of the group was
     reached on demand first, nested in which other, varies with the scheduling: fernflower's
     SwitchPatternHelper.JavacReferenceFinder.findCandidate() kept a pass-1 summary that no recomputation reproduces,
     and that under-reports what it modifies (CodeLaser/maddi-mod#103: 7 refused overwrites). Kept per pass (reset):
     the callers of one pass reuse it, as they reused the stored value.
     */
    private static final ThreadLocal<int[]> IN_PROGRESS_FALLBACKS = ThreadLocal.withInitial(() -> new int[1]);
    private final Map<MethodInfo, MethodLinkedVariables> provisionalDemand = new ConcurrentHashMap<>();

    /*
     CodeLaser/maddi-mod#127, the recursive call itself. While a method's links are computed, its call to itself has no
     summary yet, and links nothing: 'f(a, b) { if (..) return a; return f(b, a); }' returned 'a' only, and what
     the method does to the arguments of its own call was not seen. A method that calls itself is therefore
     computed twice: the first round with the empty summary, the second with the first round's. One unrolling, not
     a fixpoint: 'find(n) { .. return find(n.first); }' adds one field step per round and would never settle
     (n, n.first, n.first.first, ..), and a link to 'n' already carries what a caller needs of the deeper ones.
     The second round is skipped when the first found nothing, and given up (the first round stands) when it runs
     over the work ceiling. Per thread: the rounds of one method are on one computation stack. Mutual recursion
     (recursive caller, recursive callee) still gets the empty summary.
     */
    private final ThreadLocal<Set<MethodInfo>> selfCalls = ThreadLocal.withInitial(HashSet::new);
    private final ThreadLocal<Map<MethodInfo, MethodLinkedVariables>> selfSummaries =
            ThreadLocal.withInitial(HashMap::new);

    @Override
    public MethodLinkedVariables selfSummary(MethodInfo method) {
        selfCalls.get().add(method);
        return selfSummaries.get().get(method);
    }

    /*
     The first round's summary as the call to itself sees it, without its returned nulls (Options.nullConstantReturns,
     'return ← $_ce'). The call returns what the method returns, and the second round links each of the method's own
     returns again, a null at the statement that returns it, where the nullability pass applies that statement's
     guards. Carried to the self call, the null came first in walk order with no guard: in timefold
     ValueRangeState.getFromEntity, 'return getFromEntity(requireNonNull(newItem.entity()), sorter);' carried
     pickValueBySorter's 'return null', which the method returns only past 'if (valueRange != null) return
     valueRange;', and the C# translation typed the method nullable (nullableWarnings 152 -> 157). Gate
     SELFNULLRETURNS keeps them.
     */
    private static final boolean SELF_NULL_RETURNS = System.getenv("SELFNULLRETURNS") != null;

    private static MethodLinkedVariables withoutNullReturns(MethodLinkedVariables first) {
        if (SELF_NULL_RETURNS || !(first instanceof MethodLinkedVariablesImpl m) || m.ofReturnValue() == null
            || m.ofReturnValue().isEmpty()) {
            return first;
        }
        Links returned = m.ofReturnValue().removeIfTo(SourceMethodComputer::isNullConstant);
        if (returned.stream().count() == m.ofReturnValue().stream().count()) return first;
        return new MethodLinkedVariablesImpl(returned, m.ofParameters(), m.modified(), m.assigned(),
                m.deepOnlyModified());
    }

    /*
     Callers read a method's causes (Util.MODIFICATION_CAUSES, Util.VARIABLE_CAUSES) when they are computed: a change
     must bring them back, as a summary's does, or which causes a caller ends with depends on the order of the
     computation (TestIncrementalFernflower's oracle, ConstExprent.toString with or without getPiFloat).
     ⛔ Compared once per computation of the method, the final value against the one before it, not per write: a method
     that calls itself is computed in two rounds (#127, secondRound), and each writes its causes. The first round's,
     without the self summary, differ from the second's; counted per write, the two rounds changed them every
     iteration, back and forth, and the analysis never settled (fernflower MergeHelper.getLastDirectData: 30 of 30
     iterations, every TestIncrementalFernflower re-analysis fell back to the cold one; TestCausesOfARecursiveMethod).
     */

    /*
     The link cache (#76) must not see this comparison. The causes of before are no input of the computation: a read
     recorded here, followed by the computation's own write, made every recording "reproduced", hence unusable; and
     SetOfMethodInfoImpl has no equality, so an equal set in a new object was a changed input for every caller. From
     8d3a928d5 (2026-12-11) the cache kept next to nothing, and every pass linked every method it visited again. So:
     looked at without recording, and equal causes keep the object of before. Gate CAUSESRECORDED: as it was.
     */
    private static final boolean CAUSES_RECORDED = Gate.isSet("CAUSESRECORDED");

    record CausesSnapshot(Value.SetOfMethodInfo methodCauses, VariableCauses variableCauses) {
        static CausesSnapshot of(MethodInfo methodInfo) {
            return new CausesSnapshot((Value.SetOfMethodInfo) peek(methodInfo, MODIFICATION_CAUSES),
                    (VariableCauses) peek(methodInfo, Util.VARIABLE_CAUSES));
        }

        private static Value peek(MethodInfo methodInfo, Property property) {
            if (!CAUSES_RECORDED && methodInfo.analysis() instanceof AnalysisAccessRecorder.Owner owner) {
                return (Value) owner.peek(property);
            }
            return methodInfo.analysis().getOrNull(property, Value.class);
        }

        private static Set<MethodInfo> set(Value.SetOfMethodInfo causes) {
            Set<MethodInfo> set = new HashSet<>();
            if (causes != null) causes.methodInfoSet().forEach(set::add);
            return set;
        }

        // no entry is the method alone (writeVariableCauses)
        CausesSnapshot union(CausesSnapshot other, MethodInfo methodInfo) {
            Set<MethodInfo> methods = union(set(methodCauses), set(other.methodCauses), methodInfo);
            Value.SetOfMethodInfo ofMethod = new ValueImpl.SetOfMethodInfoImpl();
            methods.forEach(ofMethod::add);
            Map<Variable, Set<MethodInfo>> mine = Objects.requireNonNullElse(variableCauses, VariableCauses.EMPTY).map();
            Map<Variable, Set<MethodInfo>> theirs = Objects.requireNonNullElse(other.variableCauses, VariableCauses.EMPTY).map();
            Map<Variable, Set<MethodInfo>> ofVariables = new HashMap<>(mine);
            theirs.forEach((v, causes) -> ofVariables.put(v, Set.copyOf(union(mine.getOrDefault(v, Set.of()), causes, methodInfo))));
            mine.forEach((v, causes) -> {
                if (!theirs.containsKey(v)) ofVariables.put(v, Set.copyOf(union(causes, Set.of(), methodInfo)));
            });
            return new CausesSnapshot(ofMethod, new VariableCauses(Map.copyOf(ofVariables)));
        }

        private static Set<MethodInfo> union(Set<MethodInfo> a, Set<MethodInfo> b, MethodInfo alone) {
            Set<MethodInfo> union = new HashSet<>(a);
            union.addAll(b);
            if (a.isEmpty() != b.isEmpty()) union.add(alone);
            return union;
        }

        @Override
        public @NotNull String toString() {
            return set(methodCauses).stream().map(MethodInfo::toString).sorted().toList() + " " + (variableCauses == null ? "-"
                    : variableCauses.map().entrySet().stream().map(e -> e.getKey() + "=" + e.getValue().stream()
                    .map(MethodInfo::toString).sorted().toList()).sorted().toList());
        }

        boolean sameAs(CausesSnapshot other) {
            return set(methodCauses).equals(set(other.methodCauses))
                   && Objects.requireNonNullElse(variableCauses, VariableCauses.EMPTY)
                           .equals(Objects.requireNonNullElse(other.variableCauses, VariableCauses.EMPTY));
        }
    }

    /*
     On by default since 2026-12-29, opt-out NOCAUSESGROW. A method's causes are read off its callees' causes: in a group of methods that call each other, computed
     at the same time, each can hand the others the state of the pass before, for good. maddi's own EvalAnd group did, in half of
     the runs, up to the iteration cap: 209 passes instead of 80. Causes that come back for the second time to a state they had
     left grow from then on: that ends, and more causes never excuse a modification (AbstractMethodAnalyzerImpl
     .modifiesOnlyThroughUnion). CAUSESTRACE=1 prints them. Settable for tests.
     */
    static boolean CAUSES_GROW = !Gate.isSet("NOCAUSESGROW");
    private static final boolean CAUSES_TRACE = Gate.isSet("CAUSESTRACE");
    private static final int CAUSES_HISTORY = 12;

    private static final class CausesHistory {
        final ArrayDeque<CausesSnapshot> left = new ArrayDeque<>();
        boolean growing;
    }

    private final Map<MethodInfo, CausesHistory> causesHistory = new java.util.concurrent.ConcurrentHashMap<>();

    private CausesSnapshot grown(MethodInfo methodInfo, CausesSnapshot before, CausesSnapshot now) {
        if (before.methodCauses == null && before.variableCauses == null) {
            causesHistory.remove(methodInfo); // the first computation, or a restart
            return now;
        }
        if (before.sameAs(now)) return now;
        CausesHistory history = causesHistory.computeIfAbsent(methodInfo, _ -> new CausesHistory());
        synchronized (history) {
            if (!history.growing) {
                history.growing = history.left.stream().filter(now::sameAs).count() >= 2;
                history.left.addLast(before);
                if (history.left.size() > CAUSES_HISTORY) history.left.removeFirst();
                if (!history.growing) return now;
            }
            if (CAUSES_TRACE) System.out.println("CAUSESGROW " + methodInfo + "\n  before " + before + "\n  now " + now);
            CausesSnapshot union = before.union(now, methodInfo);
            methodInfo.analysis().overwrite(MODIFICATION_CAUSES, union.methodCauses);
            methodInfo.analysis().overwrite(Util.VARIABLE_CAUSES, union.variableCauses);
            return union;
        }
    }

    void causesChanged(MethodInfo methodInfo, CausesSnapshot before) {
        CausesSnapshot now = CausesSnapshot.of(methodInfo);
        if (CAUSES_GROW) now = grown(methodInfo, before, now);
        if (before.sameAs(now)) {
            if (!CAUSES_RECORDED) {
                if (before.methodCauses != null && before.methodCauses != now.methodCauses) {
                    methodInfo.analysis().overwrite(MODIFICATION_CAUSES, before.methodCauses);
                }
                if (before.variableCauses != null && before.variableCauses != now.variableCauses) {
                    methodInfo.analysis().overwrite(Util.VARIABLE_CAUSES, before.variableCauses);
                }
            }
            return;
        }
        propertiesChanged.incrementAndGet();
        TolerantWrite.markChanged(Util.VARIABLE_CAUSES, methodInfo);
    }

    /** #127: the second round of a method that called itself in the first; see {@link #selfSummary}. */
    private MethodLinkedVariables secondRound(MethodInfo methodInfo, MethodLinkedVariables first,
                                              boolean altSourcesOff, boolean calleesAtObjectLevel) {
        if (!selfCalls.get().remove(methodInfo) || first.isDefault()) return first;
        selfSummaries.get().put(methodInfo, withoutNullReturns(first));
        try (SourceMethodComputer second = new SourceMethodComputer(methodInfo, altSourcesOff, calleesAtObjectLevel)) {
            return second.go();
        } catch (DegradedAnalysisException dae) {
            abandoned(methodInfo);
            LOGGER.info("Work ceiling in the second round of {} [{}]; the first round stands", methodInfo,
                    dae.reason().label());
            selfSummaries.get().remove(methodInfo);
            // the second round has overwritten statement data: the first round again
            try (SourceMethodComputer again = new SourceMethodComputer(methodInfo, altSourcesOff, calleesAtObjectLevel)) {
                return again.go();
            }
        } finally {
            selfSummaries.get().remove(methodInfo);
            selfCalls.get().remove(methodInfo);
        }
    }

    @Override
    public MethodLinkedVariables doMethodShallow(MethodInfo methodInfo) {
        return doMethod(methodInfo, true, false, false);
    }

    @Override
    public MethodLinkedVariables doMethodShallowDoNotWrite(MethodInfo methodInfo) {
        ++IN_PROGRESS_FALLBACKS.get()[0];
        return doMethod(methodInfo, true, false, false);
    }

    /*
     Every computation of a method's links has its own LinkEndInterner scope, also one made on demand while another
     method's links are being computed (recurseMethod, doMethodShallowDoNotWrite, the shallow fallbacks below). Only
     the public doMethod opened one, so a callee computed on demand interned its ends in its caller's scope: a marker
     is a local, equal to any local of its name, so the callee's '$_ce4' (its 'return null') became the caller's
     '$_ce4' (another null, in another method), and the nullability pass took the callee's own null for the caller's
     (fernflower MergeHelper.getFirstDirectData, a non-null 'Statement' in J2K; CodeLaser/maddi-mod#127 had shifted
     the marker numbering onto a collision).
     */
    /*
     On by default. Opt-in from 2026-11-29 until dispatch narrowing reached the plain
     layer (docs/design/dispatch-narrowing.md, step 2): with the links, ~55 CST methods building a fresh object
     through a delegating constructor turn honestly modifying, and only a narrowed plain layer lets the eventual layer
     excuse them. Settable for tests.
     */

    private MethodLinkedVariables doMethod(MethodInfo methodInfo, boolean shallow, boolean write, boolean writeShallow) {
        java.util.Deque<MethodInfo> current = CURRENT_METHOD.get();
        current.push(methodInfo);
        try {
            try (LinkEndInterner _ = LinkEndInterner.open()) {
                return doMethodInScope(methodInfo, shallow, write, writeShallow);
            }
        } finally {
            current.pop();
        }
    }

    // the methods whose links this thread is computing, innermost first (a callee's links are computed inside its
    // caller's): for observers of the link graph (EngineTap), which see variables but not their method
    private static final ThreadLocal<java.util.Deque<MethodInfo>> CURRENT_METHOD =
            ThreadLocal.withInitial(java.util.ArrayDeque::new);

    /** The method whose links this thread is computing now, or null. */
    public static MethodInfo currentMethod() {
        return CURRENT_METHOD.get().peek();
    }

    private MethodLinkedVariables doMethodInScope(MethodInfo methodInfo, boolean shallow, boolean write, boolean writeShallow) {
        if (!shallow && missingPrepData(methodInfo)) {
            // A source method without prep data would die on doStatement's 'assert vd != null' — and the
            // exception aborts not just this method but every caller whose computation recursed into it,
            // which downstream loses whole families of methods (closed-core: 208 methods, 2026-08-02;
            // pinned by TestLinkUnpreppedCallee). Prepwork can leave a reachable method
            // without VariableData: a fault-tolerant prep isolates a failing type or method and carries on
            // (PrepAnalyzer.doType / doMethodIsolated), and a caller prepping one primary type at a time may
            // never have prepped this one. Degrade EXPLICITLY: shallow summary, degradation marker, WARN.
            LOGGER.warn("No prep data (VariableData) on source method {}; falling back to shallow links",
                    methodInfo);
            markDegraded(methodInfo);
            shallow = true;
        }
        if (shallow) {
            // FIXME what if we want to use annotations to help when !write? then they will not be seen
            if (writeShallow && !methodInfo.analysis().haveAnalyzedValueFor(PropertyImpl.DEFAULTS_ANALYZER)) {
                shallowMethodAnalyzer.analyze(methodInfo);
            }
            MethodLinkedVariables mlv = ImplementationReturns.add(javaInspector.runtime(), virtualFieldComputer, methodInfo,
                    shallowMethodLinkComputer.go(methodInfo));
            if (write) {
                if (writeSummary(methodInfo, mlv)) {
                    propertiesChanged.incrementAndGet();
                }
            }
            return mlv;
        }
        MethodLinkedVariables tlv;
        if (recursionPrevention.sourceAllowed(methodInfo)) {
            // LINKTRACE=<fqn substring>: full event trace (seeds, propagation, witness decisions) of this
            // method's fixpoint engine, for the bistability forensics (docs/design/eventual-info-hierarchy.md
            // §"The bistability investigation"). Off (null) => zero overhead.
            // LINKTRACE=<fqn substring>@<first pass>-<last pass> limits it to those passes (#158)
            String linkTrace = System.getenv("LINKTRACE");
            int traceAt = linkTrace == null ? -1 : linkTrace.indexOf('@');
            boolean trace = linkTrace != null
                    && methodInfo.fullyQualifiedName().contains(traceAt < 0 ? linkTrace : linkTrace.substring(0, traceAt));
            if (trace && traceAt >= 0) {
                String[] passes = linkTrace.substring(traceAt + 1).split("-");
                int pass = diagPass.get();
                trace = pass >= Integer.parseInt(passes[0])
                        && (passes.length < 2 || pass <= Integer.parseInt(passes[1]));
            }
            if (trace) {
                IncrementalFixpointEngine.TRACE = true;
                IncrementalFixpointEngine.traceOverlap(true);
                System.out.println("LT >>> pass=" + diagPass.get() + " " + methodInfo.fullyQualifiedName());
            }
            /*
             Plain edges cost more than a group, and some shapes cost more than the work ceiling allows (guava's
             ImmutableMapTest.testEquals, fernflower's StructClass.create). The method is then computed once more
             with alternatives off, as before them, rather than degraded; only when its own graph marked any, since
             otherwise the retry would not differ. Each attempt has its own graph, and with it these two facts.
             */
            boolean altSourcesOff = false;
            boolean calleesAtObjectLevel = ExportCollapse.OBJECTS_ALWAYS;
            SourceMethodComputer computer = new SourceMethodComputer(methodInfo, altSourcesOff, calleesAtObjectLevel);
            CausesSnapshot causesBefore = CausesSnapshot.of(methodInfo);
            try {
                try {
                    if (DEGRADE_FOR_TESTING != null && DEGRADE_FOR_TESTING.test(methodInfo)) {
                        throw new DegradedAnalysisException(DegradedAnalysisException.Reason.WORK_CEILING);
                    }
                    boolean withDetails = true;
                    try {
                        if (TRIP_FOR_TESTING != null && TRIP_FOR_TESTING.test(methodInfo)) {
                            throw new DegradedAnalysisException(DegradedAnalysisException.Reason.WORK_CEILING);
                        }
                        if (settledShallow.contains(methodInfo)) {
                            throw new DegradedAnalysisException(DegradedAnalysisException.Reason.OSCILLATION);
                        }
                        if (tripMemory && tripsInARow.getOrDefault(methodInfo, 0) >= TRIPS_BEFORE_GIVING_UP) {
                            throw new DegradedAnalysisException(DegradedAnalysisException.Reason.WORK_CEILING);
                        }
                        try {
                            tlv = computer.go();
                        } catch (DegradedAnalysisException dae) {
                            abandoned(methodInfo);
                            if (computer.linkGraph.graph().alternativesMarked() == 0) throw dae;
                            // alternatives as plain edges cost too much here: as before them, with groups (Graph)
                            LOGGER.info("Work ceiling with alternatives in {} [{}]; again without them", methodInfo,
                                    dae.reason().label());
                            altSourcesOff = true;
                            computer.close();
                            computer = new SourceMethodComputer(methodInfo, altSourcesOff, calleesAtObjectLevel);
                            tlv = computer.go();
                        }
                    } catch (DegradedAnalysisException dae) {
                        if (!ExportCollapse.OBJECTS_ON_TRIP || dae.reason() != DegradedAnalysisException.Reason.WORK_CEILING
                            || tripMemory && objectTripsInARow.getOrDefault(methodInfo, 0) >= TRIPS_BEFORE_GIVING_UP) {
                            throw dae;
                        }
                        // CodeLaser/maddi-mod#285: once more, with the callees' summaries at object level
                        abandoned(methodInfo);
                        reportWork(methodInfo, computer, true);
                        withDetails = false;
                        calleesAtObjectLevel = true;
                        computer.close();
                        computer = new SourceMethodComputer(methodInfo, altSourcesOff, calleesAtObjectLevel);
                        try {
                            tlv = computer.go();
                        } catch (DegradedAnalysisException again) {
                            if (again.reason() == DegradedAnalysisException.Reason.WORK_CEILING) {
                                objectTripsInARow.merge(methodInfo, 1, Integer::sum);
                            }
                            throw again;
                        }
                        objectTripsInARow.remove(methodInfo);
                        tripsInARow.merge(methodInfo, 1, Integer::sum);
                        LOGGER.info("OBJECTSONTRIP came through, work={} method={}", computer.linkGraph.graph().work(),
                                methodInfo.fullyQualifiedName());
                    }
                    reportWork(methodInfo, computer, false);
                    tlv = secondRound(methodInfo, tlv, altSourcesOff, calleesAtObjectLevel);
                    if (withDetails) tripsInARow.remove(methodInfo);
                    causesChanged(methodInfo, causesBefore);
                    printStatementLinks(methodInfo);
                    boolean changed = false;
                    if (write) {
                        if (writeSummary(methodInfo, tlv)) {
                            propertiesChanged.incrementAndGet();
                            changed = true;
                        }
                    }
                    if (LINK_INPUTS != null && methodInfo.fullyQualifiedName().contains(LINK_INPUTS)) {
                        String text = String.valueOf(tlv);
                        System.out.println("LINKOUT pass=" + diagPass.get() + " via=" + (write ? "demand" : "slot")
                                           + (write ? " changed=" + changed : "") + ' '
                                           + Integer.toHexString(text.hashCode()) + " len=" + text.length()
                                           + ' ' + methodInfo.fullyQualifiedName());
                        // LINKOUTFULL: the summary itself, to diff the phases of an oscillation (#23)
                        if (LINK_OUT_FULL) System.out.println("LINKOUTFULL " + Integer.toHexString(text.hashCode())
                                                               + ' ' + text.replace('\n', ' '));
                    }
                } catch (UnsupportedOperationException uoe) {
                    if (!(uoe instanceof DegradedAnalysisException dae)) throw uoe;
                    if (dae.reason() == DegradedAnalysisException.Reason.WORK_CEILING) {
                        tripsInARow.merge(methodInfo, 1, Integer::sum);
                    }
                    abandoned(methodInfo);
                    // a statement's link graph refused to settle (generated bulk-converter loaders,
                    // camel-base): a SHALLOW summary beats both a dead element (the old behaviour) and the
                    // minutes-long grind on the huge partial graph. The partially built per-method graph is
                    // discarded with the SourceMethodComputer instance.
                    // The REASON is logged: expansion-rounds is structural, work-ceiling is a budget, and
                    // a corpus that degrades in bulk (elasticsearch: 111 methods) is only actionable once
                    // you know which of the two it was.
                    LOGGER.warn("Cycle protection tripped in {} [{}]; falling back to shallow links",
                            methodInfo, dae.reason().label());
                    reportWork(methodInfo, computer, true);
                    // mark the degradation: per-call data (VL2O) is absent inside this method, and consumers
                    // like extract-interface must know to go pessimistic (task #36)
                    markDegraded(methodInfo);
                    tlv = doMethod(methodInfo, true, write, writeShallow);
                }
            } finally {
                computer.close();
                selfCalls.get().remove(methodInfo);
                recursionPrevention.doneSource(methodInfo);
                if (trace) {
                    IncrementalFixpointEngine.TRACE = false;
                    IncrementalFixpointEngine.traceOverlap(false);
                    System.out.println("LT <<< " + methodInfo.fullyQualifiedName());
                }
            }
        } else {
            // we're already analyzing methodInfo... so we return a shallow copy, not written out!
            LOGGER.debug("Fall-back to shallow for {}", methodInfo);
            ++IN_PROGRESS_FALLBACKS.get()[0];
            tlv = doMethod(methodInfo, true, false, false);
        }
        return tlv;
    }

    /*
    prepwork sets method-level VARIABLE_DATA only after the whole body analyzed (MethodAnalyzer.doMethod), so
    its absence on a non-trivially-bodied method means prep never ran or did not complete — including the
    half-prepped case, where a statement PREFIX carries VariableData. A body holding only the synthetic
    super() is legitimately without it: prepwork's MethodAnalyzer.doBlock skips that statement, exactly as
    SourceMethodComputer.doBlock does here.
     */
    private static boolean missingPrepData(MethodInfo methodInfo) {
        Block body = methodInfo.methodBody();
        if (body == null || body.statements().isEmpty()) return false;
        if (VariableDataImpl.of(methodInfo) != null) return false;
        return body.statements().stream().anyMatch(s ->
                !(s instanceof ExplicitConstructorInvocation eci && eci.isSuper() && eci.isSynthetic()));
    }

    /*
     Tests only: the methods matching this predicate degrade as if they had hit the work ceiling, so that what
     consumes a degraded method (a shallow summary, variable data without links) can be tested without building
     a method that is expensive enough to trip it. Null outside such a test.
     */
    public static volatile Predicate<MethodInfo> DEGRADE_FOR_TESTING;
    // the same, for the first attempt only: what follows is the attempt with the callees at object level (ExportCollapse.OBJECTS_ON_TRIP)
    static volatile Predicate<MethodInfo> TRIP_FOR_TESTING;

    // atomically: another thread linking the same callee may mark it too, and 'set' refuses any overwrite
    static void markDegraded(MethodInfo methodInfo) {
        methodInfo.analysis().getOrCreate(PropertyImpl.DEGRADED_ANALYSIS_METHOD, () -> ValueImpl.BoolImpl.TRUE);
    }

    /**
     * What one method cost the fixpoint engine, for the methods where that is worth knowing (task #31).
     * <p>
     * The work ceiling degrades 110 elasticsearch methods, and until this existed the only visible fact was
     * that they tripped. It is not the length of the method: {@code ClusterState.copyAndUpdateMetadata} is ONE
     * line and {@code ClusterStateUpdaters.setLocalNode} is four. So the cost has to be attributed to
     * something else, and that needs the distribution — where the tail sits, and what the graph looked like
     * when it got there — not another guess.
     * <p>
     * Reported above {@code -Dmaddi.workReport} (default 100k, i.e. 1% of the ceiling) so the line count stays
     * bounded on a big corpus; everything is at DEBUG regardless.
     */
    /** For TestBuilderChainBench: see {@code WriteLinksAndModification.GROUP_VISITS} (CodeLaser/maddi-mod#286). */
    public static long groupVisits() {
        return WriteLinksAndModification.groupVisits();
    }

    private static final long WORK_REPORT = Long.getLong("maddi.workReport", 100_000L);

    /**
     * Method-name substring whose link graph is dumped in full (variables + closure). Two plausible
     * reductions of the saturated ES methods — a fluent accumulator and concatenated exception messages —
     * both stayed flat, so the next step is not a third guess but reading what is actually in the closure.
     */
    // maddi.workDump, or LINKDUMP in the environment (which reaches a forked test JVM): the closure of the matching methods
    private static final String WORK_DUMP = System.getProperty("maddi.workDump", System.getenv("LINKDUMP"));

    private static final boolean REACH_CHECK = Gate.isSet("REACHCHECK");

    static {
        if (Gate.isSet("REACHIMPLICIT")) {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("REACHIMPLICIT total: full "
                    + IncrementalFixpointEngine.REACH_FULL + " incremental " + IncrementalFixpointEngine.REACH_INCREMENTAL
                    + " steps " + IncrementalFixpointEngine.REACH_STEPS + " ms "
                    + IncrementalFixpointEngine.REACH_NANOS.get() / 1_000_000)));
        }
        if (Gate.isSet("EXACTSTAT")) {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> IncrementalFixpointEngine.EXACT_STATS.forEach((k, a) ->
                    System.out.println("EXACTSTAT\t" + k + "\tcalls " + a[0] + "\tms " + a[1] / 1_000_000 + "\twork "
                                       + a[2] + "\tfacts before " + a[3]))));
        }
        if (Gate.isSet("PATHCHECK")) {
            IncrementalFixpointEngine.PATH_CONTEXT = () -> {
                MethodInfo m = currentMethod();
                return m == null ? "?" : m.fullyQualifiedName();
            };
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                StringBuilder sb = new StringBuilder();
                IncrementalFixpointEngine.PATH_SMALLEST.forEach((m, x) -> sb.append("PATHSMALL\t").append(x[0])
                        .append('\t').append(m).append('\t').append(x[1]).append('\t').append(x[2]).append('\n'));
                new java.util.TreeMap<>(IncrementalFixpointEngine.PATH_STATS).forEach((k, v) ->
                        sb.append("PATHSTAT\t").append(v).append('\t').append(k).append('\n'));
                new java.util.TreeMap<>(IncrementalFixpointEngine.PATH_EXAMPLES).forEach((k, l) -> List.copyOf(l)
                        .forEach(e -> sb.append("PATHEX\t").append(k).append('\t').append(e).append('\n')));
                new java.util.TreeMap<>(IncrementalFixpointEngine.PATH_SETS).forEach((k, v) ->
                        sb.append("LABELSET\t").append(v).append('\t').append(k).append('\t')
                                .append(IncrementalFixpointEngine.PATH_SET_EXAMPLES.get(k)).append('\n'));
                LinkNatureImpl.combinationsMade().stream().map(String::valueOf).sorted()
                        .forEach(c -> sb.append("LABELCOMBO\t").append(c).append('\n'));
                if (!IncrementalFixpointEngine.PATH_SETS.isEmpty() || Gate.isSet("MONOTABLE")) {
                    // the composition table, to judge offline which labels of a set another one makes redundant
                    List<io.codelaser.maddi.modification.prepwork.variable.LinkNature> all = java.util.stream.Stream.of("∩", "≤", "≥", "≈", "≺", "≻", "~", "⊆", "⊇", "∈?",
                            "∋?", "∈", "∋", "↗", "↖", "≡", "←", "→").map(LinkNatureImpl::decode).toList();
                    for (var x : all) {
                        sb.append("LABELINFO\t").append(x).append('\t').append(x.rank()).append('\t')
                                .append(x.reverse()).append('\n');
                        for (var y : all) {
                            sb.append("LABELTABLE\t").append(x).append('\t').append(y).append('\t')
                                    .append(x.combine(y)).append('\n');
                        }
                    }
                }
                System.out.print(sb);
            }));
        }
        if (REACH_CHECK) {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("REACHCHECK total: checks "
                    + IncrementalFixpointEngine.REACH_CHECKS + " stored " + IncrementalFixpointEngine.REACH_STORED
                    + " missing " + IncrementalFixpointEngine.REACH_MISSING + " extra "
                    + IncrementalFixpointEngine.REACH_EXTRA)));
        }
    }

    /*
     A summary does not export a variable whose scope chain goes round a RECURSIVE STRUCTURE: the same field read
     twice on a scope of the same type. Jenkins' ANTLR-generated LabelExpressionParser is the shape: the grammar is
     recursive, so its rule contexts point at each other in a ring (Term1Context.term2 : Term2Context, ...,
     Term6Context.term1 : Term1Context), and the summaries of the mutually recursive rule methods, re-imported and
     re-exported by one another, grew '_localctx.term6.term1.term2...term6.term1' one lap per round -- 28 fields
     deep, each FieldReference's fqn embedding its scope's, until 12 G were FieldReference names (TestJenkinsCore
     OOM, 2026-10-01). ListView's 'columns.owner.columns.owner' (PersistedList.owner points back at the view) is
     the same ring of length two. Nothing bounded the lap count: #91's prune of created-object faces only stopped
     masking it.

     The bound is a pair, never the field alone: 'bb.t.t' on a Box<Box<X>> reads Box.t twice, on Box<Box<X>> and
     on Box<X> -- two objects, both nameable by a caller (TestLinkMethodCall, nested holders). A second lap on the
     same type names nothing a caller can distinguish from the first.
     */

    static boolean goesRoundAFieldCycle(Variable v) {
        Set<List<Object>> seen = new HashSet<>();
        Variable w = v;
        while (w instanceof FieldReference fr && fr.scopeVariable() != null) {
            if (!seen.add(List.of(fr.fieldInfo(), fr.scopeVariable().parameterizedType()))) return true;
            w = fr.scopeVariable();
        }
        return false;
    }

    private static Links withoutFieldCycles(Links links) {
        return links.primary() == null ? links
                : links.removeIfFromTo(LinkComputerImpl::goesRoundAFieldCycle);
    }

    /*
     A summary does not export a variable whose scope chain reads a field on a scope that can never hold an object of
     the field's type: 'subclass.rawType' with 'subclass : Class<?>', 'rawType' declared in guava's
     Types.ParameterizedTypeImpl. Such paths arise when a callee's summary is applied: the callee casts its 'Type t'
     and reads 't.rawType'; the caller passes a Class, and the translation spells 'subclass.rawType'. They name no
     object, but they compose: guava's TypeToken.getSubtype / getSubtypeFromLowerBounds re-imported them from each
     other until 89% of getSubtype's 5,321 links read a field on a Class-typed scope, the summary oscillated between
     ~450k and ~720k characters, and the pair needed 10-11M of work per linking (2026-12-01): at the default ceiling
     getSubtype tripped, and the result depended on the ceiling.

     The field's owner cannot tell: a translation that changes a field reference's scope re-owns the field to the
     new scope's type (VariableTranslationMap.translateVariableRecursively, deliberately: getters became field reads,
     and getters are inherited), so 'c.raw' reads a synthesized 'Cls.raw'. What can tell is the scope's type: when
     it is a final class, every object it holds is of exactly that class, whose fields are known. A non-virtual
     field that neither it nor any of its supertypes declares names no object. Of a
     non-final scope type a subclass may declare the field: it is judged by the field's declaration
     (ofUnrelatedClass). Never judged are type parameters, arrays and virtual fields ('§...').
     */

    boolean readsAnImpossibleField(Variable v) {
        Variable w = v;
        while (true) {
            if (w instanceof FieldReference fr && fr.scopeVariable() != null) {
                if (!Util.virtual(fr.fieldInfo()) && !fr.fieldInfo().isStatic()
                    && (cannotHold(fr.scopeVariable().parameterizedType(), fr.fieldInfo().name())
                        || ofUnrelatedClass(fr.scopeVariable().parameterizedType(), fr.fieldInfo()))) {
                    return true;
                }
                w = fr.scopeVariable();
            } else if (w instanceof DependentVariable dv && dv.arrayVariable() != null) {
                w = dv.arrayVariable();
            } else {
                return false;
            }
        }
    }

    // the scope's static type is a final class, and neither it nor a supertype declares a field of that name
    private static boolean cannotHold(ParameterizedType scopeType, String fieldName) {
        if (scopeType == null || scopeType.arrays() > 0 || scopeType.typeParameter() != null) return false;
        TypeInfo s = scopeType.typeInfo();
        if (s == null || s.isInterface() || !s.isFinal()) return false;
        if (declares(s, fieldName)) return false;
        for (TypeInfo superType : s.superTypesExcludingJavaLangObject()) {
            if (declares(superType, fieldName)) return false;
        }
        return true;
    }

    private static boolean declares(TypeInfo typeInfo, String fieldName) {
        for (FieldInfo fi : typeInfo.fields()) {
            if (fi.name().equals(fieldName)) return true;
        }
        return false;
    }

    /*
     The declaration can tell for a scope of a non-final class too: its objects, and those of its subclasses, have no
     field of a class that is neither its ancestor nor its descendant. Generated XML binding code: each message's parse
     method hands over to one 'Object make(type)' for a type that is not its own, and casts the result; 'make' calls
     every parse method. So '(Address) make(type)' had the fields of a Person, an address with again..., one level
     more with each iteration: three small messages took 80 s (TestImpossibleFieldPath). Nothing is known when one of
     the two is an interface, a type parameter or Object. Gate NOUNRELATEDCLASS: final classes only.
     */
    private static final boolean NO_UNRELATED_CLASS = Gate.isSet("NOUNRELATEDCLASS");

    private boolean ofUnrelatedClass(ParameterizedType scopeType, FieldInfo fieldInfo) {
        if (NO_UNRELATED_CLASS || scopeType == null || scopeType.arrays() > 0) return false;
        TypeInfo scope = scopeType.typeInfo();
        TypeInfo owner = CanonicalVirtuals.declaration(javaInspector.runtime(), fieldInfo).owner();
        return scope != null && !scope.isInterface() && !owner.isInterface()
               && !extendsClass(scope, owner) && !extendsClass(owner, scope);
    }

    private static boolean extendsClass(TypeInfo sub, TypeInfo ancestor) {
        if (ancestor.isJavaLangObject()) return true;
        TypeInfo ti = sub;
        while (ti != null && !ti.equals(ancestor)) ti = ti.parentClass() == null ? null : ti.parentClass().typeInfo();
        return ti != null;
    }

    private Links withoutImpossibleFields(Links links) {
        return links.primary() == null ? links
                : links.removeIfFromTo(this::readsAnImpossibleField);
    }

    // 'oc:N.f', 'oc:N.§$s', 'oc:N.f.g': a field or virtual-field face rooted at an object-creation marker; the
    // bare marker 'oc:N' is not a face
    /*
     CodeLaser/maddi-mod#212: a field of a call's result inside the method ('n.kids.get(0)@18-39.kids') is no
     variable a caller can name, as a face of a created object is not (maddi#91): 'kid2∈n.kids.get(0)@18-39.kids.§es'
     besides 'kid2≤0:n.kids.§es', and one more such variable, with its links to the parameter, per level of the
     chain. The links that name one leave the summary; the modified set keeps them. Such a face can be the only spelling
     of where a value went ('current.get().collector = c', TestThreadLocalContext startDirect, has no other link for c):
     WriteLinksAndModification respells it through what the call returns first ('X.current.§t.collector', RESPELLSCOPE).
     Default since 2026-12-21 (verdicts identical on langchain4j, fernflower, vavr, guava); opt-out KEEPCALLRESULTFACES,
     and implied by NORESPELLSCOPE: without the respelling, dropping the face dropped startDirect's only link for c.
     */
    private static final boolean KEEP_CALL_RESULT_FACES = Gate.isSet("KEEPCALLRESULTFACES")
                                                          || !WriteLinksAndModification.RESPELL_SCOPE;

    /*
     #218 plan (a) and CodeLaser/maddi-mod#43: a lambda that modifies a field of a local it captured
     ('Box b = new Box(a); Runnable r = () -> b.add("x")') reported 'b' modified, not 'b.lines': the captured local is
     kept as a closure variable, its field was filtered out with the lambda's own locals. A captured parameter's field
     was kept (a parameter's field is always accepted), so 'a' was modified when b was a parameter and not when b
     was a local holding 'new Box(a)'. A real field of a captured variable is kept as the variable is. Gate
     NOCAPTUREDFIELDS.
     */
    private static final boolean NO_CAPTURED_FIELDS = Gate.isSet("NOCAPTUREDFIELDS");

    private static boolean fieldOfCaptured(Variable v, Set<Variable> inClosure) {
        if (NO_CAPTURED_FIELDS || inClosure.isEmpty() || !(v instanceof FieldReference fr) || fr.scopeVariable() == null
            || Util.virtual(fr.fieldInfo())) {
            return false;
        }
        return inClosure.contains(Util.primary(v));
    }

    static boolean isFaceOfCallResult(Variable v) {
        return v instanceof FieldReference fr && fr.scopeVariable() == null && !fr.isStatic()
               && fr.scope() instanceof MethodCall;
    }

    static boolean isFaceOfObjectCreation(Variable v) {
        Variable primary = Util.primary(v);
        return primary instanceof ObjectCreationVariable
               && !primary.equals(v);
    }

    /*
     CodeLaser/maddi-mod#158, on by default since 2026-12-01; it was the experiment gate
     DROPCONSTFACES. '$_ce2.ownerType', '$_ce2.§$': a face of a
     constant marker. A constant has no fields, and one marker stands for the constant at every place it reaches, so
     its faces tie together the fields of everything that was ever assigned it. The rules that keep the marker itself
     out of compositions (see the engine's composite predicate) do not see a field reference scoped on it. In guava's
     recursive TypeResolver group, 'return new ParameterizedTypeImpl(owner == null ? null : resolveType(owner), ..)'
     exported such faces; re-imported and re-exported round the recursion they grew one field per lap, and the
     summaries of 22 methods alternate between two states for good. As for created objects (isFaceOfObjectCreation),
     the summary does not export them; the bare marker ('return ← $_ce2', a returned null) stays.
     */

    /*
     CodeLaser/maddi-mod#174, on by default since 2026-12-01 (opt-out NOPRIMITIVESHARES; it was the experiment gate
     PRIMITIVESHARES): in the rule that a modification does not
     travel over 'x ≈ y' when every field-level link behind it carries a fully immutable value
     (WriteLinksAndModification.sharesOnlyImmutable), a primitive counts as such a value. 'status.stepCount ←
     scope.next' copies an int; the two objects share nothing, and 'scope.end()' does not modify the status.
     */
    // settable for tests
    public static boolean PRIMITIVE_SHARES = !Gate.isSet("NOPRIMITIVESHARES");

    static boolean isFaceOfConstant(Variable v) {
        Variable primary = Util.primary(v);
        return primary instanceof MarkerVariable mv && mv.isConstant() && !primary.equals(v);
    }

    // DIAGNOSTIC (#23): TRIPDIAG=<fqn substring>. When a matching method trips the work ceiling, print its graph
    // sizes and a fingerprint of every input summary it read (its own previous METHOD_LINKS included), one line per
    // callee, so two linkings that cut at different places can be diffed for the input that changed.
    private static final String TRIP_DIAG = System.getenv("TRIPDIAG");
    // TRIPDIAG_FULL=<fqn substring>: also print the whole summary of the matching inputs
    private static final String TRIP_DIAG_FULL = System.getenv("TRIPDIAG_FULL");
    // LINKINPUTS=<fqn substring>: the same input fingerprint at EVERY linking of a matching method, tripped or not
    private static final String LINK_INPUTS = System.getenv("LINKINPUTS");
    // DIAGNOSTIC (#158): STMTLINKS=<fqn substring>[@<first pass>]. After every linking of a matching method from that
    // pass on, the links of every variable at every statement, one line each, to diff the phases of a ring inside
    // the method rather than at its summary.
    private static final String STMT_LINKS = Gate.get("STMTLINKS");

    private void printStatementLinks(MethodInfo methodInfo) {
        if (STMT_LINKS == null || methodInfo.methodBody() == null) return;
        int at = STMT_LINKS.indexOf('@');
        String name = at < 0 ? STMT_LINKS : STMT_LINKS.substring(0, at);
        int from = at < 0 ? 0 : Integer.parseInt(STMT_LINKS.substring(at + 1));
        int pass = diagPass.get();
        if (pass < from || !methodInfo.fullyQualifiedName().contains(name)) return;
        StringBuilder sb = new StringBuilder();
        printStatementLinks(methodInfo.methodBody(), pass, sb);
        System.out.print(sb);
    }

    private static void printStatementLinks(Block block, int pass, StringBuilder sb) {
        for (Statement statement : block.statements()) {
            VariableData vd = VariableDataImpl.of(statement);
            if (vd != null) {
                vd.variableInfoStream().forEach(vi -> sb.append("STMTLINKS pass=").append(pass).append(' ')
                        .append(statement.source().index()).append(' ').append(vi.variable().fullyQualifiedName())
                        .append(" : ").append(vi.linkedVariables()).append('\n'));
            }
            statement.subBlockStream().forEach(b -> printStatementLinks(b, pass, sb));
        }
    }
    private static final boolean LINK_OUT_FULL = Gate.isSet("LINKOUTFULL");
    private final AtomicInteger tripDiagCount = new AtomicInteger();
    // the analyzer\'s pass number as seen by the diagnostics: reset() is called once at the start of every pass
    private final AtomicInteger diagPass = new AtomicInteger();

    private void tripDiag(MethodInfo methodInfo, Graph graph) {
        int n = tripDiagCount.incrementAndGet();
        StringBuilder sb = new StringBuilder();
        sb.append("TRIPDIAG#").append(n).append(" pass=").append(diagPass.get()).append(" graph=").append(graph.size()).append(" closure=")
                .append(graph.sizeOfClosure()).append(" method=").append(methodInfo.fullyQualifiedName()).append('\n');
        Set<MethodInfo> inputs = new TreeSet<>(InfoOrder.INSTANCE);
        inputs.addAll(consumedSummaries.getOrDefault(methodInfo, Set.of()));
        inputs.add(methodInfo);
        for (MethodInfo callee : inputs) {
            MethodLinkedVariables mlv = callee.analysis().getOrNull(METHOD_LINKS, MethodLinkedVariablesImpl.class);
            String text = String.valueOf(mlv);
            sb.append("TRIPDIAG#").append(n).append("   ").append(Integer.toHexString(text.hashCode()))
                    .append(" len=").append(text.length()).append(' ').append(callee.fullyQualifiedName()).append('\n');
            if (TRIP_DIAG_FULL != null && callee.fullyQualifiedName().contains(TRIP_DIAG_FULL)) {
                sb.append("TRIPDIAG#").append(n).append("   FULL ").append(text.replace('\n', ' ')).append('\n');
            }
        }
        System.out.print(sb);
    }

    /**
     * Tests: what the link computation of a method took, the largest of its rounds. Recorded once
     * {@link #recordWork()} has been called.
     */
    public record WorkOf(long work, int vertices, int closure, boolean tripped) {
    }

    private volatile Map<String, WorkOf> workOf;

    public void recordWork() {
        workOf = new java.util.concurrent.ConcurrentHashMap<>();
    }

    public Map<String, WorkOf> workOf() {
        return workOf;
    }

    // the engine's diagnostic of the same name; read here, as the core is reached through its interface (TestCoreBoundary)
    private static final boolean TWIN_STATS = Gate.isSet("TWINSTATS");

    private void reportWork(MethodInfo methodInfo, SourceMethodComputer computer, boolean tripped) {
        Graph graph = computer.linkGraph.graph();
        long work = graph.work();
        Map<String, WorkOf> record = workOf;
        if (record != null) {
            record.merge(methodInfo.fullyQualifiedName(),
                    new WorkOf(work, graph.size(), graph.sizeOfClosure(), tripped),
                    (x, y) -> new WorkOf(Math.max(x.work, y.work), Math.max(x.vertices, y.vertices),
                            Math.max(x.closure, y.closure), x.tripped || y.tripped));
        }
        if (tripped && TRIP_DIAG != null && methodInfo.fullyQualifiedName().contains(TRIP_DIAG)
            || LINK_INPUTS != null && methodInfo.fullyQualifiedName().contains(LINK_INPUTS)) {
            tripDiag(methodInfo, graph);
        }
        if (WORK_DUMP != null && methodInfo.fullyQualifiedName().contains(WORK_DUMP)) {
            LOGGER.info("LINKDUMP method={} work={} variables={}\n{}", methodInfo.fullyQualifiedName(), work,
                    graph.size(), graph.printClosure());
        }
        if (IncrementalFixpointEngine.WORK_OPS && methodInfo.fullyQualifiedName().contains(System.getenv("WORKOPS"))) {
            LOGGER.info("WORKOPS {} work={} perOp={}", methodInfo.fullyQualifiedName(), work,
                    graph.workPerOp());
            LOGGER.info("WORKOPS-EXTRACTED {} {}", methodInfo.fullyQualifiedName(), graph.extracted());
            LOGGER.info("WORKOPS-DETAIL {} {}", methodInfo.fullyQualifiedName(), graph.workDetail());
            graph.expensiveEdges().forEach(e -> LOGGER.info("WORKOPS-EDGE {} {}",
                    methodInfo.fullyQualifiedName(), e));
        }
        if (TWIN_STATS && (tripped || work >= WORK_REPORT)) {
            graph.expensiveEdges().stream().filter(e -> e.startsWith("TWINS "))
                    .forEach(e -> LOGGER.info("TWINSTATS {} work={} {} method={}", tripped ? "TRIPPED" : "ok", work, e,
                            methodInfo.fullyQualifiedName()));
        }
        if (tripped || work >= WORK_REPORT) {
            LOGGER.info("LINKWORK {} work={} ceilingPct={} extractPct={} graph={} closure={} witnesses={} method={}",
                    tripped ? "TRIPPED" : "ok", work,
                    100 * work / Math.max(1, IncrementalFixpointEngine.workCeiling()),
                    100 * graph.extractionWork() / Math.max(1, work),
                    graph.size(), graph.sizeOfClosure(), graph.sizeOfWitnesses(),
                    methodInfo.fullyQualifiedName());
        } else if (LOGGER.isDebugEnabled()) {
            LOGGER.debug("LINKWORK ok work={} method={}", work, methodInfo.fullyQualifiedName());
        }
    }

    // an assignment to anything but a local (a field, an array element), or code whose modifications are its own
    // (a lambda, an anonymous class): conservatively, a modification not caused by a call
    private static boolean modifiesWithoutCause(Statement statement) {
        boolean[] found = {false};
        statement.visit(e -> {
            if (found[0]) return false;
            if (e instanceof Assignment a && !(a.variableTarget() instanceof LocalVariable)
                || e instanceof Lambda
                || e instanceof ConstructorCall cc && cc.anonymousClass() != null) {
                found[0] = true;
                return false;
            }
            return true;
        });
        return found[0];
    }

    public class SourceMethodComputer implements AutoCloseable {
        final MethodInfo methodInfo;
        final ExpressionVisitor expressionVisitor;
        final Set<Variable> erase = new HashSet<>();
        final Set<LocalVariable> variablesRepresentingConstants = new HashSet<>();
        final Variable returnVariable;
        final Set<Variable> modificationsOutsideVariableData = new HashSet<>();
        // #25: those of modificationsOutsideVariableData that some statement modified structurally
        final Set<Variable> modificationsOutsideStructural = new HashSet<>();
        // own-field slots assigned by callees invoked on 'this' or an own-field chain, rehomed to this
        // method's receiver; see ExpressionVisitor.methodCall and MethodLinkedVariables.assigned
        final Set<Variable> assignedInCallees = new HashSet<>();
        // own parameters handed to own functional parameters (MethodModification, PassedFunction)
        final Map<ParameterInfo, Set<String>> modifiedThroughPassedFunction = new HashMap<>();
        // CodeLaser/maddi-mod#178: InheritedModification.RECEIVER_OF_HINTED_BELOW, per parameter
        final Map<ParameterInfo, Set<MethodInfo>> receiverOfHintedBelow = new HashMap<>();
        // MODIFICATION_CAUSES: the callees causing this method's direct modifications, and whether one had none
        final Set<MethodInfo> modificationCauses = new HashSet<>();
        boolean modifiedWithoutCause;
        // #224 (Util.VARIABLE_CAUSES): per variable the statements modify, the causes the writer found
        final Map<Variable, Set<MethodInfo>> causesByVariable = new HashMap<>();
        final Stack<Links.Builder> yieldStack = new Stack<>();
        final LinkGraph linkGraph;
        final WriteLinksAndModification writeLinksAndModification;
        final FollowGraph followGraph;
        private final AlternativeEnds alternativeEnds; // null when off (#246)

        // CodeLaser/maddi-mod#285, ExportCollapse.OBJECTS_ON_TRIP: read by ExpressionVisitor.calleeSummary
        final boolean calleesAtObjectLevel;

        public SourceMethodComputer(MethodInfo methodInfo, boolean altSourcesOff, boolean calleesAtObjectLevel) {
            this.calleesAtObjectLevel = calleesAtObjectLevel;
            this.methodInfo = methodInfo;
            this.alternativeEnds = AlternativeEnds.enabled ? new AlternativeEnds(methodInfo) : null;
            // PER-METHOD synthetic numbering ($__rvN, $__cN, $_ceN...): a fresh counter per method makes the
            // names a deterministic function of the method's own structure — identical across iterations,
            // worklist subsets and processing orders. The previous LinkComputer-global counter shifted every
            // number whenever a subset/skip changed what ran before: ~5,600 spurious METHOD_LINKS "changes"
            // per full pass on a settled corpus (timefold run20), blocking convergence certification.
            // Cross-method collisions are harmless: synthetics are per-evaluation artifacts, and the summary's
            // modified set no longer carries synthetic-rooted faces (see the filter in go()).
            this.expressionVisitor = new ExpressionVisitor(javaInspector.runtime(),
                    javaInspector, options, new VirtualFieldComputer(javaInspector),
                    LinkComputerImpl.this, this, methodInfo, recursionPrevention,
                    new AtomicInteger());
            this.returnVariable = methodInfo.hasReturnValue() ? new ReturnVariableImpl(methodInfo) : null;

            // Options.objectGraphLinks: see IdLinkGraph.create
            boolean nullTerminal = options.nullConstantReturns();
            this.linkGraph = LinkGraph.create(javaInspector, methodInfo.fullyQualifiedName(),
                    options.checkDuplicateNames(), options.objectGraphLinks(), nullTerminal, altSourcesOff);
            this.followGraph = new FollowGraph(linkGraph.graph());
            this.writeLinksAndModification = new WriteLinksAndModification(javaInspector, virtualFieldComputer,
                    followGraph, methodInfo, options.checkReuse() ? reuseMismatches::add : null);
            this.writeLinksAndModification.alternativeEnds = alternativeEnds;
        }

        /** Its graph is no longer read: every computer made is closed, whatever became of it (CoreGraph.close). */
        @Override
        public void close() {
            linkGraph.graph().close();
        }

        // #253: the locals of the switch-expression arms evaluated in the current statement; they leave the graph
        // when the statement ends
        final Set<Variable> armLocals = new LinkedHashSet<>();

        // both methods called from ExpressionVisitor.evaluateSwitchEntry
        void startSwitchExpression(Variable primary) {
            yieldStack.push(new LinksImpl.Builder(primary));
        }

        Links endSwitchExpression() {
            return yieldStack.pop().build();
        }

        private TranslationMap replaceConstants(VariableData vd, Stage stage) {
            TranslateConstants tc = new TranslateConstants(javaInspector.runtime());
            for (LocalVariable lv : variablesRepresentingConstants) {
                if (!(lv.assignmentExpression() instanceof NullConstant) && !variesInLoop(lv)) {
                    assert lv.parameterizedType().arrays() == 0;
                    tc.put(lv, lv.assignmentExpression());
                }
            }
            Set<Variable> severalValues = new HashSet<>();
            if (vd != null) {
                for (VariableInfo vi : vd.variableInfoIterable(stage)) {
                    if (vi.linkedVariables() != null) {
                        for (Link l : vi.linkedVariables()) {
                            if (l.from().equals(vi.variable())
                                && l.linkNature().isIdenticalToOrAssignedFromTo()
                                && l.to() instanceof LocalVariable) {
                                Expression constant = tc.get(l.to());
                                // array-typed variables stay out of constant propagation (the assert that stood
                                // here fails on real code: an array local linked ≡ to a constant-holding local)
                                if (constant != null && !(constant instanceof NullConstant)
                                    && vi.variable().parameterizedType().arrays() == 0
                                    && !variesInLoop(vi.variable())) {
                                    if (severalValues.contains(vi.variable())) continue;
                                    Expression prev = tc.put(vi.variable(), constant);
                                    if (prev != null && !constant.equals(prev)) {
                                        // multiple values: and a third one does not make it a constant again (#289)
                                        tc.remove(vi.variable());
                                        severalValues.add(vi.variable());
                                    }
                                }
                            }
                        }
                    }
                }
            }
            return tc;
        }

        // TODO: copy linked variables of a variable in closure to others in the closure, to that closure
        // #9 (gate PARAMLOCAL): the reassigned parameters and their locals; the first statement of the body
        private java.util.Map<ParameterInfo, LocalVariable> parameterLocals = java.util.Map.of();
        private Statement firstStatementOfMethod;

        public MethodLinkedVariables go() {
            // #9 (gate PARAMLOCAL): a reassigned parameter is a local of the body, starting as the caller's object
            parameterLocals = io.codelaser.maddi.modification.prepwork.ParameterLocals
                    .locals(javaInspector.runtime(), methodInfo);
            if (!parameterLocals.isEmpty() && !methodInfo.methodBody().isEmpty()) {
                firstStatementOfMethod = methodInfo.methodBody().statements().getFirst();
                // stamped before the method: the join at a first statement that forks must not take it for a link
                // made in its alternatives
                String first = io.codelaser.maddi.modification.prepwork.StatementIndex.BEFORE_METHOD;
                parameterLocals.forEach((pi, lv) -> {
                    Links asLocal = new LinksImpl.Builder(lv).add(LinkNatureImpl.IS_ASSIGNED_FROM, pi).build();
                    linkGraph.addBeforeBlock(first, asLocal);
                    if (alternativeEnds != null) alternativeEnds.record("0", List.of(asLocal));
                });
            }
            oldInBlocks.clear();
            VariableData vd = doBlock(methodInfo.methodBody(), null, true);
            Links ofReturnValue = vd == null || returnVariable == null
                                  || !vd.isKnown(returnVariable.fullyQualifiedName())
                    ? LinksImpl.EMPTY
                    : emptyIfOnlySomeValue(vd.variableInfo(returnVariable).linkedVariables());
            if (AlternativeEnds.faces && alternativeEnds != null && ofReturnValue.primary() != null) {
                ofReturnValue = withoutExclusive(ofReturnValue);
            }
            if (ofReturnValue.primary() != null) ofReturnValue = liftLocallyIndexed(ofReturnValue, Set.of());
            ofReturnValue = withLiftedIntoReturnValue(ofReturnValue, vd);
            oldFieldValues = oldFieldValue ? oldFieldValues(vd) : Map.of();
            ofReturnValue = withOldFieldValuesReturned(ofReturnValue, vd);
            if (Gate.isSet("BTRACE") && methodInfo.name().contains(Gate.get("BTRACE"))) {
                System.out.println("BTRACE go() raw=" + (vd == null || returnVariable == null
                                                         || !vd.isKnown(returnVariable.fullyQualifiedName())
                        ? "?" : vd.variableInfo(returnVariable).linkedVariables())
                                   + " ofReturnValue=" + ofReturnValue);
            }
            // CodeLaser/maddi#91: a face of an object created INSIDE this method ('oc:337-26.selectionComparatorFactory.§$') is
            // anonymous to every caller: the caller can reach that object only through the return value or a
            // parameter's fields, and those paths are spelled on the return/parameter already. Re-exporting the
            // faces made summaries transitive dumps of callee-internal object graphs (timefold's selector
            // factories: 3,000-link summaries, 61 % of all summary links oc-faces, every caller re-importing and
            // re-exporting them). The bare marker ('return ← oc:N', fresh-object provenance) stays.
            // No exception for the return value's own faces ('ret.§$s ⊆ oc:N.§$s'): keeping even the one-hop
            // virtual ones cost timefold two extra MODREACH re-derivation rounds (56 -> 101 iterations). A consumer
            // that needs where a returned object's elements came from reads the callee's RETURN STATEMENT, where
            // the face links are intact; the summary is not the place.
            // COLLAPSEPROBE (measurement only): the summary before the export's deletions, see CollapseProbe
            CollapseProbe.Export probe = CollapseProbe.ON ? CollapseProbe.export(methodInfo.fullyQualifiedName()) : null;
            Links fullReturnValue = ofReturnValue;
            if (ofReturnValue.primary() != null) {
                ofReturnValue = ofReturnValue.removeIfFromTo(LinkComputerImpl::isFaceOfConstant);
            }
            ofReturnValue = withoutImpossibleFields(ofReturnValue);
            // collapse at the export (#158, default; NOCOLLAPSEEXPORT) collapses from the complete return value, after the parameters are known
            Links uncollapsedReturnValue = ExportCollapse.CREATED_ASSIGNED_ONLY && ofReturnValue.primary() != null
                    ? ExportCollapse.containedThroughPart(methodInfo.parameters().stream()
                    .map(pi -> filteredPi(pi, Set.of(), vd, inClosureOf(vd), true)).toList(), ofReturnValue)
                    : ofReturnValue;
            if (ofReturnValue.primary() != null) {
                ofReturnValue = ofReturnValue.removeIfFromTo(LinkComputerImpl::isFaceOfObjectCreation);
            }
            ofReturnValue = withoutFieldCycles(ofReturnValue);
            if (probe != null && fullReturnValue.primary() == null) probe.links(null, ofReturnValue);
            Set<ParameterInfo> paramsInOfReturnValue = ofReturnValue.stream()
                    .flatMap(Link::parameterStream)
                    .collect(Collectors.toUnmodifiableSet());
            Set<Variable> inClosure = inClosureOf(vd);
            List<Links> ofParameters;
            if (ExportCollapse.ON) {
                // collapse at the export (#158, default; NOCOLLAPSEEXPORT): the faces and the paths round a field cycle collapse instead of going.
                // The markers a caller can reach are read off every place; a parameter the collapsed return value
                // links to leaves that link to the return value, as for any other return link (filteredPi)
                Set<Variable> nameable = ExportCollapse.nameableMarkers(Stream.concat(
                        methodInfo.parameters().stream().map(pi -> withoutImpossibleFields(filteredPi(pi,
                                paramsInOfReturnValue, vd, inClosure, true))), Stream.of(uncollapsedReturnValue)).toList(),
                        true, true);
                ofReturnValue = ExportCollapse.collapse(uncollapsedReturnValue, true, true,
                        nameable);
                Set<ParameterInfo> paramsInCollapsed = ofReturnValue.stream().flatMap(Link::parameterStream)
                        .collect(Collectors.toUnmodifiableSet());
                ofParameters = methodInfo.parameters().stream()
                        .map(pi -> ExportCollapse.collapse(withoutImpossibleFields(filteredPi(pi, paramsInCollapsed,
                                        vd, inClosure, true)), true, true, nameable))
                        .toList();
            } else {
                ofParameters = methodInfo.parameters().stream()
                        .map(pi -> withoutImpossibleFields(withoutFieldCycles(filteredPi(pi, paramsInOfReturnValue,
                                vd, inClosure, false)))).toList();
            }
            if (ExportCollapse.CREATED_ASSIGNED_ONLY) {
                List<Links> places = ExportCollapse.createdAssignedOnly(
                        Stream.concat(ofParameters.stream(), Stream.of(ofReturnValue)).toList());
                ofParameters = List.copyOf(places.subList(0, places.size() - 1));
                ofReturnValue = places.getLast();
            }
            if (ExportCollapse.OWNERS_FACTS_ONCE) {
                List<Links> places = ExportCollapse.ownersFactsOnce(javaInspector.runtime(),
                        Stream.concat(ofParameters.stream(), Stream.of(ofReturnValue)).toList());
                ofParameters = List.copyOf(places.subList(0, places.size() - 1));
                ofReturnValue = places.getLast();
            }
            if (!KEEP_CALL_RESULT_FACES) {
                ofReturnValue = ofReturnValue.primary() == null ? ofReturnValue
                        : ofReturnValue.removeIfFromTo(LinkComputerImpl::isFaceOfCallResult);
                ofParameters = ofParameters.stream()
                        .map(l -> l.primary() == null ? l : l.removeIfFromTo(LinkComputerImpl::isFaceOfCallResult))
                        .toList();
            }
            Links detailedOfReturnValue = null;
            List<Links> detailedOfParameters = null;
            if (ExportCollapse.OBJECT_LEVEL > 0) {
                List<Links> places = Stream.concat(ofParameters.stream(), Stream.of(ofReturnValue)).toList();
                if (atObjectLevel.contains(methodInfo) || ExportCollapse.tooComplicated(places)) {
                    if (atObjectLevel.add(methodInfo)) {
                        LOGGER.debug("Summary at object level: {}", methodInfo);
                    }
                    if (ExportCollapse.OBJECT_LEVEL_OWN_DETAILS) {
                        detailedOfReturnValue = ofReturnValue;
                        detailedOfParameters = ofParameters;
                    }
                    ofParameters = ofParameters.stream().map(ExportCollapse::toObjectLevel).toList();
                    ofReturnValue = ExportCollapse.toObjectLevel(ofReturnValue);
                }
            }
            if (probe != null) {
                if (fullReturnValue.primary() != null) probe.links(fullReturnValue, ofReturnValue);
                for (int i = 0; i < ofParameters.size(); i++) {
                    probe.links(filteredPi(methodInfo.parameters().get(i), paramsInOfReturnValue, vd, inClosure,
                            true), ofParameters.get(i));
                }
            }
            Set<Variable> modified = vd == null ? Set.of()
                    : vd.variableInfoStream()
                    .filter(vi -> !vi.variable().equals(returnVariable)
                                  && (vi.isVariableInClosure()
                                      || LinkVariable.acceptForLinkedVariables(vi.variable())
                                      || fieldOfCaptured(vi.variable(), inClosure)))
                    .filter(VariableInfo::isModified)
                    .map(VariableInfo::variable)
                    .collect(Collectors.toUnmodifiableSet());
            Set<Variable> modifiedOutside = this.modificationsOutsideVariableData.stream()
                    .filter(v -> inClosure.contains(v) || LinkVariable.acceptForLinkedVariables(v)
                                 || fieldOfCaptured(v, inClosure))
                    .collect(Collectors.toUnmodifiableSet());
            Set<Variable> allModified = Stream.concat(modified.stream(), modifiedOutside.stream())
                    .collect(Collectors.toUnmodifiableSet());
            // #25: deep-only when every source that has the variable modified has it modified in its hidden content only
            Set<Variable> deepOnlyInVd = vd == null ? Set.of()
                    : vd.variableInfoStream()
                    .filter(vi -> modified.contains(vi.variable()) && vi.isStructurallyUnmodified())
                    .map(VariableInfo::variable)
                    .collect(Collectors.toUnmodifiableSet());
            Predicate<Variable> deepOnly = v ->
                    (!modified.contains(v) || deepOnlyInVd.contains(v))
                    && (!modifiedOutside.contains(v) || !modificationsOutsideStructural.contains(v));
            Set<Variable> allDeepOnly = allModified.stream().filter(deepOnly).collect(Collectors.toUnmodifiableSet());
            // the SUMMARY must not carry IntermediateVariable-rooted entries ($__rvN, $__rvN.field faces):
            // per-evaluation scratch artifacts a caller cannot resolve — dead weight whose counter-dependent
            // names made recomputed summaries spuriously unequal. MarkerVariables ($_fiN, $_ceN) STAY: their
            // modified-ness deliberately crosses the boundary (a functional-interface marker's star tells the
            // call site the SAM modifies, TestStaticValuesRecord 'interface in between').
            // #174: a constant of THIS method ('$_ce1', a literal it hands to a modifying
            // call) is not exported as modified: a literal cannot be modified, and under the per-method numbering of
            // constants (#180) the caller reads the name as one of its own constants (Timefold's solve: phaseEnded's
            // '$_ce1' became the 'true' that 'this.terminationStatus ≥ $_ce1' holds, and the field was modified)
            Set<Variable> summaryModified = allModified.stream()
                    .filter(v -> !(Util.primary(v) instanceof IntermediateVariable))
                    .filter(v -> !(v instanceof MarkerVariable mv && mv.isConstant()))
                    .filter(v -> !goesRoundAFieldCycle(v))
                    .filter(v -> !readsAnImpossibleField(v))
                    .collect(Collectors.toUnmodifiableSet());
            if (probe != null) {
                probe.variables(true, allModified.stream()
                        .filter(v -> !(Util.primary(v) instanceof IntermediateVariable))
                        .collect(Collectors.toUnmodifiableSet()), summaryModified);
            }
            Set<Variable> summaryDeepOnly = summaryModified.stream().filter(allDeepOnly::contains)
                    .collect(Collectors.toUnmodifiableSet());
            // own-field SLOT writes, orthogonal to the object-modification set above: prepwork's
            // per-variable assignment record is the source of truth for this method's body; callee
            // assignments on 'this'/own-field receivers arrive via assignedInCallees. The
            // @IgnoreModifications opt-out mirrors ExpressionVisitor.assignment's modified handling.
            Set<Variable> assignedOwnFieldsFull = Stream.concat(
                            vd == null ? Stream.of() : vd.variableInfoStream()
                                    .filter(vi -> vi.variable() instanceof FieldReference fr
                                                  && fr.scopeIsRecursivelyThis()
                                                  && !LazyCacheField.isMemoSlot(fr.fieldInfo())
                                                  && !vi.assignments().isEmpty())
                                    .map(VariableInfo::variable),
                            assignedInCallees.stream())
                    .collect(Collectors.toUnmodifiableSet());
            Set<Variable> assignedOwnFields = assignedOwnFieldsFull.stream()
                    // the bound of the modified set and of the links, see goesRoundAFieldCycle: without it two
                    // types whose fields point at each other (ActiveMQ's TransportConnection.duplexBridge and
                    // DemandForwardingBridgeSupport.duplexInitiatingConnection) hand each other's assigned slots
                    // round, one lap deeper per round, and the summaries never stop changing (#158)
                    .filter(v -> !goesRoundAFieldCycle(v))
                    .filter(v -> !readsAnImpossibleField(v))
                    .collect(Collectors.toUnmodifiableSet());
            if (probe != null) {
                probe.variables(false, assignedOwnFieldsFull, assignedOwnFields);
                probe.commit();
            }
            MethodLinkedVariablesImpl summary = new MethodLinkedVariablesImpl(ofReturnValue, ofParameters, summaryModified,
                    assignedOwnFields, summaryDeepOnly);
            MethodLinkedVariables mlv = detailedOfParameters == null ? summary
                    : summary.withDetails(detailedOfReturnValue, detailedOfParameters);
            if (graphDump(methodInfo)) {
                System.out.println("GRAPHDUMP\tR\t" + methodInfo.fullyQualifiedName() + "\t" + mlv);
            }
            if (Gate.isSet("BTRACE") && methodInfo.name().contains(Gate.get("BTRACE"))) {
                System.out.println("BTRACE go() mlv=" + mlv);
            }
            copyModificationsIntoMethod(allModified, allDeepOnly, inClosure, mlv);
            if (vd != null) copyDowncastIntoParameters(vd);
            writeModifiedThroughPassedFunction(allModified);
            writeReceiverOfHintedBelow(allModified);

            countSourceMethods.incrementAndGet();
            return mlv;
        }

        void recordReceiverOfHintedBelow(ParameterInfo parameterInfo, MethodInfo hintedBelow) {
            receiverOfHintedBelow.computeIfAbsent(parameterInfo, _ -> new HashSet<>()).add(hintedBelow);
        }

        /*
        As writeModifiedThroughPassedFunction: last write wins, and a parameter modified some other way gets the empty
        set, its callers mark their argument whatever its type. SetOfMethodInfoImpl compares by identity, so the same
        content is not written again: a new object would make every caller's cached link computation stale.
         */
        private void writeReceiverOfHintedBelow(Set<Variable> allModified) {
            for (ParameterInfo pi : methodInfo.parameters()) {
                Set<MethodInfo> methods = receiverOfHintedBelow.get(pi);
                Set<MethodInfo> content = methods == null || allModified.contains(pi) ? Set.of() : Set.copyOf(methods);
                var analysis = pi.analysis();
                synchronized (analysis) {
                    Value.SetOfMethodInfo current = analysis.getOrNull(InheritedModification.RECEIVER_OF_HINTED_BELOW,
                            ValueImpl.SetOfMethodInfoImpl.class);
                    if (current != null) {
                        Set<MethodInfo> currentContent = new HashSet<>();
                        current.methodInfoSet().forEach(currentContent::add);
                        if (currentContent.equals(content)) continue;
                    }
                    Value.SetOfMethodInfo value = new ValueImpl.SetOfMethodInfoImpl();
                    content.forEach(value::add);
                    if (analysis.haveAnalyzedValueFor(InheritedModification.RECEIVER_OF_HINTED_BELOW)) {
                        analysis.overwrite(InheritedModification.RECEIVER_OF_HINTED_BELOW, value);
                    } else if (!value.isDefault()) {
                        analysis.set(InheritedModification.RECEIVER_OF_HINTED_BELOW, value);
                    }
                }
            }
        }

        void recordModifiedThroughPassedFunction(ParameterInfo parameterInfo, String entry) {
            modifiedThroughPassedFunction.computeIfAbsent(parameterInfo, _ -> new HashSet<>()).add(entry);
        }

        /*
        Recomputed with every link computation of the method, so last-write-wins (the LINKED_VARIABLES_ARGUMENTS
        discipline). A parameter that is ALSO modified some other way gets the empty set: its callers mark their
        argument whatever function they pass.
         */
        private void writeModifiedThroughPassedFunction(Set<Variable> allModified) {
            for (ParameterInfo pi : methodInfo.parameters()) {
                Set<String> through = modifiedThroughPassedFunction.get(pi);
                // #261: a call may reach an override, whose entries count as its verdict does (Util.dispatchUnion);
                // an override that modifies the parameter anyway makes the verdict 'modified', without entries
                if (Util.dispatchUnion(methodInfo)) {
                    if (Util.implementationModifiesParameter(methodInfo, pi.index(), false)) {
                        through = null;
                    } else {
                        Set<String> ofOverrides = Util.implementationPassedFunctionEntries(methodInfo, pi.index());
                        if (!ofOverrides.isEmpty()) {
                            Set<String> union = new HashSet<>(ofOverrides);
                            if (through != null) union.addAll(through);
                            through = union;
                        }
                    }
                }
                Value.SetOfStrings value = through == null || allModified.contains(pi)
                        ? ValueImpl.SetOfStringsImpl.EMPTY_SET
                        : new ValueImpl.SetOfStringsImpl(Set.copyOf(through));
                var analysis = pi.analysis();
                synchronized (analysis) {
                    if (analysis.haveAnalyzedValueFor(PropertyImpl.MODIFIED_THROUGH_PASSED_FUNCTION)) {
                        analysis.overwrite(PropertyImpl.MODIFIED_THROUGH_PASSED_FUNCTION, value);
                    } else if (!value.isDefault()) {
                        analysis.set(PropertyImpl.MODIFIED_THROUGH_PASSED_FUNCTION, value);
                    }
                }
            }
        }

        private void copyDowncastIntoParameters(VariableData vd) {
            Map<ParameterInfo, Map<Variable, Set<TypeInfo>>> all = new HashMap<>();
            for (VariableInfo vi : vd.variableInfoIterable()) {
                ParameterInfo pi = Util.parameterPrimaryOrNull(vi.variable());
                if (pi != null) {
                    Value.SetOfTypeInfo fromVariable = vi.analysis().getOrDefault(DOWNCAST_VARIABLE,
                            ValueImpl.SetOfTypeInfoImpl.EMPTY);
                    if (!fromVariable.typeInfoSet().isEmpty()) {
                        Map<Variable, Set<TypeInfo>> map = all.computeIfAbsent(pi, _ -> new HashMap<>());
                        map.merge(vi.variable(), fromVariable.typeInfoSet(),
                                (s0, s1) ->
                                        Stream.concat(s0.stream(), s1.stream()).collect(Collectors.toUnmodifiableSet()));
                    }
                }
            }
            for (Map.Entry<ParameterInfo, Map<Variable, Set<TypeInfo>>> entry : all.entrySet()) {
                ParameterInfo pi = entry.getKey();
                var v2tiSet = new ValueImpl.VariableToTypeInfoSetImpl(entry.getValue());
                if (TolerantWrite.setAllowControlledOverwrite(pi.analysis(), PropertyImpl.DOWNCAST_PARAMETER, v2tiSet)) {
                    propertiesChanged.incrementAndGet();
                }
            }
        }

        /*
         #224: per variable of the summary the method modifies, its causes (a variable no statement recorded causes
         for: the method's own); the method's causes are those of the variables that make it modifying, and the
         method itself where its own static state or the dispatch union does.
         */
        private void writeVariableCauses(Set<Variable> modified, Set<Variable> inClosure, boolean methodModified) {
            Map<Variable, Set<MethodInfo>> perVariable = new HashMap<>();
            Set<MethodInfo> methodCauses = new HashSet<>();
            for (Variable v : modified) {
                Set<MethodInfo> c = causesByVariable.get(v);
                Set<MethodInfo> causes = c == null || c.isEmpty() ? Set.of(methodInfo) : Set.copyOf(c);
                // the method alone is what a caller assumes without an entry (MethodModification): left out
                if (!causes.equals(Set.of(methodInfo))) perVariable.put(v, causes);
                if (v instanceof This thisVar && methodInfo.typeInfo().isEqualToOrInnerClassOf(thisVar.typeInfo())
                    || v instanceof FieldReference fr && fr.scopeIsRecursivelyThis()
                    || inClosure.contains(v)) {
                    methodCauses.addAll(causes);
                }
            }
            if (modifiesOwnStaticState(methodInfo) || Util.dispatchUnion(methodInfo)) methodCauses.add(methodInfo);
            Value.SetOfMethodInfo causes = new ValueImpl.SetOfMethodInfoImpl();
            // the method alone tells the fold what no causes tell it (AbstractMethodAnalyzerImpl
            // .modifiesOnlyThroughUnion): not written, the results files stay as they were
            if (methodModified && !methodCauses.isEmpty() && !methodCauses.equals(Set.of(methodInfo))) {
                methodCauses.forEach(causes::add);
            }
            VariableCauses variableCauses = new VariableCauses(Map.copyOf(perVariable));
            // in a call cycle the computation can have read these causes: an equal set in a new object, which has no
            // equality of its own, would make its recording unusable (see CausesSnapshot)
            Value.SetOfMethodInfo stored = CAUSES_RECORDED ? null : CausesSnapshot.of(methodInfo).methodCauses;
            if (stored != null && CausesSnapshot.set(stored).equals(CausesSnapshot.set(causes))) causes = stored;
            methodInfo.analysis().overwrite(MODIFICATION_CAUSES, causes);
            methodInfo.analysis().overwrite(Util.VARIABLE_CAUSES, variableCauses);
        }

        // MODTRACE=<method fqn substring>: what decides the method's non-modifying verdict (diagnostic)
        private static final String MOD_TRACE = System.getenv("MODTRACE");

        /** @param deepOnly the subset of {@code modified} modified only in its hidden content (#25) */
        private void copyModificationsIntoMethod(Set<Variable> modified, Set<Variable> deepOnly, Set<Variable> inClosure,
                                                 MethodLinkedVariables mlv) {
            // a throw-only placeholder with implementations: its modification is their union, written by the
            // abstract-method analyzer; the throwing body would claim @NotModified for every call (work list O2)
            if (!methodInfo.isAbstract() && Util.unionOverImplementations(methodInfo)) {
                return;
            }
            boolean methodModified = false;
            boolean methodStructurallyModified = false;
            boolean[] paramsModified = new boolean[methodInfo.parameters().size()];
            boolean[] paramsStructurallyModified = new boolean[methodInfo.parameters().size()];
            for (Variable v : modified) {
                boolean structural = !deepOnly.contains(v);
                // ENCLOSING types count too: a modified Outer.this (explicit or implicit receiver of a
                // modifying call) is reachable from the inner this via the synthetic outer reference, so it
                // is part of this method's receiver object graph (semantic audit 2026-07-18: guava
                // CompactHashMap.EntrySetView.remove was nonModifying while delegating to removeHelper)
                if (v instanceof This thisVar && methodInfo.typeInfo().isEqualToOrInnerClassOf(thisVar.typeInfo())
                    || v instanceof FieldReference fr && fr.scopeIsRecursivelyThis()
                    || inClosure.contains(v)) {
                    methodModified = true;
                    // a field of the receiver is its accessible content: modified structurally, the receiver is too
                    if (structural) methodStructurallyModified = true;
                } else if (v instanceof ParameterInfo pi && pi.methodInfo().equals(methodInfo)) {
                    paramsModified[pi.index()] = true;
                    if (structural) paramsStructurallyModified[pi.index()] = true;
                }
            }
            // the type's own static state is state like any other: 'modifications are modifications' (road §050,
            // the book's CountAccess.getK() is @Modified)
            if (!methodModified && modifiesOwnStaticState(methodInfo)) {
                methodModified = true;
                methodStructurallyModified = true;
            }
            // DISPATCHUNION=1: a call through an overridden concrete method may reach any override, so the body's
            // verdict is folded with theirs (Util.dispatchUnion, Util.implementationModifies).
            if (Util.dispatchUnion(methodInfo)) {
                if (Util.implementationModifies(methodInfo, false)) methodModified = true;
                if (Util.implementationModifies(methodInfo, true)) methodStructurallyModified = true;
                for (int i = 0; i < paramsModified.length; i++) {
                    if (Util.implementationModifiesParameter(methodInfo, i, false)) paramsModified[i] = true;
                    if (Util.implementationModifiesParameter(methodInfo, i, true)) paramsStructurallyModified[i] = true;
                }
            }
            // #125: an explicit @NotModified(contract = true) on a parameter of a method with a body decides it,
            // over the body and over the dispatch union above (Util.explicitNotModifiedContractOnBody)
            for (ParameterInfo pi : methodInfo.parameters()) {
                if (Util.explicitNotModifiedContractOnBody(pi)) {
                    paramsModified[pi.index()] = false;
                    paramsStructurallyModified[pi.index()] = false;
                }
            }
            // handed to one of our own functional parameters, whole or an element of it: recorded, not marked; its
            // callers resolve the entry with the function they pass (PassedFunction, CodeLaser/maddi-mod#67, #69)
            if (!NO_UNION_CAUSES && Util.NO_VARIABLE_CAUSES) {
                Value.SetOfMethodInfo causes = new ValueImpl.SetOfMethodInfoImpl();
                if (methodModified && !modifiedWithoutCause && !modifiesOwnStaticState(methodInfo)
                    && !Util.dispatchUnion(methodInfo)) {
                    modificationCauses.forEach(causes::add);
                }
                methodInfo.analysis().overwrite(MODIFICATION_CAUSES, causes);
            } else if (!NO_UNION_CAUSES) {
                writeVariableCauses(modified, inClosure, methodModified);
            }
            if (MOD_TRACE != null && methodInfo.fullyQualifiedName().contains(MOD_TRACE)) {
                System.out.println("MODTRACE " + methodInfo.fullyQualifiedName() + " methodModified=" + methodModified
                                   + " modified=" + modified + " deepOnly=" + deepOnly + " inClosure=" + inClosure
                                   + " ownStatic=" + modifiesOwnStaticState(methodInfo)
                                   + " dispatchUnion=" + Util.dispatchUnion(methodInfo));
            }
            Value.Bool nonModifying = ValueImpl.BoolImpl.from(!methodModified);
            if (TolerantWrite.setAllowControlledOverwrite(methodInfo.analysis(), PropertyImpl.NON_MODIFYING_METHOD, nonModifying, methodInfo)) {
                propertiesChanged.incrementAndGet();
            }
            if (TolerantWrite.setAllowControlledOverwrite(methodInfo.analysis(), PropertyImpl.STRUCTURALLY_NON_MODIFYING_METHOD,
                    ValueImpl.BoolImpl.from(!methodStructurallyModified), methodInfo)) {
                propertiesChanged.incrementAndGet();
            }
            for (ParameterInfo pi : methodInfo.parameters()) {
                Links links = mlv.ofParameters().get(pi.index());
                if (links.stream().noneMatch(l -> l.to().variableStreamDescend()
                        .anyMatch(v -> v instanceof FieldReference fr && inCurrentHierarchy(fr.fieldInfo().owner())))) {
                    Value.Bool unmodified = ValueImpl.BoolImpl.from(!paramsModified[pi.index()]);
                    if (TolerantWrite.setAllowControlledOverwrite(pi.analysis(), PropertyImpl.UNMODIFIED_PARAMETER, unmodified, pi)) {
                        propertiesChanged.incrementAndGet();
                    }
                    if (TolerantWrite.setAllowControlledOverwrite(pi.analysis(), PropertyImpl.STRUCTURALLY_UNMODIFIED_PARAMETER,
                            ValueImpl.BoolImpl.from(!paramsStructurallyModified[pi.index()]), pi)) {
                        propertiesChanged.incrementAndGet();
                    }
                } // else: we'll need to wait until we know about all the links of the field; see TestFieldAnalyzer
            }
        }

        private boolean inCurrentHierarchy(TypeInfo typeInfo) {
            return typeInfo.equals(methodInfo.typeInfo())
                   || methodInfo.typeInfo().superTypesExcludingJavaLangObject().contains(typeInfo);
        }

        /*
         Does the method modify the static state its type owns (OwnStaticState)? A constructor is modifying already; a
         static initializer block is the static state's constructor, and so is exempt.

         STATIC_STATE_MODIFIED_METHOD says, once the static side effect analyzer has decided it, at the end of the
         method's type. A method is linked before that, and its NON_MODIFYING_METHOD may not go from true to false
         later, so until then the body gives the same evidence directly: an assignment to an own static field or a
         field of one ('++count'), a modifying call on one ('COUNTER.incrementAndGet()'), a callee whose decided set
         holds an own type, or an own static method already known to modify.
         */
        private static boolean modifiesOwnStaticState(MethodInfo methodInfo) {
            Boolean decided = OwnStaticState.decidedModifiesOwn(methodInfo);
            if (decided != null) return decided;
            if (methodInfo.methodBody() == null || methodInfo.methodBody().isEmpty()) return false;
            AtomicBoolean found = new AtomicBoolean();
            methodInfo.methodBody().visit(e -> {
                if (found.get()) return false;
                if (e instanceof Assignment a && OwnStaticState.assigns(methodInfo, a)
                    || e instanceof MethodCall mc && (OwnStaticState.callOn(methodInfo, mc) && modifying(mc.methodInfo())
                                                      || mc.methodInfo() != methodInfo
                                                         && calleeModifiesOwnStaticState(methodInfo, mc.methodInfo()))) {
                    found.set(true);
                }
                return true;
            });
            return found.get();
        }

        private static boolean modifying(MethodInfo callee) {
            return callee.analysis().getOrDefault(PropertyImpl.NON_MODIFYING_METHOD, ValueImpl.BoolImpl.TRUE).isFalse();
        }

        private static boolean calleeModifiesOwnStaticState(MethodInfo methodInfo, MethodInfo callee) {
            Value.SetOfTypeInfo set = callee.analysis().getOrNull(PropertyImpl.STATIC_STATE_MODIFIED_METHOD,
                    ValueImpl.SetOfTypeInfoImpl.class);
            if (set != null) return set.typeInfoSet().stream().anyMatch(t -> OwnStaticState.owns(methodInfo, t));
            // not decided yet: a method of the same type. Without a receiver, a static one modifies static state only
            return callee.isStatic() && OwnStaticState.owns(methodInfo, callee.typeInfo()) && modifying(callee);
        }

        private Links emptyIfOnlySomeValue(Links links) {
            if (links == null) return LinksImpl.EMPTY;
            if (links.stream().allMatch(l ->
                    l.to() instanceof MarkerVariable mv && (mv.isSomeValue() || mv.isConstant()))) {
                // see Options.nullConstantReturns: a returned null is the one marker a caller must still see
                if (options.nullConstantReturns()) {
                    Links nulls = links.removeIfTo(v -> !isNullConstant(v));
                    if (!nulls.isEmpty()) return nulls;
                }
                return LinksImpl.EMPTY;
            }
            if (!links.isEmpty()) {
                // remove links to lambda parameters, which we keep for VL2O in VariableInfo.linkedVariables
                Links links2 = links.removeIfTo(this::isParameterOfStrictlyEnclosed);
                // remove SomeValue unless p0 is present
                ParameterInfo p0 = methodInfo.parameters().isEmpty() ? null : methodInfo.parameters().getFirst();
                if (p0 == null || links2.stream().noneMatch(l ->
                        l.from().equals(links2.primary()) &&
                        l.linkNature().isIdenticalToOrAssignedFromTo() &&
                        l.to() instanceof ParameterInfo pi && pi.equals(p0))) {
                    return links2.removeIfTo(v -> v instanceof MarkerVariable mv && mv.isSomeValue());
                }
                return links2;
            }
            return links;
        }

        private static boolean isNullConstant(Variable v) {
            return v instanceof MarkerVariable mv && mv.isConstant() && mv.assignmentExpression() instanceof NullConstant;
        }

        /*
         CodeLaser/maddi-mod#192: what the body assigns to a ref or out parameter, the caller's variable holds after the
         call. The body assigns the parameter's local (ParameterLocals), so the local's links at the end are exported as
         the parameter's: 'Swap(ref p, ref q)' gives 'p ← q' and 'q ← p', the right sides being the values on entry.
         A link of the local to its own parameter (not reassigned on some path) says nothing to the caller.
         Gate NOBYREFERENCEEXIT.
         */
        private Links withExitValue(ParameterInfo pi, VariableData vd, Links ofParameter) {
            if (NO_BY_REFERENCE_EXIT || !pi.passing().assignsArgument()) return ofParameter;
            LocalVariable local = parameterLocals.get(pi);
            if (local == null || !vd.isKnown(local.fullyQualifiedName())) return ofParameter;
            // every exit: the last statement knows nothing of what an earlier 'return' left in the local
            List<Links> atExits = new ArrayList<>();
            atExits.add(vd.variableInfo(local).linkedVariables());
            methodInfo.methodBody().visit(e -> {
                if (e instanceof Lambda || e instanceof ConstructorCall cc && cc.anonymousClass() != null) return false;
                if (e instanceof ReturnStatement rs) {
                    VariableData atReturn = VariableDataImpl.of(rs);
                    if (atReturn != null && atReturn != vd && atReturn.isKnown(local.fullyQualifiedName())) {
                        atExits.add(atReturn.variableInfo(local).linkedVariables());
                    }
                }
                return true;
            });
            TranslationMap tm = new VariableTranslationMap(javaInspector.runtime()).put(local, pi);
            Links.Builder builder = ofParameter == null || ofParameter.primary() == null
                    ? new LinksImpl.Builder(pi) : new LinksImpl.Builder(ofParameter);
            for (Links ofLocal : atExits) {
                if (ofLocal == null || ofLocal.primary() == null) continue;
                for (Link link : ofLocal) {
                    if (pi.equals(Util.primary(link.to()))) continue;
                    Variable from = tm.translateVariableRecursively(link.from());
                    if (!builder.contains(from, link.linkNature(), link.to())) {
                        builder.add(from, link.linkNature(), link.to());
                    }
                }
            }
            return builder.build();
        }

        private static final boolean NO_BY_REFERENCE_EXIT = Gate.isSet("NOBYREFERENCEEXIT");

        /*
         CodeLaser/maddi-mod#307, on by default, opt-out NOOLDFIELDVALUE: 'Q s = seq.latest; seq = null; s.nt = t'. At the end, t is linked to
         's.nt', and s still to the value the field had ('s ← this.seq.latest'), but the field's own vertex is gone or
         stands for the new value, and the local does not reach the summary. The object may well be known to others, so
         the summary says it with the name the caller has for it: 0:t → this.seq.latest.nt. The same for what is returned.
         A field's name in a summary then stands for the value on entry as well as for the one on exit, as it did
         already for 'Q s = q; q = null; return s'. Settable for tests.
         */
        private Map<Variable, List<Variable>> oldFieldValues = Map.of();

        private Map<Variable, List<Variable>> oldFieldValues(VariableData vd) {
            if (vd == null) return Map.of();
            Map<Variable, List<Variable>> map = new HashMap<>();
            Map<Variable, Set<Variable>> copies = new HashMap<>();
            vd.variableInfoStream().forEach(vi -> {
                Links links = vi.linkedVariables();
                Variable local = vi.variable();
                if (links == null || !(local instanceof LocalVariable) || local instanceof IntermediateVariable
                    || local instanceof MarkerVariable || vi.isVariableInClosure()) {
                    return;
                }
                for (Link link : links) {
                    if (link.linkNature().isAssignedFrom() && local.equals(link.from())
                        && link.to() instanceof FieldReference field && !Util.virtual(field)
                        && LinkVariable.acceptForLinkedVariables(field)
                        && reassigned(vd, field) && !holds(vd, field, local)) {
                        map.computeIfAbsent(local, _ -> new ArrayList<>()).add(field);
                    } else if (link.linkNature().isAssignedFrom() && local.equals(link.from())
                               && link.to() instanceof LocalVariable) {
                        copies.computeIfAbsent(link.to(), _ -> new HashSet<>()).add(local);
                    }
                }
            });
            // 'Q s = q; Q r = s': r holds the old value as well
            Deque<Variable> todo = new ArrayDeque<>(map.keySet());
            while (!todo.isEmpty()) {
                Variable local = todo.removeFirst();
                for (Variable copy : copies.getOrDefault(local, Set.of())) {
                    List<Variable> fields = map.computeIfAbsent(copy, _ -> new ArrayList<>());
                    boolean added = false;
                    for (Variable field : List.copyOf(map.get(local))) {
                        if (!fields.contains(field)) added |= fields.add(field);
                    }
                    if (added) todo.addLast(copy);
                }
            }
            return map;
        }

        // the field, or a variable on the way to it, gets a value in this method. A field can stop mentioning the local for
        // other reasons (two locals that swap what they hold in a branch, fernflower's FastSparseSet.equals)
        private static boolean reassigned(VariableData vd, FieldReference field) {
            for (Variable v = field; v instanceof FieldReference fr; v = fr.scopeVariable()) {
                VariableInfoContainer vic = vd.variableInfoContainerOrNull(v.fullyQualifiedName());
                if (vic != null && !vic.best().assignments().isEmpty()) return true;
            }
            return false;
        }

        // the field still has the value that was assigned to the local: its links say so themselves
        private static boolean holds(VariableData vd, Variable field, Variable local) {
            VariableInfoContainer vic = vd.variableInfoContainerOrNull(field.fullyQualifiedName());
            Links links = vic == null ? null : vic.best().linkedVariables();
            return links != null && links.stream().anyMatch(l -> local.equals(l.to()));
        }

        // the links found at the end of a block, whose locals are not known after it ('try { Q s = seq.latest; .. }', guava's
        // ExecutionSequencer): by parameter, or the return variable
        private final Map<Variable, Set<Link>> oldInBlocks = new HashMap<>();

        private void collectOldFieldValues(VariableData vd) {
            Map<Variable, List<Variable>> map = oldFieldValues(vd);
            if (map.isEmpty()) return;
            for (ParameterInfo pi : methodInfo.parameters()) {
                VariableInfoContainer vic = vd.variableInfoContainerOrNull(pi.fullyQualifiedName());
                Links links = vic == null ? null : vic.best().linkedVariables();
                if (links == null) continue;
                List<Link> old = inOldValues(links, map);
                if (!old.isEmpty()) oldInBlocks.computeIfAbsent(pi, _ -> new LinkedHashSet<>()).addAll(old);
            }
            List<Link> returned = returnedOldValues(vd, map);
            if (!returned.isEmpty()) {
                oldInBlocks.computeIfAbsent(returnVariable, _ -> new LinkedHashSet<>()).addAll(returned);
            }
        }

        // 'seq.latest.nt = t; seq = null': the parameter's link to something below a field ends where the field gets its first
        // value in this method. Not a link to the field itself ('f = t; f = null' keeps nothing), and not when the field had
        // a value of this method already
        private void collectBelowReassigned(VariableData before, VariableData after) {
            for (ParameterInfo pi : methodInfo.parameters()) {
                VariableInfoContainer vic = before.variableInfoContainerOrNull(pi.fullyQualifiedName());
                Links links = vic == null ? null : vic.best().linkedVariables();
                if (links == null) continue;
                for (Link link : links) {
                    if (link.to() instanceof FieldReference fr && fr.scopeVariable() instanceof FieldReference above
                        && !Util.isVirtualModification(fr) && LinkVariable.acceptForLinkedVariables(link.to())
                        && !reassigned(before, above) && reassigned(after, above)) {
                        oldInBlocks.computeIfAbsent(pi, _ -> new LinkedHashSet<>())
                                .add(new LinksImpl.LinkImpl(link.from(), link.linkNature(), link.to()));
                    }
                }
            }
        }

        private List<Link> inOldValues(Links links, Map<Variable, List<Variable>> map) {
            List<Link> result = new ArrayList<>();
            for (Link link : links) {
                for (Variable field : map.getOrDefault(Util.primary(link.to()), List.of())) {
                    result.add(new LinksImpl.LinkImpl(link.from(), link.linkNature(), inOldValue(link.to(), field)));
                }
            }
            return result;
        }

        // the return value has no links to locals of its own: read off the local
        private List<Link> returnedOldValues(VariableData vd, Map<Variable, List<Variable>> map) {
            if (map.isEmpty() || returnVariable == null) return List.of();
            List<Link> result = new ArrayList<>();
            map.forEach((local, fields) -> {
                for (Link link : vd.variableInfo(local.fullyQualifiedName()).linkedVariables()) {
                    if (!rootedAtReturn(link.to())) continue;
                    for (Variable field : fields) {
                        result.add(new LinksImpl.LinkImpl(link.to(), link.linkNature().reverse(),
                                inOldValue(link.from(), field)));
                    }
                }
            });
            return result;
        }

        void storedByCallee(MethodLinkedVariables callee, List<Result> arguments) {
            if (alternativeEnds != null) alternativeEnds.stored(callee, arguments);
        }

        void storedInExpression(Variable target, Variable scopePrimary, Map<Variable, Links> links) {
            if (alternativeEnds != null) alternativeEnds.storedInExpression(target, scopePrimary, links);
        }

        void resultOfCall(Links links) {
            if (alternativeEnds != null) alternativeEnds.result(links);
        }

        private Links withoutExclusive(Links links) {
            if (links.stream().noneMatch(alternativeEnds::exclusive)) return links;
            Links.Builder builder = new LinksImpl.Builder(links.primary());
            for (Link link : links) {
                if (!alternativeEnds.exclusive(link)) {
                    builder.add(link.from(), link.linkNature(), link.to(), link.mediated());
                }
            }
            return builder.build();
        }

        private Links withOldFieldValues(ParameterInfo pi, Links links) {
            return withOld(pi, links, inOldValues(links, oldFieldValues));
        }

        private Links withOldFieldValuesReturned(Links ofReturnValue, VariableData vd) {
            return withOld(returnVariable, ofReturnValue, returnedOldValues(vd, oldFieldValues));
        }

        private Links withOld(Variable primary, Links links, List<Link> atEnd) {
            Set<Link> old = new LinkedHashSet<>(atEnd);
            old.addAll(oldInBlocks.getOrDefault(primary, Set.of()));
            if (old.isEmpty()) return links;
            Links.Builder builder = links.primary() == null ? new LinksImpl.Builder(primary) : new LinksImpl.Builder(links);
            for (Link link : old) {
                if (!builder.contains(link.from(), link.linkNature(), link.to())) {
                    builder.add(link.from(), link.linkNature(), link.to());
                }
            }
            return builder.build();
        }

        private Variable inOldValue(Variable partOfLocal, Variable field) {
            return new VariableTranslationMap(javaInspector.runtime()).put(Util.primary(partOfLocal), field)
                    .translateVariableRecursively(partOfLocal);
        }

        private static Set<Variable> inClosureOf(VariableData vd) {
            return vd == null ? Set.of()
                    : vd.variableInfoStream()
                    .filter(VariableInfo::isVariableInClosure)
                    .map(VariableInfo::variable).collect(Collectors.toUnmodifiableSet());
        }

        private Links filteredPi(ParameterInfo pi, Set<ParameterInfo> ignoreReturnValue, VariableData vd,
                                 Set<Variable> inClosure, boolean keepOcFaces) {
            if (vd == null) return LinksImpl.EMPTY;
            VariableInfoContainer vic = vd.variableInfoContainerOrNull(pi.fullyQualifiedName());
            if (vic == null) return LinksImpl.EMPTY;
            VariableInfo vi = vic.best();
            Links viLinks = withExitValue(pi, vd, vi.linkedVariables());
            if ((viLinks == null || viLinks.primary() == null) && oldInBlocks.containsKey(pi)) {
                viLinks = new LinksImpl.Builder(pi).build();
            }
            if (viLinks == null || viLinks.primary() == null) return LinksImpl.EMPTY;
            viLinks = withOldFieldValues(pi, viLinks);
            if (alternativeEnds != null) viLinks = withoutExclusive(viLinks);
            viLinks = liftLocallyIndexed(viLinks, inClosure);
            // a local of the ENCLOSING method (a lambda's, a local or anonymous class's closure) is not this method's
            // local: a parameter's link to it -- `x -> r.element = x`, the Ref holder of a Kotlin var the lambda
            // assigns -- is the lambda's effect on its creator, and applying the lambda must carry it there (CodeLaser/maddi#94)
            Links links = viLinks.removeIfFromTo(v -> !(LinkVariable.acceptForLinkedVariables(v)
                                                        || isInClosure(v, inClosure))
                                                      || isParameterOfSiblingMethod(v)
                                                      || !keepOcFaces && isFaceOfObjectCreation(v)
                                                      || isFaceOfConstant(v));
            if (ignoreReturnValue.contains(pi)) {
                // the parameter's link to this method's own return variable is the return's link, read there, and
                // one to the return variable of an ENCLOSED method (an anonymous class returning the captured
                // parameter) is internal; a link to an ENCLOSING method's return variable is a non-local return
                // (CodeLaser/maddi-mod#11), kept
                return links.removeIfTo(v -> v instanceof ReturnVariable rv
                                             && !(rv.methodInfo() != methodInfo
                                                  && Util.isOrEncloses(rv.methodInfo(), methodInfo))
                                             || isParameterOfStrictlyEnclosed(v));
            }
            return links.removeIfTo(this::isParameterOfStrictlyEnclosed);
        }

        /*
         An element at a local index ('0:in.§$s ∩ postInc[index++]', 'a[i]' in a loop) is nothing a caller can resolve,
         but its array is: the link is lifted through 'X[i] ∈ X' (and 'X[i].f ≺ X[i]' on the way up) instead of being
         dropped with the local. Extraction prefers the element form and blocks the array form as redundant, so dropping
         lost the link altogether ('Entry[] a = ..; for (..) a[i] = new Entry(s); return a;' exported nothing about
         'in'). CodeLaser/maddi-mod#72 4a exposed it for 'a[index++]': once 'index' is no constant across the loop, the
         element became a vertex of its own.
         */

        private static Links liftLocallyIndexed(Links links, Set<Variable> inClosure) {
            if (links.stream().noneMatch(l -> locallyIndexed(l.from()) || locallyIndexed(l.to()))) {
                return links;
            }
            Links.Builder builder = new LinksImpl.Builder(links.primary());
            for (Link link : links) {
                Link lifted = liftOne(link, links.primary(), inClosure);
                if (lifted != null && !builder.contains(lifted.from(), lifted.linkNature(), lifted.to())) {
                    builder.add(lifted.from(), lifted.linkNature(), lifted.to(), lifted.mediated(), lifted.derived());
                }
            }
            return builder.build();
        }

        private static boolean isConstantMarker(Variable v) {
            return v instanceof MarkerVariable mv && mv.isConstant();
        }

        // the link itself when neither end is locally indexed; null when the lift composes to nothing
        private static Link liftOne(Link link, Variable primary, Set<Variable> inClosure) {
            Variable from = link.from();
            Variable to = link.to();
            LinkNature nature = link.linkNature();
            // not for a constant: 'ms[u].i = 3' says nothing about ms
            boolean liftAssigned = LinkGraph.LIFT_ASSIGNED && !isConstantMarker(from) && !isConstantMarker(to);
            while (nature.valid() && locallyIndexed(to) && !isInClosure(to, inClosure)) {
                nature = liftAssigned && nature == LinkNatureImpl.IS_ASSIGNED_TO ? upNature(to) : nature.combine(upNature(to));
                to = upVariable(to);
            }
            while (nature.valid() && locallyIndexed(from) && !isInClosure(from, inClosure) && !from.equals(primary)) {
                nature = liftAssigned && nature.isAssignedFrom() ? upNature(from).reverse()
                        : upNature(from).reverse().combine(nature);
                from = upVariable(from);
            }
            if (from == link.from() && to == link.to()) return link;
            // a §m face lifted past its field is no §m link any more: dropped, as before the lift
            if (!nature.valid() || from.equals(to)
                || Util.isVirtualModification(from) != Util.isVirtualModification(to)) {
                return null;
            }
            return new LinksImpl.LinkImpl(from, nature, to, link.mediated(), true);
        }

        /*
         The return value's own extraction never sees an element at a local index ('create.entries[index++]'); the
         parameter does ('0:in.§$s ∩ create.entries[index++]'). Lifted, that link targets the return value, and
         filteredPi drops a parameter's links into the return value once the parameter is in it (they are read there).
         So the lifted link goes to the return value, reversed: 'create.entries ∩ 0:in.§$s'.
         */
        private Links withLiftedIntoReturnValue(Links ofReturnValue, VariableData vd) {
            if (vd == null || returnVariable == null) return ofReturnValue;
            Links.Builder builder = null;
            for (ParameterInfo pi : methodInfo.parameters()) {
                VariableInfoContainer vic = vd.variableInfoContainerOrNull(pi.fullyQualifiedName());
                if (vic == null) continue;
                Links links = vic.best().linkedVariables();
                if (links == null || links.primary() == null
                    || links.stream().noneMatch(l -> locallyIndexed(l.to()) && rootedAtReturn(l.to()))) {
                    continue;
                }
                for (Link original : links) {
                    if (!locallyIndexed(original.to()) || !rootedAtReturn(original.to())) continue;
                    Link link = liftOne(original, links.primary(), Set.of());
                    if (link == null || !LinkVariable.acceptForLinkedVariables(link.to())
                        || !LinkVariable.acceptForLinkedVariables(link.from())) {
                        continue;
                    }
                    if (builder == null) {
                        builder = ofReturnValue.primary() == null ? new LinksImpl.Builder(returnVariable)
                                : new LinksImpl.Builder(ofReturnValue);
                    }
                    LinkNature reverse = link.linkNature().reverse();
                    if (!builder.contains(link.to(), reverse, link.from())) {
                        builder.add(link.to(), reverse, link.from(), link.mediated(), true);
                    }
                }
            }
            /*
             CodeLaser/maddi-mod#148, the same for a field of 'this' iterated at a local index: 'for (ent :
             this.elements[i]) list.add(ent); return list' leaves the link on the field's side only
             ('this.elements[i].§ts ∩ ret.§$s'): the return value's own cannot name 'i', out of scope at the return.
             Lifted past the index, reversed into the return value: 'ret.§$s ∩ this.elements…'. Before, the method read
             independent of the field whose content it returns (fernflower's SFormsFastMapDirect.entryList()).
             */
            for (VariableInfo vi : (Iterable<VariableInfo>) vd.variableInfoStream()::iterator) {
                if (!(vi.variable() instanceof FieldReference fr) || !rootedAtThis(fr)) continue;
                Links links = vi.linkedVariables();
                if (links == null || links.primary() == null
                    || links.stream().noneMatch(l -> locallyIndexed(l.from()) && rootedAtReturn(l.to()))) {
                    continue;
                }
                for (Link original : links) {
                    if (!locallyIndexed(original.from()) || !rootedAtReturn(original.to())) continue;
                    Link link = liftOne(original, null, Set.of());
                    // a row's hidden-content face lifted field by field: a '~' composes to an overlap with the
                    // whole array ('this.elements ∩ x'), which says less than the array's own face
                    if (link == null || !Util.virtual(link.from())) {
                        Link face = liftHiddenContentFace(original);
                        if (face != null) link = face;
                    }
                    if (link == null || !LinkVariable.acceptForLinkedVariables(link.to())
                        || !LinkVariable.acceptForLinkedVariables(link.from())) {
                        continue;
                    }
                    if (builder == null) {
                        builder = ofReturnValue.primary() == null ? new LinksImpl.Builder(returnVariable)
                                : new LinksImpl.Builder(ofReturnValue);
                    }
                    LinkNature reverse = link.linkNature().reverse();
                    if (!builder.contains(link.to(), reverse, link.from())) {
                        builder.add(link.to(), reverse, link.from(), link.mediated(), true);
                    }
                }
            }
            return builder == null ? ofReturnValue : builder.build();
        }

        /*
         'this.elements[i].§ts ∩ x': the face of one row lifts field by field to no valid nature. The row's elements are
         among the array's: 'this.elements.§tss ∩ x' (the top array's own hidden-content face, ∩ the weakest valid
         nature). A §m face is not lifted (a modification face past its field is no §m link, as in liftOne).
         */
        private Link liftHiddenContentFace(Link original) {
            if (!(original.from() instanceof FieldReference face) || Util.isVirtualModification(face)
                || !face.fieldInfo().name().startsWith("§")) {
                return null;
            }
            Variable top = face.scopeVariable();
            while (top instanceof DependentVariable dv && !LinkVariable.acceptForLinkedVariables(dv)) {
                top = dv.arrayVariable();
            }
            if (top == face.scopeVariable() || top == null || !LinkVariable.acceptForLinkedVariables(top)) return null;
            io.codelaser.maddi.modification.link.vf.VirtualFields vf =
                    virtualFieldComputer.compute(top.parameterizedType(), false).virtualFields();
            if (vf == null || vf.hiddenContent() == null) return null;
            io.codelaser.maddi.cst.api.runtime.Runtime runtime = javaInspector.runtime();
            FieldReference topFace = runtime.newFieldReference(vf.hiddenContent(), runtime.newVariableExpression(top),
                    vf.hiddenContent().type());
            return new LinksImpl.LinkImpl(topFace, LinkNatureImpl.OBJECT_GRAPH_OVERLAPS, original.to(),
                    original.mediated(), true);
        }

        private static boolean rootedAtThis(FieldReference fr) {
            Variable v = fr;
            while (v instanceof FieldReference f) v = f.scopeVariable();
            return v instanceof This;
        }

        // CodeLaser/maddi-mod#148, gate for A/B

        private boolean rootedAtReturn(Variable v) {
            return returnVariable.equals(Util.primary(v));
        }

        // not acceptable for the summary, but below an array element whose index is (part of) the reason
        private static boolean locallyIndexed(Variable v) {
            if (!NO_RETURN_INDEX && indexedByReturnValue(v)) return true;
            if (LinkVariable.acceptForLinkedVariables(v)) return false;
            for (Variable x = v; x != null; x = upVariable(x)) {
                if (x instanceof DependentVariable dv && dv.arrayVariable() != null
                    && LinkVariable.acceptForLinkedVariables(dv.arrayVariable())) {
                    return true;
                }
            }
            return false;
        }

        /*
         An element whose index is the return value ('dst[copyLocal]'): 'return i' grouped the loop index with the return
         value, so the element no longer leaves with 'i' (CodeLaser/maddi-mod#262), but a caller can resolve it no
         better than a local index, and after the loop the slot at the returned index was never written. Lifted to the
         array like a local index (Bart, 2026-12-18: drop those elements). Gate NORETURNINDEX: exported as the element.
         */
        private static final boolean NO_RETURN_INDEX = Gate.isSet("NORETURNINDEX");

        private static boolean indexedByReturnValue(Variable v) {
            for (Variable x = v; x != null; x = upVariable(x)) {
                if (x instanceof DependentVariable dv && dv.arrayVariable() != null
                    && dv.indexVariable() instanceof ReturnVariable) {
                    return true;
                }
            }
            return false;
        }

        private static Variable upVariable(Variable v) {
            if (v instanceof DependentVariable dv) return dv.arrayVariable();
            if (v instanceof FieldReference fr) return fr.scopeVariable();
            return null;
        }

        private static LinkNature upNature(Variable v) {
            return v instanceof DependentVariable ? LinkNatureImpl.IS_ELEMENT_OF : LinkNatureImpl.IS_FIELD_OF;
        }

        /** Whether every local variable [v] is made of belongs to the closure: the enclosing method's. */
        private static boolean isInClosure(Variable v, Set<Variable> inClosure) {
            if (inClosure.isEmpty()) return false;
            return v.variableStreamDescend().allMatch(x -> !(x instanceof LocalVariable lv)
                    || lv instanceof LinkVariable linkVariable && linkVariable.acceptForLinkedVariables()
                    || inClosure.contains(lv));
        }

        // see TestForEachLambda,5 and TestForEachMethodReference
        private boolean isParameterOfSiblingMethod(Variable v) {
            return v instanceof ParameterInfo otherParameter
                   && otherParameter.methodInfo() != methodInfo
                   && otherParameter.methodInfo().typeInfo() == methodInfo.typeInfo();
        }

        private boolean isParameterOfStrictlyEnclosed(Variable variable) {
            ParameterInfo pi = Util.parameterPrimaryOrNull(variable);
            return pi != null && pi.methodInfo().typeInfo().isStrictlyEnclosedIn(methodInfo.typeInfo());
        }

        VariableData doBlock(Block block, VariableData previousVd) {
            return doBlock(block, previousVd, false);
        }

        VariableData doBlock(Block block, VariableData previousVd, boolean topBlock) {
            List<IdentityGuards.Guard> guards = identityGuardsOf.get(block);
            if (guards == null) return doBlockStatements(block, previousVd, topBlock);
            activeIdentityGuards.addAll(guards);
            try {
                return doBlockStatements(block, previousVd, topBlock);
            } finally {
                activeIdentityGuards.subList(activeIdentityGuards.size() - guards.size(),
                        activeIdentityGuards.size()).clear();
            }
        }

        // #232, see IdentityGuards: the guards of the sub-blocks of the if-statements being linked
        private final Map<Block, List<IdentityGuards.Guard>> identityGuardsOf = new IdentityHashMap<>();
        private final List<IdentityGuards.Guard> activeIdentityGuards = new ArrayList<>();

        private void registerIdentityGuards(IfElseStatement ie) {
            for (Block block : List.of(ie.block(), ie.elseBlock())) {
                List<IdentityGuards.Guard> guards = IdentityGuards.of(ie, block);
                if (!guards.isEmpty() && !block.isEmpty()) identityGuardsOf.put(block, guards);
            }
        }

        private Map<Variable, Set<MethodInfo>> withIdentityPartners(Map<Variable, Set<MethodInfo>> modified) {
            if (activeIdentityGuards.isEmpty() || modified.isEmpty()) return modified;
            Map<Variable, Set<MethodInfo>> result = null;
            for (Map.Entry<Variable, Set<MethodInfo>> entry : modified.entrySet()) {
                for (IdentityGuards.Guard guard : activeIdentityGuards) {
                    Variable partner = guard.partnerOf(entry.getKey());
                    if (partner == null || modified.containsKey(partner)) continue;
                    if (result == null) result = new HashMap<>(modified);
                    result.merge(partner, entry.getValue(), (a, b) -> {
                        Set<MethodInfo> union = new HashSet<>(a);
                        union.addAll(b);
                        return Set.copyOf(union);
                    });
                }
            }
            return result == null ? modified : result;
        }

        // a partner is deep-only when the side itself was: a field of it modified is a structural modification
        private Set<Variable> deepOnlyWithIdentityPartners(Set<Variable> deepOnly) {
            if (activeIdentityGuards.isEmpty() || deepOnly.isEmpty()) return deepOnly;
            Set<Variable> result = new HashSet<>(deepOnly);
            for (Variable v : deepOnly) {
                for (IdentityGuards.Guard guard : activeIdentityGuards) {
                    if (guard.a().equals(v)) result.add(guard.b());
                    else if (guard.b().equals(v)) result.add(guard.a());
                }
            }
            return result;
        }

        VariableData doBlockStatements(Block block, VariableData previousVd, boolean topBlock) {
            VariableData vd = previousVd;
            boolean firstStatementOfBlock = true;
            Statement previous = null;
            for (Statement statement : block.statements()) {
                if (statement instanceof ExplicitConstructorInvocation eci &&
                    eci.isSuper() && eci.isSynthetic()) continue; // ignore, artifact of openjdk
                VariableData before = vd;
                boolean lastStatement = topBlock && statement == block.statements().getLast();
                if (previous != null) removeGoneLocals(previous, statement);
                previous = statement;
                if (statement instanceof Block b && VariableDataImpl.of(b) == null) {
                    // a block without variable data of its own (prepwork skipped it): linked as its statements;
                    // when it is the method's last statement, its last statement is the method's
                    vd = doBlock(b, vd, lastStatement);
                } else {
                    // a bare block among the statements goes through the statement path like any other: it is its
                    // own sub-block, so its statements are linked and merged into the block's variable data (CodeLaser/maddi#84: a
                    // field assigned inside it -- every Kotlin `init` block -- had links only on the inner statement,
                    // and a reader of the constructor's last statement, the block, saw none: independence undecided
                    // forever). The merge needs the block's evaluation stage seeded from the statement before, which
                    // only the statement path does: merging the sub-block alone read "modified" for every variable.
                    try {
                        if (EXIT_FORK && lastStatement) inLastStatement = true;
                        if (lastStatement) withinLastStatement = true;
                        vd = doStatement(statement, vd, firstStatementOfBlock, lastStatement);
                    } catch (RuntimeException | AssertionError | StackOverflowError re) {
                        LOGGER.error("Caught exception in statement {} of {}: {}", statement.source(), methodInfo,
                                re.getMessage());
                        throw re;
                    }
                }
                firstStatementOfBlock = false;
                if (oldFieldValue && before != null && vd != null) collectBelowReassigned(before, vd);
            }
            if (oldFieldValue && vd != null && !block.isEmpty()) collectOldFieldValues(vd);
            return vd;
        }

        /*
         A local that the variable data of a statement has and that of
         the next statement of the block has not, has left scope between the two, and leaves the graph. The
         pattern variable of 'if (e instanceof T t) return f(t);' is such a local: in the data of the 'if', not of
         a sub-block (so the end of the sub-blocks does not remove it) and not of the statement after. It stayed,
         with its fields, until the method ended.
         */
        // decision 23: the links are withheld by default
        // only the links are withheld, the vertex stays until the method ends (taking it out is unsound after a loop:
        // section 38)

        /*
         the other half: a variable that is read brings the links the variable data has for it, and
         those name what was in scope when they were written ('0:element → obj' at every statement after the 'if'
         that bound 'obj'). A link to a local the data of this statement does not have is not given to the graph.
         */
        private final Set<Variable> departedLocals = new HashSet<>();

        private Map<Variable, Links> withoutGoneLocals(Map<Variable, Links> map, VariableData vd) {
            if (vd == null || departedLocals.isEmpty()) return map;
            // a local is equal to a later local of the same name (its fully qualified name is the name): once the
            // data of a statement has the name again, it is that later local's, and its links are its own
            vd.variableInfoContainerStream().map(VariableInfoContainer::variable).forEach(departedLocals::remove);
            if (map.isEmpty() || departedLocals.isEmpty()) return map;
            java.util.function.Predicate<Variable> gone = v -> {
                Variable root = v;
                while (true) {
                    Variable real = Util.firstRealVariable(root);
                    if (real != null) root = real;
                    Variable up = root instanceof DependentVariable dv ? dv.arrayVariable()
                            : root instanceof FieldReference fr ? fr.scopeVariable() : null;
                    if (up == null) break;
                    root = up;
                }
                // only what was seen to leave: a local of a block inside an expression (the arm of a switch
                // expression, a lambda) is in no statement's data and is linked in this very statement
                return departedLocals.contains(root);
            };
            Map<Variable, Links> result = null;
            for (Map.Entry<Variable, Links> e : map.entrySet()) {
                Links links = e.getValue();
                if (links == null || links.primary() == null) continue;
                boolean any = false;
                for (Link l : links.linkSet()) if (gone.test(l.from()) || gone.test(l.to())) { any = true; break; }
                if (!any) continue;
                if (result == null) result = new LinkedHashMap<>(map);
                Links.Builder builder = new LinksImpl.Builder(links.primary());
                for (Link l : links.linkSet()) {
                    if (!gone.test(l.from()) && !gone.test(l.to())) {
                        builder.add(l.from(), l.linkNature(), l.to(), l.mediated(), l.derived());
                    }
                }
                result.put(e.getKey(), builder.build());
            }
            return result == null ? map : result;
        }

        private void removeGoneLocals(Statement previous, Statement statement) {
            VariableData before = VariableDataImpl.of(previous);
            VariableData now = VariableDataImpl.of(statement);
            if (before == null || now == null) return;
            Set<Variable> gone = new HashSet<>();
            // the stream, not a lookup by name: the lookup also answers for what an earlier statement knew
            Set<Variable> known = now.variableInfoContainerStream().map(VariableInfoContainer::variable)
                    .collect(Collectors.toSet());
            before.variableInfoContainerStream().forEach(vic -> {
                Variable v = vic.variable();
                if (v instanceof LocalVariable && !(v instanceof IntermediateVariable) && !(v instanceof MarkerVariable)
                    && !known.contains(v)) {
                    gone.add(v);
                }
            });
            departedLocals.addAll(gone);
        }

        /*
         CodeLaser/maddi-mod#150: 'this(..)' and an explicit 'super(..)' were linked as nothing: the statement has no
         expression of its own (prepwork reads its arguments), so a constructor delegating to the one that stores an
         argument in a field lost the link from the argument to the field, and a method building the object and then
         modifying the stored object through it read non-modifying. The invocation is the invoked constructor run on
         this object: link it as the call 'this.<init>(args)', which brings the callee's summary (1:p→this*.p) over
         to this constructor's arguments, as for any own-method call.
         */
        private MethodCall asCallOnThis(ExplicitConstructorInvocation eci) {
            var runtime = javaInspector.runtime();
            return runtime.newMethodCallBuilder()
                    .setSource(eci.source())
                    .setObject(runtime.newVariableExpression(runtime.newThis(
                            methodInfo.typeInfo().asParameterizedType())))
                    .setObjectIsImplicit(true)
                    .setMethodInfo(eci.methodInfo())
                    .setParameterExpressions(eci.parameterExpressions())
                    .setConcreteReturnType(runtime.voidParameterizedType())
                    .build();
        }

        public VariableData doStatement(Statement statement,
                                        VariableData previousVd,
                                        boolean firstStatementOfBlock) {
            return doStatement(statement, previousVd, firstStatementOfBlock, false);
        }

        public VariableData doStatement(Statement statement,
                                        VariableData previousVd,
                                        boolean firstStatementOfBlock,
                                        boolean lastStatement) {
            Stage stageOfPrevious = firstStatementOfBlock ? Stage.EVALUATION : Stage.MERGE;
            // the temporaries of enclosing statements stay until those end (IdGraph.temporaries, #268)
            Set<Integer> temporariesBefore = NO_TEMP_DROP ? null : linkGraph.graph().temporaries();
            LocalVariable forEachLv;
            boolean evaluate;

            Result r;
            switch (statement) {
                case LocalVariableCreation lvc -> {
                    r = handleLvc(lvc, previousVd, stageOfPrevious);
                    evaluate = false;
                    forEachLv = null;
                }
                case ForEachStatement fe -> {
                    r = handleLvc(fe.initializer(), previousVd, stageOfPrevious);
                    forEachLv = fe.initializer().localVariable();
                    evaluate = false;
                }
                case ForStatement fs -> {
                    r = fs.initializers().stream()
                            .filter(i -> i instanceof LocalVariableCreation)
                            .map(i ->
                                    handleLvc((LocalVariableCreation) i, previousVd, stageOfPrevious))
                            .reduce(EMPTY, Result::merge);
                    evaluate = true;
                    forEachLv = null;
                }
                default -> {
                    evaluate = true;
                    forEachLv = null;
                    r = null;
                }
            }
            if (evaluate) {
                Expression expression = statement.expression();
                if (expression != null && !expression.isEmpty()) {
                    Expression e = javaInspector.runtime().sortAndSimplify(true, expression);
                    Result u = expressionVisitor.visit(e, previousVd, stageOfPrevious);
                    // a switch statement binds its patterns to the selector, as a switch expression does
                    if (statement instanceof SwitchStatementNewStyle sn) {
                        u = expressionVisitor.bindSwitchPatterns(u, sn.entries().stream()
                                .map(SwitchEntry::patternVariable).filter(Objects::nonNull).toList());
                    } else if (statement instanceof SwitchStatementOldStyle so) {
                        u = expressionVisitor.bindSwitchPatterns(u, so.switchLabels().stream()
                                .map(SwitchStatementOldStyle.SwitchLabel::patternVariable)
                                .filter(Objects::nonNull).toList());
                    }
                    r = r == null ? u : r.merge(u);
                }
                if (statement instanceof ExplicitConstructorInvocation eci && !eci.isSynthetic()) {
                    MethodCall onThis = asCallOnThis(eci);
                    Result u = expressionVisitor.visit(onThis, previousVd, stageOfPrevious);
                    r = r == null ? u : r.merge(u);
                    // the call is made here, for the visit: its argument links go to the statement, where the
                    // reachability pass reads them (ShadowModificationPass.handleBlock), as a 'new' keeps its own
                    LinkComputer.ListOfLinks arguments = onThis.analysis().getOrNull(LINKED_VARIABLES_ARGUMENTS,
                            ListOfLinksImpl.class);
                    if (arguments != null && !NO_SUPER_ARGUMENTS) {
                        ExpressionVisitor.writeArgumentLinks(eci.analysis(), LINKED_VARIABLES_SUPER_ARGUMENTS,
                                arguments);
                    }
                }
            }
            if (forEachLv != null) {
                Expression e = javaInspector.runtime().sortAndSimplify(true, statement.expression());
                ForEach forEach = new ForEach(javaInspector.runtime(), expressionVisitor);
                // An array is not Iterable. For an array whose element type is a bare type parameter (e.g. X[]),
                // the iterator().next() path produces no link, so link the loop variable to an array element
                // instead. For an array of a type that carries hidden content (e.g. a varargs Collection<X>...),
                // the iterable path already links correctly (via §iss), so keep using it.
                // Nor for an array of arrays, 'for (M[] row : value)': the row had no link to value at all, and what the
                // loop did to it was missed (CodeLaser/maddi-mod#302, opt-out NOARRAYROWLOOP).
                boolean arrayOfTypeParameter = e.parameterizedType().arrays() > 0
                        && forEachLv.parameterizedType().typeParameter() != null
                                               || ARRAY_ROW_LOOP && e.parameterizedType().arrays() > 1;
                Result u = arrayOfTypeParameter
                        ? forEach.linkIntoArray(e, previousVd, stageOfPrevious)
                        : forEach.linkIntoIterable(forEachLv.parameterizedType(), e, previousVd, stageOfPrevious);
                // #234: over a LOCAL array of a plain type ('Conn[] a = {c}', 'a[0] = c') the iterable path links the
                // loop variable to the array's hidden-content face, which the slots written in this method are not
                // connected to: 'for (Conn x : a) x.set()' reached neither the array nor what was put in it. Then the
                // loop variable is an element, as for a type-parameter array. An array in a field or a parameter keeps
                // the iterable path, whose faces its stores use ('this.elements.§$s').
                if (!arrayOfTypeParameter && e.parameterizedType().arrays() > 0
                    && e instanceof VariableExpression ave
                    && ave.variable() instanceof LocalVariable) {
                    u = forEach.linkIntoArray(e, previousVd, stageOfPrevious);
                }
                if (u.links().primary() != null) {
                    Links.Builder builder = new LinksImpl.Builder(forEachLv)
                            .add(LinkNatureImpl.IS_ASSIGNED_FROM, u.links().primary());
                    if (ARRAY_FIELD_LOOP && !arrayOfTypeParameter && e.parameterizedType().arrays() > 0
                        && e instanceof VariableExpression ave && !(ave.variable() instanceof LocalVariable)
                        && !ForEach.connected(u, ave.variable())) {
                        Variable content = ForEach.contentOfArray(u, ave.variable());
                        if (content != null) builder.add(LinkNatureImpl.IS_ELEMENT_OF, content);
                    }
                    Links newLinks = builder.build();
                    r = u.addExtra(Map.of(forEachLv, newLinks));
                } // else: most often: a recursive method, which has an empty result
            }
            Result updaters = null;
            if (statement instanceof ForStatement fs) {
                for (Expression updater : fs.updaters()) {
                    Expression sorted = javaInspector.runtime().sortAndSimplify(true, updater);
                    Result u = expressionVisitor.visit(sorted, previousVd, stageOfPrevious);
                    if (isLoopThatMayRunNone(fs)) {
                        updaters = updaters == null ? u : updaters.merge(u);
                    } else {
                        r = r == null ? u : r.merge(u);
                    }
                }
            }
            // the statement's own variable data keeps the updaters' links, as when they were linked with the
            // initializers: the nullability pass reads a for loop's updaters there (NullabilityPass.updaterLink)
            Result withUpdaters = updaters == null ? null : r == null ? updaters : r.merge(updaters);
            if (updaters != null) {
                // the updaters run after the body, so their links go in after the snapshot of the state before the
                // loop, inside the body's alternative (linkAlternatives): 'for (; ..; n = n.next)' keeps the value
                // from before the loop for the zero-iteration path. Their modifications stay with the statement.
                Result modificationsOnly = new Result(LinksImpl.EMPTY, LinkedVariablesImpl.EMPTY,
                        updaters.modified(), updaters.deepOnlyModified(), new ArrayList<>(), new HashMap<>(),
                        new HashSet<>(), new HashSet<>());
                r = r == null ? modificationsOnly : r.merge(modificationsOnly);
            }
            TranslationMap replaceConstants;
            if (r != null) {
                this.variablesRepresentingConstants.addAll(r.variablesRepresentingConstants());
                if (updaters != null) {
                    this.variablesRepresentingConstants.addAll(updaters.variablesRepresentingConstants());
                }
                replaceConstants = replaceConstants(previousVd, stageOfPrevious);
            } else {
                replaceConstants = null;
            }
            if (updaters != null) {
                Set<Variable> assigned = new HashSet<>();
                for (Expression updater : ((ForStatement) statement).updaters()) {
                    if (updater instanceof Assignment a) assigned.add(a.variableTarget());
                }
                assignedByOpenUpdaters.addAll(assigned);
                pendingUpdaters.put(statement, new PendingUpdaters(updaters.copyLinksToExtra(), replaceConstants,
                        assigned));
            }
            VariableData vd = VariableDataImpl.of(statement);
            assert vd != null;
            Variable destination;
            if (r != null) {
                r = r.copyLinksToExtra();
            }
            if (withUpdaters != null) {
                withUpdaters = withUpdaters.copyLinksToExtra();
            }
            // A Kotlin non-local return (CodeLaser/maddi-mod#11), `xs.forEach { if (p(it)) return it }`, returns from the
            // method exitLevels() lambdas up. Its value is assigned to THAT method's return variable, not to the
            // lambda's own: the lambda's result (Unit, for forEach) never holds it, and the enclosing method's summary
            // must. The link to a lambda parameter ('0:it → find') travels in the lambda's parameter summary and is
            // lifted onto the applied elements where the lambda is applied (LinkFunctionalInterface). A value that
            // is neither a parameter nor a constant (a captured variable) has no slot in the summary and is lost.
            MethodInfo returnTarget = statement instanceof ReturnStatement rs
                    ? Util.enclosingMethod(methodInfo, rs.exitLevels()) : null;
            Variable returnTargetVariable = returnTarget == null || !returnTarget.hasReturnValue() ? null
                    : returnTarget == methodInfo ? returnVariable : new ReturnVariableImpl(returnTarget);
            if (returnTargetVariable != null) {
                if (r != null && r.links().primary() != null) {
                    destination = r.links().primary();
                } else {
                    destination = MarkerVariable.someValue(javaInspector.runtime(), returnTarget.returnType());
                }
                Links rvLinks = new LinksImpl.Builder(returnTargetVariable)
                        .add(LinkNatureImpl.IS_ASSIGNED_FROM, destination)
                        .build();
                if (Gate.isSet("RVTRACE")) {
                    System.out.println("RVTRACE stmt " + statement.source().index() + " dest=" + destination
                                       + " rLinks=" + r.links());
                }
                if (returnTargetVariable == returnVariable && previousVd != null
                    && previousVd.isKnown(returnVariable.fullyQualifiedName())) {
                    // #127: what earlier returns gave the return variable survives this statement (LinkGraph)
                    Links exits = exitReturn;
                    previousVd.variableInfoStream(stageOfPrevious)
                            .filter(vi -> vi.variable().equals(returnVariable)).findFirst()
                            .ifPresent(vi -> {
                                Links before = vi.linkedVariables();
                                if (exits != null) {
                                    LinksImpl.Builder b = before == null || before.primary() == null
                                            ? new LinksImpl.Builder(returnVariable) : new LinksImpl.Builder(before);
                                    addAlternative(b, exits);
                                    before = b.build();
                                }
                                linkGraph.carryReturn(before);
                            });
                } else if (returnTargetVariable == returnVariable && exitReturn != null) {
                    linkGraph.carryReturn(exitReturn);
                }
                if (r != null) {
                    r = r.with(rvLinks);
                    r = r.copyLinksToExtra();
                } else {
                    r = new Result(rvLinks, LinkedVariablesImpl.EMPTY);
                }
            } else if (statement instanceof YieldStatement && r != null && r.links().primary() != null) {
                Links.Builder current = yieldStack.peek();
                current.add(LinkNatureImpl.IS_ASSIGNED_FROM, r.links().primary());
            }
            String statementIndex = statement.source().index();
            // the graph links the updaters only for the variable data written below, then forgets them
            Graph.State beforeUpdaters = withUpdaters == null ? null : linkGraph.graph().snapshot();
            Result linked = withUpdaters == null ? r : withUpdaters;
            // #224: a call that certainly replaces a field of its receiver clears it, as an assignment does
            for (Variable cleared : DefinitelyAssigned.clearedBy(javaInspector.runtime(), statement)) {
                linkGraph.graph().clearByCall(cleared, statementIndex);
            }
            if (linked != null) {
                this.erase.addAll(linked.erase());
                computeLinks(statement, linked,
                        withoutGoneLocals(linked.extra().map(), vd),
                        replaceConstants);
            }
            // after this statement's own links: a return clears the return variable, and what the alternatives set
            // aside hold of its fields must be in what is written out below (the merge of the sub-blocks keeps it)
            if (EXIT_FORK && lastStatement) joinExitStates(statementIndex);
            Set<Variable> previouslyModified = computePreviouslyModified(vd, previousVd, stageOfPrevious, false);
            Set<Variable> previouslyStructurallyModified = computePreviouslyModified(vd, previousVd, stageOfPrevious, true);
            linkGraph.graph().refreshImplicit();
            if (!NO_UNION_CAUSES && Util.NO_VARIABLE_CAUSES && r != null && !r.modified().isEmpty()) {
                for (Set<MethodInfo> causes : r.modified().values()) {
                    if (causes.isEmpty()) modifiedWithoutCause = true;
                    else modificationCauses.addAll(causes);
                }
                // a cause-less mark merged into a variable a call marked as well ('chrono = chrono.withZone(z)')
                // keeps only the call's cause: look for the sources without one in the statement itself
                if (!modifiedWithoutCause && modifiesWithoutCause(statement)) modifiedWithoutCause = true;
            }
            WriteLinksAndModification.WriteResult wr = writeLinksAndModification.go(statement, lastStatement, withinLastStatement, vd,
                    previouslyModified, previouslyStructurallyModified,
                    r == null ? Map.of() : withIdentityPartners(r.modified()),
                    r == null ? Set.of() : deepOnlyWithIdentityPartners(r.deepOnlyModified()),
                    r == null ? Set.of() : r.slotOnly());
            copyEvalIntoVariableData(wr.newLinks(), vd);
            wr.causes().forEach((v, c) -> causesByVariable.computeIfAbsent(v, _ -> new HashSet<>()).addAll(c));
            modificationsOutsideVariableData.addAll(wr.modifiedOutsideVariableData());
            wr.modifiedOutsideVariableData().stream().filter(v -> !wr.modifiedOutsideDeepOnly().contains(v))
                    .forEach(modificationsOutsideStructural::add);

            writeCasts(r == null ? new HashMap<>() : r.casts(), previousVd, stageOfPrevious, vd);
            if (beforeUpdaters != null) {
                linkGraph.graph().restore(beforeUpdaters);
                computeLinks(statement, r, r.extra().map(), replaceConstants);
            }

            if (statement.hasSubBlocks() || pendingUpdaters.containsKey(statement)) {
                boolean mayLeaveEarly = statement instanceof TryStatement ts
                                        && (!ts.catchClauses().isEmpty() || !ts.finallyBlock().isEmpty());
                if (mayLeaveEarly) openTryStatements++;
                handleSubBlocks(statement, vd);
                if (mayLeaveEarly) openTryStatements--;
            }
            if (r != null) {
                // the probe below reads the '∩' of the closure as the extraction's rewrites left it
                linkGraph.graph().refreshImplicit();
                writeOutMethodCallAnalysis(r.writeMethodCalls(), vd);
            }
            if (!armLocals.isEmpty()) {
                Set<Variable> leaving = new HashSet<>(armLocals);
                armLocals.clear();
                linkGraph.graph().remove(leaving, statementIndex);
            }
            if (temporariesBefore != null) linkGraph.graph().dropTemporaries(temporariesBefore);
            if (testVisitor != null) {
                testVisitor.visit(statementIndex, linkGraph.graph());
            }
            if (CLOSURE_DIGEST) {
                // CLOSUREDIGEST: one line per statement, to compare two runs (the order ratchet, notes section 29)
                System.out.println("CLOSUREDIGEST\t" + methodInfo.fullyQualifiedName() + "\t" + statementIndex + "\t"
                                   + linkGraph.graph().size() + "\t" + linkGraph.graph().sizeOfClosure() + "\t"
                                   + (SV_CANON_DIGEST
                        ? linkGraph.graph().closureDigest(true) : linkGraph.graph().closureDigest(false))
                                   // 'C': a method was abandoned (work ceiling, ...) since this link computer began;
                                   // such a statement is reported, not compared (section 30, decision 12)
                                   + "\t" + (DegradedAnalysisException.THROWN.get() > degradedAtStart ? "C" : "-")
                                   // RAWDIGEST: one more column, a hash of the raw edges (sorted). Two runs that
                                   // agree on it and not on the closure differ inside the engine; the names of
                                   // the groups are as they are, not canonical, so a difference here says less
                                   + (RAW_DIGEST ? "\t" + rawDigest(linkGraph.graph().printEdges()) : ""));
                // CLOSUREDIGEST=<part of a method's name>[;<part>...]: the pairs themselves too, and the raw edges,
                // after a line that names the method
                String parts = Gate.get("CLOSUREDIGEST");
                String fqn = methodInfo.fullyQualifiedName();
                if (parts.length() > 1 && java.util.Arrays.stream(parts.split(";")).anyMatch(fqn::contains)) {
                    StringBuilder sb = new StringBuilder();
                    sb.append("CLOSUREMETHOD\t").append(statementIndex).append("\t").append(fqn).append('\n');
                    for (String line : linkGraph.graph().closureLines(SV_CANON_DIGEST)) {
                        sb.append("CLOSURELINE\t").append(statementIndex).append("\t").append(line).append('\n');
                    }
                    linkGraph.graph().loops().forEach((v, l) -> sb.append("LOOPLINE\t").append(statementIndex)
                            .append("\t").append(v).append(" ").append(l).append('\n'));
                    for (String line : linkGraph.graph().printEdges().split(" / |\n")) {
                        sb.append("RAWLINE\t").append(statementIndex).append("\t").append(line.strip()).append('\n');
                    }
                    System.out.print(sb);
                }
            }
            if (graphDump(methodInfo)) {
                // the groups, the vertices and the raw edges at the end of each statement; the summary follows (R)
                StringBuilder sb = new StringBuilder();
                sb.append("GRAPHDUMP\tM\t").append(methodInfo.fullyQualifiedName()).append('\n');
                for (String line : linkGraph.graph().printShared().split("\n")) {
                    sb.append("GRAPHDUMP\t").append(statementIndex).append("\tG\t").append(line).append('\n');
                }
                for (Variable v : linkGraph.graph().variables()) {
                    sb.append("GRAPHDUMP\t").append(statementIndex).append("\tV\t").append(v).append('\n');
                }
                for (String line : linkGraph.graph().printEdges().split("\n")) {
                    sb.append("GRAPHDUMP\t").append(statementIndex).append("\tE\t").append(line).append('\n');
                }
                sb.append("GRAPHDUMP\t").append(statementIndex).append("\tN\t").append(linkGraph.graph().size())
                        .append('\t').append(linkGraph.graph().sizeOfClosure()).append('\n');
                System.out.print(sb);
            }
            TIMED.info("Done {} methods. End of statement {} of {} graph size {}, facts in closure {}, witnesses {}",
                    countSourceMethods,
                    statementIndex, methodInfo.fullyQualifiedName(), linkGraph.graph().size(),
                    linkGraph.graph().sizeOfClosure(), linkGraph.graph().sizeOfWitnesses());
            if (LOGGER.isDebugEnabled()) {
                LOGGER.debug("End of statement {} of {} graph size {}, facts in closure {}, witnesses {}",
                        statementIndex, methodInfo.fullyQualifiedName(), linkGraph.graph().size(),
                        linkGraph.graph().sizeOfClosure(), linkGraph.graph().sizeOfWitnesses());
            }
            return vd;
        }

        /** @param structural only those modified structurally (#25) */
        private Set<Variable> computePreviouslyModified(VariableData vd, VariableData previousVd, Stage stageOfPrevious,
                                                        boolean structural) {
            if (previousVd != null) {
                return previousVd.variableInfoStream(stageOfPrevious)
                        .filter(vi -> vd.isKnown(vi.variable().fullyQualifiedName()))
                        .filter(VariableInfo::isModified)
                        .filter(vi -> !structural || !vi.isStructurallyUnmodified())
                        .map(VariableInfo::variable)
                        .collect(Collectors.toUnmodifiableSet());
            }
            return Set.of();
        }

        private void writeCasts(Map<Variable, Set<TypeInfo>> castsIn,
                                VariableData previous,
                                Stage stageOfPrevious,
                                VariableData variableData) {
            Map<Variable, Set<TypeInfo>> casts;
            // we may otherwise be running computeIfAbsent on Map.of() in EMPTY
            if (previous != null) {
                casts = new HashMap<>(castsIn);
                previous.variableInfoStream(stageOfPrevious).forEach(vi -> {
                    if (variableData.isKnown(vi.variable().fullyQualifiedName())) {
                        Value.SetOfTypeInfo set = vi.analysis().getOrDefault(VariableInfoImpl.DOWNCAST_VARIABLE,
                                ValueImpl.SetOfTypeInfoImpl.EMPTY);
                        if (!set.typeInfoSet().isEmpty()) {
                            casts.computeIfAbsent(vi.variable(), _ -> new HashSet<>()).addAll(set.typeInfoSet());
                        }
                    }
                });
            } else {
                casts = castsIn;
            }
            casts.forEach((v, set) -> {
                VariableInfoContainer vic = variableData.variableInfoContainerOrNull(v.fullyQualifiedName());
                if (vic != null) {
                    VariableInfoImpl vii = (VariableInfoImpl) vic.best(Stage.EVALUATION);
                    if (TolerantWrite.setAllowControlledOverwrite(vii.analysis(), VariableInfoImpl.DOWNCAST_VARIABLE,
                            new ValueImpl.SetOfTypeInfoImpl(Set.copyOf(set)))) {
                        propertiesChanged.incrementAndGet();
                    }
                }
            });
        }

        private void writeOutMethodCallAnalysis(List<ExpressionVisitor.WriteMethodCall> writeMethodCalls,
                                                VariableData vd) {
            // per-primary VL2O contributions are identical for every method call of this statement (the
            // follow graph and vd are fixed here), and broker-style chained calls repeat the same primaries:
            // uncached, the full-graph probe + rep expansion ran per call x per primary — the activemq
            // first-contact stall. Replayed with the original put (stored pass) / putIfAbsent (probe pass)
            // semantics, in the original per-primary order.
            Map<Variable, Vl2oContribution> contributionCache = new HashMap<>();
            for (ExpressionVisitor.WriteMethodCall wmc : writeMethodCalls) {
                // rather than taking the links in wmc, we want the fully expanded links
                // (after running copyEvalIntoVariableData)
                Map<Variable, Boolean> variablesLinkedToObject = new HashMap<>();
                for (Link l : wmc.linksFromObject()) {
                    addToVariablesLinkedToObject(vd, l.to(), variablesLinkedToObject, contributionCache);
                }
                addToVariablesLinkedToObject(vd, wmc.linksFromObject().primary(), variablesLinkedToObject,
                        contributionCache);
                if (!variablesLinkedToObject.isEmpty()) {
                    // only write once, no point because actual variables in links will not change. ATOMICALLY:
                    // two worker threads may link the same method at once (ExpressionVisitor's LOCK branch), and
                    // a haveAnalyzedValueFor-then-set let both pass the check; the second set threw "Trying to
                    // overwrite" and isolated the method (Eclipse Collections, 2 of 4 runs;
                    // TestConcurrentMethodCallWrite). getOrCreate keeps the first writer's value, as before.
                    ValueImpl.VariableBooleanMapImpl value =
                            new ValueImpl.VariableBooleanMapImpl(Map.copyOf(variablesLinkedToObject));
                    if (wmc.methodCall().analysis().getOrCreate(VARIABLES_LINKED_TO_OBJECT, () -> value) == value) {
                        TolerantWrite.count(TolerantWrite.RECOMPUTED + "variablesLinkedToObject@LCI");
                        // deliberately NOT counted in propertiesChanged: the method body is re-materialized every
                        // iteration, so this "write-once" lands on a fresh expression each time (measured: exactly
                        // 635/iteration on timefold) — it recomputes an output for this iteration's consumers, it
                        // is not a converging property. Counting it kept the iteration loop running to the max.
                        // The count is the number of method calls in the methods linked this iteration; the
                        // iterating analyzer reports it apart from the property changes (CodeLaser/maddi-mod#12 read it
                        // as an oscillating property).
                    }
                }
            }
        }

        private record Vl2oContribution(Map<Variable, Boolean> stored, Map<Variable, Boolean> probe) {
        }

        private void addToVariablesLinkedToObject(VariableData vd,
                                                  Variable sub,
                                                  Map<Variable, Boolean> variablesLinkedToObject,
                                                  Map<Variable, Vl2oContribution> contributionCache) {
            Variable primary = Util.primary(sub);
            if (primary != null && vd.isKnown(primary.fullyQualifiedName())) {
                variablesLinkedToObject.put(primary, true);
                Vl2oContribution contribution = contributionCache.computeIfAbsent(primary, p -> {
                    VariableInfo viPrimary = vd.variableInfo(p);
                    // two sources, both needed:
                    // 1. the stored, fully reconstructed links — a raw followGraph(variable) probe misses everything
                    //    of a COLLAPSED variable (no translateForward, no shared-variable reconstruction; the VL2O
                    //    map lost 'ii2 ← 0:o');
                    // 2. the graph probe — collapsed groups hold facts the printed links deliberately suppress
                    //    (the slot alias 'ii[j]' behind "NOT: ii[j]∈ii"), with rep names EXPANDED to their real
                    //    members instead of leaking ('$__sv_ii[j]'). putIfAbsent: the stored pass is authoritative.
                    Map<Variable, Boolean> stored = new LinkedHashMap<>();
                    addVL2O(viPrimary.linkedVariablesOrEmpty(), null, stored);
                    Map<Variable, Boolean> probeMap = new LinkedHashMap<>();
                    Links probe = followGraph.followGraph(virtualFieldComputer, viPrimary.variable()).build();
                    addVL2O(probe, followGraph.graph(), probeMap);
                    return new Vl2oContribution(stored, probeMap);
                });
                variablesLinkedToObject.putAll(contribution.stored()); // stored pass: put semantics
                contribution.probe().forEach(variablesLinkedToObject::putIfAbsent); // probe pass
            }
        }

        private void addVL2O(Links links, Graph expandWith, Map<Variable, Boolean> variablesLinkedToObject) {
            for (Link link : links) {
                // '≡?' as '≡': the co-recipient's alias stays out (decision 15)
                if (!link.linkNature().isIdenticalTo() && link.linkNature() != LinkNatureImpl.MAY_BE_SAME) {
                    if (VL2O_TIER) {
                        // isIdenticalToOrAssignedFromTo minus ≡ (already excluded above) = the ← → tier
                        boolean assignmentTier = link.linkNature().isIdenticalToOrAssignedFromTo();
                        (assignmentTier ? VL2O_ASSIGNMENT_TIER : VL2O_CONTENT_TIER).increment();
                    }
                    for (Variable side : expand(link.from(), expandWith)) {
                        for (Variable v : Util.goUp(side)) {
                            if (acceptForVL2O(v)) {
                                if (expandWith == null) variablesLinkedToObject.put(v, true);
                                else variablesLinkedToObject.putIfAbsent(v, true);
                            }
                        }
                    }
                    for (Variable side : expand(link.to(), expandWith)) {
                        for (Variable v : Util.goUp(side)) {
                            if (acceptForVL2O(v)) {
                                if (expandWith == null) variablesLinkedToObject.put(v, false);
                                else variablesLinkedToObject.putIfAbsent(v, false);
                            }
                        }
                    }
                }
            }
        }

        private List<Variable> expand(Variable v, Graph expandWith) {
            if (expandWith == null) return List.of(v);
            return expandWith.expandRepToMembers(v).toList();
        }

        private static boolean acceptForVL2O(Variable v) {
            if (Util.virtual(v) || v instanceof MarkerVariable || v instanceof IntermediateVariable) {
                return false;
            }
            if (v instanceof FieldReference fr) {
                return fr.scopeVariable() == null || acceptForVL2O(fr.scopeVariable());
            }
            if (v instanceof DependentVariable dv) {
                return acceptForVL2O(dv.arrayVariable())
                       && (dv.indexVariable() == null || acceptForVL2O(dv.indexVariable()));
            }
            return true;
        }

        private void handleSubBlocks(Statement statement, VariableData vd) {
            if (statement instanceof IfElseStatement ie) registerIdentityGuards(ie);
            List<Block> blocks = subBlocksForLinking(statement).filter(block -> !block.isEmpty()).toList();
            List<VariableData> vds = new ArrayList<>();
            Set<LocalVariable> varied = statement instanceof LoopStatement ? variedIn(blocks) : Set.of();
            variedInOpenLoops.addAll(varied);
            try {
                List<Block> cases = NO_SWITCH_FORK || !(statement instanceof SwitchStatementOldStyle ss)
                        ? null : casesWithoutFallThrough(ss);
                if (cases != null) {
                    linkAlternatives(statement, cases, !hasDefault((SwitchStatementOldStyle) statement), vd, vds);
                } else if (isAlternatives(statement)
                           && (!blocks.isEmpty() || pendingUpdaters.containsKey(statement))) {
                    linkAlternatives(statement, blocks, mayRunNone(statement, blocks), vd, vds);
                } else if (MAYBE_ASSIGNED && statement instanceof TryStatement ts
                           && (!ts.catchClauses().isEmpty() || !ts.finallyBlock().isEmpty())
                           && !assignedIn(blocks).isEmpty()) {
                    linkTry(ts, blocks, vd, vds);
                } else {
                    if (statement instanceof LoopStatement) linkSteps(statement, blocks, vd);
                    for (Block block : blocks) {
                        VariableData subVd = doBlock(block, vd);
                        if (subVd != null) vds.add(subVd);
                    }
                    if (statement instanceof SwitchStatementOldStyle ss) addRunEnds(ss, vds);
                }
            } finally {
                varied.forEach(variedInOpenLoops::remove);
            }
            Set<Variable> toRemove = new HashSet<>();
            for (VariableData subVd : vds) {
                subVd.variableInfoContainerStream()
                        .map(VariableInfoContainer::variable)
                        .filter(variable ->
                                vd.variableInfoContainerOrNull(variable.fullyQualifiedName()) == null)
                        .forEach(toRemove::add);
            }
            handleSubBlocks(vds, vd, toRemove);
            // #253 BLOCKENDGROUPS: a loop's own locals ('for (Item x : a)', 'for (Iterator it = ..; ..)') leave with it
            if (io.codelaser.maddi.modification.link.impl.idgraph.IdGraph.BLOCK_END_GROUPS) {
                // a block that always escapes ('{ Map map = ..; return map; }') gives no variable data; its own
                // declarations leave all the same
                for (Block block : blocks) {
                    for (Statement s : block.statements()) {
                        if (s instanceof LocalVariableCreation lvc) {
                            lvc.localVariableStream().filter(lv -> vd.variableInfoContainerOrNull(lv.fullyQualifiedName()) == null)
                                    .forEach(toRemove::add);
                        }
                    }
                }
                if (statement instanceof ForEachStatement fe) toRemove.add(fe.initializer().localVariable());
                if (statement instanceof ForStatement fs) {
                    for (Element init : fs.initializers()) {
                        if (init instanceof LocalVariableCreation lvc) lvc.localVariableStream().forEach(toRemove::add);
                    }
                }
            }
            LOGGER.debug("Removing {}", toRemove);
            linkGraph.graph().liftElementsLeavingScope(toRemove, statement.source().index());
            linkGraph.graph().remove(toRemove, statement.source().index());
        }

        /*
         The then- and else-blocks of an if/else are ALTERNATIVES: one of them runs (or none, without an else).
         Linking them one after the other into the one graph of the method let a later alternative's strong update
         erase what an earlier one had established -- an assignment erases every edge of its target:

             if (set != null) { this.set = set; } else { this.set = new HashSet<>(); }

         lost 'this.set ← 0:set' as soon as any statement followed (nacos' FuzzyWatchSyncNotifyTask: the parameter
         read as INDEPENDENT, an alias lost -- the unsafe direction). So each alternative is linked from its own
         copy of the graph before the statement, and the graph after the statement is the JOIN of the states in
         which the alternatives end, plus the state before when possibly none runs (Graph.join: a union). This is
         what the variable data already did (handleSubBlocks(vds, ...) merges the links of every sub-block with the
         evaluation's). Switches and loops are still linked one after the other (to follow, measured separately).
         */

        private static boolean isAlternatives(Statement statement) {
            return statement instanceof IfElseStatement || isLoopThatMayRunNone(statement);
        }

        /*
         A while, for or for-each body may run zero times: the state after the loop is the JOIN of the state in which
         the body ends and the state before it, as for an if without an else. Linked one after the other, a
         reassignment in the body ('n = n.next', 'n = other') erased the value from before the loop, so 'Node n =
         root; while (..) n = n.next; return n;' lost 'return ← this.root' (CodeLaser/maddi-mod#72, 4a). A do-while
         body runs at least once.
         */

        private static boolean isLoopThatMayRunNone(Statement statement) {
            return statement instanceof LoopStatement && !(statement instanceof DoStatement);
        }

        // true when control may pass the statement without running any of its non-empty sub-blocks
        private static boolean mayRunNone(Statement statement, List<Block> blocks) {
            return blocks.size() < 2 || isLoopThatMayRunNone(statement);
        }

        private void linkAlternatives(Statement statement, List<Block> blocks, boolean none, VariableData vd,
                                      List<VariableData> vds) {
            Graph graph = linkGraph.graph();
            Graph.State before = graph.snapshot();
            List<Graph.State> ends = new ArrayList<>(blocks.size() + 1);
            List<Graph.State> exited = new ArrayList<>();
            List<VariableData> exitedVds = new ArrayList<>();
            Map<Variable, Set<Variable>> storesBefore = writeLinksAndModification.stores();
            List<Map<Variable, Set<Variable>>> storesAtEnds = new ArrayList<>();
            PendingUpdaters updaters = pendingUpdaters.remove(statement);
            graph.enterAlternatives();
            try {
                if (statement instanceof LoopStatement) linkSteps(statement, blocks, vd);
                if (blocks.isEmpty()) {
                    // an empty for body: the updaters are the whole alternative
                    commitUpdaters(statement, updaters);
                    ends.add(graph.detach());
                }
                for (int i = 0; i < blocks.size(); i++) {
                    if (i > 0) {
                        boolean lastUse = i == blocks.size() - 1 && !none;
                        graph.restore(lastUse ? before : before.copy());
                        writeLinksAndModification.continueWithStores(List.of(storesBefore));
                    }
                    VariableData subVd = doBlock(blocks.get(i), vd);
                    if (subVd != null) vds.add(subVd);
                    if (!endsInExit(blocks.get(i))) storesAtEnds.add(writeLinksAndModification.stores());
                    commitUpdaters(statement, updaters);
                    if (EXIT_FORK && !inLastStatement && statement instanceof IfElseStatement
                        && endsInExit(blocks.get(i))) {
                        exited.add(graph.detach());
                        if (subVd != null) exitedVds.add(subVd);
                    } else {
                        ends.add(graph.detach());
                    }
                }
            } finally {
                graph.leaveAlternatives();
                if (updaters != null) assignedByOpenUpdaters.removeAll(updaters.assigned());
            }
            if (none) ends.add(before);
            if (none || storesAtEnds.isEmpty()) storesAtEnds.add(storesBefore);
            writeLinksAndModification.continueWithStores(storesAtEnds);
            setAsideExited(ends, exited, exitedVds);
            graph.join(ends, statement.source().index());
        }

        /*
         CodeLaser/maddi-mod#321, on by default since 2026-12-28, opt-out NOLOOPSTEP: a loop body is linked once, with the values from before the loop. In
         'for (b = head; b != null; b = b.next) { b.i = 3; }' the object changed is head.next from the second round on, and
         nothing said so. A step, an assignment that gives a variable a value reached from its old one (reachedFrom), is linked before the body
         as well, as an alternative: b is head, or head.next. One step only: head.next.next is reached through the same fields.
         Also 'T next = b.next; ..; b = next'. Not when the body starts with the step: what follows sees the new value.
         Settable for tests.
         */
        static boolean LOOP_STEP = !Gate.isSet("NOLOOPSTEP");

        /*
         On by default since 2026-12-29, opt-out NOLOOPOTHER (CodeLaser/maddi-mod#342): 'for (..) { r.value = null; r = e; }' changes e from the second round on. An assignment of another variable,
         or a field, that the loop does not declare, is linked before the body as well, as a step is. Not a call: 'r = r.append(x)'
         makes a value. Settable for tests.
         */
        static boolean LOOP_OTHER = !Gate.isSet("NOLOOPOTHER");

        // 'e', 'e.next', '(T) e', not what the loop itself declares
        private static boolean otherObject(Expression value, Variable target, Map<Variable, Expression> declared) {
            return switch (value) {
                case Cast cast -> otherObject(cast.expression(), target, declared);
                case EnclosedExpression ee -> otherObject(ee.inner(), target, declared);
                case VariableExpression ve -> {
                    Variable root = Util.primary(ve.variable());
                    yield root != null && !target.equals(root) && !declared.containsKey(root)
                          && !(ve.variable() instanceof DependentVariable);
                }
                case null, default -> false;
            };
        }

        private void linkSteps(Statement loop, List<Block> blocks, VariableData vd) {
            if (!LOOP_STEP) return;
            List<Assignment> steps = steps(loop, blocks);
            if (steps.isEmpty()) return;
            Graph graph = linkGraph.graph();
            Graph.State start = graph.snapshot();
            List<Graph.State> states = new ArrayList<>();
            TranslationMap replaceConstants = replaceConstants(vd, Stage.EVALUATION);
            String index = loop.source().index() + ".s"; // its own index, as the updaters have
            for (Assignment step : steps) {
                if (!states.isEmpty()) graph.restore(start.copy());
                Expression sorted = javaInspector.runtime().sortAndSimplify(true, step);
                Result r = expressionVisitor.visit(sorted, vd, Stage.EVALUATION).copyLinksToExtra();
                linkGraph.compute(index, r.extra().map(), r.erase(), Set.of(), replaceConstants, Map.of());
                states.add(graph.detach());
            }
            states.add(start);
            graph.join(states, index);
        }

        private List<Assignment> steps(Statement loop, List<Block> blocks) {
            Map<Variable, Expression> declared = new HashMap<>();
            List<Assignment> assignments = new ArrayList<>();
            for (Block block : blocks) {
                Element first = block.isEmpty() ? null : block.statements().getFirst().expression();
                block.visit(e -> {
                    if (e instanceof Lambda || e instanceof ConstructorCall cc && cc.anonymousClass() != null) return false;
                    if (e instanceof LocalVariableCreation lvc) {
                        lvc.localVariableStream().forEach(lv -> declared.put(lv, lv.assignmentExpression()));
                    }
                    if (e instanceof ForEachStatement fe) declared.put(fe.initializer().localVariable(), null);
                    if (e instanceof Assignment a && a != first) assignments.add(a);
                    return true;
                });
            }
            if (loop instanceof ForStatement fs) {
                for (Expression updater : fs.updaters()) if (updater instanceof Assignment a) assignments.add(a);
            }
            List<Assignment> steps = new ArrayList<>();
            for (Assignment a : assignments) {
                Variable target = a.variableTarget();
                if (!(target instanceof LocalVariable || target instanceof ParameterInfo) || declared.containsKey(target)
                    || a.assignmentOperator() != null
                    || target.parameterizedType().isPrimitiveExcludingVoid()
                    || new AnalysisHelper().typeImmutable(target.parameterizedType()).isImmutable()) continue;
                Expression value = a.value();
                Assignment step = a;
                if (value instanceof VariableExpression ve && declared.get(ve.variable()) != null) {
                    value = declared.get(ve.variable());
                    step = javaInspector.runtime().newAssignment(a.target(), value);
                }
                if (reachedFrom(value, target)) {
                    steps.add(step);
                } else if (LOOP_OTHER && otherObject(value, target, declared)) {
                    steps.add(step);
                    writeLinksAndModification.fromNextRound.add(Util.primary(variableOf(value)));
                }
            }
            return steps;
        }

        // 'b.next', 'b.getNext()', '(T) b.next'. Not a call with arguments: 'r = r.append(x)' makes a value, and
        // 'ld = ld.body().apply(ld)' applies a function (TestModificationLoopTransform).
        private static boolean reachedFrom(Expression value, Variable variable) {
            return switch (value) {
                case Cast cast -> reachedFrom(cast.expression(), variable);
                case EnclosedExpression ee -> reachedFrom(ee.inner(), variable);
                case MethodCall mc -> mc.parameterExpressions().isEmpty()
                                      && (variable.equals(variableOf(mc.object())) || reachedFrom(mc.object(), variable));
                case VariableExpression ve -> ve.variable() instanceof FieldReference fr && !fr.isStatic()
                                              && (variable.equals(variableOf(fr.scope())) || reachedFrom(fr.scope(), variable));
                case null, default -> false;
            };
        }

        private static Variable variableOf(Expression e) {
            return switch (e) {
                case VariableExpression ve -> ve.variable();
                case Cast cast -> variableOf(cast.expression());
                case EnclosedExpression ee -> variableOf(ee.inner());
                case null, default -> null;
            };
        }

        // the states of the alternatives that leave are not joined into 'ends', unless all of them leave
        private void setAsideExited(List<Graph.State> ends, List<Graph.State> exited, List<VariableData> exitedVds) {
            if (ends.isEmpty()) ends.addAll(exited); // every alternative leaves: nothing follows, as before
            else {
                exitStates.addAll(exited);
                // what the alternatives that left gave the return variable: the statements after are linked
                // without their states, so their variable data no longer has it for carryReturn (#127)
                for (VariableData subVd : returnVariable == null ? List.<VariableData>of() : exitedVds) {
                    VariableInfoContainer vic = subVd.variableInfoContainerOrNull(returnVariable.fullyQualifiedName());
                    Links links = vic == null ? null : vic.best().linkedVariables();
                    if (links != null && links.primary() != null) {
                        LinksImpl.Builder b = exitReturn == null ? new LinksImpl.Builder(returnVariable)
                                : new LinksImpl.Builder(exitReturn);
                        addAlternative(b, links);
                        exitReturn = b.build();
                    }
                }
            }
        }

        /*
         CodeLaser/maddi-mod#298, on by default since 2026-12-23, opt-out NOMAYBEASSIGNED: an assignment that may not take effect leaves the old value
         as a possibility: 'c ? (y = make()) : null', 'c && (y = make()) != null', and one in a try block or a catch
         clause. The statement, or the block, is linked with and without it, and the two states are joined, as for an
         'if'. Settable for tests.
         */
        public static boolean MAYBE_ASSIGNED = !Gate.isSet("NOMAYBEASSIGNED");

        private void computeLinks(Statement statement, Result linked, Map<Variable, Links> newLinks,
                                  TranslationMap replaceConstants) {
            String statementIndex = statement.source().index();
            if (alternativeEnds != null) alternativeEnds.record(statementIndex, newLinks.values());
            Set<Variable> certain = certainlyAssigned(statement);
            Set<Variable> maybe = MAYBE_ASSIGNED ? maybeSkipped(statement, linked.erase()) : Set.of();
            if (maybe.isEmpty()) {
                linkGraph.compute(statementIndex, newLinks, linked.erase(), certain, replaceConstants, linked.modified());
                return;
            }
            // what certainly happens first, once: linked in each of the two states, its groups would get names of their own
            // inside a branch, and the join would take them apart
            Map<Variable, Links> certainLinks = new LinkedHashMap<>(newLinks);
            certainLinks.keySet().removeAll(maybe);
            Set<Variable> certainErase = new HashSet<>(linked.erase());
            certainErase.removeAll(maybe);
            linkGraph.compute(statementIndex, certainLinks, certainErase, certain, replaceConstants, linked.modified());
            Graph graph = linkGraph.graph();
            Graph.State skipped = graph.snapshot();
            // with the links of the temporaries, which are gone after a computation: 'e ← $__rv', '$__rv ∈ q.§es' for
            // 'e = q.poll()'
            Map<Variable, Links> maybeLinks = new LinkedHashMap<>(newLinks);
            maybeLinks.keySet().removeAll(certainErase);
            linkGraph.compute(statementIndex, maybeLinks, maybe, certain, replaceConstants, linked.modified());
            graph.join(new ArrayList<>(List.of(graph.detach(), skipped)), statementIndex);
        }

        // the variables assigned in a part of the statement's expression that may not be evaluated, and nowhere else
        private Set<Variable> maybeSkipped(Statement statement, Set<Variable> erase) {
            if (erase.isEmpty()) return Set.of();
            Set<Variable> maybe = new HashSet<>();
            Set<Variable> certain = new HashSet<>();
            if (statement instanceof LocalVariableCreation lvc) {
                lvc.localVariableStream().map(LocalVariable::assignmentExpression)
                        .forEach(e -> collectAssigned(e, false, maybe, certain));
            } else {
                collectAssigned(statement.expression(), false, maybe, certain);
            }
            maybe.removeAll(certain);
            maybe.retainAll(erase);
            return maybe;
        }

        private void collectAssigned(Expression expression, boolean skippable, Set<Variable> maybe, Set<Variable> certain) {
            if (expression == null) return;
            expression.visit(element -> {
                if (element instanceof Lambda
                    || element instanceof ConstructorCall cc && cc.anonymousClass() != null) return false;
                if (element instanceof Assignment a) {
                    (skippable ? maybe : certain).add(a.variableTarget());
                    if (a.variableTarget() instanceof ParameterInfo pi && parameterLocals.get(pi) != null) {
                        (skippable ? maybe : certain).add(parameterLocals.get(pi));
                    }
                } else if (!skippable && element instanceof And and) {
                    collectOperands(and.expressions(), maybe, certain);
                    return false;
                } else if (!skippable && element instanceof Or or) {
                    collectOperands(or.expressions(), maybe, certain);
                    return false;
                } else if (!skippable && element instanceof InlineConditional ic) {
                    collectAssigned(ic.condition(), false, maybe, certain);
                    collectAssigned(ic.ifTrue(), true, maybe, certain);
                    collectAssigned(ic.ifFalse(), true, maybe, certain);
                    return false;
                } else if (element instanceof SwitchExpression se) {
                    // an arm that is a block is linked by itself, statement by statement
                    collectAssigned(se.selector(), skippable, maybe, certain);
                    for (SwitchEntry entry : se.entries()) {
                        if (entry.statement() instanceof ExpressionAsStatement eas) {
                            collectAssigned(eas.expression(), true, maybe, certain);
                        }
                    }
                    return false;
                }
                return true;
            });
        }

        private void collectOperands(List<Expression> operands, Set<Variable> maybe, Set<Variable> certain) {
            for (int i = 0; i < operands.size(); i++) collectAssigned(operands.get(i), i > 0, maybe, certain);
        }

        // the variables and fields that the blocks assign, but for their own locals
        private static Set<Variable> assignedIn(List<Block> blocks) {
            Set<Variable> assigned = new HashSet<>();
            Set<LocalVariable> declared = new HashSet<>();
            for (Block block : blocks) {
                block.visit(e -> {
                    if (e instanceof Assignment a && !(a.variableTarget() instanceof DependentVariable)) {
                        assigned.add(a.variableTarget());
                    }
                    if (e instanceof LocalVariableCreation lvc) declared.addAll(lvc.newLocalVariables());
                    return true;
                });
            }
            assigned.removeAll(declared);
            return assigned;
        }

        /*
         A catch clause starts from the state before the try block or the one at its end, whichever: in between is not
         represented, a value held only inside the block is missed. The statement after sees the end of the block and
         of the clauses that do not leave. The finally block also runs when an exception passes: it gets the state before
         the try block too, when it mentions one of the variables assigned.
         */
        private void linkTry(TryStatement ts, List<Block> blocks, VariableData vd, List<VariableData> vds) {
            Graph graph = linkGraph.graph();
            String statementIndex = ts.source().index();
            Block tryBlock = subBlocksForLinking(ts).findFirst().orElseThrow();
            Set<Variable> assigned = assignedIn(List.of(tryBlock));
            List<Block> clauses = ts.catchClauses().stream().map(TryStatement.CatchClause::block).toList();
            // a clause that leaves without a look at what the try block assigned shows the old value to nobody
            Set<Block> needBefore = clauses.stream()
                    .filter(b -> !assigned.isEmpty() && (!endsInExit(b) || mentions(b, assigned)))
                    .collect(Collectors.toCollection(() -> Collections.newSetFromMap(new IdentityHashMap<>())));
            boolean finallyNeedsBefore = !ts.finallyBlock().isEmpty() && mentions(ts.finallyBlock(), assignedIn(blocks));
            Graph.State before = !needBefore.isEmpty() || finallyNeedsBefore ? graph.snapshot() : null;
            List<Graph.State> ends = new ArrayList<>();
            List<Graph.State> exited = new ArrayList<>();
            List<VariableData> exitedVds = new ArrayList<>();
            Map<Variable, Set<Variable>> storesBefore = writeLinksAndModification.stores();
            List<Map<Variable, Set<Variable>>> storesAtEnds = new ArrayList<>();
            graph.enterAlternatives();
            try {
                endOfAlternative(tryBlock, vd, vds, ends, exited, exitedVds);
                Map<Variable, Set<Variable>> storesOfTry = writeLinksAndModification.stores();
                if (!endsInExit(tryBlock)) storesAtEnds.add(storesOfTry);
                if (!ts.catchClauses().isEmpty()) {
                    Graph.State end = ends.isEmpty() ? exited.getFirst() : ends.getFirst();
                    Graph.State start = null;
                    if (!needBefore.isEmpty()) {
                        graph.join(new ArrayList<>(List.of(end.copy(), before.copy())), statementIndex);
                        start = graph.detach();
                    }
                    for (Block clause : clauses) {
                        graph.restore((needBefore.contains(clause) ? start : end).copy());
                        writeLinksAndModification.continueWithStores(List.of(storesBefore, storesOfTry));
                        endOfAlternative(clause, vd, vds, ends, exited, exitedVds);
                        if (!endsInExit(clause)) storesAtEnds.add(writeLinksAndModification.stores());
                    }
                }
            } finally {
                graph.leaveAlternatives();
            }
            setAsideExited(ends, exited, exitedVds);
            if (storesAtEnds.isEmpty()) storesAtEnds.add(storesBefore);
            writeLinksAndModification.continueWithStores(storesAtEnds);
            if (finallyNeedsBefore) ends.add(before);
            graph.join(ends, statementIndex);
            if (!ts.finallyBlock().isEmpty()) {
                VariableData subVd = doBlock(ts.finallyBlock(), vd);
                if (subVd != null) vds.add(subVd);
            }
        }

        private void endOfAlternative(Block block, VariableData vd, List<VariableData> vds, List<Graph.State> ends,
                                      List<Graph.State> exited, List<VariableData> exitedVds) {
            VariableData subVd = block.isEmpty() ? null : doBlock(block, vd);
            if (subVd != null) vds.add(subVd);
            if (EXIT_FORK && !inLastStatement && endsInExit(block)) {
                exited.add(linkGraph.graph().detach());
                if (subVd != null) exitedVds.add(subVd);
            } else {
                ends.add(linkGraph.graph().detach());
            }
        }

        private static boolean mentions(Block block, Set<Variable> variables) {
            return block.variableStreamDescend().anyMatch(variables::contains);
        }

        /*
         EXITFORK (notes section 38): control does not pass from an alternative that ends in a return
         or a throw to the statement after the 'if'. Its end state is not joined into the state the following
         statements are linked from; what it established for the return value and the parameters is in the
         variable data, merged at the 'if' as for any sub-block. Joined, every branch of a row of
         'if (..) return ..;' stayed in the graph of all the branches after it, and the groups made inside it were
         undone at the join, member by member, into plain edges.
         */
        // decision 24: the default with COMBOLABELS (gate NOEXITFORK to go back); with the other labels only when
        // asked for (EXITFORK), where the join loses the alias of two members it takes out of a group
        private static final boolean EXIT_FORK = Gate.isSet("EXITFORK")
                                                 || LinkNatureImpl.COMBO_LABELS && !Gate.isSet("NOEXITFORK");
        // the end states set aside, joined into the graph at the method's last statement: what they hold of
        // the parameters and the return value is the method's, though not the following statements'
        private final List<Graph.State> exitStates = new ArrayList<>();
        private boolean inLastStatement;
        // the method's last statement has started: true for it, and for every statement in its sub-blocks
        private boolean withinLastStatement;
        private Links exitReturn;

        private void joinExitStates(String statementIndex) {
            if (exitStates.isEmpty()) return;
            List<Graph.State> all = new ArrayList<>(exitStates.size() + 1);
            all.add(linkGraph.graph().detach());
            all.addAll(exitStates);
            exitStates.clear();
            linkGraph.graph().join(all, statementIndex);
        }

        // control does not pass the end of the block: it ends in a return or a throw, in a block that does, or in
        // an if-else both of whose branches do
        private static boolean endsInExit(Block block) {
            if (block == null || block.statements().isEmpty()) return false;
            Statement last = block.statements().getLast();
            if (last instanceof ReturnStatement || last instanceof ThrowStatement) return true;
            if (last instanceof Block b) return endsInExit(b);
            return last instanceof IfElseStatement ie && !ie.elseBlock().isEmpty()
                   && endsInExit(ie.block()) && endsInExit(ie.elseBlock());
        }

        /*
         The cases of an old-style switch are alternatives too. Linked one after the other, the paths of different
         cases composed: 'switch (n) { case 1: return of(a[0]); default: return construct(b); }' joined the first
         return's 'element ← a[0]' with the second's 'array[0] → element' into 'b ~ a' and 'return.element → a[0]'
         (guava's ImmutableList.copyOf(E[]), whose element then flowed into Invokable.getParameters' annotations:
         CodeLaser/maddi-mod#72 4a). The body is one block, the labels are positions in it: each run of statements
         between labels is an alternative, when none falls through into the next (each non-empty run ends in a
         return, throw, break or continue) and no run reads a local declared in an earlier one. Without a default,
         no case may run. Anything else stays linked one after the other.

         Opt-in (SWITCHFORK) until the two older defects its more complete flow exposes are fixed: two alternative
         sources of one call result exchanging their links (guava TypeResolver.resolveParameterizedType), and #68's
         tolerance walk failing at the return of a library override (guava Joiner); with the fork on, guava's oracle
         gained 15 unsafe parameters and 167 reflection tests threw (worktree-maddi-all, 2026-10-29).
         */
        private static final boolean NO_SWITCH_FORK = !Gate.isSet("SWITCHFORK");

        /*
         The body of a colon-form switch is one block, and the variable data of a statement at a label does not
         continue from the statement before it (prepwork's doOldStyleSwitchBlock starts again from the switch at
         every label, and after a break or return). So the block's last statement knows nothing of the cases before
         it, and the merge of the switch read that one only: 'switch (i) { case 1: f = o; break; default: break; }'
         lost 'f ← o' and the modification of 'this', 'case 1: o.add(1); break; default: ..' the modification of o
         (CodeLaser/maddi-mod#245). The merge now reads the end of every run, as prepwork's own merge does
         (lastOfEachSubBlock).
         */

        private static void addRunEnds(SwitchStatementOldStyle ss, List<VariableData> vds) {
            List<Statement> statements = ss.block().statements();
            Set<Integer> ends = new TreeSet<>();
            ss.switchLabels().forEach(l -> ends.add(l.startFromPosition() - 1));
            for (int i = 0; i < statements.size() - 1; i++) {
                Statement st = statements.get(i);
                if (st instanceof BreakStatement || st instanceof ReturnStatement) ends.add(i);
            }
            List<VariableData> runEnds = new ArrayList<>();
            for (int end : ends) {
                if (end < 0 || end >= statements.size() - 1) continue;
                VariableData runEnd = VariableDataImpl.of(statements.get(end));
                if (runEnd != null && vds.stream().noneMatch(v -> v == runEnd)) runEnds.add(runEnd);
            }
            // after the block's last statement, which was the only one read: a summary keeps the order of its links
            // from before, and a caller's result still depends on that order (TestReassignedLocalFaces
            // .ofThenConstruct gains '0:elements[0] ∩ 1:other' when construct's return links come element first)
            vds.addAll(runEnds);
        }

        private static boolean hasDefault(SwitchStatementOldStyle ss) {
            return ss.switchLabels().stream().anyMatch(l -> l.literal().isEmpty() && l.patternVariable() == null);
        }

        private List<Block> casesWithoutFallThrough(SwitchStatementOldStyle ss) {
            List<Statement> statements = ss.block().statements();
            TreeSet<Integer> starts = new TreeSet<>();
            ss.switchLabels().forEach(l -> starts.add(l.startFromPosition()));
            starts.add(statements.size());
            List<Block> cases = new ArrayList<>();
            Set<Variable> declaredEarlier = new HashSet<>();
            Integer from = null;
            for (int to : starts) {
                if (from != null && from < to) {
                    List<Statement> run = statements.subList(from, to);
                    Statement last = run.getLast();
                    if (!(last instanceof ReturnStatement || last instanceof ThrowStatement
                          || last instanceof BreakOrContinueStatement)) {
                        return null;
                    }
                    AtomicBoolean readsEarlier = new AtomicBoolean();
                    if (!declaredEarlier.isEmpty()) {
                        for (Statement st : run) {
                            st.visit(e -> {
                                if (e instanceof VariableExpression ve && declaredEarlier.contains(ve.variable())) {
                                    readsEarlier.set(true);
                                }
                                return !readsEarlier.get();
                            });
                        }
                    }
                    if (readsEarlier.get()) return null;
                    for (Statement st : run) {
                        if (st instanceof LocalVariableCreation lvc) declaredEarlier.addAll(lvc.newLocalVariables());
                    }
                    Block.Builder bb = javaInspector.runtime().newBlockBuilder();
                    bb.addStatements(run);
                    cases.add(bb.build());
                }
                from = to;
            }
            return cases.size() < 2 ? null : cases;
        }

        // a for statement's updaters, linked after its body: see the statement's evaluation
        private record PendingUpdaters(Result result, TranslationMap replaceConstants, Set<Variable> assigned) {
        }

        private final Map<Statement, PendingUpdaters> pendingUpdaters = new HashMap<>();
        // the variables a for statement's updaters assign, while its body is linked: they vary in the body, so they
        // are not replaced by the constant of their initializer ('for (int i = 0; ..; i++) .. array[i] ..')
        private final Set<Variable> assignedByOpenUpdaters = new HashSet<>();

        /*
         The same holds for a local declared before a loop and assigned anywhere in its body ('int index = 0; for (..)
         { a[index] = ..; index++; }'): from the second iteration on, it is no longer its initializer's constant, so
         'a[index]' is not 'a[0]' (CodeLaser/maddi-mod#79). A local declared in the body starts afresh each iteration
         and keeps its constant. A multiset: nested loops can both assign the same local.
         */
        private final List<LocalVariable> variedInOpenLoops = new ArrayList<>();

        private static Set<LocalVariable> variedIn(List<Block> blocks) {
            Set<LocalVariable> assigned = new HashSet<>();
            Set<LocalVariable> declared = new HashSet<>();
            for (Block block : blocks) {
                block.visit(e -> {
                    if (e instanceof Assignment a && a.variableTarget() instanceof LocalVariable lv) assigned.add(lv);
                    if (e instanceof LocalVariableCreation lvc) declared.addAll(lvc.newLocalVariables());
                    return true;
                });
            }
            assigned.removeAll(declared);
            return assigned;
        }

        private boolean variesInLoop(Variable variable) {
            return assignedByOpenUpdaters.contains(variable) || variedInOpenLoops.contains(variable);
        }

        // try statements with a catch clause or a finally block around the current statement
        private int openTryStatements;

        /*
         CodeLaser/maddi-mod#290: the variables that hold the statement's value whenever something after it runs: 'y = ..'
         and 'x = y = ..' as a statement. Not an assignment inside an expression, which may be skipped
         ('c && (y = make()) != null') or follow a use of the old value ('{ y, y = make() }'), nor one in a try block: the
         catch clause sees the old value when the call throws.
         */
        private Set<Variable> certainlyAssigned(Statement statement) {
            if (openTryStatements > 0 || !(statement instanceof ExpressionAsStatement eas)) return Set.of();
            Set<Variable> result = new HashSet<>();
            Expression e = eas.expression();
            while (e instanceof Assignment a) {
                Variable target = a.variableTarget();
                LocalVariable local = target instanceof ParameterInfo pi ? parameterLocals.get(pi) : null;
                result.add(local == null ? target : local);
                e = a.value();
            }
            return result;
        }

        // 'i++' in the header of a loop: 'a[i]' is another element in the next iteration (CodeLaser/maddi-mod#295)
        private Set<Variable> indicesAssignedBy(PendingUpdaters updaters) {
            if (openTryStatements > 0) return Set.of();
            return updaters.result().erase().stream()
                    .filter(v -> v.parameterizedType().arrays() == 0 && v.parameterizedType().isPrimitiveExcludingVoid())
                    .collect(Collectors.toUnmodifiableSet());
        }

        private void commitUpdaters(Statement statement, PendingUpdaters updaters) {
            if (updaters == null) return;
            this.erase.addAll(updaters.result().erase());
            // its own index: the updaters' assignments are not part of the initializers' (multi-valued) assignment
            if (alternativeEnds != null) {
                alternativeEnds.record(statement.source().index(), updaters.result().extra().map().values());
            }
            linkGraph.compute(statement.source().index() + ".u", updaters.result().extra().map(),
                    updaters.result().erase(),
                    indicesAssignedBy(updaters), updaters.replaceConstants(), updaters.result().modified());
        }

        // The CST's subBlockStream() does not include try-with-resources declarations. Those 'res = expr'
        // declarations must be processed for linking like any local-variable creation, otherwise a modification of
        // the resource never reaches its initializer. Prepend them to the try body (mirrors prepwork's
        // tryStatementBlockStream). See TestLanguageConstructs.tryWithResourcesModification.
        private Stream<Block> subBlocksForLinking(Statement statement) {
            if (statement instanceof TryStatement ts && !ts.resources().isEmpty()) {
                Block.Builder bb = javaInspector.runtime().newBlockBuilder();
                bb.addStatements(ts.resources());
                bb.addStatements(ts.block().statements());
                return Stream.concat(Stream.of(bb.build()),
                        statement.subBlockStream().filter(b -> b != ts.block()));
            }
            // C#'s fixed (T* p = &a[0]) body (maddi#239): its declaration starts the body, as a resource does
            if (statement instanceof FixedStatement fs) {
                Block.Builder bb = javaInspector.runtime().newBlockBuilder();
                bb.addStatement(fs.declaration());
                bb.addStatements(fs.block().statements());
                return Stream.of(bb.build());
            }
            return statement.subBlockStream();
        }

        /*
         The union of the links of alternatives, one link per pair: the first one, whatever its nature. One alternative
         can have two on a pair, though, from two groups that hold the same slot. Both are true there, so the nature that
         implies the other stands for them; the first took a parameter's '~' to a field's content away when its '∩' was
         written before it, and with it the dependence (CodeLaser/maddi-mod#294). Not across alternatives: '⊆' in one and
         '~' in another is not '⊆' (langchain4j's ContentRetriever.addListener lost its hidden content that way). Gate
         NOSTRONGESTMERGE.
         */
        private static final boolean NO_STRONGEST_MERGE = Gate.isSet("NOSTRONGESTMERGE");

        // tested directly: of our small inputs none has the two groups that fernflower's processExprent has
        static void addAlternative(Links.Builder collect, Links alternative) {
            collect.addAllDistinct(NO_STRONGEST_MERGE ? alternative : strongestPerPair(alternative));
        }

        private static Links strongestPerPair(Links links) {
            // a link's equality is that of its two ends
            Map<Link, Link> strongest = new LinkedHashMap<>();
            boolean changed = false;
            for (Link link : links) {
                Link present = strongest.putIfAbsent(link, link);
                if (present != null && strictlyImplies(link, present)) {
                    strongest.put(present, link);
                    changed = true;
                }
            }
            if (!changed) return links;
            Links.Builder builder = new LinksImpl.Builder(links.primary());
            builder.replaceAll(new ArrayList<>(strongest.values()));
            return builder.build();
        }

        private static boolean strictlyImplies(Link a, Link b) {
            return a.linkNature() != b.linkNature()
                   && LinkNatureImpl.implies(a.linkNature(), b.linkNature())
                   && !LinkNatureImpl.implies(b.linkNature(), a.linkNature());
        }

        // also called from ExpressionVisitor.switchExpression
        void handleSubBlocks(List<VariableData> vds, VariableData vd, Set<Variable> toRemove) {
            vd.variableInfoContainerStream().forEach(vic -> {
                if (vic.hasMerge()) {
                    VariableInfo viEval = vic.best(Stage.EVALUATION);
                    Variable variable = viEval.variable();
                    Links eval = viEval.linkedVariables();
                    String fqn = variable.fullyQualifiedName();
                    Links.Builder collect = eval == null || eval.primary() == null
                            ? new LinksImpl.Builder(variable)
                            : new LinksImpl.Builder(eval);
                    AtomicBoolean unmodified = new AtomicBoolean(viEval.isUnmodified());
                    AtomicBoolean structurallyUnmodified = new AtomicBoolean(viEval.isStructurallyUnmodified());
                    Set<TypeInfo> downcasts = new HashSet<>(viEval.analysis().getOrDefault(DOWNCAST_VARIABLE,
                            ValueImpl.SetOfTypeInfoImpl.EMPTY).typeInfoSet());
                    vds.forEach(subVd -> {
                        VariableInfoContainer subVic = subVd.variableInfoContainerOrNull(fqn);
                        if (subVic != null) {
                            VariableInfo subVi = subVic.best();
                            Links subTlv = subVi.linkedVariables();
                            if (subTlv != null && subTlv.primary() != null) {
                                addAlternative(collect, subTlv);
                                throughLeavingLocals(subTlv, subVd, vd, collect);
                            }
                            if (subVi.isModified()) unmodified.set(false);
                            if (!subVi.isStructurallyUnmodified()) structurallyUnmodified.set(false);

                            Value.SetOfTypeInfo subDowncasts = subVi.analysis().getOrDefault(DOWNCAST_VARIABLE,
                                    ValueImpl.SetOfTypeInfoImpl.EMPTY);
                            downcasts.addAll(subDowncasts.typeInfoSet());
                        }
                    });
                    // #253 BLOCKENDGROUPS: the block's locals leave; a link to one of them, kept in the merge, put the
                    // local back in the graph at the next statement that reads this variable's links
                    if (io.codelaser.maddi.modification.link.impl.idgraph.IdGraph.BLOCK_END_GROUPS) {
                        collect.removeIf(l -> vds.stream().anyMatch(subVd -> leavingLocal(l.to(), subVd, vd) != null
                                                                            || leavingLocal(l.from(), subVd, vd) != null));
                    }
                    assert vic.hasMerge();
                    VariableInfoImpl merge = (VariableInfoImpl) vic.best();
                    Links collected = collect.build();
                    // empty links are a decision too: left null, the merge reads as undecided, and a field only read
                    // in the condition of a method's last statement stayed undecided until cycle breaking wrote its
                    // links EMPTY (guava's MoreCollectors.ToOptionalState.element: @Independent, links lost)
                    if (!collected.isEmpty() || eval != null) {
                        // a merge that adds nothing to its evaluation shares the evaluation's links
                        merge.setLinkedVariables(LinksImpl.shareIfIdentical(collected, eval));
                    }
                    if (TolerantWrite.setAllowControlledOverwrite(merge.analysis(), UNMODIFIED_VARIABLE,
                            ValueImpl.BoolImpl.from(unmodified.get()))) {
                        propertiesChanged.incrementAndGet();
                    }
                    if (TolerantWrite.setAllowControlledOverwrite(merge.analysis(),
                            VariableInfoImpl.STRUCTURALLY_UNMODIFIED_VARIABLE,
                            ValueImpl.BoolImpl.from(unmodified.get() || structurallyUnmodified.get()))) {
                        propertiesChanged.incrementAndGet();
                    }
                    if (!downcasts.isEmpty()) {
                        if (TolerantWrite.setAllowControlledOverwrite(merge.analysis(), DOWNCAST_VARIABLE,
                                new ValueImpl.SetOfTypeInfoImpl(Set.copyOf(downcasts)))) {
                            propertiesChanged.incrementAndGet();
                        }
                    }
                } else if (vic.hasEvaluation()) {
                    toRemove.add(vic.variable());
                }
            });
        }

        /*
         The links written for a statement keep the nearest hop and drop what follows from it (RedundantLinks):
         'out.§ess ≥ fs.§es' stays, 'out.§ess ∩ this.first.map.§$$s' goes, because 'fs.§es ∩ this.first.map.§$$s' was
         written for fs. When fs is a local of the block, the hop leaves with the block, and the merge, which reads
         the written links, had nothing left between the two survivors: 'if (c) { List<E> fs = first.get(1);
         out.add(fs); }' exported nothing about the receiver (CodeLaser/maddi-mod#244). So a link to a local that
         leaves scope is followed through that local's own links here, composed, until it reaches a variable that
         stays.
         */

        private static void throughLeavingLocals(Links links, VariableData subVd, VariableData vd,
                                                 Links.Builder collect) {
            Variable self = links.primary();
            record Hop(Variable from, LinkNature nature, Variable via) {
            }
            Deque<Hop> todo = new ArrayDeque<>();
            Set<Hop> seen = new HashSet<>();
            for (Link link : links) {
                if (leavingLocal(link.to(), subVd, vd) != null) {
                    Hop hop = new Hop(link.from(), link.linkNature(), link.to());
                    if (seen.add(hop)) todo.add(hop);
                }
            }
            if (todo.isEmpty()) return;
            // a pair that has a link already keeps it: what is composed here is never the stronger of the two
            record Pair(Variable from, Variable to) {
            }
            Set<Pair> linked = new HashSet<>();
            for (Link link : collect.linkSet()) linked.add(new Pair(link.from(), link.to()));
            while (!todo.isEmpty()) {
                Hop hop = todo.poll();
                VariableInfoContainer vic = subVd.variableInfoContainerOrNull(
                        leavingLocal(hop.via, subVd, vd).fullyQualifiedName());
                Links ofLocal = vic == null ? null : vic.best().linkedVariables();
                if (ofLocal == null || ofLocal.primary() == null) continue;
                for (Link next : ofLocal) {
                    if (!next.from().equals(hop.via)) continue;
                    Variable to = next.to();
                    if (to.equals(hop.from) || Util.isPartOf(self, to)) continue;
                    LinkNature nature = hop.nature.combine(next.linkNature());
                    if (nature == null || !nature.valid()) continue;
                    if (leavingLocal(to, subVd, vd) != null) {
                        Hop further = new Hop(hop.from, nature, to);
                        if (seen.add(further)) todo.add(further);
                    } else if (linked.add(new Pair(hop.from, to))) {
                        collect.add(hop.from, nature, to);
                    }
                }
            }
        }

        // the local the variable belongs to, when the sub-block knows it and the statement around it does not
        private static Variable leavingLocal(Variable v, VariableData subVd, VariableData vd) {
            Variable primary = Util.primary(v);
            if (!(primary instanceof LocalVariable) || primary instanceof MarkerVariable
                || primary instanceof IntermediateVariable) return null;
            String fqn = primary.fullyQualifiedName();
            return subVd.isKnown(fqn) && vd.variableInfoContainerOrNull(fqn) == null ? primary : null;
        }

        private void copyEvalIntoVariableData(Map<Variable, Links> expanded, VariableData vd) {
            vd.variableInfoContainerStream().forEach(vic -> {
                VariableInfo vi = vic.getPreviousOrInitial();
                Links links;
                Links inExpanded = expanded.get(vi.variable());
                if (inExpanded != null) {
                    links = inExpanded;
                } else if (this.erase.contains(vi.variable())
                           || !Collections.disjoint(Util.scopeVariables(vi.variable()), this.erase)) {
                    links = new LinksImpl(vi.variable());
                } else {
                    links = LinksImpl.EMPTY;
                }
                if (vic.hasEvaluation()) {
                    VariableInfoImpl eval = (VariableInfoImpl) vic.best(Stage.EVALUATION);
                    // most variables keep the previous statement's links: hold that instance, not a copy, or at
                    // least its identical links (shareLinks). peek: the content written does not depend on this
                    // read, so the link cache must not record it (#76)
                    Links previousLinks = vi instanceof VariableInfoImpl vii ? (Links) vii.peek(null) : null;
                    eval.setLinkedVariables(LinksImpl.shareLinks(links, previousLinks));
                }
            });
        }

        // settable for tests
        // Opt-out NOARRAYFIELDLOOP: over an array in a field or a parameter, when the iterable path does not connect the loop
        // variable to it, the loop variable is an element of the array's content as iterator() names it. As an element
        // of the array itself (arr[0]) 'f.put(e.getKey(), e.getValue())' made the array dependent.
        static boolean ARRAY_FIELD_LOOP = !Gate.isSet("NOARRAYFIELDLOOP");
        public static boolean ARRAY_ROW_LOOP = !Gate.isSet("NOARRAYROWLOOP");

        public Result handleLvc(LocalVariableCreation lvc,
                                VariableData previousVd,
                                Stage stageOfPrevious) {
            if (LOCAL_LEFTOVER) checkLeftovers(lvc);
            return lvc.localVariableStream()
                    .map(lv -> handleSingleLvc(previousVd, stageOfPrevious, lv))
                    .reduce(EMPTY, Result::merge);
        }

        /*
         #123/#253 LOCALLEFTOVER (check): a local of the source is declared while the graph or a group still holds
         something of an earlier variable of its name (a sibling block's local that was not cleared at its end). Under
         equality by name the two would be one variable. Prints them; LOCALLEFTOVERTOTALS at exit.
         */
        private void checkLeftovers(LocalVariableCreation lvc) {
            lvc.localVariableStream().forEach(lv -> {
                if (lv.fullyQualifiedName().startsWith("$") || lv.isUnnamed()) return;
                List<String> left = linkGraph.graph().leftoversOf(lv);
                if (!left.isEmpty()) {
                    long n = LOCAL_LEFTOVERS.incrementAndGet();
                    if (n <= 20000) {
                        System.out.println("LOCALLEFTOVER " + methodInfo.fullyQualifiedName() + " | " + lv.simpleName()
                                           + " @" + lvc.source().index() + " | " + left.stream().sorted().limit(8).toList());
                    }
                }
            });
        }

        private @NotNull Result handleSingleLvc(VariableData previousVd,
                                                Stage stageOfPrevious,
                                                LocalVariable lv) {
            Result r;
            if (!lv.assignmentExpression().isEmpty()) {
                Map<Variable, Links> linkedVariables = new HashMap<>();
                Expression e = javaInspector.runtime().sortAndSimplify(true, lv.assignmentExpression());
                r = expressionVisitor.visit(e, previousVd, stageOfPrevious);
                if (r.links().primary() != null) {
                    // make sure that we link the variables with '==', as we do in ExpressionVisitor.assignment;
                    // cast-mediated initializer 'II ii = (II) o' carries the provenance flag (task #39)
                    Links newLinks = new LinksImpl.Builder(lv)
                            .add(LinkNatureImpl.IS_ASSIGNED_FROM, r.links().primary(),
                                    r.casts().containsKey(r.links().primary()))
                            .build();
                    linkedVariables.merge(lv, newLinks, Links::merge);
                }
                return r.addExtra(linkedVariables);
            }
            return EMPTY;
        }
    }
}
