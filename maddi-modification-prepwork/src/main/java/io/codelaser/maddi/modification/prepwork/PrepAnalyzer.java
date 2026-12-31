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

package io.codelaser.maddi.modification.prepwork;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.codelaser.maddi.callgraph.CallGraphContributions;
import io.codelaser.maddi.callgraph.ComputeAnalysisOrder;
import io.codelaser.maddi.callgraph.ComputeCallGraph;
import io.codelaser.maddi.cst.api.analysis.Codec;
import io.codelaser.maddi.cst.api.analysis.Property;
import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.element.Element;
import io.codelaser.maddi.cst.api.element.ModuleInfo;
import io.codelaser.maddi.cst.api.expression.ConstructorCall;
import io.codelaser.maddi.cst.api.expression.InstanceOf;
import io.codelaser.maddi.cst.api.expression.Lambda;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.InfoMapView;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.statement.Block;
import io.codelaser.maddi.cst.api.statement.LocalTypeDeclaration;
import io.codelaser.maddi.cst.api.statement.Statement;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.graph.G;
import io.codelaser.maddi.graph.util.TimedLogger;
import io.codelaser.maddi.inspection.api.byname.ByNameReference;
import io.codelaser.maddi.inspection.api.byname.ByNameSink;
import io.codelaser.maddi.inspection.api.parser.ParseResult;
import io.codelaser.maddi.modification.common.AnalyzerException;
import io.codelaser.maddi.modification.common.defaults.InheritedModification;
import io.codelaser.maddi.modification.common.getset.ApplyGetSetTranslation;
import io.codelaser.maddi.modification.common.getset.GetSetHelper;
import io.codelaser.maddi.modification.prepwork.callgraph.ComputePartOfConstructionFinalField;

/*
do all the analysis of this phase

at the level of the type
- hidden content analysis
- call graph, call cycle, partOfConstruction
- simple immutability status

at the level of the method
- variable data, variable info, assignments
- simple modification status
 */
public class PrepAnalyzer {
    private static final Logger LOGGER = LoggerFactory.getLogger(PrepAnalyzer.class);
    private static final TimedLogger TIMED_LOGGER = new TimedLogger(LOGGER, 1000);
    public static final Predicate<TypeInfo> DO_NOT_ACCEPT_EXTERNALS =
            t -> t.compilationUnit() != null && !t.compilationUnit().externalLibrary();

    /**
     * Per-type "this type has been through {@link #doType(TypeInfo)}" marker, and the idempotency guard for the
     * Tier-2 incremental reparse; see the comment in {@code doType}.
     * <p>
     * INTRINSIC, and CARRIED on a rewire, together with everything this marker vouches for: a rewired type keeps
     * its methods', statements' and field initializers' {@code VariableData} ({@code VariableDataImpl.rewire}), its
     * {@code ALWAYS_ESCAPES}, {@code INSTANCEOF_SCOPE} and the anonymous types'
     * {@code VARIABLES_OF_ENCLOSING_METHOD}, so prep skips it exactly as it skips a kept type -- except for the one
     * thing a type's prep writes onto OTHER types, its methods' entries in IMPLEMENTATIONS, which doType repeats. The graph-wide values
     * ({@code PART_OF_CONSTRUCTION}, {@code FINAL_FIELD}, {@code RECURSIVE_METHOD}) are not carried; the global
     * passes recompute them. {@code AnalysisFingerprint} only fingerprints {@code CROSS_TYPE_DERIVED} properties.
     * <p>
     * The one cross-type input of a type's own prep is its callees' getter/setter status ({@code GET_SET_FIELD}):
     * a call to a getter becomes a field read. Each type records the status it read ({@link #GET_SET_ASSUMPTIONS},
     * carried too); a skipped type whose callee's status changed is cleared and prepped again after the main pass.
     */
    public static final Property PREPPED = new PropertyImpl("typePrepped", ValueImpl.BoolImpl.FALSE,
            Property.AnalysisTier.INTRINSIC, true);

    /**
     * The getter/setter status, as this type's prep read it, of every source method its bodies call: the one
     * cross-type input of a type's own prep (a call to a getter is recorded as a read of the field). Carried with the
     * rest of the prep data; a type that prep skipped because it arrived prepped is checked against it once every type
     * has been prepped, and prepped again when a callee's status changed ({@link #doPrimaryTypesReturnComputeCallGraph}).
     */
    public static final Property GET_SET_ASSUMPTIONS = new PropertyImpl("getSetAssumptions", GetSetAssumptions.EMPTY,
            Property.AnalysisTier.INTRINSIC, true);

    /**
     * See {@link #GET_SET_ASSUMPTIONS}. {@code unresolved}: a callee the rewire could not map onto a method of the new
     * generation (it was removed or changed its signature), which is a change by itself.
     */
    public record GetSetAssumptions(Map<MethodInfo, String> statusByCallee, boolean unresolved) implements Value {
        public static final GetSetAssumptions EMPTY = new GetSetAssumptions(Map.of(), false);

        @Override
        public boolean isDefault() {
            return statusByCallee.isEmpty() && !unresolved;
        }

        @Override
        public Codec.EncodedValue encode(
                Codec codec, Codec.Context context) {
            return null; // not streamed
        }

        @Override
        public Value rewire(InfoMapView infoMap) {
            Map<MethodInfo, String> map = new HashMap<>();
            boolean lost = unresolved;
            for (Map.Entry<MethodInfo, String> e : statusByCallee.entrySet()) {
                MethodInfo rewired;
                try {
                    rewired = infoMap.methodInfo(e.getKey());
                } catch (RuntimeException re) {
                    rewired = null;
                }
                if (rewired == null) lost = true;
                else map.put(rewired, e.getValue());
            }
            return new GetSetAssumptions(Map.copyOf(map), lost);
        }

        @Override
        public String toString() {
            return statusByCallee.entrySet().stream().map(e -> e.getKey().fullyQualifiedName() + "=" + e.getValue())
                           .sorted().collect(Collectors.joining(", ", "[", "]")) + (unresolved ? " unresolved" : "");
        }
    }

    private static final Predicate<Property> CARRIED_PREP = p -> p.carryOnRewire()
                                                                  && p.analysisTier() == Property.AnalysisTier.INTRINSIC;

    // the primary types doType skipped because they arrived prepped, in this run; see doPrimaryTypesReturnComputeCallGraph
    private final Set<TypeInfo> skipped = ConcurrentHashMap.newKeySet();
    // Options.testImplementationsCount false: test implementations of main methods, held back until every type is
    // prepped (MethodAnalyzer.registerImplementation / releaseHeldTestImplementations)
    private final Map<MethodInfo, Set<MethodInfo>> heldTestImplementations = new ConcurrentHashMap<>();

    Map<MethodInfo, Set<MethodInfo>> heldTestImplementations() {
        return options.testImplementationsCount() ? null : heldTestImplementations;
    }
    private final ImplementationSets implementationSets = new ImplementationSets();

    ImplementationSets implementationSets() {
        return implementationSets;
    }

    // of the last doPrimaryTypesReturnComputeCallGraph; see typesPrepped()
    private int typesPrepped;
    private int typesCarried;
    private int typesReprepped;

    /**
     * Of the last run over a set of primary types: how many were prepped, and how many arrived prepped (kept, or
     * rewired with their prep data carried) and were skipped. Passing the whole universe after a partial re-parse is
     * how a caller preps "these, into that" (docs/design/incremental-and-overlay.md §7 item 6): only the re-parsed
     * types, and the rewired ones whose data could not be carried, are prepped.
     */
    public int typesPrepped() {
        return typesPrepped;
    }

    public int typesCarried() {
        return typesCarried;
    }

    /** Of the last run: carried types prepped again because a callee's getter/setter status changed. */
    public int typesReprepped() {
        return typesReprepped;
    }

    private final MethodAnalyzer methodAnalyzer;
    private final Runtime runtime;
    final Options options;
    private int typesProcessed;
    // collects per-type/per-method failures when options.faultTolerant; thread-safe for parallel runs
    private final List<AnalyzerException> exceptions = Collections.synchronizedList(new ArrayList<>());

    public PrepAnalyzer(Runtime runtime) {
        this(runtime, new Options.Builder().build());
    }

    /**
     * @param testImplementationsCount test code counts as much as main code (the default, Bart 2026-12-13): an
     *                                 implementation in a test source set enters the IMPLEMENTATIONS of the main
     *                                 methods it overrides, so a test class that modifies makes their union modifying.
     *                                 False: a main method's union is over main implementations only (guava's
     *                                 FunctionsTest.CountingSupplier made Supplier.get() modifying, and through it
     *                                 Function.apply's input). A main method with test implementations only keeps those
     *                                 (Bart 2026-12-14): it is not treated as having none. Like the closed-world option, a choice of what the
     *                                 analysed world is.
     */
    public record Options(boolean doNotRecurseIntoAnonymous, boolean trackObjectCreations, boolean parallel,
                          boolean faultTolerant, boolean testImplementationsCount) {
        public static class Builder {
            boolean doNotRecurseIntoAnonymous;
            boolean trackObjectCreations;
            boolean parallel;
            boolean faultTolerant;
            boolean testImplementationsCount = true;

            public Builder setTestImplementationsCount(boolean testImplementationsCount) {
                this.testImplementationsCount = testImplementationsCount;
                return this;
            }

            public Builder setDoNotRecurseIntoAnonymous(boolean doNotRecurseIntoAnonymous) {
                this.doNotRecurseIntoAnonymous = doNotRecurseIntoAnonymous;
                return this;
            }

            public Builder setParallel(boolean parallel) {
                this.parallel = parallel;
                return this;
            }

            public Builder setTrackObjectCreations(boolean trackObjectCreations) {
                this.trackObjectCreations = trackObjectCreations;
                return this;
            }

            /**
             * When true, a failure while analyzing one type or method is recorded (see {@link #exceptions()})
             * and analysis continues with the remaining types/methods, instead of aborting the whole run.
             * Default false, so tests and direct callers keep their fail-fast behaviour.
             */
            public Builder setFaultTolerant(boolean faultTolerant) {
                this.faultTolerant = faultTolerant;
                return this;
            }

            public Options build() {
                return new Options(doNotRecurseIntoAnonymous, trackObjectCreations, parallel, faultTolerant,
                        testImplementationsCount);
            }
        }
    }

    public PrepAnalyzer(Runtime runtime, Options options) {
        methodAnalyzer = new MethodAnalyzer(runtime, this);
        this.runtime = runtime;
        this.options = options;
    }

    boolean trackObjectCreations() {
        return options.trackObjectCreations();
    }

    /*
        we go via the FQN because we're in the process of translating them.
         */
    public void doMethod(MethodInfo methodInfo) {
        doMethod(methodInfo, methodInfo.methodBody());
    }

    public void doMethod(MethodInfo methodInfo, Block methodBlock) {
        methodAnalyzer.doMethod(methodInfo, methodBlock);
    }

    public List<Info> doPrimaryTypes(Set<TypeInfo> primaryTypes) {
        G<Info> callGraph = doPrimaryTypesReturnGraph(primaryTypes);
        ComputeAnalysisOrder cao = new ComputeAnalysisOrder();
        return cao.go(callGraph);
    }

    public G<Info> doPrimaryTypesReturnGraph(Set<TypeInfo> primaryTypes) {
        return doPrimaryTypesReturnComputeCallGraph(primaryTypes, List.of(), DO_NOT_ACCEPT_EXTERNALS, false).graph();
    }

    public ComputeCallGraph doPrimaryTypesReturnComputeCallGraph(Set<TypeInfo> primaryTypes,
                                                                 Collection<ModuleInfo> moduleInfos,
                                                                 Predicate<TypeInfo> externalsToAccept,
                                                                 boolean parallel) {
        return doPrimaryTypesReturnComputeCallGraph(primaryTypes, moduleInfos, externalsToAccept, parallel,
                List.of(), null, null);
    }

    public ComputeCallGraph doPrimaryTypesReturnComputeCallGraph(Set<TypeInfo> primaryTypes,
                                                                 Collection<ModuleInfo> moduleInfos,
                                                                 Predicate<TypeInfo> externalsToAccept,
                                                                 boolean parallel,
                                                                 List<ByNameSink> byNameSinks,
                                                                 ParseResult parseResult) {
        return doPrimaryTypesReturnComputeCallGraph(primaryTypes, moduleInfos, externalsToAccept, parallel,
                byNameSinks, parseResult, null);
    }

    /**
     * @param byNameSinks where a string literal becomes a type ({@code Class.forName}, a resolver a refactoring
     *                    wrote). Empty — the default for every other caller — is OFF: nothing is recognised, no
     *                    row is produced, and no bit of the graph's by-name lane is ever set. See
     *                    {@link io.codelaser.maddi.modification.prepwork.callgraph.ByNameSink} for why the sinks
     *                    are declared rather than inferred.
     * @param parseResult resolves a binary name to a type; the feature stays off without one
     * @param callGraphContributions null, or the per-type call graph of an earlier prep, reused where it holds
     *                    ({@link ComputeCallGraph#go(CallGraphContributions)})
     */
    public ComputeCallGraph doPrimaryTypesReturnComputeCallGraph(Set<TypeInfo> primaryTypes,
                                                                 Collection<ModuleInfo> moduleInfos,
                                                                 Predicate<TypeInfo> externalsToAccept,
                                                                 boolean parallel,
                                                                 List<ByNameSink> byNameSinks,
                                                                 ParseResult parseResult,
                                                                 CallGraphContributions callGraphContributions) {
        if (callGraphContributions != null) {
            forgetReplaced(callGraphContributions.primaryTypes(), primaryTypes, parallel);
        }
        if (!options.testImplementationsCount()) forgetTestImplementations(primaryTypes, parallel);
        AtomicInteger count = new AtomicInteger();
        int total = primaryTypes.size();
        Stream<TypeInfo> stream = parallel ? primaryTypes.parallelStream() : primaryTypes.stream();
        stream.forEach(primaryType -> {
            assert primaryType.isPrimaryType();
            doType(primaryType);
            TIMED_LOGGER.info("Done {} of {} primary types", count, total);
            count.incrementAndGet();
        });
        typesCarried = skipped.size();
        typesPrepped = total - typesCarried;
        typesReprepped = 0;
        reprepWhereGetSetChanged(primaryTypes, parallel);
        MethodAnalyzer.releaseHeldTestImplementations(heldTestImplementations, implementationSets);
        implementationSets.order();
        implementationSets.dropEmptied();
        LOGGER.info("Prep: {} primary type(s) prepped, {} arrived prepped, {} of those prepped again", typesPrepped,
                typesCarried, typesReprepped);

        LOGGER.info("Start compute call graph");
        ComputeCallGraph ccg = new ComputeCallGraph(runtime, primaryTypes, moduleInfos, externalsToAccept)
                .withByNameSinks(byNameSinks, parseResult);
        G<Info> cg = ccg.go(callGraphContributions).graph();
        if (callGraphContributions != null) {
            LOGGER.info("Call graph: {} primary type(s) reused, {} walked, of which {} kept but stale",
                    callGraphContributions.reused(), callGraphContributions.computed(), callGraphContributions.stale());
        }
        if (!ccg.byNameReferences().isEmpty() || ccg.unresolvedSinkCalls() > 0
            || !ccg.byNameDanglings().isEmpty()) {
            // ⚠ the unresolved count is half the message: a recogniser that cannot say how much it missed is
            // indistinguishable from one that found everything, and the sink list can be silently dropped by a
            // regenerated configuration
            LOGGER.info("By-name references: {} resolved over {} sink(s); {} call(s) whose name could not be read",
                    ccg.byNameReferences().size(), byNameSinks.size(), ccg.unresolvedSinkCalls());
            if (!ccg.byNameDanglings().isEmpty()) {
                // read perfectly, resolves to nothing here. Most are healthy (a JDK class, another project);
                // a gate decides which are not, because only it knows which packages are the project's own.
                LOGGER.info("  {} literal(s) that read fine but name nothing in this parse",
                        ccg.byNameDanglings().size());
            }
            // ⭐ AND THE BREAKDOWN PER SINK, because the TOTAL cannot be reconciled against anything. The JDK
            // sinks are on by default, so a corpus's own `Class.forName` roots are summed together with the
            // bindings a toolkit verb wrote; "236 rows" is only checkable when the LazyBinding sinks can be
            // read off on their own. This is also the only place a sink that matched NOTHING becomes visible --
            // a silently-empty sink list and a sink list that is present but never fires look identical in the
            // total, and the second is what a renamed resolver produces.
            // (a plain map: ByNameSink is a record, so it has equals/hashCode, but it is not Comparable)
            Map<ByNameSink, Long> perSink = ccg.byNameReferences().stream()
                    .collect(Collectors.groupingBy(ByNameReference::sink, Collectors.counting()));
            for (ByNameSink sink : byNameSinks) {
                LOGGER.info("  by-name sink {}.{}/{} [{}]: {} row(s)", sink.typeFqn(), sink.methodName(),
                        sink.arity(), sink.kind(), perSink.getOrDefault(sink, 0L));
            }
        }
        LOGGER.info("Set recursive methods");
        ccg.setRecursiveMethods();
        LOGGER.info("Start compute part of construction, final field");
        ComputePartOfConstructionFinalField cp = new ComputePartOfConstructionFinalField(options.parallel || parallel);
        // PREPPED is exactly "doType ran over this type", i.e. "its method bodies were analyzed" — the precondition
        // the computation silently assumes. Types the graph merely REACHED (a caller prepping one primary type at a
        // time) and binary types accepted by externalsToAccept are left undecided instead; see go()'s javadoc.
        cp.go(cg, typeInfo -> typeInfo.analysis().haveAnalyzedValueFor(PREPPED));
        io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataCensus.log("after prep", primaryTypes);
        LOGGER.info("Done, returning ComputeCallGraph object");
        return ccg;
    }

    /*
     A type that arrived prepped (kept, or rewired with its prep data carried) holds data computed against its callees'
     getter/setter status at the time. Now that every type of this run has been prepped, a re-parsed callee has its
     current status; where one differs from what the type recorded, its carried data is dropped and it is prepped again
     (TestPrepAfterPartialReparse.testGetterStatusChange).
     */
    private void reprepWhereGetSetChanged(Set<TypeInfo> primaryTypes, boolean parallel) {
        // per method, once for all its callers; until a type is prepped again, which may change it
        Map<MethodInfo, String> statusNow = Collections.synchronizedMap(new IdentityHashMap<>());
        // the first answer for every type, on several threads: it stands until a type is prepped again
        Set<TypeInfo> hold = Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));
        Stream<TypeInfo> arrivedPrepped = primaryTypes.stream().filter(skipped::contains).toList().stream();
        (parallel ? arrivedPrepped.parallel() : arrivedPrepped)
                .filter(type -> getSetAssumptionsHold(type, statusNow)).forEach(hold::add);
        boolean anyReprepped = false;
        for (TypeInfo primaryType : primaryTypes) {
            if (!skipped.remove(primaryType)) continue;
            if (anyReprepped ? getSetAssumptionsHold(primaryType, statusNow) : hold.contains(primaryType)) continue;
            statusNow.clear();
            anyReprepped = true;
            LOGGER.debug("Re-prepping {}: a callee's getter/setter status changed", primaryType);
            clearCarriedPrep(primaryType);
            ++typesReprepped;
            doType(primaryType);
        }
        skipped.clear();
    }

    /*
     What a prep writes onto the methods that a type's own methods override (IMPLEMENTATIONS and its two variants) stays
     there when the type is replaced or removed: the overridden method is a kept type's, or a library's. A replacement
     only takes the place of a method of the same name. So the types of the previous run that are no longer in this one
     take their methods back first; the run adds those of every present type (TestPrepAfterRemoval).
     */
    private void forgetReplaced(Set<TypeInfo> previous, Set<TypeInfo> primaryTypes, boolean parallel) {
        Set<TypeInfo> present = Collections.newSetFromMap(new IdentityHashMap<>());
        present.addAll(primaryTypes);
        Stream<TypeInfo> replaced = List.copyOf(previous).stream().filter(type -> !present.contains(type));
        (parallel ? replaced.parallel() : replaced).forEach(type -> {
            forEachMethod(type, m -> MethodAnalyzer.unregisterImplementation(m, implementationSets));
            MethodReferenceImplementation.unregister(type, implementationSets);
        });
    }

    /*
     Without testImplementationsCount, a previous prep may have released a test implementation into the set of a main
     method that had no other, and main code may have one now. The test types that are still here take their methods back
     too, so that this run decides again (CodeLaser/maddi-mod#359). Nothing to do in a first prep: there are no sets.
     */
    private void forgetTestImplementations(Set<TypeInfo> primaryTypes, boolean parallel) {
        Stream<TypeInfo> stream = parallel ? primaryTypes.parallelStream() : primaryTypes.stream();
        stream.filter(type -> type.compilationUnit().sourceSet() != null && type.compilationUnit().sourceSet().test())
                .forEach(type -> forEachMethod(type,
                        m -> MethodAnalyzer.unregisterImplementation(m, implementationSets)));
    }

    private static boolean getSetAssumptionsHold(TypeInfo primaryType, Map<MethodInfo, String> statusNow) {
        GetSetAssumptions assumptions = primaryType.analysis().getOrNull(GET_SET_ASSUMPTIONS, GetSetAssumptions.class);
        if (assumptions == null) return true; // prepped before the assumptions were recorded
        if (assumptions.unresolved()) return false;
        for (Map.Entry<MethodInfo, String> e : assumptions.statusByCallee().entrySet()) {
            String now = statusNow.get(e.getKey());
            if (now == null) { // two threads may both compute it: the same answer
                now = ApplyGetSetTranslation.describe(ApplyGetSetTranslation.currentGetSet(e.getKey()));
                statusNow.put(e.getKey(), now);
            }
            if (!now.equals(e.getValue())) return false;
        }
        return true;
    }

    /**
     * Removes what prep wrote to {@code primaryType}: {@code VARIABLE_DATA}, the {@link #PREPPED} marker and the other
     * intrinsic properties that a rewire may carry. It covers the type, its nested types, its methods, parameters,
     * fields and field initializers, the statements of every body, and the anonymous, local and lambda types declared
     * in them (CodeLaser/maddi-mod#199).
     * <p>
     * For a caller that keeps the source types of a transform reachable after their rewire, for example to map
     * results back to the original code: a transform's rewire does not carry this data (see
     * {@code InfoMapView#carryIntrinsic}), so the prep of the rewired types computes it a second time. Release the
     * sources after {@code rewireAll()} and before that prep, and only one copy is ever alive. The marker leaves with
     * the data, so a released type is never "prepped" without it: a later prep over it prepares it again, as the
     * re-prep after a getter/setter change does. Copies a partial re-parse carried onto rewired types are separate
     * objects and stay intact.
     * <p>
     * Not thread-safe with respect to a prep or an analysis running over the same types.
     */
    public static void releasePrep(TypeInfo primaryType) {
        clearCarriedPrep(primaryType);
    }

    // what the carry brought: every intrinsic, carried property, on everything the type's prep writes to
    private static void clearCarriedPrep(TypeInfo primaryType) {
        primaryType.recursiveSubTypeStream().forEach(PrepAnalyzer::clearType);
    }

    private static void clearType(TypeInfo typeInfo) {
        typeInfo.analysis().removeIf(CARRIED_PREP);
        typeInfo.constructorAndMethodStream().forEach(mi -> {
            mi.analysis().removeIf(CARRIED_PREP);
            mi.parameters().forEach(pi -> pi.analysis().removeIf(CARRIED_PREP));
            if (mi.methodBody() != null) clearElements(mi.methodBody());
        });
        typeInfo.fields().forEach(fi -> {
            fi.analysis().removeIf(CARRIED_PREP);
            fi.analysisOfInitializer().removeIf(CARRIED_PREP);
            if (fi.initializer() != null) clearElements(fi.initializer());
        });
    }

    // every constructor and method of the type, its nested types, and the anonymous, lambda and local types
    // declared in their bodies and field initializers, recursively
    private static void forEachMethod(TypeInfo typeInfo, Consumer<MethodInfo> consumer) {
        typeInfo.recursiveSubTypeStream().forEach(type -> {
            type.constructorAndMethodStream().forEach(mi -> {
                consumer.accept(mi);
                if (mi.methodBody() != null) forEachMethodInBody(mi.methodBody(), consumer);
            });
            type.fields().forEach(fi -> {
                if (fi.initializer() != null) forEachMethodInBody(fi.initializer(), consumer);
            });
        });
    }

    private static void forEachMethodInBody(Element root,
                                            Consumer<MethodInfo> consumer) {
        root.visit(e -> {
            if (e instanceof ConstructorCall cc && cc.anonymousClass() != null) {
                forEachMethod(cc.anonymousClass(), consumer);
                return false;
            }
            if (e instanceof Lambda lambda) {
                forEachMethod(lambda.methodInfo().typeInfo(), consumer);
                return false;
            }
            if (e instanceof LocalTypeDeclaration ltd) {
                forEachMethod(ltd.typeInfo(), consumer);
                return false;
            }
            return true;
        });
    }

    private static void clearElements(Element root) {
        root.visit(e -> {
            if (e instanceof Statement
                || e instanceof InstanceOf) {
                e.analysis().removeIf(CARRIED_PREP);
            }
            if (e instanceof ConstructorCall cc && cc.anonymousClass() != null) {
                cc.anonymousClass().recursiveSubTypeStream().forEach(PrepAnalyzer::clearType);
            } else if (e instanceof Lambda lambda) {
                clearType(lambda.methodInfo().typeInfo());
            } else if (e instanceof LocalTypeDeclaration ltd) {
                ltd.typeInfo().recursiveSubTypeStream().forEach(PrepAnalyzer::clearType);
            }
            return true;
        });
    }

    public List<Info> doPrimaryType(TypeInfo typeInfo) {
        return doPrimaryTypes(Set.of(typeInfo));
    }

    void doType(TypeInfo typeInfo) {
        // Idempotency guard for the Tier-2 incremental reparse. A reparse re-runs make() over ALL primary types,
        // but the KEEP set (types from source sets that did not change) are the SAME objects carried unchanged from
        // the previous full prep — their methods already hold VariableData, so re-prepping them throws
        // "Trying to overwrite variableData" (statement/field-initializer level, which unlike the method-level set
        // at MethodAnalyzer:346 is not itself guarded).
        //
        // The marker must mean "this type was prepped", which is why PREPPED is set below, by doType itself.
        // This guard used to read PART_OF_CONSTRUCTION instead, which means something else:
        // ComputePartOfConstructionFinalField.go() groups EVERY MethodInfo vertex of the call graph by primary
        // type and stamps each one, so a type merely *reached* through the graph was marked processed without
        // ever being processed. Within one doPrimaryTypes() call that is invisible (all doType() run before the
        // graph is built), but a caller that preps one primary type at a time over a shared type universe — the
        // viewer's Processor, jfocus-standardize's intake — poisoned the next call's guard with the previous
        // call's stamping: the callee kept no VariableData while staying fully reachable, and the link computer
        // then tripped LinkComputerImpl$SourceMethodComputer.doStatement's `assert vd != null`. Order-dependent,
        // hence intermittent: prepping callees before callers happened to work. See TestPrepOnePrimaryTypeAtATime.
        //
        // A second, opposite defect went with it: go() never reaches a type with no method vertices at all, so
        // method-less types were never stamped and a KEEP carry re-prepped them — throwing on their field
        // initializers. Setting the marker here covers those too.
        // the library methods this type overrides, when a contract says they do not modify (CodeLaser/maddi-mod#178)
        InheritedModification.markOverriddenContracts(typeInfo);
        // the source interfaces' methods that its method references implement, on every run (CodeLaser/maddi-mod#282)
        MethodReferenceImplementation.register(typeInfo, implementationSets);
        if (typeInfo.analysis().haveAnalyzedValueFor(PREPPED)) {
            if (typeInfo.isPrimaryType()) skipped.add(typeInfo);
            // kept, or rewired with its prep data carried: only the side effect on other types is repeated, for
            // every method doMethod would have registered, the anonymous, lambda and local types' included
            forEachMethod(typeInfo, m -> MethodAnalyzer.registerImplementation(m, heldTestImplementations(),
                    implementationSets));
            return;
        }
        boolean collecting = methodAnalyzer.startGetSetAssumptions();
        try {
            List<MethodInfo> gettersAndSetters = new LinkedList<>();
            List<MethodInfo> otherConstructorsAndMethods = new LinkedList<>();

            doType(typeInfo, gettersAndSetters, otherConstructorsAndMethods);

        /* now do the methods: first getters and setters, then the others
           why? because we must create variables in VariableData for each call to a getter
           therefore, all getters need to be known before they are being used.

           this is the simplest form of analysis order required here.
           the "linked variables" analyzer requires a more complicated one, computed in the statements below.
        */

            gettersAndSetters.forEach(this::doMethodIsolated);
            otherConstructorsAndMethods.forEach(this::doMethodIsolated);
            ++typesProcessed;
        } catch (RuntimeException | AssertionError | StackOverflowError t) {
            if (options.faultTolerant) {
                // backstop for failures in the type-level work (get/set classification, field initializers,
                // hidden content); individual methods are already isolated in doMethodIsolated. Record the
                // type and let the remaining primary types proceed instead of aborting the whole run.
                LOGGER.error("Caught exception in prep analyzer, isolating type {} (processed {} so far)",
                        typeInfo, typesProcessed, t);
                // degradation marker (task #36): the whole type's methods lack prep data; per-call
                // consumers (VL2O) must treat them pessimistically
                typeInfo.recursiveSubTypeStream()
                        .flatMap(TypeInfo::constructorAndMethodStream)
                        .forEach(mi -> {
                    mi.analysis().getOrCreate(
                            PropertyImpl.DEGRADED_ANALYSIS_METHOD,
                            () -> ValueImpl.BoolImpl.TRUE);
                        });
                exceptions.add(new AnalyzerException(typeInfo, t));
            } else {
                LOGGER.error("Caught exception in prep analyzer. Processed {}, failing on type {}", typesProcessed, typeInfo);
                throw t;
            }
        } finally {
            // in finally, not at the end of the try: a fault-tolerant run leaves the type half-prepped, and
            // re-prepping that is what throws "Trying to overwrite variableData". Marking it keeps a later pass
            // off it, exactly as the old PART_OF_CONSTRUCTION marker did (go() stamps regardless of failures).
            // Guarded because set() throws on a second write, and doType is re-entrant via MethodAnalyzer
            // (lambdas, local classes).
            if (!typeInfo.analysis().haveAnalyzedValueFor(PREPPED)) {
                typeInfo.analysis().set(PREPPED, ValueImpl.BoolImpl.TRUE);
            }
            if (collecting) {
                Map<MethodInfo, String> assumptions = methodAnalyzer.endGetSetAssumptions();
                if (!typeInfo.analysis().haveAnalyzedValueFor(GET_SET_ASSUMPTIONS)) {
                    typeInfo.analysis().set(GET_SET_ASSUMPTIONS,
                            new GetSetAssumptions(Map.copyOf(assumptions), false));
                }
            }
        }
    }

    // in fault-tolerant mode, isolate a single method: record its failure and carry on with the next method
    private void doMethodIsolated(MethodInfo methodInfo) {
        if (options.faultTolerant) {
            try {
                doMethod(methodInfo);
            } catch (RuntimeException | AssertionError | StackOverflowError t) {
                LOGGER.error("Caught exception in prep analyzer, isolating method {}", methodInfo, t);
                exceptions.add(new AnalyzerException(methodInfo, t));
            }
        } else {
            doMethod(methodInfo);
        }
    }

    /** Failures collected during a fault-tolerant run (empty otherwise); see {@link Options#faultTolerant()}. */
    public List<AnalyzerException> exceptions() {
        synchronized (exceptions) {
            return List.copyOf(exceptions);
        }
    }

    private void doType(TypeInfo typeInfo, List<MethodInfo> gettersAndSetters, List<MethodInfo> otherConstructorsAndMethods) {
        LOGGER.debug("Do type {}", typeInfo);

        // recurse
        typeInfo.subTypes().forEach(this::doType);
        typeInfo.constructorAndMethodStream().forEach(mi -> {
            boolean isGetSet = !mi.isConstructor() && GetSetHelper.doGetSetAnalysis(mi, mi.methodBody());
            if (isGetSet) {
                gettersAndSetters.add(mi);
            } else {
                otherConstructorsAndMethods.add(mi);
            }
        });
        typeInfo.fields().forEach(methodAnalyzer::doInitializerExpression);
    }
}
