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
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import io.codelaser.maddi.cst.api.analysis.PropertyValueMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.codelaser.maddi.cst.api.element.Element;
import io.codelaser.maddi.cst.api.expression.ConstructorCall;
import io.codelaser.maddi.cst.api.expression.Expression;
import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.expression.Lambda;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.InfoMapView;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.statement.LocalTypeDeclaration;
import io.codelaser.maddi.cst.api.statement.Statement;
import io.codelaser.maddi.modification.prepwork.variable.Links;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableInfoContainerImpl;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableInfoImpl;

/**
 * The mirror of {@link ClearDerived}: carry the cross-type-derived tier of a {@code REWIRE} type, the analyzer's
 * output, from the previous generation onto the rewired copy, so that a seeded analysis can start from the changed
 * types alone and spare the cone (docs/design/incremental-and-overlay.md §3 item 3). Call after prep, which skips a
 * rewired type with its intrinsic tier carried, and before the seeded analysis.
 * <p>
 * Every level {@link ClearDerived} clears is carried: the type and its nested, anonymous and local types, the methods
 * (lambdas included) and their parameters, the fields and their initializers, and per variable of the variable data
 * the links and the derived values the link computer and the analyzer wrote. A rewired {@code VariableInfo} drops
 * those ({@link VariableInfoImpl#rewire}); without them a field of the cone, analysed again because a callee changed,
 * would read its methods' links as undecided. The copies are found through the rewire's own memo
 * ({@link InfoMapView#rewiredIfPresent}); a statement's own analysis map is not memoized and is not carried, which is
 * what {@link ClearDerived} would clear before a recompute anyway.
 * <p>
 * The target's derived tier is cleared first: prep may have written some of it, and {@code setAll} refuses to
 * overwrite. The carried values are the previous analysis' for a type whose source did not change; when an input
 * did change, the seeded worklist reaches the type, and {@link ClearDerived} clears it before its first recompute.
 * <p>
 * An element with a value that names a declaration the new generation no longer has, such as a private field that was
 * renamed, carries nothing, and is to be analysed again ({@link CarryView}, CodeLaser/maddi-mod#353).
 */
public class CarryDerived {

    private CarryDerived() {
    }

    private static final Logger LOGGER = LoggerFactory.getLogger(CarryDerived.class);
    // diagnostic: CARRYTRACE=a,b logs the derived values of every field whose name contains a or b, before and after
    // its carry
    private static final List<String> TRACE = System.getenv("CARRYTRACE") == null ? List.of()
            : List.of(System.getenv("CARRYTRACE").split(","));

    static boolean traced(String fqn) {
        for (String t : TRACE) if (fqn.contains(t)) return true;
        return false;
    }

    /**
     * Carry everything of {@code oldType}, a primary type the rewire copied, onto its copy in {@code view}.
     *
     * @return the elements, of the new generation, whose values could not be carried: they have no derived values, and
     * must be in the seed of the analysis
     */
    public static Set<Info> primaryType(TypeInfo oldType, InfoMapView view) {
        InfoMapView carryView = new CarryView(view);
        Set<Info> notCarried = new HashSet<>();
        oldType.recursiveSubTypeStream().forEach(type -> {
            TypeInfo newType = view.typeInfoNullIfAbsent(type);
            if (newType == null || newType == type) return;
            element(newType, notCarried, () -> map(type.analysis(), newType.analysis(), carryView));
            type.constructorAndMethodStream()
                    .forEach(m -> element(view.methodInfo(m), notCarried, () -> method(m, carryView)));
            for (FieldInfo f : type.fields()) element(view.fieldInfo(f), notCarried, () -> field(f, carryView));
        });
        return notCarried;
    }

    // an element of the analysis order, with everything declared in its body: all of its values, or none
    private static void element(Info newInfo, Set<Info> notCarried, Runnable carry) {
        try {
            carry.run();
        } catch (CarryView.Gone gone) {
            LOGGER.debug("Not carried: {}, which names {}", newInfo, gone.getMessage());
            ClearDerived.element(newInfo);
            notCarried.add(newInfo);
        }
    }

    // a type declared in a body
    private static void type(TypeInfo oldType, InfoMapView view) {
        oldType.recursiveSubTypeStream().forEach(type -> {
            TypeInfo newType = view.typeInfoNullIfAbsent(type);
            if (newType == null || newType == type) return;
            map(type.analysis(), newType.analysis(), view);
            type.constructorAndMethodStream().forEach(m -> method(m, view));
            for (FieldInfo f : type.fields()) field(f, view);
        });
    }

    private static void method(MethodInfo oldMethod, InfoMapView view) {
        MethodInfo newMethod = view.methodInfo(oldMethod);
        if (newMethod == oldMethod) return;
        map(oldMethod.analysis(), newMethod.analysis(), view);
        variableData(oldMethod.analysis(), view);
        for (ParameterInfo p : oldMethod.parameters()) {
            map(p.analysis(), view.parameterInfo(p).analysis(), view);
        }
        if (oldMethod.methodBody() != null) {
            body(oldMethod.methodBody(), view);
            callSites(oldMethod.methodBody(), newMethod.methodBody(), view);
        }
    }

    private static void field(FieldInfo oldField, InfoMapView view) {
        FieldInfo newField = view.fieldInfo(oldField);
        boolean trace = !TRACE.isEmpty() && traced(oldField.fullyQualifiedName());
        if (trace) {
            LOGGER.info("CARRYTRACE field {} old {} -> new {}{}\n  old: {}", oldField.fullyQualifiedName(),
                    System.identityHashCode(oldField), System.identityHashCode(newField),
                    newField == oldField ? " (same object, not carried)" : "", oldField.analysis());
        }
        if (newField == oldField) return;
        map(oldField.analysis(), newField.analysis(), view);
        if (trace) LOGGER.info("CARRYTRACE field {} carried\n  new: {}", newField.fullyQualifiedName(),
                newField.analysis());
        map(oldField.analysisOfInitializer(), newField.analysisOfInitializer(), view);
        variableData(oldField.analysisOfInitializer(), view);
        if (oldField.initializer() != null && !oldField.initializer().isEmpty()) {
            body(oldField.initializer(), view);
            callSites(oldField.initializer(), newField.initializer(), view);
        }
    }

    /*
     The call sites' own analysis maps: the link computer's argument links (LINKED_VARIABLES_ARGUMENTS), which the
     MODREACH reachability reads for its caller-to-callee edges. The rewire memoizes no expression, so the old and new
     calls are paired by walking both bodies in the same order, which a type whose source did not change allows; a
     pairing that does not line up carries nothing. Without these, every call site of a rewired type read as one
     without argument links, and the early cutoff's MODREACH round rewrote hundreds of verdicts outside the seed
     (fernflower: a one-line edit with 196 dependent types).
     */
    private static void callSites(Element oldRoot, Element newRoot, InfoMapView view) {
        if (newRoot == null || oldRoot == newRoot) return;
        List<Expression> oldCalls = calls(oldRoot);
        List<Expression> newCalls = calls(newRoot);
        if (oldCalls.size() != newCalls.size()) return;
        for (int i = 0; i < oldCalls.size(); i++) {
            Expression o = oldCalls.get(i);
            Expression n = newCalls.get(i);
            if (o.getClass() != n.getClass() || !callee(o).equals(callee(n))) return;
        }
        for (int i = 0; i < oldCalls.size(); i++) {
            copyAbsent(oldCalls.get(i).analysis(), newCalls.get(i).analysis(), view, true);
            // a callee made per call site (the synthetic constructor of an array creation, 'new byte[n]') is a new
            // object in the copy, which the rewire does not map, and which nothing analyses: its values, its
            // parameter's '@Modified' among them, come along with the call (fernflower: 8 MODREACH seeds)
            MethodInfo oldCallee = calleeInfo(oldCalls.get(i));
            MethodInfo newCallee = calleeInfo(newCalls.get(i));
            if (oldCallee != null && newCallee != null && oldCallee != newCallee
                && view.methodInfo(oldCallee) != newCallee) {
                copyAbsent(oldCallee.analysis(), newCallee.analysis(), view, false);
                for (int p = 0; p < oldCallee.parameters().size() && p < newCallee.parameters().size(); p++) {
                    copyAbsent(oldCallee.parameters().get(p).analysis(), newCallee.parameters().get(p).analysis(),
                            view, false);
                }
            }
        }
    }

    // what 'to' lacks of 'from', rewired; a value without a rewire is not carried, a recompute derives it again
    private static void copyAbsent(PropertyValueMap from, PropertyValueMap to, InfoMapView view, boolean derivedOnly) {
        if (from == to) return;
        from.propertyValueStream()
                .filter(pv -> !derivedOnly || ClearDerived.DERIVED.test(pv.property()))
                .filter(pv -> !to.haveAnalyzedValueFor(pv.property()))
                .forEach(pv -> {
                    try {
                        to.set(pv.property(), pv.value().rewire(view));
                    } catch (UnsupportedOperationException e) {
                        // not carried
                    }
                });
    }

    private static MethodInfo calleeInfo(Expression call) {
        if (call instanceof MethodCall mc) return mc.methodInfo();
        // an anonymous creation's is the superclass constructor (maddi#214): two creations of different
        // supertypes no longer compare equal
        return ((ConstructorCall) call).constructor();
    }

    // the calls of a body in visit order, as body() walks it: a lambda's and a local type's are their own methods'
    private static List<Expression> calls(Element root) {
        List<Expression> list = new ArrayList<>();
        root.visit(e -> {
            if (e instanceof MethodCall || e instanceof ConstructorCall) list.add((Expression) e);
            return !(e instanceof Lambda) && !(e instanceof LocalTypeDeclaration);
        });
        return list;
    }

    private static String callee(Expression call) {
        MethodInfo mi = calleeInfo(call);
        return mi == null ? "" : mi.fullyQualifiedName();
    }

    // as ClearDerived.body: the statements' variable data, and the types and lambdas declared inside
    private static void body(Element root, InfoMapView view) {
        root.visit(e -> {
            if (e instanceof Statement statement) {
                variableData(statement.analysis(), view);
            }
            if (e instanceof ConstructorCall cc && cc.anonymousClass() != null) {
                type(cc.anonymousClass(), view);
            } else if (e instanceof Lambda lambda) {
                // the lambda's type has values of its own (immutableType, independentType, ...); without them the
                // copy's summary differs from a fresh analysis's, and the early cutoff falls back
                TypeInfo lambdaType = lambda.methodInfo().typeInfo();
                TypeInfo newLambdaType = view.typeInfoNullIfAbsent(lambdaType);
                if (newLambdaType != null && newLambdaType != lambdaType) {
                    map(lambdaType.analysis(), newLambdaType.analysis(), view);
                }
                method(lambda.methodInfo(), view);
                return false;
            } else if (e instanceof LocalTypeDeclaration ltd) {
                type(ltd.typeInfo(), view);
                return false;
            }
            return true;
        });
    }

    private static void map(PropertyValueMap from, PropertyValueMap to, InfoMapView view) {
        if (from == to) return;
        to.removeIf(ClearDerived.DERIVED);
        to.setAll(from.rewire(view, ClearDerived.DERIVED));
    }

    // per variable: the links and the derived analysis, onto the copy the rewire made of each VariableInfo
    private static void variableData(PropertyValueMap analysis, InfoMapView view) {
        VariableDataImpl vd = analysis.getOrNull(VariableDataImpl.VARIABLE_DATA, VariableDataImpl.class);
        if (vd == null) return;
        vd.variableInfoContainerStream().forEach(vic -> {
            if (vic instanceof VariableInfoContainerImpl impl) {
                impl.forEachOwnInfo(vi -> variableInfo(vi, view));
            }
        });
    }

    private static void variableInfo(VariableInfoImpl oldVi, InfoMapView view) {
        VariableInfoImpl newVi = view.rewiredIfPresent(oldVi);
        if (newVi == null || newVi == oldVi) return;
        Links links = (Links) oldVi.peek(null); // without recording an access
        if (links != null && newVi.peek(null) == null) {
            newVi.setLinkedVariables((Links) links.rewire(view));
        }
        map(oldVi.analysis(), newVi.analysis(), view);
    }
}
