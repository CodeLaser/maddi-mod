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

import static io.codelaser.maddi.modification.prepwork.StatementIndex.*;

import java.util.*;

import io.codelaser.maddi.cst.api.variable.LocalVariable;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.codelaser.maddi.cst.api.analysis.Codec;
import io.codelaser.maddi.cst.api.analysis.Property;
import io.codelaser.maddi.cst.api.analysis.PropertyValueMap;
import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.element.Element;
import io.codelaser.maddi.cst.api.element.RecordPattern;
import io.codelaser.maddi.cst.api.expression.*;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.InfoMapView;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.statement.*;
import io.codelaser.maddi.cst.api.variable.*;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.common.getset.ApplyGetSetTranslation;
import io.codelaser.maddi.modification.prepwork.escape.ComputeAlwaysEscapes;
import io.codelaser.maddi.modification.prepwork.variable.*;
import io.codelaser.maddi.modification.prepwork.variable.impl.*;

/*
do all the analysis of this phase

 */
public class MethodAnalyzer {
    private static final Logger LOGGER = LoggerFactory.getLogger(MethodAnalyzer.class);

    /*
    we cannot store the VariableInfo object, because it is not known at the moment of construction (which is
    before the eval VIs are created)
     */
    public record VariableInfoMap(Set<String> variableNames, VariableData variableData) implements Value {
        public boolean contains(String fqn) {
            return variableNames.contains(fqn);
        }

        @Override
        public Codec.EncodedValue encode(Codec codec, Codec.Context context) {
            throw new UnsupportedOperationException();
        }

        // wraps a VariableData: rewired with it (VariableDataImpl.rewire)
        @Override
        public Value rewire(InfoMapView infoMap) {
            return variableData == null ? this
                    : new VariableInfoMap(variableNames, (VariableData) variableData.rewire(infoMap));
        }

        @Override
        public boolean isDefault() {
            // EMPTY_VARIABLE_INFO_MAP has no VariableData
            return (variableData == null || variableData.isDefault()) && variableNames.isEmpty();
        }

        public VariableData get(String fqn) {
            return variableNames.contains(fqn) ? variableData : null;
        }

        public boolean isEmpty() {
            return variableNames.isEmpty();
        }

        public String sortedByFqn() {
            return variableNames.stream().sorted().collect(Collectors.joining(", "));
        }

        // sorted: the set's own order is salted per JVM, and the rewire driver's oracle compares two JVM-local worlds
        @Override
        public String toString() {
            return "VariableInfoMap[" + sortedByFqn() + "; " + variableData + "]";
        }
    }

    public static final VariableInfoMap EMPTY_VARIABLE_INFO_MAP = new VariableInfoMap(Set.of(), null);
    // INTRINSIC: prepwork rebuilds the enclosing-method local-variable map from the body on every run.
    public static final Property VARIABLES_OF_ENCLOSING_METHOD = new PropertyImpl("localVariablesOfEnclosingMethod",
            EMPTY_VARIABLE_INFO_MAP, Property.AnalysisTier.INTRINSIC, true);

    private final Runtime runtime;
    private final PrepAnalyzer prepAnalyzer;
    private final ApplyGetSetTranslation applyGetSetTranslation;
    private static final boolean PARAM_LOCAL_AT_FIRST = System.getenv("PARAMLOCALATFIRST") != null;

    public MethodAnalyzer(Runtime runtime, PrepAnalyzer prepAnalyzer) {
        this.runtime = runtime;
        this.prepAnalyzer = prepAnalyzer;
        this.applyGetSetTranslation = new ApplyGetSetTranslation(runtime, this::observeGetSet);
    }

    /*
    The getter/setter status of every SOURCE callee this prep read while translating a body: the one cross-type input
    of a type's own prep. Collected per primary type (PrepAnalyzer.doType opens and closes the collection, on the
    thread that preps the type; the nested doType of a lambda or local class adds to its primary type's) and kept on
    the type as GET_SET_ASSUMPTIONS, so a rewired type that carried its prep data can check it still holds.
     */
    private final ThreadLocal<Map<MethodInfo, String>> getSetAssumptions = new ThreadLocal<>();

    // the locations of each method's ref locals (ByReference.RefLocals), computed once per body
    private final Map<MethodInfo, ByReference.RefLocals> refLocals = new java.util.concurrent.ConcurrentHashMap<>();

    private ByReference.RefLocals refLocals(MethodInfo methodInfo) {
        return refLocals.computeIfAbsent(methodInfo, m -> ByReference.RefLocals.of(m.methodBody()));
    }

    private void observeGetSet(MethodInfo callee, Value.FieldValue getSet) {
        Map<MethodInfo, String> map = getSetAssumptions.get();
        if (map != null && callee.typeInfo().compilationUnit() != null
            && !callee.typeInfo().compilationUnit().externalLibrary()) {
            map.put(callee, ApplyGetSetTranslation.describe(getSet));
        }
    }

    /** Start collecting for a primary type; false when a collection is already open (a nested doType). */
    boolean startGetSetAssumptions() {
        if (getSetAssumptions.get() != null) return false;
        getSetAssumptions.set(new HashMap<>());
        return true;
    }

    Map<MethodInfo, String> endGetSetAssumptions() {
        Map<MethodInfo, String> map = getSetAssumptions.get();
        getSetAssumptions.remove();
        return Objects.requireNonNullElse(map, Map.of());
    }

    /*
     #9: the reassigned parameters of the method being prepared (ParameterLocals). Per method, in its InternalVariables:
     one MethodAnalyzer serves all the threads of a parallel prep.
     */
    private static class BodyParameterLocals {
        static final BodyParameterLocals NONE = new BodyParameterLocals(Map.of(), null);

        final Map<ParameterInfo, LocalVariable> locals;
        final io.codelaser.maddi.cst.api.translate.TranslationMap translation;
        boolean placed; // the first evaluation of the body knows them; never set on NONE, which threads share

        BodyParameterLocals(Map<ParameterInfo, LocalVariable> locals,
                            io.codelaser.maddi.cst.api.translate.TranslationMap translation) {
            this.locals = locals;
            this.translation = translation;
        }
    }

    private static class InternalVariables {
        final InternalVariables parent;
        final BodyParameterLocals parameterLocals;

        // variables that are copied
        final ReturnVariable rv;
        final Stack<Statement> loopSwitchStack;
        final Map<String, String> labelToStatementIndex;
        final Map<String, Integer> breakCountsInLoop;
        final VariableInfoMap closure;

        // variables that are searched via parent
        LocalVariable breakVariable;
        final Map<String, String> limitedScopeOfPatternVariables = new HashMap<>();

        InternalVariables() {
            this(null, EMPTY_VARIABLE_INFO_MAP, BodyParameterLocals.NONE);
        }

        InternalVariables(ReturnVariable rv, VariableInfoMap closure, BodyParameterLocals parameterLocals) {
            this.parameterLocals = parameterLocals;
            this.rv = rv;
            this.parent = null;
            loopSwitchStack = new Stack<>();
            labelToStatementIndex = new HashMap<>();
            breakCountsInLoop = new HashMap<>();
            this.closure = closure;
        }

        InternalVariables(InternalVariables parent) {
            this.parent = parent;
            this.parameterLocals = parent.parameterLocals;
            this.rv = parent.rv;
            this.loopSwitchStack = parent.loopSwitchStack;
            this.labelToStatementIndex = parent.labelToStatementIndex;
            this.breakCountsInLoop = parent.breakCountsInLoop;
            this.closure = parent.closure;
        }

        public boolean acceptLimitedScope(VariableData variableData, Variable variable, String indexOfDefinition, String index) {
            String i = limitedScopeOfPatternVariablesGet(variableData, variable, indexOfDefinition);
            if (i != null) {
                return Util.inScopeOf(i, index);
            }
            // go up, maybe it was defined higher up
            if (parent != null) {
                return parent.acceptLimitedScope(variableData, variable, indexOfDefinition, index);
            }
            return true;
        }

        /*
        Is 'variable' in scope at 'index'? The default scope is based on the index of definition. A pattern
        variable additionally carries a flow-scope (limitedScopeOfPatternVariables):
         - a 'beyond' scope (ending in END '~') comes from a negative-instanceof guard
           'if(!(x instanceof Y y)) return;' and *extends* past the statement of definition (y is visible in the
           rest of the block), so it is authoritative;
         - any other limited scope only further *restricts* the default (e.g. a positive pattern limited to the
           then-block), so it is AND-ed with the default, exactly as before.
        */
        public boolean inScope(VariableData variableData, Variable variable, String indexOfDefinition, String index) {
            String limited = limitedScopeOfPatternVariablesGet(variableData, variable, indexOfDefinition);
            if (limited != null) {
                boolean extendsBeyond = !limited.isEmpty() && limited.charAt(limited.length() - 1) == END;
                if (extendsBeyond) {
                    return Util.inScopeOf(limited, index);
                }
                return Util.inScopeOf(indexOfDefinition, index) && Util.inScopeOf(limited, index);
            }
            if (parent != null) {
                return parent.inScope(variableData, variable, indexOfDefinition, index);
            }
            return Util.inScopeOf(indexOfDefinition, index);
        }

        List<Variable> currentVariables() {
            if (breakVariable != null) return List.of(rv, breakVariable);
            if (parent == null) return List.of(rv);
            return parent.currentVariables();
        }

        void handleStatement(String index, Statement statement) {
            if (statement.label() != null) {
                labelToStatementIndex.put(statement.label(), index);
            }
            // ⛔ THE NEW-STYLE SWITCH BELONGS ON THIS STACK TOO. The stack models "what an unlabeled break can
            // target", and an ARROW-FORM SWITCH STATEMENT is such a target: `break;` inside `case X -> { ... }`
            // is legal Java and exits the switch (it is only a switch EXPRESSION that forbids break). Leaving it
            // off made the peek below throw EmptyStackException on the first such break with no enclosing loop.
            // Measured on pulsar 5.0.0-M1, 2026-08-12: PersistentTopic.close(boolean,boolean) statement 15.0.1
            // (PersistentTopic.java:1864) is exactly that shape, and it killed the whole prep analysis --
            // 2,591 primary types in before it threw.
            // ⚠ It also makes breakTargetsNearestOldStyleSwitch() STRICTER, which is the point: an unlabeled
            // break inside a new-style switch nested in an old-style one targets the INNER switch, and was
            // previously attributed to the outer switch's break variable.
            if (statement instanceof SwitchStatementOldStyle || statement instanceof SwitchStatementNewStyle
                || statement instanceof LoopStatement) {
                loopSwitchStack.push(statement);
            } else if (statement instanceof BreakStatement bs) {
                // the break's TARGET is goToLabel(), not label() (which is the statement's own label, almost
                // always null on a break); an unlabeled break targets the innermost loop/switch
                String loopIndex;
                if (bs.goToLabel() == null) {
                    loopIndex = loopSwitchStack.peek().source().index();
                } else {
                    loopIndex = labelToStatementIndex.get(bs.goToLabel());
                }
                breakCountsInLoop.merge(loopIndex, 1, Integer::sum);
            } else if (statement instanceof ContinueStatement cs && cs.goToLabel() != null) {
                // a labeled 'continue L' abruptly completes every loop nested inside L (and enclosing this
                // statement): like a break, those inner loops then have an abrupt exit, so the infinite-loop
                // "never exits / always definitely executes the body" merge (noBreakStatementsInside) must not
                // apply to them. The target loop L itself is continued, not exited. An unlabeled continue only
                // continues the innermost loop, so it is not an abrupt exit and needs no adjustment.
                String targetIndex = labelToStatementIndex.get(cs.goToLabel());
                for (int i = loopSwitchStack.size() - 1; i >= 0; i--) {
                    Statement s = loopSwitchStack.get(i);
                    String si = s.source().index();
                    if (si.equals(targetIndex)) break;
                    if (s instanceof LoopStatement) {
                        breakCountsInLoop.merge(si, 1, Integer::sum);
                    }
                }
            }
        }

        void endHandleStatement(Statement statement) {
            // ⚠ MUST MIRROR handleStatement EXACTLY, or the stack drifts and every later break resolves against
            // the wrong target -- a silent wrong answer rather than an exception.
            if (statement instanceof SwitchStatementOldStyle || statement instanceof SwitchStatementNewStyle
                || statement instanceof LoopStatement) {
                loopSwitchStack.pop();
            }
        }

        public String limitedScopeOfPatternVariablesGet(VariableData variableData, Variable v, String indexOfDefinition) {
            String scope = limitedScopeOfPatternVariables.get(indexOfDefinition + "-" + v.simpleName());
            if (scope != null) return scope;
            if (v instanceof FieldReference fr && fr.scopeVariable() != null) {
                String indexOfDefinitionScope = variableData.indexOfDefinitionOrNull(fr.scopeVariable());
                return indexOfDefinitionScope == null ? null
                        : limitedScopeOfPatternVariablesGet(variableData, fr.scopeVariable(), indexOfDefinitionScope);
            }
            if (v instanceof DependentVariable dv) {
                String indexOfDefinitionAv = dv.arrayVariable() == null ? null
                        : variableData.indexOfDefinitionOrNull(dv.arrayVariable());
                String s1 = indexOfDefinitionAv == null ? null
                        : limitedScopeOfPatternVariablesGet(variableData, dv.arrayVariable(), indexOfDefinitionAv);
                String indexOfDefinitionIv = dv.indexVariable() == null ? null
                        : variableData.indexOfDefinitionOrNull(dv.indexVariable());
                String s2 = dv.indexVariable() == null ? null
                        : limitedScopeOfPatternVariablesGet(variableData, dv.indexVariable(), indexOfDefinitionIv);
                if (s2 == null) return s1;
                if (s1 == null) return s2;
                String t1 = Util.stripStage(s1);
                String t2 = Util.stripStage(s2);
                if (t1.contains(t2)) return t2;// the most restrictive
                if (t2.contains(t1)) return t1;
                throw new UnsupportedOperationException("disjoint, is this possible?");
            }
            return null;
        }

        public void limitedScopeOfPatternVariablesPut(Variable v, String indexOfDefinition, String limitedScope) {
            limitedScopeOfPatternVariables.put(indexOfDefinition + "-" + v.simpleName(), limitedScope);
        }

        void setBreakVariable(LocalVariable bv) {
            breakVariable = bv;
        }

        LocalVariable bv() {
            if (breakVariable != null) return breakVariable;
            if (parent == null) return null;
            return parent.bv();
        }

        /*
        The break variable of an old-style switch (the one returned by bv()) models "control breaks out of THIS
        switch into its continuation". It may therefore only be assigned by a 'break' that actually targets that
        switch. An unlabeled 'break' nested inside a loop targets the loop, and a labeled 'break' typically targets
        an outer loop (or an outer switch); none of these exits the nearest old-style switch, so attributing them
        to its break variable is wrong. We resolve the break's target from the shared loop/switch stack (top = the
        target of an unlabeled break) and the label map, and check it is the nearest enclosing old-style switch.
         */
        boolean breakTargetsNearestOldStyleSwitch(BreakStatement bs) {
            SwitchStatementOldStyle nearest = null;
            for (int i = loopSwitchStack.size() - 1; i >= 0; i--) {
                if (loopSwitchStack.get(i) instanceof SwitchStatementOldStyle oss) {
                    nearest = oss;
                    break;
                }
            }
            if (nearest == null) return false;
            // the break's TARGET is goToLabel(), not label() (which is the statement's own label)
            String targetIndex;
            if (bs.goToLabel() == null) {
                if (loopSwitchStack.isEmpty()) return false;
                targetIndex = loopSwitchStack.peek().source().index();
            } else {
                targetIndex = labelToStatementIndex.get(bs.goToLabel());
            }
            return nearest.source().index().equals(targetIndex);
        }
    }

    private record ReadWriteData(VariableData previous,
                                 Map<Variable, String> seenFirstTime,
                                 Map<Variable, String> accessorSeenFirstTime,
                                 Map<Variable, List<String>> read,
                                 Map<Variable, List<String>> assigned,
                                 Map<Variable, String> restrictToScope) {
        public Assignments assignmentIds(Variable v, VariableInfo previous) {
            Assignments prev;
            if (previous == null) {
                assert !(v instanceof LocalVariable);
                prev = new Assignments(BEFORE_METHOD);
            } else {
                prev = previous.assignments();
            }
            List<String> assignIds = assigned.get(v);
            if (assignIds != null) {
                return Assignments.newAssignment(assignIds, prev);
            }
            return prev;
        }

        public Reads isRead(Variable v, VariableInfo previous) {
            List<String> i = read.get(v);
            if (i == null) {
                return previous == null ? Reads.NOT_YET_READ : previous.reads();
            }
            return previous == null ? new Reads(i) : previous.reads().with(i);
        }
    }

    public void doMethod(MethodInfo methodInfo) {
        doMethod(methodInfo, methodInfo.methodBody());
    }

    public void doMethod(MethodInfo methodInfo, Block methodBody) {
        LOGGER.debug("Prep: do method {} @line {}", methodInfo,
                methodInfo.source() == null ? "?" : methodInfo.source().compact2());
        // even if the method does not return a value, we'll compute "assignments" to the return variable,
        // in order to know when the method exits (we'll track 'throw' and 'return' statements)
        ReturnVariable rv = new ReturnVariableImpl(methodInfo);
        // start analysis, and copy results of last statement into method
        VariableInfoMap closure = methodInfo.typeInfo().analysis()
                .getOrDefault(VARIABLES_OF_ENCLOSING_METHOD, EMPTY_VARIABLE_INFO_MAP);
        Map<ParameterInfo, LocalVariable> parameterLocals = ParameterLocals.locals(runtime, methodInfo);
        InternalVariables iv = new InternalVariables(rv, closure, parameterLocals.isEmpty() ? BodyParameterLocals.NONE
                : new BodyParameterLocals(parameterLocals, ParameterLocals.translation(runtime, methodInfo)));
        try {
            VariableData lastOfMainBlock = doBlock(methodInfo, methodBody, null, iv);
            if (lastOfMainBlock != null) {
                assert !(lastOfMainBlock instanceof VariableDataImpl.Builder);
                if (!methodInfo.analysis().haveAnalyzedValueFor(VariableDataImpl.VARIABLE_DATA)) {
                    methodInfo.analysis().set(VariableDataImpl.VARIABLE_DATA, lastOfMainBlock);
                }
            } // else: empty

            // always escapes
            ComputeAlwaysEscapes.go(methodBody);
        } catch (Throwable t) {
            LOGGER.error("Caught exception in method {}", methodInfo);
            throw t;
        }
        registerImplementation(methodInfo, prepAnalyzer.heldTestImplementations(), prepAnalyzer.implementationSets());
    }

    /**
     * Enter a concrete method into the IMPLEMENTATIONS of the methods it overrides. A side effect on OTHER types,
     * so it is not part of what a rewired type carries: {@code PrepAnalyzer.doType} repeats it for a type it skips,
     * which re-points an upstream method's set at the rewired copy ({@code SetOfMethodInfo.add} replaces an equal
     * entry) and changes nothing for a kept type.
     */
    static void registerImplementation(MethodInfo methodInfo,
                                       Map<MethodInfo, Set<MethodInfo>> heldTestImplementations,
                                       ImplementationSets implementationSets) {
        if (!methodInfo.isAbstract()) {
            // PrepAnalyzer.Options.testImplementationsCount false (heldTestImplementations not null): a test
            // implementation of a main method is held back; PrepAnalyzer releases it into the main method's set
            // only when no main implementation entered it (Bart 2026-12-14)
            boolean testImplementation = heldTestImplementations != null && inTestSources(methodInfo);
            // a concrete method of the sources collects its overrides too, the bodies a call through it may
            // dispatch to (CodeLaser/maddi-mod#84); only an abstract method or a placeholder takes their union
            // (Util.unionOverImplementations), so a reader that folds checks that first
            overridden(methodInfo).stream()
                    .filter(override -> override.isAbstract() || Util.isThrowOnlyPlaceholder(override)
                                        || !override.typeInfo().compilationUnit().externalLibrary())
                    .forEach(override -> {
                        if (testImplementation && !inTestSources(override)) {
                            heldTestImplementations.computeIfAbsent(override,
                                    k -> java.util.concurrent.ConcurrentHashMap.newKeySet()).add(methodInfo);
                        } else {
                            addImplementation(override, methodInfo, implementationSets);
                        }
                    });
        }
    }

    /** Undoes {@link #registerImplementation}, for a method of a type that was replaced or removed. */
    static void unregisterImplementation(MethodInfo methodInfo, ImplementationSets implementationSets) {
        if (methodInfo.isAbstract()) return;
        for (MethodInfo override : overridden(methodInfo)) {
            implementationSets.remove(override, PropertyImpl.IMPLEMENTATIONS, methodInfo);
            implementationSets.remove(override, PropertyImpl.EXTERNAL_IMPLEMENTATIONS, methodInfo);
        }
    }

    private static final boolean NO_LAMBDA_IMPLEMENTATION = System.getenv("NOLAMBDAIMPLEMENTATION") != null;

    /*
     CodeLaser/maddi-mod#282: the CST gives a lambda's method no overrides (MethodUses.Kind.IMPLEMENTATION), so a source
     functional interface implemented only by lambdas had no implementation at all: non-modifying in a closed world
     whatever the lambdas do, modifying in an open world whatever they do. The lambda's method implements the single
     abstract method of the one interface its anonymous type implements, when that interface is in the sources. Gate
     NOLAMBDAIMPLEMENTATION.
     */
    static java.util.Collection<MethodInfo> overridden(MethodInfo methodInfo) {
        java.util.Set<MethodInfo> overrides = methodInfo.overrides();
        if (!overrides.isEmpty() || NO_LAMBDA_IMPLEMENTATION) return overrides;
        MethodInfo sam = lambdaImplements(methodInfo);
        return sam == null ? overrides : List.of(sam);
    }

    /** The single abstract method a lambda's method implements, or null when this is not a lambda's method. */
    static MethodInfo lambdaImplements(MethodInfo methodInfo) {
        TypeInfo type = methodInfo.typeInfo();
        if (!type.isAnonymous() || methodInfo.isConstructor() || type.interfacesImplemented().size() != 1) return null;
        TypeInfo functional = type.interfacesImplemented().getFirst().typeInfo();
        MethodInfo sam = functional == null ? null : functional.singleAbstractMethod();
        // a library's interface (Function, Runnable) keeps its contract; its EXTERNAL_IMPLEMENTATIONS stay the classes'
        if (sam == null || sam == methodInfo || sam.typeInfo().compilationUnit().externalLibrary()
            || !sam.name().equals(methodInfo.name())
            || sam.parameters().size() != methodInfo.parameters().size()) return null;
        return sam;
    }

    /**
     * The other half of {@link #registerImplementation}: once every type is prepped, a main method whose set
     * stayed empty takes the test implementations that were held back, so that it is not left without any.
     */
    static void releaseHeldTestImplementations(Map<MethodInfo, Set<MethodInfo>> heldTestImplementations,
                                               ImplementationSets implementationSets) {
        heldTestImplementations.forEach((override, implementations) -> {
            boolean external = override.typeInfo().compilationUnit().externalLibrary();
            Value.SetOfMethodInfo set = override.analysis().getOrDefault(
                    external ? PropertyImpl.EXTERNAL_IMPLEMENTATIONS : PropertyImpl.IMPLEMENTATIONS,
                    ValueImpl.SetOfMethodInfoImpl.EMPTY);
            if (set.isEmpty()) {
                implementations.forEach(i -> addImplementation(override, i, implementationSets));
            }
        });
        heldTestImplementations.clear();
    }

    private static boolean inTestSources(MethodInfo methodInfo) {
        var sourceSet = methodInfo.typeInfo().compilationUnit().sourceSet();
        return sourceSet != null && sourceSet.test();
    }

    private static void addImplementation(MethodInfo override, MethodInfo implementation,
                                          ImplementationSets implementationSets) {
        // source abstracts collect their implementations for the abstract batches; EXTERNAL abstracts
        // (Comparable.compareTo, Object.equals) collect them under a separate key -- the dispatch closure
        // the eventual analyzer consults when a jar contract claims non-modifying but the codebase's own
        // overrides honestly modify pre-mark. The batches never see the external key, so nothing is ever
        // written onto jar methods.
        boolean external = override.typeInfo().compilationUnit().externalLibrary();
        implementationSets.add(override,
                external ? PropertyImpl.EXTERNAL_IMPLEMENTATIONS : PropertyImpl.IMPLEMENTATIONS, implementation);
    }

    private Map<String, VariableData> doBlocks(MethodInfo methodInfo,
                                               Statement parentStatement,
                                               VariableData vdOfParent,
                                               InternalVariables iv) {
        Stream<Block> blockStream;
        // variables created in catch clauses and record patterns are represented as LVCs
        if (parentStatement instanceof TryStatement ts && !NO_TRY_BLOCK_VARIABLES) {
            return doTryBlocks(methodInfo, ts, vdOfParent, iv);
        } else if (parentStatement instanceof TryStatement ts) {
            blockStream = tryStatementBlockStream(ts);
        } else if (parentStatement instanceof FixedStatement fs) {
            // C#'s fixed (T* p = &a[0]) body (maddi#239): its declaration starts the body, as a try's resources do
            Block.Builder bb = runtime.newBlockBuilder();
            bb.addStatement(fs.declaration());
            bb.addStatements(fs.block().statements());
            blockStream = Stream.of(bb.build());
        } else if (parentStatement instanceof SwitchStatementNewStyle ns) {
            blockStream = newStyleSwitchStatementBlockStream(ns);
        } else {
            blockStream = parentStatement.subBlockStream();
        }
        // in SOURCE order (CodeLaser/maddi-mod#4): addMerge walks this map and enters the variables first met in a
        // sub-block into the statement's VariableData in that order. A java.util immutable map iterates in a
        // per-JVM salted order (ImmutableCollections.SALT), which made that order, and every consumer's, differ
        // from run to run while staying stable within one
        return blockStream
                .filter(b -> !b.isEmpty())
                .collect(Collectors.toMap(
                        block -> block.statements().getFirst().source().index(),
                        block -> doBlock(methodInfo, block, vdOfParent, iv),
                        (a, b) -> {
                            throw new IllegalStateException("two sub-blocks start at the same index");
                        },
                        LinkedHashMap::new));
    }

    /*
     A catch or finally block is not an alternative to the try block, as an else is to its if: it runs after part or
     all of it. It starts from the try statement's variables, and also knows the variables first met in the try block
     (a catch: the exception may come from any of its statements) and, for the finally block, in the catch blocks,
     each as the block it was met in left it. Without them, 'try { box.list = p; } finally { box.list.clear(); }'
     left p unknown at the clear(), and the link engine, which visits a statement's variables, never marked it.
     A local declared in those blocks is out of scope. Gate NOTRYBLOCKVARIABLES: every block starts from the try
     statement's variables only.
     */
    static final boolean NO_TRY_BLOCK_VARIABLES = System.getenv("NOTRYBLOCKVARIABLES") != null;

    private Map<String, VariableData> doTryBlocks(MethodInfo methodInfo,
                                                  TryStatement ts,
                                                  VariableData vdOfParent,
                                                  InternalVariables iv) {
        List<Block> blocks = tryStatementBlockStream(ts).toList();
        int catchCount = ts.catchClauses().size();
        Map<String, VariableData> result = new LinkedHashMap<>();
        VariableData endOfMain = null;
        List<VariableData> endOfCatches = new ArrayList<>();
        for (int i = 0; i < blocks.size(); i++) {
            Block block = blocks.get(i);
            if (block.isEmpty()) continue;
            VariableData start;
            if (i == 0) {
                start = vdOfParent;
            } else if (i <= catchCount) {
                start = withVariablesOf(vdOfParent, endOfMain == null ? List.of() : List.of(endOfMain));
            } else {
                List<VariableData> ends = new ArrayList<>();
                if (endOfMain != null) ends.add(endOfMain);
                ends.addAll(endOfCatches);
                start = withVariablesOf(vdOfParent, ends);
            }
            VariableData end = doBlock(methodInfo, block, start, iv);
            if (i == 0) endOfMain = end;
            else if (i <= catchCount) endOfCatches.add(end);
            String key = block.statements().getFirst().source().index();
            if (result.put(key, end) != null) throw new IllegalStateException("two sub-blocks start at the same index");
        }
        return result;
    }

    // the start data, with the variables the 'ends' know and it does not, as each end left them (the first end
    // that knows a variable wins); a local not known at the start, or a variable scoped by one, is left out
    private static VariableData withVariablesOf(VariableData start, List<VariableData> ends) {
        if (ends.isEmpty()) return start;
        VariableDataImpl.Builder b = new VariableDataImpl.Builder();
        start.variableInfoContainerStream().forEach(vic -> b.put(vic.variable(), vic));
        for (VariableData end : ends) {
            end.variableInfoContainerStream().forEach(vic -> {
                Variable v = vic.variable();
                if (b.isKnown(v.fullyQualifiedName())) return;
                if (Util.variableAndScopes(v).anyMatch(sv -> sv instanceof LocalVariable
                                                              && !start.isKnown(sv.fullyQualifiedName()))) {
                    return;
                }
                b.put(v, VariableInfoContainerImpl.withInitial(v, vic.variableNature(),
                        (VariableInfoImpl) vic.best(), null, false));
            });
        }
        return b;
    }

    private Stream<Block> newStyleSwitchStatementBlockStream(SwitchStatementNewStyle ns) {
        return ns.entries().stream().map(se -> {
            Block block = se.statementAsBlock();
            if (se.patternVariable() == null || block.isEmpty()) {
                return block;
            }
            Block.Builder bb = runtime.newBlockBuilder();
            se.patternVariable().variableStreamDescend().forEach(v -> {
                LocalVariable lv = (LocalVariable) v;
                if (!lv.isUnnamed()) {
                    // the index of the synthetic statement must be the index of the first statement in the block,
                    // for the merge to work later on
                    LocalVariableCreation lvc = runtime.newLocalVariableCreationBuilder()
                            .setSource(block.statements().getFirst().source())
                            .setLocalVariable(lv.withAssignmentExpression(runtime.newEmptyExpression())).build();
                    bb.addStatement(lvc);
                }
            });
            bb.addStatements(block.statements());
            return bb.build();
        });
    }

    private Stream<Block> tryStatementBlockStream(TryStatement ts) {
        Stream<Block> main;
        if (ts.resources().isEmpty()) {
            main = Stream.of(ts.block());
        } else {
            Block.Builder bb = runtime.newBlockBuilder();
            bb.addStatements(ts.resources());
            bb.addStatements(ts.block().statements());
            main = Stream.of(bb.build());
        }
        Stream<Block> catchStream = ts.catchClauses().stream().map(cc -> {
            if (cc.catchVariable().isUnnamed() || cc.block().isEmpty()) return cc.block();
            Block.Builder bb = runtime.newBlockBuilder();
            LocalVariableCreation lvc = runtime.newLocalVariableCreationBuilder()
                    .setSource(cc.block().statements().getFirst().source())
                    .setLocalVariable(cc.catchVariable().withAssignmentExpression(runtime.newEmptyExpression())).build();
            bb.addStatement(lvc);
            bb.addStatements(cc.block().statements());
            return bb.build();
        });
        return Stream.concat(Stream.concat(main, catchStream), Stream.of(ts.finallyBlock()));
    }

    private VariableData doBlock(MethodInfo methodInfo,
                                 Block block,
                                 VariableData vdOfParent,
                                 InternalVariables iv) {
        VariableData previous = vdOfParent;
        boolean first = true;
        for (Statement statement : block.statements()) {
            try {
                if (statement instanceof ExplicitConstructorInvocation eci && eci.isSynthetic()) {
                    assert methodInfo.isConstructor() && first && eci.isSuper()
                            : "Expect synthetic super() as first statement in constructors";
                } else {
                    previous = doStatement(methodInfo, statement, previous, first, iv);
                }
                if (first) first = false;
            } catch (Throwable t) {
                LOGGER.error("Caught exception in statement {}", statement.source());
                throw t;
            }
        }
        return previous;
    }

    void doInitializerExpression(FieldInfo fieldInfo) {
        Expression expression = fieldInfo.initializer();
        assert expression != null : "Field " + fieldInfo + " has a null initializer";
        VariableDataImpl.Builder vdb = new VariableDataImpl.Builder();
        if (!expression.isEmpty()) {
            InternalVariables iv = new InternalVariables();
            Visitor v = new Visitor("0", Set.of(), expression, null, null, null, iv);
            expression.visit(v);
            ReadWriteData readWriteData = new ReadWriteData(null, v.seenFirstTime, v.accessorSeenFirstTime,
                    v.read, v.assigned, v.restrictToScope);
            fromReadWriteDataIntoVd(readWriteData, false, vdb, iv,
                    null, null, "0");
        }
        VariableData built = vdb.build();
        fieldInfo.analysisOfInitializer().set(VariableDataImpl.VARIABLE_DATA, built);
    }

    private VariableData doStatement(MethodInfo methodInfo,
                                     Statement statement,
                                     VariableData previous,
                                     boolean first,
                                     InternalVariables ivIn) {
        InternalVariables iv = new InternalVariables(ivIn);
        String index = statement.source().index();
        VariableDataImpl.Builder vdbuilder = new VariableDataImpl.Builder();
        ReadWriteData readWriteData = analyzeEval(methodInfo, previous, vdbuilder, index, statement, iv);
        boolean hasMerge = statement.hasSubBlocks();
        Stage stageOfPrevious = first ? Stage.EVALUATION : Stage.MERGE;

        fromReadWriteDataIntoVd(readWriteData, hasMerge, vdbuilder, iv, previous, stageOfPrevious, index);

        iv.handleStatement(index, statement);

        if (statement instanceof SwitchStatementOldStyle oss) {
            doOldStyleSwitchBlock(methodInfo, oss, vdbuilder, iv);
        } else {
            // sub-blocks
            if (statement.hasSubBlocks()) {
                Map<String, VariableData> lastOfEachSubBlock = doBlocks(methodInfo, statement, vdbuilder, iv);

                boolean noBreakStatementsInside;
                if (statement instanceof LoopStatement) {
                    noBreakStatementsInside = !iv.breakCountsInLoop.containsKey(index);
                } else {
                    noBreakStatementsInside = false;
                }
                addMerge(index, statement, vdbuilder, noBreakStatementsInside, lastOfEachSubBlock, iv, Map.of());
            }
        }
        iv.endHandleStatement(statement);

        VariableData vd = vdbuilder.build();
        statement.analysis().set(VariableDataImpl.VARIABLE_DATA, vd);
        return vd;
    }

    private void fromReadWriteDataIntoVd(ReadWriteData readWriteData,
                                         boolean hasMerge,
                                         VariableDataImpl.Builder vdBuilder,
                                         InternalVariables iv,
                                         VariableData previousVd,
                                         Stage stageOfPrevious,
                                         String index) {

        Stream<VariableInfoContainer> streamOfPrevious;
        if (previousVd == null) {
            streamOfPrevious = Stream.of();
        } else {
            streamOfPrevious = previousVd.variableInfoContainerStream();
        }
        streamOfPrevious.forEach(vic -> {
            VariableInfo vi = vic.best(stageOfPrevious);
            String indexOfDefinition = vi.assignments().indexOfDefinition();
            Variable variable = vi.variable();
            VariableData closureVic = iv.closure.get(variable.fullyQualifiedName());
            if (closureVic != null || iv.inScope(previousVd, vi.variable(), indexOfDefinition, index)) {
                if (!vdBuilder.isKnown(variable.fullyQualifiedName())
                    && !readWriteData.seenFirstTime.containsKey(variable)
                    && !readWriteData.accessorSeenFirstTime.containsKey(variable)) {
                    VariableInfoImpl eval = new VariableInfoImpl(variable, readWriteData.assignmentIds(variable, vi),
                            readWriteData.isRead(variable, vi), closureVic != null);
                    boolean specificHasMerge = hasMerge && !readWriteData.seenFirstTime.containsKey(variable);
                    VariableInfoContainer newVic = VariableInfoContainerImpl.withPrevious(variable,
                            vic.variableNature(), vic, eval, specificHasMerge);
                    vdBuilder.put(variable, newVic);
                } // e.g. a variable from outer shadowed in a lambda
            }
        });


        readWriteData.seenFirstTime.forEach((v, i) -> {
            VariableInfoContainer vic = initialVariable(i, v, readWriteData, previousVd, iv,
                    // #9: a reassigned parameter's local lives through the body, as the parameter: it merges
                    hasMerge && iv.parameterLocals.locals.values().containsAll(localComponents(v)));
            vdBuilder.put(v, vic);
            String limitedScope = readWriteData.restrictToScope.get(v);
            // the flow scope is for the statements after this one; a field's initializer (iv without a parent) is one
            // expression, which the pattern variable's scope cannot outlive
            if (limitedScope != null && iv.parent != null) {
                iv.parent.limitedScopeOfPatternVariablesPut(v, i, limitedScope);
            }
        });

        readWriteData.accessorSeenFirstTime
                .entrySet().stream().filter(e -> !vdBuilder.isKnown(e.getKey().fullyQualifiedName()))
                .forEach(e -> {
                    String i = e.getValue();
                    Variable v = e.getKey();
                    Assignments firstAssigned = new Assignments(i);
                    VariableInfoImpl initial = new VariableInfoImpl(v, firstAssigned, Reads.NOT_YET_READ, false);
                    Reads reads = new Reads(i);
                    VariableInfoImpl eval = new VariableInfoImpl(v, readWriteData.assignmentIds(v, initial), reads, false);
                    VariableInfoContainer vic = VariableInfoContainerImpl.withInitial(v, NormalVariableNature.INSTANCE,
                            initial, eval, false);
                    vdBuilder.put(v, vic);
                });
    }

    private static final VariableNature SYNTHETIC = new VariableNature() {
    };

    /*
     completely custom block-code
     */
    private void doOldStyleSwitchBlock(MethodInfo methodInfo,
                                       SwitchStatementOldStyle oss,
                                       VariableDataImpl.Builder vdOfParent,
                                       InternalVariables iv) {
        Set<String> startOfNewLabels = oss.switchLabelMap().keySet();
        String index = oss.source().index();
        assert vdOfParent != null;
        LocalVariable bv = runtime.newLocalVariable("bv-" + index, runtime.booleanParameterizedType(),
                runtime.newEmptyExpression());
        iv.setBreakVariable(bv);
        Assignments notYetAssigned = new Assignments(index + EVAL);
        VariableInfoImpl vii = new VariableInfoImpl(bv, notYetAssigned, Reads.NOT_YET_READ, false);
        vdOfParent.put(bv, VariableInfoContainerImpl.withInitial(bv, SYNTHETIC, vii, null, false));
        VariableData previous = vdOfParent;
        boolean first = true;
        String indexOfFirstStatement = null;
        Map<String, VariableData> lastOfEachSubBlock = new LinkedHashMap<>(); // source order, see doBlocks

        List<VariableData> fallThrough = new ArrayList<>();
        Map<String, List<VariableData>> fallThroughRecord = new LinkedHashMap<>();

        for (Statement statement : oss.block().statements()) {
            String statementIndex = statement.source().index();
            if (indexOfFirstStatement == null) {
                indexOfFirstStatement = statementIndex;
            }
            if (!first && startOfNewLabels.contains(statementIndex)) {
                // fall-through, we'll start again, but append the current data
                assert previous != vdOfParent;
                fallThrough.add(previous);
                indexOfFirstStatement = statementIndex;
                previous = vdOfParent;
                first = true;
            }
            VariableData vd = doStatement(methodInfo, statement, previous, first, iv);
            if (statement instanceof BreakStatement
                || statement instanceof ReturnStatement
                || statementGuaranteedToExit(indexOfFirstStatement, vd, iv)) {
                if (indexOfFirstStatement != null) {
                    lastOfEachSubBlock.put(indexOfFirstStatement, vd);
                    if (!fallThrough.isEmpty()) {
                        fallThroughRecord.put(indexOfFirstStatement, List.copyOf(fallThrough));
                        fallThrough.clear();
                    }
                    indexOfFirstStatement = null;
                }
                first = true;
                previous = vdOfParent;
            } else {
                previous = vd;
                first = false;
            }
        }
        if (indexOfFirstStatement != null) {
            lastOfEachSubBlock.put(indexOfFirstStatement, previous);
            // the last run falls through into it as well: 'case 1: f = o; default: g = p;' without a final break
            if (!NO_FALL_THROUGH_ONLY && !fallThrough.isEmpty()) {
                fallThroughRecord.put(indexOfFirstStatement, List.copyOf(fallThrough));
            }
        }
        // noBreakStatementsInside irrelevant for switch
        addMerge(index, oss, vdOfParent, false, lastOfEachSubBlock, iv, fallThroughRecord);
    }

    private boolean statementGuaranteedToExit(String index, VariableData vd, InternalVariables iv) {
        for (Variable v : iv.currentVariables()) {
            VariableInfoContainer vic = vd.variableInfoContainerOrNull(v.fullyQualifiedName());
            if (vic != null) {
                VariableInfo vi = vic.best();
                if (vi.assignments().lastAssignmentIsMergeInBlockOf(index)) return true;
            }
        }
        return false;
    }

    /*
    Variables can be local to a block, in which case they are NOT transferred to the merge.
    Fields occurring in one of the blocks are kept in the merge.
    Scopes of fields that and array variables may survive in the following conditions:
    Pattern variables may survive, if they occurred in a "negative" expression: "if(!(e instanceof X x)) { throw ... }"

    Some variables already exist, but are not referenced in any of the blocks at all.
     */
    /*
     A variable that only a run falling through touches: 'switch (i) { case 1: f = o; default: break; }'. The run at
     'default' starts again from the switch (doOldStyleSwitchBlock), so the end of no run knows 'this.f', and the merge
     had no entry for it; the fall-through assignments (computeFallThrough) are only added to a variable that has one.
     The link engine then had nothing to write 'f ← o' to (maddi-bug's TestColonSwitchCases.fallThrough,
     CodeLaser/maddi-mod#245). The variable enters the merge under the run it falls into, with what the falling run
     knows of it. Gate NOFALLTHROUGHONLY.
     */
    private static final boolean NO_FALL_THROUGH_ONLY = System.getenv("NOFALLTHROUGHONLY") != null;

    private void addFallThroughOnly(String index,
                                    VariableDataImpl.Builder vdStatement,
                                    Map<String, VariableData> lastOfEachSubBlock,
                                    InternalVariables iv,
                                    Map<String, List<VariableData>> fallThroughRecord,
                                    Map<Variable, Map<String, VariableInfo>> map) {
        fallThroughRecord.forEach((subIndex, vds) -> {
            if (!lastOfEachSubBlock.containsKey(subIndex)) return;
            for (VariableData vd : vds) {
                vd.variableInfoStream().forEach(vi -> {
                    Map<String, VariableInfo> perBlock = map.get(vi.variable());
                    if (perBlock != null && perBlock.containsKey(subIndex)) return;
                    VariableInfoContainer vic = vdStatement.variableInfoContainerOrNull(
                            vi.variable().fullyQualifiedName());
                    if (vic != null && vic.variable() != vi.variable()) return;
                    if ((vic == null || vic.hasMerge())
                        && copyToMerge(index, vi.variable(), vd, iv.closure)
                        && iv.acceptLimitedScope(vd, vi.variable(), vi.assignments().indexOfDefinition(), index)) {
                        // the run it falls into does not assign it itself: not yet assigned there, so that the merge
                        // is not complete (the direct path to the label skips the assignment); the falling run's
                        // assignments arrive through computeFallThrough, its reads with it
                        Assignments notAssignedHere = new Assignments(vi.assignments().indexOfDefinition());
                        VariableInfoImpl inRun = new VariableInfoImpl(vi.variable(), notAssignedHere, vi.reads(),
                                iv.closure.get(vi.variable().fullyQualifiedName()) != null);
                        map.computeIfAbsent(vi.variable(), v -> new TreeMap<>()).put(subIndex, inRun);
                    }
                });
            }
        });
    }

    private void addMerge(String index,
                          Statement statement,
                          VariableDataImpl.Builder vdStatement,
                          boolean noBreakStatementsInside,
                          Map<String, VariableData> lastOfEachSubBlock,
                          InternalVariables iv,
                          Map<String, List<VariableData>> fallThroughRecord) {
        Map<Variable, Map<String, VariableInfo>> map = new LinkedHashMap<>();
        for (Map.Entry<String, VariableData> entry : lastOfEachSubBlock.entrySet()) {
            String subIndex = entry.getKey();
            VariableData vd = entry.getValue();
            vd.variableInfoStream().forEach(vi -> {
                VariableInfoContainer vic = vdStatement.variableInfoContainerOrNull(vi.variable().fullyQualifiedName());
                // A block-local variable that shadows an outer variable of the same simple name has the same
                // fullyQualifiedName but is a *different* instance (e.g. a for-each loop variable 'env' shadowing a
                // captured 'env'). It is out of scope after this block, so it must not be merged into the outer
                // variable's (FQN-keyed) container -- doing so would give that container a merge about a different
                // variable than its own, breaking the VariableInfoContainer invariant. Reference identity, not
                // equals(): equals() is FQN-based and would treat the two same-named variables as equal.
                if (vic != null && vic.variable() != vi.variable()) {
                    return;
                }
                if (vic == null || vic.hasMerge()) {
                    if (copyToMerge(index, vi.variable(), vd, iv.closure)
                        && iv.acceptLimitedScope(vd, vi.variable(), vi.assignments().indexOfDefinition(), index)) {
                        map.computeIfAbsent(vi.variable(), v -> new TreeMap<>()).put(subIndex, vi);
                    }
                }
            });
        }
        if (!NO_FALL_THROUGH_ONLY) addFallThroughOnly(index, vdStatement, lastOfEachSubBlock, iv, fallThroughRecord, map);
        if (map.isEmpty()) {
            // copy best(EVAL) into merge, if a merge is present
            vdStatement.variableInfoContainerStream().forEach(vic -> {
                if (vic.hasMerge()) {
                    VariableInfoContainerImpl vici = (VariableInfoContainerImpl) vic;
                    vici.setMerge((VariableInfoImpl) vic.best(Stage.EVALUATION));
                }
            });
        } else {
            map.forEach((v, vis) -> {
                Map<String, Assignments> assignmentsPerBlock = vis.entrySet().stream() // vis is sorted by index
                        .collect(Collectors.toMap(Map.Entry::getKey, e -> e.getValue().assignments(),
                                (a, b) -> a, LinkedHashMap::new));
                // the return variable passed on for corrections is 'null' when we're computing for the return variable
                ReturnVariable returnVariable = v.equals(iv.rv) ? null : iv.rv;
                Assignments.CompleteMerge assignmentsRequiredForMerge = Assignments.assignmentsRequiredForMerge(statement,
                        lastOfEachSubBlock, returnVariable, noBreakStatementsInside);
                // only old-style switch needs this 'lastOfEachSubBlock; only loops need "noBreakStatementsInside

                Map<String, List<Assignments>> fallThroughForV = computeFallThrough(fallThroughRecord, v);
                Assignments assignments = Assignments.mergeBlocks(index, assignmentsRequiredForMerge, assignmentsPerBlock,
                        fallThroughForV);
                List<String> readIds = vis.values().stream()
                        .flatMap(vi -> vi.reads().indices().stream()).distinct().sorted().toList();
                VariableData closureVi = iv.closure.get(v.fullyQualifiedName());
                VariableInfoContainer inMap = vdStatement.variableInfoContainerOrNull(v.fullyQualifiedName());
                // most merges change neither (closed-core: 91% the same assignments, 74% the same reads): share the
                // evaluation's immutable values rather than holding an equal copy per merge
                VariableInfo base = inMap == null ? null : inMap.best(Stage.EVALUATION);
                Assignments mergedAssignments = base != null && assignments.equals(base.assignments())
                        ? base.assignments() : assignments;
                Reads mergedReads = base != null && readIds.equals(base.reads().indices())
                        ? base.reads() : new Reads(readIds);
                VariableInfoImpl merge = new VariableInfoImpl(v, mergedAssignments, mergedReads, closureVi != null);
                VariableInfoContainerImpl vici;
                if (inMap == null) {
                    String indexOfDefinition = v instanceof LocalVariable ? index : BEFORE_METHOD;
                    Assignments notYetAssigned = new Assignments(indexOfDefinition);
                    VariableInfoImpl initial = new VariableInfoImpl(v, notYetAssigned, Reads.NOT_YET_READ,
                            closureVi != null);
                    vici = VariableInfoContainerImpl.withInitial(v, NormalVariableNature.INSTANCE, initial, initial,
                            true);
                    vdStatement.put(v, vici);
                } else {
                    vici = (VariableInfoContainerImpl) inMap;
                }
                vici.setMerge(merge);
            });

            // variables in vdStatement, not in map
            // see TestAssignment,13, source[i-min]
            vdStatement.variableInfoContainerStream()
                    .filter(vic -> !map.containsKey(vic.variable()) && vic.hasEvaluation() && vic.hasMerge())
                    .forEach(vic -> {
                        Variable variable = vic.variable();
                        LOGGER.debug("Copying from E -> M: {}", variable);
                        VariableInfoContainerImpl vici = (VariableInfoContainerImpl) vic;
                        vici.setMerge((VariableInfoImpl) vic.best(Stage.EVALUATION));
                    });
        }
    }

    private static Map<String, List<Assignments>> computeFallThrough(Map<String, List<VariableData>> fallThroughRecord, Variable v) {
        if (fallThroughRecord.isEmpty()) return Map.of();
        Map<String, List<Assignments>> res = new LinkedHashMap<>();
        fallThroughRecord.forEach((index, vds) -> vds.forEach(vd -> {
            VariableInfoContainer vic = vd.variableInfoContainerOrNull(v.fullyQualifiedName());
            if (vic != null) {
                VariableInfo vi = vic.best();
                Assignments a = vi.assignments();
                if (!a.isEmpty()) {
                    List<Assignments> list = res.computeIfAbsent(index, ii -> new ArrayList<>());
                    list.add(a);
                }
            }
        }));
        return res;
    }

    private boolean copyToMerge(String index, Variable variable, VariableData vd, VariableInfoMap closure) {
        if (closure.contains(variable.fullyQualifiedName())) return true;
        Set<LocalVariable> localComponents = localComponents(variable);
        if (localComponents.isEmpty()) return true;
        for (LocalVariable localComponent : localComponents) {
            VariableInfoContainer vic = vd.variableInfoContainerOrNull(localComponent.fullyQualifiedName());
            if (vic != null && index.compareTo(vic.best().assignments().indexOfDefinition()) < 0) {
                return false;
            }
        }
        return true;
    }

    public static Set<LocalVariable> localComponents(Variable variable) {
        return variable.variableStreamDescend()
                .filter(v -> v instanceof LocalVariable)
                .map(v -> (LocalVariable) v)
                .collect(Collectors.toUnmodifiableSet());
    }

    private VariableInfoContainer initialVariable(String index,
                                                  Variable v,
                                                  ReadWriteData readWriteData,
                                                  VariableData previousVd,
                                                  InternalVariables iv,
                                                  boolean hasMerge) {
        String indexOfDefinition = indexOfDefinition(v, index, previousVd, iv);
        Assignments notYetAssigned = new Assignments(indexOfDefinition);
        VariableData viInClosure = iv.closure.get(v.fullyQualifiedName());
        VariableInfoImpl initial = new VariableInfoImpl(v, notYetAssigned, Reads.NOT_YET_READ,
                viInClosure != null);
        Reads reads = readWriteData.isRead(v, initial);
        VariableInfoImpl eval = new VariableInfoImpl(v, readWriteData.assignmentIds(v, initial), reads,
                viInClosure != null);
        return VariableInfoContainerImpl.withInitial(v, NormalVariableNature.INSTANCE, initial, eval, hasMerge);
    }

    private String indexOfDefinition(Variable v, String index, VariableData previousVd, InternalVariables iv) {
        if (iv.closure.contains(v.fullyQualifiedName())) {
            return StatementIndex.ENCLOSING_METHOD;
        }
        if (v instanceof LocalVariable) {
            // #9: a reassigned parameter's local belongs to the whole body, as the parameter does
            if (iv.parameterLocals.locals.containsValue(v)) return BEFORE_METHOD;
            // NEW!
            return index;
        }
        return recursiveIndexOfDefinition(v, index, previousVd, iv);
    }

    private String recursiveIndexOfDefinition(Variable v, String index, VariableData previousVd, InternalVariables iv) {
        if (v == null) return BEFORE_METHOD;
        if (iv.closure.contains(v.fullyQualifiedName())) {
            return StatementIndex.ENCLOSING_METHOD;
        }
        VariableInfoContainer viPrevious = previousVd != null ? previousVd.variableInfoContainerOrNull(v.fullyQualifiedName()) : null;
        if (viPrevious != null) {
            VariableInfo recursiveInitialOrNull = viPrevious.getRecursiveInitial();
            if (recursiveInitialOrNull != null) {
                return recursiveInitialOrNull.assignments().indexOfDefinition();
            }
        }
        if (v instanceof DependentVariable dv) {
            String a = recursiveIndexOfDefinition(dv.arrayVariable(), index, previousVd, iv);
            String i = recursiveIndexOfDefinition(dv.indexVariable(), index, previousVd, iv);
            return a.compareTo(i) > 0 ? a : i;
        }
        if (v instanceof FieldReference fr) {
            return recursiveIndexOfDefinition(fr.fieldReferenceBase(), index, previousVd, iv);
        }
        //assert !(v instanceof LocalVariable);
        // This, ClassVariable, ParameterInfo
        return BEFORE_METHOD;
    }

    private ReadWriteData analyzeEval(MethodInfo methodInfo,
                                      VariableData previous,
                                      VariableData current,
                                      String indexIn, Statement statement, InternalVariables iv) {
        String index;
        if (statement.hasSubBlocks()) {
            String suffix = statement instanceof DoStatement ? EVAL_UPDATE : EVAL;
            index = indexIn + suffix;
        } else {
            index = indexIn;
        }
        Set<String> knownVariableNames = previous == null ? Set.of() : previous.knownVariableNames();
        Visitor v = new Visitor(index, knownVariableNames, statement, previous, current, methodInfo, iv);
        // #9 (gate PARAMLOCAL): a reassigned parameter's local is known from the first statement on, defined and
        // holding the caller's object before the method (indexOfDefinition), as the parameter would: no assignment
        // in, and no read of the parameter by, the first statement, which a source-level consumer would take for
        // the code's own ('p = ..' at statement 0: refactor-base's firstAssignmentVariables). The link engine links
        // it to the parameter itself (LinkComputerImpl.go). Gate PARAMLOCALATFIRST: the assignment and read at the
        // first statement, as before.
        if (!iv.parameterLocals.locals.isEmpty() && !iv.parameterLocals.placed) {
            iv.parameterLocals.placed = true;
            iv.parameterLocals.locals.forEach((pi, lv) -> {
                if (PARAM_LOCAL_AT_FIRST) {
                    v.markRead(pi);
                    v.assignedAdd(lv);
                } else {
                    // the parameter stays known, unread: the engine's graph keeps the link 'lv ← pi' only between
                    // variables of the statement's data
                    v.knownFromHere(pi);
                    v.knownFromHere(lv);
                }
            });
        }
        boolean eval = true;
        if (statement instanceof ReturnStatement || statement instanceof ThrowStatement) {
            // #151: A FIELD INITIALIZER HAS NO ENCLOSING METHOD, SO IT HAS NO RETURN VARIABLE.
            // doInitializerExpression builds `new InternalVariables()`, whose no-arg constructor leaves `rv`
            // null -- correctly, because there is nothing to return to. But a switch EXPRESSION may carry a
            // block arm, and a block arm may `throw`; that throw is a statement of the INITIALIZER, not of any
            // method, so it arrives here with iv.rv == null and the old code dereferenced it unconditionally.
            //
            // Found on Elasticsearch snapshot-repo-test-kit, RepositoryAnalyzeAction.AsyncAction
            // .finalRegisterValueVerifier: an anonymous Runnable whose field initializer is
            // `switch (random.nextInt(3)) { case 0 -> ...; default -> { assert false; throw new ...; } }`.
            // ⚠ The trigger was MEASURED, not guessed (TestGap151SwitchInAnonymousField drops one feature per
            // test): the anonymous switch ARMS are irrelevant; what is required is the field-initializer
            // POSITION and an arm that completes ABRUPTLY.
            //
            // ⛔ A THROW HERE IS A LEGITIMATE ABSENCE, NOT A SWALLOWED DEFECT -- there is genuinely no return
            // variable to record an assignment to. A RETURN in the same position would be another matter: it
            // cannot occur in legal Java outside a method body, so it is asserted rather than skipped. The
            // distinction is the point: skipping both would turn a real defect into a silence.
            if (iv.rv != null) {
                v.assignedAdd(iv.rv);
                if (!v.knownVariableNames.contains(iv.rv.fullyQualifiedName())) {
                    v.seenFirstTime.put(iv.rv, v.index);
                }
            } else {
                assert statement instanceof ThrowStatement
                        : "Return statement with no return variable, in " + statement.source()
                          + ": only a THROW can reach a return-variable-less context (a field initializer)";
            }
        } else {
            LocalVariable bv = iv.bv();
            if (statement instanceof BreakStatement bs && bv != null && iv.breakTargetsNearestOldStyleSwitch(bs)) {
                v.assignedAdd(bv);
                if (!v.knownVariableNames.contains(bv.fullyQualifiedName())) {
                    v.seenFirstTime.put(bv, v.index);
                }
            } else if (statement instanceof LocalVariableCreation lvc) {
                handleLvc(lvc, v);
            } else if (statement instanceof ForStatement fs) {
                for (Element initializer : fs.initializers()) {
                    if (initializer instanceof LocalVariableCreation lvc) {
                        handleLvc(lvc, v.withIndex(indexIn + EVAL_INIT));
                    } else if (initializer instanceof Expression e) {
                        e.visit(v.withIndex(indexIn + EVAL_INIT));
                    } else throw new UnsupportedOperationException();
                }
                for (Expression updater : fs.updaters()) {
                    updater.visit(v.withIndex(indexIn + EVAL_UPDATE));
                }
                // the condition is evaluated 2x, but we'll have to do the normal one first!!
                // (see e.g. TestModificationArrays in linkedvariables)
                fs.expression().visit(v.withIndex(indexIn + EVAL));
                fs.expression().visit(v.withIndex(indexIn + EVAL_AFTER_UPDATE));
                eval = false;
            } else if (statement instanceof WhileStatement ws) {
                ws.expression().visit(v.withIndex(indexIn + EVAL_AFTER_UPDATE));
            } else if (statement instanceof ForEachStatement fe) {
                handleLvc(fe.initializer(), v.withIndex(indexIn + EVAL_INIT));
                v.assignedAdd(fe.initializer().localVariable());
            } else if (statement instanceof AssertStatement as) {
                if (as.message() != null) as.message().visit(v);
            } else if (statement instanceof ExplicitConstructorInvocation eci) {
                eci.parameterExpressions().forEach(e -> e.visit(v));
            } else if (statement instanceof LocalTypeDeclaration ltd) {
                v.handleInnerClass(ltd.typeInfo());
                eval = false;
            }
        }
        if (eval) {
            Expression expression = statement.expression();
            if (expression != null && !expression.isEmpty()) expression.visit(v.withIndex(index));
        }
        return new ReadWriteData(previous, v.seenFirstTime, v.accessorSeenFirstTime, v.read, v.assigned,
                v.restrictToScope);
    }

    private static void handleLvc(LocalVariableCreation lvc, Visitor v) {
        v.seenFirstTime.put(lvc.localVariable(), v.index);
        Expression assignmentExpression = lvc.localVariable().assignmentExpression();
        if (!assignmentExpression.isEmpty()) {
            v.assignedAdd(lvc.localVariable());
            assignmentExpression.visit(v);
        }
        for (LocalVariable lv : lvc.otherLocalVariables()) {
            v.seenFirstTime.put(lv, v.index);
            if (!lv.assignmentExpression().isEmpty()) {
                v.assignedAdd(lv);
                lv.assignmentExpression().visit(v);
            }
        }
    }

    private class Visitor implements io.codelaser.maddi.cst.api.element.Visitor {
        String index;
        int inNegative;

        final Map<Variable, List<String>> read = new LinkedHashMap<>();
        final Map<Variable, List<String>> assigned = new LinkedHashMap<>();
        final Map<Variable, String> seenFirstTime = new LinkedHashMap<>();
        final Map<Variable, String> accessorSeenFirstTime = new LinkedHashMap<>();
        final Map<Variable, String> restrictToScope = new LinkedHashMap<>();
        final Set<String> knownVariableNames;
        final Element statement;
        final VariableData previousVariableData;
        final VariableData currentVariableData;
        final MethodInfo currentMethod;
        final InternalVariables internalVariables;
        final IdentityHashMap<Element, Boolean> visitedAnonymous = new IdentityHashMap<>();

        Visitor(String index, Set<String> knownVariableNames, Element statement, VariableData previousVariableData,
                VariableData currentVariableData, MethodInfo currentMethod, InternalVariables internalVariables) {
            this.index = index;
            this.previousVariableData = previousVariableData;
            this.currentVariableData = currentVariableData;
            this.knownVariableNames = Set.copyOf(knownVariableNames); // make sure we do not modify it
            this.statement = statement;
            this.currentMethod = currentMethod;
            this.internalVariables = internalVariables;
        }

        // #9: known from this statement on, without being assigned or read in it
        public void knownFromHere(Variable variable) {
            if (!knownVariableNames.contains(variable.fullyQualifiedName()) && !seenFirstTime.containsKey(variable)) {
                seenFirstTime.put(variable, index);
            }
        }

        public void assignedAdd(Variable variable) {
            // #151: this check used to sit five lines further down, AFTER the map insert and the index
            // bookkeeping had already run on the null. A null key is legal in a HashMap, so the corrupt entry
            // was written before anything complained, and the -ea build then failed at a line that had nothing
            // to do with the cause while the production build NPE'd one line later still.
            // ▶ A NULL CHECK PLACED AFTER THE USES IT GUARDS REPORTS THE SYMPTOM AND KEEPS THE DAMAGE.
            assert variable != null;
            List<String> indices = assigned.computeIfAbsent(variable, v -> new ArrayList<>());
            String last;
            if (!indices.isEmpty() && stripPlus(last = indices.get(indices.size() - 1)).equals(index)) {
                // we've already added one, but there may be others, see TestAssignmentsExpression
                // dedicated code to deal with multiple reassignments in one statement; this is pretty rare!
                int plus = last.lastIndexOf('+');
                if (plus < 0) {
                    indices.add(index + "+0");
                } else {
                    indices.add(index + "+" + (1 + Integer.parseInt(last.substring(plus + 1))));
                }
            } else {
                indices.add(index);
            }
            if (!knownVariableNames.contains(variable.fullyQualifiedName()) && !seenFirstTime.containsKey(variable)) {
                seenFirstTime.put(variable, index);
            }
        }

        private static String stripPlus(String s) {
            int plus = s.lastIndexOf('+');
            return plus < 0 ? s : s.substring(0, plus);
        }

        @Override
        public void afterExpression(Expression e) {
            if (e instanceof Negation || e instanceof UnaryOperator u && u.parameterizedType().isBoolean()) {
                --inNegative;
            }
        }

        @Override
        public boolean beforeExpression(Expression expressionIn) {
            var parameterTranslation = internalVariables.parameterLocals.translation;
            Expression e0 = parameterTranslation == null ? expressionIn : expressionIn.translate(parameterTranslation);
            Expression e = e0.translate(applyGetSetTranslation);
            if (e instanceof Lambda lambda) {
                if (visitedAnonymous.put(lambda, true) == null) {
                    // we plan to catch all variables that we already know, but not to introduce NEW variables
                    VariableInfoMap variableInfoMap = ensureLocalVariableNamesOfEnclosingType(lambda.methodInfo().typeInfo());
                    if (!prepAnalyzer.options.doNotRecurseIntoAnonymous()) {
                        prepAnalyzer.doType(lambda.methodInfo().typeInfo());
                    }
                    copyReadsFromAnonymousMethod(lambda.methodInfo(), Set.of(), Set.of(lambda.methodInfo().typeInfo()),
                            variableInfoMap);
                    copyHolderWritesFromLambda(lambda.methodInfo(), variableInfoMap);
                }
                return false;
            }

            if (e instanceof ConstructorCall cc) {
                // important: check anonymous type first, it can have constructor != null
                TypeInfo anonymousClass = cc.anonymousClass();
                if (anonymousClass != null) {
                    if (visitedAnonymous.put(cc, true) == null) {
                        handleInnerClass(anonymousClass);
                        return true; // so that the arguments get processed; the current visitor ignores the anonymous class
                    }
                    // don't need to do the arguments again neither
                    return false;
                }
                if (prepAnalyzer.trackObjectCreations()) {
                    ObjectCreationVariable ocv = new ObjectCreationVariableImpl(currentMethod, cc.source().compact(),
                            cc.parameterizedType(), ObjectCreationVariableImpl.originOf(currentMethod));
                    assignedAdd(ocv);
                }
            }
            if (e instanceof Negation || e instanceof UnaryOperator u && u.parameterizedType().isBoolean()) {
                ++inNegative;
                return true;
            }

            if (e instanceof VariableExpression ve) {
                Variable variable = ve.variable();
                markRead(variable);
                if (ve.variable() instanceof DependentVariable dv) {
                    dv.indexExpression().visit(this);
                    dv.arrayExpression().visit(this);
                } else if (ve.variable() instanceof FieldReference fr) {
                    fr.scope().visit(this);
                }
                return false;
            }

            if (e instanceof InstanceOf instanceOf) {
                String scope = computePatternVariableScope();
                if (instanceOf.patternVariable() != null) {
                    RecordPattern recordPattern = instanceOf.patternVariable();
                    processRecordPattern(recordPattern, scope);
                }
                if (instanceOf.expression() instanceof VariableExpression
                    && !instanceOf.analysis().haveAnalyzedValueFor(PropertyImpl.INSTANCEOF_SCOPE)) {
                    instanceOf.analysis().set(PropertyImpl.INSTANCEOF_SCOPE, new ValueImpl.ScopeImpl(scope));
                }
            }
            if (e instanceof Assignment a) {
                assignedAdd(a.variableTarget());
                if (a.assignmentOperator() != null) {
                    // +=, ++, ...
                    markRead(a.variableTarget());
                }
                if (a.variableTarget() instanceof DependentVariable dv) {
                    dv.indexExpression().visit(this);
                    dv.arrayExpression().visit(this);
                    if (dv.arrayVariable() != null) {
                        markRead(dv.arrayVariable());
                    }
                    if (dv.indexVariable() != null) {
                        markRead(dv.indexVariable());
                    }
                } else if (a.variableTarget() instanceof FieldReference fr) {
                    fr.scope().visit(this);
                }
                // a write through a ref local writes the location it aliases (ByReference, maddi#239)
                if (currentMethod != null && a.variableTarget() instanceof LocalVariable lv
                    && lv.passing() == ParameterInfo.Passing.REF) {
                    for (Variable location : refLocals(currentMethod).locations(a)) {
                        assignedByReference(location);
                    }
                }
                a.value().visit(this);
                return false;
            }
            if (e instanceof MethodCall || e instanceof ConstructorCall) {
                List<Variable> byReference = ByReference.assignedArguments(e);
                if (!byReference.isEmpty()) {
                    // an argument at a ref or out parameter: the callee may assign it (ByReference, maddi#239). The
                    // arguments are visited here; an 'out' one is not read
                    Expression object = e instanceof MethodCall mc ? mc.object() : ((ConstructorCall) e).object();
                    if (object != null) object.visit(this);
                    List<Expression> arguments = e instanceof MethodCall mc ? mc.parameterExpressions()
                            : ((ConstructorCall) e).parameterExpressions();
                    for (int i = 0; i < arguments.size(); i++) {
                        Expression argument = arguments.get(i);
                        ParameterInfo parameter = ByReference.parameterOfArgument(e, i);
                        if (parameter != null && argument instanceof VariableExpression ve
                            && ByReference.mayAssign(parameter)) {
                            if (parameter.passing() == ParameterInfo.Passing.REF) markRead(ve.variable());
                            assignedByReference(ve.variable());
                        } else {
                            argument.visit(this);
                        }
                    }
                    return false;
                }
            }
            if (e instanceof SwitchExpression switchExpression) {
                switchExpression.selector().visit(this);
                // CodeLaser/maddi#74: the arms are analysed against the variable data from BEFORE this statement, which knows every
                // earlier local. They used to get currentVariableData -- this statement's still-empty builder -- so
                // an earlier local read or assigned in an arm looked freshly declared there and was dropped below.
                String end = index + StatementIndex.END;
                for (SwitchEntry se : switchExpression.entries()) {
                    VariableData vd;
                    if (se.statement() instanceof Block block) {
                        vd = doBlock(currentMethod, block, previousVariableData, internalVariables);
                    } else {
                        vd = doStatement(currentMethod, se.statement(), previousVariableData, true, internalVariables);
                    }
                    // every variable but the ones declared inside the arm: its reads and assignments in the arm,
                    // at the arm's own indices (inside this statement, so a consumer sees them as conditional, as it
                    // sees those of an if-statement's branch)
                    for (VariableInfo vi : vd.variableInfoIterable()) {
                        Variable v = vi.variable();
                        String definition = vi.assignments().indexOfDefinition();
                        boolean declaredInArm = v instanceof LocalVariable
                                                && definition.compareTo(index) > 0 && definition.compareTo(end) < 0;
                        if (declaredInArm) continue;
                        List<String> readsInArm = vi.reads().indicesBetween(index, end);
                        if (!readsInArm.isEmpty()) {
                            read.computeIfAbsent(v, vv -> new ArrayList<>()).addAll(readsInArm);
                            if (!knownVariableNames.contains(v.fullyQualifiedName()) && !seenFirstTime.containsKey(v)) {
                                seenFirstTime.put(v, index);
                            }
                        }
                        List<String> assignedInArm = vi.assignments().definitionAndAssignmentsBefore(end)
                                .filter(i -> i.compareTo(index) > 0).toList();
                        if (!assignedInArm.isEmpty()) {
                            assigned.computeIfAbsent(v, vv -> new ArrayList<>()).addAll(assignedInArm);
                            // a field first written in an arm is first seen by THIS statement: seen at the arm's
                            // index it would be out of scope at the next statement, and the finality analysis,
                            // which reads the last statement's data, would call the field final
                            if (!knownVariableNames.contains(v.fullyQualifiedName()) && !seenFirstTime.containsKey(v)) {
                                seenFirstTime.put(v, index);
                            }
                        }
                    }
                }
                return false;
            }
            if (e instanceof CommaExpression ce) {
                for (Expression comma : ce.expressions()) {
                    comma.visit(this);
                }
                return false;
            }
            return true;
        }

        private void processRecordPattern(RecordPattern recordPattern, String scope) {
            if (recordPattern.localVariable() != null) {
                LocalVariable lv = recordPattern.localVariable();
                seenFirstTime.put(lv, index);
                assignedAdd(lv);
                restrictToScope.put(lv, scope);
            } else if (recordPattern.recordType() != null) {
                for (RecordPattern rp : recordPattern.patterns()) {
                    processRecordPattern(rp, scope);
                }
            }
        }

        private void handleInnerClass(TypeInfo innerClass) {
            VariableInfoMap variableInfoMap = ensureLocalVariableNamesOfEnclosingType(innerClass);
            if (!prepAnalyzer.options.doNotRecurseIntoAnonymous()) {
                prepAnalyzer.doType(innerClass);
            }

            Set<FieldInfo> localFields = new HashSet<>(innerClass.fields());
            Set<TypeInfo> typeHierarchy = new HashSet<>();
            typeHierarchy.add(innerClass);
            typeHierarchy.addAll(innerClass.superTypesExcludingJavaLangObject());
            typeHierarchy.add(runtime.objectTypeInfo());
            innerClass.superTypesExcludingJavaLangObject().forEach(st -> localFields.addAll(st.fields()));
            innerClass.fields().forEach(f -> {
                if (f.initializer() != null && !f.initializer().isEmpty()) {
                    copyReadsFromAnonymousMethod(f.analysisOfInitializer(), localFields, typeHierarchy,
                            variableInfoMap);
                }
            });
            innerClass.constructorAndMethodStream()
                    .forEach(mi -> copyReadsFromAnonymousMethod(mi, localFields, typeHierarchy,
                            variableInfoMap));
        }
/*
        // This annotation only exists here through @Modified("...") annotations; not through analysis, which comes later
        private void copyModifiedComponentsMethod(MethodInfo methodInfo, Expression object) {
            Value.VariableBooleanMap modifiedComponents = methodInfo.analysis()
                    .getOrDefault(PropertyImpl.MODIFIED_COMPONENTS_METHOD, ValueImpl.VariableBooleanMapImpl.EMPTY);
            modifiedComponents.map().keySet().forEach(v -> {
                if (v instanceof FieldReference fr) {
                    FieldReference newFr = runtime.newFieldReference(fr.fieldInfo(), object, fr.parameterizedType());
                    markRead(newFr);
                }
            });
        }*/

        /*
         CodeLaser/maddi#94: a lambda's write THROUGH a captured holder -- a field or an array element of a local of this method, as
         Kotlin's `var n; xs.forEach { n++ }` is `n.element++` on a Ref holder -- is an assignment at the statement that
         creates the lambda. (A lambda cannot assign the local itself; that is Java's rule, and kotlinc's holder is how
         Kotlin keeps to it.)
         */
        private void copyHolderWritesFromLambda(MethodInfo lambdaMethod, VariableInfoMap closure) {
            if (lambdaMethod.methodBody() == null) return;
            lambdaMethod.methodBody().visit(e -> {
                if (e instanceof Assignment a) {
                    Variable target = a.variableTarget();
                    if ((target instanceof FieldReference || target instanceof DependentVariable)
                        && Util.primary(target) instanceof LocalVariable lv && closure.contains(lv.fullyQualifiedName())) {
                        assignedAdd(target);
                    }
                }
                return true;
            });
        }

        private VariableInfoMap ensureLocalVariableNamesOfEnclosingType(TypeInfo anonymousClass) {
            VariableInfoMap stored = anonymousClass.analysis().getOrNull(VARIABLES_OF_ENCLOSING_METHOD,
                    VariableInfoMap.class);
            if (stored == null) {
                Set<String> set = allKnownLocalVariableNames();
                VariableInfoMap variableInfoMap = new VariableInfoMap(set, currentVariableData);
                anonymousClass.analysis().set(VARIABLES_OF_ENCLOSING_METHOD, variableInfoMap);
                return variableInfoMap;
            }
            return stored;
        }

        /*
         The locals a lambda or class created here may read: those known before this statement, and those the method
         being analysed may read from ITS enclosing method, when it is itself a lambda or an anonymous class. A lambda
         nested in a lambda's body has no statement before it in that body, so without the enclosing closure it knew
         no local at all, and its read of one was dropped (TestLambda.nestedLambdaReadsTheEnclosingMethodsLocal).
         */
        private Set<String> allKnownLocalVariableNames() {
            Set<String> names = new HashSet<>();
            if (previousVariableData != null) {
                previousVariableData.variableInfoContainerStream()
                        .map(VariableInfoContainer::bestCurrentlyComputed)
                        .filter(vi -> vi != null && !localComponents(vi.variable()).isEmpty())
                        .map(vi -> vi.variable().fullyQualifiedName())
                        .forEach(names::add);
            }
            if (internalVariables != null && internalVariables.closure != null) {
                names.addAll(internalVariables.closure.variableNames());
            }
            return Set.copyOf(names);
        }

        private void copyReadsFromAnonymousMethod(MethodInfo methodInfo,
                                                  Set<FieldInfo> localFields,
                                                  Set<TypeInfo> typeHierarchy,
                                                  VariableInfoMap closure) {
            Statement last = methodInfo.methodBody().lastStatement();
            if (last != null && !last.isSynthetic()) {
                copyReadsFromAnonymousMethod(last.analysis(), localFields, typeHierarchy, closure);
            }
        }

        private void copyReadsFromAnonymousMethod(PropertyValueMap analysis,
                                                  Set<FieldInfo> localFields,
                                                  Set<TypeInfo> typeHierarchy,
                                                  VariableInfoMap closure) {
            VariableData vd = analysis.getOrNull(VariableDataImpl.VARIABLE_DATA, VariableDataImpl.class);
            // null when the inner type's body was not analyzed (e.g. options.doNotRecurseIntoAnonymous()): there
            // is no variable data to copy enclosing-variable reads from, so there is nothing to do
            if (vd == null) return;
            vd.variableInfoStream().forEach(vi -> {
                Variable v = vi.variable();
                boolean accept = acceptForCopy(v, localFields, typeHierarchy, closure);
                if (accept && !vi.reads().isEmpty()) {
                    markRead(v);
                }
            });
        }

        private static boolean acceptForCopy(Variable v,
                                             Set<FieldInfo> localFields,
                                             Set<TypeInfo> typeHierarchy,
                                             VariableInfoMap closure) {
            if (v instanceof LocalVariable) {
                return closure.contains(v.fullyQualifiedName());
            }
            if (v instanceof ParameterInfo pi) {
                return !typeHierarchy.contains(pi.methodInfo().typeInfo());
            }
            if (v instanceof This thisVar) {
                return !typeHierarchy.contains(thisVar.typeInfo());
            }
            if (v instanceof ReturnVariable) {
                return false;
            }
            if (v instanceof FieldReference fr) {
                return !localFields.contains(fr.fieldInfo())
                       && (fr.scopeVariable() == null || acceptForCopy(fr.scopeVariable(), localFields, typeHierarchy, closure));
            }
            if (v instanceof DependentVariable dv) {
                return (dv.arrayVariable() == null || acceptForCopy(dv.arrayVariable(), localFields, typeHierarchy, closure))
                       && (dv.indexVariable() == null || acceptForCopy(dv.indexVariable(), localFields, typeHierarchy, closure));
            }
            throw new UnsupportedOperationException();
        }

        // an assignment that the CST does not spell as one (ByReference): the variable, and its scopes read, as the
        // target of an Assignment
        private void assignedByReference(Variable variable) {
            assignedAdd(variable);
            if (variable instanceof DependentVariable dv) {
                dv.indexExpression().visit(this);
                dv.arrayExpression().visit(this);
                if (dv.arrayVariable() != null) markRead(dv.arrayVariable());
                if (dv.indexVariable() != null) markRead(dv.indexVariable());
            } else if (variable instanceof FieldReference fr) {
                fr.scope().visit(this);
            }
        }

        private void markRead(Variable v) {
            read.computeIfAbsent(v, vv -> new ArrayList<>()).add(index);
            if (!knownVariableNames.contains(v.fullyQualifiedName()) && !seenFirstTime.containsKey(v)) {
                seenFirstTime.put(v, index);
            }
        }

        /*
            create local variables 'YYY y = x' for every sub-expression x instanceof YYY y

            the scope of the variable is determined as follows:
            (1) if the expression is an if-statement, without else: pos = then block, neg = rest of current block
            (2) if the expression is an if-statement with else: pos = then block, neg = else block
            (3) otherwise, only the current expression is accepted (we set to then block)
            ==> positive: always then block
            ==> negative: either else or rest of block
        */

        private String computePatternVariableScope() {
            boolean isNegative = (inNegative % 2) == 1;
            String stmtIndex = statement.source().index();
            if (statement instanceof IfElseStatement ie) {
                if (isNegative) {
                    if (ie.elseBlock().isEmpty()) {
                        // rest of the current block
                        return Util.beyond(stmtIndex);
                    }
                    return stmtIndex + ".1.0";
                }
            }
            // then block, or restrict to current statement
            return stmtIndex + ".0.0";
        }

        public Visitor withIndex(String s) {
            this.index = s;
            return this;
        }
    }
}
