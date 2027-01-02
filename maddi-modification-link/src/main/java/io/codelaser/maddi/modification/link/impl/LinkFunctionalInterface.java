package io.codelaser.maddi.modification.link.impl;

import static io.codelaser.maddi.modification.link.impl.LinkNatureImpl.CONTAINS_AS_MEMBER;
import static io.codelaser.maddi.modification.prepwork.Util.virtual;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.info.TypeParameter;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.translate.TranslationMap;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.DependentVariable;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.modification.link.impl.translate.VariableTranslationMap;
import io.codelaser.maddi.modification.link.vf.CanonicalVirtuals;
import io.codelaser.maddi.modification.link.vf.VirtualFieldComputer;
import io.codelaser.maddi.modification.link.vf.VirtualFields;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.variable.Link;
import io.codelaser.maddi.modification.prepwork.variable.LinkNature;
import io.codelaser.maddi.modification.prepwork.variable.Links;
import io.codelaser.maddi.modification.prepwork.variable.ObjectCreationVariable;
import io.codelaser.maddi.modification.prepwork.variable.ReturnVariable;
import io.codelaser.maddi.modification.prepwork.variable.impl.LinksImpl;

/**
 * The FI <em>lifting engine</em>: given the links of the lambda/method-reference bound to an FI parameter (the wrapped
 * {@code FunctionalInterfaceVariable}'s result, as {@code linksList}), produce the {@link Triplet} links that the FI
 * application contributes at the call site. See {@code linking-manual.md} §7.3.
 * <p>
 * Parameters: {@code functionalInterfaceType} = the SAM's type (Function/Consumer/Supplier/…); {@code fromTranslated} =
 * the call-site variable standing for the SAM's "from" side (e.g. the map result's hidden content); {@code linkNature} =
 * the nature to use; {@code returnPrimary} = the map target primary; {@code objectPrimary} = the map source primary.
 * <p>
 * Two shapes dispatched on the SAM: SUPPLIER/CONSUMER (no parameters, or no return value) and FUNCTION (has both).
 */
public record LinkFunctionalInterface(Runtime runtime, VirtualFieldComputer virtualFieldComputer,
                                      MethodInfo currentMethod) {
    private static final Logger LOGGER = LoggerFactory.getLogger(LinkFunctionalInterface.class);

    record Triplet(Variable from, LinkNature linkNature, Variable to) {
    }

    /*
     CodeLaser/maddi-mod#209, opt-out NOSUPPLIEDFIELDS: '() -> new Box(find(key))' applied. What the lambda says of a field of its
     result ('get.owner ≤ this.map') was given the nature of the application itself, ←: the owner was the map, and with it
     went everything the map holds, its columns as well. The result is the object the lambda returns, so its fields keep
     the links they have. Settable for tests.
     */
    public static boolean SUPPLIED_FIELDS = !Gate.isSet("NOSUPPLIEDFIELDS");

    List<Triplet> go(ParameterizedType functionalInterfaceType,
                     Variable fromTranslated,
                     LinkNature linkNature,
                     Variable returnPrimary,
                     List<Links> linksList,
                     Variable objectPrimary) {

        // FUNCTIONAL INTERFACE

        MethodInfo sam = functionalInterfaceType.typeInfo().singleAbstractMethod();
        if (Gate.isSet("LFITRACE")) {
            System.out.println("LFITRACE fi=" + functionalInterfaceType + " fromTranslated=" + fromTranslated
                               + " nature=" + linkNature + " returnPrimary=" + returnPrimary
                               + " objectPrimary=" + objectPrimary + " linksList=" + linksList);
        }
        if (sam == null || linksList.isEmpty()) return List.of();
        // SUPPLIER (no parameters) or CONSUMER (no return value): the SAM has only one "interesting" side.
        // A consumer that captures nothing linkable (e.g. 'list.forEach(x -> sideEffect())') falls through the loop
        // and only its bare CONTAINS_AS_MEMBER connection to the primary is kept (see the links.isEmpty() case below,
        // and TestForEachLambda,6).
        boolean isSupplier = sam.parameters().isEmpty();
        // Kotlin's `(T) -> Unit` is Function1<T, Unit>: its SAM returns R, concretely Unit, which is nothing (CodeLaser/maddi#94)
        boolean isConsumer = sam.noReturnValue() || returnsUnit(functionalInterfaceType);

        // A Kotlin non-local return (CodeLaser/maddi-mod#11): a lambda parameter linked '0:it → find' to the return
        // variable of the method the lambda is applied in (or of one enclosing it). Applying the lambda to the
        // elements may end that method with one of them: 'elements ∋ find', as a `for` loop's `return x` links. A
        // face of the parameter ('0:xs.§$s ∋ find', the lifted result of a lambda nested in this one) is translated
        // onto the elements. Taken out before the shapes below, which would read the return variable as a captured
        // variable of the lambda. A FUNCTION-shaped application without an object (Kotlin's static `map` extension)
        // has no elements to name here, and the value is lost (CodeLaser/maddi#78 territory).
        List<Triplet> nonLocalReturns = new ArrayList<>();
        Variable appliedElements = isSupplier || isConsumer ? fromTranslated
                : objectPrimary == null ? null : hiddenContentOf(objectPrimary);
        List<Links> withoutNonLocalReturns = new ArrayList<>(linksList.size());
        for (Links links : linksList) {
            Links.Builder kept = links.primary() == null ? null : new LinksImpl.Builder(links.primary());
            boolean changed = false;
            for (Link link : links) {
                if (Util.primary(link.to()) instanceof ReturnVariable rv
                    && Util.isOrEncloses(rv.methodInfo(), currentMethod)) {
                    changed = true;
                    if (appliedElements != null) {
                        Variable from;
                        LinkNature nature;
                        if (link.from().equals(links.primary())) {
                            from = appliedElements;
                            nature = link.linkNature() == LinkNatureImpl.IS_ASSIGNED_TO ? CONTAINS_AS_MEMBER
                                    : link.linkNature();
                        } else {
                            from = new VariableTranslationMap(runtime).put(links.primary(), appliedElements)
                                    .translateVariableRecursively(link.from());
                            nature = link.linkNature();
                        }
                        if (from != null && Util.acceptModificationLink(from, link.to())) {
                            nonLocalReturns.add(new Triplet(from, nature, link.to()));
                        }
                    }
                } else if (kept != null) {
                    kept.add(link.from(), link.linkNature(), link.to(), link.mediated());
                }
            }
            withoutNonLocalReturns.add(changed && kept != null ? kept.build() : links);
        }
        linksList = withoutNonLocalReturns;

        if (isSupplier || isConsumer) {
            List<Triplet> result = new ArrayList<>(nonLocalReturns);
            int i = 0;
            for (Links links : linksList) {
                // the slice of a BiConsumer's source is the lambda PARAMETER's: linksList comes from a map of the
                // parameters that have links, so its position is not the parameter's (`(k, v) -> r[0] = v` sliced as
                // the key)
                int sliceIndex = links.primary() instanceof ParameterInfo pi ? pi.index() : i;
                for (Link link : links) {
                    // LEAF — skip a link to the SAM's own return variable (an independent, freshly produced value such
                    // as 'String::valueOf'): there is nothing external to link to.
                    if (!(Util.primary(link.to()) instanceof ReturnVariable)) {
                        Variable from;
                        LinkNature nature = linkNature;
                        if (link.from().equals(links.primary())) {
                            // also accommodate for suppliers
                            if (LinkNatureImpl.IS_ELEMENT_OF.equals(link.linkNature())) {
                                if (sam.parameters().size() >= 2) {
                                    // BiConsumer (e.g. TestForEachLambda,9b)
                                    // 1:ii∈this.map.§$$s[-1], fromTranslated = map.§$$s, from = map.§$$s[-1]
                                    from = createSlice(sliceIndex, fromTranslated, link.from());
                                } else {
                                    // Consumer (e.g. TestForEachLambda,3)
                                    // j->add(j), link 0:j∈this.set.§$s, fromTranslated = list.§$s
                                    from = fromTranslated;
                                }
                            } else if (LinkNatureImpl.IS_ASSIGNED_FROM.equals(link.linkNature())
                                       || LinkNatureImpl.IS_DECORATED_WITH.equals(link.linkNature())) {
                                // ←
                                // implicit Supplier (e.g. TestSupplier,1,1b,2,3)
                                // get←1:alternative, fromTranslated = $__rv1 (result of Supplier.get())
                                // ↗
                                // TestBiConsumer
                                from = fromTranslated;
                            } else if (isConsumer && !isSupplier
                                       && LinkNatureImpl.IS_ASSIGNED_TO.equals(link.linkNature())) {
                                // →: the element is STORED, `x -> r.element = x` (CodeLaser/maddi#94; Kotlin's `var` a lambda
                                // assigns is such a Ref holder): the target holds one of the source's elements, as
                                // after `for (x : xs) r = x`: source.§$s ∋ target
                                from = sam.parameters().size() >= 2
                                        ? createSlice(sliceIndex, fromTranslated, link.from()) : fromTranslated;
                                nature = CONTAINS_AS_MEMBER;
                            } else {
                                from = null; // TODO
                            }
                        } else if (fromTranslated != null) {
                            // Consumer (e.g. Test1,10, forEach(this::doType), 0:typeInfo.§m≡this.§m)
                            // Supplier (e.g. TestSupplier,5,7 ()->this.main.subList(0,2), get.§m≡1:main.§m,get.§xs⊆1:main.§xs)
                            //    both links are translated ->
                            TranslationMap tm = new VariableTranslationMap(runtime)
                                    .put(Util.primary(link.from()), fromTranslated);
                            from = tm.translateVariableRecursively(link.from());
                            if (SUPPLIED_FIELDS && isSupplier && linkNature.isAssignedFrom()) nature = link.linkNature();
                        } else {
                            from = null;
                        }
                        if (from != null && Util.acceptModificationLink(from, link.to())) {
                            Triplet t = new Triplet(from, nature, link.to());
                            result.add(t);
                        }
                    }
                }
                // NB: branch 'optimize' additionally emitted a bare 'fromTranslated ∋ links.primary()' here when
                // links.isEmpty(); openjdk never emits a bare CONTAINS_AS_MEMBER for a consumer (a captured parameter
                // receiver is already represented by its own '~' element link, e.g. 'list.forEach(target::add)' ->
                // 'list.§xs ~ target.§es', and a fully-absorbing/no-op consumer leaves the source unlinked). Dropping
                // that emission keeps the canonical openjdk behaviour. See TestStreamForEachSpec, TestForEach*.
                ++i;
            }
            return result;
        }

        // FUNCTION (SAM has parameters AND a return value): lift the function's return↔parameter relationship from the
        // map source's hidden content to the map target's, e.g. 'stream.map(f)' -> 'result.§ys ⊆ source.§xs'. An
        // unrelated function (result independent of input) produces no link. The trace below follows one concrete case.
        /*
        OUTER
        MLV [-] --> map.§rs~Λ0:function
        pi = function, the parameter in map(Function)
        [rvPrimary = map   (map target, result "from")]
        fromTranslated = $__rv3.§rs    (currently "upscaled/created" for function, directly used for supplier)
        newPrimary/returnPrimary/fromPrimary = $__rv3

        objectPrimary = stream1 (map source, result "to")

        INNER (links from the SAM called 'first')
        links = first<0:ys,first==0:ys[0]
        toPrimaries = ys
        tm3: ys -> stream1 (connection to the map source)
        tm2: first -> $__rv3 (connection to the map target)

        first<0:ys      --->  (first->$__rv3->$__rv3.§xs) < (0:ys->stream1->stream1.§xss)
        first==0:ys[0]  --->  (first->$__rv3->$__rv3.§xs) == X (translation fails)

        translate + upscale = find the right virtual field that matches the dimensions
         */
        List<Triplet> result = new ArrayList<>(nonLocalReturns);
        if (objectPrimary != null && returnPrimary != null) {
            for (Links links : linksList) {
                // a fresh object the function creates ('k -> new ArrayList<>()', tracked as 'oc:..' under
                // trackObjectCreations) is no parameter of the function: mapped onto the map source below, it made
                // the result of 'm.computeIfAbsent(k, X::mk)' assigned from m, and with it from whatever m holds
                // (CodeLaser/maddi-mod#114). The function's result is then as unrelated to its input as without the
                // tracking.
                // in the links' order (CodeLaser/maddi-mod#103): the loop below adds per primary, and an unmodifiable
                // set iterates in an order salted per JVM start. fernflower's SwitchPatternHelper
                // .findNestedLastStatement, an Optional chain with 'p -> { ... return x; ... return null; }', came out
                // 'rv ∩ null' in one JVM and 'rv ≈ null, rv.§$ ≺ null' in the next.
                Stream<Variable> primaries = links.stream().map(l -> Util.primary(l.to()))
                        .filter(v -> !(v instanceof ObjectCreationVariable));
                Set<Variable> toPrimaries = primaries.collect(Collectors.toCollection(LinkedHashSet::new));

                VirtualFields vfMapSource = virtualFieldComputer.compute(objectPrimary.parameterizedType(),
                        false).virtualFields();
                VirtualFields vfMapTarget = virtualFieldComputer.compute(returnPrimary.parameterizedType(),
                        false).virtualFields();
                if (toPrimaries.isEmpty()) {
                    // The function's result carries no hidden content from its source/parameters. If the remaining
                    // primary is the SAM's own return variable (e.g. 'String::valueOf', which returns a fresh String
                    // unrelated to its argument), there is nothing external to link to — adding a link here invents a
                    // phantom relationship to that internal return variable. Only keep a genuine external primary.
                    if (links.primary() != null && !(links.primary() instanceof ReturnVariable)) {
                        result.add(new Triplet(fromTranslated, CONTAINS_AS_MEMBER, links.primary()));
                    }
                }
                // LEAF — the function's result IS derived from its parameter: for each SAM link, translate the "to"
                // side to the map source and the "from" side to the map target, then upscale to the virtual field that
                // matches the concrete dimensions (translateAndRecreateVirtualFields).
                for (Variable newPrimary : toPrimaries) {
                    VariableTranslationMap tmMapSource = new VariableTranslationMap(runtime);
                    if (!Util.isPartOf(objectPrimary, newPrimary)) {
                        tmMapSource.put(newPrimary, objectPrimary);
                    } // else: TestStaticBiFunction,1,2 we don't want this.ix --> this
                    TranslationMap tmMapTarget = new VariableTranslationMap(runtime).put(links.primary(), returnPrimary);
                    for (Link l : links) {
                        Variable from = translateAndRecreateVirtualFields(tmMapTarget, l.from(), vfMapSource, vfMapTarget,
                                false);
                        Variable to = translateAndRecreateVirtualFields(tmMapSource, l.to(), vfMapSource, vfMapTarget,
                                true);
                        LinkNature nature = l.linkNature();
                        /*
                         CodeLaser/maddi-mod#138: 'a -> a.statement()', the function's result a real field of its
                         parameter: the result's elements are in the object graph of the source's ('map.§$s ≤
                         source.§$s', as 'items.get(0).statement()' is '≤ items.§$s'). Translated as is, the field
                         hung off the map source ('$__rv0.statement'), which became a mere '∩'.
                         */
                        if (to instanceof FieldReference toFr && !virtual(toFr)
                            && from != null && from.equals(returnPrimary)
                            && objectPrimary.equals(Util.primary(toFr))
                            && vfMapSource.hiddenContent() != null && vfMapTarget.hiddenContent() != null
                            && (nature == LinkNatureImpl.IS_ASSIGNED_FROM || nature == LinkNatureImpl.IS_IN_OBJECT_GRAPH
                                || nature == LinkNatureImpl.IS_FIELD_OF)) {
                            FieldInfo hcT = vfMapTarget.hiddenContent();
                            FieldInfo hcS = vfMapSource.hiddenContent();
                            from = runtime.newFieldReference(hcT, runtime.newVariableExpression(returnPrimary), hcT.type());
                            to = runtime.newFieldReference(hcS, runtime.newVariableExpression(objectPrimary), hcS.type());
                            nature = LinkNatureImpl.IS_IN_OBJECT_GRAPH;
                        }
                        if (from != null && to != null && Util.acceptModificationLink(from, to)) {
                            result.add(new Triplet(from, nature, to));
                        }
                    }
                }
            }
        }
        return result;
    }

    /*
     CodeLaser/maddi-mod#304: 'boxes.map { it.part }' makes a new collection from the elements of its argument. Unlike a
     stream and the next stage, the two are never the same object: only links between their elements remain, and what
     the function returns of its surroundings ('boxes.map { p }') is an element of the result.
     */
    List<Triplet> goElements(ParameterizedType functionalInterfaceType, Variable fromTranslated, LinkNature linkNature,
                             Variable returnPrimary, List<Links> linksList, Variable source) {
        List<Triplet> result = new ArrayList<>();
        List<Links> ofElements = new ArrayList<>(linksList.size());
        for (Links links : linksList) {
            if (!(links.primary() instanceof ReturnVariable rv)) {
                ofElements.add(links);
                continue;
            }
            Links.Builder kept = new LinksImpl.Builder(rv);
            for (Link link : links) {
                Variable toPrimary = Util.primary(link.to());
                if (toPrimary instanceof ParameterInfo pi && pi.methodInfo() == rv.methodInfo()
                    || toPrimary instanceof ReturnVariable) {
                    kept.add(link.from(), link.linkNature(), link.to(), link.mediated());
                } else if (link.from().equals(rv) && link.linkNature().isAssignedFrom()
                           && Util.acceptModificationLink(fromTranslated, link.to())) {
                    result.add(new Triplet(fromTranslated, CONTAINS_AS_MEMBER, link.to()));
                }
            }
            ofElements.add(kept.build());
        }
        for (Triplet t : go(functionalInterfaceType, fromTranslated, linkNature, returnPrimary, ofElements, source)) {
            if (!Util.isPartOf(returnPrimary, t.from())) {
                result.add(t); // a non-local return
            } else if (t.from().equals(returnPrimary) && t.to().equals(source)) {
                Variable elements = hiddenContentOf(source);
                if (elements != null) result.add(new Triplet(fromTranslated, LinkNatureImpl.IS_SUBSET_OF, elements));
            } else if (t.from() instanceof FieldReference from && t.to() instanceof FieldReference to
                       && virtual(from) && virtual(to) && !Util.isVirtualModificationField(from.fieldInfo())) {
                result.add(t);
            }
        }
        return result;
    }

    /** The source's hidden content (`xs.§$s`): the elements a FUNCTION-shaped application (`map`) feeds the lambda. */
    private Variable hiddenContentOf(Variable objectPrimary) {
        VirtualFields vf = virtualFieldComputer.compute(objectPrimary.parameterizedType(), false).virtualFields();
        FieldInfo hiddenContent = vf == null ? null : vf.hiddenContent();
        if (hiddenContent == null) return null;
        return runtime.newFieldReference(hiddenContent, runtime.newVariableExpression(objectPrimary),
                hiddenContent.type());
    }

    /** `kotlin.jvm.functions.FunctionN<…, Unit>`: the last type argument is the result. */
    private static boolean returnsUnit(ParameterizedType functionalInterfaceType) {
        TypeInfo typeInfo = functionalInterfaceType.typeInfo();
        if (typeInfo == null || !typeInfo.fullyQualifiedName().startsWith("kotlin.jvm.functions.Function")
            || functionalInterfaceType.parameters().isEmpty()) return false;
        ParameterizedType result = functionalInterfaceType.parameters().getLast();
        return result.typeInfo() != null && "kotlin.Unit".equals(result.typeInfo().fullyQualifiedName());
    }

    /*
     Only links of the result: a recursive method applying its function parameter ('T query(Group g, Function<Group,
     T> action)', calling itself, or an overload, with 'action') lifts 'this.§$ ↗ query' too, the recursion's own return
     value, which is no part of this call's result and broke the builder's assertion (hibernate-orm's
     FromClause.queryTableGroups through LinkAppliedFunctionalInterface, queryTableReferences through
     LinkMethodCall.translateHandleFunctional).
     */
    static void addResultLinks(Links.Builder builder, List<Triplet> toAdd) {
        for (Triplet t : toAdd) {
            if (builder.primary() instanceof io.codelaser.maddi.cst.api.variable.This
                || Util.isPartOf(builder.primary(), t.from())) {
                builder.add(t.from(), t.linkNature(), t.to());
            }
        }
    }

    private Variable createSlice(int i, Variable base, Variable sub) {
        // essentially for a BiConsumer: (x,y)-> ...
        // No slice of nothing, nor of the function itself: a BiConsumer handed on ('collect(ref, map::put)', then
        // 'collect(join.ref(), consumer)') arrives with its own decoration link as the source, '1:consumer ↗ $_afi0'
        // (hibernate-orm's CteInsertHandler.addDmlCtes; a null base in a loop body copy of
        // SqmMutationStrategyHelper.forEachSelectableMapping)
        if (base == null || io.codelaser.maddi.modification.common.FunctionTypes.isStandardFunctionalInterface(base.parameterizedType())) return null;
        ParameterizedType sourcePt = sub.parameterizedType();
        String name = sourcePt.typeParameter() != null
                ? VirtualFieldComputer.hiddenContentBaseName(sourcePt.typeParameter().simpleName()) : "$";
        String names = name + "s".repeat(sourcePt.arrays());
        FieldInfo newField = virtualFieldComputer.newField(names, sourcePt,
                VariableTranslationMap.owner(runtime, sourcePt));
        // make a slice
        return SliceFactory.create(runtime, base, -1 - i, newField);
    }

    private Variable translateAndRecreateVirtualFields(TranslationMap tm,
                                                       Variable variable,
                                                       VirtualFields vfMapSource,
                                                       VirtualFields vfMapTarget,
                                                       boolean dimensionsFromMapSource) {
        if (variable instanceof DependentVariable) {
            return null; // TODO see impl/TestStream.testTakeFirst()
        }
        Variable translated = tm.translateVariableRecursively(variable);
        Variable upscaled;
        if (vfMapSource.hiddenContent() == null) return null;
        TypeParameter sourceTp = vfMapSource.hiddenContent().type().typeParameter();
        TypeParameter targetTp = vfMapTarget.hiddenContent() == null
                ? null : vfMapTarget.hiddenContent().type().typeParameter();
        int targetArrays = vfMapTarget.hiddenContent() == null ? 0 : vfMapTarget.hiddenContent().type().arrays();
        int arrays = dimensionsFromMapSource ? vfMapSource.hiddenContent().type().arrays() : targetArrays;
        if (targetTp != null) {
            if (sourceTp != null) {
                ParameterizedType type = vfMapSource.hiddenContent().type().copyWithArrays(arrays);
                String name = VirtualFieldComputer.hiddenContentBaseName(sourceTp.simpleName()) + "s".repeat(arrays);
                Variable primaryOfTranslated = Util.primary(translated);
                TypeInfo owner = VariableTranslationMap.owner(runtime, primaryOfTranslated.parameterizedType());
                FieldInfo newField = virtualFieldComputer.newField(name, type, owner);
                // the scope must be the primary of translated, since we're completely re-creating the virtual field
                upscaled = runtime.newFieldReference(newField, runtime.newVariableExpression(primaryOfTranslated),
                        newField.type());
            } else {
                // TestBiFunction,1
                // vMapSource = §ky,
                // vMapTarget = §x, targetTp = X (TP#0 in C)
                // translated = §__rv0
                // TestStaticBiFunction,2, with arrays == 1
                upscaled = translated;
            }
        } else if (translated instanceof FieldReference frK && virtual(frK)) {
            if (frK.scopeVariable() instanceof FieldReference frKv && virtual(frKv) && arrays > 0) {
                // TestStream,1
                // vfMapSource = XY[] §xys, vfMapTarget = YX[] §yxs
                // variable = return swap.§yx.§x, translated $__rv2.§yx.§x, dim = false
                // variable = entry.§xy.§x, translated stream1.§xy.§x, dim = true
                // what we want: $__rv2.§yxs[-2]  -> replace §yx by §yxs[-2]
                //               stream1.§xys[-1] -> replace §xy by §xys[-1]
                FI correspondingField = correspondingField(frKv, frK.fieldInfo());
                if (correspondingField == null) {
                    // no field of matching type in the container (SAM shapes reachable since the analysis
                    // hints attach to java.util.function): no upscaling mapping exists, keep the translation
                    return translated;
                }
                int sliceIndex = -1 - correspondingField.index;
                // '§xys' is an array of the container §xy has ('XY[] §xys', above), not a container of its own: a
                // second container 'XYS' was a second type for one variable, two variables under identity
                ParameterizedType kvType = frKv.fieldInfo().type();
                TypeInfo newContainerType = kvType.typeInfo();
                ParameterizedType newType = runtime.newParameterizedType(newContainerType, kvType.arrays() + arrays);
                String newFieldName = frKv.fieldInfo().simpleName().replace("§", "")
                                      + "s".repeat(arrays);
                TypeInfo owner = VariableTranslationMap.owner(runtime, frKv.scope().parameterizedType());
                FieldInfo newFieldInfo = virtualFieldComputer.newField(newFieldName, newType, owner);
                FieldReference scope = runtime.newFieldReference(newFieldInfo, frKv.scope(), newFieldInfo.type());
                // make a slice
                // the container is the one the component was found in, by its index
                SliceFactory.FF ff = new SliceFactory.FF(correspondingField.fieldInfo, correspondingField.index);
                assert ff.fieldInfo() != null;
                upscaled = SliceFactory.create(runtime, scope, sliceIndex, ff.fieldInfo());
            } else if (arrays > 0) {
                // TestFunction,2
                // variable = this.§es, translated = optional.§es, arrays = 1
                // what we want  optional.§es -> optional.§xys
                // TestStream,1
                TypeInfo owner = VariableTranslationMap.owner(runtime, frK.scope().parameterizedType());
                VirtualFields vf = dimensionsFromMapSource ? vfMapSource : vfMapTarget;
                FieldInfo newField = CanonicalVirtuals.reowned(runtime, vf.hiddenContent(), owner);
                upscaled = runtime.newFieldReference(newField, frK.scope(), newField.type());
            } else {
                //TestStaticBiFunction,3
                upscaled = translated;
            }
        } else {
            // TestFunction,2 variable = this, translated = $__rv0, what we want  $__rv0.§xy
            // (note that this one equals "fromTranslated" from the 'go' method)
            // vfMapSource §xys, vfMapTarget §xy (still arrays == 0)

            // TestStaticBiFunction,3: both vfMapSource and vfMapTarget have §xy
            int arrayDiff = vfMapSource.hiddenContent().type().arrays() - targetArrays;
            if (arrayDiff == 0) {
                upscaled = translated;
            } else {
                FieldInfo targetField = vfMapTarget.hiddenContent();
                if (targetField != null) {
                    upscaled = runtime.newFieldReference(targetField, runtime.newVariableExpression(translated),
                            targetField.type());
                } else {
                    upscaled = null; // see e.g. Test1,6
                }
            }
        }

        LOGGER.debug("translated and upscale: {} -> {} -> {}", variable, translated, upscaled);
        return upscaled;
    }

    private record FI(FieldInfo fieldInfo, int index) {
    }

    // null when the container type carries no field of the requested type: the caller degrades to the
    // untouched translation (no upscaling mapping exists)
    private static FI correspondingField(FieldReference frKv, FieldInfo sub) {
        int i = 0;
        // the component itself, where the container has it: the first of an equal type is K's for a V of K's type
        List<FieldInfo> fields = frKv.fieldInfo().type().typeInfo().fields();
        for (int j = 0; j < fields.size(); j++) {
            if (fields.get(j) == sub || fields.get(j).equals(sub)) return new FI(fields.get(j), j);
        }
        for (FieldInfo fi : frKv.fieldInfo().type().typeInfo().fields()) {
            if (fi.type().equals(sub.type())) {
                return new FI(fi, i);
            }
            ++i;
        }
        return null;
    }
}
