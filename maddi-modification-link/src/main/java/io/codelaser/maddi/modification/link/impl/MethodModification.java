package io.codelaser.maddi.modification.link.impl;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.expression.Expression;
import io.codelaser.maddi.cst.api.expression.Lambda;
import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.expression.MethodReference;
import io.codelaser.maddi.cst.api.expression.TypeExpression;
import io.codelaser.maddi.cst.api.expression.VariableExpression;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeParameter;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.translate.TranslationMap;
import io.codelaser.maddi.modification.common.FunctionTypes;
import io.codelaser.maddi.modification.common.defaults.InheritedModification;
import io.codelaser.maddi.modification.common.AnalysisHelper;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.DependentVariable;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.This;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.link.impl.translate.VariableTranslationMap;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.VariableCauses;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;
import io.codelaser.maddi.modification.prepwork.variable.Stage;
import io.codelaser.maddi.modification.prepwork.variable.VariableData;

/**
 * @param currentMethod           the method whose body contains {@code mc}
 * @param throughPassedFunction   receives (parameter, entry) when a parameter of {@code currentMethod} is handed to
 *                                one of its own functional parameters: recorded instead of marked modified, see
 *                                {@link PassedFunction}
 * @param dependsOn               receives every method whose verdict this call's modification decision rests on
 *                                beyond the callee itself (the cone rule of {@link ReceiverLevel}), for the worklist
 */
public record MethodModification(Runtime runtime, VariableData variableData, Stage stage, MethodCall mc,
                                 MethodInfo currentMethod,
                                 BiConsumer<ParameterInfo, String> throughPassedFunction,
                                 Consumer<MethodInfo> dependsOn,
                                 BiConsumer<ParameterInfo, MethodInfo> receiverOfHintedBelow) {

    /** Without recording {@link InheritedModification#RECEIVER_OF_HINTED_BELOW}. */
    public MethodModification(Runtime runtime, VariableData variableData, Stage stage, MethodCall mc,
                              MethodInfo currentMethod, BiConsumer<ParameterInfo, String> throughPassedFunction,
                              Consumer<MethodInfo> dependsOn) {
        this(runtime, variableData, stage, mc, currentMethod, throughPassedFunction, dependsOn, null);
    }

    /*
     Gate NOPARAMETERRECEIVER: a parameter that is the receiver of a HINTED_BELOW method is not carried to the caller
     (CodeLaser/maddi-mod#178, InheritedModification.RECEIVER_OF_HINTED_BELOW).
     */
    public static final boolean NO_PARAMETER_RECEIVER = Gate.isSet("NOPARAMETERRECEIVER");

    private static final Logger LOGGER = LoggerFactory.getLogger(MethodModification.class);
    // gate NOELEMENTFUNCTION: a function handed the receiver's elements by a library callee does not modify them (#99)
    public static final boolean NO_ELEMENT_FUNCTION = Gate.isSet("NOELEMENTFUNCTION");

    /**
     * The variables this call modifies, and among them those whose objects are modified only in their hidden content
     * (CodeLaser/maddi-mod#25): the argument to a parameter that is structurally unmodified yet modified, the receiver
     * of a method that is structurally non-modifying yet modifying, the callee's own deep-only modifications
     * translated into this scope. A variable is deep-only when every reason to mark it is.
     */
    /**
     * @param notByVerdict the variables marked for another reason than the callee's own verdict (the receiver mark,
     *                     the summary's modified set): a parameter's verdict, a function handed the elements. Their
     *                     cause is the calling method, not the callee: an abstract callee's method verdict, which
     *                     AbstractMethodAnalyzerImpl folds over its implementations, does not decide them
     *                     (LinkComputerImpl.MODIFICATION_CAUSES).
     */
    /**
     * @param verdictCauses #224: for a variable marked by the callee's verdict, the methods that verdict rests on
     *                      (the callee's Util.VARIABLE_CAUSES, else the callee); empty under NOVARIABLECAUSES
     */
    /**
     * @param slotOnly #224: the receiver, when the call modifies only its own fields and its summary names every
     *                 other object it modifies (slotOnlyReceiver)
     */
    public record Modified(Set<Variable> all, Set<Variable> deepOnly, Set<Variable> notByVerdict,
                           Map<Variable, Set<MethodInfo>> verdictCauses, Set<Variable> slotOnly) {
        public Set<Variable> deepOnlyAmong(Set<Variable> variables) {
            Set<Variable> result = new HashSet<>(variables);
            result.retainAll(deepOnly);
            return result;
        }
    }

    /** Collects the two sets of {@link Modified} as the four recording sites of {@link #go} find them. */
    private static class Collector {
        private final Set<Variable> structural = new HashSet<>();
        private final Set<Variable> deepOnlyCandidates = new HashSet<>();
        private final Set<Variable> notByVerdict = new HashSet<>();
        private final Map<Variable, Set<MethodInfo>> verdictCauses = new HashMap<>();
        private final Set<Variable> slotOnly = new HashSet<>();
        // the recording sites that follow the callee's own verdict set this while they record
        private Set<MethodInfo> byVerdict;

        void add(Variable v, boolean structural) {
            if (structural) this.structural.add(v);
            else this.deepOnlyCandidates.add(v);
            if (byVerdict == null) notByVerdict.add(v);
            else if (!Util.NO_VARIABLE_CAUSES) verdictCauses.computeIfAbsent(v, _ -> new HashSet<>()).addAll(byVerdict);
        }

        /** The variable and its scopes, which hold it as (part of) their accessible content: the same kind. */
        void addWithScopes(Variable v, boolean structural) {
            Util.modifiedVariableAndScopes(v).forEach(x -> add(x, structural));
        }

        void addWithScopesByVerdict(Variable v, boolean structural, Set<MethodInfo> causes) {
            byVerdict = causes;
            addWithScopes(v, structural);
            byVerdict = null;
        }

        Modified build() {
            Set<Variable> all = new HashSet<>(structural);
            all.addAll(deepOnlyCandidates);
            Set<Variable> deepOnly = new HashSet<>(deepOnlyCandidates);
            deepOnly.removeAll(structural);
            Set<Variable> slot = new HashSet<>(slotOnly);
            slot.removeAll(notByVerdict);
            slot.removeAll(deepOnly);
            return new Modified(all, deepOnly, notByVerdict, verdictCauses, slot);
        }
    }

    /*
     @Modified(downcast = true, downcastTo = {..}) put to use (Bart, 2026-12-13), the engine's half; the reachability
     pass has the same rule (ShadowModificationPass.downcastExcludes, one gate for both). A parameter declared
     java.lang.Object has no modification surface: the callee modifies it only after a downcast, to the types
     DOWNCAST_PARAMETER records for the parameter itself ('void m(Object o) { ((List) o).add(1); }': List). An
     argument whose static type cannot be cast to any of them ('m(stringBuilder)', a final class that is no List) is
     not modified by the call; one that can (a List, an Object, a type parameter, an interface, an open class when the
     target is an interface) still is. Gate NODOWNCASTTO.
     */
    private static final boolean NO_DOWNCAST_TO = Gate.isSet("NODOWNCASTTO");

    public static boolean downcastExcludes(ParameterInfo pi, List<Expression> argumentExpressions) {
        if (NO_DOWNCAST_TO || pi.isVarArgs() || pi.index() >= argumentExpressions.size()
            || !pi.parameterizedType().isJavaLangObject()) {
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
        TypeInfo a = argType == null || argType.arrays() > 0 || argType.isTypeParameter() ? null : argType.typeInfo();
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

    public Modified go(Variable objectPrimary, List<Result> params, MethodLinkedVariables methodLinkedVariables) {
        return go(objectPrimary, params, methodLinkedVariables,
                mc.methodInfo().isConstructor()
                        ? bodyModifies(methodLinkedVariables) : pi -> true);
    }

    /*
     A constructor called, by 'new' or by 'super(..)' / 'this(..)', modifies an argument only where its body modifies
     the parameter: one in its summary's modified set. Its verdict also counts what later methods do through a field
     the parameter is stored in, and the links of the object carry that already. Applied at 'super(base)' with
     'Assembled(Chrono base) { this.base = base; }', base @Modified through a field modified elsewhere, the verdict put
     base into the modified set of Limit's constructor, and 'new Limit(getBase().withZone(z), low)' then modified
     Limit.withZone's own object (TestAbstractMethodLoopThroughCopy, #218).
     */

    public static java.util.function.Predicate<ParameterInfo> bodyModifies(MethodLinkedVariables summary) {
        return pi -> summary.modified().stream().anyMatch(v -> Util.primary(v) == pi);
    }

    /**
     * As {@link #go(Variable, List, MethodLinkedVariables)}, with the parameter part restricted to the parameters
     * {@code parameterPart} accepts (a constructor call: only those its body modifies, ExpressionVisitor).
     */
    public Modified go(Variable objectPrimary, List<Result> params, MethodLinkedVariables methodLinkedVariables,
                       java.util.function.Predicate<ParameterInfo> parameterPart) {
        Collector modified = new Collector();
        MethodInfo methodInfo = mc.methodInfo();
        // The RECEIVER carries @IgnoreModifications: the author has declared that whatever this object does is
        // not their modification. That must cover what it does to the ARGUMENTS it is handed, not only the
        // object itself -- `f.apply(this._1, this._2)` must not mark `this._1` modified when `f` is disclaimed.
        // Without this, the disclaimer reached only the receiver (just below), while the decision about
        // arguments was taken solely from the CALLEE's declared parameters -- for a functional interface that is
        // java.util.function.Function.apply(@Modified T t) in the JDK hints, which nothing at the call site can
        // influence. Measured on vavr 2026-09-22: @IgnoreModifications on all five of io.vavr.Tuple2's function
        // parameters set the six ignoreModsParameter properties and changed nothing else, because of exactly
        // this. The codebase's own motivating example, Element.visit(@IgnoreModifications Predicate p) calling
        // p.test(this), has the same shape and worked only because Predicate.test's ARGUMENT was moved to
        // @NotModified on 2026-07-23 -- fixed on the callee side because the receiver's disclaimer did not reach.
        boolean receiverDisclaimed = objectPrimary != null
                                     && Util.variableAndScopes(objectPrimary).anyMatch(Variable::isIgnoreModifications);
        // the static type of the receiver EXPRESSION (a cast counts), for the receiver rules (ReceiverLevel)
        ParameterizedType receiverType = mc.object() == null ? null : mc.object().parameterizedType();
        boolean receiverExcused = false;
        /*
         #127: a call back into the current recursion. Its verdicts are the cycle's own, and while undecided they read
         as modifying, which the cycle then sustains: 'parameters.getFirst().bestTypeInfo()' in a read-only recursive
         bestTypeInfo() made 'parameters' modified once List.getFirst kept its summary. An undecided in-recursion
         verdict marks nothing; a decided FALSE (the body modifies directly) marks when the worklist recomputes.
         */
        boolean inRecursion = currentMethod != null
                              && ExpressionVisitor.inRecursion(currentMethod, methodInfo);
        // the decision rests on the callee's verdict: recompute this method when it changes (worklist)
        if (inRecursion) dependsOn.accept(methodInfo);
        boolean forCaller = !receiverDisclaimed && STORED_TO_FUNCTION && throughPassedFunction != null
                            && objectPrimary instanceof ParameterInfo own && own.methodInfo() == currentMethod
                            && callersFunctionsOnElements(own);
        if (objectPrimary != null && !methodInfo.isFinalizer()
            && !(inRecursion && methodInfo.analysis().getOrNull(PropertyImpl.NON_MODIFYING_METHOD,
                ValueImpl.BoolImpl.class) == null)) {
            // a hint on the receiver's type for a method it only inherits (CodeLaser/maddi-mod#178)
            // ... or on the type of a value the receiver variable holds; an override's verdict read counts as consumed
            MethodInfo modifier = InheritedModification.receiverModifier(methodInfo, mc.object(), currentMethod,
                    dependsOn);
            boolean hintedBelow = modifier != null;
            // whether it is structural: the modifying override's, when it decides
            MethodInfo structuralFrom = methodInfo.isModifying() || modifier == null ? methodInfo : modifier;
            if (!hintedBelow && !receiverDisclaimed) recordParameterReceiver(methodInfo, mc.object());
            if ((methodInfo.isModifying() || hintedBelow) && !methodInfo.isIgnoreModification()) {
                if (forCaller && structuralFrom.isStructurallyNonModifying()) {
                    // 'l.forEach(f)': the elements only, by our caller's function (#349)
                    LOGGER.debug("Elements of {} handed to a function of the caller by {}", objectPrimary, methodInfo);
                } else if (receiverExcused(objectPrimary, receiverType, methodInfo)) {
                    receiverExcused = true;
                } else {
                    LOGGER.debug("Mark object primary {} as modified by {}", objectPrimary, methodInfo);
                    // structurally non-modifying (a method touching only the elements of its receiver): deep-only
                    modified.addWithScopesByVerdict(objectPrimary, !structuralFrom.isStructurallyNonModifying(),
                            methodInfo.isModifying() && !selfCall(methodInfo) ? receiverCauses(methodInfo)
                                    : Set.of(structuralFrom));
                    if (!hintedBelow && slotOnlyReceiver(objectPrimary, methodInfo, methodLinkedVariables)) {
                        modified.slotOnly.add(objectPrimary);
                    }
                }
            }
        }
        // the receiver is one of OUR functional parameters and this is its SAM: what it does to its arguments
        // depends on the function our caller passes (PassedFunction)
        ParameterInfo functionalReceiver = objectPrimary instanceof ParameterInfo fp
                                           && fp.methodInfo() == currentMethod
                                           && PassedFunction.sam(methodInfo)
                                           && PassedFunction.functional(fp) ? fp : null;
        Set<Variable> recordedThroughPassedFunction = new HashSet<>();
        // the callee's parameters whose argument was marked as a whole object, with that argument (#242)
        Map<ParameterInfo, Variable> markedArguments = new HashMap<>();
        if (!receiverDisclaimed) {
            for (ParameterInfo pi : methodInfo.parameters()) {
                if (!parameterPart.test(pi)) continue;
                // an unmodified parameter with entries: it, or an element of it, reaches a function (PassedFunction)
                boolean throughOnly = !pi.isModified() && !pi.isVarArgs() && PassedFunction.hasEntries(pi);
                if (inRecursion && pi.analysis().getOrNull(PropertyImpl.UNMODIFIED_PARAMETER,
                        ValueImpl.BoolImpl.class) == null) {
                    continue; // #127: undecided in the recursion, see above
                }
                if ((!pi.isModified() && !throughOnly) || pi.isIgnoreModifications()
                    || parameterExcusedByCone(pi, receiverType)) {
                    continue;
                }
                if (downcastExcludes(pi, mc.parameterExpressions())) {
                    LOGGER.debug("Argument {} of {} not modified: it cannot be any of the downcast types", pi.index(),
                            methodInfo);
                    continue;
                }
                // deep-modified but structurally unmodified (its elements are modified, it is not): deep-only
                boolean structural = !pi.isStructurallyUnmodified();
                if (pi.isVarArgs()) {
                    for (int i = methodInfo.parameters().size() - 1; i < mc.parameterExpressions().size(); i++) {
                        Result rp = params.get(i);
                        handleModifiedParameter(mc.parameterExpressions().get(i), rp, modified, structural);
                    }
                    continue;
                }
                Result rp = params.get(pi.index());
                Expression argument = mc.parameterExpressions().get(pi.index());
                PassedFunction.Effect effect = PassedFunction.effectAtCallSite(pi, mc.parameterExpressions());
                if (effect == PassedFunction.Effect.UNMODIFIED) {
                    LOGGER.debug("Argument {} of {} not modified: the function passed leaves it alone", pi.index(),
                            methodInfo);
                } else if (effect != null) {
                    // the callee hands the argument (ANY) or only its elements (ELEMENTS) to functions we pass, and
                    // one of them may modify it; when those are our own functional parameters, passed on, the entries
                    // become ours, for our caller to resolve
                    if ((throughPassedFunction == null || !forward(pi, rp))
                        && !PassedFunction.onlyThroughDisclaimed(pi, mc.parameterExpressions(), currentMethod)) {
                        handleModifiedParameter(argument, rp, modified, effect == PassedFunction.Effect.ANY);
                    }
                } else if (functionalReceiver != null && throughPassedFunction != null
                           && rp.links() != null && rp.links().isEmpty()
                           && rp.links().primary() instanceof ParameterInfo ownParameter
                           && ownParameter.methodInfo() == currentMethod) {
                    // our parameter is the SAM's argument: not modified here, whatever this function does to it is
                    // for our caller to resolve (CodeLaser/maddi-mod#69)
                    throughPassedFunction.accept(ownParameter,
                            PassedFunction.entry(functionalReceiver.index(), pi.index()));
                    recordedThroughPassedFunction.add(ownParameter);
                } else {
                    // ... and the same for an element of our parameter (CodeLaser/maddi-mod#67)
                    Set<ParameterInfo> elementOf = functionalReceiver == null || throughPassedFunction == null
                            ? Set.of() : PassedFunction.elementOf(rp.links(), variableData, stage, currentMethod);
                    if (elementOf.isEmpty() && functionalReceiver != null && storedObject(argument, rp)) {
                        recordedThroughPassedFunction.add(rp.links().primary());
                    } else if (elementOf.isEmpty()) {
                        if (handleModifiedParameter(argument, rp, modified, structural, modifiedThroughDowncast(pi))) {
                            markedArguments.put(pi, rp.links().primary());
                        }
                    } else {
                        for (ParameterInfo owner : elementOf) {
                            throughPassedFunction.accept(owner,
                                    PassedFunction.elementEntry(functionalReceiver.index(), pi.index()));
                        }
                        recordedThroughPassedFunction.add(rp.links().primary());
                    }
                }
            }
        }
        if (DISCLAIMED_FUNCTION && receiverDisclaimed && functionalReceiver != null && throughPassedFunction != null) {
            passedToDisclaimedFunction(functionalReceiver, params, parameterPart);
        }
        if (!receiverDisclaimed) parameterReceivers(params, modified);
        if (!receiverDisclaimed && objectPrimary != null && !NO_ELEMENT_FUNCTION
            && handsElementsToModifyingFunction(mc)) {
            // the receiver's elements are modified by the function they are handed to: its hidden content, deep-only
            LOGGER.debug("Elements of {} modified by the function passed to {}", objectPrimary, methodInfo);
            // a deep function's verdict decides the mark: the function is its only cause (#310)
            modified.byVerdict = deepCauses(elementFunctions(mc));
            modified.addWithScopes(objectPrimary, false);
            for (Variable holder : structuralHolders(objectPrimary, handedElementTypes(objectPrimary))) {
                modified.add(holder, true);
            }
            modified.byVerdict = null;
        }
        if (!receiverDisclaimed && !NO_ELEMENT_FUNCTION) {
            for (int i : argumentsWithModifiedElements(mc)) {
                Variable container = i < params.size() && params.get(i) != null && params.get(i).links() != null
                        ? params.get(i).links().primary() : null;
                if (container == null || container.isIgnoreModifications()) continue;
                LOGGER.debug("Elements of {} modified by the function passed to {}", container, methodInfo);
                Expression containerExpression = mc.parameterExpressions().get(i);
                modified.byVerdict = deepCauses(staticElementFunctions(mc).stream()
                        .filter(f -> f.container() == containerExpression).toList());
                modified.addWithScopes(container, false);
                for (Variable holder : structuralHolders(container, handedElementTypes(container))) {
                    modified.add(holder, true);
                }
                modified.byVerdict = null;
            }
        }
        // the same reasoning for the callee's OWN propagated modifications: if none of this call's effects are
        // the author's, that includes the ones the callee's body performs on variables translated into our scope
        // MethodLinkedVariables.isEmpty() looks at the links only: a summary with no links and a modified set (a void
        // method without parameters modifying a field's object, 'fix() { p.set(i); }': this, this.p) is not empty
        // here (CodeLaser/maddi-mod#150, the fixpoint's mkV).
        boolean calleeHasEffects = !methodLinkedVariables.isEmpty() || !methodLinkedVariables.modified().isEmpty();
        // and a disclaimed CALLEE (@IgnoreModifications on the method): its callers do not count a call to it, so
        // neither what its body does to its receiver's fields ('this.cache' of a lookup filling an array cache). The
        // receiver itself was spared above; with the summary's 'this.cache' the caller was marked all the same
        // (TestIgnoreModificationsArrayField, MethodAnnotated.year).
        boolean calleeDisclaimed = methodInfo.isIgnoreModification();
        if (!receiverDisclaimed && !calleeDisclaimed && calleeHasEffects
            && (objectPrimary != null || !markedArguments.isEmpty())) {
            VariableTranslationMap vtm = new VariableTranslationMap(runtime);
            if (objectPrimary != null) {
                vtm.put(runtime.newThis(methodInfo.typeInfo().asParameterizedType()), objectPrimary);
            }
            markedArguments.forEach(vtm::put);
            if (objectPrimary != null) {
                // the callee's body reaches its supertypes' code: their 'this' is the same object (#126)
                for (var superType : methodInfo.typeInfo().superTypesExcludingJavaLangObject()) {
                    vtm.put(runtime.newThis(superType.asParameterizedType()), objectPrimary);
                }
            }
            TranslationMap tm = vtm;
            // keyed in the callee's terms ('this.chrono'); the summary here may be translated onto the receiver already
            Map<Variable, Set<MethodInfo>> calleeCauses = new HashMap<>();
            // a self call: the stored causes are this computation's own previous result; see selfCall
            (selfCall(methodInfo) ? VariableCauses.EMPTY
                    : methodInfo.analysis().getOrDefault(Util.VARIABLE_CAUSES, VariableCauses.EMPTY)).map().forEach((k, c) -> {
                calleeCauses.put(k, c);
                calleeCauses.putIfAbsent(tm.translateVariableRecursively(k), c);
            });
            for (Variable mv : methodLinkedVariables.modified()) {
                Variable translated = tm.translateVariableRecursively(mv);
                // the SAM's own summary says its argument is modified: for a recorded parameter, that is the same
                // conditional modification, not a second one
                if (recordedThroughPassedFunction.contains(translated)) continue;
                // the receiver rules excused the object: the callee's own claim on its 'this' (a shallow summary
                // of an abstract callee claims exactly the union verdict) is the same claim, not a second one
                if (receiverExcused && Util.variableAndScopes(translated).anyMatch(objectPrimary::equals)) continue;
                // #242: a part of one of the callee's parameters ('b.lines' of 'fill(Box b)'), onto that part of
                // the argument. The argument is ours, whether the caller's variable data knows the part or not
                // (a temporary for 'new Box(a)' has none): the caller's variables linked through it are reached
                // from there. The whole parameter was marked above; an untranslated parameter never enters.
                boolean partOfMarkedArgument = !translated.equals(mv) && root(mv) instanceof ParameterInfo rpi
                                               && markedArguments.containsKey(rpi) && !mv.equals(rpi);
                if (objectPrimary == null && !partOfMarkedArgument) continue; // a static callee: as before
                if (partOfMarkedArgument || inCallerScope(translated, translated.equals(mv))) {
                    LOGGER.debug("Propagated modification to {}", translated);
                    Set<MethodInfo> causes = calleeCauses.get(mv);
                    if (causes == null) causes = calleeCauses.get(translated);
                    modified.addWithScopesByVerdict(translated, !methodLinkedVariables.deepOnlyModified().contains(mv),
                            causes == null || causes.isEmpty() ? Set.of(methodInfo) : causes);
                }
            }
        }
        return modified.build();
    }

    /*
     CodeLaser/maddi-mod#126. The callee's modified set enters ours after translating the callee's 'this', and that of
     each of its supertypes (the code it inherits or calls with 'super'), onto the receiver. What translation leaves
     unchanged entered as it was, meant for static state. But a summary also carries the parameters of the callee and
     of its own callees, and, from deep in those callees, a 'this' of an unrelated type. The parameters only repeat what
     those methods' own summaries claim, but in a call cycle they did harm (NO_FOREIGN_PARAMETER below). A foreign
     'this' does too: jenkins' BuildStepCompatibilityLayerTest.testPerform()
     took 'this.§$' from BuildStepCompatibilityLayer's overloads, the shadow pass read it as the test instance, and a
     method that only uses locals was reported modifying. So a variable rooted in a 'this' enters only for the
     caller's own type or a type enclosing it (an inner class modifying its outer instance), or a supertype of
     either. Other roots as before.
     */

    /*
     #224: the call modifies its receiver in its own fields, and names what else it modifies: a source method with a
     body, whose summary has its own 'this' modified structurally (not deep-only), on a receiver of a concrete type of
     the source. What it does to the objects its fields hold is in the summary as 'this.f', translated onto the
     receiver's fields and marked there; the receiver's own mark then concerns its fields only, and a variable that
     shares objects with it ('x ≈ m', m a copy of x) is not modified through it
     (WriteLinksAndModification.slotOnlyShares).
     */

    private boolean slotOnlyReceiver(Variable objectPrimary, MethodInfo callee, MethodLinkedVariables mlv) {
        if (mlv == null || !callee.isModifying() || callee.isAbstract()
            || callee.methodBody() == null || callee.methodBody().isEmpty()
            || callee.typeInfo().compilationUnit().externalLibrary()
            || callee.analysis().getOrNull(PropertyImpl.NON_MODIFYING_METHOD, ValueImpl.BoolImpl.class) == null) {
            return false;
        }
        // the summary as the call site has it is translated onto the receiver already; the callee's own form otherwise
        Variable calleeThis = runtime.newThis(callee.typeInfo().asParameterizedType());
        Variable self = mlv.modified().contains(objectPrimary) ? objectPrimary
                : mlv.modified().contains(calleeThis) ? calleeThis : null;
        if (self == null || mlv.deepOnlyModified().contains(self)) return false;
        ParameterizedType pt = objectPrimary.parameterizedType();
        TypeInfo best = pt == null ? null : pt.bestTypeInfo();
        return best != null && pt.typeParameter() == null && pt.arrays() == 0 && !best.isAbstract()
               && !best.compilationUnit().externalLibrary();
    }

    /*
     A call of the method being computed (a recursive method): its stored causes are the result of this method's
     previous computation, so read back as a callee's, a cause that entered once sustained itself. A seeded analysis
     computed fernflower's Statement.buildContinueSet ('st.buildContinueSet()' over this.stats) while getBasichead was
     still undecided, hence modifying: getBasichead entered this.stats' causes and stayed, where the cold run, with
     getBasichead decided first, never had it; the early cutoff saw the causes move and fell back to the cold analysis
     (TestIncrementalFernflower, slowTest gate 50305724171). The method itself is the cause of a self call, as for a
     callee not computed yet; its own causes come from its own statements. Gate NOSELFCALLCAUSES.
     */
    private static final boolean NO_SELF_CALL_CAUSES = Gate.isSet("NOSELFCALLCAUSES");

    private boolean selfCall(MethodInfo callee) {
        return !NO_SELF_CALL_CAUSES && callee == currentMethod;
    }

    // #224: what the callee's modification of its receiver rests on, its own MODIFICATION_CAUSES; the callee when
    // it has none (abstract, a library method, not computed yet)
    private static Set<MethodInfo> receiverCauses(MethodInfo callee) {
        Value.SetOfMethodInfo causes = callee.analysis().getOrDefault(Util.MODIFICATION_CAUSES,
                ValueImpl.SetOfMethodInfoImpl.EMPTY);
        if (Util.NO_VARIABLE_CAUSES || causes.isEmpty()) return Set.of(callee);
        Set<MethodInfo> set = new HashSet<>();
        causes.methodInfoSet().forEach(set::add);
        return set;
    }

    // the caller's own object, or the outer instance of an enclosing type, seen through any of their supertypes
    private boolean ownThis(This thisVar) {
        for (TypeInfo t = currentMethod.typeInfo(); t != null; t = t.enclosingType()) {
            if (t == thisVar.typeInfo() || t.superTypesExcludingJavaLangObject().contains(thisVar.typeInfo())) {
                return true;
            }
        }
        return false;
    }

    /*
     A parameter of another method in the callee's modified set is not the caller's: what the callee does to its own
     parameters reaches the caller through the argument (handleModifiedParameter, on the parameter's verdict). Entered
     as it was, it travelled up the call graph, and in a cycle back to its own method as a direct modification, which
     then sustained itself: Polly's ReloadableComponent.TryRegisterOnReload registers a callback that calls Reload(),
     which calls TryRegisterOnReload; its read-only 'reloadTokens' was modified or not by the order the methods were
     analysed in. The caller's own parameters stay, and those of a method enclosing it (a lambda's captured parameter).
     */

    private boolean ownParameter(ParameterInfo pi) {
        for (MethodInfo m = currentMethod; m != null; m = m.typeInfo().nearestEnclosingMethod()) {
            if (pi.methodInfo() == m) return true;
        }
        return false;
    }

    /*
     CodeLaser/maddi-mod#242. The callee's modified set names the parts of its parameters it modifies ('b.lines' of
     'fill(Box b) { b.add(..) }'). At the call only the argument as a whole object was marked, and a mark on the whole
     does not reach the part the caller's variable is linked through ('$__c0.lines ≡ 0:a' in 'fill(new Box(a))'): 'a'
     stayed unmodified. The parameters whose argument was marked are translated onto their arguments, as the
     callee's 'this' is onto the receiver, for a static callee too. Only the parameters of this callee, only through
     the translation: the rule of 'ownParameter' stands for every parameter left as it was.
     */

    private static Variable root(Variable v) {
        Variable root = v;
        while (true) {
            if (root instanceof FieldReference fr && fr.scopeVariable() != null) {
                root = fr.scopeVariable();
            } else if (root instanceof DependentVariable dv && dv.arrayVariable() != null) {
                root = dv.arrayVariable();
            } else {
                return root;
            }
        }
    }

    private boolean inCallerScope(Variable translated, boolean untranslated) {
        Variable root = root(translated);
        if (root instanceof This thisVar) return ownThis(thisVar);
        if (root instanceof ParameterInfo pi && !ownParameter(pi)) return false;
        return untranslated || variableData != null && variableData.isKnown(translated.fullyQualifiedName());
    }

    /*
    The callee's entries for this argument carry over to our own parameter when every function that may modify is one
    of our functional parameters: as they are when the argument IS our parameter, as element entries when it is an
    element of our parameter. False when they cannot be carried over.
     */
    private boolean forward(ParameterInfo calleeParameter, Result rp) {
        List<String> forwarded = PassedFunction.forwardedEntries(calleeParameter, mc.parameterExpressions(),
                currentMethod);
        if (forwarded == null) return false;
        if (rp.links() != null && rp.links().isEmpty() && rp.links().primary() instanceof ParameterInfo own
            && own.methodInfo() == currentMethod) {
            forwarded.forEach(entry -> throughPassedFunction.accept(own, entry));
            return true;
        }
        Set<ParameterInfo> owners = PassedFunction.elementOf(rp.links(), variableData, stage, currentMethod);
        for (ParameterInfo owner : owners) {
            forwarded.forEach(entry -> throughPassedFunction.accept(owner, PassedFunction.asElementEntry(entry)));
        }
        return !owners.isEmpty();
    }

    /*
    ReceiverLevel: the level rule (the object held cannot be modified; gate RECEIVERLEVEL), then the cone rule (only
    the implementations dispatch selects below the receiver's static type can run, and none of them modifies;
    DispatchCone).
     */
    private boolean receiverExcused(Variable objectPrimary, ParameterizedType receiverType, MethodInfo methodInfo) {
        if (ReceiverLevel.enabled() && ReceiverLevel.immutableObject(objectPrimary, receiverType)) {
            LOGGER.debug("Receiver {} of {} is immutable: not modified", objectPrimary, methodInfo);
            return true;
        }
        Value.Bool cone = ReceiverLevel.coneNonModifying(methodInfo, receiverType, dependsOn);
        if (cone != null && cone.isTrue()) {
            LOGGER.debug("Receiver {} of {}: no modifying implementation in the cone of {}", objectPrimary, methodInfo,
                    receiverType);
            return true;
        }
        return false;
    }

    private boolean parameterExcusedByCone(ParameterInfo pi, ParameterizedType receiverType) {
        Value.Bool cone = ReceiverLevel.coneUnmodifiedParameter(pi, receiverType, dependsOn);
        return cone != null && cone.isTrue();
    }

    private boolean handleModifiedParameter(Expression argument, Result rp, Collector modified, boolean structural) {
        return handleModifiedParameter(argument, rp, modified, structural, false);
    }

    /*
     A hidden-content field handed to a modifying parameter does not modify its holder (road 080, 773d25778): the
     holder knows nothing of a T, so it cannot be the one modifying it. Not when the callee modifies the parameter only
     after a downcast (DOWNCAST_PARAMETER: 'if (o instanceof Disposable d) d.dispose()'): through the cast the code
     knows the object, and the modification is real. 'tryDispose(outcome.result())' left 'this.outcome' unmodified,
     while 'T r = outcome.result(); tryDispose(r)' modified it (Polly, TaskExecution.Outcome).
     */

    public static boolean modifiedThroughDowncast(ParameterInfo pi) {
        Value.VariableToTypeInfoSet casts = pi.analysis().getOrNull(PropertyImpl.DOWNCAST_PARAMETER,
                ValueImpl.VariableToTypeInfoSetImpl.class);
        if (casts == null) return false;
        for (Map.Entry<Variable, Set<TypeInfo>> e : casts.variableToTypeInfoSet().entrySet()) {
            if (e.getKey() instanceof ParameterInfo p && p.equals(pi) && !e.getValue().isEmpty()) return true;
        }
        return false;
    }

    private boolean handleModifiedParameter(Expression argument, Result rp, Collector modified, boolean structural,
                                            boolean throughDowncast) {
        boolean marked = false;
        if (rp.links() != null && rp.links().primary() != null
            && (throughDowncast || !Util.isHiddenContentField(rp.links().primary()))) {
            if (ReceiverLevel.enabled()
                && ReceiverLevel.immutableObject(rp.links().primary(), argument == null ? null : argument.parameterizedType())) {
                LOGGER.debug("Argument primary {} of {} is immutable: not modified", rp.links().primary(), mc.methodInfo());
                if (argument instanceof MethodReference mr) propagateModificationOfObject(modified, mr);
                return false;
            }
            LOGGER.debug("Mark argument primary {} as modified by {}", rp.links().primary(), mc.methodInfo());
            // the LAST of go()'s four modification-recording sites to get this filter (fix C, 2026-09-22): a
            // disclaimed face never implicates its own node, whichever site reaches it. Handing a field that is
            // @IgnoreModifications to a callee's @Modified parameter is the author saying that what the callee
            // does to it is not this type's modification -- exactly what the receiver and propagated sites
            // already honoured. ShadowModificationPass.project() has ALWAYS filtered it here (its FieldReference
            // arm), so before this the two implementations disagreed on the argument site by construction.
            modified.addWithScopes(rp.links().primary(), structural);
            marked = true;
        }
        if (argument instanceof MethodReference mr) {
            propagateModificationOfObject(modified, mr);
        }
        return marked;
    }

    /*
     CodeLaser/maddi-mod#178: our parameter is the receiver of a HINTED_BELOW method that its own type does not decide
     ('void process(Iterable<Path> it) { it.forEach(..); }'): the caller decides, with the type of its argument.
     */
    private void recordParameterReceiver(MethodInfo callee, Expression receiver) {
        if (NO_PARAMETER_RECEIVER || receiverOfHintedBelow == null || callee.isModifying()
            || callee.isIgnoreModification() || !InheritedModification.hintedBelow(callee)) {
            return;
        }
        ParameterInfo own = InheritedModification.parameterReceiver(receiver, currentMethod);
        if (own != null) receiverOfHintedBelow.accept(own, callee);
    }

    /*
     'void each(List<T> list, @IgnoreModifications Consumer<T> f) { for (T t : list) f.accept(t); }': what the function
     does is not a modification by this method, so nothing is marked. What it does to its argument is still for the
     caller that supplies the function (the book's §080): 'each(list, s -> s.setLength(0))' modifies the elements of
     list. So the same entries as for a function that is not disclaimed. CodeLaser/maddi-mod#327, opt-out
     NODISCLAIMEDFUNCTION. Still open: a method that passes a function on together with its field, is modifying unless the
     function is its own parameter and annotated as well, see PassedFunction.onlyThroughDisclaimed. Settable for tests.
     */
    public static boolean DISCLAIMED_FUNCTION = !Gate.isSet("NODISCLAIMEDFUNCTION");

    private void passedToDisclaimedFunction(ParameterInfo function, List<Result> params,
                                            java.util.function.Predicate<ParameterInfo> parameterPart) {
        for (ParameterInfo pi : mc.methodInfo().parameters()) {
            if (!parameterPart.test(pi) || !pi.isModified() || pi.isIgnoreModifications() || pi.isVarArgs()) continue;
            Result rp = params.get(pi.index());
            if (rp == null || rp.links() == null) continue;
            if (rp.links().isEmpty() && rp.links().primary() instanceof ParameterInfo own
                && own.methodInfo() == currentMethod) {
                throughPassedFunction.accept(own, PassedFunction.entry(function.index(), pi.index()));
            } else {
                for (ParameterInfo owner : PassedFunction.elementOf(rp.links(), variableData, stage, currentMethod)) {
                    throughPassedFunction.accept(owner, PassedFunction.elementEntry(function.index(), pi.index()));
                }
            }
        }
    }

    /*
     CodeLaser/maddi-mod#178: the callee's parameters that are receivers of HINTED_BELOW methods. An argument whose
     type (or a value it holds) decides one of them modifying is modified; an argument that is our own parameter, still
     undecided, passes the methods on to our caller.
     */
    private void parameterReceivers(List<Result> params, Collector modified) {
        if (NO_PARAMETER_RECEIVER) return;
        MethodInfo methodInfo = mc.methodInfo();
        for (ParameterInfo pi : methodInfo.parameters()) {
            if (pi.isVarArgs() || pi.index() >= mc.parameterExpressions().size() || pi.isIgnoreModifications()) {
                continue;
            }
            Value.SetOfMethodInfo below = pi.analysis().getOrNull(InheritedModification.RECEIVER_OF_HINTED_BELOW,
                    ValueImpl.SetOfMethodInfoImpl.class);
            if (below == null || below.isEmpty()) continue;
            Expression argument = mc.parameterExpressions().get(pi.index());
            // modified when any method decides, structurally when any deciding one is: independent of the set's order
            boolean decided = false;
            boolean structural = false;
            for (MethodInfo m : below.methodInfoSet()) {
                MethodInfo modifier = InheritedModification.receiverModifier(m, argument, currentMethod, dependsOn);
                if (modifier != null) {
                    decided = true;
                    structural |= !modifier.isStructurallyNonModifying();
                }
            }
            if (decided) {
                LOGGER.debug("Argument {} of {} modified: its type decides a method of {}", pi.index(), methodInfo,
                        below);
                handleModifiedParameter(argument, params.get(pi.index()), modified, structural);
            } else if (receiverOfHintedBelow != null) {
                ParameterInfo own = InheritedModification.parameterReceiver(argument, currentMethod);
                if (own != null) {
                    for (MethodInfo m : below.methodInfoSet()) receiverOfHintedBelow.accept(own, m);
                }
            }
        }
    }

    private void propagateModificationOfObject(Collector modified, MethodReference mr) {
        if ((mr.methodInfo().isModifying()
             || InheritedModification.modifiesReceiver(mr.methodInfo(), mr.scope(), currentMethod, dependsOn))
            && mr.scope() instanceof VariableExpression ve) {
            modified.addWithScopes(ve.variable(), !mr.methodInfo().isStructurallyNonModifying());
        }
    }
    /*
     A library callee that hands its receiver's elements to a function passed to it ('list.forEach(h -> h.touch())',
     Map.forEach, Optional.ifPresent): its functional parameter's type arguments are the receiver type's own type
     parameters (Consumer<? super T> on Iterable<T>), what its hidden content stands for. The independence the hints
     give such a parameter is no guide (HC on Iterable.forEach, plain on ArrayList.forEach and Optional.ifPresent).
     When the function passed modifies its argument, the elements are modified
     (CodeLaser/maddi-mod#99). The loop form ('for (H h : hs) h.touch()') was always seen; a source callee records
     the same through MODIFIED_THROUGH_PASSED_FUNCTION (#67), which a library callee has no body for. Only a lambda or
     a method reference: an opaque function argument is handled where the callee's parameter is modified.
     */
    /*
     Whether the SAM's parameter j is handed one of the receiver's elements: its formal type is a type parameter of the
     functional interface whose argument is one of the receiver's ('BiConsumer<R, ? super T>' in Stream.collect: the
     second parameter is the element, the first the result container the supplier made). A formal type that is no
     plain type parameter of the interface is taken as receiving an element, as before. Without it, collect's
     accumulator '(map, p) -> map.put(p, ..)' modifying its container read as modifying the stream's elements, and the
     owner of the stream's source (CC.deprecated, the dynamic check's 2h). Gate NOSAMELEMENTPARAM.
     */
    private static final boolean NO_SAM_ELEMENT_PARAM = Gate.isSet("NOSAMELEMENTPARAM");

    static boolean receivesElement(ParameterizedType functionalType, MethodInfo sam, int j) {
        if (NO_SAM_ELEMENT_PARAM) return true;
        ParameterizedType formal = sam.parameters().get(j).parameterizedType();
        if (formal.typeParameter() == null || formal.typeParameter().isMethodTypeParameter()
            || formal.typeParameter().getOwner().getLeft() != functionalType.typeInfo()) return true;
        int index = formal.typeParameter().getIndex();
        if (index >= functionalType.parameters().size()) return true;
        return ownerTypeParameter(functionalType.parameters().get(index));
    }

    private static boolean ownerTypeParameter(ParameterizedType typeArgument) {
        return typeArgument.typeParameter() != null && !typeArgument.typeParameter().isMethodTypeParameter();
    }

    /*
     #159, the holder's view, for elements modified by a function they are handed to ('this.lvs.forEach(lv -> lv.sig =
     s)', 'lvs.stream().findFirst().ifPresent(..)'): the container itself is modified in its hidden content, deep-only,
     but a scope whose declared type wrote the element type on its field ('List<LV> lvs' in Z) holds the elements as
     accessible content: modified structurally, as the loop form's holderElementModified has it. fernflower's
     StructLocalVariableTableAttribute.mergeSignatures (the dynamic check's 2a). Gate NOELEMENTFUNCTIONREACH.
     */
    public static final boolean NO_ELEMENT_FUNCTION_REACH = Gate.isSet("NOELEMENTFUNCTIONREACH");

    /** The concrete, mutable type arguments of the variable's type: the elements a function is handed. */
    public static List<ParameterizedType> handedElementTypes(Variable container) {
        if (NO_ELEMENT_FUNCTION_REACH || container == null || container.parameterizedType() == null) return List.of();
        List<ParameterizedType> out = new ArrayList<>();
        for (ParameterizedType arg : container.parameterizedType().parameters()) {
            if (arg.isTypeParameter() || arg.wildcard() != null || arg.bestTypeInfo() == null
                || arg.bestTypeInfo().isJavaLangObject()) continue;
            if (new AnalysisHelper().typeImmutable(arg).isAtLeastImmutableHC()) continue;
            out.add(arg);
        }
        return out;
    }

    /** The scopes of {@code container} (not itself) whose declared type may hold one of the elements accessibly. */
    public static List<Variable> structuralHolders(Variable container, List<ParameterizedType> elementTypes) {
        if (elementTypes.isEmpty()) return List.of();
        List<Variable> out = new ArrayList<>();
        Util.variableAndScopes(container).filter(x -> x != container && !x.isIgnoreModifications()).forEach(x -> {
            ParameterizedType owner = x.parameterizedType();
            if (owner != null && elementTypes.stream().anyMatch(e -> Util.mayBeAccessibleContent(e, owner, false,
                    pt -> new AnalysisHelper().typeImmutable(pt).isAtLeastImmutableHC()))) {
                out.add(x);
            }
        });
        return out;
    }

    /*
     CodeLaser/maddi-mod#304: the same for a static library method, a Kotlin extension function on the JVM:
     'parts.filter { p -> p.bump() > 1 }' is 'CollectionsKt.filter(Iterable<T> parts, Function1<T, Boolean> predicate)'.
     The elements are those of an argument whose type has the method's type parameter T among its own ('Iterable<T>',
     'T[]'), and the function is handed a T; 'zip' hands it the elements of two of them. An argument that is a plain T
     ('fold's initial value, 'let's receiver) is no container. The result type of the function does not matter here:
     the container is an argument, not a stream whose links a mark would reshape (#115). Gate NOSTATICELEMENTFUNCTION.
     Returns the indices of the arguments whose elements the function passed modifies.
     */
    private static final boolean NO_STATIC_ELEMENT_FUNCTION = Gate.isSet("NOSTATICELEMENTFUNCTION");

    public static Set<Integer> argumentsWithModifiedElements(MethodCall mc) {
        Set<Integer> result = new TreeSet<>();
        List<Expression> arguments = mc.parameterExpressions();
        for (ElementFunction f : staticElementFunctions(mc)) {
            for (int i = 0; i < arguments.size(); i++) if (arguments.get(i) == f.container()) result.add(i);
        }
        return result;
    }

    /** As {@link #elementFunctions}, for a static library method; the container is one of the arguments. */
    public static List<ElementFunction> staticElementFunctions(MethodCall mc) {
        MethodInfo methodInfo = mc.methodInfo();
        if (NO_STATIC_ELEMENT_FUNCTION || !methodInfo.isStatic() || methodInfo.typeParameters().isEmpty()
            || !methodInfo.typeInfo().compilationUnit().externalLibrary()) return List.of();
        List<Expression> arguments = mc.parameterExpressions();
        List<ElementFunction> result = new ArrayList<>();
        for (ParameterInfo pi : methodInfo.parameters()) {
            if (pi.isVarArgs() || pi.index() >= arguments.size() || !PassedFunction.functional(pi)) continue;
            ParameterizedType functionalType = pi.parameterizedType();
            MethodInfo sam = functionalType.typeInfo() == null ? null : functionalType.typeInfo().singleAbstractMethod();
            if (sam == null) continue;
            for (int j = 0; j < sam.parameters().size(); j++) {
                TypeParameter element = handedTypeParameter(functionalType, sam, j);
                if (element == null) continue;
                Expression function = arguments.get(pi.index());
                for (ParameterInfo container : methodInfo.parameters()) {
                    if (container != pi && container.index() < arguments.size()
                        && holdsElementsOf(container.parameterizedType(), element)) {
                        addIfModifying(result, arguments.get(container.index()), function, j);
                    }
                }
            }
        }
        return result;
    }

    /*
     CodeLaser/maddi-mod#304, cause 2: the parameter of a static library method whose elements the function is applied
     to, 'boxes' of 'boxes.map { it.part }'; null unless there is exactly one, and it provides all that the function is
     handed, numbers apart ('mapIndexed'). 'zip' hands over the elements of two arguments, 'fold' its own accumulator.
     */
    static ParameterInfo elementSource(ParameterInfo function) {
        MethodInfo methodInfo = function.methodInfo();
        if (!methodInfo.isStatic() || methodInfo.typeParameters().isEmpty()
            || !methodInfo.typeInfo().compilationUnit().externalLibrary()) return null;
        ParameterizedType functionalType = function.parameterizedType();
        MethodInfo sam = functionalType.typeInfo() == null ? null : functionalType.typeInfo().singleAbstractMethod();
        if (sam == null) return null;
        ParameterInfo source = null;
        for (int j = 0; j < sam.parameters().size(); j++) {
            TypeParameter element = handedTypeParameter(functionalType, sam, j);
            if (element == null) {
                if (handsNumber(functionalType, sam, j)) continue;
                return null;
            }
            int found = 0;
            for (ParameterInfo container : methodInfo.parameters()) {
                if (container == function || !holdsElementsOf(container.parameterizedType(), element)) continue;
                if (container.isVarArgs() || source != null && source != container) return null;
                source = container;
                found++;
            }
            if (found == 0) return null;
        }
        return source;
    }

    // the index of 'mapIndexed', an Integer in the function's type
    private static boolean handsNumber(ParameterizedType functionalType, MethodInfo sam, int j) {
        ParameterizedType formal = sam.parameters().get(j).parameterizedType();
        TypeParameter tp = formal.typeParameter();
        if (tp != null && !tp.isMethodTypeParameter() && tp.getIndex() < functionalType.parameters().size()) {
            formal = functionalType.parameters().get(tp.getIndex());
        }
        return formal.arrays() == 0 && (formal.isPrimitiveExcludingVoid() || formal.isBoxedExcludingVoid());
    }

    // the method type parameter that is the type of the SAM's parameter j ('T' for 'Function1<? super T, Boolean>')
    private static TypeParameter handedTypeParameter(ParameterizedType functionalType, MethodInfo sam, int j) {
        TypeParameter formal = sam.parameters().get(j).parameterizedType().typeParameter();
        if (formal == null || formal.isMethodTypeParameter()
            || formal.getOwner().getLeft() != functionalType.typeInfo()
            || formal.getIndex() >= functionalType.parameters().size()) return null;
        ParameterizedType argument = functionalType.parameters().get(formal.getIndex());
        TypeParameter tp = argument.typeParameter();
        return tp != null && tp.isMethodTypeParameter() && argument.arrays() == 0 ? tp : null;
    }

    // 'Iterable<T>', 'T[]', 'C extends Iterable<T>' ('onEach'); not a function taking a T ('associate's two selectors).
    // Iterable has a single abstract method too: a function's has parameters
    private static boolean holdsElementsOf(ParameterizedType type, TypeParameter element) {
        if (type.arrays() > 0) return element.equals(type.typeParameter());
        if (type.typeParameter() != null) {
            return !element.equals(type.typeParameter()) && type.typeParameter().typeBounds().stream()
                    .anyMatch(b -> b.typeParameter() == null && holdsElementsOf(b, element));
        }
        MethodInfo sam = type.typeInfo() == null ? null : type.typeInfo().singleAbstractMethod();
        if (sam != null && !sam.parameters().isEmpty()) return false;
        // 'Collector.of(Supplier<R>, BiConsumer<R, T>, ..)': a supplier makes the R, it does not hold it
        if (FunctionTypes.isLibraryFunctionType(type)) return false;
        return type.parameters().stream().anyMatch(p -> element.equals(p.typeParameter()));
    }

    /**
     * A function that a call hands the elements of a container to, and that modifies them.
     *
     * @param container     the receiver of the call, or the argument that holds the elements
     * @param function      the lambda or method reference passed
     * @param argumentIndex the argument of the function's SAM that receives an element
     * @param deepOnly      CodeLaser/maddi-mod#310: the function modifies something in the element, not the element's own
     *                      structure (DEEP_ELEMENT_FUNCTION). That rests on the verdict of the function's parameter, which
     *                      may follow from this very call ('forEach(s -> l.add(toMap(s)))' in toMap): a reachability pass
     *                      needs an edge from that parameter here, not a seed.
     */
    public record ElementFunction(Expression container, Expression function, int argumentIndex, boolean deepOnly) {
        /** The method of the lambda, or the target of the method reference. */
        public MethodInfo method() {
            return function instanceof Lambda lambda ? lambda.methodInfo() : ((MethodReference) function).methodInfo();
        }
    }

    private static void addIfModifying(List<ElementFunction> result, Expression container, Expression function, int j) {
        if (structurallyModifiesArgument(function, j)) {
            result.add(new ElementFunction(container, function, j, false));
        } else if (deeplyModifiesHandedElement(container, function, j)) {
            result.add(new ElementFunction(container, function, j, true));
        }
    }

    /** The methods of the functions when all modify deeply only; null when one modifies structurally, or there are none. */
    static Set<MethodInfo> deepCauses(List<ElementFunction> functions) {
        if (functions.isEmpty() || functions.stream().anyMatch(f -> !f.deepOnly())) return null;
        return functions.stream().map(ElementFunction::method).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    public static boolean handsElementsToModifyingFunction(MethodCall mc) {
        return !elementFunctions(mc).isEmpty();
    }

    /** The functions called for their effect ('forEach', 'ifPresent') that modify the receiver's elements. */
    public static List<ElementFunction> elementFunctions(MethodCall mc) {
        MethodInfo methodInfo = mc.methodInfo();
        if (methodInfo.isStatic()) return List.of();
        boolean library = methodInfo.typeInfo().compilationUnit().externalLibrary();
        if (!library && !SOURCE_ELEMENT_FUNCTION) return List.of();
        List<Expression> arguments = mc.parameterExpressions();
        List<ElementFunction> result = new ArrayList<>();
        for (ParameterInfo pi : methodInfo.parameters()) {
            if (pi.isVarArgs() || pi.index() >= arguments.size() || !PassedFunction.functional(pi)) continue;
            // the function takes what the receiver's type parameters stand for: Consumer<? super T> on Iterable<T>
            if (pi.parameterizedType().parameters().stream().noneMatch(MethodModification::ownerTypeParameter)) continue;
            MethodInfo sam = pi.parameterizedType().typeInfo() == null ? null
                    : pi.parameterizedType().typeInfo().singleAbstractMethod();
            // a function called for its effect (Consumer, BiConsumer: forEach, ifPresent, forEachRemaining); a lazy
            // stream stage's Predicate or Function is not where the element is changed, and starring the stream
            // reshapes its links (TestConsumers)
            if (sam == null || !sam.returnType().isVoid() && (library || !STORED_TO_FUNCTION)) continue;
            List<ElementFunction> ofFunction = new ArrayList<>();
            for (int j = 0; j < sam.parameters().size(); j++) {
                if (receivesElement(pi.parameterizedType(), sam, j)
                    && callersFunctions(arguments.get(pi.index()), j).isEmpty()) {
                    addIfModifying(ofFunction, mc.object(), arguments.get(pi.index()), j);
                }
            }
            if (!ofFunction.isEmpty() && (library || appliesToOwn(pi, new HashSet<>()))) result.addAll(ofFunction);
        }
        return result;
    }

    /*
     CodeLaser/maddi-mod#26, on by default, opt-out NOSOURCEELEMENTFUNCTION: 'list.visit(sb -> sb.append("\n"))' of the road to immutability,
     where visit is a method in the sources. A library method is taken by its signature; of a source method the body, or
     those of its implementations, must apply the function to something of the object's own, or pass it on to a parameter that
     is applied so. Not when it only keeps the function (a listener's subscribe), nor when it applies it to an argument of the
     same call. Without a body or an implementation, by its signature. Settable for tests.
     */
    public static boolean SOURCE_ELEMENT_FUNCTION = !Gate.isSet("NOSOURCEELEMENTFUNCTION");

    private static boolean appliesToOwn(ParameterInfo function, Set<MethodInfo> visited) {
        MethodInfo methodInfo = function.methodInfo();
        if (!visited.add(methodInfo)) return false;
        if (methodInfo.isAbstract()) {
            Value.SetOfMethodInfo implementations = methodInfo.analysis().getOrDefault(PropertyImpl.IMPLEMENTATIONS,
                    ValueImpl.SetOfMethodInfoImpl.EMPTY);
            if (implementations.isEmpty()) return true;
            for (MethodInfo implementation : implementations.methodInfoSet()) {
                if (appliesToOwn(implementation.parameters().get(function.index()), visited)) return true;
            }
            return false;
        }
        if (methodInfo.methodBody() == null) return false;
        boolean[] applied = {false};
        methodInfo.methodBody().visit(e -> {
            if (applied[0]) return false;
            if (e instanceof MethodReference mr && isVariable(mr.scope(), function)) {
                applied[0] = true; // 'items.forEach(c::accept)'
            } else if (e instanceof MethodCall call) {
                List<Expression> arguments = call.parameterExpressions();
                if (isVariable(call.object(), function)) {
                    applied[0] |= PassedFunction.sam(call.methodInfo())
                                  && arguments.stream().anyMatch(a -> !givenByCaller(a, methodInfo));
                }
                for (ParameterInfo pi : call.methodInfo().parameters()) {
                    if (pi.index() < arguments.size() && isVariable(arguments.get(pi.index()), function)
                        && PassedFunction.functional(pi)) {
                        applied[0] |= call.methodInfo().typeInfo().compilationUnit().externalLibrary()
                                      || appliesToOwn(pi, visited);
                    }
                }
            }
            return !applied[0];
        });
        return applied[0];
    }

    /*
     CodeLaser/maddi-mod#349, opt out with NOSTOREDTOFUNCTION, as in ShadowModificationPass: a container hands an object that it only stores,
     'f.accept(either.getLeft())', 'for (E e : list) f.accept(e)', to f, a parameter of the method. That is no modification
     by the container, and counts for the caller, by what its function does. Settable for tests.
     */
    public static boolean STORED_TO_FUNCTION = !Gate.isSet("NOSTOREDTOFUNCTION");

    // a value of a type parameter's type, that comes from no parameter of ours: that one's entry is for elementOf
    private boolean storedObject(Expression argument, Result rp) {
        return STORED_TO_FUNCTION && argument != null && argument.parameterizedType().isUnboundTypeParameter()
               && rp.links() != null && rp.links().primary() != null
               && !(Util.primary(rp.links().primary()) instanceof ParameterInfo)
               && rp.links().stream().noneMatch(l -> Util.primary(l.to()) instanceof ParameterInfo);
    }

    // 'l.forEach(f)', f a parameter of the method: l is one too, and has an entry (callersFunctionsOnElements), or it only stores
    // the elements, values of a type parameter's type
    static boolean elementsForCallersFunction(Variable container, Result function, MethodInfo currentMethod) {
        if (!STORED_TO_FUNCTION || currentMethod == null || !(function.links().primary() instanceof ParameterInfo own)
            || own.methodInfo() != currentMethod || !PassedFunction.functional(own)) return false;
        if (container instanceof ParameterInfo pi) return pi.methodInfo() == currentMethod;
        List<ParameterizedType> elements = container.parameterizedType().arrays() > 0 ? List.of()
                : container.parameterizedType().parameters();
        return !elements.isEmpty() && elements.stream().allMatch(ParameterizedType::isUnboundTypeParameter);
    }

    private record CallersFunction(ParameterInfo function, int samArgumentIndex) {
    }

    /*
     The functions of a caller that the function hands its argument number j to: itself, 'l.forEach(f)', or those that a lambda
     calls, 'filter(t -> seen.add(f.apply(t)))', when it only reads its parameter for the rest. Empty otherwise.
     */
    private static List<CallersFunction> callersFunctions(Expression function, int j) {
        if (!STORED_TO_FUNCTION) return List.of();
        if (function instanceof VariableExpression ve && ve.variable() instanceof ParameterInfo own
            && PassedFunction.functional(own)) return List.of(new CallersFunction(own, j));
        if (!(function instanceof Lambda lambda) || j >= lambda.methodInfo().parameters().size()) return List.of();
        MethodInfo ofLambda = lambda.methodInfo();
        ParameterInfo parameter = ofLambda.parameters().get(j);
        if (ofLambda.methodBody() == null) return List.of();
        List<CallersFunction> result = new ArrayList<>();
        int[] uses = new int[2]; // all, and those that are handed to a caller's function or only read
        ofLambda.methodBody().visit(e -> {
            if (e instanceof VariableExpression ve && Util.variableAndScopes(ve.variable()).anyMatch(parameter::equals)) uses[0]++;
            if (e instanceof MethodCall call) {
                if (isVariable(call.object(), parameter) && call.methodInfo().isNonModifying()) uses[1]++;
                boolean callersFunction = PassedFunction.sam(call.methodInfo())
                                          && call.object() instanceof VariableExpression ve
                                          && ve.variable() instanceof ParameterInfo own
                                          && own.methodInfo() != ofLambda && PassedFunction.functional(own);
                for (ParameterInfo pi : call.methodInfo().parameters()) {
                    if (pi.isVarArgs() || pi.index() >= call.parameterExpressions().size()
                        || !isVariable(call.parameterExpressions().get(pi.index()), parameter)) continue;
                    if (callersFunction) {
                        result.add(new CallersFunction((ParameterInfo) ((VariableExpression) call.object()).variable(), pi.index()));
                    }
                    if (callersFunction || pi.isUnmodified()) uses[1]++;
                }
            }
            return true;
        });
        return uses[0] == uses[1] ? result : List.of();
    }

    // 'twice(Elements<T> e, Consumer<T> f) { e.loop(f); }', 'each(List<T> l, Consumer<T> f) { l.forEach(f); }': as 'for (T t : l) f.accept(t)'
    // true when all the functions that get the elements are the caller's
    private boolean callersFunctionsOnElements(ParameterInfo receiver) {
        MethodInfo callee = mc.methodInfo();
        if (callee.isStatic()) return false;
        boolean library = callee.typeInfo().compilationUnit().externalLibrary();
        int handed = 0;
        int callers = 0;
        for (ParameterInfo pi : callee.parameters()) {
            if (pi.isVarArgs() || pi.index() >= mc.parameterExpressions().size() || !PassedFunction.functional(pi)
                || pi.parameterizedType().parameters().stream().noneMatch(MethodModification::ownerTypeParameter)) continue;
            MethodInfo sam = pi.parameterizedType().typeInfo() == null ? null
                    : pi.parameterizedType().typeInfo().singleAbstractMethod();
            if (sam == null || library && !sam.returnType().isVoid()
                || !library && !appliesToOwn(pi, new HashSet<>())) continue;
            for (int j = 0; j < sam.parameters().size(); j++) {
                if (!receivesElement(pi.parameterizedType(), sam, j)) continue;
                handed++;
                List<CallersFunction> functions = callersFunctions(mc.parameterExpressions().get(pi.index()), j);
                if (functions.isEmpty() || functions.stream().anyMatch(f -> f.function.methodInfo() != currentMethod)) continue;
                callers++;
                for (CallersFunction f : functions) {
                    throughPassedFunction.accept(receiver, PassedFunction.elementEntry(f.function.index(), f.samArgumentIndex));
                }
            }
        }
        return handed > 0 && handed == callers;
    }

    private static boolean isVariable(Expression expression, Variable variable) {
        return expression instanceof VariableExpression ve && variable.equals(ve.variable());
    }

    private static boolean givenByCaller(Expression argument, MethodInfo methodInfo) {
        return argument instanceof VariableExpression ve && ve.variable() instanceof ParameterInfo pi
               && pi.methodInfo() == methodInfo;
    }

    /*
     CodeLaser/maddi-mod#115: a lazy stream stage's function ('list.stream().filter(h -> { h.touch(); return true; })',
     map, anyMatch) is handed the stream's elements as #99's Consumer is, but the stream must not be starred (#99,
     TestConsumers). The engine already links the lambda's parameter as an element of the stream's source
     ('0:list.§$s ∋ 0:h'); what it does not know is that the parameter is modified. These are the lambda parameters that
     are, structurally; marked modified (deep-only) at the call, the ∋ completion carries that to the source.
     Lambdas only: a method reference has no parameter variable to link.
     */

    public static Set<Variable> lazyStageModifiedLambdaParameters(MethodCall mc) {
        Set<Variable> result = new HashSet<>();
        for (ElementFunction f : lazyStageElementFunctions(mc)) result.add(f.method().parameters().get(f.argumentIndex()));
        return result;
    }

    /** The lambdas of a lazy stream stage ('filter', 'map') that modify the receiver's elements. */
    public static List<ElementFunction> lazyStageElementFunctions(MethodCall mc) {
        if (NO_ELEMENT_FUNCTION) return List.of();
        MethodInfo methodInfo = mc.methodInfo();
        if (!methodInfo.typeInfo().compilationUnit().externalLibrary() || methodInfo.isStatic()) return List.of();
        List<Expression> arguments = mc.parameterExpressions();
        List<ElementFunction> result = new ArrayList<>();
        for (ParameterInfo pi : methodInfo.parameters()) {
            if (pi.isVarArgs() || pi.index() >= arguments.size() || !PassedFunction.functional(pi)) continue;
            if (pi.parameterizedType().parameters().stream().noneMatch(MethodModification::ownerTypeParameter)) continue;
            MethodInfo sam = pi.parameterizedType().typeInfo() == null ? null
                    : pi.parameterizedType().typeInfo().singleAbstractMethod();
            if (sam == null || sam.returnType().isVoid()) continue; // void: #99, elementFunctions
            if (!(arguments.get(pi.index()) instanceof Lambda lambda)) continue;
            for (int j = 0; j < sam.parameters().size(); j++) {
                if (receivesElement(pi.parameterizedType(), sam, j)) addIfModifying(result, mc.object(), lambda, j);
            }
        }
        return result;
    }

    /*
     CodeLaser/maddi-mod#310, opt-out NODEEPELEMENTFUNCTION: also a function that modifies something in the object it is handed
     ('l -> l.get(0).setLength(0)'), its parameter modified but not structurally. A parameter that is only stored ('j -> add(j)', the
     comment below) is no longer modified by that, so that the deep verdict can be asked. Not when the receiver is a function
     itself: 'f.andThen(r -> ..)' hands over what f returns, which f does not hold. Settable for tests.
     */
    static boolean DEEP_ELEMENT_FUNCTION = !Gate.isSet("NODEEPELEMENTFUNCTION");

    private static boolean deeplyModifiesHandedElement(Expression container, Expression function, int samArgumentIndex) {
        if (!DEEP_ELEMENT_FUNCTION || container == null || Util.isFunctionType(container.parameterizedType())
            || !(function instanceof Lambda) && !(function instanceof MethodReference)
            || function instanceof MethodReference mr && mr.methodInfo().isConstructor()) return false;
        return Boolean.TRUE.equals(PassedFunction.modifiesArgument(function, samArgumentIndex));
    }

    /*
     Whether the function, applied, changes the object it is handed: its parameter (or an unbound receiver's method) is
     STRUCTURALLY modified. The deep verdict also stars an argument that is only stored into a modified container
     ('j -> add(j)', '0:ii*∈this.set*.§$s', TestForEachLambda): the container changes, not the element.
     */
    private static boolean structurallyModifiesArgument(Expression function, int samArgumentIndex) {
        MethodInfo target;
        int index = samArgumentIndex;
        if (function instanceof MethodReference mr) {
            target = mr.methodInfo();
            if (!target.isStatic() && !target.isConstructor() && mr.scope() instanceof TypeExpression) {
                if (index == 0) {
                    Value.Bool nonModifying = target.analysis().getOrNull(PropertyImpl.STRUCTURALLY_NON_MODIFYING_METHOD,
                            ValueImpl.BoolImpl.class);
                    return nonModifying != null && nonModifying.isFalse();
                }
                index--;
            }
        } else if (function instanceof Lambda lambda) {
            target = lambda.methodInfo();
        } else {
            return false;
        }
        if (index >= target.parameters().size() || target.parameters().get(index).isVarArgs()) return false;
        ParameterInfo parameter = target.parameters().get(index);
        Value.Bool unmodified = parameter.analysis()
                .getOrNull(PropertyImpl.STRUCTURALLY_UNMODIFIED_PARAMETER, ValueImpl.BoolImpl.class);
        if (unmodified == null || unmodified.isTrue()) return false;
        if (target.isConstructor()) {
            // 'parts.map(::Holder)' (#304): as at a 'new' (#218), what the constructor's body does, not its parameter's
            // verdict, which counts what the new object may do later with the argument it keeps
            MethodLinkedVariables summary = target.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                    MethodLinkedVariablesImpl.class);
            return summary == null || bodyModifies(summary).test(parameter);
        }
        return true;
    }
}
