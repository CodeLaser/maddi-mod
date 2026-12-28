package io.codelaser.maddi.modification.link.impl;

import static io.codelaser.maddi.modification.link.vf.VirtualFieldComputer.collectTypeParametersFromVirtualField;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Stream;

import org.jetbrains.annotations.NotNull;

import io.codelaser.maddi.cst.api.element.Source;
import io.codelaser.maddi.cst.api.variable.DependentVariable;
import io.codelaser.maddi.cst.api.expression.IntConstant;
import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.expression.ConstructorCall;
import io.codelaser.maddi.cst.api.expression.VariableExpression;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.info.TypeParameter;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.translate.TranslationMap;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.LocalVariable;
import io.codelaser.maddi.cst.api.variable.This;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.inspection.api.integration.JavaInspector;
import io.codelaser.maddi.modification.common.FunctionTypes;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.link.impl.localvar.AppliedFunctionalInterfaceVariable;
import io.codelaser.maddi.modification.link.impl.localvar.FunctionalInterfaceVariable;
import io.codelaser.maddi.modification.link.impl.localvar.IntermediateVariable;
import io.codelaser.maddi.modification.link.impl.translate.VariableTranslationMap;
import io.codelaser.maddi.modification.link.vf.CanonicalVirtuals;
import io.codelaser.maddi.modification.link.vf.VirtualFieldComputer;
import io.codelaser.maddi.modification.link.vf.VirtualFields;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.variable.*;
import io.codelaser.maddi.modification.prepwork.variable.impl.LinksImpl;
import io.codelaser.maddi.modification.prepwork.variable.impl.ObjectCreationVariableImpl;

public record LinkMethodCall(JavaInspector javaInspector,
                             Runtime runtime,
                             LinkComputer.Options linkComputerOptions,
                             VirtualFieldComputer virtualFieldComputer,
                             AtomicInteger variableCounter,
                             MethodInfo currentMethod,
                             VariableData variableData,
                             Stage stage) {

    private static final boolean NO_CONCRETE_COLLECT = Gate.isSet("NOCONCRETECOLLECT");

    // #224: a mark without a calling cause is the current method's own (Util.VARIABLE_CAUSES); before, it had none
    private MethodInfo own() {
        return Util.NO_VARIABLE_CAUSES ? null : currentMethod;
    }
    private static final boolean NO_VARARGS_ARRAY_FACE = Gate.isSet("NOVARARGSARRAYFACE");

    public Result constructorCall(ConstructorCall cc,
                                  Result object,
                                  List<Result> params,
                                  MethodLinkedVariables mlv) {
        String callTag = callTag(mlv, cc.source());
        Map<Variable, Links> extra = new HashMap<>(object.extra().map());
        MethodInfo methodInfo = cc.constructor();
        copyParamsIntoExtra(methodInfo.parameters(), params, extra);

        // A constructor is 'parametersToObject' with the new object as receiver: each argument flows into a field.
        // E.g. 'new Box<>(x)' -> 'make.t←0:x'; 'new Box<>(box.get())' -> 'makeFromGet.t←0:box.t';
        // 'new Pair<>(a, b)' -> 'makePair.a←0:a, makePair.b←1:b'.
        Set<Variable> extraModified = new HashSet<>();
        Set<Variable> extraDeepOnly = new HashSet<>();
        Links newObjectLinks = parametersToObject(methodInfo, object, params, mlv, extraModified, extraDeepOnly, true, callTag);
        if (linkComputerOptions.trackObjectCreations()) {
            // LEAF (option on) — additionally record that the temporary object primary was assigned a fresh object,
            // so later modification analysis can tell freshly-created (unaliased) objects apart.
            ObjectCreationVariable oc = new ObjectCreationVariableImpl(methodInfo, cc.source().compact(),
                    cc.parameterizedType(), ObjectCreationVariableImpl.originOf(currentMethod));
            Variable objectPrimary = object.links().primary();
            assert objectPrimary != null;
            Links toObjectCreation = new LinksImpl.Builder(objectPrimary)
                    .add(LinkNatureImpl.IS_ASSIGNED_FROM, oc).build();
            extra.merge(objectPrimary, toObjectCreation, Links::merge);
        }
        return new Result(newObjectLinks, new LinkedVariablesImpl(extra)).addModified(extraModified, extraDeepOnly, own());
    }

    private static void copyParamsIntoExtra(List<ParameterInfo> formalParameters,
                                            List<Result> params,
                                            Map<Variable, Links> extra) {
        int i = 0;
        for (Result r : params) {
            ParameterInfo pi = formalParameters.get(Math.min(formalParameters.size() - 1, i));
            if (!Util.isFunctionType(pi.parameterizedType())) {
                if (r.links() != null && r.links().primary() != null) {
                    extra.merge(r.links().primary(), r.links(), LinkMethodCall::mergeExtra);
                }
                r.extra().forEach(e ->
                        extra.merge(e.getKey(), e.getValue(), LinkMethodCall::mergeExtra));
            }// else: the extra information will be used, but it will not be passed on
            // it contains links related to the lambda parameters, lambda return variable, etc.
            // See e.g. TestForEachLambda,4
            ++i;
        }
    }

    /*
    An entry of an argument's extra can be empty and without a primary: the parameter of a lambda that links to
    nothing, left by expandFunctionalInterfaceVariables (an external callee). When the same lambda reaches one call
    through two arguments, the entry arrives twice, and LinksImpl.merge requires a primary (CodeLaser/maddi-mod#273).
    An empty side adds nothing, so the other side is the merge.
     */
    private static Links mergeExtra(Links existing, Links incoming) {
        if (incoming.isEmpty() && (incoming.primary() == null || existing.primary() != null)) return existing;
        if (existing.isEmpty() && existing.primary() == null) return incoming;
        return existing.merge(incoming);
    }

    private record LM(Links links, Set<Variable> extraModified, Set<Variable> extraDeepOnly) {
    }

    private List<Result> expandParams(MethodLinkedVariables mlv, boolean externalLibrary, List<Result> paramsIn) {
        List<Result> results = new ArrayList<>(paramsIn.size());
        int i = 0;
        int n = mlv.ofParameters().size();
        boolean rv = mlv.ofReturnValue().stream().anyMatch(l -> l.to() instanceof AppliedFunctionalInterfaceVariable);
        for (Result result : paramsIn) {
            Links pLinks = mlv.ofParameters().get(Math.min(n - 1, i));
            Result r;
            // why external library? we'll assume that any functional interface passed to an external method,
            // is actually called.
            if (externalLibrary
                || rv // see TestModifiedFunctional,4
                || pLinks.stream().anyMatch(l -> l.to() instanceof AppliedFunctionalInterfaceVariable)) {
                r = result.expandFunctionalInterfaceVariables();
            } else {
                r = result;
            }
            results.add(r);
            ++i;
        }
        return results;
    }

    // we're trying for both method calls and normal constructor calls
    // the latter have a newly created temporary local variable as their object primary
    public Result methodCall(MethodInfo methodInfo,
                             ParameterizedType concreteReturnType,
                             Result object,
                             List<Result> paramsIn,
                             MethodLinkedVariables mlv,
                             Source source) {
        String callTag = callTag(mlv, source);
        Map<Variable, Links> extra = new HashMap<>(object.extra().map());
        List<Result> params = expandParams(mlv,
                // FIXME hard-coded
                methodInfo.typeInfo().compilationUnit().externalLibrary()
                && !methodInfo.typeInfo().packageName().startsWith("io.codelaser"),
                paramsIn);
        copyParamsIntoExtra(methodInfo.parameters(), params, extra);
        Variable objectPrimary = object.links().primary();
        if (!object.links().isEmpty()) {
            extra.put(objectPrimary, object.links());
        }
        Links concreteReturnValue;
        Set<Variable> extraModified;
        Set<Variable> extraDeepOnly; // #25: the subset of extraModified modified only in its hidden content
        // What does the RETURN VALUE of this call link to? Three leaves:
        if (FunctionTypes.isSAMOfStandardFunctionalInterface(methodInfo)) {
            assert methodInfo == methodInfo.typeInfo().singleAbstractMethod();
            // LEAF 1 — the call IS the SAM of a lambda held by a parameter: 'apply'/'accept'/'get' invoked on a
            // Function/Consumer/Supplier argument. The result links to a marker (AppliedFunctionalInterfaceVariable)
            // that is resolved when we know the concrete lambda. E.g. 'Y run(Function<X,Y> f, X x){return f.apply(x);}'
            // -> run's return decorated with '$_afi' on f. See TestModificationFunctional.
            concreteReturnValue = samOfFunctionalInterface(concreteReturnType, params, objectPrimary, extra);
            extraModified = new HashSet<>();
            extraDeepOnly = new HashSet<>();
        } else if (!mlv.ofReturnValue().isEmpty()) {
            assert mlv.ofReturnValue().primary() instanceof ReturnVariable;
            // LEAF 2 — the callee summary relates its return value to the object/arguments: any accessor, fluent, or
            // factory-return. E.g. 'X read(Box<X> box){return box.get();}' -> 'read←0:box.t';
            // 'Box<X> fluent(Box<X> box){return box.self();}' -> 'fluent←0:box';
            // 'X id(X x){return identity(x);}' -> 'id←0:x' (argument passed straight through).
            LM lm = objectToReturnValue(methodInfo, concreteReturnType, params, mlv, objectPrimary, callTag);
            concreteReturnValue = lm.links;
            extraModified = lm.extraModified;
            extraDeepOnly = lm.extraDeepOnly;
        } else {
            // LEAF 3 — the callee summary relates its return to nothing. Usually genuinely empty (void mutator such as
            // 'box.clear()'), but also the collector case where the return-HC link was dropped at the generic level and
            // must be realized here at concrete types (Tier 1: Stream.collect(Collectors.toList()) -> result.§xs ⊆
            // stream.§xs). See collectorReturnValue.
            Links collectorLinks = collectorReturnValue(methodInfo, concreteReturnType, objectPrimary);
            if (collectorLinks == null) collectorLinks = arrayCloneReturnValue(methodInfo, concreteReturnType, objectPrimary);
            concreteReturnValue = collectorLinks != null ? collectorLinks : LinksImpl.EMPTY;
            extraModified = new HashSet<>();
            extraDeepOnly = new HashSet<>();
        }
        // an accumulator ('collect(supplier, (r, t) -> .., combiner)'): the result may hold the object's elements
        if (!NO_ACCUMULATOR_RESULT && objectPrimary != null && accumulatorShaped(methodInfo)) {
            Links acc = accumulatorReturnValue(concreteReturnValue, concreteReturnType, objectPrimary);
            if (acc != null) concreteReturnValue = acc;
        }
        // Independently: how do the ARGUMENTS relate to the OBJECT (or, for a static call, to each other)?
        if (objectPrimary != null) {
            Links newObjectLinks = parametersToObject(methodInfo, object, params, mlv, extraModified, extraDeepOnly,
                    NO_SINGLE_THIS, callTag);
            if (newObjectLinks.primary() instanceof This && !newObjectLinks.isEmpty()) {
                // LEAF 4a — the receiver is the implicit 'this' (an unqualified own-method call): the object-side
                // links come back rooted at 'this'; regroup them so each real field/variable becomes its own primary.
                newObjectLinks.removeThisAsPrimary().forEach(links ->
                        extra.merge(links.primary(), links, Links::merge));
            } else {
                // LEAF 4b — an ordinary receiver: merge the argument→object links under the object's primary.
                // E.g. 'box.set(x)' -> 'box*.t←x*'; 'this.myBox.set(x)' (writeField) roots at 'this.myBox';
                // 'boxes[0].set(x)' (arraySet) roots at the indexed element 'boxes[0]'.
                extra.merge(objectPrimary, newObjectLinks, Links::merge);
            }
            // 'h.rec(x, list)', where rec does 'list.add(x)': the arguments relate to each other as in a static call (#305);
            // a ref or out argument holds what the callee assigned to it, another argument too (#192)
            boolean byReference = methodInfo.parameters().stream().anyMatch(pi -> pi.passing().assignsArgument());
            if (ARGUMENT_LINKS || byReference) {
                linksBetweenParameters(methodInfo, params, mlv, extra);
            }
            if (byReference) {
                byReferenceFromObject(methodInfo, params, mlv, objectPrimary, extra);
            }
        } else {
            // LEAF 5 — a static call has no object: relate the arguments to one another, and apply any functional
            // interface passed as an argument. E.g. 'static <T> void transfer(Box<T> from, Box<T> to){to.set(from.get());}'
            // -> 'from.t*→to*.t' (linksBetweenParameters); a passed Consumer that is invoked -> appliedFunctionalInterfaces.
            linksBetweenParameters(methodInfo, params, mlv, extra);
            appliedFunctionalInterfaces(methodInfo, params, extraModified, extraDeepOnly, mlv, extra);
            receiverConsumers(methodInfo, params, mlv, extra);
        }
        return new Result(concreteReturnValue, new LinkedVariablesImpl(extra))
                .addModified(extraModified, extraDeepOnly, own());
    }

    private void appliedFunctionalInterfaces(MethodInfo methodInfo,
                                             List<Result> params,
                                             Set<Variable> extraModified,
                                             Set<Variable> extraDeepOnly,
                                             MethodLinkedVariables mlv,
                                             Map<Variable, Links> extra) {
        assert mlv.ofParameters().size() == methodInfo.parameters().size();
        for (Links links : mlv.ofParameters()) {
            if (links != null) {
                for (Link link : links) {
                    if (link.to() instanceof AppliedFunctionalInterfaceVariable applied) {
                        // TestModificationFunctional,7,8
                        LinkAppliedFunctionalInterface handler = new LinkAppliedFunctionalInterface(javaInspector, runtime,
                                linkComputerOptions, virtualFieldComputer, currentMethod, variableData, stage);
                        LinksImpl.Builder builder = new LinksImpl.Builder(links.primary());
                        // index bound: the ParameterInfo may belong to a method with more parameters than
                        // this call has arguments (varargs / cross-method summaries, guava first contact)
                        Function<Variable, List<Links>> paramProvider = v ->
                                v instanceof ParameterInfo pi && pi.index() < params.size()
                                        ? List.of(params.get(pi.index()).links()) : List.of();
                        handler.go(builder, paramProvider, applied, extraModified, extraDeepOnly, null,
                                link.linkNature(), null);
                        extra.merge(links.primary(), builder.build(), Links::merge);
                    }
                }
            }
        }
    }

    /*
     #192: 'Get(out loc) { loc = cache; }' at 'Get(out x)': x ← this.cache, in the direction of the assignment, as
     'x = get()' has it. The reversed form of parametersToObject ('this.cache → x') does not carry a modification of x
     to a field that the caller does not mention.
     */
    private void byReferenceFromObject(MethodInfo methodInfo, List<Result> params, MethodLinkedVariables mlv,
                                       Variable objectPrimary, Map<Variable, Links> extra) {
        VariableTranslationMap toObject = new VariableTranslationMap(runtime);
        addThisHierarchyToObjectPrimaryToTmBuilder(methodInfo, toObject, objectPrimary);
        for (ParameterInfo pi : methodInfo.parameters()) {
            if (!pi.passing().assignsArgument() || pi.isVarArgs() || pi.index() >= params.size()) continue;
            Variable argument = params.get(pi.index()).links().primary();
            if (argument == null) continue;
            for (Link link : mlv.ofParameters().get(pi.index())) {
                Variable to = toObject.translateVariableRecursively(link.to());
                if (Util.isPartOf(objectPrimary, to) && link.linkNature().isAssignedFrom()) {
                    addCrosslink(argument, extra, pi, link.from(), link.linkNature(), to);
                }
            }
        }
    }

    // CodeLaser/maddi-mod#305, on by default since 2026-12-23, opt-out NOARGUMENTLINKS: a call on an object links its arguments to each other too
    public static boolean ARGUMENT_LINKS = !Gate.isSet("NOARGUMENTLINKS");

    private void linksBetweenParameters(MethodInfo methodInfo,
                                        List<Result> params,
                                        MethodLinkedVariables mlv,
                                        Map<Variable, Links> extra) {
        int i = 0;
        assert mlv.ofParameters().size() == methodInfo.parameters().size();
        ParameterInfo expandedVarargs = NO_VARARGS_SLOT ? null : expandedVarargs(methodInfo, params);
        boolean arrayPassed = !NO_VARARGS_SLOT && expandedVarargs == null && passesVarargsArray(methodInfo, params);
        for (Links links : mlv.ofParameters()) {
            if (links != null) {
                for (Link link : links) {
                    ParameterInfo to = Util.parameterPrimaryOrNull(link.to());
                    if (to == null || to.index() == i || to.methodInfo() != methodInfo) {
                        // LEAF (skip) — the callee link's target is not another parameter of this method, or is the
                        // same parameter (a self-link, handled elsewhere): nothing to cross-link here. See Test1,2.
                        // if to's index == i, we're talking the same index, rather than between indices
                        continue;
                    }
                    ParameterInfo fromCheck = methodInfo.parameters().get(i);
                    if (expandedVarargs != null && besideSlot(links, link, expandedVarargs)) continue;
                    if (!fromCheck.isVarArgs() && to.isVarArgs() && !arrayPassed && !Gate.isSet("NOVARTO")) {
                        // LEAF — the link's TARGET is the varargs parameter: fan the to-side out over every
                        // actual argument, with the same per-element weakening as the from-side fan-out.
                        // 'fillAll(Box<T> target, T... vs)' with 'target.t ∈ 1:vs' at 'fillAll(box,a,b)' ->
                        // 'box.t ∈ a' AND 'box.t ∈ b' (previously only the argument at the varargs' own index).
                        LinkNature linkNature = varargsLinkNature(link.linkNature());
                        Variable fromPrimary = params.get(i).links().primary();
                        if (fromPrimary != null) {
                            for (int j = to.index(); j < params.size(); ++j) {
                                Variable argPrimary = params.get(j).links().primary();
                                if (argPrimary != null) {
                                    TranslationMap tm = new VariableTranslationMap(runtime).put(to, argPrimary);
                                    // a slot of the array made at the call is one of the arguments: 'box.t ← a',
                                    // not 'box.t ← a[0]'
                                    Variable perArgTo = to.equals(expandedVarargs) && isSlot(link.to(), to)
                                            ? argPrimary : tm.translateVariableRecursively(link.to());
                                    addCrosslink(fromPrimary, extra, fromCheck, link.from(), linkNature, perArgTo);
                                }
                            }
                        }
                        continue;
                    }
                    Variable toPrimary = params.get(to.index()).links().primary();
                    if (toPrimary != null) {
                        TranslationMap toTm = new VariableTranslationMap(runtime).put(to, toPrimary);
                        Variable translatedTo = toTm.translateVariableRecursively(link.to());

                        ParameterInfo from = methodInfo.parameters().get(i);
                        if (from.isVarArgs() && !arrayPassed) {
                            // LEAF — the 'from' parameter is varargs: fan the link out over every actual argument,
                            // weakening the nature per element (varargsLinkNature) and downgrading each element name.
                            // E.g. 'fillAll(Box<T> target, T... vs)' at 'fillAll(box,a,b)' -> 'box.t∈a, box.t∈b'.
                            LinkNature linkNature = varargsLinkNature(link.linkNature());
                            for (int j = i; j < params.size(); ++j) {
                                Variable fromPrimary = params.get(j).links().primary();
                                if (fromPrimary != null) {
                                    Variable linkFrom = downgrade(link.from(), fromPrimary);
                                    // loop over all the elements in the varargs
                                    addCrosslink(fromPrimary, extra, from, linkFrom, linkNature, translatedTo);
                                }
                            }
                        } else {
                            // LEAF — a plain (non-varargs) parameter: one direct cross-link between the two
                            // arguments. E.g. static 'transfer(Box from, Box to){to.set(from.get());}' -> 'from.t→to.t'.
                            Variable fromPrimary = params.get(i).links().primary();
                            if (fromPrimary != null) {
                                addCrosslink(fromPrimary, extra, from, link.from(), link.linkNature(), translatedTo);
                            }
                        }
                    }
                }
            }
            ++i;
        }
    }

    // CodeLaser/maddi-mod#292: opt-out of reading a slot of an expanded varargs array as the argument
    private static final boolean NO_VARARGS_SLOT = Gate.isSet("NOVARARGSSLOT");

    /** 'fillAll(box, as)': the varargs parameter is the argument, as any other parameter is */
    private static boolean passesVarargsArray(MethodInfo methodInfo, List<Result> params) {
        if (methodInfo.parameters().isEmpty() || params.size() != methodInfo.parameters().size()) return false;
        ParameterInfo last = methodInfo.parameters().getLast();
        Result r = params.get(last.index());
        return last.isVarArgs() && r.getEvaluated() != null && r.getEvaluated().parameterizedType() != null
               && r.getEvaluated().parameterizedType().arrays() >= last.parameterizedType().arrays();
    }

    private static boolean isSlot(Variable v, ParameterInfo varargs) {
        return v instanceof DependentVariable dv && varargs.equals(dv.arrayVariable());
    }

    /*
     'target.t ∈ 1:vs' beside 'target.t ← 1:vs[0]' (and the reverse, '1:vs ∋ target.t' beside '1:vs[0] → target.t'):
     the slot becomes the argument, 'box.t ← a'; the membership would say 'box.t ∈ a' as well, and the two together
     'a ∈ b'. The return value has the same rule (slotKnown).
     */
    private static boolean besideSlot(Links links, Link link, ParameterInfo varargs) {
        if (varargs.equals(link.to()) && link.linkNature() == LinkNatureImpl.IS_ELEMENT_OF) {
            for (Link l : links) {
                if (l.from().equals(link.from()) && l.linkNature().isIdenticalToOrAssignedFromTo()
                    && isSlot(l.to(), varargs)) return true;
            }
        }
        if (varargs.equals(link.from()) && link.linkNature() == LinkNatureImpl.CONTAINS_AS_MEMBER) {
            for (Link l : links) {
                if (l.to().equals(link.to()) && l.linkNature().isIdenticalToOrAssignedFromTo()
                    && isSlot(l.from(), varargs)) return true;
            }
        }
        return false;
    }

    // Given the callee's varargs-element link 'from' and the actual argument's primary, produce the per-element
    // 'from' variable at the call site.
    private Variable downgrade(Variable from, Variable fromPrimary) {
        if (from.parameterizedType().arrays() > 1) {
            // a multi-dimensional varargs ('T[]... rows'): drop one array dimension, and the trailing plural 's'
            // from the name ('rows' -> 'row')
            String simpleName = from.simpleName();
            assert simpleName.length() > 1 && simpleName.endsWith("s");
            ParameterizedType newType = from.parameterizedType().copyWithOneFewerArrays();
            String nameOneFewerS = simpleName.substring(0, simpleName.length() - 1);
            if (from instanceof FieldReference fr) {
                FieldInfo fi = CanonicalVirtuals.translatedField(runtime, fr.fieldInfo().owner(), nameOneFewerS, newType,
                        fr.fieldInfo(), () -> VirtualFieldComputer.newTranslatedField(runtime, nameOneFewerS, newType,
                                fr.fieldInfo().owner()));
                return runtime.newFieldReference(fi, fr.scope(), newType);
            }
            if (from instanceof LocalVariable) {
                return runtime.newLocalVariable(nameOneFewerS, newType);
            }
            throw new UnsupportedOperationException();
        }
        // a single array dimension (the common 'T... vs'), or an already-indexed element (e.g. 'vs[0]', produced by
        // a for-each over the varargs array): the element is the actual argument itself. Covers the varargs param
        // (a LocalVariable), a field ('elements.ts -> t') and a DependentVariable uniformly.
        return fromPrimary;
    }

    private void addCrosslink(Variable fromPrimary,
                              Map<Variable, Links> extra,
                              ParameterInfo from,
                              Variable linkFrom,
                              LinkNature linkNature,
                              Variable translatedTo) {
        Links.Builder builder = new LinksImpl.Builder(fromPrimary);
        TranslationMap fromTm = new VariableTranslationMap(runtime).put(from, fromPrimary);
        Variable translatedFrom = fromTm.translateVariableRecursively(linkFrom);
        if (translatedFrom != null && Util.acceptModificationLink(translatedFrom, translatedTo)) {
            builder.add(translatedFrom, linkNature, translatedTo);
            Links links = builder.build();
            extra.merge(fromPrimary, links, Links::merge);
        } // else: TestVarious,11
    }

    // A varargs argument is a single element of the callee's array parameter, so a whole-collection relationship at
    // the array level weakens to an element-level one for each actual argument. E.g. 'fillAll(Box<T> target, T... vs)'
    // linking 'target.t ⊆ vs' becomes, per argument, 'box.t ∈ a' and 'box.t ∈ b' (see useFill).
    private LinkNature varargsLinkNature(LinkNature linkNature) {
        if (linkNature == LinkNatureImpl.IS_SUBSET_OF) {
            return LinkNatureImpl.IS_ELEMENT_OF; // ⊆ (subset of the array) -> ∈ (element of, per argument)
        }
        if (linkNature == LinkNatureImpl.IS_SUPERSET_OF) {
            return LinkNatureImpl.CONTAINS_AS_MEMBER; // ⊇ -> ∋ (contains, per argument)
        }
        return linkNature; // identity/shares-elements/... unchanged
    }

    // Collector-shaped return (e.g. 'R collect(Collector<? super T,A,R> collector)'): the method is
    // '@Independent(hc=true)' -- its result R shares hidden content with 'this' -- but a parameter of type
    // 'Collector<…,R>' ties the return R to that parameter, so generically R and T are distinct type parameters and the
    // return-HC link is dropped by the shallow summary (`collect: [collector.§tars[-1]⊆this.§ts] --> -`). Realize it
    // here at the concrete call site: if R's concrete hidden content shares a type parameter with the object's, link
    // 'result.§ ⊆ object.§'. 'in.stream().collect(Collectors.toList())' -> 'result.§xs ⊆ stream.§xs' (List<X> and
    // Stream<X> both carry X, resolved to 'in' by the graph); 'Collectors.joining()' (R=String, no hidden content)
    // adds nothing. See TestCollectorSpec.
    /*
     Stream.collect(Supplier<R>, BiConsumer<R, ? super T>, BiConsumer<R, R>): the summary links the result to the
     supplier only ('collect ← Λ0:supplier'), which makes a fresh container, and nothing says the accumulator puts the
     elements into it. 'plugins.stream().collect(LinkedHashMap::new, (m, p) -> m.put(p, p.url), Map::putAll)' read
     independent of 'plugins', though it hands out its mutable elements (the dynamic check's 2h, TestCallResults'
     CC.deprecated). An accumulator: a library method returning its own type parameter R with a functional parameter
     whose SAM takes both an R and one of the object's elements. Its result may hold elements of the object, as a
     whole object or deeper: 'result ∩ object.§ts', the sound reading; a precise one lifts the accumulator's own
     links (the collector's Tier 2). Gate NOACCUMULATORRESULT.
     */
    private static final boolean NO_ACCUMULATOR_RESULT = Gate.isSet("NOACCUMULATORRESULT");

    private static boolean accumulatorShaped(MethodInfo methodInfo) {
        if (!methodInfo.typeInfo().compilationUnit().externalLibrary() || methodInfo.isStatic()) return false;
        TypeParameter r = methodInfo.returnType().typeParameter();
        if (r == null || !r.isMethodTypeParameter() || methodInfo.returnType().arrays() > 0) return false;
        for (ParameterInfo pi : methodInfo.parameters()) {
            ParameterizedType fi = pi.parameterizedType();
            if (fi.typeInfo() == null || !fi.isFunctionalInterface()) continue;
            MethodInfo sam = fi.typeInfo().singleAbstractMethod();
            if (sam == null) continue;
            boolean element = false, result = false;
            for (int j = 0; j < sam.parameters().size(); j++) {
                ParameterizedType formal = sam.parameters().get(j).parameterizedType();
                if (formal.typeParameter() == null || formal.typeParameter().isMethodTypeParameter()) continue;
                int index = formal.typeParameter().getIndex();
                if (index >= fi.parameters().size()) continue;
                ParameterizedType arg = fi.parameters().get(index);
                if (r.equals(arg.typeParameter())) result = true;
                else if (MethodModification.receivesElement(fi, sam, j)) element = true;
            }
            if (element && result) return true;
        }
        return false;
    }

    private Links accumulatorReturnValue(Links returnValue, ParameterizedType concreteReturnType,
                                         Variable objectPrimary) {
        VirtualFields vfObj = virtualFieldComputer.compute(objectPrimary.parameterizedType(), false).virtualFields();
        FieldInfo hcObj = vfObj.hiddenContent();
        if (hcObj == null) return null;
        Variable primary = returnValue.primary() != null ? returnValue.primary()
                : IntermediateVariable.returnValue(runtime, variableCounter.getAndIncrement(), concreteReturnType);
        Variable objHc = runtime.newFieldReference(hcObj, runtime.newVariableExpression(objectPrimary), hcObj.type());
        // face to face, as the collector's 'result.§xs ⊆ object.§xs': the result's hidden content (a map's entries,
        // a list's elements) overlaps the object's; a result without hidden content overlaps as a whole
        FieldInfo hcRet = virtualFieldComputer.compute(concreteReturnType, false).virtualFields().hiddenContent();
        Variable from = hcRet == null ? primary
                : runtime.newFieldReference(hcRet, runtime.newVariableExpression(primary), hcRet.type());
        Links overlap = new LinksImpl.Builder(primary).add(from, LinkNatureImpl.OBJECT_GRAPH_OVERLAPS, objHc).build();
        return returnValue.primary() == null ? overlap : returnValue.merge(overlap);
    }

    private Links collectorReturnValue(MethodInfo methodInfo, ParameterizedType concreteReturnType,
                                       Variable objectPrimary) {
        if (objectPrimary == null || methodInfo.isVoid()) return null;
        // the return type must be a type parameter (R) that is the LAST type argument of some parameter's type
        // (the collector, 'Collector<? super T,A,R>')
        TypeParameter returnTp = methodInfo.returnType().typeParameter();
        if (returnTp == null) return null;
        boolean collectorShaped = methodInfo.parameters().stream().anyMatch(pi -> {
            List<ParameterizedType> args = pi.parameterizedType().parameters();
            return !args.isEmpty() && returnTp.equals(args.getLast().typeParameter());
        });
        if (!collectorShaped) return null;
        // read after the shape, which needs no analysis: read first, every call recorded the callee's independence
        // as an input of the caller's links, and its decision relinked callers that never use it (link cache)
        Value.Independent independent = methodInfo.analysis().getOrDefault(PropertyImpl.INDEPENDENT_METHOD,
                ValueImpl.IndependentImpl.DEPENDENT);
        if (!independent.isIndependentHc()) return null;
        // at concrete types: does ALL of R's hidden content come from the object's hidden content? We require the
        // result's HC type parameters to be a subset of the object's, so the whole result derives from the stream.
        // This fires for accumulating collectors (toList/toSet/toCollection: R=Collection<X>) and for identity-shaped
        // map collectors (toMap(x->x,x->x): Map<X,X>; groupingBy(x->x): Map<X,List<X>>), but NOT for a collector that
        // introduces a foreign type via a key/classifier function (groupingBy(x->x.cat()): Map<Cat,List<X>>), where
        // linking the combined key+value field would wrongly claim the keys come from the stream. Those genuine
        // key/value-function collectors are Tier 2 (deferred).
        VirtualFields vfRet = virtualFieldComputer.compute(concreteReturnType, false).virtualFields();
        VirtualFields vfObj = virtualFieldComputer.compute(objectPrimary.parameterizedType(), false).virtualFields();
        FieldInfo hcRet = vfRet.hiddenContent();
        FieldInfo hcObj = vfObj.hiddenContent();
        if (hcRet == null || hcObj == null) return null;
        Set<TypeParameter> retTps = collectTypeParametersFromVirtualField(hcRet.type());
        // retTps must be non-empty (the result actually carries type-parameter-derived content) and a subset of the
        // object's: an empty retTps (e.g. R=Long from counting()) would satisfy containsAll vacuously and link a
        // scalar result to the stream. See TestCollectorSpec.scalarCollectors.
        // CodeLaser/maddi-mod#138: at concrete types the hidden content is the element type itself ('List<Part>',
        // 'Part[] §$s'), and when Part's fields carry no type parameter, retTps is empty: 'parts.stream().filter(..)
        // .collect(Collectors.toList())' lost its link to 'parts'. The same hidden content on both sides (the same
        // concrete element type) is the accumulating collector's shape. Gate NOCONCRETECOLLECT
        boolean sameConcrete = !NO_CONCRETE_COLLECT && retTps.isEmpty() && !hcRet.type().isTypeParameter()
                               && hcRet.type().typeInfo() != null && hcRet.type().equals(hcObj.type());
        if (!sameConcrete && (retTps.isEmpty()
                              || !collectTypeParametersFromVirtualField(hcObj.type()).containsAll(retTps))) {
            return null;
        }
        Variable newPrimary = IntermediateVariable.returnValue(runtime, variableCounter.getAndIncrement(),
                concreteReturnType);
        Variable retHc = runtime.newFieldReference(hcRet, runtime.newVariableExpression(newPrimary), hcRet.type());
        Variable objHc = runtime.newFieldReference(hcObj, runtime.newVariableExpression(objectPrimary), hcObj.type());
        return new LinksImpl.Builder(newPrimary).add(retHc, LinkNatureImpl.IS_SUBSET_OF, objHc).build();
    }

    /*
     #159: 'in.clone()' on an array is Object.clone(), whose summary relates its result to nothing, so a copy of a
     constructor's array argument linked nothing and the parameter came out independent while the getter handing out
     an element was dependent. A clone shares the elements: 'result.§ ⊆ object.§', as Arrays.copyOf.
     */

    private Links arrayCloneReturnValue(MethodInfo methodInfo, ParameterizedType concreteReturnType,
                                        Variable objectPrimary) {
        if (objectPrimary == null || !"clone".equals(methodInfo.name())
            || !methodInfo.parameters().isEmpty()) {
            return null;
        }
        ParameterizedType objectType = objectPrimary.parameterizedType();
        if (objectType == null || objectType.arrays() == 0 || concreteReturnType.arrays() != objectType.arrays()) {
            return null;
        }
        FieldInfo hcRet = virtualFieldComputer.compute(concreteReturnType, false).virtualFields().hiddenContent();
        FieldInfo hcObj = virtualFieldComputer.compute(objectType, false).virtualFields().hiddenContent();
        if (hcRet == null || hcObj == null) return null;
        Variable newPrimary = IntermediateVariable.returnValue(runtime, variableCounter.getAndIncrement(),
                concreteReturnType);
        Variable retHc = runtime.newFieldReference(hcRet, runtime.newVariableExpression(newPrimary), hcRet.type());
        Variable objHc = runtime.newFieldReference(hcObj, runtime.newVariableExpression(objectPrimary), hcObj.type());
        return new LinksImpl.Builder(newPrimary).add(retHc, LinkNatureImpl.IS_SUBSET_OF, objHc).build();
    }

    /*
     An object the callee made is another object at every call. The callee's marker ('oc:9-49', the position of its
     'new') is replaced by one of this call ('oc:20-13:20-25|9-49'): the position stays, that of the call and the
     calling method are added. With one marker for all calls, the results of two calls of one factory were one object:
     in 'running.add(interest.add(fees))', Money.add returning 'new Money(currency, ..)', the sum had the currency of
     'interest' as well, and a change to an object that holds 'interest' reached it (CodeLaser/maddi-mod#260).
     A marker that went through a call already keeps its position and takes this call in place of the earlier one, so
     that a recursive method's summary does not grow. The price: two objects of one 'new' that reach a method through
     one call are one marker again.
     The same in what a call stores in its receiver; the links between arguments are not done.
     Only for a callee that creates its result in one 'new', or returns an object that exists already. A factory
     that returns one of several new objects (Guava's ImmutableBiMap.copyOf) keeps its markers: named per call as well, they multiply at
     every call on the way up, and each of their faces with them (tens of thousands of links for one variable).
     Gate NOCALLSITEOC: the callee's marker, as before.
     */
    private static final boolean CALL_SITE_OC = !Gate.isSet("NOCALLSITEOC");

    // of the call being translated, one for its return value and for what it stores in its receiver; start and end,
    // because 'a.add(b)' and 'a.add(b).add(c)' start at one position. Null: a call without a source keeps the callee's
    private static String callTag(MethodLinkedVariables mlv, Source source) {
        return CALL_SITE_OC && source != null && returnsOneCreatedObject(mlv.ofReturnValue()) ? source.compact2() : null;
    }

    private static boolean returnsOneCreatedObject(Links ofReturnValue) {
        Variable returned = ofReturnValue.primary();
        Variable created = null;
        for (Link link : ofReturnValue.linkSet()) {
            if (link.linkNature() != LinkNatureImpl.IS_ASSIGNED_FROM || !link.from().equals(returned)) continue;
            // 'if (money == null) return this; return new Money(..)': what exists already (here the receiver, put in
            // the place of 'this') has a name of its own
            if (!(link.to() instanceof ObjectCreationVariable)) continue;
            if (created != null) return false;
            created = link.to();
        }
        return created != null;
    }

    private void callSiteMarker(VariableTranslationMap tm, Variable primary, String callTag) {
        if (!(primary instanceof ObjectCreationVariableImpl oc) || currentMethod == null || callTag == null) return;
        String index = oc.index;
        int bar = index.indexOf('|');
        String position = bar < 0 ? index : index.substring(bar + 1);
        String origin = oc.origin == null ? "" : oc.origin;
        int lt = origin.indexOf('<');
        String site = lt < 0 ? origin : origin.substring(0, lt);
        tm.put(oc, new ObjectCreationVariableImpl(oc.methodInfo(), callTag + "|" + position,
                oc.parameterizedType(), site + "<" + currentMethod.fullyQualifiedName()));
    }

    private LM objectToReturnValue(MethodInfo methodInfo,
                                   ParameterizedType concreteReturnType,
                                   List<Result> params,
                                   MethodLinkedVariables mlv,
                                   Variable objectPrimary,
                                   String callTag) {
        Links ofReturnValue = mlv.ofReturnValue();
        assert !methodInfo.isVoid() || methodInfo.isConstructor()
                : "Cannot be a void function if we have a return variable";
        Variable newPrimary = IntermediateVariable.returnValue(runtime, variableCounter.getAndIncrement(),
                concreteReturnType);
        VariableTranslationMap tm = new VariableTranslationMap(runtime);
        if (objectPrimary != null && NO_SINGLE_THIS) {
            // ExpressionVisitor translated the callee's 'this' (and its supertypes') already
            addThisHierarchyToObjectPrimaryToTmBuilder(methodInfo, tm, objectPrimary);
        }
        // the return value can also contain references to parameters... we should replace them by
        // actual arguments
        ParameterInfo expandedVarargs = expandedVarargs(methodInfo, params);
        List<Variable> varargElements = new ArrayList<>();
        int index = 0;
        for (Result pr : params) {
            ParameterInfo from = methodInfo.parameters().get(Math.min(index, methodInfo.parameters().size() - 1));
            Variable to = Objects.requireNonNullElseGet(pr.links().primary(), () ->
                    IntermediateVariable.parameterValue(variableCounter.getAndIncrement(),
                            pr.getEvaluated().parameterizedType(), pr.getEvaluated()));
            if (from == expandedVarargs) varargElements.add(to);
            tm.put(from, to);
            ++index;
        }
        tm.put(ofReturnValue.primary(), newPrimary);
        if (callTag != null) {
            for (Link link : ofReturnValue.linkSet()) {
                callSiteMarker(tm, Util.primary(link.from()), callTag);
                callSiteMarker(tm, Util.primary(link.to()), callTag);
            }
        }
        Function<Variable, List<Links>> samLinks = v ->
                v instanceof ParameterInfo pi && params.size() > pi.index() ? List.of(params.get(pi.index()).links())
                        : List.of();
        Links.Builder builder = new LinksImpl.Builder(newPrimary);
        Set<Variable> extraModified = new HashSet<>();
        Set<Variable> extraDeepOnly = new HashSet<>();
        for (Link link : ofReturnValue.linkSet()) {
            if (expandedVarargs != null && varargElementsToReturnValue(tm, link, ofReturnValue.primary(), newPrimary,
                    expandedVarargs, varargElements, builder)) {
                continue;
            }
            if (expandedVarargs != null && !NO_VARARGS_WHOLE && varargArrayToReturnValue(tm, link,
                    ofReturnValue.primary(), newPrimary, expandedVarargs, varargElements, builder,
                    ofReturnValue.linkSet())) {
                continue;
            }
            // decoration links (functional-interface '↗/↖' markers) are handled by the FI machinery, not here
            if (!link.linkNature().isDecoration())
                if (link.from().equals(ofReturnValue.primary())) {
                    // LEAF — the from-side IS the return value itself: use the fresh return primary directly.
                    // E.g. 'read←0:box.t' ('box.get()') — the whole return value links to the object's field.
                    translateHandleFunctional(tm, link, newPrimary, link.linkNature(), builder, samLinks,
                            objectPrimary, extraModified, extraDeepOnly);
                } else {
                    // LEAF — the from-side is a PART of the return value (a field/element of it): translate it.
                    // E.g. a factory 'Box<X> makeFromGet(...)' whose return field links: 'makeFromGet.t←0:box.t'.
                    Variable fromTranslated = tm.translateVariableRecursively(link.from());
                    translateHandleFunctional(tm, link, fromTranslated, link.linkNature(), builder, samLinks,
                            objectPrimary, extraModified, extraDeepOnly);
                }
        }
        return new LM(builder.build(), extraModified, extraDeepOnly);
    }

    /*
     The varargs parameter of a call that passes its elements one by one ('mutableListOf(a, b)', 'Arrays.asList(a, b)'),
     rather than an array: null when there is none, or when the call passes the array itself.
     */
    private static ParameterInfo expandedVarargs(MethodInfo methodInfo, List<Result> params) {
        if (methodInfo.parameters().isEmpty()) return null;
        ParameterInfo last = methodInfo.parameters().getLast();
        if (!last.isVarArgs()) return null;
        if (params.size() != methodInfo.parameters().size()) return params.size() >= last.index() ? last : null;
        Result r = params.get(last.index());
        ParameterizedType argType = r.getEvaluated() == null ? null : r.getEvaluated().parameterizedType();
        return argType != null && argType.arrays() < last.parameterizedType().arrays() ? last : null;
    }

    /*
     CodeLaser/maddi-mod#322, on by default since 2026-12-28, opt-out NOVARARGSSAMEELEMENTS:
     'construct(Object... es) { return new Own<>(es); }' may summarise as
     'rv.array.§$s ← 0:es.§$s' too, the same elements rather than some of them. At 'construct(a, b)' that is 'rv.array.§$s ∋ a,
     rv.array.§$s ∋ b' as well; it was translated with b for the array ('rv.array.§$s ← b.§es'). Settable for tests.
     */
    static boolean VARARGS_SAME_ELEMENTS = !Gate.isSet("NOVARARGSSAMEELEMENTS");

    /*
     LEAF — the return value relates to the ELEMENTS of an expanded varargs parameter: each argument is one element.
     'mutableListOf(vararg elements: T)' summarises as 'rv.§ts ⊆ elements.§ts'; at 'mutableListOf(a, b)' the result
     contains each argument, 'rv.§ts ∋ a, rv.§ts ∋ b'. Before CodeLaser/maddi#78 the parameter was mapped to the LAST argument, as if
     it were the array ('rv.§ts ⊆ b.§ts'). Returns false for any other link to the parameter, which keeps the
     translation it had (a source method's 'pick(vararg xs) = xs[0]': 'pick←0:xs[0]', see TestKotlinLinkConditionals).
     */
    private boolean varargElementsToReturnValue(TranslationMap tm, Link link, Variable rvPrimary, Variable newPrimary,
                                             ParameterInfo varargs, List<Variable> elements, Links.Builder builder) {
        if (!(link.to() instanceof FieldReference fr) || !(fr.scope() instanceof VariableExpression ve)
            || !varargs.equals(ve.variable()) || varargs.parameterizedType().arrays() != 1) return false;
        // CodeLaser/maddi-mod#154: the array's own modification face ('asList.§m ≡ 0:a.§mT', a view of the array): the
        // array of an expanded call is fresh, so the result is a view of no argument. Translated, it became the last
        // argument's face ('l.§m ≡ 1:b.§mT'): replacing a slot of the view modified b. Gate NOVARARGSARRAYFACE.
        if (!NO_VARARGS_ARRAY_FACE && Util.isVirtualModificationField(fr.fieldInfo())) return true;
        LinkNature nature = link.linkNature();
        if (nature != LinkNatureImpl.IS_SUBSET_OF && nature != LinkNatureImpl.IS_SUPERSET_OF
            && !(VARARGS_SAME_ELEMENTS && fr.parameterizedType().arrays() == 1
                 && (nature.isIdenticalToOrAssignedFromTo() || nature == LinkNatureImpl.SHARES_ELEMENTS))) return false;
        Variable from = link.from().equals(rvPrimary) ? newPrimary : tm.translateVariableRecursively(link.from());
        for (Variable element : elements) {
            if (Util.acceptModificationLink(from, element)) {
                builder.add(from, LinkNatureImpl.CONTAINS_AS_MEMBER, element);
            }
        }
        return true;
    }

    /*
     LEAF — the return value relates to the varargs ARRAY itself or to one of its slots, at a call that passes the
     elements one by one. The array is made at the call; it is none of the arguments. 'Object[] id(Object... a)
     { return a; }' at 'id(x, y)' returns an array holding x and y: 'rv ∋ x, rv ∋ y'; 'a[0]' is x; a slot at an
     index that is not a constant, or a member of the array, is one of the arguments. The parameter used to be
     translated to the LAST argument ('rv ← y', 'rv ← y[0]'), so guava's 'ImmutableList.of(e1, e2)', whose array is
     the list's own, took e2 for its array and e2 was modified with it. Deeper parts of a slot keep the old
     translation. Gate NOVARARGSWHOLE.
     */
    private static final boolean NO_VARARGS_WHOLE = Gate.isSet("NOVARARGSWHOLE");

    private static boolean slotKnown(Iterable<Link> allLinks, Variable from, ParameterInfo varargs) {
        for (Link l : allLinks) {
            if (l.from().equals(from) && l.linkNature().isIdenticalToOrAssignedFromTo()
                && l.to() instanceof DependentVariable dv && varargs.equals(dv.arrayVariable())
                && dv.indexExpression() instanceof IntConstant) return true;
        }
        return false;
    }

    private boolean varargArrayToReturnValue(TranslationMap tm, Link link, Variable rvPrimary, Variable newPrimary,
                                             ParameterInfo varargs, List<Variable> elements, Links.Builder builder,
                                             Iterable<Link> allLinks) {
        if (varargs.parameterizedType().arrays() != 1 || link.linkNature().isDecoration()) return false;
        Variable to = link.to();
        List<Variable> targets;
        LinkNature nature = link.linkNature();
        if (varargs.equals(to)) {
            if (nature.isIdenticalToOrAssignedFromTo()) {
                nature = LinkNatureImpl.CONTAINS_AS_MEMBER;
                targets = elements;
            } else if (nature == LinkNatureImpl.IS_ELEMENT_OF) {
                // 'first ∈ 0:a' beside 'first ← 0:a[0]': the slot says which argument
                if (slotKnown(allLinks, link.from(), varargs)) return true;
                nature = LinkNatureImpl.IS_ASSIGNED_FROM;
                targets = elements;
            } else if (!NO_VARARGS_ELEMENTS && nature == LinkNatureImpl.SHARES_ELEMENTS && !link.from().equals(rvPrimary)) {
                // #277: 'of.§es ~ 0:vs', the result's elements are the array's: each argument is one of them
                nature = LinkNatureImpl.CONTAINS_AS_MEMBER;
                targets = elements;
            } else {
                return true; // any other relation with the array: it is fresh, and relates to no argument as a whole
            }
        } else if (!NO_VARARGS_ELEMENTS && to instanceof FieldReference fr && fr.scopeVariable() != null
                   && varargs.equals(fr.scopeVariable()) && fr.parameterizedType().arrays() >= 2) {
            return varargHiddenContentToReturnValue(tm, link, rvPrimary, newPrimary, varargs, elements, builder);
        } else if (to instanceof DependentVariable dv && varargs.equals(dv.arrayVariable())) {
            if (dv.indexExpression() instanceof IntConstant ic) {
                int k = ic.constant();
                if (k < 0 || k >= elements.size()) return true; // a slot no argument fills
                targets = List.of(elements.get(k));
            } else {
                targets = elements;
            }
        } else {
            return false;
        }
        Variable from = link.from().equals(rvPrimary) ? newPrimary : tm.translateVariableRecursively(link.from());
        for (Variable element : targets) {
            if (Util.acceptModificationLink(from, element)) builder.add(from, nature, element);
        }
        return true;
    }

    /*
     CodeLaser/maddi-mod#277: the return value relates to the hidden content of an expanded varargs array, the
     objects inside all its elements: 'merge(List<V>... lists)' summarises as 'merge.§es ∩ 0:lists.§ess'. The array
     is made at the call, and its hidden content is that of each argument: 'rv.§es ∩ m.§es, rv.§es ∩ n.§es'. When the
     array's element type is a type parameter ('of(V... vs)', 'ofA.§es ∩ 0:vs.§$ss'), the arguments are themselves
     the hidden content: 'rv.§es ∋ a, rv.§es ∋ b'. Translated as before, the parameter stood for the LAST argument
     only, and modifying the result's elements modified n but not m. Gate NOVARARGSELEMENTS.
     */
    private static final boolean NO_VARARGS_ELEMENTS = Gate.isSet("NOVARARGSELEMENTS");

    private boolean varargHiddenContentToReturnValue(TranslationMap tm, Link link, Variable rvPrimary,
                                                     Variable newPrimary, ParameterInfo varargs,
                                                     List<Variable> elements, Links.Builder builder) {
        Variable from = link.from().equals(rvPrimary) ? newPrimary : tm.translateVariableRecursively(link.from());
        boolean elementIsTypeParameter = varargs.parameterizedType().copyWithOneFewerArrays().isTypeParameter();
        for (Variable element : elements) {
            Variable target;
            LinkNature nature;
            if (elementIsTypeParameter) {
                target = element;
                nature = LinkNatureImpl.CONTAINS_AS_MEMBER;
            } else {
                VirtualFields vf = virtualFieldComputer.compute(element.parameterizedType(), false).virtualFields();
                if (vf == null || vf.hiddenContent() == null) continue;
                target = runtime.newFieldReference(vf.hiddenContent(), runtime.newVariableExpression(element),
                        vf.hiddenContent().type());
                nature = link.linkNature();
            }
            if (Util.acceptModificationLink(from, target)) builder.add(from, nature, target);
        }
        return true;
    }

    // CodeLaser/maddi-mod#304, on by default since 2026-12-23, opt-out NOSTATICFUNCTIONSOURCE. Settable for tests
    public static boolean STATIC_FUNCTION_SOURCE = !Gate.isSet("NOSTATICFUNCTIONSOURCE");

    private void translateHandleFunctional(TranslationMap defaultTm,
                                           Link link,
                                           Variable fromTranslated,
                                           LinkNature linkNature,
                                           Links.Builder builder,
                                           Function<Variable, List<Links>> paramProvider,
                                           Variable objectPrimary,
                                           Set<Variable> extraModified,
                                           Set<Variable> extraDeepOnly) {
        ParameterizedType parameterizedType = link.to().parameterizedType();
        boolean extraTest;
        // Where does this return-value link point? Three leaves:
        if (parameterizedType.isFunctionalInterface()
            && (!SAM_BY_USE || usedAsFunction(parameterizedType, paramProvider.apply(link.to())))) {
            // LEAF A — the return relates to a functional-interface argument (the method lifts a lambda through the
            // data). E.g. 'list.stream().map(mapper)': the result's elements relate to the source's elements via the
            // mapper's own return↔param relationship. Delegated to LinkFunctionalInterface. See TestStreamMapSpec.
            // 'boxes.map { it.part }', static on the JVM: the argument holding the elements plays the object (#304)
            ParameterInfo elements = STATIC_FUNCTION_SOURCE && objectPrimary == null
                                     && link.to() instanceof ParameterInfo function
                    ? MethodModification.elementSource(function) : null;
            LinkFunctionalInterface lift = new LinkFunctionalInterface(runtime, virtualFieldComputer, currentMethod);
            List<LinkFunctionalInterface.Triplet> toAdd = elements != null
                    ? lift.goElements(parameterizedType, fromTranslated, linkNature, builder.primary(),
                    paramProvider.apply(link.to()), defaultTm.translateVariableRecursively(elements))
                    : lift.go(parameterizedType, fromTranslated, linkNature, builder.primary(),
                    paramProvider.apply(link.to()), objectPrimary);
            LinkFunctionalInterface.addResultLinks(builder, toAdd);
            extraTest = true;
        } else if (link.to() instanceof AppliedFunctionalInterfaceVariable applied) {
            // LEAF B — the return relates to an already-applied functional interface: an indirection method that
            // internally calls a passed lambda and returns (part of) its result. Delegated to
            // LinkAppliedFunctionalInterface. See TestModificationFunctional,4.
            LinkAppliedFunctionalInterface handler = new LinkAppliedFunctionalInterface(javaInspector, runtime,
                    linkComputerOptions, virtualFieldComputer, currentMethod, variableData, stage);
            handler.go(builder, paramProvider, applied, extraModified, extraDeepOnly, fromTranslated, linkNature,
                    objectPrimary);
            extraTest = true;
        } else {
            // LEAF C — a plain (non-functional) target: no FI lifting needed. E.g. 'box.get()' -> 'rv←box.t'.
            extraTest = false;
        }
        // Add the direct link unless the functional handling above already produced the outgoing links for a
        // return-variable source (in which case a second, un-lifted link would be spurious).
        if (!extraTest || !isReturnVariable(Util.firstRealVariable(fromTranslated))) {
            Variable toTranslated = defaultTm.translateVariableRecursively(link.to());
            // the translation can hand back a 'from' that does not belong under this builder's primary
            // (hints-era FI shapes, timefold constraint streams): such a link cannot be attributed here —
            // drop it rather than trip the builder's ownership assert and lose the whole element
            if (Util.acceptModificationLink(fromTranslated, toTranslated)
                && (builder.primary() instanceof This || Util.isPartOf(builder.primary(), fromTranslated))) {
                builder.add(fromTranslated, linkNature, toTranslated);
            }
        }
    }

    /*
     Experiment SAMBYUSE (CodeLaser/maddi-mod#225): a type with one abstract method is a function where it is declared
     as one (a standard functional interface, one annotated @FunctionalInterface or extending a standard one:
     FunctionTypes.isLibraryFunctionType) or where the argument is a lambda or a method reference. Otherwise it is
     an object that happens to have one abstract method: langchain4j's 'interface JsonSchemaElement { String
     description(); }' read as a supplier, and the links of the schema passed as argument became what the result's
     fields are assigned from ('withDiscriminator.additionalProperties ← 0:baseType', a key of a map the schema
     overlaps).
     */
    private static final boolean SAM_BY_USE = Util.samByUse("leaf");

    private static boolean usedAsFunction(ParameterizedType type, List<Links> argumentLinks) {
        if (FunctionTypes.isLibraryFunctionType(type)) return true;
        for (Links links : argumentLinks) {
            if (links.primary() instanceof FunctionalInterfaceVariable) return true;
            for (Link l : links) {
                if (Util.primary(l.to()) instanceof FunctionalInterfaceVariable) return true;
            }
        }
        return false;
    }

    private static boolean isReturnVariable(Variable v) {
        return v instanceof ReturnVariable || v instanceof IntermediateVariable iv && iv.isReturnVariable();
    }

    private Links samOfFunctionalInterface(ParameterizedType concreteReturnType,
                                           List<Result> params,
                                           Variable objectPrimary,
                                           Map<Variable, Links> extra) {
        ParameterInfo piPrimary = Util.parameterPrimaryOrNull(objectPrimary);
        if (piPrimary == null) {
            piPrimary = findLinkToParameter(objectPrimary);
        }
        if (piPrimary == null) {
            // LEAF — the lambda being invoked does not resolve to one of the current method's parameters (e.g. a
            // locally-created lambda, or a field): nothing to say about the caller. 'f.apply(x)' where f is unknown.
            return LinksImpl.EMPTY;
        }
        // LEAF — the SAM is invoked on a parameter 'piPrimary' (the Function/Consumer/... argument): decorate that
        // parameter with an AppliedFunctionalInterfaceVariable marker ('$_afi'), and return a link from it, to be
        // resolved once the concrete lambda bound to that parameter is known at the outer call site.
        Variable applied = new AppliedFunctionalInterfaceVariable(runtime,
                variableCounter.getAndIncrement(),
                concreteReturnType,
                piPrimary,
                params);
        Links decoration = new LinksImpl.Builder(objectPrimary).add(LinkNatureImpl.IS_DECORATED_WITH, applied).build();
        extra.put(objectPrimary, decoration);
        return new LinksImpl.Builder(applied).build();
    }

    private ParameterInfo findLinkToParameter(Variable objectPrimary) {
        if (objectPrimary == null || variableData == null) return null;
        return objectPrimary.variableStreamDescend()
                .map(v -> {
                    VariableInfoContainer vic = variableData.variableInfoContainerOrNull(v.fullyQualifiedName());
                    if (vic != null) {
                        VariableInfo vi = vic.best(stage);
                        if (vi.linkedVariables() != null) {
                            return vi.linkedVariables().stream()
                                    .map(l -> Util.parameterPrimaryOrNull(l.to()))
                                    .filter(Objects::nonNull)
                                    .filter(pi -> pi.methodInfo() == currentMethod)
                                    .findFirst().orElse(null);
                        }
                    }
                    return null;
                })
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(null);
    }

    // an opaque CONSUMER argument: a functional-interface parameter/variable whose SAM returns nothing (so it is
    // applied for side effects, and may mutate the elements handed to it), that we cannot see into -- not a lambda /
    // method reference (those are captured as a FunctionalInterfaceVariable) and carrying no captured links. E.g. a
    // plain 'Consumer<X> c' parameter, but NOT a Predicate/Function (whose SAM returns a value: read-only).
    private static boolean isOpaqueConsumerArg(ParameterInfo pi, Result r) {
        if (!Util.functionalAt("consumer", pi.parameterizedType())) return false;
        MethodInfo sam = pi.parameterizedType().typeInfo().singleAbstractMethod();
        if (sam == null || !sam.noReturnValue()) return false;
        Variable primary = r.links().primary();
        return primary != null
               && !(primary instanceof FunctionalInterfaceVariable)
               && r.extra().isEmpty();
    }

    /*
     LEAF 5b — a static method applying a consumer to its FIRST parameter's hidden content, a Kotlin extension function
     on the JVM: `xs.forEach { r = it }` is `CollectionsKt.forEach(xs, action)`, whose summary roots the contract at the
     receiver parameter as Iterable.forEach's is rooted at 'this' (ShallowMethodLinkComputer.receiverConsumer). The first
     argument plays the object, and the lambda is lifted as parametersToObject lifts it (CodeLaser/maddi#94).
     */
    private void receiverConsumers(MethodInfo methodInfo, List<Result> params, MethodLinkedVariables mlv,
                                   Map<Variable, Links> extra) {
        if (methodInfo.parameters().isEmpty() || params.isEmpty() || params.getFirst() == null
            || params.getFirst().links() == null) return;
        ParameterInfo receiver = methodInfo.parameters().getFirst();
        Variable objectPrimary = params.getFirst().links().primary();
        if (objectPrimary == null) return;
        for (int i = 1; i < mlv.ofParameters().size() && i < params.size(); i++) {
            Links links = mlv.ofParameters().get(i);
            if (!receiver.equals(links.primary())) continue;
            ParameterizedType parameterizedType = methodInfo.parameters().get(i).parameterizedType();
            Result r = params.get(i);
            if (r == null || !Util.functionalAt("receiver", parameterizedType) || r.extra().isEmpty()) continue;
            List<Links> linksList = r.extra().map().entrySet().stream()
                    .filter(e -> e.getKey() instanceof ParameterInfo)
                    .map(Map.Entry::getValue)
                    .toList();
            VariableTranslationMap vtm = new VariableTranslationMap(runtime).put(receiver, objectPrimary);
            Links.Builder builder = new LinksImpl.Builder(objectPrimary);
            for (Link link : links) {
                new LinkFunctionalInterface(runtime, virtualFieldComputer, currentMethod)
                        .go(parameterizedType, link.from(), LinkNatureImpl.SHARES_ELEMENTS, builder.primary(), linksList,
                                objectPrimary)
                        .forEach(t -> {
                            Variable from = vtm.translateVariableRecursively(t.from());
                            Variable to = t.to();
                            if (Util.acceptModificationLink(from, to)
                                && LinksImpl.LinkImpl.doNotStackMOnTopOfVirtualField(from)
                                && LinksImpl.LinkImpl.doNotStackMOnTopOfVirtualField(to)) {
                                builder.add(from, t.linkNature(), to);
                            }
                        });
            }
            Links built = builder.build();
            if (!built.isEmpty()) extra.merge(objectPrimary, built, Links::merge);
        }
    }

    /*
     #205: 'entry.setRef(new Strong<>(a))', the setter abstract, with 'r.§v → this.§v': the content of a Strong is its field
     referent, 'entry.§v ← strong.referent'.
     */
    private void contentOfFields(ParameterInfo pi, Link link, Variable translatedFrom, Variable translatedTo,
                                 Links.Builder builder) {
        if (link.linkNature() != LinkNatureImpl.IS_ASSIGNED_TO
            || !(link.from() instanceof FieldReference content) || !pi.equals(content.scopeVariable())
            || !Util.virtual(content.fieldInfo()) || Util.isVirtualModification(content)
            || !(translatedFrom instanceof FieldReference fr) || fr.scopeVariable() == null) return;
        Variable argument = fr.scopeVariable();
        TypeInfo concrete = argument.parameterizedType().typeInfo();
        if (concrete == null) return;
        // 'Ref<K, V> r = strength.make(e, v); entry.setRef(r)': the content is a pair, and what is known of its V goes along
        TypeInfo fromPair = translatedFrom.parameterizedType().typeInfo();
        TypeInfo toPair = translatedTo.parameterizedType().typeInfo();
        if (content.fieldInfo().type().arrays() == 0 && ContentOfFields.isPair(fromPair) && ContentOfFields.isPair(toPair)
            && fromPair.fields().size() == toPair.fields().size()) {
            for (int i = 0; i < fromPair.fields().size(); i++) {
                builder.add(part(translatedTo, toPair.fields().get(i)), LinkNatureImpl.IS_ASSIGNED_FROM,
                        part(translatedFrom, fromPair.fields().get(i)));
            }
        }
        if (concrete == pi.parameterizedType().typeInfo()) return;
        for (FieldInfo field : ContentOfFields.fields(concrete)) {
            ContentOfFields.Held held = ContentOfFields.holds(runtime, content.fieldInfo(), translatedTo, field,
                    pi.parameterizedType());
            if (held != null) {
                builder.add(held.content(), held.nature(), part(argument, field));
            }
        }
    }

    private Variable part(Variable whole, FieldInfo field) {
        return runtime.newFieldReference(field, runtime.newVariableExpression(whole), field.type());
    }

    private @NotNull Links parametersToObject(MethodInfo methodInfo,
                                              Result object,
                                              List<Result> params,
                                              MethodLinkedVariables mlv,
                                              Set<Variable> extraModified,
                                              Set<Variable> extraDeepOnly,
                                              boolean translateThis,
                                              String callTag) {
        Variable objectPrimary = object.links().primary();
        int i = 0;
        Links.Builder builder = new LinksImpl.Builder(objectPrimary);
        VariableTranslationMap tm = new VariableTranslationMap(runtime);
        // a constructor's summary still has the callee's 'this'; a method call's was translated by ExpressionVisitor
        if (translateThis) addThisHierarchyToObjectPrimaryToTmBuilder(methodInfo, tm, objectPrimary);
        for (ParameterInfo pi : methodInfo.parameters()) {
            if (pi.index() < params.size()) {
                Result result = params.get(pi.index());
                if (result != null && result.links() != null) {
                    Variable primary = result.links().primary();
                    tm.put(pi, Objects.requireNonNullElseGet(primary, () ->
                            IntermediateVariable.parameterValue(variableCounter.getAndIncrement(),
                                    result.getEvaluated().parameterizedType(), result.getEvaluated())));
                }
            }
        }
        for (Links links : mlv.ofParameters()) {
            assert links != null;
            ParameterInfo pi = methodInfo.parameters().get(i);
            if (i >= params.size()) continue; // varargs
            Result r = params.get(i);
            boolean expanded = VARARGS_TO_OBJECT && pi == expandedVarargs(methodInfo, params) && !isArray(pi, params);
            for (Link link : links) {
                if (callTag != null) {
                    callSiteMarker(tm, Util.primary(link.from()), callTag);
                    callSiteMarker(tm, Util.primary(link.to()), callTag);
                }
                Variable translatedFrom = tm.translateVariableRecursively(link.from());
                Variable translatedTo = tm.translateVariableRecursively(link.to());
                if (expanded && Util.isPartOf(objectPrimary, translatedTo)
                    && varargArrayToObject(link, links, pi, params, translatedTo, builder)) continue;
                // Only the case "translatedTo is part of the object" contributes a link: we reverse the callee link so
                // that the object part is the primary (e.g. 'param ∈ this' becomes 'this ∋ arg'). The from-side is
                // deliberately not turned into a link (activating it breaks functional-interface/stream linking:
                // TestForEachMethodReference, TestStreamBasics), but it IS used to detect an opaque consumer argument.
                if (Util.acceptModificationLink(translatedFrom, translatedTo)) {
                    if (Util.isPartOf(objectPrimary, translatedTo)) {
                        // LEAF — the argument flows into (part of) the object: reverse the callee link so the object
                        // side is primary. 'set(T v){this.t=v;}' summary 'v→this.t' becomes, at 'box.set(x)', 'box.t←x'
                        // (write); for a two-field 'set(A,B)' each argument lands in its own field (putBoth -> pair.a←a,
                        // pair.b←b); 'copyFrom(dst,src){dst.set(src.get());}' -> 'dst.t←src.t'.
                        builder.add(translatedTo, link.linkNature().reverse(), translatedFrom);
                        if (ContentOfFields.enabled) contentOfFields(pi, link, translatedFrom, translatedTo, builder);
                    } else if (Util.isPartOf(objectPrimary, translatedFrom) && isOpaqueConsumerArg(pi, r)) {
                        // LEAF — an OPAQUE consumer argument (a plain parameter/variable, not a lambda or method
                        // reference we can see into) is passed to a method that applies it to the object's hidden
                        // content, e.g. 'list.forEach(c)' (forEach's summary is 'this.§ts ⊇ action'). A consumer's SAM
                        // returns nothing: it is applied for side effects and might mutate the elements, so -- matching
                        // the manually-written 'for (x : list) c.accept(x)' -- we conservatively mark both the source
                        // and the consumer modified. (A Predicate/Function argument, e.g. filter/map, returns a value
                        // and reads the elements, so it is NOT treated this way: its SAM has a return value.) See
                        // TestStreamForEachSpec. The source is modified in its ELEMENTS only: a consumer cannot
                        // reach the collection itself (#25, deep-only).
                        extraModified.add(translatedTo);
                        extraModified.add(objectPrimary);
                        extraDeepOnly.add(objectPrimary);
                    }
                }
            }
            ParameterizedType parameterizedType = pi.parameterizedType();
            if (parameterizedType.isFunctionalInterface() && !r.extra().isEmpty() && links.primary() != null) {
                // LEAF — the argument is a consumer/functional interface whose captured links live in its extras:
                // lift the source's elements INTO the object's hidden content. E.g. 'list.forEach(target::add)':
                // 'list.§xs ~ target.§es'. Delegated to LinkFunctionalInterface. See TestStreamForEachSpec,
                // TestForEachMethodReference.
                // pi is a consumer, the link information is in the extras

                // link from the method call object (list) into this (not into the parameter, not the return value)
                // returnPrimary ~ this
                // fromTranslated ~ upscale this
                //
                List<Links> linksList = r.extra().map().entrySet().stream()
                        .filter(e -> e.getKey() instanceof ParameterInfo)
                        .map(Map.Entry::getValue)
                        .toList();
                VariableTranslationMap vtm = new VariableTranslationMap(runtime)
                        .put(links.primary(), objectPrimary);
                for (Link link : links) {
                    List<LinkFunctionalInterface.Triplet> toAdd =
                            new LinkFunctionalInterface(runtime, virtualFieldComputer, currentMethod).
                                    go(parameterizedType, link.from(),
                                            LinkNatureImpl.SHARES_ELEMENTS,
                                            builder.primary(),
                                            linksList,
                                            objectPrimary);
                    toAdd.forEach(t -> {
                        Variable from = vtm.translateVariableRecursively(t.from());
                        Variable to = t.to();
                        if (Util.acceptModificationLink(from, to)
                            // skip faces that cannot be represented as a Link (same treatment as
                            // IdVirtualModificationIdenticals.expand; activemq: '§m on this.transactionStore.§…')
                            && LinksImpl.LinkImpl.doNotStackMOnTopOfVirtualField(from)
                            && LinksImpl.LinkImpl.doNotStackMOnTopOfVirtualField(to)) {
                            builder.add(from, t.linkNature(), to);
                        }
                    });
                }
            }
            ++i;
        }
        return builder.build();
    }

    /*
     On unless NOVARARGSTOOBJECT is set: a call that passes the elements of a varargs parameter one by one, on an object
     that keeps the array or something of it. 'AF(F... fs) { this.fs = fs; }' at 'new AF(a, b)' holds an array of a and b:
     'x.fs ∋ a, x.fs ∋ b'. The first argument was taken for the array ('x.fs ← a, x.fs ∋ a[0]'), and the others had no link:
     modifying an element of x modified a, not b. As varargArrayToReturnValue does for the return value.
     Returns false for a link that keeps the translation it had: a deeper part of a slot. Settable for tests.
     */
    static boolean VARARGS_TO_OBJECT = !Gate.isSet("NOVARARGSTOOBJECT");

    // 'new AF(new F[]{a, b})': the value of the argument has the type of an element, its variable that of the array
    private static boolean isArray(ParameterInfo varargs, List<Result> params) {
        if (params.size() != varargs.index() + 1) return false;
        Variable primary = params.get(varargs.index()).links().primary();
        return primary != null && primary.parameterizedType().arrays() >= varargs.parameterizedType().arrays();
    }

    private static boolean varargArrayToObject(Link link, Links allLinks, ParameterInfo varargs, List<Result> params,
                                               Variable partOfObject, Links.Builder builder) {
        if (varargs.parameterizedType().arrays() != 1 || link.linkNature().isDecoration()) return false;
        List<Variable> targets = params.subList(varargs.index(), params.size()).stream()
                .map(r -> r == null || r.links() == null ? null : r.links().primary()).toList();
        LinkNature nature = link.linkNature().reverse();
        Variable from = link.from();
        if (varargs.equals(from)) {
            if (nature == LinkNatureImpl.IS_ELEMENT_OF) {
                // 'this.first ∈ fs' beside 'this.first ← fs[0]': the slot says which argument
                for (Link l : allLinks) {
                    if (l.to().equals(link.to()) && l.linkNature().isIdenticalToOrAssignedFromTo()
                        && isSlot(l.from(), varargs)
                        && ((DependentVariable) l.from()).indexExpression() instanceof IntConstant) return true;
                }
                nature = LinkNatureImpl.IS_ASSIGNED_FROM;
            } else if (nature.isIdenticalToOrAssignedFromTo() || nature == LinkNatureImpl.SHARES_ELEMENTS
                       || nature == LinkNatureImpl.IS_SUBSET_OF || nature == LinkNatureImpl.IS_SUPERSET_OF) {
                nature = LinkNatureImpl.CONTAINS_AS_MEMBER;
            } // else: 'this.arrays.§$s ∋ fs', the object holds the array somewhere inside: so it does each argument
        } else if (isSlot(from, varargs)) {
            if (((DependentVariable) from).indexExpression() instanceof IntConstant ic) {
                int k = ic.constant();
                if (k < 0 || k >= targets.size()) return true; // a slot no argument fills
                targets = targets.subList(k, k + 1);
            }
        } else if (from instanceof FieldReference fr && varargs.equals(fr.scopeVariable())) {
            // the array's own modification: the array is made at the call
            if (Util.isVirtualModificationField(fr.fieldInfo())) return true;
            if (nature != LinkNatureImpl.IS_SUBSET_OF && nature != LinkNatureImpl.IS_SUPERSET_OF
                && nature != LinkNatureImpl.SHARES_ELEMENTS && nature != LinkNatureImpl.OBJECT_GRAPH_OVERLAPS
                || fr.parameterizedType().arrays() != 1) return false;
            nature = LinkNatureImpl.CONTAINS_AS_MEMBER;
        } else {
            return false;
        }
        for (Variable argument : targets) {
            if (argument != null && Util.acceptModificationLink(argument, partOfObject)) {
                builder.add(partOfObject, nature, argument);
            }
        }
        return true;
    }

    // gate NOSINGLETHIS: the callee's 'this' translated twice, in ExpressionVisitor and here (the old route)
    static final boolean NO_SINGLE_THIS = Gate.isSet("NOSINGLETHIS");

    private void addThisHierarchyToObjectPrimaryToTmBuilder(MethodInfo methodInfo,
                                                            VariableTranslationMap tmBuilder,
                                                            Variable objectPrimary) {
        addThisHierarchy(runtime, methodInfo, tmBuilder, objectPrimary);
    }

    static void addThisHierarchy(Runtime runtime, MethodInfo methodInfo, VariableTranslationMap tmBuilder,
                                 Variable objectPrimary) {
        TypeInfo thisType = methodInfo.typeInfo();
        Stream<TypeInfo> stream = Stream.concat(Stream.of(thisType),
                thisType.superTypesExcludingJavaLangObject().stream());
        stream.forEach(ti -> {
            This thisVar = runtime.newThis(ti.asSimpleParameterizedType());
            tmBuilder.put(thisVar, objectPrimary);
        });
    }

}
