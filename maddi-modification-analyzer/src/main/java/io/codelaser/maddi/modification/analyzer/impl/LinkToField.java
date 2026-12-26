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

import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.expression.VariableExpression;
import io.codelaser.maddi.cst.api.variable.DependentVariable;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.This;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.modification.common.AnalysisHelper;
import io.codelaser.maddi.modification.common.util.OwnStaticState;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.LinkNatureImpl;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.variable.Link;
import io.codelaser.maddi.modification.prepwork.variable.Links;

/**
 * One link, seen as "does this reach a field of the instance, and how mutable is what it reaches?".
 * <p>
 * Extracted so that the analyzer deciding independence ({@code TypeModIndyAnalyzerImpl.worstLinkToFields}) and the
 * guard explaining a violation ({@code GuardAnalyzerImpl.blameMethodDependent}) share one definition. They must not
 * drift: the guard's job is to name the very link the analyzer's verdict rests on, so a second, hand-rolled notion of
 * "links to a mutable field" would sooner or later blame something other than the cause.
 * <p>
 * A variable CAPTURED from an enclosing method counts as a field of the instance (CodeLaser/maddi-mod#39). The method
 * of a local or anonymous class, or a lambda, that links to a parameter of the method it sits in reaches its own state:
 * the captured variable is the object's synthetic final field, and a caller that modifies what the method returns
 * modifies that state (guava's {@code new ForwardingDeque<T>() { delegate() { return delegate; } }}: read as independent,
 * it made the abstract {@code delegate()} independent through the fold, and every mutator of the six Forwarding* types
 * whose only implementations capture, {@code push}, {@code pop}, ..., non-modifying). The modification side already
 * counted a captured variable as the instance's ({@code copyModificationsIntoMethod}'s closure set); this is the
 * independence side of the same fact. A captured LOCAL variable does not reach the summary's links (the statement-level
 * link to it is not built), so only captured parameters are judged here. Gate {@code NOCAPTURED} restores the
 * fields-only rule, for an A/B.
 */
class LinkToField {

    private static final boolean NO_CAPTURED = Gate.isSet("NOCAPTURED");

    private LinkToField() {
        // utility
    }

    /**
     * The immutability of what {@code link} reaches, when it reaches a field of the instance; {@code null} when the
     * link does not lead to such a field, when its nature carries no type to judge, or when the reached type's
     * immutability is still UNDECIDED. The last case matters: the plain {@code typeImmutable} defaults an undecided
     * source type to MUTABLE, so a verdict derived from it reads a transient as a fact — and the derived
     * independence verdict is overwrite-protected, so the transient freezes (the composed-dogfood hc↔FF fork).
     * Callers that must distinguish "no field to judge" from "field, still undecided" pair this with
     * {@link #reachesJudgeableField}.
     */
    static Value.Immutable immutableOfLinkedField(Link link, MethodInfo methodInfo, AnalysisHelper analysisHelper) {
        Variable primaryTo = Util.firstRealVariable(link.to());
        if (!reaches(link, primaryTo, methodInfo)) return null;
        ParameterizedType type = linkedType(link, primaryTo);
        if (type == null) return null;
        Value.Immutable ofDeclaredType = analysisHelper.typeImmutableNullIfUndecided(type);
        if (ofDeclaredType == null) return null; // undecided source type: no verdict, rather than the MUTABLE default
        Value.Immutable dynamic = primaryTo instanceof FieldReference fr && fr.scopeIsRecursivelyThis()
                ? dynamicImmutabilityOfWholeField(link, primaryTo, fr) : null;
        return dynamic == null ? ofDeclaredType : ofDeclaredType.max(dynamic);
    }

    /*
     A field of the instance, a variable captured from an enclosing method (see the class comment), or the static state
     the method's type owns. Independence is defined against "the fields" (road-to-immutability §045), and "the
     definitions make no distinction between static and instance fields" (§050): a static setter that stores its
     argument in its type's static state, or a static getter that hands it out, links to the type's fields just as an
     instance one does (fernflower's DecompilerContext, CodeLaser/maddi-mod#107). Ownership as for modification
     (OwnStaticState); another type's static state is a static side effect, not dependence. Gate NOSTATICINDEP.
     */
    private static final boolean NO_THIS_CONTENT_INDEP = Gate.isSet("NOTHISCONTENTINDEP");

    /*
     A field of the instance (reachesInstance), or the instance's own hidden faces: 'all.§m ≡ this.§m', 'all.§$s ∋
     this.§$'. An abstract type's content is its subtypes' fields, which no field reference names: fernflower's
     'List<Exprent> getAllExprents() { List<Exprent> l = new ArrayList<>(); getAllExprents(l); return l; }' hands the
     list to the abstract filler, whose links say it shares this.§m, and the result was INDEPENDENT while every
     override filled it with its own subexpressions (CodeLaser/maddi-mod#135). A link to 'this' as a whole object
     ('return this') is not judged here. Gate NOTHISCONTENTINDEP.
     */
    private static boolean reaches(Link link, Variable primaryTo, MethodInfo methodInfo) {
        if (reachesInstance(primaryTo, methodInfo)) return true;
        if (fieldOfThis(link, primaryTo, methodInfo)) return true;
        return !NO_THIS_CONTENT_INDEP && primaryTo instanceof This thisVar && link.to() != primaryTo
               && Util.virtual(link.to()) && methodInfo.typeInfo().isEqualToOrInnerClassOf(thisVar.typeInfo());
    }

    private static boolean reachesInstance(Variable primaryTo, MethodInfo methodInfo) {
        if (primaryTo instanceof FieldReference fr && fr.scopeIsRecursivelyThis()) return true;
        if (!NO_ARRAY_ELEMENT_INDEP && primaryTo instanceof FieldReference fr && throughArrayElementOfThis(fr)) return true;
        if (!NO_STATIC_INDEP && OwnStaticState.staticRoot(primaryTo) instanceof FieldReference root
            && OwnStaticState.owns(methodInfo, root.fieldInfo().owner())) {
            return true;
        }
        if (!NO_THROUGH_CALL && primaryTo instanceof FieldReference fr && fr.scopeVariable() == null
            && fr.scope() instanceof MethodCall mc && mc.object() instanceof VariableExpression ve) {
            // 'this.itl.get().collector', 'X.current.get().collector': a field of what a call on the instance's (or
            // the type's static) state returns is part of that state's object graph (CodeLaser/maddi-mod#107)
            return reachesInstance(ve.variable(), methodInfo);
        }
        if (primaryTo instanceof This thisVar) return false;
        if (!NO_STORED_DEEP && primaryTo instanceof DependentVariable dv && elementOfThis(dv)) return true;
        return isCaptured(primaryTo, methodInfo);
    }

    private static final boolean NO_THROUGH_CALL = Gate.isSet("NOTHROUGHCALL");
    // #309: judge what goes into, or comes out of, a type parameter's field by the value's type; an element of the
    // instance's array is part of the instance, for what is stored in the element's content
    private static final boolean NO_STORED_DEEP = Gate.isSet("NOSTOREDDEEP");
    private static final boolean NO_CONTENT_STORED = Gate.isSet("NOCONTENTSTORED");
    private static final boolean NO_INSIDE_FIELD = Gate.isSet("NOINSIDEFIELD");

    /*
     'this.elements[0].factory': a field of an element of the instance's array field. scopeIsRecursivelyThis follows
     field scopes only, so 'return elements[0].copy()', whose copy shares the element's factory
     ('first.factory ← this.elements[0].factory'), came out independent; fernflower's SFormsFastMapDirect.getCopy,
     whose sets share their factory with the receiver's (the dynamic check's 2c). Gate NOARRAYELEMENTINDEP.
     */
    private static final boolean NO_ARRAY_ELEMENT_INDEP = Gate.isSet("NOARRAYELEMENTINDEP");

    // 'this.table[0:i]', of 'a → this.table*[0:i]*.§v'
    private static boolean elementOfThis(DependentVariable dv) {
        Variable array = dv.arrayVariable();
        while (array instanceof DependentVariable inner) array = inner.arrayVariable();
        return array instanceof FieldReference fr && (fr.scopeIsRecursivelyThis() || throughArrayElementOfThis(fr));
    }

    private static boolean throughArrayElementOfThis(FieldReference fr) {
        Variable scope = fr.scopeVariable();
        while (true) {
            if (scope instanceof DependentVariable dv) {
                scope = dv.arrayVariable();
            } else if (scope instanceof FieldReference sfr) {
                // fr itself is not recursively this (the caller checked), so the walk passed an array element
                if (sfr.scopeIsRecursivelyThis()) return true;
                scope = sfr.scopeVariable();
            } else {
                return false;
            }
        }
    }

    /*
     'getWrapper ≺ this': the value is one of the instance's fields, the links do not say which. fernflower's
     'ClassNode node = this; while (node.type == LAMBDA) node = node.parent; return node.wrapper;' summarises as
     'getWrapper ≺ this.parent, getWrapper ≺ this', and both were left unjudged (only a virtual target was, #107): the
     getter came out independent (the dynamic check's 2c). Judged by the value's own type, as the real-target '≺'
     below. Gate NOFIELDOFINDEP.
     */
    private static final boolean NO_FIELD_OF_INDEP = Gate.isSet("NOFIELDOFINDEP");

    private static boolean fieldOfThis(Link link, Variable primaryTo, MethodInfo methodInfo) {
        return !NO_FIELD_OF_INDEP && link.linkNature().equals(LinkNatureImpl.IS_FIELD_OF) && link.to() == primaryTo
               && primaryTo instanceof This thisVar && methodInfo.typeInfo().isEqualToOrInnerClassOf(thisVar.typeInfo());
    }

    private static final boolean NO_STATIC_INDEP = Gate.isSet("NOSTATICINDEP");

    private static final boolean NO_OBJECT_GRAPH_INDEP = Gate.isSet("NOOBJECTGRAPHINDEP");
    private static final boolean NO_ARRAY_OVERLAP = Gate.isSet("NOARRAYOVERLAP");

    private static final boolean NO_OG_CONTAINS_FIELD = Gate.isSet("NOOGCONTAINSFIELD");
    private static final boolean NO_OG_CONTAINS_ELEMENTS = Gate.isSet("NOOGCONTAINSELEMENTS");
    private static final boolean NO_COULD_MEMBER = Gate.isSet("NOCOULDMEMBER");

    /**
     * Whether {@code variable} (or the variable at the root of its field chain) is a parameter of a method that
     * encloses {@code methodInfo}: the enclosing method of {@code methodInfo}'s local or anonymous class, or of its
     * lambda, through any such chain. The method's own parameters are not captured, nor are a sibling method's
     * (which never reach a summary, {@code LinkComputerImpl.isParameterOfSiblingMethod}).
     */
    static boolean isCaptured(Variable variable, MethodInfo methodInfo) {
        if (NO_CAPTURED) return false;
        Variable root = Util.primary(variable);
        return root instanceof ParameterInfo pi
               && pi.methodInfo() != methodInfo
               && Util.isOrEncloses(pi.methodInfo(), methodInfo);
    }

    /**
     * Whether {@code link} reaches a field of the instance with a judgeable type — i.e. whether
     * {@link #immutableOfLinkedField} could produce a verdict once the type's immutability is decided. A
     * {@code null} verdict on a link that passes this test means UNDECIDED (wait), not "nothing to judge" (skip).
     */
    static boolean reachesJudgeableField(Link link, MethodInfo methodInfo) {
        Variable primaryTo = Util.firstRealVariable(link.to());
        return reaches(link, primaryTo, methodInfo) && linkedType(link, primaryTo) != null;
    }

    /**
     * The type whose immutability {@link #immutableOfLinkedField} judges for this link, or {@code null} when the
     * link does not reach a field of the instance with a judgeable type.
     */
    static ParameterizedType reachedFieldType(Link link, MethodInfo methodInfo) {
        Variable primaryTo = Util.firstRealVariable(link.to());
        if (!reaches(link, primaryTo, methodInfo)) return null;
        return linkedType(link, primaryTo);
    }

    /**
     * FPDUMP_JUDGED: the links that decide a value's independence, each with the type it is judged by. Two links that
     * print alike can end in variables of different types, and so give different verdicts.
     */
    static String judged(Iterable<Link> links, MethodInfo methodInfo, AnalysisHelper analysisHelper) {
        java.util.TreeSet<String> result = new java.util.TreeSet<>();
        for (Link link : links) {
            ParameterizedType type = reachedFieldType(link, methodInfo);
            if (type != null) {
                result.add(link + " :: " + type.detailedString() + " = "
                           + immutableOfLinkedField(link, methodInfo, analysisHelper));
            }
        }
        return result.toString();
    }

    /**
     * The field's dynamic immutability, but only when the link reaches the field as a WHOLE object: a content-tier
     * link ({@code §es}, {@code ∋}, {@code ∈}) reaches an element, which a container-level promise says nothing
     * about. See {@link DynamicImmutability} for the rule.
     */
    private static Value.Immutable dynamicImmutabilityOfWholeField(Link link, Variable primaryTo, FieldReference fr) {
        boolean wholeField = primaryTo == link.to()
                             && (link.linkNature().equals(LinkNatureImpl.IS_ASSIGNED_TO)
                                 || link.linkNature().equals(LinkNatureImpl.IS_ASSIGNED_FROM))
                             || sharesModification(link);
        return wholeField ? DynamicImmutability.ofField(fr.fieldInfo()) : null;
    }

    /**
     * The field of the instance that {@code link} reaches as a whole object ({@code ←}, {@code →}, {@code ∋}, {@code ≥}, or a
     * shared modification), or {@code null}: what the field holds then says more than its declared type.
     */
    static FieldInfo wholeFieldOfThis(Link link) {
        if (!(Util.firstRealVariable(link.to()) instanceof FieldReference fr) || !fr.scopeIsRecursivelyThis()) return null;
        boolean whole = fr == link.to() && (link.linkNature().equals(LinkNatureImpl.IS_ASSIGNED_TO)
                                            || link.linkNature().equals(LinkNatureImpl.IS_ASSIGNED_FROM)
                                            || link.linkNature().equals(LinkNatureImpl.CONTAINS_AS_MEMBER)
                                            || link.linkNature().equals(LinkNatureImpl.OBJECT_GRAPH_CONTAINS))
                        || sharesModification(link);
        return whole ? fr.fieldInfo() : null;
    }

    /** {@code view.§m ≡ this.list.§m}: the two share the field's modification, a plain ≡ (no pass set) */
    static boolean sharesModification(Link link) {
        return link.linkNature().isIdenticalTo() && link.linkNature().pass().isEmpty()
               && Util.isVirtualModification(link.from()) && Util.isVirtualModification(link.to());
    }

    private static ParameterizedType linkedType(Link link, Variable primaryTo) {
        if (primaryTo == link.to() && (
                link.linkNature().equals(LinkNatureImpl.IS_ASSIGNED_TO)
                || link.linkNature().equals(LinkNatureImpl.IS_ASSIGNED_FROM))) {
            // this.set ← 0:set, TestFieldAnalyzer,1,2;
            // 'a → this.cells[0:i].v', a field 'V v' of a Cell<Mu>: the value's own type says more than V (#309)
            if (!NO_STORED_DEEP && primaryTo.parameterizedType().isTypeParameter() && !Util.virtual(link.from())
                && !link.from().parameterizedType().isTypeParameter()) {
                return link.from().parameterizedType();
            }
            return primaryTo.parameterizedType();
        }
        if (link.linkNature().equals(LinkNatureImpl.SHARES_ELEMENTS)
            || link.linkNature().equals(LinkNatureImpl.IS_SUBSET_OF)
            || link.linkNature().equals(LinkNatureImpl.IS_SUPERSET_OF)) {
            // 0:set.§cs⊇this.set.§cs, TestFieldAnalyzer,3. ⊆ is the same shared-content reach as ~/⊇
            // seen from the other side, and the link engine's combination lattice emits either variant
            // for the same pair depending on combination order (run-to-run): judging one while skipping
            // the other manufactured a verdict fork out of a cosmetic emission choice
            // (docs/design/eventual-info-hierarchy.md §"The independence sampling round").
            return declaredContentType(link.to());
        }
        if (sharesModification(link)) {
            // view.§m ≡ this.list.§m: a view of the field (Collections.unmodifiableList, synchronizedList), whatever
            // modifies the field shows through the result; judged as the whole field (CodeLaser/maddi-mod#60). The ☷
            // variant (a pass set) is an exception list, TypeModIndyAnalyzerImpl.withDependentExceptions
            return primaryTo.parameterizedType();
        }
        if (link.linkNature().equals(LinkNatureImpl.CONTAINS_AS_MEMBER)
            || !NO_COULD_MEMBER && link.linkNature().equals(LinkNatureImpl.COULD_CONTAIN_AS_MEMBER)
               && !Util.virtual(link.to())) {
            // 0:element ∋ this.set.§cs; 'r.§$s ∋? this.first', a list that may hold the field's object (fernflower's
            // Statement.getReversePostOrderList, filled from a local stack). Only a real object on the member side:
            // '∋?'/'∈?' between hidden contents is the engine's speculation, 'print(q)' gave 'q.§$s ∋? this.f.§$'
            // and 'q.§$ ∈? SymbolEnum.DOT.§$s', and judged, Element, Statement and MethodInfo fell to @FinalFields
            // (TestEventualRatchet). Gate NOCOULDMEMBER
            return link.to().parameterizedType();
        }
        if (link.linkNature().equals(LinkNatureImpl.IS_ELEMENT_OF)
            || !NO_COULD_MEMBER && link.linkNature().equals(LinkNatureImpl.COULD_BE_ELEMENT_OF)
               && !Util.virtual(link.from())) {
            //getFile∈this._mruFileList.§es
            return link.from().parameterizedType();
        }
        if (!NO_FIELD_OF_INDEP && link.linkNature().equals(LinkNatureImpl.IS_FIELD_OF) && !Util.virtual(link.to())
            && !Util.virtual(link.from())) {
            // 'getWrapper ≺ this.parent', 'getWrapper ≺ this' (fieldOfThis): the value is a field of an object in the
            // instance's graph, or of the instance itself; judged by the value's type. Gate NOFIELDOFINDEP
            return link.from().parameterizedType();
        }
        if (!NO_THROUGH_CALL && link.linkNature().equals(LinkNatureImpl.IS_FIELD_OF) && Util.virtual(link.to())) {
            // 'getTL ≺ X.current.§$': the value is a field of the object held as the field's content (a ThreadLocal's,
            // an AtomicReference's), as '∈' is an element of it (CodeLaser/maddi-mod#107)
            return link.from().parameterizedType();
        }
        if (!NO_THROUGH_CALL && link.linkNature().equals(LinkNatureImpl.IS_ASSIGNED_FROM) && primaryTo != link.to()
            && Util.virtual(link.to()) && !Util.virtual(link.from())) {
            // 'instTL ← this.itl.§$': 'return itl.get()' hands out the object the field holds as its content
            return link.from().parameterizedType();
        }
        if (!NO_CONTENT_STORED && link.linkNature().equals(LinkNatureImpl.IS_ASSIGNED_TO) && primaryTo != link.to()
            && Util.virtual(link.to()) && !Util.isVirtualModification(link.to()) && !Util.virtual(link.from())) {
            // '0:a → this.mu*.§v': 'mu.set(a)' makes the argument the content of the object the field holds; judged
            // by the value's type, as the reading side just above (CodeLaser/maddi-mod#309). Gate NOCONTENTSTORED
            return link.from().parameterizedType();
        }
        if (!NO_OBJECT_GRAPH_INDEP && link.linkNature().equals(LinkNatureImpl.IS_IN_OBJECT_GRAPH)
            && Util.virtual(link.to()) && !Util.isVirtualModification(link.to())) {
            // 'copy.§$s ≤ this.map.§$$s[-2]': 'new ArrayList<>(map.get(k))' holds objects from inside the field's hidden
            // content, the elements of one of its values. Judged by what is shared, the FROM side's type without its
            // arrays (Edge), the same type the ⊆/~ variant judges for a copy of the field's own list, so the two
            // emissions agree (CodeLaser/maddi-mod#112). A parameter stored inside an element of the field's content
            // ('t ≤ this.events.§$s') is dependent too: it sits in accessible content (#119). Gate NOOBJECTGRAPHINDEP
            return link.from().parameterizedType().copyWithoutArrays();
        }
        if (!NO_INSIDE_FIELD && link.linkNature().equals(LinkNatureImpl.IS_IN_OBJECT_GRAPH)
            && primaryTo == link.to() && !Util.virtual(link.to()) && !Util.virtual(link.from())
            && !(OwnStaticState.staticRoot(primaryTo) instanceof FieldReference)) {
            // '1:a ≤ this.segs': 'int h = hash(k); segs[h].set(a)' stores the argument in an element of the field's
            // array, at an index the summary cannot name; with a nameable one there is also the exact
            // '1:a → this.segs[0:i].held'. Both are judged by the value's type (CodeLaser/maddi-mod#309).
            // Only between two real variables, and not for a static field: a method that returns either a shared
            // constant or a new object (vavr's 'append', by 'wrap(copy)', returns Array.EMPTY or a new Array) has
            // '0:element ≤ Array.EMPTY', what is inside the one alternative told of the other. The price: an argument
            // stored in an element of a static array, at such an index, is still missed. Gate NOINSIDEFIELD
            return link.from().parameterizedType().copyWithoutArrays();
        }
        if (link.linkNature().equals(LinkNatureImpl.OBJECT_GRAPH_OVERLAPS)) {
            ParameterizedType hidden = hiddenArrayComponent(link.from(), link.to());
            if (hidden != null) return hidden;
        }
        if (!NO_OBJECT_GRAPH_INDEP && link.linkNature().equals(LinkNatureImpl.OBJECT_GRAPH_OVERLAPS)
            && elementSet(link.from()) && elementSet(link.to())) {
            // 'res.§$s ∩ this.map.§$$s[-2]': 'res.addAll(map.get(k))', or 'res.add(e)' for each e of it, fills a new
            // list with the elements of one of the field's values, as the copy constructor's '≤' above does. Only
            // between two element sets: there the shared objects are elements, of the FROM side's element type.
            // The witness is fernflower's Statement.getEdges, whose gathering branch made getAllSuccessorEdges
            // INDEPENDENT while its callers wrote the edges (CodeLaser/maddi-mod#134).
            // Not a single hidden content on either side: of 'print.§$ ∩ this.concreteReturnType.§$' (a new
            // OutputBuilder holding what the type's print added) nothing says what is shared, and judging the
            // builder's own type made every print(Qualification) dependent: maddi's Element, Statement and
            // ParameterizedType fell to @FinalFields (TestEventualRatchet, 2026-11-17). 'methodModifiers.§$s ∩
            // this.inspection.§$' (MethodInfo) is the same overlap with what a holder's get() returns: unjudged,
            // as before #134. A '∩' between variables stays unjudged, below.
            return link.from().parameterizedType().copyWithoutArrays();
        }
        if (!NO_OG_CONTAINS_FIELD && link.linkNature().equals(LinkNatureImpl.OBJECT_GRAPH_CONTAINS)
            && primaryTo == link.to() && !Util.virtual(link.to())) {
            // 'r0.pairs.§$s ≥ this.left': the field's object itself sits inside the result's graph, here wrapped in a
            // record in a list ('r.add(left, t)' with 'pairs.add(new Pair(e, t))'). Judged as the whole field, as
            // '←' is: the field's own type. fernflower's AssignmentExprent.checkExprTypeBounds, whose result holds
            // the receiver's subexpressions (the dynamic check's 2c). Gate NOOGCONTAINSFIELD.
            return primaryTo.parameterizedType();
        }
        if (!NO_OG_CONTAINS_ELEMENTS && link.linkNature().equals(LinkNatureImpl.OBJECT_GRAPH_CONTAINS)
            && elementSet(link.to()) && link.to() instanceof FieldReference content && content.scopeVariable() == primaryTo) {
            // '0:p ≥ this.list.§es': the elements of the field are in the parameter's graph. The detailed form of the same
            // fact, 'p.list.§es ~ this.list.§es', is judged by the elements' type, and so is this one, so that a summary
            // at object level gives the same verdict (CodeLaser/maddi-mod#315). Only the elements of the field itself:
            // not a single hidden content ('this.f.§$'), nor what is deeper. Gate NOOGCONTAINSELEMENTS.
            return declaredContentType(link.to());
        }
        // deliberately NOT judged: ≥ (object graph, the other direction) other than a whole field or its elements above, and ∩ (overlap) other than the element-set
        // case above; ≤ only as above, by its from(). ≤'s to() is the whole container,
        // so judging that reads a DIFFERENT type than the ~/⊆ face variants judge for the same pair, which
        // would re-open the variance fork from the other side; ∩ is a speculative overlap, present
        // identically in both measured worlds. Extend only with a concrete variance witness in hand.
        return null;
    }

    /*
     The type of the elements a content variable holds, by its scope's declared type where the variable's own type is a
     type parameter: equal virtual fields are one position whatever binding made them, and the one at hand may carry
     another binding's type ('this.flat.§$s' typed 'T[]', made by a generic translation, for the content of an
     'FSet[]' field), which judged FSet's elements as hidden content (virtual-identity-plan D5,
     TestTwoDimensionalArrayLoop). The scope's type says what they are: an array's element type, or the type argument
     at that type parameter's index.
     */
    private static ParameterizedType declaredContentType(Variable v) {
        ParameterizedType own = v.parameterizedType().copyWithoutArrays();
        if (own.typeParameter() == null || !(v instanceof FieldReference fr) || !Util.virtual(fr)
            || fr.scopeVariable() == null) {
            return own;
        }
        ParameterizedType scope = fr.scopeVariable().parameterizedType();
        if (scope.arrays() > 0) return scope.copyWithoutArrays();
        var tp = own.typeParameter();
        if (scope.typeInfo() != null && tp.getOwner().isLeft() && tp.getOwner().getLeft() == scope.typeInfo()
            && tp.getIndex() < scope.parameters().size()) {
            return scope.parameters().get(tp.getIndex()).copyWithoutArrays();
        }
        return own;
    }

    // gate: after the mark, judge the content of a whole object by that object's type
    private static final boolean NO_WHOLE_CONTENT = Gate.isSet("NOWHOLECONTENT");

    /**
     * For a link whose FROM side does not say what is shared: the type of the content on the instance's side, else
     * {@code null}. {@code print.§$s ∩ this.block.statements.§es} is judged by the type of its from() (linkedType),
     * which is the OutputBuilder itself: a hidden content of a whole object carries that object's type. What is shared
     * is in the instance as well, among the statements. Only good for the question whether the shared content commits:
     * before the mark, linkedType's answer stands ({@code this.queryRouter = new DefaultQueryRouter(retriever)} in
     * langchain4j's DefaultRetrievalAugmentorBuilder is dependent by it, and rightly).
     */
    static ParameterizedType contentOnInstanceSide(Link link) {
        if (NO_WHOLE_CONTENT || !contentOfWholeObject(link.from())
            || !Util.virtual(link.to()) || Util.isVirtualModification(link.to())
            || !link.linkNature().equals(LinkNatureImpl.IS_IN_OBJECT_GRAPH)
               && !link.linkNature().equals(LinkNatureImpl.OBJECT_GRAPH_OVERLAPS)) {
            return null;
        }
        return declaredContentType(link.to());
    }

    // 'print.§$', 'print.§$s', typed as 'print'; not 'box.§t' or 'list.§$s', nor the elements of an array 'Node[] a'
    private static boolean contentOfWholeObject(Variable v) {
        return v instanceof FieldReference fr && Util.virtual(fr) && !Util.isVirtualModification(fr)
               && fr.scopeVariable() != null && fr.scopeVariable().parameterizedType().arrays() == 0
               && fr.parameterizedType().typeInfo() != null
               && fr.parameterizedType().typeInfo() == fr.scopeVariable().parameterizedType().typeInfo();
    }

    // a hidden content that is a set of elements ('l.§$s', 'm.§$$s[-2]'), not a single object ('h.§$') nor '§m'
    private static boolean elementSet(Variable v) {
        return Util.virtual(v) && !Util.isVirtualModification(v) && v.parameterizedType().arrays() > 0;
    }

    /*
     A real array is the set of its elements, facing an element set: 'dst ∩ this.multimap.map.values.§ess' (Guava's
     ImmutableMultimap.Values.copyIntoArray, 'offset = valueCollection.copyIntoArray(dst, offset)' for each of the
     map's collections) fills the argument array with elements of the field's values, as 'dst ~ this.§es' does for the
     receiver's own (Graph.invalidEdge). What the two can share is the array's component, and only hidden content
     (a type parameter, Object) is judged: an int[] ('collinstr.§es ∩ StructMethod.opr_iconst', fernflower's
     parseBytecode) shares nothing, and an Entry[] filled with new entries around a map's keys and values
     ('0:map.§<$S$>s ∩ this.mapBuilder.entries') shares the keys and values, not the entries. Two real arrays
     ('copy.elements ∩ this.elements', TestCopyLoopDependence) stay an unjudged overlap between variables.
     CodeLaser/maddi-mod#188, gate NOARRAYOVERLAP.
     */
    private static ParameterizedType hiddenArrayComponent(Variable from, Variable to) {
        if (NO_ARRAY_OVERLAP) return null;
        Variable array = realArray(from) && elementSet(to) ? from : elementSet(from) && realArray(to) ? to : null;
        if (array == null) return null;
        ParameterizedType component = array.parameterizedType().copyWithoutArrays();
        return component.isTypeParameter() || AnalysisHelper.isPlainObject(component) ? component : null;
    }

    private static boolean realArray(Variable v) {
        return !Util.virtual(v) && v.parameterizedType().arrays() > 0;
    }

    /**
     * The field (or captured variable) the first dependence-causing link of {@code links} reaches: the one that makes
     * {@code worstLinkToFields} return DEPENDENT, i.e. the first link to a field of the instance whose reached type is
     * mutable. {@code null} when no link is that link.
     */
    static Variable firstDependentLinkToField(Links links, MethodInfo methodInfo, AnalysisHelper analysisHelper) {
        for (Link link : links) {
            Value.Immutable immutable = immutableOfLinkedField(link, methodInfo, analysisHelper);
            if (immutable != null && immutable.isMutable()) {
                return Util.firstRealVariable(link.to());
            }
        }
        return null;
    }
}
