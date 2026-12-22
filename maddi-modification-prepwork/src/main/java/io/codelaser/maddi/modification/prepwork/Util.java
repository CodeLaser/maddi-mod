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

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.stream.Stream;

import org.jetbrains.annotations.NotNull;

import io.codelaser.maddi.cst.api.element.Element;
import io.codelaser.maddi.cst.api.expression.TypeExpression;
import io.codelaser.maddi.cst.api.expression.AnnotationExpression;
import io.codelaser.maddi.cst.api.expression.IntConstant;
import io.codelaser.maddi.cst.api.expression.Lambda;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.info.TypeParameter;
import io.codelaser.maddi.cst.api.statement.Block;
import io.codelaser.maddi.cst.api.statement.ThrowStatement;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.*;
import io.codelaser.maddi.cst.api.analysis.Property;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.prepwork.variable.ReturnVariable;
import io.codelaser.maddi.modification.common.AnalysisHelper;

public class Util {

    /**
     * A PLACEHOLDER: an overridable instance method whose body only throws -- Eclipse Collections'
     * {@code default MutableByteList sortThis(ByteComparator c) { throw new UnsupportedOperationException(...); }},
     * overridden by {@code ByteArrayList} with a body that sorts. Its own body says nothing about what a call
     * through it does: every call that completes reaches an override. So, like an abstract method, it collects its
     * implementations (prepwork) and its RECEIVER and PARAMETER MODIFICATION is their union (engine work list O2).
     * Every other default or concrete method keeps its own body's verdict (the engine does not compute a dispatch
     * union; see ShadowModificationPass E6), and a placeholder keeps its body's verdict on everything else but
     * independence, which is its implementations' too (TypeModIndyAnalyzerImpl, gate NOPLACEHOLDERINDEPENDENCE).
     */
    public static boolean isThrowOnlyPlaceholder(MethodInfo methodInfo) {
        if (methodInfo.isAbstract() || methodInfo.isStatic() || methodInfo.isConstructor() || methodInfo.isFinal()
            || methodInfo.access().isPrivate()) {
            return false;
        }
        Block body = methodInfo.methodBody();
        return body != null && body.statements().size() == 1
               && body.statements().getFirst() instanceof ThrowStatement;
    }

    /**
     * Whether a method's receiver/parameter modification is the union over its implementations: an abstract method,
     * or a {@link #isThrowOnlyPlaceholder placeholder} that has at least one (registered by prepwork).
     */
    public static boolean unionOverImplementations(MethodInfo methodInfo) {
        return methodInfo.isAbstract()
               || isThrowOnlyPlaceholder(methodInfo)
                  && !methodInfo.analysis().getOrDefault(PropertyImpl.IMPLEMENTATIONS,
                ValueImpl.SetOfMethodInfoImpl.EMPTY).isEmpty();
    }

    /**
     * CodeLaser/maddi-mod#117, a soundness rule for the structural verdict. Hidden and accessible content may share
     * objects: fernflower's Statement keeps its children in 'stats' (hidden content, elements of a collection) and the
     * first of them again in 'first' (accessible, a field of type Statement). Modifying an element of 'stats' may then
     * modify the object 'first' points to. Up the owner chain of the container ('sequence' for
     * 'sequence.stats.§$s'), the first owner whose type has another non-static field whose type is compatible with
     * the element's: assignable one way or the other, on the erasure. A field whose type is a type parameter is
     * hidden content itself and does not count; a field of type Object counts. Null when there is none.
     * Gate NOHIDDENALIAS.
     */
    public static Variable hiddenAliasOwner(Variable containerFace, Variable element) {
        if (NO_HIDDEN_ALIAS) return null;
        Variable container = firstRealVariable(containerFace);
        if (!(container instanceof FieldReference)) return null;
        ParameterizedType elementType = element.parameterizedType();
        if (elementType == null || elementType.isTypeParameter()) return null;
        if (elementType.bestTypeInfo() == null) return null;
        Variable v = container;
        while (v instanceof FieldReference fr) {
            Variable owner = fr.scopeVariable();
            if (owner == null || owner.parameterizedType() == null) return null;
            TypeInfo ownerType = owner.parameterizedType().bestTypeInfo();
            if (ownerType != null && hasCompatibleField(ownerType, fr.fieldInfo(), elementType)) {
                return owner;
            }
            v = owner;
        }
        return null;
    }

    public static final boolean NO_HIDDEN_ALIAS = System.getenv("NOHIDDENALIAS") != null;

    /*
     CodeLaser/maddi-mod#130, the definition of a structural modification (Bart, 2026-11-19): a write is a structural
     modification of p when the object written is p's accessible content, reached by SOME path of accessible fields in
     the heap the call leaves, whichever path the method took to it. Accessible content is judged by declared types:
     the fields of the declared type and its supertypes, not a subclass's (IfStatement.ifedge, seen through 'Statement
     parent', is hidden content of Statement); a field typed by a type parameter or Object is hidden. The elements of
     a JDK container are hidden content of the container, but accessible content of the type that declared the field
     with that type argument (#159, the holder's view: to List<E> its elements are E, to the type that wrote
     'List<Item> items' they are Items). An object a method reaches through hidden content (an element of p's edge
     list) may so be accessible content of p as well: fernflower's 'edge.getDestination().addLabeledEdge(edge)' writes a
     Statement, and a Statement is accessible content of the Statement p ('parent', 'first'; p itself). The run-time
     check (rust codelaser-dynamic-modification, Walk) follows the same definition. Gate NOACCESSIBLEREACH.
     Three approximations, accepted by Bart on 2026-11-19 and described in the book (§080, 'structural-definition'):
     (a) a call compares the written object and the application objects it holds, not its JDK containers
     (mayBeAccessibleContent, exact = false); (b) the owner's own type counts only through a field back to it
     (accessibleTypes), a container field 'List<Leaf> children' included since #159; (c) the fixpoint engine cannot
     tell a direct write from a call, so it is coarser than the reachability pass (WriteLinksAndModification.mayAliasAccessibleField, TestAccessibleReach 'reset').
     */
    public static final boolean NO_ACCESSIBLE_REACH = System.getenv("NOACCESSIBLEREACH") != null;
    private static final int ACCESSIBLE_TYPES_LIMIT = 400;
    /*
     Keyed by name, but a hit only for the very same TypeInfo. A name is not a type: the gate runs many tests in one
     JVM, and three of them declare their own a.b.X.St; the first one's accessible types answered for the others
     (TestAccessibleReach 'lift' not structural, gate 44510614747). Likewise a type re-parsed after an edit.
     */
    private record AccessibleTypes(TypeInfo root, List<ParameterizedType> types) {
    }

    private static final java.util.Map<String, AccessibleTypes> ACCESSIBLE_TYPES =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The declared types of the accessible content of an object of declared type {@code type}, reached through at
     * least one field: the type itself only when a field leads back to it ('Statement parent', or since #159 the
     * type argument of 'List<Leaf> children'). Closed over the non-static fields of each type and its supertypes, a
     * field typed by a type parameter or {@code Object} left out (hidden content), an array field with its element
     * type (unless that is hidden). A generic type is a member per instantiation, and its type arguments are walked
     * (#159, the holder's view): the type that declared 'List<Item> items' wrote Item. Not for the root: an object
     * whose own type is the container has no holder that wrote the argument, its elements are hidden content. The
     * JDK's own fields are not walked: they are their implementation (the run-time check does not walk them either).
     */
    public static List<ParameterizedType> accessibleTypes(ParameterizedType type) {
        TypeInfo root = type.bestTypeInfo();
        if (root == null) return List.of(type);
        String key = type.arrays() + ":" + root.fullyQualifiedName();
        AccessibleTypes cached = ACCESSIBLE_TYPES.get(key);
        if (cached != null && cached.root() == root) return cached.types();
        List<ParameterizedType> types = computeAccessibleTypes(type);
        ACCESSIBLE_TYPES.put(key, new AccessibleTypes(root, types));
        return types;
    }

    private static List<ParameterizedType> computeAccessibleTypes(ParameterizedType type) {
        List<ParameterizedType> result = new java.util.ArrayList<>();
        Set<String> seen = new HashSet<>();
        java.util.ArrayDeque<ParameterizedType> todo = new java.util.ArrayDeque<>();
        todo.add(type);
        boolean root = true;
        while (!todo.isEmpty() && result.size() < ACCESSIBLE_TYPES_LIMIT) {
            ParameterizedType pt = todo.poll();
            TypeInfo ti = pt.bestTypeInfo();
            boolean isRoot = root;
            if (root) {
                root = false; // walked, not a member: it becomes one when a field leads back to it
            } else {
                // a generic type is a member per instantiation: 'Map<String, Map<String, Object>>' holds a
                // 'Map<String, Object>', which mayBeSameObject tells apart from the outer map (#159)
                if (ti == null || !seen.add(pt.arrays() + ":" + (!pt.parameters().isEmpty()
                        ? pt.detailedString() : ti.fullyQualifiedName()))) {
                    continue;
                }
                result.add(pt);
            }
            if (ti == null) continue;
            if (pt.arrays() > 0) {
                ParameterizedType element = pt.copyWithoutArrays();
                if (!hiddenFieldType(element)) todo.add(element);
                continue;
            }
            /*
             #159, the holder's view: to List<E> its elements are hidden content, to the type that declares a field
             'List<Item> items' they are Items, accessible content of that holder; the same for a type of its own
             ('Plain<Block> plain', Plain extending ArrayList<E>). Not for the root: an object whose own type is the
             container has no holder that wrote the type argument.
             */
            if (!isRoot) {
                pt.parameters().stream().filter(a -> !hiddenFieldType(a)).forEach(todo::add);
            }
            if (isJdk(ti)) continue;
            Stream.concat(Stream.of(ti), ti.superTypesExcludingJavaLangObject().stream())
                    .flatMap(t -> t.fields().stream())
                    .filter(f -> !f.isStatic())
                    .map(FieldInfo::type)
                    .filter(ft -> !ft.isPrimitiveExcludingVoid() && !hiddenFieldType(ft))
                    .forEach(todo::add);
        }
        return List.copyOf(result);
    }

    private static boolean hiddenFieldType(ParameterizedType ft) {
        return ft.isTypeParameter() || ft.arrays() == 0 && AnalysisHelper.isPlainObject(ft) || ft.bestTypeInfo() == null;
    }

    // on the fully qualified name: packageName() is null for a nested type
    private static boolean isJdk(TypeInfo ti) {
        String p = ti.fullyQualifiedName();
        return p.startsWith("java.") || p.startsWith("javax.") || p.startsWith("jdk.") || p.startsWith("sun.");
    }

    /**
     * Whether a modification of an object of declared type {@code written}, reached by the method through hidden
     * content of an object of declared type {@code owner}, may be a structural modification of that owner (see
     * {@link #NO_ACCESSIBLE_REACH}).
     *
     * @param exact     the write is to {@code written}'s own fields (an assignment 'w.f = x', an array store);
     *                  false: somewhere in its accessible content (a call that modifies it structurally). Then the
     *                  object itself and the application objects it holds are compared, not the JDK containers it
     *                  holds: a 'List<Node> children' in every Node would make any modification of a list's elements
     *                  a modification of the list (the book's §080 (3), and the read-only List the Kotlin printer
     *                  derives from it). Known gap: a call that writes a JDK container the element and the owner
     *                  share; the run-time check guards it.
     * @param immutable whether a type's objects cannot be modified: they are left out of the comparison
     */
    public static boolean mayBeAccessibleContent(ParameterizedType written, ParameterizedType owner, boolean exact,
                                                 java.util.function.Predicate<ParameterizedType> immutable) {
        if (NO_ACCESSIBLE_REACH || written == null || owner == null) return false;
        if (written.isTypeParameter() || written.bestTypeInfo() == null || owner.bestTypeInfo() == null) return false;
        List<ParameterizedType> ownerTypes = accessibleTypes(owner);
        List<ParameterizedType> writtenTypes = exact ? List.of(written)
                : Stream.concat(Stream.of(written), accessibleTypes(written).stream()).toList();
        for (ParameterizedType w : writtenTypes) {
            if (w != written && w.arrays() == 0 && isJdk(w.bestTypeInfo())) continue;
            if (immutable.test(w)) continue;
            for (ParameterizedType o : ownerTypes) {
                if (w.arrays() == o.arrays() && mayBeSameObject(w, o)) return true;
            }
        }
        return false;
    }

    private static boolean hasCompatibleField(TypeInfo ownerType, FieldInfo except, ParameterizedType elementType) {
        return Stream.concat(Stream.of(ownerType), ownerType.superTypesExcludingJavaLangObject().stream())
                .flatMap(t -> t.fields().stream())
                .filter(f -> !f.isStatic() && !f.equals(except))
                .map(FieldInfo::type)
                .anyMatch(ft -> !ft.isTypeParameter() && ft.arrays() == elementType.arrays()
                                && mayBeSameObject(ft, elementType));
    }

    /*
     On the erasure, assignable one way or the other; Object is compatible with everything. For the same generic type,
     the type arguments must agree as well: a 'Map<String, Object>' taken out of one map field is not the field
     'Map<String, List<String>> tags' (TestMapValueModification). A type parameter or wildcard argument agrees with
     anything; for two different types (a subtype pair) the arguments are not compared.
     */
    /*
     #134: whether two element sets may hold the same objects, judged on their element types ('dtos.§$s ∩ kinds.§$s',
     Dto and Kind, may not). A virtual container type ('map.§$$s[-2]', the elements of a map's values) names no
     element type of its own: no evidence, so they may. Neither does a slice of one ('map.§$$s[-1]', its keys):
     at a call site the slices of one container collapse into one link, the first kept, so the slice a link names
     need not be the one the elements came from; the container it belongs to is the evidence.
     */
    public static boolean elementsMayOverlap(Variable a, Variable b) {
        if (isSlice(a) || isSlice(b)) {
            if (NO_SLICE_TYPES) return true;
            List<ParameterizedType> ta = candidateElementTypes(a);
            List<ParameterizedType> tb = candidateElementTypes(b);
            if (ta == null || tb == null) return true;
            for (ParameterizedType x : ta) {
                for (ParameterizedType y : tb) {
                    if (x.arrays() == y.arrays() && mayBeSameObject(x, y)) return true;
                }
            }
            return false;
        }
        ParameterizedType pa = a.parameterizedType().copyWithoutArrays();
        ParameterizedType pb = b.parameterizedType().copyWithoutArrays();
        if (pa.typeInfo() != null && isContainerType(pa.typeInfo())
            || pb.typeInfo() != null && isContainerType(pb.typeInfo())) {
            return true;
        }
        return mayBeSameObject(pa, pb);
    }

    /*
     #121: the evidence for a slice is the container it belongs to, as the comment above says, but the slice answered
     'may overlap' without consulting it. fernflower VarVersionsProcessor.setNewVarIndices' lambda: 'maxTypes.§$$s[-2]
     ∩ lst.§$s' (a Map<VarVersion, VarType>'s values and a List<Exprent>'s elements, linked because a value is stored
     into an exprent), an exprent of lst modified, so the captured map was modified, and through it the lambda.
     A slice's candidates are the type arguments of its real container ('Map<String, VarType>': String, VarType); any
     other element set's is its element type. null: no evidence (a type parameter, a wildcard, a virtual container
     type, no type arguments), so they may overlap. Gate NOSLICETYPES.
     */
    private static final boolean NO_SLICE_TYPES = System.getenv("NOSLICETYPES") != null;

    private static List<ParameterizedType> candidateElementTypes(Variable v) {
        if (isSlice(v)) {
            Variable owner = firstRealVariable(v);
            if (owner == null || owner == v) return null;
            ParameterizedType pt = owner.parameterizedType();
            if (pt == null || pt.parameters().isEmpty()) return null;
            List<ParameterizedType> result = new ArrayList<>();
            // at any depth: 'map.§$$s[-2]' of a Map<K, List<V>> holds the V objects inside the values
            return addTypeArguments(pt, result, 0) ? result : null;
        }
        ParameterizedType p = v.parameterizedType().copyWithoutArrays();
        if (p.bestTypeInfo() == null || p.isTypeParameter() || p.typeInfo() != null && isContainerType(p.typeInfo())) {
            return null;
        }
        return List.of(p);
    }

    // false: no evidence (a type parameter, a wildcard, an unknown type, or deeper than #147's argumentMayBe looks)
    private static boolean addTypeArguments(ParameterizedType pt, List<ParameterizedType> result, int depth) {
        if (depth > 3) return false;
        for (ParameterizedType arg : pt.parameters()) {
            if (arg.isTypeParameter() || arg.wildcard() != null || arg.bestTypeInfo() == null) return false;
            result.add(arg.copyWithoutArrays());
            if (!addTypeArguments(arg, result, depth + 1)) return false;
        }
        return true;
    }

    /*
     #147: whether an object of type 'holder' may hold an object of type 'element' as its hidden content: one of its type
     arguments, at any depth, may be the same object (Map.Entry<Integer, Bits> and Bits). Gate NOELEMENTSMAYHOLD.
     */
    public static boolean typeMayHold(ParameterizedType holder, ParameterizedType element) {
        return argumentMayBe(holder, element, 0);
    }

    // the real element type behind a virtual element face: its scope's innermost ('map.elements.§ts', Bits[] -> Bits;
    // 'map.elements.§$ss', Bits[][] -> Bits, #148's lifted face)
    public static ParameterizedType elementTypeOfFace(Variable face) {
        if (!(face instanceof FieldReference fr) || fr.scopeVariable() == null) return null;
        ParameterizedType scope = fr.scopeVariable().parameterizedType();
        if (scope == null) return null;
        if (scope.arrays() > 0) return scope.copyWithoutArrays();
        if (scope.parameters().size() == 1 && !scope.parameters().getFirst().isTypeParameter()) {
            return scope.parameters().getFirst();
        }
        return null;
    }

    // whether v is a field (at any depth) of owner: 'map.elements' of 'map'
    public static boolean isFieldOf(Variable v, Variable owner) {
        Variable x = v;
        while (x instanceof FieldReference fr) {
            x = fr.scopeVariable();
            if (owner.equals(x)) return true;
        }
        return false;
    }

    /*
     The callees a modifying method's modifications come from: every modification its statements make directly has
     a calling method as its cause. Empty when one has none (an assignment, a write of its own static state) or the
     method does not modify. AbstractMethodAnalyzerImpl leaves an implementation out of an abstract method's union
     when all its modification comes from calls into that union (a decorator, 'return base.get()'): its verdict is
     the union's own, and folded in, the union's first pessimistic value confirmed itself
     (TestAbstractMethodLoopThroughCopy, from joda-time). Gate NOUNIONCAUSES: not written.
     */
    public static final boolean NO_UNION_CAUSES = System.getenv("NOUNIONCAUSES") != null;
    public static final Property MODIFICATION_CAUSES = new PropertyImpl("modificationCauses",
            ValueImpl.SetOfMethodInfoImpl.EMPTY);
    /*
     #224: the causes per modified variable of the method's summary (VariableCauses), and the method's own causes
     read from them: the methods whose verdicts the calls consulted, through source callees, rather than the callee
     of each call. A loop through an abstract method and a mutable copy ('m.setZone(z)', which modifies the copy m by
     its own assignment, and m.chrono's object only through the abstract Chrono.withZone) then sees that its
     receiver's state is modified only through the union. Gate NOVARIABLECAUSES: per call, as before (and a mark
     without a cause has none).
     */
    public static final boolean NO_VARIABLE_CAUSES = System.getenv("NOVARIABLECAUSES") != null;
    public static final Property VARIABLE_CAUSES = new PropertyImpl("variableCauses", VariableCauses.EMPTY);

    public static final boolean NO_ELEMENTS_MAY_HOLD = System.getenv("NOELEMENTSMAYHOLD") != null;

    private static boolean argumentMayBe(ParameterizedType holder, ParameterizedType element, int depth) {
        if (NO_ELEMENTS_MAY_HOLD || depth > 3) return false;
        for (ParameterizedType arg : holder.parameters()) {
            if (arg.isTypeParameter() || arg.wildcard() != null || arg.bestTypeInfo() == null) continue;
            if (AnalysisHelper.isPlainObjectBestType(arg)) continue;
            if (arg.arrays() == element.arrays() && mayBeSameObject(arg, element)) return true;
            if (argumentMayBe(arg, element, depth + 1)) return true;
        }
        return false;
    }

    /*
     #138: whether the elements of 'part' may be objects inside the elements of 'whole', by declared types: the element
     type of 'part' among the accessible content of 'whole''s element type. 'items.stream().map(a -> a.statement())'
     links 'sts.§$s ∩ 0:items.§$s': the St objects collected are fields of the Items, not Items.
     */
    public static boolean elementsMayHold(Variable whole, Variable part) {
        ParameterizedType pw = whole.parameterizedType().copyWithoutArrays();
        ParameterizedType pp = part.parameterizedType().copyWithoutArrays();
        if (pw.bestTypeInfo() == null || pp.bestTypeInfo() == null || pp.isTypeParameter()) return false;
        for (ParameterizedType t : accessibleTypes(pw)) {
            if (t.arrays() == pp.arrays() && mayBeSameObject(t, pp)) return true;
        }
        return false;
    }

    public static boolean mayBeSameObject(ParameterizedType a, ParameterizedType b) {
        TypeInfo ta = a.bestTypeInfo();
        TypeInfo tb = b.bestTypeInfo();
        if (ta == null || tb == null) return true;
        if (ta.isJavaLangObject() || tb.isJavaLangObject()) return true;
        if (ta.equals(tb)) return argumentsAgree(a, b);
        return ta.superTypesExcludingJavaLangObject().contains(tb) || tb.superTypesExcludingJavaLangObject().contains(ta);
    }

    private static boolean argumentsAgree(ParameterizedType a, ParameterizedType b) {
        List<ParameterizedType> pa = a.parameters();
        List<ParameterizedType> pb = b.parameters();
        if (pa.isEmpty() || pb.isEmpty() || pa.size() != pb.size()) return true; // raw: no evidence
        for (int i = 0; i < pa.size(); i++) {
            ParameterizedType x = pa.get(i);
            ParameterizedType y = pb.get(i);
            if (x.isTypeParameter() || y.isTypeParameter() || x.wildcard() != null || y.wildcard() != null) continue;
            if (x.arrays() != y.arrays()) return false;
            TypeInfo tx = x.bestTypeInfo();
            TypeInfo ty = y.bestTypeInfo();
            if (tx == null || ty == null) continue;
            if (!tx.equals(ty) || !argumentsAgree(x, y)) return false;
        }
        return true;
    }

    /**
     * On by default since CodeLaser/maddi-mod#116 (CodeLaser/maddi#202, engine work list O2 option 2): see
     * {@link #dispatchUnion}. A non-modifying verdict on a method may not stand when an override modifies: a call
     * through it can reach the override. Gate {@code NODISPATCHUNION=1} restores option D, a concrete method keeping
     * its own body's verdict. Not final, so that a test can switch it for one analysis.
     */
    public static volatile boolean DISPATCH_UNION = System.getenv("NODISPATCHUNION") == null;

    private static final String NOT_MODIFIED_FQN = "io.codelaser.maddi.annotation.NotModified";

    /**
     * CodeLaser/maddi-mod#125: {@code @NotModified(contract = true)} written on a parameter of a method WITH a body.
     * On a bodiless method a contract decides the parameter by itself ({@code ContractResolution}); a body can be
     * computed, so there the annotation is an expectation the guard checks, unless the author opts in explicitly with
     * {@code contract = true} (the annotation's own documentation: "to override the computation of the analyzer").
     * Then the parameter is unmodified whatever the body and the #116 dispatch union say, and it transmits no
     * modification to the arguments of its callers. The parameter's OWN annotation only: an override keeps computing
     * its own verdict, and the guard reports one that breaks the contract. Gate NOBODYPARAMETERCONTRACT.
     */
    public static final boolean NO_BODY_PARAMETER_CONTRACT = System.getenv("NOBODYPARAMETERCONTRACT") != null;

    public static boolean explicitNotModifiedContractOnBody(ParameterInfo pi) {
        if (NO_BODY_PARAMETER_CONTRACT || pi.methodInfo().isAbstract() || pi.annotations().isEmpty()) return false;
        for (AnnotationExpression ae : pi.annotations()) {
            if (ae.typeInfo() != null && NOT_MODIFIED_FQN.equals(ae.typeInfo().fullyQualifiedName())
                && ae.extractBoolean("contract") && !ae.extractBoolean("absent")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Under {@link #DISPATCH_UNION}: a concrete, overridable source method that source methods override. A call
     * through it may reach any of them, so its receiver and parameter modification is its own body's AND their
     * union (the link computer folds it in, {@code copyModificationsIntoMethod}). Unlike a placeholder its body
     * counts, and everything but modification stays its own. A non-virtual {@code super.m()} call reads the union
     * too: optimism traded for a little pessimism.
     */
    public static boolean dispatchUnion(MethodInfo methodInfo) {
        return DISPATCH_UNION && !methodInfo.isAbstract() && !methodInfo.isStatic() && !methodInfo.isConstructor()
               && !methodInfo.isFinal() && !methodInfo.access().isPrivate() && !isThrowOnlyPlaceholder(methodInfo)
               && !methodInfo.analysis().getOrDefault(PropertyImpl.IMPLEMENTATIONS,
                ValueImpl.SetOfMethodInfoImpl.EMPTY).isEmpty();
    }

    /**
     * Under {@link #dispatchUnion}: does one of the method's implementations modify its receiver (structurally, when
     * {@code structural})? An undecided implementation counts as modifying, as in the abstract-method fold; the
     * verdicts only go from modified to unmodified, so a later iteration lifts it once the implementation is decided.
     */
    public static boolean implementationModifies(MethodInfo methodInfo, boolean structural) {
        for (MethodInfo implementation : implementations(methodInfo)) {
            Value.Bool deep = implementation.analysis().getOrDefault(PropertyImpl.NON_MODIFYING_METHOD,
                    ValueImpl.BoolImpl.FALSE);
            Value.Bool v = structural ? implementation.analysis().getOrDefault(
                    PropertyImpl.STRUCTURALLY_NON_MODIFYING_METHOD, deep) : deep;
            if (!v.isTrue()) return true;
        }
        return false;
    }

    /** As {@link #implementationModifies}, for the parameter at {@code index}. */
    public static boolean implementationModifiesParameter(MethodInfo methodInfo, int index, boolean structural) {
        for (MethodInfo implementation : implementations(methodInfo)) {
            if (index >= implementation.parameters().size()) continue;
            ParameterInfo ip = implementation.parameters().get(index);
            Value.Bool deep = ip.analysis().getOrDefault(PropertyImpl.UNMODIFIED_PARAMETER, ValueImpl.BoolImpl.FALSE);
            Value.Bool v = structural ? ip.analysis().getOrDefault(PropertyImpl.STRUCTURALLY_UNMODIFIED_PARAMETER, deep)
                    : deep;
            if (!v.isTrue()) return true;
        }
        return false;
    }

    /** Gate NOPASSEDFUNCTIONUNION: a union takes its implementations' verdicts without their entries. */
    private static final boolean NO_PASSED_FUNCTION_UNION = System.getenv("NOPASSEDFUNCTIONUNION") != null;

    /**
     * The entries ({@link PropertyImpl#MODIFIED_THROUGH_PASSED_FUNCTION}) of the parameter at {@code index} of the
     * method's implementations, united: a call through the method may reach any of them, and each hands the parameter to
     * the functions its entries name (CodeLaser/maddi-mod#261). For a parameter that no implementation modifies
     * otherwise; the caller checks that.
     */
    public static Set<String> implementationPassedFunctionEntries(MethodInfo methodInfo, int index) {
        Set<String> result = new HashSet<>();
        for (MethodInfo implementation : implementations(methodInfo)) {
            if (index >= implementation.parameters().size()) continue;
            result.addAll(passedFunctionEntries(implementation.parameters().get(index)));
        }
        return Set.copyOf(result);
    }

    /** The parameter's own entries, for a union to take over: none under the gate. */
    public static Set<String> passedFunctionEntries(ParameterInfo pi) {
        if (NO_PASSED_FUNCTION_UNION) return Set.of();
        return pi.analysis().getOrDefault(PropertyImpl.MODIFIED_THROUGH_PASSED_FUNCTION,
                ValueImpl.SetOfStringsImpl.EMPTY_SET).set();
    }

    private static Iterable<MethodInfo> implementations(MethodInfo methodInfo) {
        return methodInfo.analysis().getOrDefault(PropertyImpl.IMPLEMENTATIONS, ValueImpl.SetOfMethodInfoImpl.EMPTY)
                .methodInfoSet();
    }

    public static boolean acceptModificationLink(Variable from, Variable to) {
        return isVirtualModification(from) == isVirtualModification(to);
    }

    public static boolean atSameLevel(String i0, String i1) {
        int d0 = i0.lastIndexOf(DOT);
        int d1 = i1.lastIndexOf(DOT);
        return d0 == -1 && d1 == -1
               || d0 > 0 && d1 > 0 && i0.substring(0, d0).equals(i1.substring(0, d1));
    }

    public static String endOf(String index) {
        int i = index.lastIndexOf('.');
        if (i < 0) return "~";
        return index.substring(0, i) + ".~";
    }

    public static Stream<FieldInfo> fieldsOf(Variable v) {
        if (v instanceof FieldReference fr) {
            Stream<FieldInfo> sub = fr.scopeVariable() != null ? fieldsOf(fr.scopeVariable()) : Stream.empty();
            return Stream.concat(sub, Stream.of(fr.fieldInfo()));
        }
        return Stream.of();
    }

    public static Stream<TypeInfo> realTypeStream(Variable v) {
        return switch (v) {
            case null -> Stream.empty();
            case FieldReference fr -> {
                TypeInfo owner;
                if (virtual(fr.fieldInfo())) {
                    owner = null;
                } else {
                    TypeParameter typeParameter = fr.fieldInfo().type().typeParameter();
                    if (typeParameter != null
                        && typeParameter.getIndex() < fr.scope().parameterizedType().parameters().size()) {
                        // return the concrete value for types like SetOnce<T>
                        owner = fr.scope().parameterizedType().parameters().get(typeParameter.getIndex()).typeInfo();
                    } else {
                        owner = fr.fieldInfo().owner();
                    }
                }
                yield Stream.concat(Stream.ofNullable(owner), realTypeStream(fr.scopeVariable()));
            }
            case DependentVariable dv -> realTypeStream(dv.arrayVariable());
            default -> Stream.of();
        };
    }

    public static Iterable<Variable> goUp(Variable variable) {
        return new Iterable<>() {
            @Override
            public @NotNull Iterator<Variable> iterator() {
                return new Iterator<>() {
                    Variable v = variable;

                    @Override
                    public boolean hasNext() {
                        return v != null;
                    }

                    @Override
                    public Variable next() {
                        Variable rv = v;
                        if (v instanceof FieldReference fr && fr.scopeVariable() != null) {
                            v = fr.scopeVariable();
                        } else if (v instanceof DependentVariable dv) {
                            v = dv.arrayVariable();
                        } else {
                            v = null;
                        }
                        return rv;
                    }
                };
            }
        };
    }

    public static boolean hasVirtualFields(Variable v) {
        if (v instanceof ReturnVariable rv) {
            return rv.methodInfo().isAbstract() || rv.methodInfo().typeInfo().compilationUnit().externalLibrary();
        }
        if (v instanceof ParameterInfo pi) {
            return pi.methodInfo().isAbstract() || pi.methodInfo().typeInfo().compilationUnit().externalLibrary();
        }
        TypeInfo typeInfo;
        if (v.parameterizedType().typeInfo() != null) {
            typeInfo = v.parameterizedType().typeInfo();
        } else if (v.parameterizedType().typeParameter() != null) {
            typeInfo = v.parameterizedType().typeParameter().typeInfo();
        } else {
            return false; // wildcard type
        }
        return typeInfo.isAbstract() || typeInfo.compilationUnit().externalLibrary();
    }

    /**
     * all
     *
     * @param scope an index designating the scope (of a variable)
     * @param index an index
     * @return true when the index is in the scope
     */
    public static boolean inScopeOf(String scope, String index) {
        if (BEFORE_METHOD.equals(scope)) return true;
        int dashScope = Math.max(scope.lastIndexOf(DASH), scope.lastIndexOf(PLUS));
        if (dashScope >= 0) {
            // 0-E -> in scope means starting with 0
            String sub = scope.substring(0, dashScope);
            return index.startsWith(sub);
        }
        int lastDotScope = scope.lastIndexOf(DOT);
        if (lastDotScope < 0) {
            // scope = 3 --> 3.0.0 ok, 3 ok, 4 ok
            return index.compareTo(scope) >= 0;
        }
        // scope = 3.0.2 --> 3.0.3 ok, 3.0.2.0.0 OK,  but 3.1.3 is not OK; 4 is not OK
        String withoutDot = scope.substring(0, lastDotScope);
        if (!index.startsWith(withoutDot)) return false;
        return index.compareTo(scope) >= 0;
    }

    public static boolean isContainerType(TypeInfo typeInfo) {
        return typeInfo.simpleName().startsWith("§");
    }

    public static boolean isPrimary(Variable variable) {
        return variable == primary(variable);
    }

    public static boolean isSlice(Variable v) {
        return v instanceof DependentVariable dv && dv.indexExpression() instanceof IntConstant ic && ic.constant() < 0;
    }

    /*
     CodeLaser/maddi-mod#62: an overlap ('tags ∩ this.map.§$$s[-2]') says 'may be one of the elements' only when the variable has the element type: the element field is an
     array of it ('Set<String>[]' for 'tags'). A whole array filled from a list's elements overlaps them too
     ('a ∩ 0:in.§$s', TestLoopFilledArray), without being one.
     The variable's type need not be the element type itself: a cast element ('Sep s = (Sep) pairs.get(0)' from a
     List<Object>) or an upcast one may be the same object. With an exact match only, 's = s.finish(x)' dropped the
     modification of pairs once the reassignment left the overlap as the only link (TestCastElementReassigned,
     from joda-time's PeriodFormatterBuilder.toFormatter).
     */
    public static boolean isElementTypeOf(ParameterizedType variable, ParameterizedType elementField) {
        if (variable == null || elementField == null || elementField.arrays() == 0) return false;
        if (variable.arrays() != elementField.arrays() - 1) return false;
        return variable.typeInfo() == null || elementField.typeInfo() == null
               || variable.typeInfo().equals(elementField.typeInfo())
               || mayBeSameObject(variable, elementField);
    }

    public static boolean isVirtualModification(Variable variable) {
        return variable instanceof FieldReference fr && isVirtualModificationField(fr.fieldInfo());
    }

    public static boolean isVirtualModificationField(FieldInfo fieldInfo) {
        return fieldInfo.name().startsWith("§m") && fieldInfo.type().typeInfo() != null
               && "java.util.concurrent.atomic.AtomicBoolean".equals(fieldInfo.type().typeInfo().fullyQualifiedName());
    }

    public static LocalVariable lvPrimaryOrNull(Variable variable) {
        if (variable instanceof LocalVariable lv) return lv;
        if (primary(variable) instanceof LocalVariable lv) return lv;
        return null;
    }

    public static ParameterInfo parameterPrimaryOrNull(Variable variable) {
        if (primary(variable) instanceof ParameterInfo pi) return pi;
        return null;
    }

    /**
     * The method {@code levels} lambdas up from {@code methodInfo}: the target of a Kotlin non-local return with
     * {@code ReturnStatement.exitLevels() == levels}. {@code methodInfo} itself for 0, {@code null} when the chain
     * ends before.
     */
    public static MethodInfo enclosingMethod(MethodInfo methodInfo, int levels) {
        MethodInfo m = methodInfo;
        for (int i = 0; i < levels && m != null; i++) {
            m = lambdaContainer(m);
        }
        return m;
    }

    /** Whether {@code outer} is {@code inner} or a method whose body (through lambdas) contains {@code inner}. */
    public static boolean isOrEncloses(MethodInfo outer, MethodInfo inner) {
        for (MethodInfo m = inner; m != null; m = lambdaContainer(m)) {
            if (m == outer) return true;
        }
        return false;
    }

    /**
     * The method whose body holds the lambda whose SAM is {@code lambdaMethod}. {@code TypeInfo.enclosingMethod()}
     * names the SOURCE method for a lambda nested in a lambda (the Kotlin front end converts the whole body against
     * that method); the lambda in between is found in that method's body.
     */
    private static MethodInfo lambdaContainer(MethodInfo lambdaMethod) {
        MethodInfo source = lambdaMethod.typeInfo().enclosingMethod();
        if (source == null || source.methodBody() == null) return source;
        MethodInfo found = lambdaContainer(source.methodBody(), lambdaMethod, source);
        return found == null ? source : found;
    }

    private static MethodInfo lambdaContainer(Element root,
                                              MethodInfo lambdaMethod,
                                              MethodInfo current) {
        MethodInfo[] found = {null};
        root.visit(e -> {
            if (found[0] != null) return false;
            if (e instanceof Lambda lambda) {
                if (lambda.methodInfo() == lambdaMethod) {
                    found[0] = current;
                } else if (lambda.methodInfo().methodBody() != null) {
                    found[0] = lambdaContainer(lambda.methodInfo().methodBody(), lambdaMethod, lambda.methodInfo());
                }
                return false;
            }
            return true;
        });
        return found[0];
    }

    public static Variable oneBelowThis(Variable v) {
        if (v instanceof FieldReference fr && fr.scopeVariable() != null && !fr.scopeIsThis()) {
            return oneBelowThis(fr.scopeVariable());
        }
        if (v instanceof DependentVariable dv && dv.arrayVariable() != null) {
            return oneBelowThis(dv.arrayVariable());
        }
        return v;
    }

    /*
     The walkers below go down a variable's chain of scopes and arrays. An element of an array that is no variable,
     'f()[i]', has no array variable (arrayVariable() is null): the element is then the end of the chain, as a field
     of a call result, 'f().x', is (its scopeVariable() is null). TestElementOfCallResult (here), and
     TestPrimaryOfElementOfCallResult (maddi-modification-link) for the NullPointerException primary's null caused.
     */
    public static Variable primary(Variable variable) {
        if (variable instanceof FieldReference fr) {
            if (fr.scopeVariable() != null
                // accept this.§xs, but not this.v.§xs
                // see e.g. TestPrefix,3 for the this.§xs situation
                && (!(fr.scopeVariable() instanceof This) || Util.virtual(fr.fieldInfo()))) {
                return primary(fr.scopeVariable());
            }
        }
        if (variable instanceof DependentVariable dv && dv.arrayVariable() != null) {
            return primary(dv.arrayVariable());
        }
        return variable;
    }

    public static Variable firstRealVariable(Variable variable) {
        if (variable instanceof FieldReference fr
            && fr.scopeVariable() != null
            && Util.virtual(fr.fieldInfo())) {
            return firstRealVariable(fr.scopeVariable());
        }
        if (variable instanceof DependentVariable dv
            && dv.arrayVariable() != null
            && dv.indexExpression() instanceof IntConstant ic
            && ic.constant() < 0) {
            // slices
            return firstRealVariable(dv.arrayVariable());
        }
        return variable;
    }

    // to avoid TimSort problems
    public static int isPartOfComparator(Variable v1, Variable v2) {
        if (v1 instanceof FieldReference fr1 && v2 instanceof FieldReference fr2) {
            int c = fr1.fieldInfo().variableName().compareTo(fr2.fieldInfo().variableName());
            if (c != 0) return c;
            if (fr1.scopeVariable() != null && fr2.scopeVariable() != null) {
                return isPartOfComparator(fr1.scopeVariable(), fr2.scopeVariable());
            }
        }
        if (v1 instanceof DependentVariable dv1 && v2 instanceof DependentVariable dv2
            && dv1.arrayVariable() != null && dv2.arrayVariable() != null) {
            int c = isPartOfComparator(dv1.arrayVariable(), dv2.arrayVariable());
            if (c != 0) return c;
        }
        return v1.fullyQualifiedName().compareTo(v2.fullyQualifiedName());
    }

    public static boolean isPartOf(Variable base, Variable sub) {
        if (base.equals(sub)) return true;
        if (sub instanceof FieldReference fr) {
            if (fr.scopeVariable() != null) {
                return isPartOf(base, fr.scopeVariable());
            }
        }
        if (sub instanceof DependentVariable dv) {
            return isPartOf(base, dv.arrayVariable());
        }
        return false;
    }

    // iterative, no streams: the recursive concat+collect version allocated a stream pipeline and a set PER
    // SCOPE LEVEL, and this helper runs inside FollowGraph/MakeGraph hot loops (11.6% of a corpus run's
    // allocations, async-profiler round 2). Callers only read the result; do not mutate it.
    /**
     * False when one of the two is a REAL field path (or array access) of the other, e.g. {@code x} and
     * {@code x.f}, {@code x.f} and {@code x.f.g}; the virtual faces ({@code x} and {@code x.§m}, {@code x.§$s})
     * are the same real variable and do not count. An identity or assignment of that shape ('x's field holds x')
     * is never an execution fact of the link engine: it only arises as a composition across the alternatives
     * of a join, and it is the seed of unbounded field-path growth.
     */
    public static boolean notOwnFieldPath(Variable v1, Variable v2) {
        Variable r1 = firstRealVariable(v1);
        Variable r2 = firstRealVariable(v2);
        if (r1.equals(r2)) return true;
        return !scopeVariables(r1).contains(r2) && !scopeVariables(r2).contains(r1);
    }

    public static Set<Variable> scopeVariables(Variable variable) {
        Variable scope = scopeOrArray(variable);
        if (scope == null) return Set.of();
        Set<Variable> result = new HashSet<>();
        while (scope != null) {
            result.add(scope);
            scope = scopeOrArray(scope);
        }
        return result;
    }

    private static Variable scopeOrArray(Variable v) {
        if (v instanceof FieldReference fr) return fr.scopeVariable();
        if (v instanceof DependentVariable dv) return dv.arrayVariable();
        return null;
    }

    public static Stream<Variable> variableAndScopes(Variable variable) {
        if (variable instanceof FieldReference fr && fr.scopeVariable() != null) {
            return Stream.concat(variableAndScopes(fr.scopeVariable()), Stream.of(variable));
        }
        if (variable instanceof DependentVariable dv && dv.arrayVariable() != null) {
            return Stream.concat(variableAndScopes(dv.arrayVariable()), Stream.of(variable));
        }
        return Stream.of(variable);
    }

    /*
     The variable and those of its scopes a modification of it reaches, outermost first: not a disclaimed
     (@IgnoreModifications) field, and not the scopes holding one, since the disclaimer covers the object the field
     holds, which is all a modification below it touches. Writing an element of a disclaimed array cache
     ('cache[i] = info') or adding to a disclaimed list marked the field's owner, 'this', modified, where assigning
     the field itself did not (TestIgnoreModificationsArrayField, from joda-time's BasicChronology.iYearInfoCache).
     Gate NODISCLAIMEDSCOPES=1 drops only the disclaimed variables themselves, as before.
     */
    public static final boolean NO_DISCLAIMED_SCOPES = System.getenv("NODISCLAIMEDSCOPES") != null;

    public static Stream<Variable> modifiedVariableAndScopes(Variable variable) {
        List<Variable> chain = variableAndScopes(variable).toList();
        if (NO_DISCLAIMED_SCOPES) return chain.stream().filter(x -> !x.isIgnoreModifications());
        int lastDisclaimed = -1;
        for (int i = 0; i < chain.size(); i++) {
            if (chain.get(i).isIgnoreModifications()) lastDisclaimed = i;
        }
        return chain.subList(lastDisclaimed + 1, chain.size()).stream();
    }

    public static String simpleName(Variable variable) {
        return simpleName(variable, Set.of());
    }

    /*
     A field reference whose scope is no variable (a call's result, 's.holder(key).items') is printed with the scope's
     position, as an object creation is ('oc:12-5'): two reads of the same expression are two calls, two variables, and
     they print apart (CodeLaser/maddi-mod#198). Equality already tells them apart: the name of such a scope holds its
     position (FieldReferenceImpl.computeFqn).
     */
    public static String nonVariableScope(FieldReference fr) {
        String scope = fr.scope().toString();
        // a type ('C.EMPTY', a static field) is no value: one per name
        return fr.isStatic() || fr.scope() instanceof TypeExpression || fr.scope().source() == null ? scope
                : scope + "@" + fr.scope().source().compact();
    }

    /*
     CodeLaser/maddi-mod#214: '((A) element).description' and '((B) element).description' are two variables (the field is
     part of the name, FieldReferenceImpl.computeFqn) that printed alike, 'element.description'; a summary held both,
     and anything that reads a summary as text took them for one. A real field that the scope's own type does not
     have is reached through a cast, and prints with that cast. Gate NOCASTPRINT.
     */
    private static final boolean NO_CAST_PRINT = System.getenv("NOCASTPRINT") != null;

    public static boolean throughCast(FieldReference fr) {
        if (NO_CAST_PRINT || fr.isStatic() || virtual(fr.fieldInfo())) return false;
        TypeInfo scopeType = fr.scopeVariable().parameterizedType().bestTypeInfo();
        if (scopeType == null || fr.scopeVariable().parameterizedType().arrays() > 0) return false;
        TypeInfo owner = fr.fieldInfo().owner();
        // a field its owner does not declare is made by the analysis (a manual virtual field), not read through a cast
        return owner.fields().contains(fr.fieldInfo())
               && scopeType.meAndMyRecursiveSuperTypeStream().noneMatch(owner::equals);
    }

    public static String simpleName(Variable variable, Set<Variable> modified) {
        assert modified != null;
        assert variable != null;
        return switch (variable) {
            case ParameterInfo pi -> pi.index() + ":" + pi.name() + (modified.contains(pi) ? "*" : "");
            case ReturnVariable rv -> rv.methodInfo().name();
            case FieldReference fr -> {
                boolean frModified = modified.contains(fr);
                String scope = fr.scopeVariable() != null
                        ? simpleName(fr.scopeVariable(), frModified ? Set.of() : modified)
                        : nonVariableScope(fr);
                if (fr.scopeVariable() != null && throughCast(fr)) {
                    scope = "((" + fr.fieldInfo().owner().simpleName() + ")" + scope + ")";
                }
                yield scope + "." + fr.fieldInfo().variableName() + (frModified ? "*" : "");
            }
            case DependentVariable dv -> {
                boolean dvModified = modified.contains(dv);
                String index = dv.indexVariable() != null
                        ? simpleName(dv.indexVariable(), dvModified ? Set.of() : modified)
                        : dv.indexExpression().toString();
                String simpleArrayVar;
                if (dv.arrayVariable() != null) simpleArrayVar = simpleName(dv.arrayVariable(), modified);
                else simpleArrayVar = dv.arrayExpression().toString();
                yield simpleArrayVar + "[" + index + "]" + (dvModified ? "*" : "");
            }
            default -> variable + (modified.contains(variable) ? "*" : "");
        };
    }


    // 3.0.0-E, +I
    public static String stage(String assignmentId) {
        Matcher m = StatementIndex.STAGE_PATTERN.matcher(assignmentId);
        if (m.matches()) return m.group(2);
        throw new UnsupportedOperationException();
    }

    public static String stripStage(String index) {
        Matcher m = StatementIndex.STAGE_PATTERN.matcher(index);
        if (m.matches()) return m.group(1);
        return index;
    }

    // add a character so that we're definitely beyond this index
    public static String beyond(String index) {
        return index + END;
    }

    public static boolean virtual(FieldInfo fieldInfo) {
        return fieldInfo.name().startsWith("§");
    }

    /**
     * A real field of THIS object (reached through {@code this}) whose type, as seen from here, is an unbound type
     * parameter: the holder's own hidden content (road to immutability 045/080). The holder cannot modify such a
     * value -- it can call only java.lang.Object's methods on it -- so handing it to a {@code @Modified} parameter is
     * not a modification of the field or of its holder: {@code f.apply(this._1)} in vavr's {@code Tuple2.map}.
     * <p>
     * The CONCRETE type of the reference decides, not the field's declaration: {@code this.box.t} is hidden content
     * when {@code box : Box<T1>}, accessible content when {@code box : Box<StringBuilder>}. And only fields of THIS:
     * {@code src.t} of a parameter {@code Box<X> src} is the caller's object, and a type-parameter PARAMETER handed
     * over stays modified, because that is still the one channel that carries a concrete function's modification
     * back to the caller's argument ({@code TestHiddenContentToModifiedArgument}).
     */
    /**
     * A real field DECLARED with an unbound type parameter ({@code public final T1 _1}): its object is hidden content
     * of the owner (road to immutability 045), so the FIELD is never modified, whatever some code does to the object
     * in one instance's field -- that is exactly what {@code @Immutable(hc=true)} states. The VARIABLE {@code t._1} in
     * that code is still modified, and so is its scope {@code t}: that is the channel to the code's caller. What must
     * not happen is the field NODE carrying it to every value ever stored in that field: vavr's
     * {@code CheckedFunction2.tupled()}, {@code t -> apply(t._1, t._2)}, marked {@code Tuple2._2} modified, and the
     * field-to-constructor-parameter rule took it through {@code Tuple.of} to {@code List.Cons.tail}.
     */
    public static boolean isHiddenContentFieldDeclaration(FieldInfo fieldInfo) {
        return !virtual(fieldInfo) && fieldInfo.type().isUnboundTypeParameter();
    }

    public static boolean isHiddenContentField(Variable v) {
        return v instanceof FieldReference fr
               && !virtual(fr.fieldInfo())
               && fr.scopeIsRecursivelyThis()
               && fr.parameterizedType().isUnboundTypeParameter();
    }

    public static boolean virtual(Variable v) {
        if (v instanceof FieldReference fr) {
            return virtual(fr.fieldInfo());
        }
        if (v instanceof DependentVariable dv) {
            return virtual(dv.arrayVariable()) ||
                   dv.indexExpression() instanceof IntConstant ic && ic.constant() < 0;
        }
        return false;
    }

    /**
     * A type a caller passes a FUNCTION as: a functional interface, except one whose single abstract method is
     * {@code iterator()}. {@code java.lang.Iterable} and Kotlin's {@code Sequence} are functional interfaces by shape
     * but containers by use; read as a supplier of an Iterator, a static {@code toList(Iterable)} or
     * {@code first(Sequence)} linked to nothing (CodeLaser/maddi#78). {@link #needsVirtual} still uses the shape (see its note).
     */
    public static boolean isFunctionType(ParameterizedType pt) {
        if (!functionalAt("type", pt)) return false;
        MethodInfo sam = pt.typeInfo().singleAbstractMethod();
        return sam == null || !("iterator".equals(sam.name()) && sam.parameters().isEmpty());
    }

    /*
     A type with one abstract method is a function only where it is declared one (FunctionTypes.isLibraryFunctionType:
     a standard functional interface, one annotated @FunctionalInterface, one extending a standard one), at the
     places listed: by default 'leaf' (a call's return value, which also accepts an argument that is a lambda or a
     method reference) and 'shallow' (Bart, 2026-12-11; notes sections 38 and 39, CodeLaser/maddi-mod#225).
     Elsewhere "one abstract method" decides. SAMBYUSE=<list> sets the places, 'all' every place, 'none' no place.
     Places: leaf, type, virtual, var, passed, consumer, receiver, shallow, print.
     */
    private static final Set<String> SAM_BY_USE = System.getenv("SAMBYUSE") == null ? Set.of("leaf", "shallow")
            : Set.of(System.getenv("SAMBYUSE").replace("1", "leaf").split(","));

    public static boolean samByUse(String place) {
        return SAM_BY_USE.contains(place) || SAM_BY_USE.contains("all");
    }

    /** The structural test "one abstract method", or under SAMBYUSE at this place, "declared a function". */
    public static boolean functionalAt(String place, ParameterizedType pt) {
        if (!pt.isFunctionalInterface()) return false;
        return !samByUse(place) || io.codelaser.maddi.modification.common.FunctionTypes.isLibraryFunctionType(pt);
    }

    public static boolean needsVirtual(ParameterizedType pt) {
        if (pt.typeParameter() != null && pt.arrays() > 0) return true;
        // NOTE: this excludes ALL functional interfaces, not just java.util.function (which is what
        // VirtualFieldComputer.compute() does) -- see virtual-fields.md #3. It looks inconsistent, but it is
        // load-bearing: functional-interface values are handled via the SAM/lambda linking path, not via
        // virtual-field hidden content, and aligning this to compute() breaks TestModificationFunctional
        // (modification propagation through custom functional interfaces such as ThrowingFunction).
        if (functionalAt("virtual", pt)) return false;
        TypeInfo best = pt.bestTypeInfo();
        return best != null && (best.isAbstract() || best.compilationUnit().externalLibrary());
    }
}
