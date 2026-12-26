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

package io.codelaser.maddi.modification.common.defaults;

import io.codelaser.maddi.cst.api.analysis.Property;
import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.expression.Assignment;
import io.codelaser.maddi.cst.api.expression.Cast;
import io.codelaser.maddi.cst.api.expression.Expression;
import io.codelaser.maddi.cst.api.expression.InlineConditional;
import io.codelaser.maddi.cst.api.expression.VariableExpression;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.statement.Block;
import io.codelaser.maddi.cst.api.statement.LocalVariableCreation;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.LocalVariable;
import io.codelaser.maddi.cst.api.variable.This;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * A hint for a method a library type only inherits (CodeLaser/maddi-mod#178, was maddi#216). {@code DirectoryStream}
 * inherits {@code forEach} from {@code Iterable}, where it is a query; on the one-shot stream it consumes the receiver.
 * A hint class says so with a method the type does not declare:
 * <pre>
 * class DirectoryStream$&lt;T&gt; {
 *     &#64;Modified void forEach(Consumer&lt;? super T&gt; action) { }
 * }
 * </pre>
 * A library type cannot take an extra method, so the hint is kept on the type: {@link #INHERITED_MODIFYING} lists the
 * inherited methods that modify a receiver of this type or a type below it. A call reads it through
 * {@link #modifiesReceiver}, with the receiver's static type. Only the receiver's modification is carried: the
 * inherited method's links, parameters and other properties stay those of its declaration.
 * <p>
 * The loader marks each listed method with {@link #HINTED_BELOW}, so that a call of any other method costs one
 * property read. That mark is the loader's, every run: it is never written to a results file.
 * <p>
 * Two extensions close the gap of the receiver whose static type is above the hinted type:
 * <ul>
 *     <li>An override counts as a listing: a type whose own override of a non-modifying method is modifying (a
 *     one-shot {@code iterator()} under {@code Iterable.iterator()}, hinted or computed) modifies a receiver of
 *     its type, whatever the overridden method says. The loader marks such overridden methods of loaded types,
 *     {@link #markOverriddenContracts} those of the analysed sources; the override's verdict is read at the call.</li>
 *     <li>The receiver's values: {@link #modifiesReceiver(MethodInfo, Expression, MethodInfo, Consumer)} reads the
 *     types of the values assigned to a local receiver, and {@link #RECEIVER_OF_HINTED_BELOW} carries a parameter
 *     receiver to the caller, who knows the argument's type.</li>
 * </ul>
 */
public final class InheritedModification {

    /** On a type: the inherited methods that modify a receiver of this type (or below). Written in the results. */
    public static final Property INHERITED_MODIFYING = new PropertyImpl("inheritedModifying",
            ValueImpl.SetOfMethodInfoImpl.EMPTY);

    /** On a method: some type below its own lists it in {@link #INHERITED_MODIFYING}. Set by the loader only. */
    public static final Property HINTED_BELOW = new PropertyImpl("inheritedModifyingBelow");

    /**
     * On a parameter: the {@link #HINTED_BELOW} methods called on it, as receiver, by this method or by the methods
     * it passes the parameter on to, that its own type does not decide. The caller decides them, with the type of
     * its argument: {@code void process(Iterable<Path> it) { it.forEach(..); }} modifies a {@code DirectoryStream}
     * argument, not a {@code List}. Computed with the method's links, last write wins.
     */
    public static final Property RECEIVER_OF_HINTED_BELOW = new PropertyImpl("receiverOfHintedBelow",
            ValueImpl.SetOfMethodInfoImpl.EMPTY);

    /*
     Gate NOOVERRIDEBELOW: an override does not count as a listing; only the hint lines for inherited methods.
     */
    private static final boolean NO_OVERRIDE_BELOW = System.getenv("NOOVERRIDEBELOW") != null;

    /*
     Gate NOSUPERRECEIVER (maddi-mod#312): 'super.m()' consults the overrides of the receiver's type, as before.
     */
    private static final boolean NO_SUPER_RECEIVER = System.getenv("NOSUPERRECEIVER") != null;

    private InheritedModification() {
    }

    /** Mark the methods {@code typeInfo} lists, after its results were loaded. */
    public static void markListedMethods(TypeInfo typeInfo) {
        Value.SetOfMethodInfo set = typeInfo.analysis().getOrNull(INHERITED_MODIFYING,
                ValueImpl.SetOfMethodInfoImpl.class);
        if (set != null) {
            for (MethodInfo methodInfo : set.methodInfoSet()) mark(methodInfo);
        }
        if (NO_OVERRIDE_BELOW) return;
        // a modifying override of a non-modifying method (DirectoryStream.iterator() of Iterable.iterator())
        for (MethodInfo methodInfo : typeInfo.methods()) {
            Value.Bool own = methodInfo.analysis().getOrNull(PropertyImpl.NON_MODIFYING_METHOD,
                    ValueImpl.BoolImpl.class);
            if (own == null || own.isTrue()) continue;
            for (MethodInfo overridden : methodInfo.overrides()) {
                if (nonModifying(overridden)) mark(overridden);
            }
        }
    }

    /**
     * For the analysed sources, before their analysis: mark each library method one of their methods overrides, when
     * a contract says it is non-modifying. Whether the override modifies is decided later; a call reads it then.
     */
    public static void markOverriddenContracts(TypeInfo primaryType) {
        if (NO_OVERRIDE_BELOW) return;
        primaryType.recursiveSubTypeStreamIncludingLocal().forEach(t -> {
            for (MethodInfo methodInfo : t.methods()) {
                for (MethodInfo overridden : methodInfo.overrides()) {
                    if (overridden.typeInfo().compilationUnit().externalLibrary() && nonModifying(overridden)) {
                        mark(overridden);
                    }
                }
            }
        });
    }

    private static boolean nonModifying(MethodInfo methodInfo) {
        Value.Bool nm = methodInfo.analysis().getOrNull(PropertyImpl.NON_MODIFYING_METHOD, ValueImpl.BoolImpl.class);
        return nm != null && nm.isTrue();
    }

    private static void mark(MethodInfo methodInfo) {
        var analysis = methodInfo.analysis();
        synchronized (analysis) {
            if (!analysis.haveAnalyzedValueFor(HINTED_BELOW)) analysis.set(HINTED_BELOW, ValueImpl.BoolImpl.TRUE);
        }
    }

    /**
     * Does a call of {@code callee} on a receiver of static type {@code receiverType} modify the receiver, by a hint
     * on the receiver's type or one of its supertypes below the callee's own type?
     */
    public static boolean modifiesReceiver(MethodInfo callee, ParameterizedType receiverType) {
        return modifiesReceiver(callee, receiverType, _ -> {
        });
    }

    /**
     * As {@link #modifiesReceiver(MethodInfo, ParameterizedType)}; {@code consulted} hears every override whose
     * verdict the answer read, so that the caller is computed again when it changes.
     */
    public static boolean modifiesReceiver(MethodInfo callee, ParameterizedType receiverType,
                                           Consumer<MethodInfo> consulted) {
        return receiverModifier(callee, receiverType, consulted) != null;
    }

    /**
     * As {@link #modifiesReceiver(MethodInfo, ParameterizedType, Consumer)}, returning the method whose properties
     * describe the modification: the callee for a hint line, the modifying override for an override; null when the
     * receiver is not modified this way. Whether the modification is structural is that method's.
     */
    public static MethodInfo receiverModifier(MethodInfo callee, ParameterizedType receiverType,
                                              Consumer<MethodInfo> consulted) {
        for (MethodInfo decider : deciders(callee, receiverType, true)) {
            if (decider == callee) return callee;
            consulted.accept(decider);
            if (countsAsModifying(decider)) return decider;
        }
        return null;
    }

    /*
     What decides whether a call of 'callee' modifies a receiver of this static type, in the order in which it is asked:
     the callee itself for a hint line on the type or on one of its supertypes, and their own overrides of the callee.
     */
    private static Set<MethodInfo> deciders(MethodInfo callee, ParameterizedType receiverType, boolean overrides) {
        if (callee == null || receiverType == null || !hintedBelow(callee)) return Set.of();
        TypeInfo receiver = receiverType.bestTypeInfo();
        if (receiver == null || receiver == callee.typeInfo()) return Set.of();
        Set<MethodInfo> deciders = new LinkedHashSet<>();
        addDeciders(receiver, callee, overrides, deciders);
        for (TypeInfo superType : receiver.superTypesExcludingJavaLangObject()) {
            if (superType != callee.typeInfo()) addDeciders(superType, callee, overrides, deciders);
        }
        return deciders;
    }

    /**
     * All that {@link #receiverModifier(MethodInfo, Expression, MethodInfo, Consumer)} may ask, whatever the verdicts are
     * now: {@code callee} itself for a hint line, and every override of it that the receiver's type, or the type of a
     * value it holds, has. For a caller that follows the overrides' verdicts instead of reading them.
     */
    public static Set<MethodInfo> receiverDeciders(MethodInfo callee, Expression receiver, MethodInfo currentMethod) {
        if (receiver == null || !hintedBelow(callee)) return Set.of();
        Set<MethodInfo> all = new LinkedHashSet<>(deciders(callee, receiver.parameterizedType(),
                !callsSuper(receiver)));
        for (ParameterizedType type : typesOfValuesHeld(receiver, currentMethod)) {
            all.addAll(deciders(callee, type, true));
        }
        return all;
    }

    /*
     'super.m()' always runs the superclass's method, never an override in the receiver's type (maddi-mod#312). An
     override 'K getKey() { return super.getKey(); }' asked itself: undecided counted as modifying, and so it stayed.
     */
    private static boolean callsSuper(Expression receiver) {
        return !NO_SUPER_RECEIVER && unwrap(receiver) instanceof VariableExpression ve
               && ve.variable() instanceof This thisVar && thisVar.writeSuper();
    }

    /*
     Gate NOASSIGNEDRECEIVERTYPES: only the receiver expression's static type counts, as before.
     */
    private static final boolean NO_ASSIGNED_RECEIVER_TYPES = System.getenv("NOASSIGNEDRECEIVERTYPES") != null;

    /**
     * {@link #modifiesReceiver(MethodInfo, ParameterizedType)} for the receiver expression of a call in
     * {@code currentMethod}. When the receiver is a local variable, the static types of the values assigned to it count
     * as well: in {@code Iterable<Path> paths = Files.newDirectoryStream(dir); paths.forEach(..)} the variable's type
     * is {@code Iterable}, the value's {@code DirectoryStream} (CodeLaser/maddi-mod#178, the gap of the supertype
     * receiver). One assignment of a hinted type is enough: the receiver may be that value when the call runs.
     */
    public static boolean modifiesReceiver(MethodInfo callee, Expression receiver, MethodInfo currentMethod,
                                           Consumer<MethodInfo> consulted) {
        return receiverModifier(callee, receiver, currentMethod, consulted) != null;
    }

    /** As {@link #receiverModifier(MethodInfo, ParameterizedType, Consumer)}, for a receiver expression. */
    public static MethodInfo receiverModifier(MethodInfo callee, Expression receiver, MethodInfo currentMethod,
                                              Consumer<MethodInfo> consulted) {
        if (receiver == null) return null;
        if (callsSuper(receiver)) {
            // only a hint line counts
            return deciders(callee, receiver.parameterizedType(), false).isEmpty() ? null : callee;
        }
        MethodInfo modifier = receiverModifier(callee, receiver.parameterizedType(), consulted);
        if (modifier != null || !hintedBelow(callee)) return modifier;
        for (ParameterizedType type : typesOfValuesHeld(receiver, currentMethod)) {
            modifier = receiverModifier(callee, type, consulted);
            if (modifier != null) return modifier;
        }
        return null;
    }

    private static List<ParameterizedType> typesOfValuesHeld(Expression receiver, MethodInfo currentMethod) {
        if (!NO_ASSIGNED_RECEIVER_TYPES && currentMethod != null
            && unwrap(receiver) instanceof VariableExpression ve && ve.variable() instanceof LocalVariable lv) {
            return assignedTypes(lv, currentMethod);
        }
        return List.of();
    }

    /** Is the receiver expression a parameter of {@code currentMethod} itself: then its caller decides. */
    public static ParameterInfo parameterReceiver(Expression receiver, MethodInfo currentMethod) {
        if (receiver != null && unwrap(receiver) instanceof VariableExpression ve
            && ve.variable() instanceof ParameterInfo pi && pi.methodInfo() == currentMethod && !pi.isVarArgs()) {
            return pi;
        }
        return null;
    }

    public static boolean hintedBelow(MethodInfo callee) {
        return callee != null && callee.analysis().getOrDefault(HINTED_BELOW, ValueImpl.BoolImpl.FALSE).isTrue();
    }

    private static Expression unwrap(Expression e) {
        Expression x = e;
        while (x instanceof Cast cast) x = cast.expression();
        return x;
    }

    /**
     * The static types of the values a local may hold: those of its initializer and of every assignment to it in the
     * outermost method around {@code currentMethod} (a lambda reads a local of the method it is in), through casts,
     * conditionals and other locals.
     */
    static List<ParameterizedType> assignedTypes(LocalVariable local, MethodInfo currentMethod) {
        MethodInfo outer = currentMethod;
        for (MethodInfo m = outer.typeInfo().nearestEnclosingMethod(); m != null;
             m = m.typeInfo().nearestEnclosingMethod()) {
            outer = m;
        }
        Map<Object, List<Expression>> valuesByLocal = valuesByLocal(outer);
        List<ParameterizedType> types = new ArrayList<>();
        Set<Object> seen = new HashSet<>();
        List<LocalVariable> todo = new ArrayList<>(List.of(local));
        while (!todo.isEmpty()) {
            LocalVariable lv = todo.removeLast();
            if (!seen.add(lv.declarationId())) continue;
            for (Expression value : valuesByLocal.getOrDefault(lv.declarationId(), List.of())) {
                collect(value, types, todo);
            }
        }
        return types;
    }

    private record Walked(MethodInfo method, Block body, Map<Object, List<Expression>> valuesByLocal) {
    }

    // the analysis visits the calls of one method together: the last method walked, per thread
    private static final ThreadLocal<Walked> LAST_WALKED = new ThreadLocal<>();

    private static Map<Object, List<Expression>> valuesByLocal(MethodInfo method) {
        Walked last = LAST_WALKED.get();
        Block body = method.methodBody();
        // the body too: a rewire or an edit gives the method a new one
        if (last != null && last.method == method && last.body == body) return last.valuesByLocal;
        Map<Object, List<Expression>> map = new HashMap<>();
        if (body != null) {
            body.visit(e -> {
                if (e instanceof LocalVariableCreation lvc) {
                    lvc.localVariableStream().forEach(v -> {
                        Expression init = v.assignmentExpression();
                        if (init != null && !init.isEmpty()) {
                            map.computeIfAbsent(v.declarationId(), _ -> new ArrayList<>()).add(init);
                        }
                    });
                } else if (e instanceof Assignment a && a.variableTarget() instanceof LocalVariable target) {
                    map.computeIfAbsent(target.declarationId(), _ -> new ArrayList<>()).add(a.value());
                }
                return true;
            });
        }
        LAST_WALKED.set(new Walked(method, body, map));
        return map;
    }

    private static void collect(Expression value, List<ParameterizedType> types, List<LocalVariable> todo) {
        Expression v = unwrap(value);
        switch (v) {
            case InlineConditional ic -> {
                collect(ic.ifTrue(), types, todo);
                collect(ic.ifFalse(), types, todo);
            }
            case Assignment a -> collect(a.value(), types, todo);
            case VariableExpression ve when ve.variable() instanceof LocalVariable other -> todo.add(other);
            default -> {
                if (v.parameterizedType() != null) types.add(v.parameterizedType());
            }
        }
    }

    private static void addDeciders(TypeInfo typeInfo, MethodInfo callee, boolean overrides, Set<MethodInfo> deciders) {
        Value.SetOfMethodInfo set = typeInfo.analysis().getOrNull(INHERITED_MODIFYING,
                ValueImpl.SetOfMethodInfoImpl.class);
        if (set != null) {
            for (MethodInfo mi : set.methodInfoSet()) {
                if (mi == callee) deciders.add(callee);
            }
        }
        if (NO_OVERRIDE_BELOW || !overrides) return;
        for (MethodInfo methodInfo : typeInfo.methods()) {
            if (methodInfo.overrides().contains(callee)) deciders.add(methodInfo);
        }
    }

    /**
     * Is this override of the callee modifying? Undecided in the sources counts as modifying, as an undecided callee
     * does (MethodInfo.isModifying): the caller hears of the verdict and upgrades. A library override without a verdict
     * says nothing.
     */
    public static boolean countsAsModifying(MethodInfo override) {
        Value.Bool nm = override.analysis().getOrNull(PropertyImpl.NON_MODIFYING_METHOD, ValueImpl.BoolImpl.class);
        return nm == null ? !override.typeInfo().compilationUnit().externalLibrary() : nm.isFalse();
    }
}
