package io.codelaser.maddi.modification.analyzer.shadow;

import io.codelaser.maddi.modification.analyzer.impl.TypeModIndyAnalyzerImpl;
import io.codelaser.maddi.modification.analyzer.impl.AbstractMethodAnalyzerImpl;
import io.codelaser.maddi.modification.prepwork.MethodReferenceImplementation;
import static io.codelaser.maddi.modification.prepwork.callgraph.ComputePartOfConstructionFinalField.neverCalled;
import static io.codelaser.maddi.modification.prepwork.callgraph.ComputePartOfConstructionFinalField.writesAreNoModification;

import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.codelaser.maddi.cst.api.analysis.Property;
import io.codelaser.maddi.cst.api.analysis.PropertyValueMap;
import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.element.Element;
import io.codelaser.maddi.cst.api.element.SourceSet;
import io.codelaser.maddi.cst.api.expression.IntConstant;
import io.codelaser.maddi.cst.api.expression.AnnotationExpression;
import io.codelaser.maddi.cst.api.expression.ArrayInitializer;
import io.codelaser.maddi.cst.api.expression.Assignment;
import io.codelaser.maddi.cst.api.expression.BinaryOperator;
import io.codelaser.maddi.cst.api.expression.Cast;
import io.codelaser.maddi.cst.api.expression.ConstructorCall;
import io.codelaser.maddi.cst.api.expression.EnclosedExpression;
import io.codelaser.maddi.cst.api.expression.Expression;
import io.codelaser.maddi.cst.api.expression.Lambda;
import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.statement.ExplicitConstructorInvocation;
import io.codelaser.maddi.cst.api.expression.MethodReference;
import io.codelaser.maddi.cst.api.expression.TypeExpression;
import io.codelaser.maddi.cst.api.expression.VariableExpression;
import io.codelaser.maddi.cst.api.info.*;
import io.codelaser.maddi.cst.api.statement.Block;
import io.codelaser.maddi.cst.api.statement.ExpressionAsStatement;
import io.codelaser.maddi.cst.api.statement.IfElseStatement;
import io.codelaser.maddi.cst.api.statement.LocalTypeDeclaration;
import io.codelaser.maddi.cst.api.statement.ReturnStatement;
import io.codelaser.maddi.cst.api.statement.Statement;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.DependentVariable;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.statement.LocalVariableCreation;
import io.codelaser.maddi.cst.api.variable.LocalVariable;
import io.codelaser.maddi.cst.api.variable.This;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.common.defaults.InheritedModification;
import io.codelaser.maddi.modification.common.AnalysisHelper;
import io.codelaser.maddi.modification.common.FunctionTypes;
import io.codelaser.maddi.modification.common.util.Culprits;
import io.codelaser.maddi.modification.common.util.OwnStaticState;
import io.codelaser.maddi.modification.link.impl.AbandonedMethod;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.IdentityGuards;
import io.codelaser.maddi.modification.link.impl.LinkComputerImpl;
import io.codelaser.maddi.modification.link.impl.LinkNatureImpl;
import io.codelaser.maddi.modification.link.impl.LinkVariable;
import io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl;
import io.codelaser.maddi.modification.link.impl.MethodModification;
import io.codelaser.maddi.modification.link.impl.PassedFunction;
import io.codelaser.maddi.modification.link.impl.ReceiverLevel;
import io.codelaser.maddi.modification.prepwork.ByReference;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.variable.*;
import io.codelaser.maddi.modification.prepwork.variable.ObjectCreationVariable;
import io.codelaser.maddi.modification.prepwork.variable.ReturnVariable;
import io.codelaser.maddi.modification.prepwork.variable.Stage;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableInfoImpl;
import io.codelaser.maddi.modification.prepwork.callgraph.LazyCacheField;

/**
 * PLAN-modification-reachability phase 1: the shadow pass. Computes modification as one-shot
 * worklist reachability over the converged link graph, WITHOUT writing any property, and diffs the
 * result against the frozen NON_MODIFYING_METHOD / UNMODIFIED_PARAMETER / UNMODIFIED_FIELD values.
 * Sound divergences go strictly in one direction: the shadow says "modified" where a prematurely
 * frozen TRUE says "unmodified". A reverse divergence (frozen modified, shadow unreached) is a bug
 * in this pass (incomplete seeds or edges) and is reported separately as a self-check.
 * <p>
 * Nodes: ParameterInfo, FieldInfo, and MethodInfo standing for the method's receiver
 * ("this method modifies its receiver object graph" = !NON_MODIFYING_METHOD).
 * <p>
 * Seeds (P3, "primitive seeding" — see docs/design/handoff-verification-residue.md §7.5 design A): the
 * converged METHOD_LINKS modified sets seed — EXCEPT, for methods whose body the walk can fully
 * see (no method references, anonymous classes, or local type declarations; lambda bodies ARE
 * walked), the receiver-rooted entries (This, this-scoped FieldReferences, own parameters). Those
 * entries are exactly where the fixpoint's undecided-callee pessimism lives (a recursive pure
 * method marks its own receiver modified on first evaluation and the FALSE is self-consistent
 * forever — TestRecursionThroughAbstract); the pass re-derives them from primitive evidence
 * instead: direct assignments (field rebinding implicates the owner graph, array-element stores
 * implicate the array object), calls to NON-analyzed callees with modifying/@Modified verdicts
 * (jar contracts, the conservative no-information default), undecided abstract callees (the SAM
 * shape — mirrored conservatively at call sites), plus the E1/E2/E6 edges for analyzed callees.
 * Methods the walk cannot
 * fully see keep full summary seeding (the E7 eager creation-site attributions live there).
 * <p>
 * The structural twins (CodeLaser/maddi-mod#25, {@code STRUCTURALLY_*}): the same graph, closed a second time from
 * the seeds that are structural -- a modification of the node's object itself or of its accessible content, not of
 * its hidden content (an element). An edge between variables holding the same object or its accessible content keeps
 * a structural modification structural; an edge from an element to its container (a local {@code i ∈ items.§$s}, a
 * call result {@code m.get(k)}) is deep-only, and the structural closure skips it. A deep-only seed (a parameter that
 * is modified but structurally unmodified, a summary's deep-only entry, a field whose statement-level structural
 * verdict is true) reaches its nodes deep-only. The structural closure is a subset of the deep one, and the twin is
 * written from it beside the deep property.
 * Abstract in-order methods seed from their frozen FALSE only when the E6 edges cannot re-derive
 * it (not all implementations analyzed, or an explicit source @Modified contract). Methods
 * carrying DEGRADED_ANALYSIS_METHOD seed their receiver and all parameters that their body mentions (soundness,
 * plan §9.1).
 * <p>
 * Edges (modification flows from observation site to implicated site):
 * E1 callee parameter -> caller-side nodes of the argument (LINKED_VARIABLES_ARGUMENTS, which
 * requires the analyzer to run with trackObjectCreations); E2 callee receiver -> caller-side nodes
 * of the receiver expression (variable receivers only; others are counted); E3 field -> parameters
 * linked to it (METHOD_LINKS ofParameters); E4/E5 are projection rules: a this-scoped FieldReference
 * implicates the field, its containing fields along the scope chain, and the enclosing method's
 * receiver; E6 override parameter/receiver -> overridden parameter/receiver (the union-over-
 * implementations direction of AbstractMethodAnalyzer); E7 needs no edge here because seeding from
 * the modified sets inherits the engine's eager creation-site attribution. Local links are followed
 * through IS_ASSIGNED_FROM, and through IS_ELEMENT_OF to the container, deep-only (plan §7.1; see project).
 */
public class ShadowModificationPass {
    private static final Logger LOGGER = LoggerFactory.getLogger(ShadowModificationPass.class);

    public record Divergence(String property, Info info, String detail) {
        @Override
        public String toString() {
            return property + " " + detail;
        }
    }

    public record Report(Set<Object> reached,
                         Set<Object> reachedStructural,
                         List<Divergence> divergences,
                         List<Divergence> reverseDivergences,
                         Map<Object, Object> cause,
                         Map<Object, String> seedOrigin,
                         int methods, int methodsWithoutLinks, int seeds, int edgeCount,
                         int callSitesWithoutArgumentLinks, int unprojectedReceivers,
                         Map<String, Integer> missingArgLinkAnalyzedCallees,
                         Set<Object> frontierIncomplete,
                         int immutableGuardedDivergences) {

        /** the BFS chain from a reached node back to its seed, for divergence classification */
        public String explain(Object node) {
            StringBuilder sb = new StringBuilder(label(node));
            Object at = node;
            while (cause.containsKey(at)) {
                at = cause.get(at);
                sb.append(" <- ").append(label(at));
            }
            String origin = seedOrigin.get(at);
            if (origin != null) sb.append(" (seeded by ").append(origin).append(")");
            return sb.toString();
        }

        private static String label(Object node) {
            if (node instanceof MethodInfo mi) return "receiver:" + mi.fullyQualifiedName();
            if (node instanceof ParameterInfo pi) return "param:" + pi.fullyQualifiedName();
            if (node instanceof FieldInfo fi) return "field:" + fi.fullyQualifiedName();
            return node.toString();
        }
        public String summary() {
            int atAnalyzed = missingArgLinkAnalyzedCallees.values().stream().mapToInt(Integer::intValue).sum();
            String top = missingArgLinkAnalyzedCallees.entrySet().stream()
                    .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                    .limit(5)
                    .map(e -> e.getKey() + "=" + e.getValue())
                    .reduce((a, b) -> a + ", " + b).orElse("-");
            return "shadow: " + methods + " methods (" + methodsWithoutLinks + " without links), "
                   + seeds + " seeds, " + edgeCount + " edges, " + reached.size() + " reached; "
                   + divergences.size() + " divergences (" + immutableGuardedDivergences
                   + " immutable-guarded), " + reverseDivergences.size() + " REVERSE divergences; "
                   + callSitesWithoutArgumentLinks + " call sites without argument links ("
                   + atAnalyzed + " at analyzed callees, top: " + top + "), "
                   + unprojectedReceivers + " unprojected receivers; "
                   + frontierIncomplete.size() + " frontier-incomplete nodes (no TRUE at cutover)";
        }

        public List<String> sortedDivergenceStrings() {
            return divergences.stream().map(Divergence::toString).sorted().toList();
        }
    }

    private final Map<Object, Set<Object>> successors = new HashMap<>();
    // #25: the subset of the edges that is deep-only, element to container; the structural closure skips them
    private final Map<Object, Set<Object>> deepOnlySuccessors = new HashMap<>();
    private final Set<Object> seeds = new HashSet<>();
    private final Set<Object> structuralSeeds = new HashSet<>(); // #25: the subset of seeds that is structural
    private final Map<Object, String> seedOrigin = new HashMap<>();
    private final Map<Object, Object> cause = new HashMap<>();
    private final Map<String, Integer> missingArgLinkAnalyzedCallees = new TreeMap<>();
    private final AnalysisHelper analysisHelper = new AnalysisHelper();
    // CodeLaser/maddi-mod#137: elements whose verdict oscillated across rounds, settled at FALSE by the caller; an
    // unreached settled element keeps its FALSE instead of being upgraded again
    private Set<Info> settledFalse = Set.of();

    public void settleFalse(Set<Info> settled) {
        this.settledFalse = settled;
    }
    private int immutableGuardedDivergences;
    // §10.1 invariant support for the cutover writer (PLAN §14 P2.3): nodes whose in-edge frontier
    // could NOT be fully constructed. "Unreached" is only evidence of "unmodified" when every
    // potential in-edge was built; the cutover pass must not write TRUE for tainted nodes (it
    // leaves the existing value). Tainted-and-reached is fine — FALSE needs no complete frontier.
    private final Set<Object> frontierIncomplete = new HashSet<>();
    // P3 discriminator: a callee in the analysis order is re-derived through edges; a callee
    // outside it (jar, shallow, preloaded) is a boundary whose verdict is primitive evidence
    private final Set<MethodInfo> orderMethods = new HashSet<>();
    private final Set<TypeInfo> orderPrimaryTypes = new HashSet<>();
    private int methods, methodsWithoutLinks, edgeCount, callSitesWithoutArgumentLinks, unprojectedReceivers;

    // CodeLaser/maddi-mod#168: in a closed world a method no class implements never runs, so it modifies nothing
    // (Configuration.closedWorld), and in an open world it is modifying (Configuration.implLessModified)
    private final boolean closedWorld;
    private final boolean implLessModified;

    /** The pass as it was before #168: a method no class implements is not modifying. */
    public ShadowModificationPass() {
        this(true, false);
    }

    public ShadowModificationPass(boolean closedWorld, boolean implLessModified) {
        this.closedWorld = closedWorld;
        this.implLessModified = implLessModified;
    }

    /*
     Culprits (Culprits.ENABLED, off by default): where each edge and seed came from, the first time it was built, so
     the cause chain of a modified element can be told as statements. 'in' is the method whose body holds 'element';
     'element' is null for a seed from a summary, and 'why' is the seed's reason (null for an edge).
     */
    private record Site(Info in, Element element, String why) {
    }

    private final boolean recordSites = Culprits.ENABLED;
    private final Map<Object, Map<Object, Site>> edgeSites = new HashMap<>();
    private final Map<Object, Site> seedSites = new HashMap<>();
    // the statement-level element the walk is at (handleBlock), and its method; null outside the walk
    private Element currentSite;
    private MethodInfo currentSiteMethod;

    /*
     'class C extends P implements J', where P, which knows nothing of J, has the method that J declares: P's method
     runs for a call to J's, but does not override it, so it is not among J's IMPLEMENTATIONS and no E6 edge came from
     it. Without another implementation J's method was decided non-modifying, whatever P's does (a corpus:
     IBlock.set_Line, implemented by MarkdownObject). Gate NOINHERITEDIMPLEMENTATION
     */
    private static final boolean NO_INHERITED_IMPLEMENTATION = Gate.isSet("NOINHERITEDIMPLEMENTATION");
    private static final String[] SHADOW_WHY = System.getenv("SHADOWWHY") == null ? null
            : System.getenv("SHADOWWHY").split(",");
    // for SHADOWWHY only: the first few places where an edge was made
    private final Map<Object, Map<Object, Set<String>>> whyEdges = new HashMap<>();

    private void recordForWhy(Object from, Object to) {
        Set<String> places = whyEdges.computeIfAbsent(from, _ -> new HashMap<>())
                .computeIfAbsent(to, _ -> new LinkedHashSet<>());
        if (places.size() >= 5) return;
        MethodInfo in = currentSite != null ? currentSiteMethod : building;
        places.add((in == null ? "?" : in.fullyQualifiedName())
                   + (currentSite == null || currentSite.source() == null ? "" : " @" + currentSite.source().compact2()));
    }
    private final Map<MethodInfo, Set<MethodInfo>> inheritedImplementations = new HashMap<>();
    private final Map<MethodInfo, Set<MethodInfo>> implementsByInheritance = new HashMap<>();

    // the implementations that are not E6-re-derivable: out of order, or without a relation that carries the edge
    private boolean beyondE6(MethodInfo declared, MethodInfo implementation) {
        boolean inherited = inheritedImplementations.getOrDefault(declared, Set.of()).contains(implementation);
        // an inherited library method with a decided verdict: nothing is modified by it
        if (inherited && !orderMethods.contains(implementation) && modifiesNothing(implementation)) return false;
        return !orderMethods.contains(implementation) || !inherited && !implementation.overrides().contains(declared);
    }

    private static boolean modifiesNothing(MethodInfo mi) {
        Value.Bool nm = mi.analysis().getOrNull(PropertyImpl.NON_MODIFYING_METHOD, ValueImpl.BoolImpl.class);
        return nm != null && nm.isTrue() && mi.parameters().stream().allMatch(pi -> {
            Value.Bool um = pi.analysis().getOrNull(PropertyImpl.UNMODIFIED_PARAMETER, ValueImpl.BoolImpl.class);
            return um != null && um.isTrue();
        });
    }

    private Set<MethodInfo> implementationsOf(MethodInfo declared) {
        Set<MethodInfo> inherited = inheritedImplementations.getOrDefault(declared, Set.of());
        Value.SetOfMethodInfo impls = declared.analysis().getOrDefault(PropertyImpl.IMPLEMENTATIONS,
                ValueImpl.SetOfMethodInfoImpl.EMPTY);
        Set<MethodInfo> all = new LinkedHashSet<>();
        impls.methodInfoSet().forEach(all::add);
        all.addAll(inherited);
        return all;
    }

    private Set<MethodInfo> overriddenBy(MethodInfo mi) {
        Set<MethodInfo> inherited = implementsByInheritance.get(mi);
        if (inherited == null) return mi.overrides();
        Set<MethodInfo> all = new LinkedHashSet<>(mi.overrides());
        all.addAll(inherited);
        return all;
    }

    public Report go(List<Info> analysisOrder) {
        List<MethodInfo> methodInfos = analysisOrder.stream()
                .filter(i -> i instanceof MethodInfo).map(i -> (MethodInfo) i).toList();
        orderMethods.addAll(methodInfos);
        analysisOrder.forEach(info -> orderPrimaryTypes.add(info.typeInfo().primaryType()));
        List<FieldInfo> fieldInfos = analysisOrder.stream()
                .filter(i -> i instanceof FieldInfo).map(i -> (FieldInfo) i).toList();
        if (!NO_INHERITED_IMPLEMENTATION) {
            for (Info info : analysisOrder) {
                if (info instanceof TypeInfo ti) {
                    ti.inheritedImplementations().forEach((declared, inherited) -> {
                        if (Util.unionOverImplementations(declared)) {
                            inheritedImplementations.computeIfAbsent(declared, _ -> new LinkedHashSet<>()).add(inherited);
                            implementsByInheritance.computeIfAbsent(inherited, _ -> new LinkedHashSet<>()).add(declared);
                        }
                    });
                }
            }
        }
        for (MethodInfo mi : methodInfos) {
            buildForMethod(mi);
        }
        if (System.getenv("SHADOW_SEEDS") != null) {
            seeds.forEach(s -> System.out.println("SHADOW SEED " + Report.label(s)
                                                  + (structuralSeeds.contains(s) ? "" : " (deep-only)")
                                                  + " <- " + seedOrigin.getOrDefault(s, "?")));
        }
        Set<Object> reached = closure(seeds, cause, false);
        Set<Object> reachedStructural = closure(structuralSeeds, null, true);
        // gate SHADOWWHY=<part of a label>[,<part>]: the chain from each matching reached element back to its seed,
        // each step with the methods, and the statements, that connect the two
        if (SHADOW_WHY != null) {
            for (Object r : reached) {
                String label = Report.label(r);
                if (java.util.Arrays.stream(SHADOW_WHY).noneMatch(label::contains)) continue;
                StringBuilder sb = new StringBuilder("SHADOWWHY " + label);
                Set<Object> seen = new HashSet<>();
                Object root = r;
                for (Object c = cause.get(r); c != null && seen.add(c); c = cause.get(c)) {
                    sb.append("\n    <= ").append(Report.label(c));
                    Set<String> places = whyEdges.getOrDefault(c, Map.of()).get(root);
                    if (places != null) sb.append("   in ").append(String.join(" | ", places));
                    root = c;
                }
                sb.append("\n    seed origin ").append(seedOrigin.getOrDefault(root, "?"));
                System.out.println(sb);
            }
        }
        List<Divergence> divergences = new ArrayList<>();
        List<Divergence> reverse = new ArrayList<>();
        for (MethodInfo mi : methodInfos) {
            diff(divergences, reverse, PropertyImpl.NON_MODIFYING_METHOD.key(), mi.analysis(),
                    PropertyImpl.NON_MODIFYING_METHOD, reached.contains(mi), mi, mi.fullyQualifiedName());
            for (ParameterInfo pi : mi.parameters()) {
                diff(divergences, reverse, PropertyImpl.UNMODIFIED_PARAMETER.key(), pi.analysis(),
                        PropertyImpl.UNMODIFIED_PARAMETER, reached.contains(pi), pi, pi.fullyQualifiedName());
            }
        }
        for (FieldInfo fi : fieldInfos) {
            diff(divergences, reverse, PropertyImpl.UNMODIFIED_FIELD.key(), fi.analysis(),
                    PropertyImpl.UNMODIFIED_FIELD, reached.contains(fi), fi, fi.fullyQualifiedName());
        }
        Report report = new Report(reached, reachedStructural, List.copyOf(divergences), List.copyOf(reverse),
                Map.copyOf(cause), Map.copyOf(seedOrigin),
                methods, methodsWithoutLinks, seeds.size(), edgeCount,
                callSitesWithoutArgumentLinks, unprojectedReceivers,
                Map.copyOf(missingArgLinkAnalyzedCallees), Set.copyOf(frontierIncomplete),
                immutableGuardedDivergences);
        // gate EDGEDUMP=1 (docs/design/eventual-info-hierarchy.md §"The deferral round"): print the full edge
        // set, sorted. The last dogfood nondeterminism is ONE extra shadow edge (18783 vs 18784 at
        // MODREACH round 1, 1-in-6, cascading to the statement family); diffing two runs' dumps names it.
        if (System.getenv("EDGEDUMP") != null) {
            successors.entrySet().stream()
                    .flatMap(e -> e.getValue().stream().map(to -> Report.label(e.getKey()) + " => " + Report.label(to)
                            + (deepOnlySuccessors.getOrDefault(e.getKey(), Set.of()).contains(to) ? " (deep-only)" : "")))
                    .sorted()
                    .forEach(s -> System.out.println("EDGE " + s));
        }
        LOGGER.debug("{}", report.summary());
        return report;
    }

    private void diff(List<Divergence> divergences, List<Divergence> reverse, String propertyName,
                      PropertyValueMap analysis, Property property,
                      boolean reached, Info info, String detail) {
        Value.Bool frozen = analysis.getOrNull(property, ValueImpl.BoolImpl.class);
        if (frozen == null || !frozen.hasAValue()) return; // undecided: nothing to diff against
        // for all three properties, TRUE is the optimistic "unmodified"/"non-modifying" value
        if (frozen.isTrue() && reached) {
            divergences.add(new Divergence(propertyName, info, detail));
            // union over-approximation can reach immutable-typed nodes (int params via E6 position
            // alignment, String fields via projection); the cutover writer refuses to downgrade
            // those, so under MODREACH the promoted-baseline invariant is:
            // 0 reverse AND divergences == immutableGuarded (frozen == pass output otherwise)
            boolean immutableTyped = switch (info) {
                case ParameterInfo pi -> immutableForModification(pi.parameterizedType());
                case FieldInfo fi -> immutableForModification(fi);
                default -> false;
            };
            if (immutableTyped) immutableGuardedDivergences++;
        } else if (frozen.isFalse() && !reached) {
            reverse.add(new Divergence(propertyName, info, detail));
        }
    }

    // ------------------------------------------------------------------ graph construction

    private void buildForMethod(MethodInfo mi) {
        methods++;
        building = mi;
        // E6: overrides, in the union-over-implementations direction — ABSTRACT targets only,
        // mirroring the engine exactly (AbstractMethodAnalyzerImpl unions over abstract methods;
        // a default/concrete overridden method's verdict is its OWN body — prepwork records
        // IMPLEMENTATIONS only on abstract overrides). Unrestricted edges made the shadow
        // stricter than the engine, downgrading e.g. Element.annotations() (default body
        // List.of()) to the dispatch union the engine deliberately does not compute.
        for (MethodInfo overridden : overriddenBy(mi)) {
            // DISPATCHUNION=1: an overridden concrete source method takes the union too (Util.dispatchUnion); its
            // own body's evidence stays its own nodes', the edge adds the override's
            if (!Util.unionOverImplementations(overridden) && !Util.dispatchUnion(overridden)) continue;
            // An OUT-OF-ORDER abstract (jar/aapi) with a decided TRUE is authority, not fixpoint
            // optimism: writeVerdicts never visits it, no union is computed over it, and an E6 edge
            // into it would teleport ONE implementation's evidence to EVERY call site of the
            // abstraction — the Predicate.test:0:arg0 chain that marked the whole
            // Element.visit(Predicate) family modifying off a single stateful collector predicate
            // (Quest E, 2026-08-03). In-order abstracts keep their edges: there the pass IS the
            // authority and may downgrade the fixpoint's TRUE.
            boolean overriddenOutOfOrder = !orderMethods.contains(overridden);
            boolean receiverContracted = false;
            if (overriddenOutOfOrder) {
                Value.Bool nm = overridden.analysis().getOrNull(PropertyImpl.NON_MODIFYING_METHOD,
                        ValueImpl.BoolImpl.class);
                receiverContracted = nm != null && nm.isTrue();
            }
            boolean openOnly = leavesUnionAlone(mi, overridden);
            if (!receiverContracted && !(openOnly && !authored(mi.annotations()))) addEdge(mi, overridden);
            int n = Math.min(mi.parameters().size(), overridden.parameters().size());
            for (int i = 0; i < n; i++) {
                ParameterInfo op = overridden.parameters().get(i);
                if (overriddenOutOfOrder) {
                    Value.Bool um = op.analysis().getOrNull(PropertyImpl.UNMODIFIED_PARAMETER,
                            ValueImpl.BoolImpl.class);
                    if (um != null && um.isTrue()) continue;
                }
                if (openOnly && !authored(mi.parameters().get(i).annotations())) continue;
                addEdge(mi.parameters().get(i), op);
            }
        }
        methodReferenceEdges(mi);
        // soundness seeds: a degraded body contributes no reliable evidence
        Value.Bool degraded = mi.analysis().getOrNull(PropertyImpl.DEGRADED_ANALYSIS_METHOD, ValueImpl.BoolImpl.class);
        if (degraded != null && degraded.isTrue()) {
            // with their origin: a seed without one took the label of the next method whose summary seeded anything,
            // and MODREACH_EXPLAIN blamed that method (timefold's PillarSwapMoveSelectorFactory, CodeLaser/maddi-mod#97)
            seedWithOrigin(mi, mi, "its analysis was abandoned: taken as modifying");
            // but not a parameter that its body never mentions (CodeLaser/maddi-mod#285)
            mi.parameters().stream().filter(pi -> !AbandonedMethod.leavesAlone(pi))
                    .forEach(pi -> seedWithOrigin(pi, mi, "its analysis was abandoned: taken as modifying"));
            // nor is a field safe that the body reads, whosever it is: 'Container c = p.local; c.removeFirst()'
            // (CodeLaser/maddi-mod#354, opt-out NOABANDONEDFIELDS)
            if (AbandonedMethod.abandonedFields) {
                AbandonedMethod.fieldsRead(mi).stream().filter(f -> isFieldNode(f) && !immutableForModification(f))
                        .forEach(f -> seedWithOrigin(f, mi, "its analysis was abandoned: taken as modifying the fields it reads"));
            }
        }
        MethodLinkedVariables mlv = mi.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                MethodLinkedVariablesImpl.class);
        if (mlv == null) {
            methodsWithoutLinks++;
            taintUnprojected(mi, "no METHOD_LINKS"); // no summary at all: no evidence for this method's own nodes (§10.1)
            return;
        }
        if (Util.unionOverImplementations(mi)) {
            // (a throw-only placeholder too: its body is no evidence for a call that completes, work list O2)
            // no body, no local evidence: the shallow mlv conservatively claims "modified" where the
            // frozen property holds the precise union-over-implementations value. P3 refinement, by
            // evidence class: (a) an explicit source @Modified contract is primitive — always seed;
            // (b) an implementation OUTSIDE the analysis order (jar impl, lambda/anonymous impl —
            // never order elements) is a body the graph cannot see — seed from frozen FALSE, and
            // from UNDECIDED too (the engine's call sites treated undecided as modifying);
            // (c) all implementations in-order: the union is fully re-derivable through the E6
            // edges — seeding the frozen FALSE would re-import the fixpoint's recursion pessimism
            // (the TypeInfo.packageName class). No implementations at all: only a frozen FALSE
            // (a materialized contract) seeds; an undecided no-impl abstract stays unseeded, which
            // is what lets the cutover decide it null->TRUE (the Codec class).
            Set<MethodInfo> impls = implementationsOf(mi);
            // CodeLaser/maddi-mod#282: a method reference implementing mi is an implementation; methodReferenceEdges
            // carries it, mapped onto its target
            boolean methodReferences = MethodReferenceImplementation.any(mi);
            boolean anyImpl = !impls.isEmpty() || methodReferences;
            // an implementation is E6-re-derivable only when it is in the analysis order AND its
            // overrides() actually carry the edge — a method-reference implementation
            // (this::methodBody registered on a SAM) is in IMPLEMENTATIONS but has no override
            // relation, so its aggregated verdict is invisible to the graph
            boolean outOfOrderImpl = false;
            for (MethodInfo impl : impls) {
                if (beyondE6(mi, impl)) {
                    outOfOrderImpl = true;
                    break;
                }
            }
            boolean contracted = explicitlyContractedModified(mi);
            Value.Bool nm = mi.analysis().getOrNull(PropertyImpl.NON_MODIFYING_METHOD, ValueImpl.BoolImpl.class);
            boolean nmFalse = nm != null && nm.isFalse();
            // CodeLaser/maddi-mod#168: a source abstract method no class implements is modifying (the book's §030),
            // unless no implementation can be added (implLessExempt) or it carries an authored contract
            boolean implLess = implLessModified && !anyImpl && !implLessExempt(mi);
            if (contracted && nmFalse
                || outOfOrderImpl && (nm == null || nmFalse)
                || !anyImpl && nmFalse
                || implLess && !authored(mi.annotations())) {
                seedWithOrigin(mi, mi, "abstract non-modifying " + (nm == null ? "undecided" : "FALSE"),
                        !twinTrue(mi.analysis(), PropertyImpl.STRUCTURALLY_NON_MODIFYING_METHOD));
            }
            for (ParameterInfo pi : mi.parameters()) {
                Value.Bool um = pi.analysis().getOrNull(PropertyImpl.UNMODIFIED_PARAMETER, ValueImpl.BoolImpl.class);
                boolean umFalse = um != null && um.isFalse();
                if (contracted && umFalse
                    || outOfOrderImpl && (um == null || umFalse)
                    || !anyImpl && umFalse
                    || implLess && !authored(pi.annotations()) && !immutableForModification(pi.parameterizedType())) {
                    seedWithOrigin(pi, mi, "abstract unmodified " + (um == null ? "undecided" : "FALSE"),
                            !twinTrue(pi.analysis(), PropertyImpl.STRUCTURALLY_UNMODIFIED_PARAMETER));
                } else if (!contracted && anyImpl && AbstractMethodAnalyzerImpl.modifiedByHandingOn(pi)) {
                    seedWithOrigin(pi, mi, "handed on to a modifying function by an implementation"); // #261
                }
            }
            return;
        }
        // P3: a fully-walkable body lets the primitive walk + edges re-derive receiver-rooted
        // modification; only then may the summary's receiver-rooted entries be skipped
        boolean skipReceiverRooted = !bodyIsOpaque(mi);
        // seeds: everything the converged analysis believes modified, projected onto nodes
        for (Variable v : mlv.modified()) {
            int before = seeds.size();
            seedInstead = deepFunctionsBehind(mi, v);
            if (seedInstead == null) seedInstead = behindCalls(mi);
            seedVariable(mi, v, skipReceiverRooted, !mlv.deepOnlyModified().contains(v));
            seedInstead = null;
            if (seeds.size() > before) {
                seeds.stream().filter(sd -> !seedOrigin.containsKey(sd))
                        .forEach(sd -> {
                            seedOrigin.put(sd, mi.fullyQualifiedName() + " modified " + v);
                            seedSite(sd, mi, "modifies " + v.simpleName());
                        });
            }
        }
        // the static state the type owns is state like any other (road §050): no receiver-rooted variable carries its
        // modification, so it seeds the method itself (STATIC_STATE_MODIFIED_METHOD, converged by now)
        if (Boolean.TRUE.equals(OwnStaticState.decidedModifiesOwn(mi))) {
            seedWithOrigin(mi, mi, "modifies its type's own static state");
        }
        // E3: field -> parameter linked to that field, with the ENGINE's OWN nature filter
        // (TypeModIndyAnalyzerImpl.relevantLinkForModification): identicalTo with virtual-
        // modification faces, or a non-virtual IS_ASSIGNED_TO. Without the filter, CONTENT-tier
        // links (an element read out of the parameter and added to the field: upper ∋ left ∈
        // this.args) created bogus wake edges — modification of the destination container
        // widened back to the source, precisely what the engine's rule refuses (2026-07-19
        // fernflower cause-chain diagnosis; TestElementFlowWidening pins the precise behavior).
        for (ParameterInfo pi : mi.parameters()) {
            Links links = mlv.ofParameters().get(pi.index());
            for (Link link : links) {
                FieldReference fr = TypeModIndyAnalyzerImpl.relevantLinkForModification(pi, link);
                if (fr != null && !fr.isIgnoreModifications() && isFieldNode(fr.fieldInfo())) {
                    addEdge(fr.fieldInfo(), pi);
                    if (contentOfField(fr.fieldInfo())) {
                        successors.computeIfAbsent(new ContentOfField(fr.fieldInfo()), k -> new HashSet<>()).add(new LaterContent(pi));
                    }
                }
            }
        }
        returnedFieldEdges(mi, mlv.ofReturnValue());
        // E1/E2: call sites
        if (mi.methodBody() != null) {
            if (vdDumpMatches(mi.fullyQualifiedName())) dumpVariableData(mi.methodBody(), mi.fullyQualifiedName());
            handleBlock(mi, mi.methodBody());
        }
        seedStatementLevelFieldModifications(mi, skipReceiverRooted ? fieldsOnlyCallReceivers(mi) : Set.of());
        if (constructorBodyOnlyActive()) seedStatementLevelParameterModifications(mi);
    }

    // gate: a parameter stored in a field of the returned object is not reached by that field's modification
    private static final boolean NO_RETURNED_FIELD = Gate.isSet("NORETURNEDFIELD");

    /*
     E3 for the object a method returns: 'Cell<T> cell = new Cell<>(); cell.it = it; return cell;' stores the parameter
     in a field as the constructor's 'this.it = it' does, but the link is one of the return value ('of.it <- 0:it'),
     not of the parameter. Whoever modifies Cell.it modifies the argument (vavr's ConcatIterator, which advances the
     iterators it was given; TestParameterInReturnedField). Only a real field that is assigned the parameter itself:
     sharing of content is left to the parameter's own links. And only a field this body assigns: 'return new Cell(it)'
     has the same link, but a 'new' does not modify what the new object merely holds (#218, #263: constructorBodyOnly).
     With those included, vavr had 799 changed verdict lines and guava 439.
     */
    private void returnedFieldEdges(MethodInfo mi, Links ofReturnValue) {
        if (NO_RETURNED_FIELD || ofReturnValue == null || ofReturnValue.isEmpty() || mi.methodBody() == null) return;
        Set<FieldInfo> assigned = new HashSet<>();
        mi.methodBody().visit(e -> {
            if (e instanceof Assignment a && a.variableTarget() instanceof FieldReference fr
                && !fr.scopeIsRecursivelyThis()) {
                assigned.add(fr.fieldInfo());
            }
            return true;
        });
        if (assigned.isEmpty()) return;
        for (Link link : ofReturnValue) {
            if (LinkNatureImpl.IS_ASSIGNED_FROM.equals(link.linkNature())
                && link.from() instanceof FieldReference fr && !Util.virtual(fr)
                && link.to() instanceof ParameterInfo pi && pi.methodInfo() == mi
                && assigned.contains(fr.fieldInfo())
                && !belowDisclaimer(fr) && isFieldNode(fr.fieldInfo())) {
                addEdge(fr.fieldInfo(), pi);
            }
        }
    }

    // #263: the statement-level seeds for every parameter, not only for what a 'new' holds (heldByNew)
    private static final boolean NO_HELD_BY_NEW = Gate.isSet("NOHELDBYNEW");

    private static boolean constructorBodyOnlyActive() {
        return !SHADOW_CTOR_VERDICT;
    }

    /*
     #218 plan (a), step 2: with the constructor's verdict gone at a 'new' (constructorBodyOnly), an argument held by
     the new object is modified when the object is, later, by whatever route: a call on it, on a holder holding it,
     on a container's element, a lambda that captured it (TestConstructorArgumentEscapes). The engine follows those
     routes per statement and marks the parameter; the walk models only some of them. As for fields
     (seedStatementLevelFieldModifications, #224): a parameter the last statement has modified becomes edges from its
     causes when they are all other methods of the order (it is modified only if one of them is), and a seed
     otherwise. It only adds to what the walk derives.
     */
    // the calls of mi's body that take pi itself as an argument: callee -> argument indices
    private static Map<MethodInfo, Set<Integer>> directArgumentIndices(MethodInfo mi, ParameterInfo pi) {
        Map<MethodInfo, Set<Integer>> out = new HashMap<>();
        mi.methodBody().visit(e -> {
            MethodInfo callee = e instanceof MethodCall mc ? mc.methodInfo()
                    : e instanceof ConstructorCall cc ? cc.constructor() : null;
            List<Expression> args = e instanceof MethodCall mc ? mc.parameterExpressions()
                    : e instanceof ConstructorCall cc ? cc.parameterExpressions() : null;
            if (callee != null && args != null && !callee.parameters().isEmpty()) {
                for (int k = 0; k < args.size(); k++) {
                    if (unwrap(args.get(k)) instanceof VariableExpression ve && ve.variable().equals(pi)) {
                        out.computeIfAbsent(callee, _ -> new HashSet<>()).add(Math.min(k, callee.parameters().size() - 1));
                    }
                }
            }
            return true;
        });
        return out;
    }

    private void seedStatementLevelParameterModifications(MethodInfo mi) {
        if (mi.methodBody() == null || mi.methodBody().isEmpty() || mi.parameters().isEmpty()) return;
        VariableData vd = VariableDataImpl.of(mi.methodBody().lastStatement());
        if (vd == null) return;
        for (VariableInfo vi : vd.variableInfoIterable()) {
            if (!(vi.variable() instanceof ParameterInfo pi) || pi.methodInfo() != mi) continue;
            if (pi.isIgnoreModifications()) continue;
            // #263: only for what a 'new' holds, the route the walk lost with the constructor's verdict; elsewhere the
            // engine's marks (a library call's varargs, a receiver's link) are no better than the walk's
            if (!NO_HELD_BY_NEW && !heldByNew(pi)) continue;
            Value.Bool unmodified = vi.analysis().getOrNull(VariableInfoImpl.UNMODIFIED_VARIABLE,
                    ValueImpl.BoolImpl.class);
            if (unmodified == null || !unmodified.isFalse()) continue;
            boolean structural = !twinTrue(vi.analysis(), VariableInfoImpl.STRUCTURALLY_UNMODIFIED_VARIABLE);
            Object to = structural ? pi : new DeepOnly(pi);
            Set<MethodInfo> causes = Util.NO_VARIABLE_CAUSES ? null
                    : mi.analysis().getOrDefault(Util.VARIABLE_CAUSES,
                    io.codelaser.maddi.modification.prepwork.VariableCauses.EMPTY).get(pi);
            List<Object> functions = deepFunctionsBehind(mi, pi);
            if (functions != null) {
                functions.forEach(from -> addEdge(from, to));
                continue;
            }
            boolean allInOrder = causes != null && causes.stream().allMatch(c -> c == mi || orderMethods.contains(c));
            // the method's own mark in a recursive method may be the cycle's pessimism: left to the walk
            if (recursiveMethod(mi) && (causes == null || causes.isEmpty() || allInOrder && causes.contains(mi))) {
                continue;
            }
            // #263: so it is beside other methods of the order (size and sizeAll calling each other, each marking its
            // parameter with both as causes): the others carry it as edges
            boolean throughOthers = allInOrder && causes.stream().anyMatch(c -> c != mi);
            if (throughOthers) {
                // by role: the cause's receiver (the object reached the call as, or through, its receiver), and its
                // parameter k only where pi itself is argument k of a call to it. Every parameter of the cause, as the
                // field rule has it, marked 'expr' in 'expr.toQueryBuilder(this)' because toQueryBuilder appends
                // to its builder parameter (QueryBuilder.append, Q.EqOp lost @Immutable(hc))
                Map<MethodInfo, Set<Integer>> asArgument = directArgumentIndices(mi, pi);
                for (MethodInfo c : causes) {
                    if (c == mi) continue;
                    addEdge(c, to);
                    for (int k : asArgument.getOrDefault(c, Set.of())) {
                        if (k < c.parameters().size()) addEdge(c.parameters().get(k), to);
                    }
                }
            } else {
                seedWithOrigin(to, mi, "statement-level unmodified FALSE on parameter " + pi.name() + " causes=" + causes);
            }
        }
    }

    // gate VDDUMP=<fqn substrings, comma-separated> (docs/design/eventual-info-hierarchy.md §"The
    // argument-links round"): dump matching methods' statement-level VariableData links at
    // shadow-pass time — the in-memory state the E1/E3 projections read. The persisted summaries
    // are proven identical across runs while the projected edges vary; diffing two runs' VD dumps
    // names the statement whose derivation is bistable.
    private static final String[] VDDUMP = System.getenv("VDDUMP") == null ? null
            : System.getenv("VDDUMP").split(",");

    private static boolean vdDumpMatches(String fqn) {
        if (VDDUMP == null) return false;
        for (String s : VDDUMP) {
            if (!s.isBlank() && fqn.contains(s.trim())) return true;
        }
        return false;
    }

    private void dumpVariableData(Block block, String methodFqn) {
        for (Statement statement : block.statements()) {
            statement.subBlockStream().forEach(sb -> dumpVariableData(sb, methodFqn));
            VariableData vd = VariableDataImpl.of(statement);
            if (vd == null) continue;
            String index = statement.source() == null ? "?" : statement.source().compact2();
            // VDO: the UNSORTED iteration order (LinkedHashMap insertion order = variable creation
            // order) — the order the RedundantLinks guards accumulate in; comparing it across runs
            // tests whether creation order itself is the varying input
            System.out.println("VDO " + methodFqn + " [" + index + "] "
                               + String.join(",", vd.knownVariableNames()));
            vd.knownVariableNames().stream().sorted().forEach(name -> {
                var vi = vd.variableInfo(name);
                if (vi != null) {
                    System.out.println("VD " + methodFqn + " [" + index + "] " + name
                                       + " :: " + vi.linkedVariablesOrEmpty());
                }
            });
        }
    }

    /**
     * Mirrors FieldAnalyzerImpl.computeUnmodified: modification of a field through a NON-this scope
     * (local.field on a locally created/held object) never enters any method-level summary — the
     * method's own receiver and parameters are not implicated — but the field analyzer reads it from
     * the last statement's VariableData (UNMODIFIED_VARIABLE == FALSE) and decides
     * UNMODIFIED_FIELD = FALSE. Same exclusions: constructors and part-of-construction methods
     * (construction-time writes don't count), the field's own getter/setter, and only fields of this
     * method's own primary type (the field analyzer scans just its primary type's methods).
     */
    /*
     this-scoped fields of a walkable body that occur ONLY as the direct receiver of calls to in-order methods: E2 carries
     those calls' modification onto the field node, so the walk re-derives it. Any other occurrence (a for-each over the
     field, an argument, a chained or element read) keeps the statement-level seed, the one channel for modification
     the walk does not model fully (element modification, 'for (File f : tempFiles) f.delete()', reaches the field
     through project's element link, but not every element channel does).
     */
    private Set<FieldInfo> fieldsOnlyCallReceivers(MethodInfo mi) {
        Map<FieldInfo, Integer> all = new HashMap<>();
        Map<FieldInfo, Integer> receivers = new HashMap<>();
        mi.methodBody().visit(e -> {
            if (e instanceof MethodCall mc && mc.object() instanceof VariableExpression ve
                && ve.variable() instanceof FieldReference fr && fr.scopeIsRecursivelyThis()
                && mc.methodInfo() != null && orderMethods.contains(mc.methodInfo())) {
                receivers.merge(fr.fieldInfo(), 1, Integer::sum);
            }
            if (e instanceof VariableExpression ve && ve.variable() instanceof FieldReference fr) {
                all.merge(fr.fieldInfo(), 1, Integer::sum);
            }
            return true;
        });
        Set<FieldInfo> out = new HashSet<>();
        receivers.forEach((fi, n) -> {
            if (n.equals(all.get(fi))) out.add(fi);
        });
        return out;
    }

    /*
     #218 plan (a), step 2: the walk re-derives a field that only receives calls to in-order methods when those calls
     carry the modification. With the constructor verdict gone (constructorBodyOnly), 'Box b = box.copy(); b.add("x")'
     no longer has copy() modifying; the engine marks this.box through the copy's shared content, with a cause the walk
     does not follow (List.add, outside the order) or the method itself. Such a mark is kept (TestCopyModification
     in production).
     */
    private boolean markedBeyondTheWalk(MethodInfo mi, FieldReference fr) {
        if (!constructorBodyOnlyActive() || Util.NO_VARIABLE_CAUSES) return false;
        // #263: only for a field a 'new' holds ('Box b = box.copy(); b.add("x")'), as for parameters
        if (!NO_HELD_BY_NEW && !handsToNew(mi, v -> v.equals(fr))) return false;
        Set<MethodInfo> causes = mi.analysis().getOrDefault(Util.VARIABLE_CAUSES,
                io.codelaser.maddi.modification.prepwork.VariableCauses.EMPTY).get(fr);
        // no entry: the method's own (LinkComputerImpl.writeVariableCauses leaves '{mi}' out); but in a recursive
        // method, own may be the engine's pessimism inside the cycle ('expr.toQueryBuilder(this)' in append, which
        // toQueryBuilder calls), which the walk's fixpoint decides
        // the method's own counts where the engine's summary agrees: 'holders[0].line.position = 3' in keep, with
        // line = this.lines[0]. In Q the statement-level mark on this.left in EqOp.toQueryBuilder is not in its
        // summary, which the cycle's fixpoint has as unmodified; the writer leaves an own cause out (no entry)
        boolean ownCounts = (OWN_CAUSE_COUNTS || inEngineSummary(mi, fr)) && !recursiveMethod(mi)
                            && !argumentOfAnalyzedCall(mi, fr);
        return causes == null ? ownCounts
                : causes.stream().anyMatch(c -> c == mi ? ownCounts : !orderMethods.contains(c));
    }

    /*
     the method's own cause also stands for a mark by an analyzed callee's parameter verdict (MethodModification records
     those as the caller's, notByVerdict): 'qb.append(left)' in Q's EqOp.toQueryBuilder. The walk's E1 edge carries
     that route, so a field passed as such an argument is not marked beyond the walk by its own cause. Conservative: a
     direct write to the same field elsewhere in the method is then left to the walk too.
     */
    private boolean argumentOfAnalyzedCall(MethodInfo mi, FieldReference fr) {
        boolean[] found = new boolean[1];
        mi.methodBody().visit(e -> {
            if (found[0]) return false;
            MethodInfo callee = e instanceof MethodCall mc ? mc.methodInfo()
                    : e instanceof ConstructorCall cc ? cc.constructor() : null;
            List<Expression> args = e instanceof MethodCall mc ? mc.parameterExpressions()
                    : e instanceof ConstructorCall cc ? cc.parameterExpressions() : null;
            if (callee != null && args != null && orderMethods.contains(callee)) {
                for (Expression arg : args) {
                    if (unwrap(arg) instanceof VariableExpression ve && ve.variable().equals(fr)) {
                        found[0] = true;
                        break;
                    }
                }
            }
            return !found[0];
        });
        return found[0];
    }

    // experiment: an absent or own cause counts as beyond the walk (RECURSIVE_METHOD misses a cycle through an
    // abstract method's implementations, Q.EqOp.toQueryBuilder -> append -> Expression.toQueryBuilder)
    private static final boolean OWN_CAUSE_COUNTS = Gate.isSet("SHADOWOWNCAUSE");

    private static boolean recursiveMethod(MethodInfo mi) {
        return mi.analysis().getOrDefault(PropertyImpl.RECURSIVE_METHOD, ValueImpl.BoolImpl.FALSE).isTrue();
    }

    // the engine's method summary marks the face ('assignOneOfTwo': a field of a copy assigned, the statement-level
    // mark on 'this.two' over-approximates, the summary does not)
    private static boolean inEngineSummary(MethodInfo mi, FieldReference fr) {
        MethodLinkedVariables mlv = mi.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                MethodLinkedVariablesImpl.class);
        return mlv != null && mlv.modified().contains(fr);
    }

    private void seedStatementLevelFieldModifications(MethodInfo mi, Set<FieldInfo> rederivedByWalk) {
        if (mi.methodBody() == null || mi.methodBody().isEmpty()) return;
        VariableData vd = VariableDataImpl.of(mi.methodBody().lastStatement());
        if (vd == null) return;
        Value.FieldValue getSet = mi.analysis().getOrDefault(PropertyImpl.GET_SET_FIELD,
                ValueImpl.GetSetValueImpl.EMPTY);
        for (VariableInfo vi : vd.variableInfoIterable()) {
            if (!(vi.variable() instanceof FieldReference fr)) continue;
            if (fr.isIgnoreModifications() || ignoredFunctionField(fr)) continue; // disclaimed face (engine mirror)
            FieldInfo fieldInfo = fr.fieldInfo();
            // P3 (#24 R3): the walk re-derives a field that only receives calls to in-order methods
            if (fr.scopeIsRecursivelyThis() && rederivedByWalk.contains(fieldInfo)
                && !markedBeyondTheWalk(mi, fr)) continue;
            if (fieldInfo == getSet.field()) continue;
            if (fieldInfo.owner().primaryType() != mi.typeInfo().primaryType()) continue;
            Value.Bool unmodified = vi.analysis().getOrNull(VariableInfoImpl.UNMODIFIED_VARIABLE,
                    ValueImpl.BoolImpl.class);
            if (unmodified == null || !unmodified.isFalse()) continue;
            if (writesAreNoModification(fieldInfo.owner(), mi)) continue; // construction, or never called (#83)
            // #25: deep-only when the statement-level structural verdict is TRUE (absent: it falls back to the deep one)
            boolean structural = !twinTrue(vi.analysis(), VariableInfoImpl.STRUCTURALLY_UNMODIFIED_VARIABLE);
            List<Object> functions = deepFunctionsBehind(mi, fr);
            if (functions != null) {
                for (Object from : functions) {
                    if (fr.scopeIsRecursivelyThis() && !mi.isConstructor()) addEdge(from, structural ? mi : new DeepOnly(mi));
                    if (isFieldNode(fieldInfo)) addEdge(from, structural ? fieldInfo : new DeepOnly(fieldInfo));
                }
                continue;
            }
            // a field of the receiver marked beyond the walk: the method's own object is modified too, as project()
            // has it for a this-scoped face (the field node and the method)
            if (fr.scopeIsRecursivelyThis() && !mi.isConstructor() && markedBeyondTheWalk(mi, fr)
                && inEngineSummary(mi, fr)) {
                Object to = structural ? mi : new DeepOnly(mi);
                if (!edgesFromCallsOnly(mi, to)) {
                    seedWithOrigin(to, mi, "statement-level unmodified FALSE on " + fr);
                }
            }
            if (isFieldNode(fieldInfo)) {
                if (modifiedOnlyThroughAnalyzed(mi, fr, fieldInfo, structural)) continue;
                if (edgesFromCallsOnly(mi, structural ? fieldInfo : new DeepOnly(fieldInfo))) continue;
                seedWithOrigin(fieldInfo, mi, "statement-level unmodified FALSE on " + fr, structural);
            }
        }
        if (STORED_IN_FIELD) seedFieldsStoredInByCallee(mi, vd, getSet.field());
    }

    /*
     CodeLaser/maddi-mod#351, opt-out NOSTOREDINFIELD, with the engine's half in WriteLinksAndModification: 'N n = add();
     n.value = o', where add() stores the new object in head.next. The method does not mention that field, so its variable
     data do not have it; its summary does: 'this.head.next' in modified(). The same guards as above, and as in the engine only a field of
     this, of a parameter, or a static one: not of an object that the method creates or returns.
     And not a field that a called method is itself said to modify: 'prefix() { build(); }', where build() goes through
     this.graph with a new iterator. It is in both summaries, and whether it is modified is decided at build() (#332).
     */
    private static final boolean STORED_IN_FIELD = !Gate.isSet("NOSTOREDINFIELD");

    private void seedFieldsStoredInByCallee(MethodInfo mi, VariableData vd, FieldInfo getSetField) {
        MethodLinkedVariables mlv = mi.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                MethodLinkedVariablesImpl.class);
        if (mlv == null) return;
        Set<FieldInfo> ofCallees = null;
        for (Variable v : mlv.modified()) {
            if (!(v instanceof FieldReference fr) || Util.virtual(fr) || vd.isKnown(fr.fullyQualifiedName())
                || fr.isIgnoreModifications() || ignoredFunctionField(fr)) continue;
            FieldInfo fieldInfo = fr.fieldInfo();
            if (fieldInfo == getSetField || !isFieldNode(fieldInfo)
                || fieldInfo.owner().primaryType() != mi.typeInfo().primaryType()
                || !(fr.scopeIsRecursivelyThis() || fieldInfo.isStatic() || Util.primary(fr) instanceof ParameterInfo)
                || writesAreNoModification(fieldInfo.owner(), mi)) continue;
            if (ofCallees == null) ofCallees = fieldsModifiedByCallees(mi);
            if (ofCallees.contains(fieldInfo)) continue;
            boolean structural = !mlv.deepOnlyModified().contains(v);
            if (modifiedOnlyThroughAnalyzed(mi, fr, fieldInfo, structural)) continue;
            if (edgesFromCallsOnly(mi, structural ? fieldInfo : new DeepOnly(fieldInfo))) continue;
            seedWithOrigin(fieldInfo, mi, "stored in " + fr + " by a method it calls", structural);
        }
    }

    // the fields in the summaries of the other methods of the analysis that mi calls
    private Set<FieldInfo> fieldsModifiedByCallees(MethodInfo mi) {
        Set<FieldInfo> fields = new HashSet<>();
        mi.methodBody().visit(e -> {
            MethodInfo callee = e instanceof MethodCall mc ? mc.methodInfo()
                    : e instanceof ConstructorCall cc ? cc.constructor() : null;
            MethodLinkedVariables links = callee == null || callee == mi || !orderMethods.contains(callee) ? null
                    : callee.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS, MethodLinkedVariablesImpl.class);
            if (links != null) {
                for (Variable v : links.modified()) if (v instanceof FieldReference fr) fields.add(fr.fieldInfo());
            }
            return true;
        });
        return fields;
    }

    /*
     #224, gate NOVARIABLECAUSES (prepwork Util.VARIABLE_CAUSES). The link computer records, per modified variable,
     the methods whose verdicts made it so. When all of them are other methods of the analysis order, the field is
     modified only if one of them is: edges from their receivers and parameters (the causes do not say which of the
     two) instead of a seed. 'MutInstant m = lower.toMutable(); m.setZone(z)' in Limit.withZone marks this.lower
     for Chrono.withZone alone, and the loop Chrono.withZone -> Limit.lower -> Limit.withZone -> Chrono.withZone
     has no seed of its own (TestAbstractMethodLoopThroughCopy). The method itself among the causes, a callee
     outside the order, or no causes recorded: a seed, as before.
     */
    private boolean modifiedOnlyThroughAnalyzed(MethodInfo mi, FieldReference fr, FieldInfo fieldInfo,
                                                boolean structural) {
        if (Util.NO_VARIABLE_CAUSES) return false;
        Set<MethodInfo> causes = mi.analysis().getOrDefault(Util.VARIABLE_CAUSES,
                io.codelaser.maddi.modification.prepwork.VariableCauses.EMPTY).get(fr);
        if (causes == null || causes.isEmpty()) return false;
        for (MethodInfo c : causes) {
            if (c == mi || !orderMethods.contains(c)) return false;
        }
        Object to = structural ? fieldInfo : new DeepOnly(fieldInfo);
        for (MethodInfo c : causes) {
            addEdge(c, to);
            for (ParameterInfo pi : c.parameters()) addEdge(pi, to);
        }
        return true;
    }

    /*
     The entries of a summary that the walk does not re-derive, and so are seeds: a deep-only one because of a call on a
     call's result (deepOnlyRederivable), those of a body with an anonymous class (bodyIsOpaque), a captured local.
     Guava's 'values() { return inverse().keySet(); }' has 'this' for keySet(), which an earlier round had as
     modifying; 'axes.get(i).asList()' in an anonymous list has the captured 'axes'. As seeds they kept keySet() and
     asList() modifying, whose implementations come back to these methods. When nothing but calls can modify in the
     body, its entries stand or fall with those: edges, as edgesFromCallsOnly has for the statement-level marks. What
     the methods of an anonymous class modify, its creation has as modified: they count as called.
     Null: a seed. Gate NOSUMMARYCALLSONLY.
     */
    private static final boolean NO_SUMMARY_CALLS_ONLY = Gate.isSet("NOSUMMARYCALLSONLY");
    private final Map<MethodInfo, Set<MethodInfo>> callsAndCreations = new HashMap<>();

    /*
     'iterator().next()' modifies the iterator. It counted as a modification of the collection, also when iterator()
     makes a new iterator each time and next() only moves its position (guava's ImmutableCollection.asList). It counts
     when one of the methods and parameters that NewResult finds is modified: those that reach something that is not new.
     The same for what the methods of an anonymous class modify, at its creation. CodeLaser/maddi-mod#332. Gate
     NONEWRESULT.
     */
    private static final boolean NEW_RESULT = !Gate.isSet("NONEWRESULT");
    private final NewResult newResult = new NewResult(new NewResult.Pass() {
        @Override
        public boolean inOrder(MethodInfo method) {
            return method != null && orderMethods.contains(method);
        }

        @Override
        public Set<MethodInfo> dispatch(MethodInfo method) {
            Set<MethodInfo> all = new LinkedHashSet<>(implementationsOf(method));
            all.addAll(overridingInOrder(method));
            if (!Util.unionOverImplementations(method)) all.add(method);
            else if (MethodReferenceImplementation.any(method)) return null;
            all.removeIf(MethodInfo::isAbstract);
            return orderMethods.containsAll(all) ? all : null;
        }

        @Override
        public Set<MethodInfo> overriding(MethodInfo method) {
            return overridingInOrder(method);
        }

        @Override
        public boolean decidedElsewhere(MethodInfo callee, Expression receiver, MethodInfo in) {
            ReceiverDeciders deciders = receiverDeciders(callee, receiver, in);
            return deciders.modifies || !deciders.follow.isEmpty();
        }

        @Override
        public boolean cannotBeModified(ParameterizedType type) {
            return type != null && immutableForModification(type);
        }

        @Override
        public boolean followsReturnLink(Link link, MethodInfo outer) {
            return ShadowModificationPass.followsReturnLink(link, outer);
        }

        @Override
        public void modifiesObjectIn(MethodInfo called, FieldInfo staticField) {
            if (isFieldNode(staticField)) addEdge(called, staticField);
        }
    });

    /*
     'Item i = iterator().next(); i.touch()': the local's links do not lead to the collection. That iterator().next()
     itself counted as a modification of the collection hid it. Where NewResult takes that away, the collection is
     modified when both the local is and next() is modifying: never more than before.
     */
    private record PartOfNew(MethodInfo called, Object owner) {
    }

    /** one of the causes is modified, that NewResult found for calling 'called' */
    private record BeyondNew(Set<MethodInfo> called, Set<Object> causes) {
    }

    /** reached when 'by', and one of the methods called, are */
    private record BothModified(Object by, Set<?> called) {
    }

    private Object bothModified(Object by, Set<?> called) {
        BothModified both = new BothModified(by, called);
        successors.computeIfAbsent(by, _ -> new HashSet<>()).add(both);
        called.forEach(m -> successors.computeIfAbsent(m, _ -> new HashSet<>()).add(both));
        return both;
    }

    // a cause counts together with the called method only: never more than without the rule. Null: no causes
    private Object beyondNewNode(Set<Object> causes, Set<MethodInfo> called) {
        if (causes.isEmpty()) return null;
        BeyondNew beyond = new BeyondNew(called, causes);
        causes.forEach(c -> successors.computeIfAbsent(c, _ -> new HashSet<>()).add(beyond));
        return bothModified(beyond, called);
    }

    private static Set<MethodInfo> calledImplementations(MethodCall mc) {
        List<MethodInfo> cone = ReceiverLevel.coneImplementations(mc.methodInfo(), mc.object().parameterizedType());
        return cone == null ? Set.of(mc.methodInfo()) : Set.copyOf(cone);
    }

    private Set<Object> projectPartOfResult(MethodInfo mi, LocalVariable lv, VariableData vd) {
        Set<Object> out = new LinkedHashSet<>();
        for (Expression value : newResult.givenTo(mi, lv)) {
            if (!(unwrap(value) instanceof MethodCall mc) || beyondNew(mi, mc) == null) continue;
            for (Object owner : projectReceiverChain(mi, vd, mc.object(), mc.methodInfo())) {
                PartOfNew part = new PartOfNew(mc.methodInfo(), owner);
                addEdge(bothModified(part, calledImplementations(mc)), owner);
                out.add(part);
            }
        }
        return out;
    }

    // null: the call modifies its object as before
    private Set<Object> beyondNew(MethodInfo mi, MethodCall mc) {
        if (!NEW_RESULT || mc.methodInfo().isStatic() || !resultIsFollowed(mi, mc)
            || receiverDeciders(mc.methodInfo(), mc.object(), mi).modifies) return null;
        return newResult.causes(mi, mc.object(), mc.methodInfo());
    }

    /*
     'l.add(iterator().next()); l.get(0).touch()', 'new Box(iterator().next()).touchItem()': that these modify an element
     of the collection is not always seen, and that next() counted made up for it. So it goes on counting when the
     object handed out can be modified, unless what happens to it is followed: a call on it, or a field of it
     (projectReceiverChain), its return to the caller, or a local (projectPartOfResult) of which the same is true, or
     that is handed to a method that does not keep it.
     */
    private final Map<MethodInfo, Set<Expression>> followedResults = new HashMap<>();

    private boolean resultIsFollowed(MethodInfo mi, MethodCall mc) {
        ParameterizedType type = mc.parameterizedType();
        if (type == null || type.isVoid() || immutableForModification(type)
            || type.isTypeParameter() && type.arrays() == 0 && type.typeParameter().typeBounds().isEmpty()) return true;
        return followedResults.computeIfAbsent(mi, m -> {
            Set<Expression> followed = Collections.newSetFromMap(new IdentityHashMap<>());
            Map<Expression, String> toLocal = new IdentityHashMap<>();
            Set<String> lost = new HashSet<>();
            m.methodBody().visit(e -> {
                if (e instanceof MethodCall call) {
                    MethodLinkedVariables links = call.methodInfo().analysis().getOrNull(
                            MethodLinkedVariablesImpl.METHOD_LINKS, MethodLinkedVariablesImpl.class);
                    for (int i = 0; links != null && i < Math.min(links.ofParameters().size(),
                            call.parameterExpressions().size()); i++) {
                        Expression argument = unwrap(call.parameterExpressions().get(i));
                        if (argument instanceof VariableExpression && links.ofParameters().get(i).isEmpty()) {
                            followed.add(argument);
                        }
                    }
                }
                switch (e) {
                    case MethodCall call when call.object() != null -> followed.add(unwrap(call.object()));
                    case VariableExpression ve when ve.variable() instanceof FieldReference fr && fr.scope() != null ->
                            followed.add(unwrap(fr.scope()));
                    case Assignment a when a.variableTarget() instanceof LocalVariable lv -> {
                        followed.add(unwrap(a.target()));
                        toLocal.put(unwrap(a.value()), lv.fullyQualifiedName());
                    }
                    case BinaryOperator op -> {
                        followed.add(unwrap(op.lhs()));
                        followed.add(unwrap(op.rhs()));
                    }
                    case VariableExpression ve when ve.variable() instanceof LocalVariable lv -> {
                        if (!followed.contains(ve)) lost.add(lv.fullyQualifiedName());
                    }
                    case LocalVariableCreation lvc -> lvc.localVariableStream()
                            .filter(lv -> lv.assignmentExpression() != null)
                            .forEach(lv -> toLocal.put(unwrap(lv.assignmentExpression()), lv.fullyQualifiedName()));
                    case ReturnStatement rs when rs.expression() != null -> followed.add(unwrap(rs.expression()));
                    case ExpressionAsStatement st -> followed.add(unwrap(st.expression()));
                    default -> {
                    }
                }
                return true;
            });
            toLocal.forEach((value, local) -> {
                if (!lost.contains(local)) followed.add(value);
            });
            return followed;
        }).contains(mc);
    }

    /*
     The methods that mi calls on new objects only, and those of the anonymous classes it makes, with what must be
     modified for them to modify anything else.
     */
    private Map<MethodInfo, Set<Object>> beyondNew(MethodInfo mi) {
        if (!NEW_RESULT) return Map.of();
        Map<MethodInfo, Set<Object>> map = new LinkedHashMap<>();
        Set<MethodInfo> otherwise = new HashSet<>();
        mi.methodBody().visit(e -> {
            if (e instanceof ConstructorCall cc && cc.anonymousClass() != null) {
                for (MethodInfo own : cc.anonymousClass().methods()) {
                    Set<Object> causes = newResult.causesOfAnonymous(mi, cc, own);
                    if (causes != null) map.put(own, causes);
                }
            } else if (e instanceof MethodCall mc) {
                Set<Object> causes = beyondNew(mi, mc);
                if (causes == null) otherwise.add(mc.methodInfo());
                else map.computeIfAbsent(mc.methodInfo(), _ -> new LinkedHashSet<>()).addAll(causes);
            }
            return true;
        });
        otherwise.forEach(map::remove);
        return map;
    }

    private List<Object> behindCalls(MethodInfo mi) {
        if (NO_SUMMARY_CALLS_ONLY || mi.methodBody() == null || mi.methodBody().isEmpty()) return null;
        Set<MethodInfo> callees = callsAndCreations.computeIfAbsent(mi, m -> computeCallsOnly(m, true));
        if (callees.isEmpty()) return null; // or nothing in the analysis order is called: a seed too
        Map<MethodInfo, Set<Object>> beyondNew = beyondNew(mi);
        List<Object> from = new ArrayList<>();
        beyondNew.forEach((c, causes) -> {
            Object beyond = beyondNewNode(causes, Set.of(c));
            // a library method: let through by computeCallsOnly
            if (beyond != null && (callees.contains(c) || !orderMethods.contains(c))) from.add(beyond);
        });
        for (MethodInfo c : callees) {
            if (c == mi) continue;
            if (!beyondNew.containsKey(c) && !c.isConstructor()) from.add(c);
            from.addAll(c.parameters());
        }
        return from;
    }

    // gate: a method that modifies nothing but through its calls seeds its statement-level marks all the same
    private static final boolean NO_CALLS_ONLY = Gate.isSet("NOCALLSONLY");
    private final Map<MethodInfo, Set<MethodInfo>> callsOnly = new HashMap<>();

    /*
     A method among its own causes (modifiedOnlyThroughAnalyzed, markedBeyondTheWalk) need not modify anything itself:
     an argument marked by the callee's parameter is recorded as the caller's (MethodModification, notByVerdict). When
     nothing in its body can modify but the calls of methods in the analysis order, its marks stand or fall with those:
     edges, not a seed. LinkedLeaf.removeElement hands this.tail to mergeNodes, which hands it to a constructor, whose
     parameter goes into the field tail: with a seed, a mark of the first pass kept the three modified, and nothing
     modifies any of them.
     */
    private boolean edgesFromCallsOnly(MethodInfo mi, Object to) {
        if (NO_CALLS_ONLY) return false;
        Set<MethodInfo> callees = callsOnly.computeIfAbsent(mi, m -> computeCallsOnly(m, false));
        for (MethodInfo c : callees) {
            if (c == mi) continue;
            if (!c.isConstructor()) addEdge(c, to); // a constructor writes to the new object, not to one of mi's
            for (ParameterInfo pi : c.parameters()) addEdge(pi, to);
        }
        return !callees.isEmpty();
    }

    /*
     A function that the body hands on counts as called, as the methods of an anonymous class do: the target of a method
     reference, what the body of a lambda calls, the methods of a local class. Without it, guava's
     'transformEntries(fromMultimap.asMap(), this::transform)' kept its summary's entry of the first round as a seed, and
     with it every method that comes back to asMap(). Gate NOFUNCTIONCALLSONLY.
     */
    private static final boolean FUNCTION_CALLS_ONLY = !Gate.isSet("NOFUNCTIONCALLSONLY");

    /** The methods of the analysis order that the body calls; empty when something else in it may modify. */
    private Set<MethodInfo> computeCallsOnly(MethodInfo mi, boolean anonymousClasses) {
        if (!anonymousClasses && bodyIsOpaque(mi)) return Set.of();
        Set<MethodInfo> callees = new HashSet<>();
        boolean[] other = {false};
        mi.methodBody().visit(e -> {
            if (other[0]) return false;
            MethodInfo callee;
            if (e instanceof Assignment a) {
                other[0] = !(a.variableTarget() instanceof LocalVariable || a.variableTarget() instanceof ParameterInfo);
                return !other[0];
            } else if (FUNCTION_CALLS_ONLY && e instanceof Lambda) {
                return true; // its body is visited
            } else if (FUNCTION_CALLS_ONLY && e instanceof MethodReference mr) {
                callee = mr.methodInfo();
                ReceiverDeciders deciders = receiverDeciders(callee, mr.scope(), mi);
                if (deciders.modifies) other[0] = true;
                callees.addAll(deciders.follow);
                if (other[0]) return false;
            } else if (e instanceof MethodCall mc) {
                callee = mc.methodInfo();
                // a hint on the receiver's type, or an override below the callee, may say otherwise (#178, #312)
                ReceiverDeciders deciders = receiverDeciders(callee, mc.object(), mi);
                if (deciders.modifies) other[0] = true;
                callees.addAll(deciders.follow);
                if (other[0]) return false;
            } else if (e instanceof LocalTypeDeclaration ltd) {
                other[0] = !FUNCTION_CALLS_ONLY || !addOwnMethods(ltd.typeInfo(), callees);
                return false; // its methods have their own nodes
            } else if (e instanceof ConstructorCall cc) {
                if (cc.anonymousClass() != null && !addOwnMethods(cc.anonymousClass(), callees)) {
                    other[0] = true;
                    return false;
                }
                callee = cc.constructor();
                if (callee == null) return true; // a new array
            } else if (e instanceof ExplicitConstructorInvocation eci) {
                callee = eci.methodInfo();
            } else {
                other[0] = e instanceof Lambda || e instanceof MethodReference;
                return !other[0];
            }
            if (callee != null && orderMethods.contains(callee)) {
                callees.add(callee);
            } else {
                other[0] = callee == null || !callee.isConstructor() && callee.isModifying()
                                             && !(anonymousClasses && e instanceof MethodCall mc && beyondNew(mi, mc) != null)
                           || callee.parameters().stream().anyMatch(p -> p.isModified()
                                // a function handed to a library method may modify what it gets
                                || p.parameterizedType().isFunctionalInterface());
            }
            return !other[0];
        });
        return other[0] ? Set.of() : callees;
    }

    // false when it cannot be done: the fields' initializers run at the creation, and are not looked at
    private boolean addOwnMethods(TypeInfo typeInfo, Set<MethodInfo> callees) {
        List<MethodInfo> own = typeInfo.constructorAndMethodStream().toList();
        if (!orderMethods.containsAll(own) || typeInfo.fields().stream()
                .anyMatch(f -> f.initializer() != null && !f.initializer().isEmpty())) return false;
        callees.addAll(own);
        return true;
    }

    /** #25: is the structural twin of a modification property decided TRUE? Absent, it falls back to the deep one. */
    private static boolean twinTrue(PropertyValueMap analysis, Property twin) {
        Value.Bool s = analysis.getOrNull(twin, ValueImpl.BoolImpl.class);
        return s != null && s.isTrue();
    }

    private void seed(Object node, boolean structural) {
        if (seedInstead != null) {
            seedInstead.forEach(from -> addEdge(from, structural ? node : deepOnly(node)));
            return;
        }
        seeds.add(node);
        if (structural) structuralSeeds.add(node);
        else contentSeed(node);
    }

    /*
     CodeLaser/maddi-mod#310: a function that modifies something in the elements it is handed ('forEach(s ->
     l.add(toMap(s)))'). That it does is the verdict of its parameter, which may follow from this very call, when toMap is
     the method that makes it: a seed would keep itself alive. So an edge, from the function's parameter to the holder of
     the elements. The same for a function that modifies its argument structurally: 'flatMap(e -> e.typesReferenced(p))'
     in an implementation of typesReferenced (maddi's ModuleInfoImpl). Gate NOELEMENTFUNCTIONEDGE, for the latter.
     */
    private static final boolean NO_ELEMENT_FUNCTION_EDGE = Gate.isSet("NOELEMENTFUNCTIONEDGE");

    // the walk of mi re-derives what a lambda does to its parameter, unless its body hides something from the walk
    private boolean edgeForFunction(MethodModification.ElementFunction f) {
        return !NO_ELEMENT_FUNCTION_EDGE
               && (f.function() instanceof MethodReference || !bodyIsOpaque(f.method()));
    }

    private void elementsModified(MethodInfo mi, MethodCall mc, List<MethodModification.ElementFunction> functions,
                                  List<Written> elements, Object node) {
        String why = "elements handed to a modifying function by " + mc.methodInfo().fullyQualifiedName();
        if (functions.isEmpty()) seedWithOrigin(elementNode(elements, node), mi, why);
        for (MethodModification.ElementFunction f : functions) {
            Object to = f.deepOnly() ? deepOnly(node) : elementNode(elements, node);
            Object from = f.deepOnly() || edgeForFunction(f) ? functionArgument(f) : null;
            if (from == null) seedWithOrigin(to, mi, why);
            else addEdge(from, to);
        }
    }

    /** The node of what the function is handed; null when its verdict is not decided here (a library method). */
    private Object functionArgument(MethodModification.ElementFunction f) {
        MethodInfo target = f.method();
        int index = f.argumentIndex();
        if (f.function() instanceof MethodReference mr) {
            if (!orderMethods.contains(target)) return null;
            if (!target.isStatic() && !target.isConstructor() && mr.scope() instanceof TypeExpression) {
                if (index == 0) return target;
                index--;
            }
        }
        return index < target.parameters().size() ? target.parameters().get(index) : null;
    }

    // not null: what seed() finds follows from these nodes
    private List<Object> seedInstead;
    private final Map<MethodInfo, Map<MethodInfo, List<Object>>> deepFunctions = new HashMap<>();

    /** When the engine marked v in mi because of deeply modifying functions only: the nodes of what those are handed. */
    private List<Object> deepFunctionsBehind(MethodInfo mi, Variable v) {
        if (Util.NO_VARIABLE_CAUSES || mi.methodBody() == null) return null;
        Set<MethodInfo> causes = mi.analysis().getOrDefault(Util.VARIABLE_CAUSES,
                io.codelaser.maddi.modification.prepwork.VariableCauses.EMPTY).get(v);
        if (causes == null || causes.isEmpty()) return null;
        Map<MethodInfo, List<Object>> functions = deepFunctions.computeIfAbsent(mi, this::computeDeepFunctions);
        List<Object> out = new ArrayList<>();
        for (MethodInfo cause : causes) {
            List<Object> nodes = functions.get(cause);
            if (nodes == null || nodes.contains(null)) return null;
            out.addAll(nodes);
        }
        return out;
    }

    // what a lambda modifies apart from its own parameters is local to mi: 'schemas' in 's -> schemas.add(toMap(s))'
    private boolean modifiesNothingOfCaller(MethodInfo mi, VariableData vd, MethodInfo lambda) {
        MethodLinkedVariables mlv = lambda.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                MethodLinkedVariablesImpl.class);
        if (mlv == null || vd == null) return false;
        for (Variable v : mlv.modified()) {
            Variable primary = Util.primary(v);
            if (primary instanceof ReturnVariable || primary instanceof ParameterInfo pi && pi.methodInfo() == lambda) {
                continue;
            }
            if (!(primary instanceof LocalVariable) || !vd.isKnown(primary.fullyQualifiedName())
                || !project(mi, vd, primary).isEmpty()) return false;
        }
        return true;
    }

    private Map<MethodInfo, List<Object>> computeDeepFunctions(MethodInfo mi) {
        Map<MethodInfo, List<Object>> out = new HashMap<>();
        VariableData[] at = {null}; // of the statement the call is in, which knows the block's locals
        mi.methodBody().visit(e -> {
            if (e instanceof Statement statement && !(e instanceof Block)) at[0] = VariableDataImpl.of(statement);
            if (e instanceof MethodCall mc) {
                for (List<MethodModification.ElementFunction> list : List.of(MethodModification.elementFunctions(mc),
                        MethodModification.lazyStageElementFunctions(mc), MethodModification.staticElementFunctions(mc))) {
                    for (MethodModification.ElementFunction f : list) {
                        if (f.deepOnly()) out.computeIfAbsent(f.method(), _ -> new ArrayList<>()).add(functionArgument(f));
                    }
                }
                // the engine's mark may be older than the verdict it rests on: a round of this pass has found that toMap
                // modifies nothing, so the lambda is no longer among the functions above, and the mark is still there
                for (Expression argument : mc.parameterExpressions()) {
                    if (argument instanceof Lambda lambda && modifiesNothingOfCaller(mi, at[0], lambda.methodInfo())) {
                        out.computeIfAbsent(lambda.methodInfo(), m -> new ArrayList<>(m.parameters()));
                    }
                }
            }
            return true;
        });
        return out;
    }

    /** A seed without a statement: from a summary, or the method as a whole. */
    private void seedSite(Object node, MethodInfo mi, String why) {
        if (recordSites) seedSites.putIfAbsent(node, new Site(mi, null, why));
    }

    /** engine mirror (FieldAnalyzerImpl.computeUnmodified): a hidden-content field is never modified, so it is no
     *  node -- a node would carry one instance's modification to every value ever stored in the field */
    private static boolean isFieldNode(FieldInfo fieldInfo) {
        return !Util.isHiddenContentFieldDeclaration(fieldInfo);
    }

    private void seedWithOrigin(Object node, MethodInfo mi, String why) {
        seedWithOrigin(node, mi, why, true);
    }

    /** @param structural the modification is of the node's object itself (#25); false: of its hidden content only */
    private void seedWithOrigin(Object node, MethodInfo mi, String why, boolean structural) {
        if (node instanceof DeepOnly(Object inner)) {
            seedWithOrigin(inner, mi, why, false);
            return;
        }
        FieldIn fieldIn = fieldIn(mi, node);
        if (fieldIn != null) seedWithOrigin(fieldIn, mi, why, structural);
        if (seeds.add(node)) seedOrigin.put(node, mi.fullyQualifiedName() + " " + why);
        if (structural) structuralSeeds.add(node);
        else contentSeed(node);
        if (recordSites) {
            seedSites.putIfAbsent(node, currentSite != null ? new Site(currentSiteMethod, currentSite, why)
                    : new Site(mi, null, why));
        }
    }

    /**
     * P3 opacity: the primitive walk sees plain statements and lambda bodies, but not the deferred
     * or displaced modification channels — method references, anonymous classes, local type
     * declarations. A body containing one keeps full summary seeding (the E7 eager creation-site
     * attributions live in those summaries and only there).
     */
    private boolean bodyIsOpaque(MethodInfo mi) {
        Block body = mi.methodBody();
        if (body == null || body.isEmpty()) return false;
        boolean[] opaque = {false};
        body.visit(e -> {
            if (opaque[0]) return false;
            // only a BOUND method reference (this::m, local::m, field::m) captures a receiver whose
            // deferred modification the walk cannot see; an unbound/static one (Type::m) does not
            if (e instanceof MethodReference mr && !(mr.scope() instanceof TypeExpression)
                || e instanceof ConstructorCall cc && cc.anonymousClass() != null
                || e instanceof LocalTypeDeclaration) {
                opaque[0] = true;
                return false;
            }
            return true;
        });
        return opaque[0];
    }

    // gate: an abstract re-declaration without implementations counts in the union of the method it overrides, as before
    private static final boolean NO_OPEN_REDECLARATION = Gate.isSet("NOOPENREDECLARATION");

    /*
     CodeLaser/maddi-mod#313: 'mi' is an abstract re-declaration that no class implements, modifying only because the
     world is open (#168). It says nothing about the method it overrides, where the known implementations decide; if
     there are any: with none, the overridden method is as open as 'mi' is. Bart, 2026-12-26. Gate NOOPENREDECLARATION
     */
    private boolean leavesUnionAlone(MethodInfo mi, MethodInfo overridden) {
        return !NO_OPEN_REDECLARATION && implLessModified && mi.isAbstract() && !implLessExempt(mi)
               && !implemented(mi, new HashSet<>()) && implemented(overridden, new HashSet<>());
    }

    // some implementation has a body, or is a function (a method reference): not only abstract re-declarations
    private boolean implemented(MethodInfo mi, Set<MethodInfo> seen) {
        return seen.add(mi) && (MethodReferenceImplementation.any(mi) || implementationsOf(mi).stream()
                .anyMatch(impl -> !impl.isAbstract() || implemented(impl, seen)));
    }

    private static final String MODIFIED_FQN = "io.codelaser.maddi.annotation.Modified";

    /*
     CodeLaser/maddi-mod#168, the book's §030: an abstract method without an implementation is modifying, unless no
     implementation can be added. That is the case in a closed world, and for a type nothing outside its compilation
     unit can implement (effectively private, or declared in a method body). A package-private type is open (anyone
     can add a class to a package). Annotation members and the Object query re-declarations are decided
     non-modifying elsewhere.
     */
    private boolean implLessExempt(MethodInfo mi) {
        if (closedWorld) return true;
        TypeInfo type = mi.typeInfo();
        // a sealed hierarchy without a non-sealed member: every subtype is known, and none implements the method
        if (type.isAnnotation() || closedHierarchy(type)
            || io.codelaser.maddi.modification.analyzer.impl.AbstractMethodAnalyzerImpl.isObjectQueryRedeclaration(mi)) {
            return true;
        }
        for (TypeInfo t = type; t != null; t = t.enclosingType()) {
            if (t.enclosingMethod() != null) return true;
        }
        var access = type.effectiveAccess();
        return access != null && access.isPrivate();
    }

    // #168: sealed all the way down (no permitted subtype is non-sealed, or extensible); an implicit permits clause
    // that the inspector leaves empty counts as open
    private static boolean closedHierarchy(TypeInfo type) {
        if (!type.isSealed() || type.permittedWhenSealed().isEmpty()) return false;
        for (TypeInfo p : type.permittedWhenSealed()) {
            if (p.isSealed() ? !closedHierarchy(p) : p.isExtensible()) return false;
        }
        return true;
    }

    // #168: any maddi annotation on the element counts as an authored contract
    private static boolean authored(List<AnnotationExpression> annotations) {
        return annotations.stream().anyMatch(ae -> ae.typeInfo() != null
                                                   && ae.typeInfo().fullyQualifiedName().startsWith("io.codelaser.maddi.annotation."));
    }

    private static boolean explicitlyContractedModified(MethodInfo mi) {
        return mi.annotations().stream().anyMatch(ShadowModificationPass::isModifiedAnnotation)
               || mi.parameters().stream().anyMatch(pi ->
                pi.annotations().stream().anyMatch(ShadowModificationPass::isModifiedAnnotation));
    }

    private static boolean isModifiedAnnotation(AnnotationExpression ae) {
        return ae.typeInfo() != null && MODIFIED_FQN.equals(ae.typeInfo().fullyQualifiedName());
    }

    /**
     * CodeLaser/maddi#202, on by default (NODEEPWALK=1 restores #59's seeding): a walkable body's deep-only entries are
     * left to the walk, as its structural ones, unless {@link #chainedModifiableReceiver} says the walk cannot see one
     * of them. Neutral on langchain4j (FPDUMP byte-identical) and the dogfood ratchet; one reverse divergence more on
     * the clone bench, a read-only method (TestShadowCloneBench).
     * Seeding them keeps the fixpoint's recursion pessimism: fernflower's GenericType.appendTypeArguments hands an
     * element of 'this.arguments' to ExprProcessor.getCastTypeName, which recurses back into it, and the imported
     * entry kept the whole cycle deep-modifying.
     */
    public static volatile boolean DEEP_WALK = System.getenv("NODEEPWALK") == null;

    private final Map<MethodInfo, Set<Object>> chainedRootsCache = new HashMap<>();

    /*
     CodeLaser/maddi-mod#127: is the deep-only summary entry 'v' of 'mi' left to the walk? A chained modifiable receiver
     only threatens the entries rooted where that chain is rooted: jenkins' UpstreamCause.print(listener, depth) has
     'listener.getLogger().println(...)', and that kept the deep-only 'this.upstreamCauses' as a seed -- an entry the
     summary holds only through the fixpoint's verdict on 'cause.print(listener)' (pessimistic: UserIdCause.getUserName),
     which made the whole print cycle modifying. NOPERROOTCHAIN=1 restores the method-wide rule.
     */
    private boolean deepOnlyRederivable(MethodInfo mi, Variable v) {
        if (!DEEP_WALK) return false;
        Set<Object> roots = chainedRootsCache.computeIfAbsent(mi, this::chainedModifiableReceiverRoots);
        if (roots.isEmpty()) return true;
        if (NO_PER_ROOT_CHAIN || roots.contains(ANY_ROOT)) return false;
        Object root = variableRoot(v);
        return root != null && !roots.contains(root);
    }

    static final boolean NO_PER_ROOT_CHAIN = System.getenv("NOPERROOTCHAIN") != null;
    private static final Object ANY_ROOT = new Object();
    private static final Object THIS_ROOT = new Object();

    // the root of a summary entry: THIS_ROOT for this and this-scoped fields, the parameter itself; null = unknown
    private static Object variableRoot(Variable v) {
        return switch (v) {
            case This _ -> THIS_ROOT;
            case FieldReference fr when fr.scopeIsRecursivelyThis() -> THIS_ROOT;
            case FieldReference fr when fr.scopeVariable() != null && !fr.isStatic() -> variableRoot(fr.scopeVariable());
            case ParameterInfo pi -> pi;
            case DependentVariable dv when dv.arrayVariable() != null -> variableRoot(dv.arrayVariable());
            default -> null;
        };
    }

    /*
     A call whose receiver is another call's result ('getClass(n).getPool()', 'first().getPool()'), of a type whose
     object can be modified: the element the inner call hands out reaches its container in the fixpoint's summary only,
     not through the walk's element links (TestModificationOfElementFromGetter). A cast or parentheses around the inner
     call do not change that.
     */
    private Set<Object> chainedModifiableReceiverRoots(MethodInfo mi) {
        Block body = mi.methodBody();
        if (body == null || body.isEmpty()) return Set.of();
        Set<Object> roots = new HashSet<>();
        Set<Variable> assigned = new HashSet<>();
        body.visit(e -> {
            if (e instanceof Assignment a && a.variableTarget() != null) assigned.add(a.variableTarget());
            return true;
        });
        body.visit(e -> {
            if (roots.contains(ANY_ROOT)) return false;
            if (e instanceof MethodCall mc && mc.object() != null) {
                Expression o = unwrap(mc.object());
                if (o instanceof MethodCall inner && !immutableForModification(inner.parameterizedType())) {
                    roots.add(expressionRoot(inner, assigned));
                }
            }
            return true;
        });
        return roots;
    }

    private static Expression unwrap(Expression e) {
        Expression o = e;
        while (true) {
            if (o instanceof EnclosedExpression ee) o = ee.inner();
            else if (o instanceof Cast c) o = c.expression();
            else return o;
        }
    }

    // where a call chain starts: THIS_ROOT, a parameter the body never assigns, or ANY_ROOT (locals, statics, ...)
    private static Object expressionRoot(Expression e, Set<Variable> assigned) {
        Expression o = unwrap(e);
        if (o instanceof MethodCall mc) {
            if (mc.object() == null) return mc.methodInfo() != null && mc.methodInfo().isStatic() ? ANY_ROOT : THIS_ROOT;
            if (mc.object() instanceof TypeExpression) return ANY_ROOT;
            return expressionRoot(mc.object(), assigned);
        }
        if (o instanceof VariableExpression ve) {
            Variable v = ve.variable();
            if (v instanceof LocalVariable) return ANY_ROOT;
            Object r = variableRoot(v);
            return r == null || r instanceof ParameterInfo pi && assigned.contains(pi) ? ANY_ROOT : r;
        }
        return ANY_ROOT;
    }

    // a method of a local or anonymous class, or a lambda, that modifies a parameter it captured is modifying, as it is
    // for a captured local; NOCAPTUREDPARAMETER=1 restores the previous reading
    private static final boolean CAPTURED_PARAMETER = !Gate.isSet("NOCAPTUREDPARAMETER");

    /**
     * CodeLaser/maddi-mod#324. Not for a parameter that ignores modifications: by annotation, or by the book's
     * convention for a parameter of function type that is not annotated {@code @Modified} (080, function-types).
     * Applying the function one was given is not a modification of the object that holds it. The parameter itself
     * keeps its computed verdict (#160).
     */
    private static boolean capturedParameterCounts(MethodInfo mi, ParameterInfo pi) {
        return CAPTURED_PARAMETER && declaredIn(mi, pi.methodInfo())
               && !pi.isIgnoreModifications()
               && !functionParameter(pi);
    }

    /** @param structural the summary's modification of {@code v} is structural (#25), not of its hidden content only */
    private void seedVariable(MethodInfo mi, Variable v, boolean skipReceiverRooted, boolean structural) {
        // #59: a deep-only entry is an element's modification ('products.get(k).put(...)': 'p ∈ this.products'). The
        // walk follows the plain element links (project), not every channel there is: it stays a seed, deep-only, and
        // so cannot touch the structural twin, which the walk re-derives
        if (!structural && !deepOnlyRederivable(mi, v)) skipReceiverRooted = false;
        switch (v) {
            case This thisVar -> {
                // P3: receiver-rooted summary entry of a walkable body — re-derived via primitives + E2
                if (!skipReceiverRooted && mi.typeInfo().isEqualToOrInnerClassOf(thisVar.typeInfo())) {
                    seed(mi, structural);
                }
            }
            case FieldReference fr -> {
                if (!(skipReceiverRooted && fr.scopeIsRecursivelyThis())) seedFieldReference(mi, fr, structural);
            }
            case ParameterInfo pi -> {
                // a parameter of the enclosing method is captured, as a local of it is (below): the object holds it
                if (capturedParameterCounts(mi, pi)) seed(mi, structural);
                // own parameter of a walkable body: re-derived via E1/boundary seeds/assignment walk;
                // ANOTHER method's parameter is cross-method local evidence with no other channel
                if (skipReceiverRooted && pi.methodInfo().equals(mi)) return;
                // ... or a parameter of an in-order abstract whose union the E6 edges re-derive: the summary of a call
                // to it carries its parameter untranslated (MethodModification's propagated set), and with it the
                // fixpoint's undecided-implementation pessimism -- an implementation delegating to the abstract
                // kept both modified (#24 R3, TestDelegatingImplementation)
                if (e6Rederivable(pi.methodInfo())) return;
                // ... or a parameter of an in-order method whose body the walk re-derives, as its own summary's entry
                // is skipped above: the caller's entry is the fixpoint's verdict, imported. It also charges the
                // callee with what the CALLER does to its argument after the call: guava's AvlNode.deleteMe,
                // 'newTop.right = right.removeMin(newTop)', kept removeMin's node modified (#55)
                if (walkable(pi.methodInfo())) return;
                seed(pi, structural);
            }
            case DependentVariable dv when dv.arrayVariable() == null -> {
                // an element of an array that is an expression, not a variable ('values()[0] = 0'): no node to seed.
                // Keep this method's fixpoint values rather than fail the whole pass (CodeLaser/maddi-mod#55)
                LOGGER.warn("modreach: {} modifies an element of array expression {}; frontier incomplete", mi,
                        dv.arrayExpression());
                taintUnprojected(mi, "modifies an element of array expression " + dv.arrayExpression());
            }
            case DependentVariable dv -> seedVariable(mi, dv.arrayVariable(), skipReceiverRooted, structural); // a[i] modified => a modified
            case LocalVariable lv -> {
                // a method's own locals never appear in the mlv summary; a genuine LocalVariable here
                // is a closure-captured variable of an enclosing method, and copyModificationsIntoMethod
                // counts inClosure modification as receiver modification (methodModified = true).
                // The $_fi/$_ce markers are LocalVariables too but deliberately cross the boundary
                // WITHOUT implying receiver modification — skip them (LinkVariable).
                if (!(lv instanceof LinkVariable) && !(lv instanceof ObjectCreationVariable)) {
                    seed(mi, structural);
                }
            }
            default -> {
                // markers, intermediates: no nodes
            }
        }
    }

    private final Map<MethodInfo, Boolean> walkableCache = new HashMap<>();

    /** an in-order method with a body that is neither a union over implementations nor opaque to the walk */
    private boolean walkable(MethodInfo method) {
        return walkableCache.computeIfAbsent(method, m -> orderMethods.contains(m)
                && m.methodBody() != null && !m.methodBody().isEmpty()
                && !Util.unionOverImplementations(m)
                && !bodyIsOpaque(m));
    }

    /**
     * A source method of a type this analysis leaves out: an incremental run analyses the verdict closure of an edit
     * only (refactor-base's ModificationAnalysisResource), and the types outside it keep the verdicts the previous
     * run's pass wrote. Those verdicts are the reachability of the method's nodes in that run, so they seed the
     * boundary (seedBoundaryCallee) as a jar's contracts do. Where a rule is keyed on the cold run's walk having had
     * the method's body, the method counts as analysed: R2's outer callee (computeReceiverChain). A lambda's or an
     * anonymous class's method is outside the order but not outside its primary type: not carried.
     */
    private boolean carried(MethodInfo method) {
        if (orderMethods.contains(method) || orderPrimaryTypes.contains(method.typeInfo().primaryType())) return false;
        SourceSet sourceSet = method.typeInfo().primaryType().compilationUnit().sourceSet();
        return sourceSet != null && !sourceSet.externalLibrary();
    }

    /** an in-order abstract with implementations, all in order and overriding it: its union is the E6 edges' */
    private boolean e6Rederivable(MethodInfo method) {
        if (!orderMethods.contains(method)
            || !Util.unionOverImplementations(method)
            || explicitlyContractedModified(method)) return false;
        Set<MethodInfo> impls = implementationsOf(method);
        if (impls.isEmpty()) return false;
        // #282: a method reference is no override, no E6 edge carries it
        if (MethodReferenceImplementation.any(method)) return false;
        for (MethodInfo impl : impls) {
            if (beyondE6(method, impl)) return false;
        }
        return true;
    }

    /*
     The field node a write in mi through fr implicates: none through a disclaimed (@IgnoreModifications) face, and none
     from a method nothing calls (CodeLaser/maddi-mod#83: its writes are no modifications, as FieldAnalyzerImpl and
     seedStatementLevelFieldModifications read them)
     */
    private boolean fieldNode(MethodInfo mi, FieldReference fr) {
        return !fr.isIgnoreModifications() && !ignoredFunctionField(fr) && isFieldNode(fr.fieldInfo())
               && !neverCalled(fr.fieldInfo().owner(), mi);
    }

    // engine mirror of Util.modifiedVariableAndScopes: below a disclaimed field, nothing above it is implicated
    private static boolean belowDisclaimer(Variable v) {
        return !Util.NO_DISCLAIMED_SCOPES
               && Util.variableAndScopes(v).anyMatch(w -> w.isIgnoreModifications() || ignoredFunctionField(w));
    }

    /*
     CodeLaser/maddi-mod#141, gate NOFUNCTIONFIELDIGNORED: as a parameter of function type does (#160), a final field of
     function type ignores modifications, unless it is annotated @Modified: 'add.apply(container, elem)' does not modify
     the object that holds add. What the function does to its argument is not ignored. Nor is what a function does that
     the type itself puts in the field, 'final Runnable inc = () -> n++': nobody else would see that inc.run() modifies
     n's owner (functionsOfField).
     */
    private static final boolean FUNCTION_FIELD_IGNORED = !Gate.isSet("NOFUNCTIONFIELDIGNORED");

    private static boolean ignoredFunctionField(Variable v) {
        return FUNCTION_FIELD_IGNORED && v instanceof FieldReference fr && ignoredFunctionField(fr.fieldInfo());
    }

    private static boolean ignoredFunctionField(FieldInfo field) {
        return FUNCTION_FIELD_IGNORED && field.isFinal() && FunctionTypes.isLibraryFunctionType(field.type())
               && field.annotations().stream().noneMatch(ShadowModificationPass::isModifiedAnnotation);
    }

    private final Map<FieldInfo, Set<MethodInfo>> functionsOfField = new HashMap<>();

    /** the methods that run for the functions its own type gives the final field, in the initializer or a constructor */
    private Set<MethodInfo> functionsOfField(FieldInfo field) {
        return functionsOfField.computeIfAbsent(field, f -> {
            List<Expression> values = new ArrayList<>();
            if (f.initializer() != null && !f.initializer().isEmpty()) values.add(f.initializer());
            for (MethodInfo constructor : f.owner().constructors()) {
                if (constructor.methodBody() == null) continue;
                constructor.methodBody().visit((Element e) -> {
                    if (e instanceof Assignment a && a.variableTarget() instanceof FieldReference fr
                        && fr.fieldInfo() == f) values.add(a.value());
                    return true;
                });
            }
            MethodInfo sam = f.type().typeInfo().singleAbstractMethod();
            Set<MethodInfo> out = new LinkedHashSet<>();
            values.forEach(value -> value.visit((Element e) -> {
                switch (e) {
                    case Lambda lambda -> {
                        out.add(lambda.methodInfo());
                        return false;
                    }
                    case MethodReference mr -> out.add(mr.methodInfo());
                    case ConstructorCall cc when cc.anonymousClass() != null -> {
                        cc.anonymousClass().methods().stream().filter(m -> sam != null && m.name().equals(sam.name()))
                                .forEach(out::add);
                        return false;
                    }
                    default -> {
                    }
                }
                return true;
            }));
            return out;
        });
    }

    /** 'inc.run()' on an ignored field: inc and its holder are modified when a function of its own type's is */
    private void callOnFunctionField(MethodInfo mi, VariableData vd, Expression object) {
        if (!FUNCTION_FIELD_IGNORED || !(unwrap(object) instanceof VariableExpression ve)
            || !(ve.variable() instanceof FieldReference fr) || !ignoredFunctionField(fr.fieldInfo())) return;
        Set<MethodInfo> functions = functionsOfField(fr.fieldInfo());
        if (functions.isEmpty()) return;
        Set<Object> nodes = new LinkedHashSet<>();
        nodes.add(fr.fieldInfo()); // the book's §070, ApplyLocalFunctions
        if (fr.scopeIsRecursivelyThis()) nodes.add(mi);
        if (fr.scopeVariable() != null) nodes.addAll(project(mi, vd, fr.scopeVariable()));
        for (MethodInfo function : functions) nodes.forEach(node -> addEdge(function, node));
    }

    private void seedFieldReference(MethodInfo mi, FieldReference fr, boolean structural) {
        // mirror MethodModification's Util.variableAndScopes(...).filter(!isIgnoreModifications):
        // modification through a disclaimed face never implicates the field node itself
        if (fieldNode(mi, fr) && !objectFieldSeedCut(fr)) seed(fr.fieldInfo(), structural);
        if (belowDisclaimer(fr)) return;
        if (fr.scopeIsRecursivelyThis()) seed(mi, structural);
        // E5: modification of a component this.m.i implicates the containing field this.m (its accessible content:
        // the same kind, #25)
        if (fr.scopeVariable() instanceof FieldReference outer) seedFieldReference(mi, outer, structural);
    }

    private static final boolean NO_SUPER_ARGUMENTS = System.getenv("NOSUPERARGUMENTS") != null;

    // #232, engine mirror (IdentityGuards): the identity guards of the if-statements whose sub-block is being walked
    private final List<IdentityGuards.Guard> activeIdentityGuards = new ArrayList<>();

    private void handleBlock(MethodInfo mi, Block block) {
        for (Statement statement : block.statements()) {
            Set<Block> subBlocks = Collections.newSetFromMap(new IdentityHashMap<>());
            statement.subBlockStream().forEach(sb -> {
                subBlocks.add(sb);
                List<IdentityGuards.Guard> guards = statement instanceof IfElseStatement ie
                        ? IdentityGuards.of(ie, sb) : List.of();
                activeIdentityGuards.addAll(guards);
                try {
                    handleBlock(mi, sb);
                } finally {
                    activeIdentityGuards.subList(activeIdentityGuards.size() - guards.size(),
                            activeIdentityGuards.size()).clear();
                }
            });
            VariableData vd = VariableDataImpl.of(statement);
            if (vd == null) continue; // synthetic, e.g. implicit super()
            if (!NO_SUPER_ARGUMENTS && statement instanceof ExplicitConstructorInvocation eci && !eci.isSynthetic()
                && eci.methodInfo() != null) {
                // 'super(r)' and 'this(r)' call the invoked constructor on this object, as a 'new' calls it on a fresh
                // one: what it does to its parameters reaches the arguments. Without it, a constructor that only
                // passed its argument on read unmodified (jetty HashSessionManager.HashedSession(request), whose
                // superclass constructor sets an attribute on the request; TestSuperConstructorArgumentModified).
                // The argument links are the engine's, written onto the statement under their own key
                // (LinkComputerImpl.LINKED_VARIABLES_SUPER_ARGUMENTS, asCallOnThis).
                // Gate NOSUPERARGUMENTS.
                currentSite = eci;
                currentSiteMethod = mi;
                seedBoundaryCalleeParameters(mi, eci.methodInfo());
                constructorInvocation = !NO_WHILE_CONSTRUCTING;
                try {
                    handleCallSite(mi, vd, eci.methodInfo(), eci.analysis(),
                            LinkComputerImpl.LINKED_VARIABLES_SUPER_ARGUMENTS, eci.parameterExpressions(), null, null);
                } finally {
                    constructorInvocation = false;
                }
            }
            statement.visit(e -> {
                if (e instanceof Lambda lambda) {
                    // P3: lambda bodies are part of the walkable surface (this/captured state inside a
                    // lambda is the enclosing method's — the engine attributes it there eagerly, E7)
                    if (lambda.methodBody() != null) handleBlock(mi, lambda.methodBody());
                    return false;
                }
                if (e instanceof Block b) {
                    // a sub-block's statements are handled above, with their own vd; a block inside an expression
                    // (a switch expression's 'case -> { ... yield }' arm) is walked here, as a lambda's body is
                    // (CodeLaser/maddi-mod#63)
                    if (!subBlocks.contains(b)) handleBlock(mi, b);
                    return false;
                }
                if (e instanceof Assignment || e instanceof MethodCall || e instanceof ConstructorCall) {
                    currentSite = e;
                    currentSiteMethod = mi;
                }
                if (e instanceof Assignment a && a.variableTarget() != null) {
                    if (!NO_BEFORE_REASSIGNMENT) markReplaced(a);
                    seedAssignmentTarget(mi, vd, a.variableTarget());
                    // engine mirror (ExpressionVisitor.assignment): 'x = v' to a ref local writes what it aliases
                    if (a.variableTarget() instanceof LocalVariable lv
                        && lv.passing() == ParameterInfo.Passing.REF) {
                        for (Variable location : ByReference.RefLocals.of(mi.methodBody()).locations(a)) {
                            seedAssignmentTarget(mi, vd, location);
                        }
                    }
                }
                if (e instanceof MethodCall || e instanceof ConstructorCall) {
                    // engine mirror (ExpressionVisitor.assignedByReference): the callee may assign the argument
                    for (Variable v : ByReference.assignedArguments((Expression) e)) seedAssignmentTarget(mi, vd, v);
                }
                if (e instanceof MethodCall mc) {
                    // mirror of MethodModification.go's receiverDisclaimed guard: when the receiver carries
                    // @IgnoreModifications the author has declared that none of this call's effects are theirs,
                    // ARGUMENTS included. The two implementations must agree or TestShadowCloneBench's pinned
                    // divergence counts move — measured 2026-09-22: gating only the engine took
                    // unmodifiedParameter 812 -> 814, gating the whole of seedBoundaryCallee here took it to
                    // 811. Only the PARAMETER seeding is the mirror of the engine's gated site: the callee seed
                    // just above corresponds to the engine's RECEIVER site, which is not gated there — it has
                    // its own per-variable `!v.isIgnoreModifications()` filter, so a partly-disclaimed receiver
                    // chain still implicates its undisclaimed scopes.
                    boolean disclaimed = receiverDisclaimed(mc.object());
                    seedBoundaryCallee(mi, mc.methodInfo(), disclaimed);
                    // ... and no E1 ARGUMENT edges either. Not seeding the callee's parameter from THIS site is
                    // not enough: the seed lives on the SHARED callee node (java.util.function.Function.apply's
                    // arg0), so an undisclaimed call anywhere else seeds it and the E1 edge from here teleports
                    // it onto our argument. That is the same "teleport" the E6 out-of-order guard above exists
                    // to prevent. Caught in 3s by the MODREACH variant of
                    // TestIgnoreModificationsOnFunctionalParameter, which is why that fast twin exists.
                    ParameterizedType receiverType =
                            mc.object() == null ? null : mc.object().parameterizedType();
                    if (!disclaimed) {
                        handleCallSite(mi, vd, mc.methodInfo(), mc.analysis(), mc.parameterExpressions(), receiverType,
                                mc.object() instanceof VariableExpression rve ? rve.variable() : null);
                        calledOnArguments(mi, vd, mc.methodInfo(), mc.parameterExpressions());
                    }
                    // engine mirror (MethodModification.handsElementsToModifyingFunction, CodeLaser/maddi-mod#99): a
                    // library callee hands the receiver's elements to a lambda that modifies its argument
                    // ('hs.forEach(h -> h.touch())'): the receiver's hidden content is modified, deep-only
                    if (!disclaimed && mc.object() != null && !MethodModification.NO_ELEMENT_FUNCTION
                        && MethodModification.handsElementsToModifyingFunction(mc)) {
                        // deep-only, unless an element may be the node's accessible content (#130, and #159's holder's
                        // view: 'this.lvs.forEach(lv -> lv.sig = s)' writes an LV, accessible content of the type
                        // that declared 'List<LV> lvs'), as the loop form's projection judges it. Gate
                        // NOELEMENTFUNCTIONREACH.
                        List<Written> elements = NO_ELEMENT_FUNCTION_REACH ? List.of()
                                : handedElements(mc.object().parameterizedType());
                        List<MethodModification.ElementFunction> functions = MethodModification.elementFunctions(mc);
                        for (Object node : projectReceiverChain(mi, vd, mc.object(), null)) {
                            elementsModified(mi, mc, functions, elements, node);
                        }
                        // ... and the variables those elements come from (#138: 'extract(parts).forEach(p -> p.bump())',
                        // a fresh list of parts' elements)
                        if (!NO_ELEMENT_SOURCES) {
                            for (Object node : elementSources(mi, vd, mc.object(), 0)) {
                                elementsModified(mi, mc, functions, elements, node);
                            }
                        }
                    }
                    // ... and a static library callee's, a Kotlin extension function: 'parts.filter { it.bump() > 1 }',
                    // whose first argument holds the elements (CodeLaser/maddi-mod#304)
                    if (!disclaimed && !MethodModification.NO_ELEMENT_FUNCTION) {
                        List<MethodModification.ElementFunction> functions = MethodModification.staticElementFunctions(mc);
                        for (int i : MethodModification.argumentsWithModifiedElements(mc)) {
                            Expression container = mc.parameterExpressions().get(i);
                            List<MethodModification.ElementFunction> ofContainer = functions.stream()
                                    .filter(f -> f.container() == container).toList();
                            if (receiverDisclaimed(container)) continue;
                            List<Written> elements = NO_ELEMENT_FUNCTION_REACH ? List.of()
                                    : handedElements(container.parameterizedType());
                            Set<Object> nodes = new LinkedHashSet<>(projectReceiverChain(mi, vd, container, null));
                            if (!NO_ELEMENT_SOURCES) nodes.addAll(elementSources(mi, vd, container, 0));
                            for (Object node : nodes) elementsModified(mi, mc, ofContainer, elements, node);
                        }
                    }
                    // ... and a lazy stream stage's ('helpers.stream().filter(h -> ..)', CodeLaser/maddi-mod#115)
                    if (!disclaimed && mc.object() != null
                        && !MethodModification.lazyStageElementFunctions(mc).isEmpty()) {
                        List<MethodModification.ElementFunction> functions =
                                MethodModification.lazyStageElementFunctions(mc);
                        List<Written> elements = NO_ELEMENT_FUNCTION_REACH ? List.of()
                                : handedElements(mc.object().parameterizedType());
                        for (Object node : elementSources(mi, vd, mc.object(), 0)) {
                            elementsModified(mi, mc, functions, elements, node);
                        }
                    }
                    // E2: callee receiver -> caller-side receiver nodes (chained receivers resolved
                    // through the inner callee's return-value summary, P2.2a). Mirror of the engine's cone
                    // rule (ReceiverLevel): an abstract callee's node aggregates EVERY implementation through
                    // E6, so a receiver whose static type bounds the dispatch is wired to the cone's
                    // implementations instead
                    List<MethodInfo> cone = ReceiverLevel.coneImplementations(mc.methodInfo(), receiverType);
                    // engine mirror (MethodModification's receiver rule, and seedBoundaryCallee's): an
                    // @IgnoreModifications or @Finalizer callee never implicates its receiver
                    boolean receiverExempt = mc.methodInfo().isIgnoreModification() || mc.methodInfo().isFinalizer();
                    // engine mirror (MethodModification, CodeLaser/maddi-mod#178): a hint on the receiver's type says
                    // this method, which the type only inherits, modifies it; the callee's own node says not
                    ReceiverDeciders deciders = receiverExempt ? ReceiverDeciders.NONE
                            : receiverDeciders(mc.methodInfo(), mc.object(), mi);
                    if (unwrap(mc.object()) instanceof ConstructorCall created) calledOnNewObject.add(created);
                    // #332: 'iterator().next()' only modifies the new iterator, unless one of these is modified
                    Set<Object> beyondNew = receiverExempt ? null : beyondNew(mi, mc);
                    Object beyond = beyondNew == null ? null : beyondNewNode(beyondNew, calledImplementations(mc));
                    for (Object node : receiverExempt ? Set.<Object>of()
                            : projectReceiverChain(mi, vd, mc.object(), mc.methodInfo())) {
                        if (deciders.modifies) {
                            seedWithOrigin(node, mi, "receiver of " + mc.methodInfo().fullyQualifiedName()
                                                     + ", modifying on " + receiverType.detailedString(),
                                    deciders.structurally);
                        }
                        for (MethodInfo override : deciders.follow) addEdge(override, node);
                        if (beyondNew != null) {
                            if (beyond != null) addEdge(beyond, node);
                        } else if (cone == null) {
                            addEdge(mc.methodInfo(), node);
                        } else {
                            for (MethodInfo implementation : cone) addEdge(implementation, node);
                        }
                    }
                    if (!receiverExempt) callOnFunctionField(mi, vd, mc.object());
                    // nothing beyond the new object: then nothing that a field of it holds either
                    if (!receiverExempt && (beyondNew == null || beyond != null)) {
                        for (MethodInfo called : cone == null ? List.of(mc.methodInfo()) : cone) {
                            modifiedThroughFieldOfResult(mi, vd, mc.object(), called, beyond);
                        }
                    }
                    // #231: the callee, a method of an inner class, modifies its outer instance, the caller's object.
                    // Gate NOSHADOWOUTERINSTANCE
                    if (!NO_SHADOW_OUTER_INSTANCE && !receiverExempt) {
                        for (MethodInfo implementation : cone == null ? List.of(mc.methodInfo()) : cone) {
                            if (modifiesCallersOuterInstance(mi, implementation)) addEdge(implementation, mi);
                        }
                    }
                    // ... and through the receiver's ☷ links: an identical-to link between modification components
                    // whose pass set contains the called method (WriteLinksAndModification's rule, pass-marked half).
                    // The iterator of `this`: it.§m ☷(remove) this.§m, so it.remove() modifies this, it.next() not.
                    // Missing, the cutover overwrote a correct fixpoint @Modified (EC work list O4).
                    // at a call with a cone, from the cone's implementations, as the receiver edges above: the engine
                    // judges the call by them (docs/design/dispatch-narrowing.md §3.2)
                    for (Object node : projectModificationIdenticals(mi, vd, mc.object(), mc.methodInfo())) {
                        if (cone == null) {
                            addEdge(mc.methodInfo(), node);
                        } else {
                            for (MethodInfo implementation : cone) addEdge(implementation, node);
                        }
                    }
                } else if (e instanceof ConstructorCall cc && cc.callsConstructorOfCreatedType()) {
                    seedBoundaryCalleeParameters(mi, cc.constructor());
                    constructorBodyOnly = constructorBodyOnly(cc.constructor());
                    try {
                        handleCallSite(mi, vd, cc.constructor(), cc.analysis(), cc.parameterExpressions(), null, null);
                    } finally {
                        constructorBodyOnly = null;
                    }
                    calledOnArguments(mi, vd, cc.constructor(), cc.parameterExpressions());
                }
                return true;
            });
            currentSite = null;
        }
    }

    /**
     * P3 primitive evidence, boundary calls: a callee OUTSIDE the analysis order (jar, shallow,
     * preloaded) has a verdict the graph cannot re-derive — a contract, an aapi value, or the
     * conservative no-information default. Seeding the callee's own nodes lets the existing E1/E2
     * edges carry the modification to every call site's arguments/receivers, replacing the
     * summary-fold channel the receiver-rooted skip removed.
     */
    private void seedBoundaryCallee(MethodInfo mi, MethodInfo callee, boolean receiverDisclaimed) {
        if (callee == null) return;
        if (orderMethods.contains(callee)) {
            // conservative mirror of the engine's undecided-callee default (MethodInfo.isNonModifying:
            // getOrDefault FALSE): an abstract in-order callee whose verdict never decides — a SAM
            // whose only implementations are lambdas, never order elements — was treated as modifying
            // at this very call site; the pass must not read that undecidedness as absence of evidence
            if (Util.unionOverImplementations(callee)) {
                if (!callee.isIgnoreModification() && !callee.isFinalizer()
                    && callee.analysis().getOrNull(PropertyImpl.NON_MODIFYING_METHOD, ValueImpl.BoolImpl.class) == null) {
                    seedWithOrigin(callee, mi, "undecided abstract callee");
                }
                for (ParameterInfo cpi : callee.parameters()) {
                    if (!cpi.isIgnoreModifications()
                        && cpi.analysis().getOrNull(PropertyImpl.UNMODIFIED_PARAMETER, ValueImpl.BoolImpl.class) == null) {
                        seedWithOrigin(cpi, mi, "undecided abstract callee parameter");
                    }
                }
            }
            return;
        }
        // exact mirror of MethodModification.go's receiver guard: finalizer callees (the aapi marks
        // stream intermediates @Finalizer) never implicate their receiver, whatever their verdict
        if (callee.isModifying() && !callee.isIgnoreModification() && !callee.isFinalizer()) {
            seedWithOrigin(callee, mi, "non-analyzed modifying callee", !callee.isStructurallyNonModifying());
        }
        if (!receiverDisclaimed) seedBoundaryCalleeParameters(mi, callee);
    }

    /*
     engine mirror (MethodModification.parameterReceivers, CodeLaser/maddi-mod#178): the callee calls a HINTED_BELOW
     method on its parameter, and the type of our argument, or of a value it holds, decides that method modifying
     */
    private void seedParameterReceivers(MethodInfo mi, VariableData vd, MethodInfo callee,
                                        List<Expression> argumentExpressions) {
        if (MethodModification.NO_PARAMETER_RECEIVER) return;
        for (ParameterInfo cpi : callee.parameters()) {
            if (cpi.isVarArgs() || cpi.index() >= argumentExpressions.size() || cpi.isIgnoreModifications()) continue;
            Value.SetOfMethodInfo below = cpi.analysis().getOrNull(InheritedModification.RECEIVER_OF_HINTED_BELOW,
                    ValueImpl.SetOfMethodInfoImpl.class);
            if (below == null) continue;
            Expression arg = argumentExpressions.get(cpi.index());
            // engine mirror: modified when any method decides, structurally when any deciding one is
            boolean decided = false;
            boolean structural = false;
            Set<MethodInfo> follow = new LinkedHashSet<>();
            for (MethodInfo m : below.methodInfoSet()) {
                ReceiverDeciders deciders = receiverDeciders(m, arg, mi);
                decided |= deciders.modifies;
                structural |= deciders.structurally;
                follow.addAll(deciders.follow);
            }
            if (decided || !follow.isEmpty()) {
                for (Object node : projectReceiverChain(mi, vd, arg, null)) {
                    if (decided) {
                        seedWithOrigin(node, mi, "argument of " + callee.fullyQualifiedName()
                                                 + ", a receiver its type decides modified", structural);
                    }
                    for (MethodInfo override : follow) addEdge(override, node);
                }
            }
        }
    }

    // gate: an undecided override of the callee in the receiver's type is a seed, as before
    private static final boolean NO_FOLLOW_OVERRIDE_BELOW = Gate.isSet("NOFOLLOWOVERRIDEBELOW");

    /*
     What InheritedModification says of a receiver: 'modifies' for a hint line, or an override outside the analysis order
     that is modifying; 'follow' the overrides inside the order, whose verdict this pass derives itself. Reading their
     verdict made an undecided one a seed, and a method that asks for its own verdict ('equals(Object o) { return
     Maps.equalsImpl(this, o); }') then confirmed itself (CodeLaser/maddi-mod#312). Gate NOFOLLOWOVERRIDEBELOW
     */
    private record ReceiverDeciders(boolean modifies, boolean structurally, List<MethodInfo> follow) {
        static final ReceiverDeciders NONE = new ReceiverDeciders(false, false, List.of());
    }

    private ReceiverDeciders receiverDeciders(MethodInfo callee, Expression receiver, MethodInfo mi) {
        if (NO_FOLLOW_OVERRIDE_BELOW) {
            MethodInfo modifier = InheritedModification.receiverModifier(callee, receiver, mi, _ -> {
            });
            return modifier == null ? ReceiverDeciders.NONE
                    : new ReceiverDeciders(true, !modifier.isStructurallyNonModifying(), List.of());
        }
        boolean modifies = false;
        boolean structurally = false;
        List<MethodInfo> follow = new ArrayList<>();
        for (MethodInfo decider : InheritedModification.receiverDeciders(callee, receiver, mi)) {
            if (decider != callee && orderMethods.contains(decider)) {
                follow.add(decider);
            } else if (decider == callee || InheritedModification.countsAsModifying(decider)) {
                modifies = true;
                structurally |= !decider.isStructurallyNonModifying();
            }
        }
        return new ReceiverDeciders(modifies, structurally, follow);
    }

    /** @see io.codelaser.maddi.modification.link.impl.MethodModification the engine-side twin of this rule */
    private boolean receiverDisclaimed(Expression receiver) {
        return receiver instanceof VariableExpression ve
               && Util.variableAndScopes(ve.variable()).anyMatch(Variable::isIgnoreModifications);
    }

    private void seedBoundaryCalleeParameters(MethodInfo mi, MethodInfo callee) {
        if (callee == null || orderMethods.contains(callee)) return;
        for (ParameterInfo cpi : callee.parameters()) {
            if (cpi.isModified() && !cpi.isIgnoreModifications()) {
                seedWithOrigin(cpi, mi, "non-analyzed @Modified parameter", !cpi.isStructurallyUnmodified());
            }
        }
    }

    /**
     * P3 primitive evidence, assignments. Rebinding a field ({@code this.f = x}, {@code p.f = x})
     * modifies the graph of the object HOLDING the field, not the field's own object — so it
     * implicates the receiver/scope nodes, never the field node (fields written only in
     * construction must stay unmodified). An array-element store IS content modification of the
     * array object, construction phase excluded (mirror of seedStatementLevelFieldModifications).
     */
    private void seedAssignmentTarget(MethodInfo mi, VariableData vd, Variable target) {
        switch (target) {
            case FieldReference fr -> {
                // a lazily cached value or view: its slot write is a memo (LazyCacheField, maddi-mod#136)
                if (fr.isIgnoreModifications() || LazyCacheField.isMemoSlot(fr.fieldInfo())) return;
                // storing a function changes the object that holds it; only a call through the field is exempt (#141)
                if (!Util.NO_DISCLAIMED_SCOPES
                    && Util.variableAndScopes(fr).anyMatch(Variable::isIgnoreModifications)) return;
                if (fr.scopeIsRecursivelyThis()) {
                    seedWithOrigin(mi, mi, "assignment to " + fr.fullyQualifiedName());
                } else if (fr.scopeVariable() != null) {
                    for (Object node : project(mi, vd, fr.scopeVariable(), true)) {
                        seedWithOrigin(node, mi, "assignment to " + fr.fullyQualifiedName());
                    }
                } else if (fr.scope() != null) {
                    // a field of an expression's result ('requireNonNull(tail).next = node', 'self().next = node'):
                    // the result's object is modified, and with it what the result stands for, projected as a
                    // modifying call on that result would be (engine mirror: ExpressionVisitor.assignment's
                    // expressionScopePrimary, CodeLaser/maddi-mod#71)
                    for (Object node : projectReceiverChain(mi, vd, fr.scope(), null)) {
                        seedWithOrigin(node, mi, "assignment to " + fr.fullyQualifiedName());
                    }
                }
            }
            case DependentVariable dv -> {
                if (dv.arrayVariable() == null && dv.arrayExpression() != null) {
                    // #236: an element of an expression's result ('getArray(null, a)[0] = 1'), as a field of one
                    // above (engine mirror: ExpressionVisitor's expressionScopePrimary for an array element)
                    for (Object node : projectReceiverChain(mi, vd, dv.arrayExpression(), null)) {
                        seedWithOrigin(node, mi, "array-element assignment " + dv.fullyQualifiedName());
                    }
                    return;
                }
                for (Object node : project(mi, vd, dv.arrayVariable(), true)) {
                    if (unwrap(node) instanceof FieldInfo fi && constructionPhaseWrite(mi, fi)) continue;
                    seedWithOrigin(node, mi, "array-element assignment " + dv.fullyQualifiedName());
                }
            }
            default -> {
                // rebinding a local: no object graph is modified
            }
        }
    }

    // construction, or a method nothing calls (#83)
    private boolean constructionPhaseWrite(MethodInfo mi, FieldInfo fi) {
        return writesAreNoModification(fi.owner(), mi);
    }

    private static final boolean NO_CONTAINED_ELEMENT_MOD = Gate.isSet("NOCONTAINEDELEMENTMOD");
    private static final boolean NO_ARRAY_CONTENT_ONLY = Gate.isSet("NOARRAYCONTENTONLY");

    // the content of the method's own array parameter, reached by a modification of an object in it (see the #234
    // call-site edge)
    private void arrayContent(MethodInfo mi, Variable array, Set<Object> out) {
        fieldContent(mi, array, out);
        if (!NO_CONTAINED_ELEMENT_MOD && !NO_ARRAY_CONTENT_ONLY && array instanceof ParameterInfo own
            && ownParameter(mi, own) && own.parameterizedType().arrays() > 0) {
            out.add(new Content(own));
        }
    }
    private static final boolean NO_ARRAY_SLOT_ELEMENT = Gate.isSet("NOARRAYSLOTELEMENT");
    private static final boolean NO_SLOT_OVERLAP = Gate.isSet("NOSLOTOVERLAP");

    // the real variables put into an array variable, by the statement's links of it
    private static List<Variable> arrayElementsOf(VariableData vd, Variable array) {
        VariableInfoContainer vic = vd.variableInfoContainerOrNull(array.fullyQualifiedName());
        Links links = vic == null ? null : vic.best().linkedVariables();
        return links == null || links.primary() == null ? List.of() : arrayElements(vd, links);
    }

    // gate DEEPERELEMENTS: whatever is somewhere in the array, at any depth (the old rule, A/B)
    private static final boolean DEEPER_ELEMENTS = Gate.isSet("DEEPERELEMENTS");

    /*
     CodeLaser/maddi-mod#301: the objects put into 'array' that a modification of 'written' may have modified. An array
     of arrays has members at every depth ('array[r][c] = value': 'array ∋ value'), and 'written', the row 'array[r]',
     is not one of those below it: a slot write modifies the row, not what the row holds. A variable of fewer dimensions
     is taken for the row only when it was put into a slot as one ('l[0] = (M[]) object'). 'written' is where the walk
     started, not where it is now: 'array[r][c].i = 3' passes by the row too, and does modify value. A deep-only walk
     starts from a container, the modified object somewhere below it: every depth.
     */
    private static List<Variable> arrayElementsOf(VariableData vd, Variable array, Variable written, boolean deepOnly) {
        List<Variable> all = arrayElementsOf(vd, array);
        int dimensions = written.parameterizedType().arrays();
        if (DEEPER_ELEMENTS || deepOnly || dimensions == 0 || all.isEmpty()) return all;
        Links links = vd.variableInfoContainerOrNull(array.fullyQualifiedName()).best().linkedVariables();
        return all.stream().filter(e -> e.parameterizedType().arrays() >= dimensions
                                        || links.stream().anyMatch(l -> e.equals(l.to()) && putIntoSlotOf(array, l)))
                .toList();
    }

    // 'a[0] ← c': a slot of the array itself, not of one of its rows
    private static boolean putIntoSlotOf(Variable array, Link l) {
        return l.linkNature() == LinkNatureImpl.IS_ASSIGNED_FROM
               && l.from() instanceof DependentVariable dv && array.equals(dv.arrayVariable());
    }

    // the real variables put into the array an argument's links are of: 'a[0] ← c' and 'a ∋ c', in the argument's own
    // links ('new Conn[]{c}') and in the statement's links of the array ('Conn[] a = {c}', 'a[0] = c')
    private static List<Variable> arrayElements(VariableData vd, Links argument) {
        Variable array = argument.primary();
        List<Variable> out = new ArrayList<>();
        List<Links> all = new ArrayList<>();
        all.add(argument);
        VariableInfoContainer vic = vd.variableInfoContainerOrNull(array.fullyQualifiedName());
        if (vic != null && vic.best().linkedVariables() != null) all.add(vic.best().linkedVariables());
        for (Links links : all) {
            for (Link l : links) {
                boolean slot = putIntoSlotOf(array, l);
                boolean member = l.linkNature() == LinkNatureImpl.CONTAINS_AS_MEMBER && array.equals(l.from());
                if ((slot || member) && !Util.virtual(l.to()) && !(l.to() instanceof DependentVariable)
                    && !out.contains(l.to())) {
                    out.add(l.to());
                }
            }
        }
        return out;
    }

    /*
     #218 plan (a), step 2: the engine marks a constructor's argument only where the constructor's body modifies the
     parameter (MethodModification.bodyModifies); the object's later modifications reach the argument through its
     links. The pass took the parameter's verdict (E1): '@Modified' as soon as any method modifies the field it was
     stored in, so 'Box b = new Box(a); return b.size()' modified a in production (TestConstructorArgumentEscapes,
     the read controls). The same reading at a 'new' whose constructor has a summary; a constructor without one
     (a library's) keeps the verdict.
     The default since CodeLaser/maddi-mod#263 ('new Box(box.items, mode)' modified box once anything modified
     Box.items), with seedStatementLevelParameterModifications for what a 'new' holds only (heldByNew), the method's
     own mark in a call cycle left to the walk, and markedBeyondTheWalk opt-in (BEYONDWALK). Gate SHADOWCTORVERDICT:
     the constructor's verdict at a 'new', as before.
     */
    private static final boolean SHADOW_CTOR_VERDICT = Gate.isSet("SHADOWCTORVERDICT");
    private java.util.function.Predicate<ParameterInfo> constructorBodyOnly;
    /*
     #263: a parameter is held by a new object when its method hands it, inside an argument, to a 'new' whose
     constructor's verdict the walk does not take (constructorBodyOnly drops that parameter), or to a parameter of a
     method of the order that is held so ('wrap(a).add(..)', 'put(a, o)'), or as the receiver of such a method whose
     receiver is held. A method's receiver is held when its own fields go the same way ('copy() { return new Box(l); }').
     Only there do the engine's statement-level marks stand in for the route the walk lost. Memoized per parameter, or
     per method for its receiver; a cycle answers false while it is being computed.
     */
    private final Map<Object, Boolean> heldByNew = new HashMap<>();

    private boolean heldByNew(ParameterInfo pi) {
        return heldByNew(pi, pi.methodInfo(), v -> Util.primary(v) == pi);
    }

    private boolean receiverHeldByNew(MethodInfo mi) {
        return heldByNew(mi, mi, v -> v instanceof This || v instanceof FieldReference fr && fr.scopeIsRecursivelyThis());
    }

    private boolean heldByNew(Object key, MethodInfo mi, java.util.function.Predicate<Variable> held) {
        Boolean known = heldByNew.get(key);
        if (known != null) return known;
        heldByNew.put(key, false);
        boolean result = handsToNew(mi, held);
        heldByNew.put(key, result);
        return result;
    }

    private static boolean verdictUnmodified(ParameterInfo pi) {
        Value.Bool v = pi.analysis().getOrNull(PropertyImpl.UNMODIFIED_PARAMETER, ValueImpl.BoolImpl.class);
        return v != null && v.isTrue();
    }

    // the expression is the variable itself, so the object goes in ('new Box(a)', 'this.l'); not one computed from it
    // ('new Builder<>(list.size())')
    private static boolean passes(Expression expression, java.util.function.Predicate<Variable> held) {
        Expression e = expression;
        while (true) {
            if (e instanceof EnclosedExpression ee) e = ee.inner();
            else if (e instanceof Cast c) e = c.expression();
            else break;
        }
        return e instanceof VariableExpression ve && held.test(ve.variable());
    }

    /*
     the local variables of mi that may be (part of) what 'held' accepts: initialized or assigned from it, or from a
     field or element of it ('Line line = this.lines[0]'), transitively; widened to accept them
     */
    private static java.util.function.Predicate<Variable> withLocals(MethodInfo mi,
                                                                     java.util.function.Predicate<Variable> held) {
        Set<Variable> locals = new HashSet<>();
        boolean changed = true;
        while (changed) {
            changed = false;
            List<Map.Entry<Variable, Expression>> sources = new ArrayList<>();
            mi.methodBody().visit(e -> {
                if (e instanceof LocalVariableCreation lvc) {
                    lvc.localVariableStream().forEach(lv -> {
                        if (lv.assignmentExpression() != null) sources.add(Map.entry(lv, lv.assignmentExpression()));
                    });
                } else if (e instanceof Assignment a && a.variableTarget() instanceof LocalVariable lv) {
                    sources.add(Map.entry(lv, a.value()));
                }
                return true;
            });
            for (Map.Entry<Variable, Expression> entry : sources) {
                if (locals.contains(entry.getKey())) continue;
                // the variable itself, or a field or element of it; not a value computed from it
                // ('new Builder<>(list.size())')
                Expression value = entry.getValue();
                while (true) {
                    if (value instanceof EnclosedExpression ee) value = ee.inner();
                    else if (value instanceof Cast c) value = c.expression();
                    else break;
                }
                if (value instanceof VariableExpression ve
                    && ve.variable().variableStreamDescendIntoScope().anyMatch(v -> held.test(v) || locals.contains(v))) {
                    locals.add(entry.getKey());
                    changed = true;
                }
            }
        }
        return locals.isEmpty() ? held : v -> held.test(v) || locals.contains(v);
    }

    // a call of mi's body takes a variable 'held' accepts into a new object, as above
    private boolean handsToNew(MethodInfo mi, java.util.function.Predicate<Variable> heldOnly) {
        if (mi.methodBody() == null || mi.methodBody().isEmpty()) return false;
        java.util.function.Predicate<Variable> held = withLocals(mi, heldOnly);
        boolean[] found = {false};
        mi.methodBody().visit(e -> {
            if (found[0]) return false;
            MethodInfo callee;
            List<Expression> args;
            java.util.function.Predicate<ParameterInfo> dropped;
            Expression receiver = null;
            if (e instanceof ConstructorCall cc && cc.constructor() != null && cc.callsConstructorOfCreatedType()) {
                callee = cc.constructor();
                args = cc.parameterExpressions();
                java.util.function.Predicate<ParameterInfo> body = constructorBodyOnly(callee);
                // dropped: the body does not modify it, but the verdict does not say unmodified either (a verdict
                // of unmodified loses nothing: 'MinimalCollection.of(elements)')
                dropped = body == null ? p -> false : p -> !body.test(p) && !verdictUnmodified(p);
            } else if (e instanceof MethodCall mc && mc.methodInfo() != null) {
                callee = mc.methodInfo();
                args = mc.parameterExpressions();
                dropped = p -> false;
                receiver = mc.object();
            } else {
                return true;
            }
            boolean analyzed = orderMethods.contains(callee) && callee != mi;
            for (int i = 0; i < args.size() && i < callee.parameters().size(); i++) {
                ParameterInfo cp = callee.parameters().get(i);
                if (!passes(args.get(i), held)) continue;
                if (dropped.test(cp) || analyzed && heldByNew(cp)) {
                    found[0] = true;
                    return false;
                }
            }
            if (receiver != null && analyzed && !callee.isStatic() && passes(receiver, held)
                && receiverHeldByNew(callee)) {
                found[0] = true;
                return false;
            }
            return true;
        });
        return found[0];
    }

    private static java.util.function.Predicate<ParameterInfo> constructorBodyOnly(MethodInfo constructor) {
        if (SHADOW_CTOR_VERDICT || constructor.methodBody() == null || constructor.methodBody().isEmpty()) return null;
        MethodLinkedVariables mlv = constructor.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                MethodLinkedVariablesImpl.class);
        return mlv == null ? null : MethodModification.bodyModifies(mlv);
    }

    /*
     CodeLaser/maddi-mod#349, opt-out NOSTOREDTOFUNCTION: 'f.accept(either.getLeft())', 'for (E e : list) f.accept(e)', with f
     a parameter of the method. The argument is known as an L, or an E, only: the type stores it, and cannot modify it
     (the book's §080). What f does to it is for the caller that supplies f, so neither the field that led to the object
     nor the method is modified. Util.isHiddenContentField has it for the object in a field, 'f.accept(this.t)'. The
     method's own parameters stay: 'each(either, f)' has its caller see it through them.
     */
    private static final boolean STORED_TO_FUNCTION = !Gate.isSet("NOSTOREDTOFUNCTION");

    private static boolean storedObject(ParameterInfo pi, List<Expression> argumentExpressions) {
        return STORED_TO_FUNCTION && !pi.isVarArgs() && pi.index() < argumentExpressions.size()
               && argumentExpressions.get(pi.index()).parameterizedType().isUnboundTypeParameter();
    }

    private void handleCallSite(MethodInfo mi, VariableData vd, MethodInfo callee, PropertyValueMap analysis,
                                List<Expression> argumentExpressions,
                                ParameterizedType receiverType,
                                Variable receiver) {
        handleCallSite(mi, vd, callee, analysis, LinkComputerImpl.LINKED_VARIABLES_ARGUMENTS, argumentExpressions,
                receiverType, receiver);
    }

    private void handleCallSite(MethodInfo mi, VariableData vd, MethodInfo callee, PropertyValueMap analysis,
                                io.codelaser.maddi.cst.api.analysis.Property argumentLinks,
                                List<Expression> argumentExpressions,
                                ParameterizedType receiverType,
                                Variable receiver) {
        if (callee == null || callee.parameters().isEmpty()) return;
        seedParameterReceivers(mi, vd, callee, argumentExpressions);
        // engine mirror (MethodModification.functionalReceiver): the SAM of one of our own functional parameters
        boolean ownFunctionalReceiver = receiver instanceof ParameterInfo fp && fp.methodInfo() == mi
                                        && PassedFunction.sam(callee) && PassedFunction.functional(fp);
        LinkComputer.ListOfLinks list = analysis.getOrNull(argumentLinks, LinkComputerImpl.ListOfLinksImpl.class);
        if (list == null) {
            callSitesWithoutArgumentLinks++;
            // P2.2b classification: a missing-link site at an ANALYZED callee is a genuine E1
            // coverage hole — pass-discovered parameter modifications cannot propagate to this
            // caller's nodes. The syntactically projectable argument nodes get an incomplete
            // frontier: they must not receive an optimistic TRUE at cutover (§10.1).
            if (callee.methodBody() != null && !callee.methodBody().isEmpty() && !callee.isAbstract()) {
                missingArgLinkAnalyzedCallees.merge(callee.fullyQualifiedName(), 1, Integer::sum);
                for (Expression arg : argumentExpressions) {
                    projectReceiverChain(mi, vd, arg, null).forEach(node ->
                            taint(node, "call to " + callee + " in " + mi + " without argument links"));
                }
            } else if (!orderMethods.contains(callee)) {
                // P3: the summary fold no longer seeds a walkable caller's own nodes, so a boundary
                // callee's @Modified parameters must reach the syntactically projectable argument
                // nodes directly (the seeded callee-parameter node has no E1 edges here)
                for (ParameterInfo cpi : callee.parameters()) {
                    if (!cpi.isModified() || cpi.isIgnoreModifications()) continue;
                    if (PassedFunction.unmodifiedAtCallSite(cpi, argumentExpressions)) continue;
                    if (cpi.isVarArgs()) {
                        for (int i = cpi.index(); i < argumentExpressions.size(); i++) {
                            for (Object node : projectReceiverChain(mi, vd, argumentExpressions.get(i), null)) {
                                addEdge(cpi, node);
                            }
                        }
                    } else if (cpi.index() < argumentExpressions.size()) {
                        Expression arg = argumentExpressions.get(cpi.index());
                        if (arg instanceof VariableExpression ve && Util.isHiddenContentField(ve.variable())
                            && !MethodModification.modifiedThroughDowncast(cpi)) continue;
                        for (Object node : projectReceiverChain(mi, vd, arg, null)) {
                            addEdge(cpi, node);
                        }
                    }
                }
            }
            return;
        }
        for (ParameterInfo pi : callee.parameters()) {
            if (pi.index() >= list.list().size()) break; // varargs tail
            // engine mirror (#218, MethodModification.bodyModifies): a 'new' marks an argument only where the
            // constructor's body modifies the parameter; what the object does later reaches the argument through the
            // links (the per-object route)
            // ... or where the constructor it invokes with super(..) or this(..) does (WhileConstructing)
            boolean invokedOnly = constructorBodyOnly != null && !constructorBodyOnly.test(pi);
            if (invokedOnly && (NO_WHILE_CONSTRUCTING || !invokesConstructor(callee))) continue;
            Links links = list.list().get(pi.index());
            Set<Object> targets = new LinkedHashSet<>();
            // engine mirror (MethodModification.handleModifiedParameter): a hidden-content field handed to a
            // @Modified parameter is not modified by it, nor is its holder; unless the callee modifies it through a
            // downcast (MethodModification.modifiedThroughDowncast, gate NODOWNCASTHIDDEN)
            if (Util.isHiddenContentField(links.primary()) && !MethodModification.modifiedThroughDowncast(pi)) continue;
            // the callee modifies an Object parameter only through its downcasts (@Modified(downcastTo)): an argument
            // that cannot be one of those types is not modified by it
            if (downcastExcludes(pi, argumentExpressions)) continue;
            // ruling (a) at the call: what the callee does to an Object parameter it did after a downcast, and the
            // argument declared Object (a field, a local) is not marked by it ('bump(this.other)'); the project walk
            // below starts at the argument, where pushT's cut has no source to compare with
            if (links.primary() != null && downcastCut(pi, links.primary())) continue;
            // engine mirror: the callee modifies this parameter only through a function, and ours leaves it alone
            PassedFunction.Effect effect = PassedFunction.effectAtCallSite(pi, argumentExpressions);
            if (effect == PassedFunction.Effect.UNMODIFIED || invokedOnly && effect != null) continue;
            // engine mirror: our parameter, or an element of it, is the argument of our own function's SAM; the
            // engine records an entry for our callers, the parameter is not modified here (#67, #69)
            if (ownFunctionalReceiver && effect == null
                && !PassedFunction.ownParametersHolding(links, vd, Stage.EVALUATION, mi).isEmpty()) {
                continue;
            }
            // engine mirror: the callee hands the argument, or its elements, to functions we pass and one may modify
            // it; unless those functions are our own, passed on (the engine then records), the argument is modified:
            // structurally (ANY), or its hidden content only (ELEMENTS)
            if (effect != null && PassedFunction.forwardedEntries(pi, argumentExpressions, mi) != null
                && !PassedFunction.ownParametersHolding(links, vd, Stage.EVALUATION, mi).isEmpty()) {
                continue;
            }
            // engine mirror (#327, opt-out NODISCLAIMEDFUNCTION): the functions that may modify it are our own parameters
            // with @IgnoreModifications; passing them on is as applying them
            if (effect != null && PassedFunction.onlyThroughDisclaimed(pi, argumentExpressions, mi)) continue;
            if (links.primary() != null) {
                // the argument OBJECT and its whole-object aliases; links on component faces
                // (oc.field <- ...) must not widen "argument modified" to "field modified"
                targets.addAll(project(mi, vd, links.primary()));
                String primaryFqn = links.primary().fullyQualifiedName();
                links.stream()
                        .filter(l -> carriesWholeObjectModification(l)
                                     && l.from().fullyQualifiedName().equals(primaryFqn))
                        .forEach(l -> targets.addAll(project(mi, vd, l.to())));
                if (!NO_FIELD_OF_CALL_RESULT_ARGUMENT && !pi.isVarArgs() && pi.index() < argumentExpressions.size()) {
                    targets.addAll(ownerOfCallResultField(mi, vd, callee, links.primary(),
                            argumentExpressions.get(pi.index())));
                }
                // #233: the argument is a call result ('touchIt(es.get(0))'): its primary is the call's temporary,
                // which the statement's links do not tie to the call's receiver. The result's own links do
                // ('get ∈ this.§es'): the containers it is an element of, as the receiver chain takes them. Only those:
                // following a result that IS an argument ('getOrDefault(p.list(), list)') carried a builder's own
                // field verdict onto every object whose content it was handed (langchain4j A/B, 41 lines)
                if (!NO_CALL_RESULT_ARGUMENT && !pi.isVarArgs() && pi.index() < argumentExpressions.size()
                    && unwrap(argumentExpressions.get(pi.index())) instanceof MethodCall argCall
                    && argCall.methodInfo() != null
                    // an immutable result cannot be modified ('action.accept(e.getKey(), e.getValue())' over a
                    // Map<String, String>), as the walk's own immutable cut has it
                    && !immutableForModification(argCall.parameterizedType())) {
                    MethodLinkedVariables argMlv = argCall.methodInfo().analysis().getOrNull(
                            MethodLinkedVariablesImpl.METHOD_LINKS, MethodLinkedVariablesImpl.class);
                    if (argMlv != null && argMlv.ofReturnValue().primary() != null) {
                        elementOfContainers(mi, vd, argCall, argCall.methodInfo(), argMlv,
                                argMlv.ofReturnValue().primary().fullyQualifiedName(), targets);
                    }
                }
            } else {
                links.stream().forEach(link -> targets.addAll(project(mi, vd, Util.firstRealVariable(link.to()))));
            }
            if (ownFunctionalReceiver && effect == null && storedObject(pi, argumentExpressions)) {
                targets.removeIf(node -> !(unwrap(node) instanceof ParameterInfo));
            }
            if (effect != null) {
                boolean elements = effect == PassedFunction.Effect.ELEMENTS;
                for (Object node : targets) {
                    seedWithOrigin(elements ? deepOnly(node) : node, mi,
                            (elements ? "element" : "argument") + " handed to a modifying function by " + callee);
                }
                continue;
            }
            // engine mirror (WriteLinksAndModification.containedElements, #234): an array's elements are its
            // accessible content, so what was put into the argument is modified when a callee with a body modifies it,
            // or any callee whose parameter is variable-arity: 'm.invoke(null, new Object[]{c})' is 'm.invoke(null, c)'
            //
            // Bart, 2026-12-13: assigning a slot modifies the array, not the object that was in it. A callee with a body
            // modifies the elements only when it modifies the array's CONTENT, an object in a slot ('a[0].set()',
            // 'for (Conn c : cs) c.set()') or the content of another callee's array it hands a to: the edge goes from
            // Content(pi), which only those reach, so 'fillNull(cs) { cs[0] = null; }' leaves what was put in alone.
            // Gate NOARRAYCONTENTONLY: from pi itself, as before.
            if (!NO_CONTAINED_ELEMENT_MOD && !invokedOnly && links.primary() != null
                && links.primary().parameterizedType().arrays() > 0
                && (callee.methodBody() != null && !callee.methodBody().isEmpty() || pi.isVarArgs())) {
                boolean viaContent = !NO_ARRAY_CONTENT_ONLY && callee.methodBody() != null
                                     && !callee.methodBody().isEmpty();
                Content content = new Content(pi);
                for (Variable element : arrayElements(vd, links)) {
                    if (immutableVariable(element)) continue;
                    if (viaContent) {
                        for (Object node : project(mi, vd, element)) {
                            addEdge(content, node);
                            whileConstructing(mi, content, node);
                        }
                    } else {
                        targets.addAll(project(mi, vd, element));
                    }
                }
                if (viaContent) {
                    for (Object node : targets) {
                        if (unwrap(node) instanceof ParameterInfo own && own != pi
                            && own.parameterizedType().arrays() > 0) {
                            successors.computeIfAbsent(content, k -> new HashSet<>()).add(new Content(own));
                        }
                    }
                }
            }
            // #234, the same for a container with hidden content: the callee modifies the parameter's content, and
            // that is what the caller put into the argument, or the content of the caller's own parameter
            if (!NO_CONTAINED_ELEMENT_MOD && !invokedOnly && links.primary() != null
                && links.primary().parameterizedType().arrays() == 0) {
                Content content = new Content(pi);
                LaterContent later = new LaterContent(pi);
                List<Variable> elements = new ArrayList<>();
                coElementsOfOwner(vd, links.primary(), "", elements);
                if (!NO_CONTENT_MEMBERS && knowsItsContent(pi.parameterizedType())) contentMembers(vd, links, elements);
                for (Variable element : elements) {
                    if (immutableVariable(element)) continue;
                    for (Object node : project(mi, vd, element)) {
                        addEdge(content, node);
                        if (ELEMENTS_OF_COPY) addEdge(later, node);
                        whileConstructing(mi, content, node);
                    }
                }
                for (Object node : targets) {
                    if (unwrap(node) instanceof ParameterInfo own && own != pi) {
                        successors.computeIfAbsent(content, k -> new HashSet<>()).add(new Content(own));
                        if (ELEMENTS_OF_COPY) {
                            successors.computeIfAbsent(later, k -> new HashSet<>()).add(new LaterContent(own));
                        }
                    }
                }
                // a callee that knows its elements as T only cannot modify them ('Ordering.min(Iterator<E>)')
                if (!pi.isVarArgs() && pi.index() < argumentExpressions.size() && knowsItsContent(pi.parameterizedType())) {
                    for (Object node : ownersOfView(mi, vd, argumentExpressions.get(pi.index()))) {
                        addEdge(content, deepOnly(unwrap(node)));
                    }
                    for (Variable original : sharingElements(vd, links)) {
                        if (immutableElements(original.parameterizedType())) continue;
                        for (Object node : project(mi, vd, original)) {
                            addEdge(content, deepOnly(unwrap(node)));
                            addEdge(later, deepOnly(unwrap(node)));
                            whileConstructing(mi, content, deepOnly(unwrap(node)));
                        }
                        // 'l = List.of(a); all(new ArrayList<>(l))': the element itself
                        List<Variable> members = new ArrayList<>();
                        coElementsOfOwner(vd, original, "", members);
                        VariableInfoContainer vic = vd.variableInfoContainerOrNull(original.fullyQualifiedName());
                        if (vic != null && vic.best().linkedVariables() != null) {
                            contentMembers(original, vic.best().linkedVariables(), members);
                        }
                        for (Variable member : members) {
                            if (immutableVariable(member)) continue;
                            for (Object node : project(mi, vd, member)) {
                                addEdge(content, node);
                                addEdge(later, node);
                                whileConstructing(mi, content, node);
                            }
                        }
                    }
                }
            }
            if (!invokedOnly && pi.index() < argumentExpressions.size()) {
                fieldContentAtCall(mi, vd, pi, argumentExpressions.get(pi.index()), links, targets);
            }
            // engine mirror (MethodModification.parameterExcusedByCone): the cone's implementations' parameters
            List<MethodInfo> cone = ReceiverLevel.coneImplementationsForParameter(pi, receiverType);
            for (Object node : targets) {
                if (cone == null) {
                    // E1: callee parameter modified => argument's nodes modified
                    addEdge(invokedOnly ? new WhileConstructing(pi) : pi, node);
                    if (constructorInvocation) {
                        java.util.function.Predicate<ParameterInfo> body = constructorBodyOnly(callee);
                        whileConstructing(mi, body == null || body.test(pi) ? pi : new WhileConstructing(pi), node);
                    }
                } else {
                    for (MethodInfo implementation : cone) addEdge(implementation.parameters().get(pi.index()), node);
                }
            }
        }
    }

    /**
     * E2 receiver projection including CHAINED receivers (P2.2a — closes the 'unprojected
     * receivers' coverage caveat of PLAN §13). A variable receiver projects directly. A method-call
     * receiver {@code f(...).mutate()} is resolved through the inner callee's converged
     * return-value summary: a fluent/identity return recurses into the inner receiver; a
     * this-scoped field target implicates that field; a parameter target projects the caller-side
     * argument. A constructor receiver {@code new X(a).mutate()} implicates the caller-side
     * arguments its parameters capture into fields (the deep-capture shape). An empty summary that
     * links the result to nothing caller-side (factories, defensive copies) correctly contributes
     * no nodes; only a missing summary counts as unprojected.
     */
    // memoization is load-bearing: chained/nested receivers re-walk shared sub-expressions once
    // per return-value link, which is EXPONENTIAL in nesting depth without a cache (jenkins-core
    // hung >50 min in this recursion, thread-dump-confirmed 2026-07-19). Keyed by the OBSERVING method as well as by
    // the expression: the projection's nodes name that method (a `this` receiver projects onto `mi`), and a lambda's
    // body is walked twice -- as the lambda's own method and inside its enclosing method (handleBlock). Keyed by the
    // expression alone, whichever walk came first won: the enclosing method got the lambda's receiver node, no edge
    // reached it, and the cutover wrote `list.forEach(x -> this.items.add(x))` non-modifying (EC work list O1,
    // TestOptimisticModificationShapes.o1c).
    // ... and by the OUTER callee, the method invoked on the chain's result (null: an argument), which decides which
    // of the inner callee's return-value links carry the modification (followsReturnLink)
    private final Map<MethodInfo, Map<Expression, Map<MethodInfo, Set<Object>>>>
            receiverChainCache = new HashMap<>();

    // A chain can lead back to itself: a view local projects onto the view's argument (projectViewLocal), and that
    // argument's links onto the local again (CodeLaser/maddi-mod#75, a StackOverflowError on langchain4j-core). An entry
    // is marked in progress (its depth) before it is computed; a re-entry returns nothing, the outer computation
    // collecting the rest. A result that read an entry still in progress below it is incomplete and is not cached:
    // only the outermost entry of such a cycle, which has seen all of it, is.
    private final Map<MethodInfo, Map<Expression, Map<MethodInfo, Integer>>>
            receiverChainInProgress = new HashMap<>();
    private int receiverChainDepth;
    private int receiverChainLowestReentry = Integer.MAX_VALUE;

    private Set<Object> projectReceiverChain(MethodInfo mi, VariableData vd,
                                             Expression receiver,
                                             MethodInfo outer) {
        if (receiver == null) return Set.of();
        Map<MethodInfo, Set<Object>> cache = receiverChainCache.computeIfAbsent(mi, _ -> new IdentityHashMap<>())
                .computeIfAbsent(receiver, _ -> new HashMap<>());
        Set<Object> cached = cache.get(outer);
        if (cached != null) return cached;
        Map<MethodInfo, Integer> inProgress = receiverChainInProgress.computeIfAbsent(mi, _ -> new IdentityHashMap<>())
                .computeIfAbsent(receiver, _ -> new HashMap<>());
        Integer depth = inProgress.get(outer);
        if (depth != null) {
            receiverChainLowestReentry = Math.min(receiverChainLowestReentry, depth);
            return Set.of();
        }
        int ownDepth = ++receiverChainDepth;
        int enclosingLowest = receiverChainLowestReentry;
        receiverChainLowestReentry = Integer.MAX_VALUE;
        inProgress.put(outer, ownDepth);
        Set<Object> result;
        try {
            result = computeReceiverChain(mi, vd, receiver, outer);
        } finally {
            inProgress.remove(outer);
            receiverChainDepth--;
        }
        int lowest = receiverChainLowestReentry;
        if (lowest >= ownDepth) {
            cache.put(outer, result);
            lowest = Integer.MAX_VALUE;
        }
        receiverChainLowestReentry = Math.min(enclosingLowest, lowest);
        return result;
    }

    /*
     'remove(a.head().getBlock())': the argument is a field of a call result, '$__rv0.block', and nothing ties the call's
     temporary $__rv0 to a, so a was unmodified; with 'l = a.head(); remove(l.getBlock())' it was right. What holds the
     field is what the inner call hands out, which the receiver chain resolves, as it does for
     'a.head().getBlock().clear()'. Only for a temporary: a variable the statement knows is projected already.
     fernflower's FinallyProcessor.verifyFinallyEx (CodeLaser/maddi-mod#130). Gate NOFIELDOFCALLRESULTARGUMENT.
     */
    private static final boolean NO_FIELD_OF_CALL_RESULT_ARGUMENT = Gate.isSet("NOFIELDOFCALLRESULTARGUMENT");

    private Set<Object> ownerOfCallResultField(MethodInfo mi, VariableData vd, MethodInfo callee, Variable primary,
                                               Expression argument) {
        if (!(primary instanceof FieldReference fr) || immutableVariable(primary)) return Set.of();
        Variable root = Util.primary(fr);
        if (!(root instanceof LocalVariable) || vd.variableInfoContainerOrNull(root.fullyQualifiedName()) != null) {
            return Set.of();
        }
        Expression e = unwrap(argument);
        // a getter on the result, or a field of it
        Expression owner = e instanceof MethodCall mc ? mc.object()
                : e instanceof VariableExpression ve && ve.variable() instanceof FieldReference f ? f.scope() : null;
        return owner == null || !(unwrap(owner) instanceof MethodCall) ? Set.of()
                : projectReceiverChain(mi, vd, owner, callee);
    }

    private Set<Object> computeReceiverChain(MethodInfo mi, VariableData vd,
                                             Expression receiver,
                                             MethodInfo outer) {
        switch (receiver) {
            case null -> {
                return Set.of();
            }
            case VariableExpression ve -> {
                return project(mi, vd, ve.variable());
            }
            case MethodCall mc -> {
                MethodInfo callee = mc.methodInfo();
                MethodLinkedVariables mlv = callee == null ? null
                        : callee.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                        MethodLinkedVariablesImpl.class);
                if (mlv == null) {
                    unprojectedReceivers++;
                    taintUnprojected(mi, "receiver chain through " + callee + ", which has no METHOD_LINKS");
                    return Set.of();
                }
                Set<Object> out = new LinkedHashSet<>();
                // R2: an ANALYZED outer callee's modification of a field of the result reaches that field's node (and,
                // through E3, whatever was assigned to it) by its own body; only the result object as a whole is
                // projected here. A builder setter returns 'this' and 'anyOf.anyOf <- 0:anyOf': following the
                // component link made the next setter in the chain modify the first one's argument (#24 R2,
                // TestBuilderFieldAssignment). A carried outer callee was analysed too, by the run that wrote its
                // verdicts (TestReachabilityOnClosure). A library outer callee, or an argument (outer null), keeps it.
                // The result's own modification face is the whole result, not a component: an accessor's
                // 'delegate.§m ≡ this.§m' carries guava's ForwardingTable.clear, 'delegate().clear()' on the analyzed
                // Table.clear, to the receiver (CodeLaser/maddi-mod#42; followsReturnLink admits only ≡ between
                // modification faces there)
                String resultFqn = mlv.ofReturnValue().primary() == null ? null
                        : mlv.ofReturnValue().primary().fullyQualifiedName();
                boolean wholeResultOnly = outer != null && (orderMethods.contains(outer) || carried(outer))
                                          && resultFqn != null;
                mlv.ofReturnValue().stream().filter(link -> followsReturnLink(link, outer))
                        .filter(link -> !wholeResultOnly || resultFqn.equals(link.from().fullyQualifiedName())
                                        || resultModificationFace(link.from(), resultFqn))
                        .forEach(link -> returnLinkTargets(mi, vd, mc, link, resultFqn, outer, out));
                elementOfContainers(mi, vd, mc, callee, mlv, resultFqn, out);
                return out;
            }
            case ConstructorCall cc when cc.callsConstructorOfCreatedType() -> {
                // a fresh object: modification of its graph implicates the arguments its
                // constructor captures into fields (IS_ASSIGNED_TO this-scoped targets)
                MethodInfo ctor = cc.constructor();
                MethodLinkedVariables mlv = ctor.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                        MethodLinkedVariablesImpl.class);
                if (mlv == null) {
                    unprojectedReceivers++;
                    taintUnprojected(mi, "receiver chain through " + ctor + ", which has no METHOD_LINKS");
                    return Set.of();
                }
                Set<Object> out = new LinkedHashSet<>();
                for (ParameterInfo pi : ctor.parameters()) {
                    if (pi.index() >= mlv.ofParameters().size()
                        || pi.index() >= cc.parameterExpressions().size()) break;
                    Capture capture = capture(mlv, pi);
                    if (capture == Capture.WHOLE && mayReachArgument(cc, mlv, pi, outer)) {
                        out.addAll(projectReceiverChain(mi, vd, cc.parameterExpressions().get(pi.index()), null));
                    }
                }
                return out;
            }
            // engine mirror (ExpressionVisitor.cast): a reference cast is the same object, and parentheses too;
            // '((SynchronizedStatement) stat).removeExc()' modifies stat (fernflower's
            // DomHelper.removeSynchronizedHandler, found by the rust-llvm oracle). Gate NOSHADOWCAST.
            case Cast cast when !NO_SHADOW_CAST -> {
                return projectReceiverChain(mi, vd, cast.expression(), outer);
            }
            case EnclosedExpression enclosed when !NO_SHADOW_CAST -> {
                return projectReceiverChain(mi, vd, enclosed.expression(), outer);
            }
            default -> {
                // literals, arbitrary expressions: no resolution attempted here;
                // count only genuinely call-shaped receivers we failed on (handled above)
                return Set.of();
            }
        }
    }

    // the caller's nodes that 'link', of the summary of the method that mc calls, leads to
    private void returnLinkTargets(MethodInfo mi, VariableData vd, MethodCall mc, Link link, String resultFqn,
                                   MethodInfo outer, Set<Object> out) {
        MethodInfo callee = mc.methodInfo();
        link.to().variableStreamDescend().forEach(v -> {
            switch (v) {
                case This thisVar -> {
                    if (callee.typeInfo().isEqualToOrInnerClassOf(thisVar.typeInfo())) {
                        out.addAll(projectReceiverChain(mi, vd, mc.object(), outer));
                    }
                }
                case FieldReference fr -> {
                    if (fieldNode(mi, fr)) out.add(fr.fieldInfo());
                    if (fr.scopeIsRecursivelyThis()) {
                        out.addAll(projectReceiverChain(mi, vd, mc.object(), outer));
                    }
                    // #26: 'l.first()' is l.t, 'first ← this.t': what was assigned to it, 'l.t ← 0:in'
                    if (!NO_ASSIGNED_TO_FIELD && fr.scopeVariable() instanceof This
                        && link.linkNature() == LinkNatureImpl.IS_ASSIGNED_FROM && fr.equals(link.to())
                        && link.from().fullyQualifiedName().equals(resultFqn)
                        && unwrap(mc.object()) instanceof VariableExpression ve) {
                        assignedToField(vd, ve.variable(), fr.fieldInfo())
                                .forEach(w -> out.addAll(project(mi, vd, w)));
                        if (!NO_HOLDER_READ_BACK) {
                            assignedToFieldOfElement(vd, ve.variable(), null, fr.fieldInfo())
                                    .forEach(w -> out.addAll(project(mi, vd, w)));
                        }
                    }
                }
                case ParameterInfo pi -> {
                    if (pi.methodInfo() == callee && pi.index() < mc.parameterExpressions().size()) {
                        out.addAll(projectReceiverChain(mi, vd, mc.parameterExpressions().get(pi.index()), outer));
                    }
                }
                default -> {
                    // markers, locals of the callee: nothing caller-side
                }
            }
        });
    }

    /*
     'new B(m).build()' where build() only writes a counter of B: the constructor keeps m in a field, but build() cannot
     get at that field, so m is not modified, as it is not in 'B b = new B(m); b.build()' (CodeLaser/maddi-mod#318).
     Further down a chain, 'new B(m).with(x).build()', an earlier call may have put m into another field: there, any
     field that holds something modifiable counts. Gate NONEWREACH: every argument the constructor keeps, as before.
     */
    private static final boolean NO_NEW_REACH = Gate.isSet("NONEWREACH");
    private final Set<Expression> calledOnNewObject = Collections.newSetFromMap(new IdentityHashMap<>());
    private final ReachesField reachesField = new ReachesField();

    private boolean mayReachArgument(ConstructorCall cc, MethodLinkedVariables mlv, ParameterInfo pi, MethodInfo outer) {
        if (NO_NEW_REACH || outer == null || cc.anonymousClass() != null) return true;
        TypeInfo created = cc.constructor().typeInfo();
        if (!calledOnNewObject.contains(cc)) {
            return reachesField.mayReach(outer, created, "modifiable", f -> !immutableForModification(f.type()));
        }
        Set<FieldInfo> keptIn = new HashSet<>();
        for (Link link : mlv.ofParameters().get(pi.index())) {
            link.to().variableStreamDescend().forEach(v -> {
                if (v instanceof FieldReference fr) keptIn.add(fr.fieldInfo());
            });
        }
        return reachesField.mayReach(outer, created, Set.copyOf(keptIn), keptIn::contains);
    }

    /*
     'iterator().next()' where 'iterator() { return new Q(l); }', 'iterator.els ← this.l', and Q.next() does
     'els.remove(0)': the call modifies what the field els of the result holds, which is l. R2 (computeReceiverChain)
     does not follow such a link for an analysed method, as a builder's next setter modifies the builder and not what an
     earlier one put into it. Follow it when the method, or an implementation of it, modifies what the field holds: by
     its own code or that of the methods it calls on the same object (FieldIn). When that code is not all known, when
     the field is modified by any method, the called one modifies its object, and can get at the field (FieldOfResult).
     Not for a field that holds a function: it counts as modified when it is called (#141; vavr's
     BitSet.Builder.fromInt).
     Where NewResult (#332) knows the object, it must also find that the call modifies more than that object: it knows
     which implementation runs ('new Closing(PLAIN).close(1)', where only another Rule than PLAIN's modifies itself).
     CodeLaser/maddi-mod#317. Opt-in, FIELDOFRESULT.
     */
    private static final boolean FIELD_OF_RESULT = Gate.isSet("FIELDOFRESULT");

    /** reached when both are: {@code called} modifies its object, and what the field holds is modified */
    private record FieldOfResult(MethodInfo called, FieldInfo field) {
    }

    /** the code of {@code method} modifies what the field holds */
    private record FieldIn(MethodInfo method, FieldInfo field) {
    }

    private final Map<MethodInfo, Optional<Set<MethodInfo>>> onSameObject = new HashMap<>();
    private Map<MethodInfo, Set<MethodInfo>> overridingInOrder; // made at first use

    private Set<MethodInfo> overridingInOrder(MethodInfo method) {
        if (overridingInOrder == null) {
            overridingInOrder = new HashMap<>();
            for (MethodInfo mi : orderMethods) {
                for (MethodInfo overridden : overriddenBy(mi)) {
                    overridingInOrder.computeIfAbsent(overridden, _ -> new LinkedHashSet<>()).add(mi);
                }
            }
        }
        return overridingInOrder.getOrDefault(method, Set.of());
    }

    private MethodInfo building; // the method whose nodes and edges are being made

    private FieldIn fieldIn(MethodInfo mi, Object node) {
        return FIELD_OF_RESULT && mi != null && node instanceof FieldInfo field && !immutableForModification(field)
                ? new FieldIn(mi, field) : null;
    }

    // beyondNew: reached when the call modifies more than a new object, see beyondNewNode; null when that is not known
    private void modifiedThroughFieldOfResult(MethodInfo mi, VariableData vd, Expression object, MethodInfo called,
                                              Object beyondNew) {
        if (!FIELD_OF_RESULT || !(unwrap(object) instanceof MethodCall inner) || inner.methodInfo() == null
            || !orderMethods.contains(called) && !carried(called)) return;
        MethodLinkedVariables mlv = inner.methodInfo().analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                MethodLinkedVariablesImpl.class);
        if (mlv == null || mlv.ofReturnValue().primary() == null) return;
        Variable result = mlv.ofReturnValue().primary();
        for (Link link : mlv.ofReturnValue()) {
            if (link.linkNature() != LinkNatureImpl.IS_ASSIGNED_FROM || Util.virtual(link.from())
                || Util.virtual(link.to()) || !(link.from() instanceof FieldReference fr)
                || !result.equals(fr.scopeVariable())) continue;
            Set<FieldOfResult> reached = new LinkedHashSet<>();
            fieldsReached(called, fr.fieldInfo(), reached, new HashSet<>());
            if (reached.isEmpty()) continue;
            Set<Object> nodes = new LinkedHashSet<>();
            returnLinkTargets(mi, vd, inner, link, result.fullyQualifiedName(), called, nodes);
            if (nodes.isEmpty()) continue;
            for (FieldOfResult by : reached) {
                Set<MethodInfo> code = onSameObject.computeIfAbsent(by.called, m ->
                        Optional.ofNullable(ReachesField.onSameObject(m, this::overridingInOrder))).orElse(null);
                // code outside the analysis order (an anonymous class's) has no FieldIn nodes
                if (code != null && code.stream().allMatch(m -> orderMethods.contains(m)
                                                                || m.methodBody() == null || m.methodBody().isEmpty())) {
                    for (MethodInfo m : code) {
                        Object in = andBeyondNew(new FieldIn(m, by.field), beyondNew);
                        nodes.forEach(node -> addEdge(in, node));
                    }
                } else {
                    FieldOfResult both = new FieldOfResult(called, by.field);
                    successors.computeIfAbsent(called, _ -> new HashSet<>()).add(both);
                    successors.computeIfAbsent(by.field, _ -> new HashSet<>()).add(both);
                    Object in = andBeyondNew(both, beyondNew);
                    nodes.forEach(node -> addEdge(in, node));
                }
            }
        }
    }

    private Object andBeyondNew(Object by, Object beyondNew) {
        return beyondNew == null ? by : bothModified(by, Set.of(beyondNew));
    }

    /*
     The implementations of the called method, itself included, that can get at the field, each with the field. In the
     summary of 'It<String> iterator() { return new Q(l); }' the field is 'iterator.els' with It as its owner, which has
     no such field: the one meant is that of the implementation's type, by its name.
     */
    private void fieldsReached(MethodInfo called, FieldInfo inSummary, Set<FieldOfResult> out, Set<MethodInfo> seen) {
        if (!seen.add(called)) return;
        if (!called.isAbstract()) {
            FieldInfo field = inSummary.owner().fields().contains(inSummary) ? inSummary
                    : fieldByName(called.typeInfo(), inSummary.name());
            if (field != null && isFieldNode(field) && !holdsFunction(field) && !immutableForModification(field)
                && reachesField.mayReach(called, null, field, field::equals)) {
                out.add(new FieldOfResult(called, field));
            }
        }
        implementationsOf(called).forEach(implementation -> fieldsReached(implementation, inSummary, out, seen));
    }

    private static boolean holdsFunction(FieldInfo field) {
        TypeInfo type = field.type().bestTypeInfo();
        return type != null && field.type().arrays() == 0 && type.isFunctionalInterface();
    }

    private static FieldInfo fieldByName(TypeInfo type, String name) {
        for (TypeInfo t = type; t != null; t = t.parentClass() == null ? null : t.parentClass().typeInfo()) {
            for (FieldInfo f : t.fields()) if (f.name().equals(name)) return f;
        }
        return null;
    }

    /*
     A call hands out an object of its container's content ('d.get()', 'list.get(0)': the result is this.§v, an element
     of this.§es; elementOfContainers). That object may be one the statement's links put into another variable's
     content too: after 'd.set(c.get(0))', '0:d.§v ∈ 1:c.§es'; after 'd.add(c.get(0))', '0:d.§es ~ 1:c.§es'. Modifying
     it then modifies that variable's content, as modifying 'c.get(0)' directly does. Only links on the face the
     result comes from (sliceOf: a map's keys are not its values), and only the object handed out: a write to 'd'
     itself (its own slot) does not reach 'c'. The ⊆ owners (#233) and the ∩ ones (#139) have their own rules. The
     engine counted c modified, this pass did not ('refDeep', TestHolderIsNotElement), so production, where the pass
     is the single writer, read c unmodified. Gate NOCONTENTSHARERS.
     */
    private static final boolean NO_CONTENT_SHARERS = Gate.isSet("NOCONTENTSHARERS");

    // face: the slice of the container the result comes from (sliceOf: "" the whole, "[-2]" a map's values)
    private Set<Object> contentSharers(MethodInfo mi, VariableData vd, Expression object, String face) {
        if (NO_CONTENT_SHARERS || vd == null || face == null
            || !(unwrap(object) instanceof VariableExpression ve)) return Set.of();
        Variable holder = ve.variable();
        VariableInfoContainer vic = vd.variableInfoContainerOrNull(holder.fullyQualifiedName());
        Links links = vic == null ? null : vic.best().linkedVariables();
        if (links == null) return Set.of();
        Set<Object> out = new LinkedHashSet<>();
        links.stream().filter(l -> sharesContent(l.linkNature())
                                   && Util.virtual(l.from()) && !Util.isVirtualModification(l.from())
                                   && holder.equals(Util.firstRealVariable(l.from()))
                                   && face.equals(sliceOf(l.from()))
                                   && Util.virtual(l.to()) && !Util.isVirtualModification(l.to()))
                .forEach(l -> {
                    Variable other = Util.firstRealVariable(l.to());
                                if (other != null && !other.fullyQualifiedName().equals(holder.fullyQualifiedName())) {
                        out.addAll(project(mi, vd, other));
                    }
                });
        return out;
    }

    // the slice a virtual face selects, read off its own text: "[-1]" a map's keys, "[-2]" its values, "" the whole.
    // (faceSlice compares the face's text with its root's, which for a parameter is the fully qualified name)
    private static String sliceOf(Variable face) {
        String f = face.toString();
        int b = f.lastIndexOf('[');
        return b >= 0 && f.endsWith("]") && f.startsWith("[-", b) ? f.substring(b) : "";
    }

    private static boolean sharesContent(LinkNature nature) {
        // ⊆ is #233's (elementOwnersTransitively), ∩ #139's (overlappingOwners)
        return nature == LinkNatureImpl.IS_ELEMENT_OF || nature == LinkNatureImpl.SHARES_ELEMENTS
               || nature == LinkNatureImpl.IS_SUPERSET_OF || nature.isIdenticalToOrAssignedFromTo();
    }

    /**
     * Project a caller-side variable onto graph nodes: parameters of the current method, fields
     * (plus containing fields and the receiver for this-scoped references — E4/E5), the receiver for
     * This; locals are followed through the statement's converged links (IS_ASSIGNED_FROM) until they
     * reach projectable variables.
     * <p>
     * A local that is an element of another variable ({@code i ∈ 0:items.§$s}, the loop variable of
     * {@code for (Item i : items)}) projects that container as well, deep-only ({@link DeepOnly}): modifying an
     * element modifies the container's hidden content, not the container itself. The engine's rule
     * (WriteLinksAndModification.notLinkedToModified: ∋ counts in the deep question only). The containers are
     * projected after everything the start reaches structurally, so a node reached both ways stays structural.
     */
    private Set<Object> project(MethodInfo mi, VariableData vd, Variable start) {
        return project(mi, vd, start, false);
    }

    /**
     * @param exact the write is to {@code start}'s own fields (an assignment, an array store), not somewhere in its
     *              accessible content: see {@link Util#mayBeAccessibleContent}
     */
    private Set<Object> project(MethodInfo mi, VariableData vd, Variable start, boolean exact) {
        Set<Object> out = new LinkedHashSet<>();
        Set<String> done = new HashSet<>();
        List<Variable> containers = new ArrayList<>();
        Written written = start == null ? null : new Written(start.parameterizedType(), exact);
        project(mi, vd, start, false, done, out, containers, written);
        LocalVariable reassigned = reassignedParameter(mi, vd, start);
        if (reassigned != null) project(mi, vd, reassigned, false, done, out, containers, written);
        if (start != null && currentSite != null && replacedAt.containsKey(currentSite)) {
            // 'b = clearIt(b)': the call works on the object b held before the statement
            String replaced = replacedAt.get(currentSite).stream()
                    .filter(name -> name.equals(start.simpleName())).findFirst().orElse(null);
            VariableInfoContainer vic = replaced == null || vd == null ? null : vd.variableInfoContainerOrNull(replaced);
            if (vic != null && vic.variable() instanceof LocalVariable) {
                readBefore = replaced;
                try {
                    project(mi, vd, vic.variable(), false, new HashSet<>(), out, containers, written);
                } finally {
                    readBefore = null;
                }
            }
        }
        // #232: inside 'if (x == l)', what modifies x modifies l
        if (start != null) {
            for (IdentityGuards.Guard guard : activeIdentityGuards) {
                Variable partner = guard.partnerOf(start);
                if (partner != null) project(mi, vd, partner, false, done, out, containers, written);
            }
        }
        // an element's container can be an element in turn: the list grows while we walk it
        for (int i = 0; i < containers.size(); i++) {
            project(mi, vd, containers.get(i), true, done, out, containers, written);
        }
        return out;
    }

    /*
     A statement's links are those after it. In 'b = clearIt(b)', b's are then the new object's, and the object that
     clearIt modifies, the one b held before, was not reached: 'List b = a; b = clearIt(b);' left a unmodified, as did
     'a = clearIt(a)' for a parameter a (fernflower's ExprProcessor.getTypeName, CodeLaser/maddi-mod#130). For a call
     inside the value assigned to a local or a parameter, the walk also starts from that variable's links before the
     statement. Gate NOBEFOREREASSIGNMENT.
     */
    private static final boolean NO_BEFORE_REASSIGNMENT = Gate.isSet("NOBEFOREREASSIGNMENT");
    private final Map<Element, Set<String>> replacedAt = new IdentityHashMap<>();
    private String readBefore; // the variable whose links before the statement are read, during such a walk

    private void markReplaced(Assignment a) {
        Variable target = a.variableTarget();
        if (!(target instanceof LocalVariable) && !(target instanceof ParameterInfo)) return;
        a.value().visit(e -> {
            if (e instanceof MethodCall || e instanceof ConstructorCall) {
                replacedAt.computeIfAbsent(e, k -> new HashSet<>()).add(target.simpleName());
            }
            return !(e instanceof Lambda);
        });
    }

    private static final boolean NO_REASSIGNED_PARAMETER = Gate.isSet("NOREASSIGNEDPARAMETERREACH");

    /*
     The body reads a reassigned parameter as a local of the same name (ParameterLocals), and the statements' links are
     that local's. The walk starts from the source's expressions, which name the parameter: a parameter is a node, whose
     links are not followed, so 'loc = value; loc.add(x)' left value unmodified (found with #192; the engine had it
     right). The parameter stays a node: the write may come before the reassignment. Gate NOREASSIGNEDPARAMETERREACH.
     */
    private static LocalVariable reassignedParameter(MethodInfo mi, VariableData vd, Variable start) {
        if (NO_REASSIGNED_PARAMETER || start == null || vd == null) return null;
        return Util.variableAndScopes(start)
                .filter(v -> v instanceof ParameterInfo pi && pi.methodInfo() == mi)
                .map(v -> vd.variableInfoContainerOrNull(v.simpleName()))
                .filter(vic -> vic != null && vic.variable() instanceof LocalVariable)
                .map(vic -> (LocalVariable) vic.variable())
                .findFirst().orElse(null);
    }

    private static final boolean NO_ELEMENT_FUNCTION_REACH = Gate.isSet("NOELEMENTFUNCTIONREACH");

    // the elements a library callee hands to a function: the receiver's concrete type arguments (List<LV>: LV; a map's
    // keys and values), what the function writes in when it modifies its argument
    private static List<Written> handedElements(ParameterizedType receiver) {
        if (receiver == null) return List.of();
        List<Written> out = new ArrayList<>();
        for (ParameterizedType arg : receiver.parameters()) {
            if (arg.isTypeParameter() || arg.wildcard() != null || arg.bestTypeInfo() == null
                || AnalysisHelper.isPlainObjectBestType(arg)) continue;
            out.add(new Written(arg, false));
        }
        return out;
    }

    // a node whose elements a function modified: structural when one of them may be its accessible content
    private Object elementNode(List<Written> elements, Object node) {
        if (node instanceof DeepOnly) return node;
        return elements.stream().anyMatch(w -> accessibleReach(w, node)) ? node : deepOnly(node);
    }

    /** The object a projection starts from, the one written: its declared type, and whether its own fields are. */
    private record Written(ParameterizedType type, boolean exact) {
    }

    /*
     #130: a node reached through hidden content only is still modified structurally when the object written may be
     its accessible content as well (Util.mayBeAccessibleContent): 'edge.getDestination().addLabeledEdge(edge)', the
     edge an element of the parameter's edge list, writes a Statement, and the Statement parameter's accessible content
     holds Statements. The engine's WriteLinksAndModification.mayAliasAccessibleField, the same rule.
     */
    private boolean accessibleReach(Written written, Object node) {
        if (written == null) return false;
        ParameterizedType owner = switch (node) {
            case ParameterInfo pi -> pi.parameterizedType();
            case MethodInfo m -> m.typeInfo().asParameterizedType();
            case FieldInfo fi -> fi.type();
            default -> null;
        };
        return Util.mayBeAccessibleContent(written.type(), owner, written.exact(),
                pt -> analysisHelper.typeImmutable(pt).isAtLeastImmutableHC());
    }

    /*
     A parameter is a node of mi's walk when it is mi's own, one of a method declared in mi's body (a lambda, a
     local or anonymous class), or one of the method mi is declared in (captured). Not a parameter of a method mi only names: a method reference ('filter(cls::isInstance)')
     puts Class.isInstance's own parameter among the links of the elements it lets through, and as a node, modified
     with them, its E1 edges carried the modification to the argument of every other call to Class.isInstance in the
     program (timefold's AbstractScoreDirector.isConstraintConfiguration, TestForeignParameterNode, 2026-12-04). That
     the method modifies its parameter is its own verdict's business, not what a caller does with the object after.
     Gate NOOWNPARAMETERNODE: every parameter is a node, as before.
     */
    private static final boolean NO_OWN_PARAMETER_NODE = Gate.isSet("NOOWNPARAMETERNODE");

    private static boolean ownParameter(MethodInfo mi, ParameterInfo pi) {
        if (NO_OWN_PARAMETER_NODE) return true;
        MethodInfo owner = pi.methodInfo();
        return owner == mi || declaredIn(owner, mi) || declaredIn(mi, owner);
    }

    // whether 'inner' is declared in the body of 'outer', at any depth; also used the other way round: a lambda's
    // walk sees the parameters of the method it captures them from
    private static boolean declaredIn(MethodInfo inner, MethodInfo outer) {
        for (TypeInfo t = inner.typeInfo(); t != null; ) {
            MethodInfo enclosing = t.nearestEnclosingMethod();
            if (enclosing == null) return false;
            if (enclosing == outer) return true;
            t = enclosing.typeInfo();
        }
        return false;
    }

    private void project(MethodInfo mi, VariableData vd, Variable start, boolean deepOnly, Set<String> done,
                         Set<Object> nodes, List<Variable> containers, Written written) {
        Set<Object> out = deepOnly ? new LinkedHashSet<>() : nodes;
        Deque<Variable> todo = new ArrayDeque<>();
        push(todo, start);
        // gate PROJECTTRACE=<method fqn substrings>: the walk's steps, each variable with the one it was reached from
        Map<String, String> parents = projectTraceMatches(mi.fullyQualifiedName()) ? new HashMap<>() : null;
        int containersBefore = containers.size();
        while (!todo.isEmpty()) {
            Variable v = todo.poll();
            if (v == null || !done.add(v.fullyQualifiedName())) continue;
            if (parents != null) {
                System.out.println("PROJECTTRACE " + mi.fullyQualifiedName() + " from " + start.fullyQualifiedName()
                                   + (deepOnly ? " (deep-only)" : "") + ": " + v.fullyQualifiedName() + " <- "
                                   + parents.getOrDefault(v.fullyQualifiedName(), "start"));
            }
            // an immutable object cannot be modified: a receiver/argument face of immutable type
            // contributes no nodes and implicates nothing through its scope (the projection-layer
            // mirror of the closure()'s immutable cut and the writer's immutable guard; the engine
            // analogue is TypeModIndyAnalyzerImpl.handleParameter's immutability shortcut)
            if (immutableVariable(v)) continue;
            switch (v) {
                case This thisVar -> {
                    if (mi.typeInfo().isEqualToOrInnerClassOf(thisVar.typeInfo())) out.add(mi);
                }
                case FieldReference fr -> {
                    // engine mirror: a disclaimed (@IgnoreModifications) face never implicates its
                    // field node; the scope chain still projects (Util.variableAndScopes filter)
                    if (fieldNode(mi, fr)) out.add(fr.fieldInfo());
                    if (belowDisclaimer(fr)) continue;
                    if (!NO_ASSIGNED_TO_FIELD) {
                        assignedToField(vd, fr).forEach(w -> pushT(todo, v, parents, w));
                    }
                    if (!NO_HOLDER_READ_BACK) {
                        assignedToFieldOfElement(vd, fr.scopeVariable(), fr.scope(), fr.fieldInfo())
                                .forEach(w -> pushT(todo, v, parents, w));
                    }
                    if (fr.scopeIsRecursivelyThis()) out.add(mi);
                    if (fr.scopeVariable() != null) {
                        pushT(todo, v, parents, fr.scopeVariable());
                    } else if (!NO_SHADOW_CALL_RESULT_FIELD && fr.scope() != null) {
                        // a field of an expression's result ('parent.getWrapper().getH().list.clear()'): what the
                        // result stands for, as a modifying call on it (seedAssignmentTarget's #71 rule, for a
                        // receiver or argument rather than an assignment target)
                        out.addAll(projectReceiverChain(mi, vd, fr.scope(), null));
                    }
                }
                // own or another method's: a node either way — UNLESS disclaimed. The engine's
                // Util.variableAndScopes(...).filter(!isIgnoreModifications) drops ANY disclaimed variable,
                // parameters included; only the FieldReference arm above mirrored that, so a disclaimed
                // PARAMETER handed to a @Modified parameter still got a node here and was written FALSE at
                // cutover, contradicting its own ignoreModsParameter=true. Caught by the modReach=true twin of
                // TestIgnoreModificationsOnArgument, which read true (engine) vs false (this pass).
                case ParameterInfo pi -> {
                    if (!pi.isIgnoreModifications() && ownParameter(mi, pi)) out.add(pi);
                }
                case DependentVariable dv -> {
                    if (!NO_SHADOW_CALL_RESULT_ELEMENT && dv.arrayVariable() == null && dv.arrayExpression() != null) {
                        // an element of an expression's result ('getLines()[i].slice.trim()'): what the result stands
                        // for, as for a field of one above. seedAssignmentTarget has it for 'getLines()[i] = x' (#236)
                        out.addAll(projectReceiverChain(mi, vd, dv.arrayExpression(), null));
                        continue;
                    }
                    pushT(todo, v, parents, dv.arrayVariable());
                    // an object in a slot of the method's own array parameter: that array's content
                    arrayContent(mi, dv.arrayVariable(), out);
                    // #238: the slot's object is one that was put into the array ('Conn[] a = {c}; a[0].set()')
                    if (!NO_ARRAY_SLOT_ELEMENT && dv.arrayVariable() != null) {
                        for (Variable element : arrayElementsOf(vd, dv.arrayVariable(), start, deepOnly)) {
                            pushT(todo, v, parents, element);
                        }
                    }
                    // a slot of a copy of an array ('c = a.clone(); c[0].append()', 'c[0] ∩ 0:a.§$s'): the slot's
                    // object may be one of a's, so a's content, as the engine's WriteLinksAndModification does.
                    // Gate NOSLOTOVERLAP
                    if (!NO_SLOT_OVERLAP) {
                        VariableInfoContainer vic = vd.variableInfoContainerOrNull(v.fullyQualifiedName());
                        Links links = vic == null ? null : vic.best().linkedVariables();
                        if (links != null) {
                            links.stream().filter(l -> l.linkNature() == LinkNatureImpl.OBJECT_GRAPH_OVERLAPS
                                                       && Util.virtual(l.to())
                                                       && !Util.isVirtualModification(l.to())
                                                       && l.from().fullyQualifiedName().equals(v.fullyQualifiedName())
                                                       && Util.isElementTypeOf(v.parameterizedType(),
                                                               l.to().parameterizedType()))
                                    .map(l -> Util.firstRealVariable(l.to()))
                                    .filter(c -> c != null && !c.equals(v) && !c.equals(dv.arrayVariable()))
                                    .forEach(c -> {
                                        containers.add(c);
                                        arrayContent(mi, c, out);
                                    });
                        }
                    }
                }
                default -> {
                    if (!NO_VIEW_LOCAL && v instanceof LocalVariable lv) out.addAll(projectViewLocal(mi, vd, lv));
                    if (!NO_SHARING_COPY && v instanceof LocalVariable lv) out.addAll(projectSharingCopy(mi, vd, lv));
                    if (NEW_RESULT && v instanceof LocalVariable lv) out.addAll(projectPartOfResult(mi, lv, vd));
                    hiddenContentHolders(vd, v, containers);
                    arraysOfHolder(vd, v, containers);
                    VariableInfoContainer vic = vd.variableInfoContainerOrNull(v.fullyQualifiedName());
                    if (vic != null) {
                        boolean before = readBefore != null && readBefore.equals(v.simpleName());
                        VariableInfo state = before ? vic.getPreviousOrInitial() : vic.best();
                        if (before && state.assignments().size() == 0) {
                            // not assigned yet: a reassigned parameter's local, still the caller's object
                            mi.parameters().stream().filter(pi -> pi.name().equals(v.simpleName()))
                                    .forEach(pi -> pushT(todo, v, parents, pi));
                        }
                        Links links = state.linkedVariables();
                        if (links != null) {
                            if (links.isEmpty() && links.primary() != null) {
                                pushT(todo, v, parents, links.primary());
                            } else {
                                // follow only links whose endpoint is exactly this variable: a link on a
                                // COMPONENT face (td.f <- ...) must not widen "td modified" to "td.f modified" —
                                // the engine distinguishes whole-object from per-field modification
                                links.stream().filter(ShadowModificationPass::carriesWholeObjectModification)
                                        .forEach(l -> {
                                            if (l.from().fullyQualifiedName().equals(v.fullyQualifiedName())) {
                                                pushT(todo, v, parents, l.to());
                                            }
                                            if (l.to().fullyQualifiedName().equals(v.fullyQualifiedName())) {
                                                pushT(todo, v, parents, l.from());
                                            }
                                        });
                                // #26: the local is the object another variable holds ('sb ← l.§t'): what was put there
                                if (!NO_HELD_OBJECT) {
                                    links.stream().filter(l -> l.linkNature() == LinkNatureImpl.IS_ASSIGNED_FROM
                                                               && l.from().fullyQualifiedName()
                                                                       .equals(v.fullyQualifiedName())
                                                               && l.to() instanceof FieldReference held
                                                               && holdsOneObject(held.scopeVariable() == null ? v
                                                                       : held.scopeVariable(), held))
                                            .forEach(l -> {
                                                List<Variable> co = new ArrayList<>();
                                                heldObjects(vd, ((FieldReference) l.to()).scopeVariable(), co);
                                                co.forEach(c -> pushT(todo, v, parents, c));
                                            });
                                }
                                // the local is a field of another object ('w ≺ 0:parent', a call result its callee
                                // calls a field of the receiver): modifying it modifies that object. The engine keeps
                                // such a containment only where it is genuine (#80, ExpressionVisitor), and lets the
                                // modification travel over it; the walk follows it the same way
                                if (!NO_SHADOW_CALL_RESULT_FIELD) {
                                    links.stream().filter(l -> l.linkNature() == LinkNatureImpl.IS_FIELD_OF
                                                               && !Util.virtual(l.from()) && !Util.virtual(l.to())
                                                               && l.from().fullyQualifiedName()
                                                                       .equals(v.fullyQualifiedName()))
                                            .forEach(l -> pushT(todo, v, parents, l.to()));
                                }
                                links.stream().filter(l -> l.linkNature() == LinkNatureImpl.IS_ELEMENT_OF
                                                           && l.from().fullyQualifiedName().equals(v.fullyQualifiedName()))
                                        .forEach(l -> {
                                            Variable container = Util.firstRealVariable(l.to());
                                            if (container != null) containers.add(container);
                                            // an element of the method's own array parameter: its content
                                            arrayContent(mi, container, out);
                                            // #238: an element of an array ('for (Conn x : a) x.set()') may be
                                            // any object put into it, in the element's own mode
                                            if (!NO_ARRAY_SLOT_ELEMENT && !Util.virtual(l.to())
                                                && l.to().parameterizedType().arrays() > 0) {
                                                for (Variable element : arrayElementsOf(vd, l.to(), start, deepOnly)) {
                                                    if (!element.equals(v)) pushT(todo, v, parents, element);
                                                }
                                            }
                                            if (!NO_CO_ELEMENT) {
                                                if (NO_STRUCTURAL_CO_ELEMENT) coElements(vd, l.to(), containers);
                                                else {
                                                    // #130: the element may be the co-element itself; in the
                                                    // element's own mode, structural when it is
                                                    List<Variable> co = new ArrayList<>();
                                                    coElements(vd, l.to(), co);
                                                    nestedCoElements(vd, l.to(), v, co);
                                                    co.forEach(c -> pushT(todo, v, parents, c));
                                                }
                                            }
                                            // #117: the element may be the object of an accessible field of an
                                            // owner of the container; that owner, in the element's own mode
                                            Variable aliasOwner = Util.hiddenAliasOwner(l.to(), v);
                                            if (aliasOwner != null) pushT(todo, v, parents, aliasOwner);
                                            // #134: 'rv.§$s ∩ 0:x.map.§$$s[-2]', rv filled with the elements of one
                                            // of x's values (addAll, add per element): x, deep-only, as for ≤ below.
                                            // The engine's WriteLinksAndModification rule for the same overlap
                                            // Judged on the modified object's type, as #139 judges a face's element: a
                                            // map filled with parts of x's values is no element of them (langchain4j's
                                            // JsonSchemaElementJsonUtils.toMap). Gate NOOVERLAPBYTYPE: the old,
                                            // type-blind overlap.
                                            // In a deep-only walk v holds the modified object somewhere in its hidden
                                            // content, and v's own type does not name it: the face is kept too when
                                            // its element may hold one of v's mutable type arguments at any depth.
                                            // fernflower's replaceSingleVar (#147): the Entry<Integer, FastSparseSet>
                                            // whose value is written, an element of a list overlapping VarVersionNodes,
                                            // which hold FastSparseSets in a private two-dimensional field. toMap's
                                            // Map<String, Object> has none (String immutable, Object hidden). Gate
                                            // NODEEPONLYHELDPARTS: v's own type only.
                                            if (!NO_OBJECT_GRAPH_MOD) overlappingContainers(vd, l.to(),
                                                    OVERLAP_BY_TYPE ? v.parameterizedType() : null,
                                                    OVERLAP_BY_TYPE && deepOnly && !NO_DEEP_ONLY_HELD_PARTS
                                                            ? mutableTypeArguments(v.parameterizedType()) : List.of(),
                                                    containers);
                                        });
                                // CodeLaser/maddi-mod#152: 'e ∈? 0:lst.§$s', a tentative element (of a copy of
                                // lst's elements filled in a loop): its container, deep-only, as for ∈. The engine's
                                // WriteLinksAndModification, '∋?'. Gate NOTENTATIVEELEMENTMOD
                                if (!NO_TENTATIVE_ELEMENT_MOD) {
                                    links.stream().filter(l -> l.linkNature() == LinkNatureImpl.COULD_BE_ELEMENT_OF
                                                               && Util.virtual(l.to())
                                                               && !Util.isVirtualModification(l.to())
                                                               && l.from().fullyQualifiedName()
                                                                       .equals(v.fullyQualifiedName()))
                                            .map(l -> Util.firstRealVariable(l.to()))
                                            .filter(c -> c != null && !c.equals(v))
                                            .forEach(containers::add);
                                }
                                // #62: 'tags ∩ this.map.§$$s[-2]', the whole object overlapping a container's
                                // element content (a for-each over map.values()): its container, deep-only, as for ∈.
                                // The engine's WriteLinksAndModification.overlapsAsElement
                                if (!NO_VIEW_ELEMENT_MOD) {
                                    links.stream().filter(l -> l.linkNature() == LinkNatureImpl.OBJECT_GRAPH_OVERLAPS
                                                               && Util.virtual(l.to())
                                                               && !Util.isVirtualModification(l.to())
                                                               && l.from().fullyQualifiedName()
                                                                       .equals(v.fullyQualifiedName())
                                                               && Util.isElementTypeOf(v.parameterizedType(),
                                                                       l.to().parameterizedType()))
                                            .map(l -> Util.firstRealVariable(l.to()))
                                            .filter(c -> c != null && !c.equals(v))
                                            .forEach(containers::add);
                                }
                                // #147: 'e ∩ 0:map.elements.§ts', e (an entry) may HOLD one of the face's elements
                                // as its hidden content: the face's owner, deep-only. The engine's
                                // WriteLinksAndModification.overlapsAsElement, the same rule
                                if (!Util.NO_ELEMENTS_MAY_HOLD) {
                                    links.stream().filter(l -> l.linkNature() == LinkNatureImpl.OBJECT_GRAPH_OVERLAPS
                                                               && Util.virtual(l.to())
                                                               && !Util.isVirtualModification(l.to())
                                                               && l.from().fullyQualifiedName()
                                                                       .equals(v.fullyQualifiedName()))
                                            .filter(l -> {
                                                ParameterizedType element = Util.elementTypeOfFace(l.to());
                                                return element != null
                                                       && Util.typeMayHold(v.parameterizedType(), element);
                                            })
                                            .map(l -> Util.firstRealVariable(l.to()))
                                            .filter(c -> c != null && !c.equals(v))
                                            .forEach(containers::add);
                                }
                                // #112: 'e ≤ 0:x.map.§$$s[-2]', an object from inside a container's hidden content
                                // (an element of a copy of one of its values): its container, deep-only, as for ∈
                                if (!NO_OBJECT_GRAPH_MOD) {
                                    // #104: or the whole container, 'c ≤ this.nested' (for (C c : nested.get(i))), as
                                    // the engine's ≥ rule takes either face
                                    links.stream().filter(l -> l.linkNature() == LinkNatureImpl.IS_IN_OBJECT_GRAPH
                                                               && (Util.virtual(l.to())
                                                                   ? !Util.isVirtualModification(l.to())
                                                                   : !NO_WHOLE_CONTAINER && !l.to().equals(v))
                                                               && l.from().fullyQualifiedName()
                                                                       .equals(v.fullyQualifiedName()))
                                            .map(l -> Util.firstRealVariable(l.to()))
                                            .filter(Objects::nonNull)
                                            .forEach(containers::add);
                                    containersBeforeCall(vic, state, v).forEach(containers::add);
                                    // the same fact is often stored on the container's side only: '0:x.map.§$$s ≥ e'
                                    String vFqn = v.fullyQualifiedName();
                                    vd.variableInfoStream().forEach(other -> {
                                        Links ol = other.linkedVariables();
                                        if (ol == null) return;
                                        ol.stream().filter(l -> l.linkNature() == LinkNatureImpl.OBJECT_GRAPH_CONTAINS
                                                                && Util.virtual(l.from())
                                                                && !Util.isVirtualModification(l.from())
                                                                && l.to().fullyQualifiedName().equals(vFqn))
                                                .map(l -> Util.firstRealVariable(l.from()))
                                                .filter(Objects::nonNull)
                                                .forEach(containers::add);
                                    });
                                }
                            }
                        }
                    }
                }
            }
        }
        if (parents != null) {
            System.out.println("PROJECTTRACE " + mi.fullyQualifiedName() + " from " + start.fullyQualifiedName()
                               + ": nodes " + out.stream().map(Report::label).sorted().toList() + ", containers "
                               + containers.subList(containersBefore, containers.size()).stream()
                                       .map(Variable::fullyQualifiedName).toList());
        }
        if (deepOnly) out.forEach(node -> nodes.add(accessibleReach(written, node) ? node : deepOnly(node)));
    }

    /*
     A call that modifies a local and keeps an argument in it replaces the local's precise link by one of its hidden
     content: after 't.put(value)', 't ≤ x.rowType.fields.§es' has become 't.§$ ≤ x.rowType.fields.§es' and 't ≤ x'
     (trino's EntriesTable, TypeUtils.writeNativeValue), and the fields in between were not reached. The call modifies
     the object the local held before it: where the statement does not assign the local, 't ≤ F' of before counts, but
     only for an F that the local's hidden content is now in. The other links of before are not taken: they can be gone
     for a reason. Gate NOLINKSBEFORECALL.
     */
    private static Stream<Variable> containersBeforeCall(VariableInfoContainer vic, VariableInfo state, Variable v) {
        Links links = state.linkedVariables();
        if (NO_LINKS_BEFORE_CALL || links == null || !(v instanceof LocalVariable)) return Stream.of();
        VariableInfo previous = vic.getPreviousOrInitial();
        if (previous == state || previous.assignments().size() != state.assignments().size()) return Stream.of();
        Links earlier = previous.linkedVariables();
        // not Links.equals, which compares the primary only
        if (earlier == null || earlier == links) return Stream.of();
        Set<String> facesOfContent = links.stream()
                .filter(l -> l.linkNature() == LinkNatureImpl.IS_IN_OBJECT_GRAPH && Util.virtual(l.from())
                             && !Util.isVirtualModification(l.from()) && v.equals(Util.firstRealVariable(l.from())))
                .map(l -> l.to().fullyQualifiedName()).collect(Collectors.toSet());
        if (facesOfContent.isEmpty()) return Stream.of();
        return earlier.stream()
                .filter(l -> l.linkNature() == LinkNatureImpl.IS_IN_OBJECT_GRAPH
                             && l.from().fullyQualifiedName().equals(v.fullyQualifiedName())
                             && Util.virtual(l.to()) && !Util.isVirtualModification(l.to())
                             && facesOfContent.contains(l.to().fullyQualifiedName()))
                .map(l -> Util.firstRealVariable(l.to())).filter(Objects::nonNull);
    }

    private static final boolean NO_LINKS_BEFORE_CALL = Gate.isSet("NOLINKSBEFORECALL");

    private static final boolean OVERLAP_BY_TYPE = System.getenv("NOOVERLAPBYTYPE") == null;

    private static final boolean NO_DEEP_ONLY_HELD_PARTS = Gate.isSet("NODEEPONLYHELDPARTS");

    // the type arguments of 'type', at any depth, that may be modified objects: not a type parameter, a wildcard,
    // Object, or an immutable type
    private List<ParameterizedType> mutableTypeArguments(ParameterizedType type) {
        if (type == null) return List.of();
        List<ParameterizedType> out = new ArrayList<>();
        collectMutableTypeArguments(type, out, 0);
        return out;
    }

    private void collectMutableTypeArguments(ParameterizedType type, List<ParameterizedType> out, int depth) {
        if (depth > 3) return;
        for (ParameterizedType arg : type.parameters()) {
            if (arg.isTypeParameter() || arg.wildcard() != null || arg.bestTypeInfo() == null
                || AnalysisHelper.isPlainObjectBestType(arg)) continue;
            if (!analysisHelper.typeImmutable(arg.copyWithoutArrays()).isAtLeastImmutableHC()) out.add(arg);
            collectMutableTypeArguments(arg, out, depth + 1);
        }
    }

    // whether an element of 'face' may hold an object of type 'part' at any depth, through its fields (#147)
    private static boolean faceElementMayHold(Variable face, ParameterizedType part) {
        ParameterizedType pt = face.parameterizedType();
        if (pt == null) return true;
        ParameterizedType e = pt.copyWithoutArrays();
        if (e.isTypeParameter() || e.bestTypeInfo() == null) return true;
        if (Util.mayBeSameObject(part, e)) return true;
        for (ParameterizedType t : Util.accessibleTypes(e)) {
            if (t.arrays() == part.arrays() && Util.mayBeSameObject(t, part)) return true;
        }
        return false;
    }

    private static final String[] PROJECTTRACE = System.getenv("PROJECTTRACE") == null ? null
            : System.getenv("PROJECTTRACE").split(",");

    private static boolean projectTraceMatches(String fqn) {
        if (PROJECTTRACE == null) return false;
        for (String s : PROJECTTRACE) if (!s.isBlank() && fqn.contains(s)) return true;
        return false;
    }

    private static void pushT(Deque<Variable> todo, Variable from, Map<String, String> parents, Variable v) {
        if (v == null || downcastCut(from, v)) return;
        todo.add(v);
        if (parents != null) parents.putIfAbsent(v.fullyQualifiedName(), from.fullyQualifiedName());
    }

    /*
     A modification counts for a variable only as far as its declared type sees it (Bart, 2026-12-13, the 11-19
     definition: declared types; a subclass's own content is hidden). An object declared java.lang.Object shows none of
     its content, so the walk does not step from a variable of another type onto one declared Object: in
     'Object o = valueField; if (o instanceof Deleg d) d.run()', d's modification stops at d, and neither o nor
     valueField nor its owner is modified (guava AbstractFutureState.valueField, and through it every value set into
     a future, Function.apply's input, Cache.put's key, ...). Declared types other than Object would need to know
     whether the modified content is visible in them: not cut. A parameter declared Object stays reachable
     ('void m(Object o) { ((List) o).add(1); }' modifies o for its callers) unless DOWNCASTCUTPARAMS=1 (open point).
     Gate NODOWNCASTCUT.
     */
    private static final boolean NO_DOWNCAST_CUT = Gate.isSet("NODOWNCASTCUT");
    private static final boolean DOWNCAST_CUT_PARAMS = Gate.isSet("DOWNCASTCUTPARAMS");

    /*
     @Modified(downcast = true, downcastTo = {..}) put to use (Bart, 2026-12-13): a parameter declared java.lang.Object
     has no modification surface, so the callee modifies it only after a downcast, to the types DOWNCAST_PARAMETER
     records for the parameter itself ('void m(Object o) { ((List) o).add(1); }': List). An argument whose static type
     cannot be cast to any of them ('m("abc")') is not modified by that call; one that can ('m(list)', an Object, a
     type parameter, an interface a subclass may add) still is. Only for the parameter's own variable: a cast of a
     field of it or of a local derived from it is not recorded under the parameter. Gate NODOWNCASTTO.
     */
    private static final boolean NO_DOWNCAST_TO = Gate.isSet("NODOWNCASTTO");

    private static boolean downcastExcludes(ParameterInfo pi, List<Expression> argumentExpressions) {
        if (NO_DOWNCAST_TO || pi.isVarArgs() || pi.index() >= argumentExpressions.size()
            || !AnalysisHelper.isPlainObject(pi.parameterizedType())) {
            return false;
        }
        Value.VariableToTypeInfoSet casts = pi.analysis().getOrNull(PropertyImpl.DOWNCAST_PARAMETER,
                ValueImpl.VariableToTypeInfoSetImpl.class);
        if (casts == null) return false;
        Set<TypeInfo> targets = null;
        for (Map.Entry<Variable, Set<TypeInfo>> e : casts.variableToTypeInfoSet().entrySet()) {
            if (e.getKey() instanceof ParameterInfo p && p.equals(pi)) targets = e.getValue();
        }
        if (targets == null || targets.isEmpty()) return false;
        ParameterizedType argType = argumentExpressions.get(pi.index()).parameterizedType();
        TypeInfo a = argType == null || argType.arrays() > 0 || argType.isTypeParameter() || argType.isUnionType()
                ? null : argType.typeInfo();
        if (a == null || a.isJavaLangObject()) return false;
        for (TypeInfo t : targets) {
            if (castable(a, t)) return false;
        }
        return true;
    }

    // a reference of static type a may point to an object of type t (Java's cast rule, without type arguments)
    private static boolean castable(TypeInfo a, TypeInfo t) {
        if (a.equals(t) || a.superTypesExcludingJavaLangObject().contains(t)
            || t.superTypesExcludingJavaLangObject().contains(a)) {
            return true;
        }
        if (a.isInterface() && t.isInterface()) return true;
        if (a.isInterface()) return !t.isFinal();
        if (t.isInterface()) return !a.isFinal();
        return false;
    }

    private static boolean downcastCut(Variable from, Variable to) {
        if (NO_DOWNCAST_CUT || from == null || from == to) return false;
        if (to instanceof ParameterInfo && !DOWNCAST_CUT_PARAMS) return false;
        ParameterizedType toType = to.parameterizedType();
        ParameterizedType fromType = from.parameterizedType();
        return toType != null && fromType != null && AnalysisHelper.isPlainObject(toType) && toType.arrays() == 0
               && (!AnalysisHelper.isPlainObject(fromType) || !NO_OBJECT_SOURCE_CUT && writtenDowncast(from));
    }

    /*
     Only a downcast written in the source counts for an Object source (Bart 2026-12-14): an Object parameter the
     method itself casts or pattern-matches (DOWNCAST_PARAMETER, getDoneValue's 'obj instanceof Failure'). The implicit
     downcast of generic substitution -- an Object argument that reaches an implementation's Supplier parameter through
     Function.apply(F) and the compiler's bridge -- is technically the same, but semantically too weak to cut on
     (LocalCache.invalidateAll's 'for (Object key : keys) remove(key)'). Gate OBJECTSOURCECUTANY restores that.
     */
    private static final boolean OBJECT_SOURCE_CUT_ANY = Gate.isSet("OBJECTSOURCECUTANY");

    private static boolean writtenDowncast(Variable from) {
        if (OBJECT_SOURCE_CUT_ANY) return true;
        if (!(from instanceof ParameterInfo pi)) return false;
        Value.VariableToTypeInfoSet casts = pi.analysis().getOrNull(PropertyImpl.DOWNCAST_PARAMETER,
                ValueImpl.VariableToTypeInfoSetImpl.class);
        if (casts == null) return false;
        for (Map.Entry<Variable, Set<TypeInfo>> e : casts.variableToTypeInfoSet().entrySet()) {
            if (e.getKey() instanceof ParameterInfo p && p.equals(pi) && !e.getValue().isEmpty()) return true;
        }
        return false;
    }

    /*
     The source declared Object too (guava's AbstractFuture.getDoneValue(Object obj) -> valueField, test-manager
     2026-12-13): an Object has no modification surface, so an Object parameter or local that carries a modification
     got it through a downcast one step earlier, which the parameter exemption above let through. Ruling (a) holds
     for the next step: the Object field or local it flows into is not marked. Gate NOOBJECTSOURCECUT.
     */
    private static final boolean NO_OBJECT_SOURCE_CUT = Gate.isSet("NOOBJECTSOURCECUT");

    /*
     The summary's side of ruling (a): a method's modified set keeps 'this.valueField' when a callee modified the object
     after a downcast (done(valueField), maddi-bug's TestObjectFieldModifiedThroughDowncast); the engine drops it from
     the statement-level verdict only (WriteLinksAndModification.objectField), and the summary entry seeded the field
     node here. A field declared Object has no modification surface: no field node seed from it. The owner (the
     receiver, the scopes) keeps its seed. Gate NOOBJECTFIELDSEED.
     */
    private static final boolean NO_OBJECT_FIELD_SEED = Gate.isSet("NOOBJECTFIELDSEED");

    private static boolean objectFieldSeedCut(FieldReference fr) {
        if (NO_OBJECT_FIELD_SEED || NO_DOWNCAST_CUT) return false;
        ParameterizedType pt = fr.fieldInfo().type();
        return pt != null && pt.arrays() == 0 && AnalysisHelper.isPlainObject(pt);
    }

    /*
     CodeLaser/maddi-mod#147: 'e.§$$.§$ ← $__rv3', the modified object assigned into another variable's hidden content
     (an entry's value, out of getValue()): that variable, deep-only, whichever side stores the link. The engine's
     WriteLinksAndModification rule for the same assignment. Gate NOELEMENTSMAYHOLD.
     */
    private static void hiddenContentHolders(VariableData vd, Variable v, List<Variable> containers) {
        if (Util.NO_ELEMENTS_MAY_HOLD) return;
        String vFqn = v.fullyQualifiedName();
        vd.variableInfoStream().forEach(vi -> {
            Links links = vi.linkedVariables();
            if (links == null) return;
            links.stream().forEach(l -> {
                Variable face = null;
                if (l.linkNature() == LinkNatureImpl.IS_ASSIGNED_FROM && l.to().fullyQualifiedName().equals(vFqn)) {
                    face = l.from();
                } else if (l.linkNature() == LinkNatureImpl.IS_ASSIGNED_TO
                           && l.from().fullyQualifiedName().equals(vFqn)) {
                    face = l.to();
                }
                if (face == null || !Util.virtual(face) || Util.isVirtualModification(face)) return;
                Variable holder = Util.firstRealVariable(face);
                if (holder != null && !holder.equals(v) && !containers.contains(holder)) containers.add(holder);
            });
        });
    }

    /*
     CodeLaser/maddi-mod#115: what a stream's elements come from. Down the receiver chain through calls whose result's
     hidden content is (part of) their receiver's ('stream()', 'filter(..)': 'stream.§$s ⊆ this.§$s'), to a variable,
     projected as usual. The projection of the whole result (projectReceiverChain) follows only links that carry the
     object's own modification, which these do not.
     */
    private Set<Object> elementSources(MethodInfo mi, VariableData vd, Expression receiver, int depth) {
        return elementSources(mi, vd, receiver, depth, null);
    }

    // half not null: the elements are one half of a map's content, '[-2]' for 'm.values().iterator()': on to where the
    // map's values came from, not its keys (TestContentSharers.keysShared)
    private Set<Object> elementSources(MethodInfo mi, VariableData vd, Expression receiver, int depth, String half) {
        Expression e = receiver;
        while (e instanceof EnclosedExpression ee) e = ee.inner();
        if (e instanceof VariableExpression ve) {
            if (NO_ELEMENT_SOURCES) return project(mi, vd, ve.variable());
            // the variable, and those its elements come from, transitively (the links run both ways)
            Set<Object> out = new LinkedHashSet<>();
            List<Variable> todo = new ArrayList<>(List.of(ve.variable()));
            Set<Variable> seen = new HashSet<>(todo);
            while (!todo.isEmpty() && seen.size() <= 16) {
                Variable v = todo.removeFirst();
                out.addAll(project(mi, vd, v));
                for (Variable owner : elementOwners(vd, v, half)) if (seen.add(owner)) todo.add(owner);
                half = null; // the owner's own faces are its own
            }
            return out;
        }
        if (!(e instanceof MethodCall call) || depth > 16 || call.methodInfo() == null) {
            return Set.of();
        }
        MethodLinkedVariables mlv = call.methodInfo().analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                MethodLinkedVariablesImpl.class);
        if (mlv == null) return Set.of();
        Set<Object> out = new LinkedHashSet<>();
        boolean fromReceiver = false;
        Set<String> halves = new HashSet<>();
        Set<ParameterInfo> fromParameters = new LinkedHashSet<>();
        for (Link l : mlv.ofReturnValue()) {
            if (!Util.virtual(l.from()) || Util.isVirtualModification(l.from())
                || !Util.virtual(l.to()) || Util.isVirtualModification(l.to())
                || !(l.linkNature() == LinkNatureImpl.IS_SUBSET_OF || l.linkNature() == LinkNatureImpl.SHARES_ELEMENTS
                     || l.linkNature().isIdenticalToOrAssignedFromTo()
                     || !NO_ELEMENT_SOURCES && l.linkNature() == LinkNatureImpl.IS_IN_OBJECT_GRAPH
                     // 'findFirst()': the result's content is one of the receiver's elements ('rv.§$ ∈ this.§$s'), so
                     // a function handed it ('.ifPresent(lv -> lv.sig = s)') is handed an element of the source (#159,
                     // gate NOELEMENTFUNCTIONREACH)
                     || !NO_ELEMENT_FUNCTION_REACH && l.linkNature() == LinkNatureImpl.IS_ELEMENT_OF)) {
                continue;
            }
            Variable to = Util.firstRealVariable(l.to());
            // #263: or a field of the receiver, of a parameter ('pending(box)': 'pending.§$s ⊆ 0:box.items.§$s')
            Variable root = to == null || NO_FIELD_ELEMENT_SOURCES ? to : Util.primary(to);
            if (root instanceof This) {
                fromReceiver = true;
                halves.add(faceSlice(l.to()));
            } else if (!NO_ELEMENT_SOURCES && root instanceof ParameterInfo pi && pi.methodInfo() == call.methodInfo()) {
                fromParameters.add(pi);
            }
        }
        if (fromReceiver && call.object() != null) {
            String only = halves.size() == 1 ? halves.iterator().next() : null;
            out.addAll(elementSources(mi, vd, call.object(), depth + 1, only == null || only.isEmpty() ? null : only));
        }
        // the call below 'stream()' returns the container itself, or an element that is one ('c.items().stream()',
        // 'm.get(k).stream()'): no content link, the result is projected as when it is the receiver itself
        // (at depth 0 the caller has done so). TestElementsOfGetterResult
        if (!NO_CALL_RESULT_ELEMENT_SOURCE && depth > 0 && !fromReceiver && fromParameters.isEmpty()) {
            out.addAll(projectReceiverChain(mi, vd, call, null));
        }
        if (!NO_FUNCTION_ELEMENT_SOURCE && call.object() != null && functionHandsOutPart(call)) {
            out.addAll(elementSources(mi, vd, call.object(), depth + 1));
        }
        // CodeLaser/maddi-mod#138: or a parameter's ('extract(parts)': 'extract.§$s ⊆ 0:parts.§$s')
        for (ParameterInfo pi : fromParameters) {
            if (pi.index() < call.parameterExpressions().size()) {
                out.addAll(elementSources(mi, vd, call.parameterExpressions().get(pi.index()), depth + 1));
            }
        }
        return out;
    }

    /*
     CodeLaser/maddi-mod#310: 'lists.stream().map(l -> l.get(0))', 'lists.stream().flatMap(l -> l.stream())': the
     result's elements are what the function makes of the receiver's elements. They are parts of those when the
     function's own summary says so: the object it returns is (an element or a field of) its argument, or, when the
     function returns the container ('flatMap'), that container's content is its argument's. Not a new object that
     shares or holds something of the argument ('map(l -> new ArrayList<>(l))'): see #218. Gate NOFUNCTIONELEMENTSOURCE.
     */
    private static final boolean NO_FUNCTION_ELEMENT_SOURCE = Gate.isSet("NOFUNCTIONELEMENTSOURCE");
    // #310: 'lists.stream().findFirst().get().touch()', the container of the element is itself a call's result
    private static final boolean NO_CALL_CONTAINER_SOURCE = Gate.isSet("NOCALLCONTAINERSOURCE");

    private static boolean functionHandsOutPart(MethodCall call) {
        MethodInfo callee = call.methodInfo();
        if (callee.isStatic() || !callee.typeInfo().compilationUnit().externalLibrary()) return false;
        for (ParameterInfo pi : callee.parameters()) {
            if (pi.isVarArgs() || pi.index() >= call.parameterExpressions().size() || !PassedFunction.functional(pi)) {
                continue;
            }
            ParameterizedType functional = pi.parameterizedType();
            MethodInfo sam = functional.typeInfo() == null ? null : functional.typeInfo().singleAbstractMethod();
            if (sam == null || sam.parameters().size() != 1) continue;
            ParameterizedType in = argumentFor(functional, sam.parameters().getFirst().parameterizedType());
            if (in == null || in.typeParameter() == null || in.typeParameter().isMethodTypeParameter()) continue;
            // the type parameter the method introduces for its result: 'R', or 'Stream<R>' (flatMap)
            ParameterizedType made = argumentFor(functional, sam.returnType());
            if (made == null) continue;
            boolean resultItself = made.typeParameter() != null;
            if (made.extractTypeParameters().stream().noneMatch(tp -> tp.isMethodTypeParameter()
                    && callee.returnType().extractTypeParameters().contains(tp))) continue;
            if (handsOutPart(unwrap(call.parameterExpressions().get(pi.index())), resultItself)) return true;
        }
        return false;
    }

    // Function<T, R>, 'T' -> the type argument written for it; null when the type is not one of its parameters
    private static ParameterizedType argumentFor(ParameterizedType functional, ParameterizedType formal) {
        TypeParameter tp = formal.typeParameter();
        if (tp == null || formal.arrays() > 0 || tp.isMethodTypeParameter()
            || tp.getOwner().getLeft() != functional.typeInfo()
            || tp.getIndex() >= functional.parameters().size()) return null;
        return functional.parameters().get(tp.getIndex());
    }

    private static boolean handsOutPart(Expression function, boolean resultItself) {
        MethodInfo target;
        boolean unbound = false;
        if (function instanceof Lambda lambda) {
            target = lambda.methodInfo();
        } else if (function instanceof MethodReference mr && !mr.methodInfo().isConstructor()) {
            target = mr.methodInfo();
            unbound = !target.isStatic() && mr.scope() instanceof TypeExpression;
        } else {
            return false;
        }
        MethodLinkedVariables mlv = target.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                MethodLinkedVariablesImpl.class);
        if (mlv == null || mlv.ofReturnValue().primary() == null) return false;
        String resultFqn = mlv.ofReturnValue().primary().fullyQualifiedName();
        // 'new ArrayList<>(l)' has 'apply.§m ← 0:l.§m' as well, and is no view of l
        boolean created = mlv.ofReturnValue().stream().anyMatch(l -> l.linkNature().isIdenticalToOrAssignedFromTo()
                && resultFqn.equals(l.from().fullyQualifiedName()) && l.to() instanceof ObjectCreationVariable);
        for (Link l : mlv.ofReturnValue()) {
            Variable root = Util.primary(l.to());
            boolean ofArgument = unbound
                    ? root instanceof This || root instanceof FieldReference fr && fr.scopeIsRecursivelyThis()
                    : root instanceof ParameterInfo pi && pi.methodInfo() == target && pi.index() == 0;
            if (!ofArgument) continue;
            LinkNature nature = l.linkNature();
            // the result shares its argument's modification: it is the argument, a part of it, or a view of it
            if (resultItself && !created && Util.isVirtualModification(l.from()) && nature.isIdenticalToOrAssignedFromTo()) {
                return true;
            }
            if (Util.isVirtualModification(l.from()) || Util.isVirtualModification(l.to())) continue;
            boolean itself = resultFqn.equals(l.from().fullyQualifiedName());
            if (resultItself ? itself && (nature == LinkNatureImpl.IS_ELEMENT_OF || nature.isIdenticalToOrAssignedFromTo())
                    : itself && nature.isIdenticalToOrAssignedFromTo()
                      || Util.virtual(l.from())
                         && (nature == LinkNatureImpl.IS_SUBSET_OF || nature == LinkNatureImpl.SHARES_ELEMENTS
                             || nature == LinkNatureImpl.CONTAINS_AS_MEMBER || nature.isIdenticalToOrAssignedFromTo())) {
                return true;
            }
        }
        return false;
    }

    /*
     CodeLaser/maddi-mod#138: the variables v's elements come from, by the links of v's hidden content to theirs
     ('l.§$s ⊆ 0:parts.§$s', 'sts.§$s ≤ 0:items.§$s'), either side storing it. Not '∩': #134's overlap rules, with
     their type checks. Gate NOELEMENTSOURCES.
     */
    private static final boolean NO_ELEMENT_SOURCES = Gate.isSet("NOELEMENTSOURCES");
    // #263: a source's field ('0:box.items.§$s') counts as its holder's; gate NOFIELDELEMENTSOURCES
    private static final boolean NO_FIELD_ELEMENT_SOURCES = Gate.isSet("NOFIELDELEMENTSOURCES");
    // gate: the elements of a call's result, below another call, have no source
    private static final boolean NO_CALL_RESULT_ELEMENT_SOURCE = Gate.isSet("NOCALLRESULTELEMENTSOURCE");
    // #233, the two halves: a call result as an argument, and an element of a view of another container
    private static final boolean NO_CALL_RESULT_ARGUMENT = Gate.isSet("NOCALLRESULTARGUMENT");
    private static final boolean NO_ELEMENT_OWNER_REACH = Gate.isSet("NOELEMENTOWNERREACH");

    /*
     The containers a call's result is an element of ('m.get(k)': 'rv ∈ this.§$$s'), or the hidden content of (#147),
     projected caller-side as modifying the result modifies them (projectReceiverChain's element rules). Also the
     argument rule's, for an argument that is a call result (#233), which takes only these: a result that IS the
     receiver or an argument ('getOrDefault(a, b)') is the argument's own link work.
     */
    private void elementOfContainers(MethodInfo mi, VariableData vd, MethodCall mc, MethodInfo callee,
                                     MethodLinkedVariables mlv, String resultFqn, Set<Object> out) {
        // the result is an element of the receiver or of an argument ('m.get(k).touch()': 'rv ∈ this.§$$s'):
        // modifying it modifies that object's hidden content, deep-only (see project)
        if (resultFqn != null) {
            for (Link link : mlv.ofReturnValue()) {
                // #147: or the result IS the receiver's hidden content ('getValue→this.§kv.§v', Map.Entry's
                // value): the same, deep-only. Gate NOELEMENTSMAYHOLD
                boolean hiddenContentItself = !Util.NO_ELEMENTS_MAY_HOLD
                                              && (link.linkNature() == LinkNatureImpl.IS_ASSIGNED_TO
                                                  || link.linkNature() == LinkNatureImpl.IS_ASSIGNED_FROM)
                                              && Util.virtual(link.to())
                                              && !Util.isVirtualModification(link.to());
                if (link.linkNature() != LinkNatureImpl.IS_ELEMENT_OF && !hiddenContentItself
                    || !resultFqn.equals(link.from().fullyQualifiedName())) continue;
                if (!NO_FIELD_CONTENT && mc.object() != null
                    && Util.firstRealVariable(link.to()) instanceof FieldReference held && held.scopeIsRecursivelyThis()
                    && callee.typeInfo().isEqualToOrInnerClassOf(held.fieldInfo().owner())) {
                    elementOfField(mi, vd, mc, held, out);
                    continue;
                }
                Expression container = switch (Util.firstRealVariable(link.to())) {
                    case This thisVar when callee.typeInfo().isEqualToOrInnerClassOf(thisVar.typeInfo()) ->
                            mc.object();
                    case ParameterInfo pi when pi.methodInfo() == callee
                                               && pi.index() < mc.parameterExpressions().size() ->
                            mc.parameterExpressions().get(pi.index());
                    case null, default -> null;
                };
                // 'x.fs.get(0)': an object in a field of a parameter
                if (container != null && unwrap(container) instanceof VariableExpression ve) {
                    fieldContent(mi, ve.variable(), out);
                }
                // #130: unless the result may be the container's accessible content too
                Written written = new Written(mc.parameterizedType(), false);
                // (a node the container's projection reached deep-only is judged on what it wraps: #147, the
                // entry's map reached through the entry's ∩)
                projectReceiverChain(mi, vd, container, null).forEach(node ->
                        out.add(accessibleReach(written, unwrap(node)) ? unwrap(node) : deepOnly(node)));
                /*
                 #233: the container's elements may come from another variable's ('it = es.iterator()':
                 'it.§es ⊆ 0:es.§es'), so the result is one of that variable's elements too: 'it.next().touch()'
                 modifies es's hidden content, as the ∈ path of project does for 'for (E e : es)'. The owners
                 by #138's element-owner links, transitively, each hop on the face the result is an element of: a map value's owners are not its keys' ('ranges.computeIfAbsent(c, ..).addAll(..)' does not
                 modify where c came from). Gate NOELEMENTOWNERREACH.
                 */
                if (container instanceof VariableExpression cve) {
                    for (Variable array : arraysBehind(vd, cve.variable(), faceSlice(link.to()))) {
                        project(mi, vd, array).forEach(node ->
                                out.add(accessibleReach(written, unwrap(node)) ? unwrap(node) : deepOnly(node)));
                    }
                }
                if (!NO_ELEMENT_OWNER_REACH && container instanceof VariableExpression cve) {
                    for (Variable owner : elementOwnersTransitively(vd, cve.variable(), faceSlice(link.to()))) {
                        project(mi, vd, owner).forEach(node ->
                                out.add(accessibleReach(written, unwrap(node)) ? unwrap(node) : deepOnly(node)));
                    }
                }
                /*
                 #139: the container's hidden content may overlap another's ('e.§$s ∩ 0:c.succ.§$$s[-2]', e
                 gathered from c's lists, #134): modifying an element of e modifies that owner too, deep-only.
                 The ∈ path of project does this for an element held in a local; a call result ('e.get(0)')
                 takes this one. Gate NONESTEDGATHERED.
                 */
                if (!NO_NESTED_GATHERED && container instanceof VariableExpression cve) {
                    List<Variable> owners = new ArrayList<>();
                    overlappingOwners(vd, cve.variable(), faceSlice(link.to()), mc.parameterizedType(), owners);
                    for (Variable owner : owners) {
                        project(mi, vd, owner).forEach(node ->
                                out.add(accessibleReach(written, unwrap(node)) ? unwrap(node) : deepOnly(node)));
                    }
                }
                // #310: the container is a call's result, its elements those of a variable further down the chain
                if (!NO_CALL_CONTAINER_SOURCE && unwrap(container) instanceof MethodCall inner) {
                    elementSources(mi, vd, inner, 0).forEach(node ->
                            out.add(accessibleReach(written, unwrap(node)) ? unwrap(node) : deepOnly(node)));
                }
                // a fresh copy's elements are its argument's ('new ArrayList<>(b).get(0).touch()'), see capture
                if (unwrap(container) instanceof ConstructorCall cc && cc.callsConstructorOfCreatedType()) {
                    MethodLinkedVariables ctorLinks = cc.constructor().analysis().getOrNull(
                            MethodLinkedVariablesImpl.METHOD_LINKS, MethodLinkedVariablesImpl.class);
                    if (ctorLinks != null) {
                        for (ParameterInfo pi : cc.constructor().parameters()) {
                            if (pi.index() >= ctorLinks.ofParameters().size()
                                || pi.index() >= cc.parameterExpressions().size()) break;
                            if (capture(ctorLinks, pi) != Capture.CONTENT) continue;
                            projectReceiverChain(mi, vd, cc.parameterExpressions().get(pi.index()), null)
                                    .forEach(node -> out.add(deepOnly(node)));
                        }
                    }
                }
                // the container's face is linked to another variable's ('0:d.§v ∈ 1:c.§es' after d.set(c.get(0))):
                // the result is in that variable's content too. See contentSharers
                        if (container instanceof VariableExpression) {
                    contentSharers(mi, vd, container, sliceOf(link.to())).forEach(node ->
                            out.add(accessibleReach(written, unwrap(node)) ? unwrap(node) : deepOnly(node)));
                }
                /*
                 CodeLaser/maddi-mod#154: the result may be any element the container was given ('l.§$s ∋ 0:b',
                 'Arrays.asList(a, b)' or 'l.add(b)'): that object itself, in the result's own mode, as the ∈
                 path of project takes the co-elements of an element held in a local (#113, #130). Gate
                 NOCALLRESULTCOELEMENT.
                 */
                if (!NO_CALL_RESULT_CO_ELEMENT && !NO_CO_ELEMENT && container instanceof VariableExpression cve) {
                    List<Variable> co = new ArrayList<>();
                    coElementsOfOwner(vd, cve.variable(), faceSlice(link.to()), co);
                    if (!NO_HELD_OBJECT && hiddenContentItself) heldObjects(vd, cve.variable(), co);
                    for (Variable c : co) {
                        project(mi, vd, c).forEach(node -> out.add(NO_STRUCTURAL_CO_ELEMENT ? deepOnly(node) : node));
                    }
                }
                /*
                 #236: the same when the container is itself a call result ('query(root).get(0).n++'): its
                 elements are what that callee's summary says its result holds ('query.§es ∋ 0:root.child'),
                 translated to the call's receiver or arguments, in the result's own mode. Gate
                 NOCALLRESULTMEMBER.
                 */
                if (!NO_CALL_RESULT_MEMBER && !NO_CO_ELEMENT && unwrap(container) instanceof MethodCall inner) {
                    for (Object node : callResultMembers(mi, vd, inner)) {
                        out.add(NO_STRUCTURAL_CO_ELEMENT ? deepOnly(node) : node);
                    }
                }
            }
        }
    }

    /*
     CodeLaser/maddi-mod#311: a class that keeps a list or an array in a field, and hands out an element of it:
     'E get(int i) { return fs.get(i); }', 'get ∈ this.fs.§es'. 'x.get(0).touch()' modifies what 'x.fs.get(0).touch()'
     does: x and its field fs, in their content, and the objects that were put there. Those are found where the
     container was made: 'x = new LF(List.of(a, b))' in the same method ('x.fs.§es ∋ 0:a'), or, when x is a parameter,
     at the call sites, through FieldContent(x, fs). By field: a modified element of one list says nothing about
     what is in another. Gate NOFIELDCONTENT.
     */
    private static final boolean NO_FIELD_CONTENT = Gate.isSet("NOFIELDCONTENT");

    /** the objects in a field of a parameter; as {@link Content}, never written */
    private record FieldContent(ParameterInfo parameter, FieldInfo field) {
    }

    private void fieldContent(MethodInfo mi, Variable container, Set<Object> out) {
        if (!NO_FIELD_CONTENT && container instanceof FieldReference fr && fr.scopeVariable() instanceof ParameterInfo own
            && ownParameter(mi, own) && !belowDisclaimer(fr)) {
            out.add(new FieldContent(own, fr.fieldInfo()));
        }
    }

    private void elementOfField(MethodInfo mi, VariableData vd, MethodCall mc, FieldReference held, Set<Object> out) {
        if (belowDisclaimer(held)) return;
        Written written = new Written(mc.parameterizedType(), false);
        Variable v = held;
        while (v instanceof FieldReference fr) {
            if (fieldNode(mi, fr)) out.add(accessibleReach(written, fr.fieldInfo()) ? fr.fieldInfo()
                    : deepOnly(fr.fieldInfo()));
            v = fr.scopeVariable();
        }
        projectReceiverChain(mi, vd, mc.object(), null).forEach(node ->
                out.add(accessibleReach(written, unwrap(node)) ? unwrap(node) : deepOnly(node)));
        if (!(held.scopeVariable() instanceof This)) return;
        if (unwrap(mc.object()) instanceof VariableExpression ve && ve.variable() instanceof ParameterInfo own
            && ownParameter(mi, own) && !own.isIgnoreModifications()) {
            out.add(new FieldContent(own, held.fieldInfo()));
        }
        out.addAll(objectsInField(mi, vd, mc.object(), null, held.fieldInfo()));
    }

    // the fields of a parameter's type that may hold objects
    private final Map<TypeInfo, List<FieldInfo>> contentFields = new HashMap<>();

    private List<FieldInfo> contentFields(ParameterizedType type) {
        TypeInfo typeInfo = type.arrays() > 0 ? null : type.bestTypeInfo();
        if (typeInfo == null) return List.of();
        List<FieldInfo> known = contentFields.get(typeInfo);
        if (known != null) return known;
        List<FieldInfo> fields = new ArrayList<>();
        for (TypeInfo t = typeInfo; t != null; t = t.parentClass() == null ? null : t.parentClass().typeInfo()) {
            t.fields().stream().filter(f -> !f.isStatic() && !f.isIgnoreModifications()
                                            && (f.type().arrays() > 0 || !immutableForModification(f.type())))
                    .forEach(fields::add);
        }
        contentFields.put(typeInfo, fields);
        return fields;
    }

    /** the caller's nodes of the objects that the value of an expression holds in a field; links: the argument's */
    private Set<Object> objectsInField(MethodInfo mi, VariableData vd, Expression holder, Links links, FieldInfo field) {
        Set<Object> out = new LinkedHashSet<>();
        Expression e = holder == null ? null : unwrap(holder);
        if (links != null && links.primary() != null) putInField(mi, vd, links.primary(), links, field, out);
        if (e instanceof VariableExpression ve) {
            VariableInfoContainer vic = vd.variableInfoContainerOrNull(ve.variable().fullyQualifiedName());
            Links own = vic == null ? null : vic.best().linkedVariables();
            if (own != null) putInField(mi, vd, ve.variable(), own, field, out);
        } else if (e instanceof ConstructorCall cc && cc.callsConstructorOfCreatedType()) {
            constructedField(mi, vd, cc, field, out);
        } else if (e instanceof MethodCall mc && links == null) {
            resultField(mi, vd, mc, field, out);
        }
        return out;
    }

    // 'x.fs.§es', 'x.fs' or, the field being of a type with x's type parameter, 'x.§es': the objects in x.fs
    private static boolean faceOfField(Variable face, Variable owner, FieldInfo field) {
        if (Util.isVirtualModification(face)) return false;
        Variable real = Util.firstRealVariable(face);
        if (real instanceof FieldReference fr && fr.fieldInfo() == field) {
            return owner.equals(fr.scopeVariable()) && sliceOf(face).isEmpty();
        }
        return owner.equals(real) && Util.virtual(face) && sliceOf(face).isEmpty()
               && (field.type().isTypeParameter() || field.type().parameters().stream()
                .anyMatch(ParameterizedType::isTypeParameter));
    }

    private static boolean inField(Link l, Variable owner, FieldInfo field) {
        return l.linkNature() == LinkNatureImpl.CONTAINS_AS_MEMBER && faceOfField(l.from(), owner, field)
               || l.linkNature() == LinkNatureImpl.IS_ASSIGNED_FROM && l.from() instanceof DependentVariable dv
                  && dv.arrayVariable() instanceof FieldReference fr && fr.fieldInfo() == field
                  && owner.equals(fr.scopeVariable());
    }

    private void putInField(MethodInfo mi, VariableData vd, Variable owner, Links links, FieldInfo field,
                            Set<Object> out) {
        for (Link l : links) {
            Variable to = l.to();
            if (Util.virtual(to) || to instanceof DependentVariable || immutableVariable(to)) continue;
            if (inField(l, owner, field)) {
                out.addAll(project(mi, vd, to));
            } else if (l.linkNature() == LinkNatureImpl.IS_ASSIGNED_FROM && l.from() instanceof FieldReference fr
                       && fr.fieldInfo() == field && owner.equals(fr.scopeVariable())) {
                if (field.type().arrays() > 0 && to.parameterizedType().arrays() == 0) {
                    out.addAll(project(mi, vd, to)); // one of a variable number of arguments
                } else {
                    VariableInfoContainer vic = vd.variableInfoContainerOrNull(to.fullyQualifiedName());
                    objectsIn(mi, vd, project(mi, vd, to), vic == null ? null : vic.best().linkedVariables(), out);
                }
            }
        }
    }

    // a list or an array: the nodes of the container itself, in their content, and of the objects put into it
    private void objectsIn(MethodInfo mi, VariableData vd, Set<Object> container, Links links, Set<Object> out) {
        for (Object node : container) {
            out.add(deepOnly(node));
            if (unwrap(node) instanceof ParameterInfo own && ownParameter(mi, own)) out.add(new Content(own));
        }
        if (links == null || links.primary() == null) return;
        List<Variable> elements = new ArrayList<>();
        if (links.primary().parameterizedType().arrays() > 0) {
            elements.addAll(arrayElements(vd, links));
        } else {
            coElementsOfOwner(vd, links.primary(), "", elements);
            contentMembers(vd, links, elements);
        }
        for (Variable element : elements) {
            if (!immutableVariable(element)) out.addAll(project(mi, vd, element));
        }
    }

    // 'new LF(List.of(a, b))', 'new AF(a, b)': through the constructor's summary, '0:fs → this.fs'
    private void constructedField(MethodInfo mi, VariableData vd, ConstructorCall cc, FieldInfo field,
                                  Set<Object> out) {
        MethodInfo constructor = cc.constructor();
        MethodLinkedVariables mlv = constructor == null ? null : constructor.analysis()
                .getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS, MethodLinkedVariablesImpl.class);
        if (mlv == null) return;
        LinkComputer.ListOfLinks list = cc.analysis().getOrNull(LinkComputerImpl.LINKED_VARIABLES_ARGUMENTS,
                LinkComputerImpl.ListOfLinksImpl.class);
        List<Expression> arguments = cc.parameterExpressions();
        for (ParameterInfo pi : constructor.parameters()) {
            if (pi.index() >= mlv.ofParameters().size() || pi.index() >= arguments.size()) break;
            boolean element = false;
            boolean container = false;
            for (Link l : mlv.ofParameters().get(pi.index())) {
                if (!pi.equals(Util.firstRealVariable(l.from())) || Util.isVirtualModification(l.from())
                    || !(Util.firstRealVariable(l.to()) instanceof FieldReference fr) || fr.fieldInfo() != field
                    || !(fr.scopeVariable() instanceof This) || Util.isVirtualModification(l.to())) continue;
                if (l.linkNature() == LinkNatureImpl.IS_ELEMENT_OF && pi.equals(l.from())) element = true;
                else if (l.linkNature() == LinkNatureImpl.IS_ASSIGNED_TO
                         || Util.virtual(l.from()) && sharesContent(l.linkNature())) container = true;
            }
            if (!element && !container) continue;
            Expression argument = arguments.get(pi.index());
            boolean separate = pi.isVarArgs() && (arguments.size() != pi.index() + 1
                                                  || argument.parameterizedType().arrays() < pi.parameterizedType().arrays());
            if (element || separate) {
                int end = separate ? arguments.size() : pi.index() + 1;
                for (int i = pi.index(); i < end; i++) {
                    if (immutableForModification(arguments.get(i).parameterizedType())) continue;
                    out.addAll(projectReceiverChain(mi, vd, arguments.get(i), null));
                }
            } else {
                Links links = list == null || pi.index() >= list.list().size() ? null : list.list().get(pi.index());
                objectsIn(mi, vd, projectReceiverChain(mi, vd, argument, null), links, out);
            }
        }
    }

    // 'IL.one(a, b).get(0)': through the factory's summary, 'one.array ∋ 0:e1'
    private void resultField(MethodInfo mi, VariableData vd, MethodCall call, FieldInfo field, Set<Object> out) {
        MethodInfo callee = call.methodInfo();
        MethodLinkedVariables mlv = callee == null ? null
                : callee.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS, MethodLinkedVariablesImpl.class);
        if (mlv == null || mlv.ofReturnValue().primary() == null) return;
        for (Link l : mlv.ofReturnValue()) {
            if (inField(l, mlv.ofReturnValue().primary(), field) && l.to() instanceof ParameterInfo pi
                && pi.methodInfo() == callee && !pi.isVarArgs() && pi.index() < call.parameterExpressions().size()
                && !immutableForModification(call.parameterExpressions().get(pi.index()).parameterizedType())) {
                out.addAll(projectReceiverChain(mi, vd, call.parameterExpressions().get(pi.index()), null));
            }
        }
    }

    // at a call site: what the callee does to the objects in a field of its parameter, it does to those the caller
    // put there, or to those in the same field of the caller's own parameter
    private void fieldContentAtCall(MethodInfo mi, VariableData vd, ParameterInfo pi, Expression argument, Links links,
                                    Set<Object> targets) {
        if (NO_FIELD_CONTENT || pi.isVarArgs()) return;
        for (FieldInfo field : contentFields(pi.parameterizedType())) {
            FieldContent content = new FieldContent(pi, field);
            for (Object node : objectsInField(mi, vd, argument, links, field)) {
                addEdge(content, node);
                whileConstructing(mi, content, node);
            }
            for (Object node : targets) {
                if (unwrap(node) instanceof ParameterInfo own && own != pi
                    && contentFields(own.parameterizedType()).contains(field)) {
                    successors.computeIfAbsent(content, k -> new HashSet<>()).add(new FieldContent(own, field));
                }
            }
        }
    }

    private static final boolean NO_CALL_RESULT_MEMBER = Gate.isSet("NOCALLRESULTMEMBER");
    private static final boolean NO_SHADOW_OUTER_INSTANCE = Gate.isSet("NOSHADOWOUTERINSTANCE");

    /*
     #231, engine mirror (MethodModification.ownThis): a callee of a non-static inner class that modifies its outer
     instance ('T.this.n++', the summary's modified set holding a 'this' of T, a type enclosing the callee's) modifies
     the caller's own object when that is a T or the caller sits inside T: 'new H().touch()', 'h.touch()' in a method
     of T. The engine takes such a 'this' as the caller's whatever the receiver; so does this.
     */
    private static boolean modifiesCallersOuterInstance(MethodInfo mi, MethodInfo callee) {
        TypeInfo inner = callee.typeInfo();
        if (mi.isStatic() || callee.isStatic() || !inner.isInnerClass()) return false;
        MethodLinkedVariables mlv = callee.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                MethodLinkedVariablesImpl.class);
        if (mlv == null) return false;
        return mlv.modified().stream().map(Util::primary).anyMatch(v -> v instanceof This thisVar
                && thisVar.typeInfo() != inner && inner.isEqualToOrInnerClassOf(thisVar.typeInfo())
                && mi.typeInfo().isEqualToOrInnerClassOf(thisVar.typeInfo()));
    }

    private static final boolean NO_CALLED_ON_ARGUMENT = Gate.isSet("NOCALLEDONARGUMENT");
    private final Map<ParameterInfo, Set<MethodInfo>> calledOn = new HashMap<>();

    /*
     'Iterators.clear(new ValueForKeyIterator(key))': the callee calls remove() on its argument, and the remove() of
     this inner class modifies its outer instance, the caller's object. What a method does to the object it is called
     on (modifiesCallersOuterInstance, the receiver's ☷ links), it does as well when our callee makes the call on its
     parameter. Only for the methods the callee calls: one that reads an iterator, moving its cursor, modifies the
     iterator but not what it iterates over. Guava's LinkedListMultimap.removeAllNodes, and pollLast of
     AbstractMapBasedMultimap.NavigableKeySet, which a run of its tests contradicted. Gate NOCALLEDONARGUMENT.
     */
    private void calledOnArguments(MethodInfo mi, VariableData vd, MethodInfo callee, List<Expression> arguments) {
        if (NO_CALLED_ON_ARGUMENT || callee == null) return;
        for (ParameterInfo pi : callee.parameters()) {
            if (pi.index() >= arguments.size() || pi.isVarArgs()) break;
            if (pi.isIgnoreModifications() || immutableForModification(pi.parameterizedType())) continue;
            Expression argument = unwrap(arguments.get(pi.index()));
            boolean variable = argument instanceof VariableExpression;
            if (!variable && !(argument instanceof MethodCall) && !(argument instanceof ConstructorCall)) continue;
            ParameterizedType type = argument.parameterizedType();
            TypeInfo typeInfo = type == null ? null : type.bestTypeInfo();
            for (MethodInfo called : calledOn(pi)) {
                if (called.isIgnoreModification() || called.isFinalizer()) continue;
                MethodInfo own = typeInfo == null ? null : implementationIn(typeInfo, called);
                if (own != null && modifiesCallersOuterInstance(mi, own)) addEdge(own, mi);
                Set<Object> nodes = variable ? projectModificationIdenticals(mi, vd, argument, called)
                        // only what the ☷ link names: the parameter's own edges (handleCallSite) have the rest
                        : argument instanceof MethodCall call ? passThroughCall(mi, vd, call, called) : Set.of();
                if (nodes.isEmpty()) continue;
                List<MethodInfo> cone = ReceiverLevel.coneImplementations(called, type);
                for (Object node : nodes) {
                    if (cone == null) {
                        addEdge(called, node);
                    } else {
                        for (MethodInfo implementation : cone) addEdge(implementation, node);
                    }
                }
            }
        }
    }

    // the method that runs for a call to 'called' on an object of the type
    private static MethodInfo implementationIn(TypeInfo type, MethodInfo called) {
        for (TypeInfo t = type; t != null; t = t.parentClass() == null ? null : t.parentClass().typeInfo()) {
            for (MethodInfo m : t.methods()) {
                if (m == called || m.overrides().contains(called)) return m;
            }
        }
        return null;
    }

    /*
     The methods called on the object a parameter holds: by its own method, and by those it hands the parameter to.
     Syntactic, so no verdict can follow from itself here.
     */
    private Set<MethodInfo> calledOn(ParameterInfo parameter) {
        Set<MethodInfo> known = calledOn.get(parameter);
        if (known != null) return known;
        Set<MethodInfo> result = new LinkedHashSet<>();
        Set<ParameterInfo> seen = new HashSet<>();
        Deque<ParameterInfo> todo = new ArrayDeque<>();
        todo.add(parameter);
        while (!todo.isEmpty()) {
            ParameterInfo pi = todo.poll();
            if (!seen.add(pi)) continue;
            for (MethodInfo implementation : implementationsOf(pi.methodInfo())) {
                if (pi.index() < implementation.parameters().size()) todo.add(implementation.parameters().get(pi.index()));
            }
            Block body = pi.methodInfo().methodBody();
            if (body == null || body.isEmpty()) continue;
            body.visit(e -> {
                if (e instanceof MethodCall mc) {
                    if (holds(mc.object(), pi)) result.add(mc.methodInfo());
                    handedOn(mc.methodInfo(), mc.parameterExpressions(), pi, todo);
                } else if (e instanceof ConstructorCall cc) {
                    handedOn(cc.constructor(), cc.parameterExpressions(), pi, todo);
                }
                return true;
            });
        }
        calledOn.put(parameter, result);
        return result;
    }

    private static void handedOn(MethodInfo callee, List<Expression> arguments, ParameterInfo pi,
                                 Deque<ParameterInfo> todo) {
        if (callee == null) return;
        for (ParameterInfo target : callee.parameters()) {
            if (target.index() < arguments.size() && !target.isVarArgs() && holds(arguments.get(target.index()), pi)) {
                todo.add(target);
            }
        }
    }

    // the parameter, or a local that starts as the parameter
    private static boolean holds(Expression expression, ParameterInfo pi) {
        return expression != null && unwrap(expression) instanceof VariableExpression ve
               && (ve.variable().equals(pi) || ve.variable() instanceof LocalVariable lv
                                               && lv.assignmentExpression() != null
                                               && unwrap(lv.assignmentExpression()) instanceof VariableExpression init
                                               && init.variable().equals(pi));
    }

    /*
     #236: the objects a call's result holds as elements, by the callee's summary ('query.§es ∋ 0:root.child'), on the
     caller's side: a member that is (a field of) the receiver or a parameter projects that receiver or argument, its
     fields as field nodes. Members local to the callee ('oc:...') have nothing caller-side.
     */
    private Set<Object> callResultMembers(MethodInfo mi, VariableData vd, MethodCall call) {
        MethodInfo callee = call.methodInfo();
        MethodLinkedVariables mlv = callee == null ? null
                : callee.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS, MethodLinkedVariablesImpl.class);
        if (mlv == null || mlv.ofReturnValue().primary() == null) return Set.of();
        String resultFqn = mlv.ofReturnValue().primary().fullyQualifiedName();
        Set<Object> out = new LinkedHashSet<>();
        for (Link l : mlv.ofReturnValue()) {
            if (l.linkNature() != LinkNatureImpl.CONTAINS_AS_MEMBER || !Util.virtual(l.from())
                || Util.isVirtualModification(l.from()) || Util.firstRealVariable(l.from()) == null
                || !resultFqn.equals(Util.firstRealVariable(l.from()).fullyQualifiedName())) {
                continue;
            }
            Variable member = l.to();
            while (member instanceof FieldReference fr && fr.scopeVariable() != null) {
                if (fieldNode(mi, fr)) out.add(fr.fieldInfo());
                member = fr.scopeVariable();
            }
            Expression source = switch (member) {
                case This thisVar when callee.typeInfo().isEqualToOrInnerClassOf(thisVar.typeInfo()) -> call.object();
                case ParameterInfo pi when pi.methodInfo() == callee && !pi.isVarArgs()
                                           && pi.index() < call.parameterExpressions().size() ->
                        call.parameterExpressions().get(pi.index());
                case null, default -> null;
            };
            if (source != null) out.addAll(projectReceiverChain(mi, vd, source, null));
        }
        return out;
    }

    /**
     * The variables v's elements come from (elementOwners), transitively, at most 16, as elementSources walks them; at
     * every step by the links on the face with this slice only (faceSlice; null: no face, no owner): a map's values
     * reached through its creation must not widen to its keys.
     */
    private static List<Variable> elementOwnersTransitively(VariableData vd, Variable v, String slice) {
        List<Variable> out = new ArrayList<>();
        if (slice == null) return out;
        List<Variable> todo = new ArrayList<>(List.of(v));
        Set<Variable> seen = new HashSet<>(todo);
        while (!todo.isEmpty() && seen.size() <= 16) {
            for (Variable owner : elementOwners(vd, todo.removeFirst(), slice)) {
                if (seen.add(owner)) {
                    todo.add(owner);
                    out.add(owner);
                }
            }
        }
        return out;
    }

    /*
     CodeLaser/maddi-mod#333: 'PosIt<Item> it = new IndexIt<>(es)' has 'it.§es ← this.es': the elements that 'it' hands
     out are those of the array. In 'it.next().touch()', and 'Item item = it.next(); item.touch()' with 'item ← it.§e',
     the walk came to 'it' and no further. The array, deep-only as for any element. Gate NOARRAYOFHOLDER.
     */
    private static final boolean NO_ARRAY_OF_HOLDER = Gate.isSet("NOARRAYOFHOLDER");

    /*
     #333, 'touchFirst(iterator())', where touchFirst modifies an element: 'iterator.§m ≡ this.§m' or '☷(remove)' says
     that the result is a view of the object it was asked of, so its elements are that object's. From the parameter's
     content only: that touchFirst advances the iterator says nothing about the collection. Gate NOCONTENTOFVIEW.
     */
    private static final boolean NO_CONTENT_OF_VIEW = Gate.isSet("NOCONTENTOFVIEW");

    /*
     CodeLaser/maddi-mod#347, opt-out NOELEMENTSOFCOPY: 'all(new ArrayList<>(a))', where all modifies the elements it is given.
     The copy's elements are a's: '$__c0.§es ⊆ 0:a.§es' in the argument's links, or in those of the local that holds the
     copy. So a is modified in its hidden content; from the parameter's content only, as clearing the copy leaves a alone.
     */
    private static final boolean ELEMENTS_OF_COPY = !Gate.isSet("NOELEMENTSOFCOPY");

    private static List<Variable> sharingElements(VariableData vd, Links argument) {
        Variable owner = argument.primary();
        if (!ELEMENTS_OF_COPY || owner == null) return List.of();
        VariableInfoContainer vic = vd.variableInfoContainerOrNull(owner.fullyQualifiedName());
        Links ofLocal = vic == null ? null : vic.best().linkedVariables();
        return Stream.concat(argument.stream(), ofLocal == null ? Stream.of() : ofLocal.stream())
                .filter(l -> l.linkNature() == LinkNatureImpl.IS_SUBSET_OF || l.linkNature() == LinkNatureImpl.IS_SUPERSET_OF
                             || l.linkNature() == LinkNatureImpl.SHARES_ELEMENTS
                             // 'all(new ArrayList<>(ls.get(0)))', a list of lists: '$__c0.§es ≤ 0:ls.§ess'
                             || l.linkNature() == LinkNatureImpl.IS_IN_OBJECT_GRAPH
                                && l.to().parameterizedType().arrays() > l.from().parameterizedType().arrays())
                .filter(l -> contentFace(l.from()) && contentFace(l.to()) && owner.equals(Util.firstRealVariable(l.from())))
                .map(l -> Util.firstRealVariable(l.to())).filter(v -> v != null && !v.equals(owner)).distinct().toList();
    }

    // 'change(Arrays.asList(strings))': whatever change does, not to a String
    private boolean immutableElements(ParameterizedType type) {
        if (type.arrays() > 0) return immutableForModification(type.copyWithOneFewerArrays());
        return !type.parameters().isEmpty() && type.parameters().stream().allMatch(this::immutableForModification);
    }

    private static boolean contentFace(Variable v) {
        return Util.virtual(v) && !Util.isVirtualModification(v);
    }

    private Set<Object> ownersOfView(MethodInfo mi, VariableData vd, Expression argument) {
        if (NO_CONTENT_OF_VIEW || !(unwrap(argument) instanceof MethodCall mc) || mc.methodInfo() == null
            || mc.object() == null || immutableForModification(mc.parameterizedType())) return Set.of();
        MethodLinkedVariables mlv = mc.methodInfo().analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                MethodLinkedVariablesImpl.class);
        if (mlv == null || mlv.ofReturnValue().primary() == null) return Set.of();
        String resultFqn = mlv.ofReturnValue().primary().fullyQualifiedName();
        for (Link link : mlv.ofReturnValue()) {
            if (link.linkNature().isIdenticalTo() && resultModificationFace(link.from(), resultFqn)
                && Util.isVirtualModification(link.to()) && Util.firstRealVariable(link.to()) instanceof This thisVar
                && mc.methodInfo().typeInfo().isEqualToOrInnerClassOf(thisVar.typeInfo())) {
                return projectReceiverChain(mi, vd, mc.object(), null);
            }
        }
        return Set.of();
    }

    private static List<Variable> arraysBehind(VariableData vd, Variable holder, String slice) {
        VariableInfoContainer vic = NO_ARRAY_OF_HOLDER || slice == null ? null
                : vd.variableInfoContainerOrNull(holder.fullyQualifiedName());
        Links links = vic == null ? null : vic.best().linkedVariables();
        if (links == null) return List.of();
        return links.stream().filter(l -> l.linkNature() == LinkNatureImpl.IS_ASSIGNED_FROM
                                          && Util.virtual(l.from()) && !Util.isVirtualModification(l.from())
                                          && holder.equals(Util.firstRealVariable(l.from()))
                                          && slice.equals(faceSlice(l.from()))
                                          && !Util.virtual(l.to()) && l.to().parameterizedType().arrays() > 0)
                .map(Link::to).toList();
    }

    // v is what another variable holds in its hidden content
    private static void arraysOfHolder(VariableData vd, Variable v, List<Variable> containers) {
        VariableInfoContainer vic = NO_ARRAY_OF_HOLDER ? null : vd.variableInfoContainerOrNull(v.fullyQualifiedName());
        Links links = vic == null ? null : vic.best().linkedVariables();
        if (links == null) return;
        links.stream().filter(l -> l.linkNature() == LinkNatureImpl.IS_ASSIGNED_FROM && l.from().equals(v)
                                   && Util.virtual(l.to()) && !Util.isVirtualModification(l.to()))
                .forEach(l -> {
                    Variable holder = Util.firstRealVariable(l.to());
                    if (holder != null && !holder.equals(v)) {
                        containers.addAll(arraysBehind(vd, holder, faceSlice(l.to())));
                    }
                });
    }

    // #310: 's = lists.stream().map(l -> l.get(0))' gives 's.§$s ∈ 0:lists.§$ss': elements of the elements
    private static final boolean NO_NESTED_ELEMENT_OWNER = Gate.isSet("NONESTEDELEMENTOWNER");

    private static List<Variable> elementOwners(VariableData vd, Variable v) {
        return elementOwners(vd, v, null);
    }

    // slice not null: only links on v's face with that slice ('[-2]' a map's values, '' a collection's elements)
    private static List<Variable> elementOwners(VariableData vd, Variable v, String slice) {
        List<Variable> out = new ArrayList<>();
        vd.variableInfoStream().forEach(vi -> {
            Links links = vi.linkedVariables();
            if (links == null) return;
            links.stream().forEach(l -> {
                if (!Util.virtual(l.from()) || Util.isVirtualModification(l.from())
                    || !Util.virtual(l.to()) || Util.isVirtualModification(l.to())) {
                    return;
                }
                LinkNature n = l.linkNature();
                Variable other = null;
                if (slice != null && !slice.equals(faceSlice(v.equals(Util.firstRealVariable(l.from())) ? l.from() : l.to()))) {
                    return;
                }
                if (v.equals(Util.firstRealVariable(l.from()))
                    && (n == LinkNatureImpl.IS_SUBSET_OF || n == LinkNatureImpl.IS_IN_OBJECT_GRAPH
                        || n == LinkNatureImpl.SHARES_ELEMENTS || n.isIdenticalToOrAssignedFromTo()
                        || !NO_NESTED_ELEMENT_OWNER && n == LinkNatureImpl.IS_ELEMENT_OF)) {
                    other = Util.firstRealVariable(l.to());
                } else if (v.equals(Util.firstRealVariable(l.to()))
                           && (n == LinkNatureImpl.IS_SUPERSET_OF || n == LinkNatureImpl.OBJECT_GRAPH_CONTAINS
                               || n == LinkNatureImpl.SHARES_ELEMENTS || n.isIdenticalToOrAssignedFromTo()
                               || !NO_NESTED_ELEMENT_OWNER && n == LinkNatureImpl.CONTAINS_AS_MEMBER)) {
                    other = Util.firstRealVariable(l.from());
                }
                if (other != null && !other.equals(v) && !out.contains(other)) out.add(other);
            });
        });
        return out;
    }

    /*
     CodeLaser/maddi-mod#113, the engine's co-element rule (WriteLinksAndModification.modifiedElementOf): the other
     known elements of the hidden content a modified element belongs to, at this statement, are modified deep-only.
     The container's own links name them: 'l.§$s ∋ 0:root' beside 'l.§$s ∋ s'. Gate NOCOELEMENT.
     */
    private static final boolean NO_CO_ELEMENT = Gate.isSet("NOCOELEMENT");
    // #130: the co-element in the modified element's own mode (WriteLinksAndModification.structurallyModifiedElementOf)
    private static final boolean NO_STRUCTURAL_CO_ELEMENT = Gate.isSet("NOSTRUCTURALCOELEMENT");
    private static final boolean NO_OBJECT_GRAPH_MOD = Gate.isSet("NOOBJECTGRAPHMOD");
    private static final boolean NO_VIEW_ELEMENT_MOD = Gate.isSet("NOVIEWELEMENTMOD");
    private static final boolean NO_WHOLE_CONTAINER = Gate.isSet("NOWHOLECONTAINER");

    private static final boolean NO_NESTED_GATHERED = Gate.isSet("NONESTEDGATHERED");

    /*
     #139: the owners of the hidden contents that overlap the face of 'owner' the modified element belongs to
     (overlappingContainers on it). Only that face: a map's value modified ('m.computeIfAbsent(k, ..).addAll(..)') is no
     modification of whatever its keys overlap (fernflower's ExceptionDeobfuscator.hasObfuscatedExceptions, its graph
     marked modified through the keys). The callee names its faces in its own terms ('this.§es', 'this.§kvs[-2]'), the
     caller in its own ('e.§$s', 'ranges.§$$s[-2]'): matched on the slice they select ('[-2]' the values, '[-1]' the
     keys, none the whole). No face, no owner.
     */
    private static boolean mayBeElementOf(ParameterizedType element, Variable face) {
        ParameterizedType pt = face.parameterizedType();
        if (pt == null || element == null || element.isTypeParameter() || element.bestTypeInfo() == null) return true;
        ParameterizedType e = pt.copyWithoutArrays();
        if (e.isTypeParameter() || e.bestTypeInfo() == null) return true;
        // a map's whole face has the synthetic entry type 'Map.§$$': no real object is one; its slices carry the types
        return Util.mayBeSameObject(element, e) || Util.typeMayHold(e, element);
    }

    private static String faceSlice(Variable face) {
        Variable root = Util.firstRealVariable(face);
        String f = face.toString();
        String r = root == null ? null : root.toString();
        if (r == null || !f.startsWith(r) || f.length() <= r.length()) return null;
        String rest = f.substring(r.length());
        int b = rest.lastIndexOf('[');
        return b >= 0 && rest.endsWith("]") && rest.startsWith("[-", b) ? rest.substring(b) : "";
    }

    private static final boolean NO_CALL_RESULT_CO_ELEMENT = Gate.isSet("NOCALLRESULTCOELEMENT");

    /*
     #26: 'h.list = in; h.list.clear()' modifies in: the statement's links have 'h.list ← 0:in'. The field node alone
     does not get there: only an assignment to a field of 'this' has an edge to what was assigned (E3). Whole objects
     only (carriesWholeObjectModification), and only links on this very field. Gate NOASSIGNEDTOFIELD.
     */
    private static final boolean NO_ASSIGNED_TO_FIELD = Gate.isSet("NOASSIGNEDTOFIELD");

    private static List<Variable> assignedToField(VariableData vd, FieldReference fr) {
        return fr.scopeIsRecursivelyThis() || Util.virtual(fr) ? List.of()
                : assignedToField(vd, fr.scopeVariable(), fr.fieldInfo());
    }

    private static List<Variable> assignedToField(VariableData vd, Variable owner, FieldInfo field) {
        VariableInfoContainer vic = vd == null || owner == null || owner instanceof This ? null
                : vd.variableInfoContainerOrNull(owner.fullyQualifiedName());
        Links links = vic == null ? null : vic.best().linkedVariables();
        if (links == null) return List.of();
        return links.stream().filter(l -> l.linkNature() == LinkNatureImpl.IS_ASSIGNED_FROM
                                          && carriesWholeObjectModification(l)
                                          && l.from() instanceof FieldReference fr && fr.fieldInfo().equals(field)
                                          && owner.equals(fr.scopeVariable()) && !l.to().equals(fr))
                .map(Link::to).distinct().toList();
    }

    /*
     CodeLaser/maddi-mod#350: 'items[0] = new Item(d); items[k].container.clear()', 'items.add(new Item(d));
     items.get(0).container.clear()': the object whose field is read is an element of an array or a list, and so may be
     any object put there. What the field was assigned in each of those: 'items[0].container ← 0:d', '0:d →
     oc.container' with 'items.§es ∋ oc'. Which slot is not looked at, as for the elements themselves (#238).
     Gate NOHOLDERREADBACK.
     */
    private static final boolean NO_HOLDER_READ_BACK = Gate.isSet("NOHOLDERREADBACK");

    // the object is 'owner', or the result of 'expression' when that is null
    private static List<Variable> assignedToFieldOfElement(VariableData vd, Variable owner, Expression expression,
                                                           FieldInfo field) {
        if (vd == null || Util.virtual(field)) return List.of();
        List<Variable> holders = new ArrayList<>();
        Variable array = null;
        switch (owner) {
            case DependentVariable dv when dv.arrayVariable() != null -> {
                array = dv.arrayVariable();
                holders.addAll(arrayElementsOf(vd, array));
            }
            case LocalVariable lv -> {
                VariableInfoContainer vic = vd.variableInfoContainerOrNull(lv.fullyQualifiedName());
                Links links = vic == null ? null : vic.best().linkedVariables();
                if (links != null) {
                    for (Link l : links) {
                        if (l.linkNature() != LinkNatureImpl.IS_ELEMENT_OF || !lv.equals(l.from())) continue;
                        if (Util.virtual(l.to())) coElements(vd, l.to(), holders);
                        else if (l.to().parameterizedType().arrays() > 0) holders.addAll(arrayElementsOf(vd, l.to()));
                    }
                }
            }
            case null -> {
                if (unwrap(expression) instanceof MethodCall mc) elementsHandedOut(vd, mc, holders);
            }
            default -> {
            }
        }
        if (array == null && holders.isEmpty()) return List.of();
        Variable slotsOf = array;
        // a holder that is no variable of the statement ('new Item(d)') has its links with the others
        Set<Variable> out = new LinkedHashSet<>();
        vd.variableInfoStream().map(VariableInfo::linkedVariables).filter(Objects::nonNull)
                .flatMap(Links::stream)
                .filter(l -> !Util.virtual(l.from()) && !Util.virtual(l.to()))
                .forEach(l -> {
                    Variable to = l.linkNature() == LinkNatureImpl.IS_ASSIGNED_FROM ? l.from()
                            : l.linkNature() == LinkNatureImpl.IS_ASSIGNED_TO ? l.to() : null;
                    if (to instanceof FieldReference f && f.fieldInfo().equals(field)
                        && f.scopeVariable() != null && !f.scopeVariable().equals(owner)
                        && (holders.contains(f.scopeVariable())
                            || slotsOf != null && f.scopeVariable() instanceof DependentVariable slot
                               && slotsOf.equals(slot.arrayVariable()))) {
                        out.add(to.equals(l.from()) ? l.to() : l.from());
                    }
                });
        return List.copyOf(out);
    }

    // the objects that the call's result may be, as the element of a container they were put into ('items.get(0)')
    private static void elementsHandedOut(VariableData vd, MethodCall mc, List<Variable> out) {
        MethodInfo callee = mc.methodInfo();
        MethodLinkedVariables mlv = callee == null ? null : callee.analysis().getOrNull(
                MethodLinkedVariablesImpl.METHOD_LINKS, MethodLinkedVariablesImpl.class);
        if (mlv == null || mlv.ofReturnValue().primary() == null
            || !(unwrap(mc.object()) instanceof VariableExpression ve)) return;
        String result = mlv.ofReturnValue().primary().fullyQualifiedName();
        for (Link link : mlv.ofReturnValue()) {
            if (link.linkNature() == LinkNatureImpl.IS_ELEMENT_OF && result.equals(link.from().fullyQualifiedName())
                && Util.firstRealVariable(link.to()) instanceof This) {
                coElementsOfOwner(vd, ve.variable(), faceSlice(link.to()), out);
            }
        }
    }

    /*
     #26: an owner that holds a single object of its content, rather than elements: 'l.set(in)' gives 'l.§t ← 0:in', or
     'l.t ← 0:in' when the implementation is known; 'l.first().append("x")' modifies in. Gate NOHELDOBJECT.
     */
    private static final boolean NO_HELD_OBJECT = Gate.isSet("NOHELDOBJECT");

    private static void heldObjects(VariableData vd, Variable owner, List<Variable> out) {
        VariableInfoContainer vic = vd == null || owner == null ? null
                : vd.variableInfoContainerOrNull(owner.fullyQualifiedName());
        Links links = vic == null ? null : vic.best().linkedVariables();
        if (links == null) return;
        links.stream().filter(l -> l.linkNature() == LinkNatureImpl.IS_ASSIGNED_FROM && !Util.virtual(l.to())
                                   && !l.to().equals(owner) && !out.contains(l.to())
                                   && holdsOneObject(owner, l.from()))
                .forEach(l -> out.add(l.to()));
    }

    // 'l.§t', or 'l.t' with t a field of a type parameter's type; not a slice, not an array or list face
    private static boolean holdsOneObject(Variable owner, Variable face) {
        if (!(face instanceof FieldReference fr) || !owner.equals(fr.scopeVariable())
            || fr.parameterizedType().arrays() > 0 || Util.isVirtualModification(fr)) return false;
        return Util.virtual(fr) || Util.isHiddenContentFieldDeclaration(fr.fieldInfo());
    }

    // the real objects the owner's element faces with this slice were given as elements ('l.§$s ∋ 0:b')
    private static void coElementsOfOwner(VariableData vd, Variable owner, String suffix, List<Variable> out) {
        if (suffix == null) return;
        VariableInfoContainer vic = vd.variableInfoContainerOrNull(owner.fullyQualifiedName());
        if (vic == null) return;
        Links links = vic.best().linkedVariables();
        if (links == null) return;
        links.stream().filter(l -> l.linkNature() == LinkNatureImpl.CONTAINS_AS_MEMBER
                                   && Util.virtual(l.from()) && !Util.isVirtualModification(l.from())
                                   && owner.equals(Util.firstRealVariable(l.from()))
                                   && suffix.equals(faceSlice(l.from()))
                                   && !Util.virtual(l.to()) && !l.to().equals(owner) && !out.contains(l.to()))
                .forEach(l -> out.add(l.to()));
    }

    /*
     #26: what the caller put into the argument, wherever its content sits: a map's keys or values ('m.§<$$>s[-2] ∋ in',
     after 'm.put("a", in)'), the single object a holder has ('list.§t ← in', or 'list.t ← in' when the implementation
     is known, t being a field of a type parameter's type), and what a call result was given ('addToAll(List.of(in))',
     whose links are the argument's own, '$__rv0.§es ∋ in'). coElementsOfOwner has the plain 'l.§es ∋ in' only.
     Gate NOCONTENTMEMBERS.
     */
    private static final boolean NO_CONTENT_MEMBERS = Gate.isSet("NOCONTENTMEMBERS");
    // guava's ImmutableList.of(e1, e2), whose elements ClosingFuture.Combiner's constructor modifies
    private static final boolean NO_ARRAY_FIELD_CONTENT = Gate.isSet("NOARRAYFIELDCONTENT");

    /*
     Can a method with a parameter of this type modify the objects in it? Not when it knows them as a type parameter only:
     vavr's 'appendAll(Iterable<? extends T>)' modifies the iterable by iterating, never a T; with it,
     'append(T element) { return appendAll(List.of(element)); }' would modify the element. A type without type arguments
     ('class Lines implements Iterable<Line>') may know them.

     CodeLaser/maddi-mod#322, gate NOKNOWNELEMENTTYPE: a type argument that is a known type which can change is known,
     whatever its own type arguments: 'Iterable<ClosingFuture<?>>' gives access to the futures' methods, though not to
     what is in them. An immutable one ('Iterable<Tuple2<K, V>>') changes in its hidden content only, so there it does
     depend on its type arguments.
     */
    private static final boolean KNOWN_ELEMENT_TYPE = !Gate.isSet("NOKNOWNELEMENTTYPE");

    private boolean knowsItsContent(ParameterizedType type) {
        return type.parameters().isEmpty() || type.parameters().stream().anyMatch(p ->
                p.typeParameter() == null ? p.bestTypeInfo() != null && (knowsItsContent(p)
                        || KNOWN_ELEMENT_TYPE && !analysisHelper.typeImmutable(p).isAtLeastImmutableHC())
                        : boundIsKnown(p.typeParameter(), new HashSet<>()));
    }

    // '<E extends Item>' gives access to an Item, '<E extends T>' to what T gives access to (guava's Ordering.min)
    private static boolean boundIsKnown(TypeParameter typeParameter, Set<TypeParameter> seen) {
        return seen.add(typeParameter) && typeParameter.typeBounds().stream().anyMatch(b ->
                b.typeParameter() == null || b.arrays() > 0 ? !b.isJavaLangObject() : boundIsKnown(b.typeParameter(), seen));
    }

    private static void contentMembers(VariableData vd, Links argument, List<Variable> out) {
        Variable owner = argument.primary();
        contentMembers(owner, argument, out);
        VariableInfoContainer vic = vd.variableInfoContainerOrNull(owner.fullyQualifiedName());
        Links links = vic == null ? null : vic.best().linkedVariables();
        if (links != null) contentMembers(owner, links, out);
    }

    private static void contentMembers(Variable owner, Links links, List<Variable> out) {
        for (Link l : links) {
            if (Util.virtual(l.to()) || l.to().equals(owner) || out.contains(l.to())
                || !(l.from() instanceof FieldReference || l.from() instanceof DependentVariable)
                || !owner.equals(Util.firstRealVariable(l.from()))
                   && !(l.from() instanceof FieldReference held && owner.equals(held.scopeVariable()))) continue;
            boolean content = Util.virtual(l.from()) && !Util.isVirtualModification(l.from());
            boolean heldObject = l.from() instanceof FieldReference fr
                                 && Util.isHiddenContentFieldDeclaration(fr.fieldInfo());
            // a container that keeps its content in an array of its own: 'one.array ∋ 0:e1', after 'IL.one(e1, e2)'
            boolean arrayField = !NO_ARRAY_FIELD_CONTENT && !Util.virtual(l.from())
                                 && l.from() instanceof FieldReference fr && fr.parameterizedType().arrays() > 0;
            if ((content || arrayField) && l.linkNature() == LinkNatureImpl.CONTAINS_AS_MEMBER
                || (content || heldObject) && l.linkNature() == LinkNatureImpl.IS_ASSIGNED_FROM) {
                out.add(l.to());
            }
        }
    }

    private void overlappingOwners(VariableData vd, Variable owner, String suffix, ParameterizedType element,
                                   List<Variable> out) {
        if (suffix == null) return;
        Set<String> faces = new LinkedHashSet<>();
        List<Variable> faceVars = new ArrayList<>();
        vd.variableInfoStream().forEach(vi -> {
            Links links = vi.linkedVariables();
            if (links == null) return;
            links.stream().filter(l -> l.linkNature() == LinkNatureImpl.OBJECT_GRAPH_OVERLAPS).forEach(l -> {
                for (Variable f : List.of(l.from(), l.to())) {
                    if (Util.virtual(f) && !Util.isVirtualModification(f) && owner.equals(Util.firstRealVariable(f))
                        && suffix.equals(faceSlice(f)) && faces.add(f.fullyQualifiedName())) {
                        faceVars.add(f);
                    }
                }
            });
        });
        for (Variable f : faceVars) overlappingContainers(vd, f, element, out);
        out.remove(owner);
    }

    // the owners of hidden contents that overlap this one, both sides element sets (#134), whichever side stores it
    private void overlappingContainers(VariableData vd, Variable hiddenContent, List<Variable> out) {
        overlappingContainers(vd, hiddenContent, null, out);
    }

    /*
     'element' (#139), when not null: the modified object, an element of 'hiddenContent'. The overlap is judged on the
     faces' elements, which a slice face takes deep (a map's values slice overlaps what the value sets hold); the
     modified object reaches the other owner only when it may be one of the other face's elements, or be held by one
     (an Edge and List<Edge>: yes; a HashSet<BasicBlock> and BasicBlock: no).
     */
    private void overlappingContainers(VariableData vd, Variable hiddenContent, ParameterizedType element,
                                       List<Variable> out) {
        overlappingContainers(vd, hiddenContent, element, List.of(), out);
    }

    // 'heldParts': in a deep-only walk, the mutable types the modified element may hold; a face whose element may hold
    // one of them at any depth is kept as well
    private void overlappingContainers(VariableData vd, Variable hiddenContent, ParameterizedType element,
                                       List<ParameterizedType> heldParts, List<Variable> out) {
        if (!Util.virtual(hiddenContent) || Util.isVirtualModification(hiddenContent)) return;
        String fqn = hiddenContent.fullyQualifiedName();
        Variable owner = Util.firstRealVariable(hiddenContent);
        vd.variableInfoStream().forEach(vi -> {
            Links links = vi.linkedVariables();
            if (links == null) return;
            links.stream().filter(l -> l.linkNature() == LinkNatureImpl.OBJECT_GRAPH_OVERLAPS
                                       && !Util.isVirtualModification(l.from()) && !Util.isVirtualModification(l.to()))
                    .forEach(l -> {
                        Variable other = fqn.equals(l.from().fullyQualifiedName()) ? l.to()
                                : fqn.equals(l.to().fullyQualifiedName()) ? l.from() : null;
                        if (other == null) return;
                        if (Util.virtual(other)) {
                            overlappingContainer(hiddenContent, owner, other, element, heldParts, out);
                        } else if (!NO_OVERLAP_THROUGH_REAL) {
                            // the overlap goes through a real object: 'ent ∩ livemap.elements[1][key]' with
                            // 'livemap.elements[1][key] ≤ 3:ssau.ssuversions.nodes.§$s'. The closure keeps the two
                            // hops and drops the direct 'ent ∩ ..nodes.§$s' they imply (fernflower's replaceSingleVar,
                            // once a callee's '≤' is seeded at the call). The faces the real object sits in, judged
                            // as a direct overlap would be. Gate NOOVERLAPTHROUGHREAL.
                            for (Variable face : facesHolding(vd, other)) {
                                overlappingContainer(hiddenContent, owner, face, element, heldParts, out);
                            }
                        }
                    });
        });
    }

    private static final boolean NO_OVERLAP_THROUGH_REAL = Gate.isSet("NOOVERLAPTHROUGHREAL");
    private static final boolean NO_TENTATIVE_ELEMENT_MOD = Gate.isSet("NOTENTATIVEELEMENTMOD");

    // the hidden contents a real variable is an element of, or sits in the object graph of ('x ∈ m.§$s', 'x ≤ m.§$s');
    // such a link is kept with the variable's primary ('livemap : livemap.elements[1][key] ≤ ..'), so all are scanned
    private static List<Variable> facesHolding(VariableData vd, Variable real) {
        String fqn = real.fullyQualifiedName();
        List<Variable> faces = new ArrayList<>();
        vd.variableInfoStream().forEach(vi -> {
            Links links = vi.linkedVariables();
            if (links == null) return;
            links.stream().filter(l -> (l.linkNature() == LinkNatureImpl.IS_IN_OBJECT_GRAPH
                                        || l.linkNature() == LinkNatureImpl.IS_ELEMENT_OF)
                                       && l.from().fullyQualifiedName().equals(fqn)
                                       && Util.virtual(l.to()) && !Util.isVirtualModification(l.to())
                                       && !faces.contains(l.to()))
                    .forEach(l -> faces.add(l.to()));
        });
        return faces;
    }

    private void overlappingContainer(Variable hiddenContent, Variable owner, Variable other, ParameterizedType element,
                                      List<ParameterizedType> heldParts, List<Variable> out) {
        // elements that can be modified at all (not a String[]'s, not an enum list's)
        // and elements that may be the same objects ('dtos.§$s ∩ kinds.§$s', Dto and Kind, may not)
        if (!Util.isSlice(other) && analysisHelper.typeImmutable(other.parameterizedType().copyWithoutArrays())
                    .isAtLeastImmutableHC()
            || !Util.elementsMayOverlap(other, hiddenContent)) {
            return;
        }
        if (element != null && !mayBeElementOf(element, other)
            && heldParts.stream().noneMatch(part -> faceElementMayHold(other, part))) {
            return;
        }
        Variable container = Util.firstRealVariable(other);
        if (container != null && !container.equals(owner) && !out.contains(container)) {
            out.add(container);
        }
    }

    /*
     CodeLaser/maddi-mod#347, opt-out NONESTEDCOELEMENT: 'l = List.of(a); for (List<F> k : l) all(k)', where a is a list too.
     What was put in is 'l.§es ∋ 0:a'; what comes out is 'k ∈∈ l.§ess', with the content of the lists as a second
     dimension. The same list l, so k may be a, when the types allow it. Without slices only: a map's keys are not its values.
     */
    private static final boolean NESTED_CO_ELEMENT = !Gate.isSet("NONESTEDCOELEMENT");

    private static void nestedCoElements(VariableData vd, Variable face, Variable element, List<Variable> out) {
        if (!NESTED_CO_ELEMENT || !contentFace(face) || !"".equals(faceSlice(face))) return;
        Variable container = Util.firstRealVariable(face);
        VariableInfoContainer vic = container == null ? null
                : vd.variableInfoContainerOrNull(container.fullyQualifiedName());
        Links links = vic == null ? null : vic.best().linkedVariables();
        if (links == null) return;
        links.stream().filter(l -> l.linkNature() == LinkNatureImpl.CONTAINS_AS_MEMBER
                                   && contentFace(l.from()) && "".equals(faceSlice(l.from()))
                                   && container.equals(Util.firstRealVariable(l.from()))
                                   && l.from().parameterizedType().arrays() != face.parameterizedType().arrays()
                                   && !Util.virtual(l.to()) && !l.to().equals(element) && !out.contains(l.to())
                                   && Util.mayBeSameObject(l.to().parameterizedType(), element.parameterizedType()))
                .forEach(l -> out.add(l.to()));
    }

    private static void coElements(VariableData vd, Variable hiddenContent, List<Variable> out) {
        if (!Util.virtual(hiddenContent) || Util.isVirtualModification(hiddenContent)) return;
        Variable container = Util.firstRealVariable(hiddenContent);
        if (container == null) return;
        VariableInfoContainer vic = vd.variableInfoContainerOrNull(container.fullyQualifiedName());
        if (vic == null) return;
        Links links = vic.best().linkedVariables();
        if (links == null) return;
        String face = hiddenContent.fullyQualifiedName();
        links.stream().filter(l -> l.linkNature() == LinkNatureImpl.CONTAINS_AS_MEMBER
                                   && l.from().fullyQualifiedName().equals(face)
                                   && !Util.virtual(l.to()))
                .forEach(l -> out.add(l.to()));
    }

    /*
     What a constructor keeps of its argument: nothing, the argument's content only ('new ArrayList<>(b)': '0:c.§es ⊆
     this.§es', the elements, not b), or more (b itself or a part of it in a field of this: 'new V(in)', 'this.list ←
     0:list'). A copy's own modification ('new ArrayList<>(b).add(t)', '.clear()') does not reach b, as it does not
     for a local copy ('c = new ArrayList<>(b); c.add(..)'); an element taken from it is one of b's
     (elementOfContainers). The receiver chain took every argument linked into a field of this as captured, so
     production read b modified where the engine had it unmodified. Gate NOCONTENTCAPTURE.
     */
    private static final boolean NO_CONTENT_CAPTURE = Gate.isSet("NOCONTENTCAPTURE");

    private enum Capture {NONE, CONTENT, WHOLE}

    private static Capture capture(MethodLinkedVariables mlv, ParameterInfo pi) {
        boolean any = false;
        boolean contentOnly = true;
        for (Link link : mlv.ofParameters().get(pi.index())) {
            if (link.to().variableStreamDescend()
                    .noneMatch(v -> v instanceof FieldReference fr && fr.scopeIsRecursivelyThis())) continue;
            any = true;
            Variable from = link.from();
            Variable to = link.to();
            boolean contentToContent = Util.virtual(from) && !Util.isVirtualModification(from)
                                       && pi.equals(Util.firstRealVariable(from))
                                       && Util.virtual(to) && !Util.isVirtualModification(to)
                                       && to instanceof FieldReference frTo && frTo.scopeVariable() instanceof This;
            if (!contentToContent) contentOnly = false;
        }
        if (!any) return Capture.NONE;
        return contentOnly && !NO_CONTENT_CAPTURE ? Capture.CONTENT : Capture.WHOLE;
    }

    /**
     * A node whose hidden content only is implicated (#25): an edge to it is deep-only, as is a seed. Only projections
     * carry it; the graph's nodes are the wrapped ones.
     */
    private record DeepOnly(Object node) {
    }

    /*
     #234: the hidden content of a parameter, as a node of its own. Whatever modifies the parameter deep-only (an edge
     or a seed to DeepOnly(pi)) modifies its content; at a call site the content's modification reaches what the caller
     put into the argument ('a.add(c); setAllList(a)'), and the content of the caller's own parameter when that is the
     argument. A structural modification of the parameter ('cs.clear()') does not reach this node. Never written:
     the verdicts are read off the parameters, fields and methods.
     */
    private record Content(ParameterInfo parameter) {
    }

    /*
     #347: the hidden content of a field, as Content is for a parameter: 'Own(List<F> fs) { this.fs = fs; init(); }', where
     init() modifies the elements of this.fs, does so to those of the list it was given, and of what that is a copy of.
     guava's Futures.allAsList. Never written.
     */
    private record ContentOfField(FieldInfo field) {
    }

    // Not when the type knows the content as a type parameter only: 'List<E> delegate' of guava's ImmutableList is one node
    // for all lists, and would carry what is done to the elements of one to everything ever put in another (isFieldNode)
    private boolean contentOfField(FieldInfo field) {
        return ELEMENTS_OF_COPY && knowsItsContent(field.type()) && !objectsOnly(field.type());
    }

    // 'static final RegularImmutableSet<Object> EMPTY' (guava) says no more about its content than a type parameter, and
    // what cannot be modified does not count: 'HashMap<K, Integer> map' (fernflower's VBStyleCollection) knows its K's only
    private boolean objectsOnly(ParameterizedType type) {
        return !type.parameters().isEmpty() && type.parameters().stream().allMatch(p -> p.arrays() == 0
                && (p.typeParameter() != null ? !boundIsKnown(p.typeParameter(), new HashSet<>())
                : p.bestTypeInfo() == null || p.bestTypeInfo().isJavaLangObject() || immutableForModification(p)));
    }

    /*
     The content of a parameter that is stored in a field, modified through that field. As Content at a call site, but not
     for WhileConstructing: the field's elements may be modified long after the 'new' (TestModifiedWhileConstructing's
     newLaterElements). Never written.
     */
    private record LaterContent(ParameterInfo parameter) {
    }

    private static final boolean NO_WHILE_CONSTRUCTING = Gate.isSet("NOWHILECONSTRUCTING");
    private boolean constructorInvocation; // the call site at hand is a super(..) or this(..)

    /*
     A constructor's parameter, modified by the constructor that this one invokes: 'Combiner2(f1, f2) {
     super(true, ImmutableList.of(f1, f2)); }', where Combiner's constructor modifies each element of its list. At a
     'new' the parameter's verdict does not count, as it holds what the object does later too, and the constructor's
     summary does not say what super(..) did to a list's elements: 'new Combiner2<>(f1, f2)' left f1 unmodified
     (guava's ClosingFuture.whenAllSucceed, which a run of its tests contradicted). Never written, as Content.
     Gate NOWHILECONSTRUCTING.
     */
    private record WhileConstructing(ParameterInfo parameter) {
    }

    private void whileConstructing(MethodInfo mi, Object from, Object node) {
        if (constructorInvocation && unwrap(node) instanceof ParameterInfo own && own.methodInfo() == mi) {
            successors.computeIfAbsent(from, k -> new HashSet<>()).add(new WhileConstructing(own));
        }
    }

    private static boolean invokesConstructor(MethodInfo constructor) {
        return constructor.methodBody() != null && !constructor.methodBody().isEmpty()
               && constructor.methodBody().statements().stream().anyMatch(st ->
                st instanceof ExplicitConstructorInvocation eci && !eci.isSynthetic());
    }

    private void contentSeed(Object node) {
        if (!NO_CONTAINED_ELEMENT_MOD && node instanceof ParameterInfo pi) {
            Content content = new Content(pi);
            seeds.add(content);
            structuralSeeds.add(content); // the element's own state may be what was modified
        }
        if (node instanceof FieldInfo field && contentOfField(field)) {
            seeds.add(new ContentOfField(field));
            structuralSeeds.add(new ContentOfField(field));
        }
    }

    private static Object deepOnly(Object node) {
        return node instanceof DeepOnly ? node : new DeepOnly(node);
    }

    private static Object unwrap(Object node) {
        return node instanceof DeepOnly(Object inner) ? inner : node;
    }

    /*
     CodeLaser/maddi-mod#352: 'Manifest c = new Manifest(m); c.getAttributes("a").clear()'. The hint of the constructor says
     that the new object shares objects with its argument (dependent): '0:man.§m ≡ this.§m' in its summary. So what modifies the local
     modifies m, as it does in 'new Manifest(m).getAttributes("a").clear()'. Which part is shared is not known: 'c.clear()' counts too.
     Only constructors outside the analysis: one that is analysed names the fields. 'new ArrayList<>(l)' has no such link.
     Gate NOSHARINGCOPY.
     */
    private static final boolean NO_SHARING_COPY = Gate.isSet("NOSHARINGCOPY");

    private Set<Object> projectSharingCopy(MethodInfo mi, VariableData vd, LocalVariable lv) {
        Set<Object> out = new LinkedHashSet<>();
        for (Expression value : newResult.givenTo(mi, lv)) {
            if (!(unwrap(value) instanceof ConstructorCall cc) || !cc.callsConstructorOfCreatedType()
                || orderMethods.contains(cc.constructor()) || carried(cc.constructor())) continue;
            MethodLinkedVariables mlv = cc.constructor().analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                    MethodLinkedVariablesImpl.class);
            if (mlv == null) continue;
            for (ParameterInfo pi : cc.constructor().parameters()) {
                if (pi.index() >= mlv.ofParameters().size() || pi.index() >= cc.parameterExpressions().size()) break;
                boolean shares = mlv.ofParameters().get(pi.index()).stream().anyMatch(l ->
                        l.linkNature().isIdenticalTo() && l.linkNature().pass().isEmpty()
                        && Util.isVirtualModification(l.from()) && pi.equals(Util.firstRealVariable(l.from()))
                        && Util.isVirtualModification(l.to()) && Util.firstRealVariable(l.to()) instanceof This);
                if (shares) out.addAll(projectReceiverChain(mi, vd, cc.parameterExpressions().get(pi.index()), null));
            }
        }
        return out;
    }

    private static final boolean NO_VIEW_LOCAL = Gate.isSet("NOVIEWLOCAL");
    // gate NOSHADOWCALLRESULTFIELD: the walk does not follow a call result that is part of the receiver (#80's mirror)
    private static final boolean NO_SHADOW_CALL_RESULT_FIELD = Gate.isSet("NOSHADOWCALLRESULTFIELD");
    private static final boolean NO_SHADOW_CALL_RESULT_ELEMENT = Gate.isSet("NOSHADOWCALLRESULTELEMENT");
    // gate NOSHADOWCAST: a cast (or parentheses) as a call's receiver is not projected (the modification is lost)
    private static final boolean NO_SHADOW_CAST = Gate.isSet("NOSHADOWCAST");

    /*
     'T t = x.fields().get(0).getType(); w(t);': the object in the field 'type' of an element of x.fields. The local's
     links say 't ≤ x.fields.§es' only, somewhere in the content of the list, so Field.type stayed unmodified; in
     'w(x.fields().get(0).getType())' the getter's summary, 'getType ← this.type', names it. So it does for the local.
     The field alone: what holds it the local's links have. Gate NOGETTERLOCAL.
     */
    private static final boolean NO_GETTER_LOCAL = Gate.isSet("NOGETTERLOCAL");

    /*
     A local initialised with a call whose result is a VIEW of an argument: the callee's summary says
     'rv.§m ≡ i:p.§m' (a library factory with @Independent(dependentReturnValue = true), Collections.synchronizedList;
     CodeLaser/maddi-mod#40). The local is that result, so modifying it modifies the argument, as the chained
     'synchronizedList(list).add(x)' does through projectReceiverChain. Only this link shape: the plain ≡ links between
     modification faces in general are not followed from a local (projectModificationIdenticals), and the local's own
     links carry the view as 's.§m ≡ 0:list.§m', which that rule rightly ignores. Gate NOVIEWLOCAL.
     */
    private Set<Object> projectViewLocal(MethodInfo mi, VariableData vd, LocalVariable lv) {
        if (!(lv.assignmentExpression() instanceof MethodCall mc) || mc.methodInfo() == null) return Set.of();
        MethodInfo callee = mc.methodInfo();
        MethodLinkedVariables mlv = callee.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                MethodLinkedVariablesImpl.class);
        if (mlv == null || mlv.ofReturnValue().primary() == null) return Set.of();
        String resultFqn = mlv.ofReturnValue().primary().fullyQualifiedName();
        Set<Object> out = new LinkedHashSet<>();
        for (Link link : mlv.ofReturnValue()) {
            if (!NO_GETTER_LOCAL && carriesWholeObjectModification(link)
                && resultFqn.equals(link.from().fullyQualifiedName())
                && link.to() instanceof FieldReference fr && fr.scopeIsRecursivelyThis() && fieldNode(mi, fr)) {
                out.add(fr.fieldInfo());
            }
            if (!link.linkNature().isIdenticalTo() || !link.linkNature().pass().isEmpty()
                || !resultModificationFace(link.from(), resultFqn) || !Util.isVirtualModification(link.to())) continue;
            Variable viewed = Util.firstRealVariable(link.to());
            if (viewed instanceof ParameterInfo pi && pi.methodInfo() == callee
                && pi.index() < mc.parameterExpressions().size()
                && (NO_VARARGS_VIEW || !separateVarargs(mc, pi))) {
                out.addAll(projectReceiverChain(mi, vd, mc.parameterExpressions().get(pi.index()), null));
            } else if (!NO_RECEIVER_VIEW_LOCAL && viewed instanceof This thisVar && mc.object() != null
                       && callee.typeInfo().isEqualToOrInnerClassOf(thisVar.typeInfo())) {
                // #249: a view of the call's receiver ('Collection<V> vs = map.values()': 'values.§m ≡ this.§m');
                // the chained 'map.values().clear()' reaches map through projectReceiverChain
                out.addAll(projectReceiverChain(mi, vd, mc.object(), null));
            }
        }
        return out;
    }

    // gate NORECEIVERVIEWLOCAL: a local holding a view of its call's receiver does not reach the receiver (#249)
    private static final boolean NO_RECEIVER_VIEW_LOCAL = Gate.isSet("NORECEIVERVIEWLOCAL");

    /*
     CodeLaser/maddi-mod#154: a varargs parameter given its arguments one by one ('Arrays.asList(a, b)') is a fresh array
     holding them: a view of it is a view of no argument. The engine links each argument as an element of the result
     ('l.§$s ∋ 0:a', LinkMethodCall), and a modified element reaches them that way. Only an array passed as the varargs
     array itself ('Arrays.asList(bs)') is viewed. Gate NOVARARGSVIEW: the first argument, as before.
     */
    private static final boolean NO_VARARGS_VIEW = Gate.isSet("NOVARARGSVIEW");

    static boolean separateVarargs(MethodCall mc, ParameterInfo pi) {
        if (!pi.isVarArgs()) return false;
        List<Expression> args = mc.parameterExpressions();
        if (args.size() != pi.methodInfo().parameters().size()) return true;
        ParameterizedType last = args.getLast().parameterizedType();
        return last == null || last.arrays() != pi.parameterizedType().arrays();
    }

    private Set<Object> projectModificationIdenticals(MethodInfo mi, VariableData vd,
                                                      Expression receiver,
                                                      MethodInfo callee) {
        if (!(receiver instanceof VariableExpression ve) || callee == null) return Set.of();
        VariableInfoContainer vic = vd.variableInfoContainerOrNull(ve.variable().fullyQualifiedName());
        if (vic == null) return Set.of();
        Links links = vic.best().linkedVariables();
        if (links == null) return Set.of();
        Set<Object> out = new LinkedHashSet<>();
        for (Link link : links) {
            if (!link.linkNature().isIdenticalTo()
                || !Util.isVirtualModification(link.from()) || !Util.isVirtualModification(link.to())) continue;
            Set<MethodInfo> pass = link.linkNature().pass();
            // only a ☷ link (non-empty pass set) that names the called method: the plain ≡ links (empty pass) are
            // everywhere in the dogfood (1,917 edges, codec.§m ≡ context.§m ...) and following them marked 39 CST
            // methods modifying the fixpoint does not (Value, Property, ... dropped to eventual)
            if (pass.isEmpty() || !pass.contains(callee) && callee.overrides().stream().noneMatch(pass::contains)) {
                continue;
            }
            Variable other = Util.firstRealVariable(link.to());
            if (other != null && !other.fullyQualifiedName().equals(ve.variable().fullyQualifiedName())) {
                out.addAll(project(mi, vd, other));
            }
        }
        if (!NO_RECEIVER_VIEW_LOCAL && ve.variable() instanceof LocalVariable lv) {
            out.addAll(passThroughInitializer(mi, vd, lv, callee));
        }
        return out;
    }

    /*
     #249: 'Iterator<K> it = map.keySet().iterator(); ... it.remove()'. The local's own links hold no ☷ to map (the
     chain's temporary went), but its initializer's callee says it: 'iterator.§m ☷(remove) this.§m'. When the pass set
     names the method called on the local, the initializer's receiver is modified, through projectReceiverChain (which
     follows 'keySet.§m ≡ this.§m' on to map). The chained 'map.keySet().iterator().remove()' needs no such rule.
     */
    private Set<Object> passThroughInitializer(MethodInfo mi, VariableData vd, LocalVariable lv, MethodInfo callee) {
        return lv.assignmentExpression() instanceof MethodCall inner ? passThroughCall(mi, vd, inner, callee) : Set.of();
    }

    // what 'callee', called on the result of 'inner', modifies on the caller's side by the result's ☷ links
    private Set<Object> passThroughCall(MethodInfo mi, VariableData vd, MethodCall inner, MethodInfo callee) {
        if (inner.methodInfo() == null || inner.object() == null) return Set.of();
        MethodInfo innerCallee = inner.methodInfo();
        MethodLinkedVariables mlv = innerCallee.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                MethodLinkedVariablesImpl.class);
        if (mlv == null || mlv.ofReturnValue().primary() == null) return Set.of();
        String resultFqn = mlv.ofReturnValue().primary().fullyQualifiedName();
        for (Link link : mlv.ofReturnValue()) {
            if (!link.linkNature().isIdenticalTo() || !resultModificationFace(link.from(), resultFqn)
                || !Util.isVirtualModification(link.to())) continue;
            Set<MethodInfo> pass = link.linkNature().pass();
            if (pass.isEmpty() || !pass.contains(callee) && callee.overrides().stream().noneMatch(pass::contains)) {
                continue;
            }
            if (Util.firstRealVariable(link.to()) instanceof This thisVar
                && innerCallee.typeInfo().isEqualToOrInnerClassOf(thisVar.typeInfo())) {
                return projectReceiverChain(mi, vd, inner.object(), null);
            }
        }
        return Set.of();
    }

    /**
     * Whether "one end modified" implies "the other end modified" along this link: an assigned-from link between two
     * REAL faces -- the engine's own rule (TypeModIndyAnalyzerImpl.relevantLinkForModification: a non-virtual
     * IS_ASSIGNED_TO). A virtual face must not be stripped to its owner first: {@code zero.§tss <- NONE.§tss} says the
     * two objects share hidden content, and read as {@code zero <- NONE} it marked vavr's {@code Option.None.INSTANCE}
     * modified because {@code Future.sequence} hands a new Future holding it to {@code foldLeft(zero, f)}.
     */
    static boolean carriesWholeObjectModification(Link link) {
        return link.linkNature().isAssignedFrom() && !Util.virtual(link.from()) && !Util.virtual(link.to());
    }

    /**
     * Whether modification of a call's result, by {@code outer} invoked on it (null: by whatever the result is passed
     * to), reaches the inner callee's receiver or argument along this return-value link. Between real faces, as
     * before: the result IS (part of) that object. Between virtual faces only a modification identity carries it:
     * ≡, or ☷ when its pass set admits {@code outer} -- the rule projectModificationIdenticals applies to a local
     * receiver. Element and content links on virtual faces (⊆, ∈, ~) never do: {@code list.iterator()} returns
     * {@code iterator.§es ⊆ this.§es} and {@code iterator.§m ☷(remove) this.§m}, and following either made
     * {@code values.iterator().next()} modify {@code values} (CodeLaser/maddi-mod#24 R1,
     * TestReceiverChainThroughLibrary).
     */
    // 'rv.§m': the modification face of the result variable itself
    private static boolean resultModificationFace(Variable from, String resultFqn) {
        return Util.isVirtualModification(from) && from instanceof FieldReference fr && fr.scopeVariable() != null
               && resultFqn.equals(fr.scopeVariable().fullyQualifiedName());
    }

    static boolean followsReturnLink(Link link, MethodInfo outer) {
        if (!Util.virtual(link.from()) && !Util.virtual(link.to())) return true;
        if (!link.linkNature().isIdenticalTo()
            || !Util.isVirtualModification(link.from()) || !Util.isVirtualModification(link.to())) return false;
        Set<MethodInfo> pass = link.linkNature().pass();
        return pass.isEmpty() || outer == null || pass.contains(outer)
               || outer.overrides().stream().anyMatch(pass::contains);
    }

    private static void push(Deque<Variable> todo, Variable v) {
        if (v != null) todo.add(v);
    }

    /**
     * A receiver chain we could not resolve (missing inner summary): we cannot name the nodes the
     * chain would have implicated, so conservatively give the OBSERVING method's receiver and
     * parameters an incomplete frontier — cheap over-taint at the measured 1-5 occurrences per
     * corpus (post-P2.2a).
     */
    private void taintUnprojected(MethodInfo mi, String why) {
        taint(mi, why);
        mi.parameters().forEach(pi -> taint(pi, why));
    }

    // MODREACH_TAINT=<substring>[,<substring>...]: print why a node whose FQN contains the substring gets an
    // incomplete frontier, the reason the cutover keeps its FALSE ("reverse kept (tainted)")
    private static final String[] TAINT_DEBUG = Optional.ofNullable(System.getenv("MODREACH_TAINT"))
            .map(s -> s.split(",")).orElse(new String[0]);

    private void taint(Object projected, String why) {
        Object node = unwrap(projected);
        if (frontierIncomplete.add(node) && TAINT_DEBUG.length > 0 && node instanceof Info info
            && Arrays.stream(TAINT_DEBUG).anyMatch(part -> !part.isBlank()
                                                          && info.fullyQualifiedName().contains(part))) {
            System.out.println("MODREACH_TAINT " + info + ": " + why);
        }
    }

    /** @param to a node, or a {@link DeepOnly} one: the edge then carries modification into its hidden content only */
    private void addEdge(Object from, Object to) {
        Object node = unwrap(to);
        if (from == node) return;
        FieldIn fieldIn = fieldIn(building, node);
        if (fieldIn != null) addEdge(from, to instanceof DeepOnly ? new DeepOnly(fieldIn) : fieldIn);
        if (SHADOW_WHY != null) recordForWhy(from, node);
        if (recordSites && currentSite != null) {
            edgeSites.computeIfAbsent(from, k -> new HashMap<>())
                    .putIfAbsent(node, new Site(currentSiteMethod, currentSite, null));
        }
        // #234: what modifies a parameter in its hidden content modifies that content
        if (to instanceof DeepOnly && !NO_CONTAINED_ELEMENT_MOD && node instanceof ParameterInfo pi
            && !(from instanceof Content) && !(from instanceof LaterContent)) {
            successors.computeIfAbsent(from, k -> new HashSet<>()).add(new Content(pi));
        }
        if (to instanceof DeepOnly && node instanceof FieldInfo field && contentOfField(field)) {
            successors.computeIfAbsent(from, k -> new HashSet<>()).add(new ContentOfField(field));
        }
        if (successors.computeIfAbsent(from, k -> new HashSet<>()).add(node)) {
            edgeCount++;
            if (to instanceof DeepOnly) deepOnlySuccessors.computeIfAbsent(from, k -> new HashSet<>()).add(node);
        } else if (!(to instanceof DeepOnly)) {
            Set<Object> deep = deepOnlySuccessors.get(from);
            if (deep != null) deep.remove(node); // structural as well: structural wins
        }
    }

    // ------------------------------------------------------------------ cutover writer (P2.3)

    /**
     * @param changed  every element a write changed, the structural twins' writes included (they are not counted)
     * @param weakened some write lowered or decided a value FALSE, structural twins included: what was derived from
     *                 the old value may now be too strong, and only a cleared re-derivation can lower it
     * @param onlyUpgraded every change, structural twins included, is FALSE->TRUE: without these writes each verdict
     *                 stands as it was, decided and at most too weak
     */
    public record WriteCounts(int downgraded, int decidedFalse, int decidedTrue,
                              int leftUndecided, int reverseUpgraded, int reverseKept, int contractKept,
                              Set<Info> changed, boolean weakened, boolean onlyUpgraded) {
        public static final WriteCounts NOTHING_WRITTEN = new WriteCounts(0, 0, 0, 0, 0, 0, 0, Set.of(), false, false);

        public String summary() {
            return "modreach wrote: " + downgraded + " TRUE->FALSE downgrades, "
                   + decidedFalse + " null->FALSE, " + decidedTrue + " null->TRUE, "
                   + leftUndecided + " left undecided (frontier), "
                   + reverseUpgraded + " FALSE->TRUE upgrades, " + reverseKept + " reverse kept (tainted), "
                   + contractKept + " contract kept (authored on a bodiless method)";
        }
    }

    /**
     * PLAN §14 P2.3a: the single-writer cutover. Applies the reachability verdict to the three
     * frozen properties, post-fixpoint:
     * <ul>
     * <li>reached and not currently FALSE: overwrite FALSE — every such write is exactly a
     *     divergence (frozen optimistic TRUE) or an undecided null;</li>
     * <li>unreached and currently null: TRUE if the node's in-edge frontier was constructible
     *     (§10.1), otherwise left undecided (honest null beats optimistic TRUE);</li>
     * <li>unreached and currently FALSE: upgraded to TRUE when the frontier was constructible —
     *     P3 retires the "reverse divergence = pass bug" doctrine: with primitive seeding, this
     *     class is exactly the fixpoint's undecided-callee recursion pessimism
     *     (TestRecursionThroughAbstract; dogfood 2026-07-22). Tainted nodes keep their FALSE;</li>
     * <li>immutable-typed parameters are never downgraded (their objects cannot be modified;
     *     mirrors TypeModIndyAnalyzerImpl.handleParameter's immutability shortcut).</li>
     * </ul>
     * The caller must freeze the three properties against later writers (TolerantWrite) —
     * Bool's legal overwrite direction is FALSE->TRUE, so any re-derivation writer could
     * silently undo a downgrade.
     * <p>
     * ⛔ {@code contracted} is the ONE exception to the single-writer authority, added 2026-09-22. A bodiless
     * method has nothing to compute from, so the value the analyzer derives for it is the disjunction over its
     * implementations — and this pass reaches it through exactly those implementations. That is the very
     * reconstruction an authored {@code @NotModified} exists to override, so the pass must leave a contracted
     * bodiless method alone; the guard still reports each implementation that breaks the contract.
     * <p>
     * The predicate covers BOTH element kinds this pass writes for a method: the method itself
     * ({@code NON_MODIFYING_METHOD}) and each of its parameters ({@code UNMODIFIED_PARAMETER}), since a bodiless
     * method's parameter is folded over the implementations' parameter at the same index by the same logic.
     * {@code UNMODIFIED_FIELD}, the third frozen property, deliberately has NO contracted case: a field is never
     * bodiless, {@code FieldAnalyzerImpl} computes it from the code that touches the field, and
     * {@code SourceContractMaterializer.materialize(FieldInfo)} never materializes it on source — so there is no
     * authored value here to protect, and inventing one would assert what the analyzer can check.
     * <p>
     * Without this, an authored contract was seeded in pass 1, overwritten to FALSE here (this writer calls
     * {@code analysis.overwrite} directly, bypassing TolerantWrite), and could never be re-seeded because the
     * caller then FREEZES the three properties. Measured on vavr 1.0.1: the written {@code nonModifyingMethod}
     * of ten {@code io.vavr.Value} methods was byte-identical with and without their {@code @NotModified}
     * annotations — the contracts changed nothing at all.
     */
    public WriteCounts writeVerdicts(List<Info> analysisOrder, Report report,
                                     Predicate<Info> contracted) {
        return writeVerdicts(analysisOrder, report, contracted, false);
    }

    /**
     * @param trial write nothing, only tell what would be written
     */
    public WriteCounts writeVerdicts(List<Info> analysisOrder, Report report,
                                     Predicate<Info> contracted, boolean trial) {
        this.trial = trial;
        AnalysisHelper analysisHelper = new AnalysisHelper();
        int[] counts = new int[8]; // indexed by the write-result constants
        Set<Info> changed = new LinkedHashSet<>();
        boolean[] weakened = {false};
        boolean[] decidedTrue = {false};
        BiConsumer<Info, Integer> track = (element, result) -> {
            if (result == DOWNGRADED || result == DECIDED_FALSE) weakened[0] = true;
            if (result == DECIDED_TRUE) decidedTrue[0] = true;
            if (result == DOWNGRADED || result == DECIDED_FALSE || result == DECIDED_TRUE
                || result == REVERSE_UPGRADED) {
                changed.add(element);
            }
        };
        for (Info info : analysisOrder) {
            switch (info) {
                case MethodInfo mi -> {
                    int r = write(mi.analysis(), PropertyImpl.NON_MODIFYING_METHOD,
                            report.reached().contains(mi), report.frontierIncomplete().contains(mi), false, mi,
                            contracted.test(mi));
                    counts[r]++;
                    writeCulprit(mi, PropertyImpl.NON_MODIFYING_METHOD, report);
                    track.accept(mi, r);
                    // the structural twin (#25), from the structural closure; not counted
                    track.accept(mi, write(mi.analysis(), PropertyImpl.STRUCTURALLY_NON_MODIFYING_METHOD,
                            report.reachedStructural().contains(mi), report.frontierIncomplete().contains(mi), false, mi,
                            contracted.test(mi)));
                    for (ParameterInfo pi : mi.parameters()) {
                        boolean immutable = immutableForModification(pi.parameterizedType());
                        int rp = write(pi.analysis(), PropertyImpl.UNMODIFIED_PARAMETER,
                                report.reached().contains(pi), report.frontierIncomplete().contains(pi), immutable, pi,
                                contracted.test(pi));
                        counts[rp]++;
                        track.accept(pi, rp);
                        writeCulprit(pi, PropertyImpl.UNMODIFIED_PARAMETER, report);
                        track.accept(pi, write(pi.analysis(), PropertyImpl.STRUCTURALLY_UNMODIFIED_PARAMETER,
                                report.reachedStructural().contains(pi), report.frontierIncomplete().contains(pi),
                                immutable, pi, contracted.test(pi)));
                    }
                }
                case FieldInfo fi -> {
                    boolean immutable = immutableForModification(fi);
                    int r = write(fi.analysis(), PropertyImpl.UNMODIFIED_FIELD,
                            report.reached().contains(fi), report.frontierIncomplete().contains(fi), immutable, fi,
                            false);
                    counts[r]++;
                    track.accept(fi, r);
                    writeCulprit(fi, PropertyImpl.UNMODIFIED_FIELD, report);
                    track.accept(fi, write(fi.analysis(), PropertyImpl.STRUCTURALLY_UNMODIFIED_FIELD,
                            report.reachedStructural().contains(fi), report.frontierIncomplete().contains(fi), immutable,
                            fi, false));
                }
                default -> {
                }
            }
        }
        return new WriteCounts(counts[DOWNGRADED], counts[DECIDED_FALSE], counts[DECIDED_TRUE],
                counts[LEFT_UNDECIDED], counts[REVERSE_UPGRADED], counts[REVERSE_KEPT], counts[CONTRACT_KEPT],
                changed, weakened[0], !changed.isEmpty() && !weakened[0] && !decidedTrue[0]);
    }

    /*
     Culprits: a reached element whose property is now FALSE gets its cause chain, as statements. Overwritten each
     round: a later MODREACH round can reach it along another chain. An element left unmodified keeps a stale one
     from an earlier round, if any, which the consumers ignore (they show a why only beside its annotation).
     */
    private void writeCulprit(Info info, Property property, Report report) {
        if (trial || !recordSites || !report.reached().contains(info)) return;
        Value.Bool value = info.analysis().getOrNull(property, ValueImpl.BoolImpl.class);
        if (value == null || !value.isFalse()) return;
        List<Value.Culprit.Step> steps = culprit(info, report);
        if (steps.isEmpty()) return;
        ValueImpl.CulpritImpl culprit = new ValueImpl.CulpritImpl(steps);
        if (info.analysis().haveAnalyzedValueFor(PropertyImpl.MODIFIED_CULPRIT)) {
            info.analysis().overwrite(PropertyImpl.MODIFIED_CULPRIT, culprit);
        } else {
            info.analysis().set(PropertyImpl.MODIFIED_CULPRIT, culprit);
        }
    }

    /*
     The cause chain from a reached node back to its seed, the node's own statement first: each edge at the
     statement that built it (a call implicating the receiver, an argument), then the seed, the modification itself.
     An edge built outside the walk is told by what it stands for (a field a parameter is stored in, an
     implementation); one that says nothing is left out.
     */
    private List<Value.Culprit.Step> culprit(Object node, Report report) {
        List<Value.Culprit.Step> steps = new ArrayList<>();
        Object at = node;
        for (int guard = 0; report.cause().containsKey(at) && guard < 64; guard++) {
            Object from = report.cause().get(at);
            Site site = edgeSites.getOrDefault(from, Map.of()).get(at);
            Value.Culprit.Step step = site != null
                    ? Culprits.step(site.in(), site.element(), describe(site.element()))
                    : sitelessEdge(from);
            if (step != null) Culprits.add(steps, step);
            at = from;
        }
        Site seed = seedSites.get(at);
        if (seed != null && sharedCalleeSeed(seed.why()) && !steps.isEmpty()) {
            // a callee outside the analysis, seeded once for all its callers: the site recorded may be anyone's call,
            // so the reason goes with the call this chain went through
            Value.Culprit.Step last = steps.getLast();
            steps.set(steps.size() - 1, new Value.Culprit.Step(last.uri(), last.line(), last.column(),
                    last.text() + ", " + reason(seed.why()) + (assumed(at) ? " (no annotation: the default)" : "")));
        } else if (seed != null) {
            String text = seed.element() == null ? reason(seed.why())
                    : describe(seed.element()) + suffix(seed.why());
            Culprits.add(steps, Culprits.step(seed.in(), seed.element() != null ? seed.element() : seed.in(), text));
        }
        return steps;
    }

    private static String describe(Element e) {
        return switch (e) {
            case Assignment a when a.variableTarget() != null -> "assigns " + targetName(a.variableTarget());
            case MethodCall mc when mc.methodInfo() != null -> Culprits.describeCall(mc, mc.methodInfo());
            case ConstructorCall cc when cc.callsConstructorOfCreatedType() -> Culprits.describeCall(cc, cc.constructor());
            default -> "modifies";
        };
    }

    private static String targetName(Variable v) {
        return switch (v) {
            case FieldReference fr when fr.scopeIsRecursivelyThis() -> "this." + fr.fieldInfo().name();
            case FieldReference fr when fr.scopeVariable() != null ->
                    fr.scopeVariable().simpleName() + "." + fr.fieldInfo().name();
            case FieldReference fr -> fr.fieldInfo().name();
            // 'f()[i] = x': an element of a call's result has no array variable (#197)
            case DependentVariable dv when dv.arrayVariable() == null -> dv.simpleName();
            case DependentVariable dv -> dv.arrayVariable().simpleName() + "[..]";
            default -> v.simpleName();
        };
    }

    // an edge built outside the walk: E3 (a field into the parameters stored in it), E6 (an implementation)
    private static Value.Culprit.Step sitelessEdge(Object from) {
        return switch (from) {
            case FieldInfo fi -> Culprits.step(fi, fi, "stored in field " + fi.name() + ", which is modified");
            case MethodInfo mi -> Culprits.step(mi, mi, "implementation " + mi.typeInfo().simpleName() + "."
                                                       + mi.name() + " modifies");
            case ParameterInfo pi -> Culprits.step(pi.methodInfo(), pi, "implementation "
                    + pi.methodInfo().typeInfo().simpleName() + "." + pi.methodInfo().name() + " modifies "
                    + pi.name());
            default -> null;
        };
    }

    // a library callee whose verdict is the defaults analyzer's assumption, not an annotation's statement
    private static boolean assumed(Object node) {
        Property property = switch (node) {
            case MethodInfo _ -> PropertyImpl.NON_MODIFYING_METHOD;
            case ParameterInfo _ -> PropertyImpl.UNMODIFIED_PARAMETER;
            default -> null;
        };
        return property != null && ((Info) node).analysis().getOrDefault(PropertyImpl.ASSUMED_DEFAULTS,
                ValueImpl.SetOfStringsImpl.EMPTY_SET).set().contains(property.key());
    }

    private static boolean sharedCalleeSeed(String why) {
        return why != null && (why.startsWith("non-analyzed") || why.startsWith("undecided abstract callee"));
    }

    // a seed's reason after its statement's own description
    private static String suffix(String why) {
        if (why == null || why.startsWith("assignment to") || why.startsWith("array-element assignment")) return "";
        return ", " + reason(why);
    }

    private static String reason(String why) {
        if (why == null) return "modified";
        if (why.equals("non-analyzed modifying callee")) return "a modifying method outside the analysis";
        if (why.equals("non-analyzed @Modified parameter")) return "which modifies that argument";
        if (why.startsWith("undecided abstract callee")) return "undecided, taken as modifying";
        if (why.startsWith("statement-level unmodified FALSE on ")) {
            return "modifies " + why.substring("statement-level unmodified FALSE on ".length());
        }
        return why;
    }

    private static final int NO_CHANGE = 0, DOWNGRADED = 1, DECIDED_FALSE = 2, DECIDED_TRUE = 3,
            LEFT_UNDECIDED = 4, REVERSE_KEPT = 5, REVERSE_UPGRADED = 6, CONTRACT_KEPT = 7;

    private boolean trial; // see writeVerdicts

    private void set(PropertyValueMap analysis, Property property, Value value) {
        if (!trial) analysis.set(property, value);
    }

    private void overwrite(PropertyValueMap analysis, Property property, Value value) {
        if (!trial) analysis.overwrite(property, value);
    }

    private int write(PropertyValueMap analysis, Property property,
                      boolean reached, boolean tainted, boolean immutableType, Object element,
                      boolean contracted) {
        Value.Bool current = analysis.getOrNull(property, ValueImpl.BoolImpl.class);
        // ⚠ A contract blocks the DOWNGRADE, never an upgrade. The reached branch below is the only one that
        // can write FALSE, and it is the one an authored declaration on a bodiless element overrides; the
        // unreached branches only ever write or keep TRUE, which agrees with the contract and is strictly more
        // information. Skipping the whole write instead cost io.codelaser.maddi.cst.api.analysis.Value.Precondition
        // its eventual verdict (TestEventualRatchet 224 -> 225, 2026-09-22): a contracted element whose value was
        // still FALSE lost the reverse-upgrade that would have lifted it.
        if (reached && contracted) return CONTRACT_KEPT;
        if (immutableType) {
            // an immutable object cannot be modified: reached is the union's over-reach, and a FALSE is the
            // fixpoint's, which did not know the object (a final field's initializer, immutableForModification) or
            // the type's immutability yet (the family is re-derived between rounds). Under the freeze nothing else
            // may correct either: fernflower's VarType constants ended without unmodifiedField (maddi-mod#101).
            if (current == null) {
                set(analysis, property, ValueImpl.BoolImpl.TRUE);
                return DECIDED_TRUE;
            }
            if (current.isFalse()) {
                overwrite(analysis, property, ValueImpl.BoolImpl.TRUE);
                return REVERSE_UPGRADED;
            }
            return NO_CHANGE;
        }
        if (!reached && current != null && current.isFalse() && settledFalse.contains(element)) {
            // #137: settled after a period-2 oscillation; the conservative value stands
            return NO_CHANGE;
        }
        if (reached) {
            if (current == null) {
                set(analysis, property, ValueImpl.BoolImpl.FALSE);
                return DECIDED_FALSE;
            }
            if (current.isTrue()) {
                overwrite(analysis, property, ValueImpl.BoolImpl.FALSE);
                return DOWNGRADED;
            }
            return NO_CHANGE; // already FALSE: agreement
        }
        if (current == null) {
            if (!tainted) {
                set(analysis, property, ValueImpl.BoolImpl.TRUE);
                return DECIDED_TRUE;
            }
            return LEFT_UNDECIDED;
        }
        if (current.isFalse()) {
            if (!tainted) {
                // P3: with primitive seeding, complete-frontier unreached is positive evidence of
                // "unmodified" — the same trust the null->TRUE branch above has always exercised.
                // This class is the fixpoint's undecided-callee recursion pessimism.
                overwrite(analysis, property, ValueImpl.BoolImpl.TRUE);
                return REVERSE_UPGRADED;
            }
            if (!trial) LOGGER.warn("modreach reverse-kept (tainted): {} {}", property.key(), element);
            return REVERSE_KEPT;
        }
        return NO_CHANGE; // TRUE and unreached: agreement
    }

    /**
     * @param cause      the BFS predecessor of each reached node, for explanations; null to record none
     * @param structural skip the deep-only edges (#25)
     */
    private Set<Object> closure(Set<Object> from, Map<Object, Object> cause, boolean structural) {
        Set<Object> reached = new HashSet<>(from);
        if (FUNCTION_PARAMETER_IGNORED) reached.removeIf(ShadowModificationPass::ignoredFunction);
        Deque<Object> todo = new ArrayDeque<>(reached);
        while (!todo.isEmpty()) {
            Object node = todo.poll();
            // an immutable-typed node cannot transmit modification: its object graph cannot change,
            // so any edge out of it is vacuous. Without this cut, chains propagated THROUGH String
            // parameters/fields (the writer's immutable guard stopped the WRITE but not the walk) —
            // fernflower cause-chain diagnosis 2026-07-19.
            if (immutableTyped(node)) continue;
            // #125: neither does a parameter its author contracted unmodified on a method with a body
            // (Util.explicitNotModifiedContractOnBody): the #116 union may reach it through an override, but that
            // is the override's breach, which the guard reports, not a modification of the callers' arguments
            if (node instanceof ParameterInfo pi && Util.explicitNotModifiedContractOnBody(pi)) continue;
            Set<Object> deepOnly = structural ? deepOnlySuccessors.getOrDefault(node, Set.of()) : Set.of();
            for (Object next : successors.getOrDefault(node, Set.of())) {
                // both of its ends, whichever comes last
                if (next instanceof FieldOfResult both
                    && !(reached.contains(both.called) && reached.contains(both.field))) continue;
                if (next instanceof BothModified(Object by, Set<?> called)
                    && !(reached.contains(by) && called.stream().anyMatch(reached::contains))) continue;
                if (FUNCTION_PARAMETER_IGNORED && ignoredFunction(next)) continue;
                if (!deepOnly.contains(next) && reached.add(next)) {
                    if (cause != null) cause.put(next, node);
                    todo.add(next);
                }
            }
        }
        return reached;
    }

    /*
     CodeLaser/maddi-mod#160, gate NOFUNCTIONPARAMETERIGNORED, the book's §080: a parameter of function type ignores
     modifications, on every method, unless it is annotated @Modified. ShallowMethodAnalyzer has it for library methods. So applying the function, or
     handing it on, does not modify the parameter. What the function does to its ARGUMENT is not ignored, and here it
     differs from an explicit @IgnoreModifications: for a parameter of the method it is up to the caller that supplies the
     function (PassedFunction); for anything else ('f.accept(this.list)', a captured function) nobody would see it
     */
    private static final boolean FUNCTION_PARAMETER_IGNORED = !Gate.isSet("NOFUNCTIONPARAMETERIGNORED");

    private static boolean ignoredFunction(Object node) {
        Object o = node instanceof DeepOnly(Object inner) ? inner : node;
        return o instanceof ParameterInfo pi && functionParameter(pi);
    }

    private static boolean functionParameter(ParameterInfo pi) {
        return FunctionTypes.isLibraryFunctionType(pi.parameterizedType())
               && pi.annotations().stream().noneMatch(ShadowModificationPass::isModifiedAnnotation);
    }

    private boolean immutableTyped(Object node) {
        return switch (node) {
            case ParameterInfo pi -> immutableForModification(pi.parameterizedType());
            case FieldInfo fi -> immutableForModification(fi);
            default -> false;
        };
    }

    private boolean immutableVariable(Variable v) {
        return v.parameterizedType() != null
               && immutableForModification(v.parameterizedType());
    }

    /*
    "An immutable object cannot be modified": the deep immutability of the declared type (the type arguments
    folded in), as before -- and, under the RECEIVERLEVEL gate, the base type at hc-level or better, the mirror
    of the engine's level rule (ReceiverLevel): a call cannot modify a container whose own fields cannot change,
    whatever it holds.
     */
    private boolean immutableForModification(ParameterizedType pt) {
        return analysisHelper.typeImmutable(pt).isImmutable()
               || ReceiverLevel.enabled() && ReceiverLevel.immutableBaseType(pt);
    }

    /*
    A field by its declared type, or by the object it holds when that is known on the spot (CodeLaser/maddi-mod#101):
    a final field whose initializer constructs it holds an object of exactly that class for good, so the class's
    extensibility, which is all that keeps fernflower's VarType at immutable-HC (GenericType extends it and modifies),
    says nothing about it. 'static final VarType VARTYPE_INT = new VarType(TYPE_INT)' is reached through every
    VarType parameter a GenericType makes modified, yet its object cannot change. Purely local, so sound for any
    caller (docs/design/dynamic-immutability-feasibility.md, part 2's "locally in ctor/initializer" shape); an empty
    array, which has nothing to modify, likewise.
     */
    private boolean immutableForModification(FieldInfo fi) {
        return immutableForModification(fi.type()) || immutableObjectOfInitializer(fi);
    }

    private boolean immutableObjectOfInitializer(FieldInfo fi) {
        if (!fi.isFinal() || fi.initializer() == null || fi.initializer().isEmpty()) return false;
        Expression init = fi.initializer();
        if (init instanceof ArrayInitializer ai) return ai.expressions().isEmpty();
        if (!(init instanceof ConstructorCall cc)) return false;
        if (cc.arrayInitializer() != null) return cc.arrayInitializer().expressions().isEmpty();
        // 'new int[128]': the object is the array, whose cells can be written, not an int; 'new int[0]' has none
        if (cc.parameterizedType().arrays() > 0) {
            return !cc.parameterExpressions().isEmpty()
                   && cc.parameterExpressions().getFirst() instanceof IntConstant size && size.constant() == 0;
        }
        if (!cc.callsConstructorOfCreatedType()) return false;
        TypeInfo created = cc.constructor().typeInfo();
        return STATELESS_OBJECT && cc.anonymousClass() == null && stateless(created) || exactlyImmutable(created);
    }

    /*
     CodeLaser/maddi-mod#349, opt-out NOSTATELESSOBJECT: 'static final FloatArrayType INSTANCE = new FloatArrayType()' (vavr),
     of a class without instance fields. Whatever a method of its interface does in other implementations, this object has
     nothing to change. Not an inner class, which has its outer object.
     */
    private static final boolean STATELESS_OBJECT = !Gate.isSet("NOSTATELESSOBJECT");

    private static boolean stateless(TypeInfo typeInfo) {
        if (typeInfo.isInnerClass()) return false;
        for (TypeInfo t = typeInfo; t != null && !t.isJavaLangObject();
             t = t.parentClass() == null ? null : t.parentClass().typeInfo()) {
            // the private fields of a library class are not known
            if (t.compilationUnit().externalLibrary() || t.fields().stream().anyMatch(f -> !f.isStatic())) return false;
        }
        return true;
    }

    /*
    An object of exactly this class cannot change: the class is immutable but for its hidden content, and none of its
    own or its superclasses' instance fields holds any (each is primitive or of a deeply immutable type), so what
    hides is only what a subclass might add.
     */
    private boolean exactlyImmutable(TypeInfo typeInfo) {
        if (!typeInfo.typeParameters().isEmpty()) return false;
        if (!analysisHelper.typeImmutable(typeInfo.asSimpleParameterizedType()).isAtLeastImmutableHC()) return false;
        for (TypeInfo t = typeInfo; t != null && !t.isJavaLangObject();
             t = t.parentClass() == null ? null : t.parentClass().typeInfo()) {
            for (FieldInfo f : t.fields()) {
                if (f.isStatic()) continue;
                if (!f.type().isPrimitiveExcludingVoid() && !analysisHelper.typeImmutable(f.type()).isImmutable()) {
                    return false;
                }
            }
        }
        return true;
    }

    /*
     CodeLaser/maddi-mod#282: the E6 edges of the method references implementing mi, mapped onto their targets
     (MethodReferenceImplementation): a bound reference's target receiver into mi's receiver; the target's parameter
     into the abstract method's parameter it stands for, the target's receiver into parameter 0 for an unbound one. A
     target outside the order (a library method) is evidence, not a node the walk reaches: its FALSE seeds.
     */
    private void methodReferenceEdges(MethodInfo mi) {
        if (!mi.isAbstract() || !Util.unionOverImplementations(mi)) return;
        for (MethodInfo target : MethodReferenceImplementation.of(mi)) {
            MethodReferenceImplementation.Kind kind = MethodReferenceImplementation.kind(mi, target);
            if (kind == null) continue;
            boolean inOrder = orderMethods.contains(target);
            if (kind == MethodReferenceImplementation.Kind.BOUND) methodReferenceEdge(mi, target, target, mi, inOrder);
            for (ParameterInfo pi : mi.parameters()) {
                int index = MethodReferenceImplementation.targetIndex(kind, pi.index());
                Object from = index == MethodReferenceImplementation.RECEIVER ? target : target.parameters().get(index);
                methodReferenceEdge(mi, target, from, pi, inOrder);
            }
        }
    }

    private void methodReferenceEdge(MethodInfo mi, MethodInfo target, Object from, Object to, boolean inOrder) {
        if (inOrder) {
            addEdge(from, to);
            return;
        }
        Value.Bool frozen = switch (from) {
            case MethodInfo m -> m.analysis().getOrNull(PropertyImpl.NON_MODIFYING_METHOD, ValueImpl.BoolImpl.class);
            case ParameterInfo p -> p.analysis().getOrNull(PropertyImpl.UNMODIFIED_PARAMETER, ValueImpl.BoolImpl.class);
            default -> null;
        };
        if (frozen != null && frozen.isFalse()) {
            seedWithOrigin(to, mi, "method reference " + target.fullyQualifiedName() + " modifies");
        }
    }
}
