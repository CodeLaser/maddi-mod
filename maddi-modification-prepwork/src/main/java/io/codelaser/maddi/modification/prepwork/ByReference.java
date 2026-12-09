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
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.codelaser.maddi.cst.api.element.Element;
import io.codelaser.maddi.cst.api.expression.Assignment;
import io.codelaser.maddi.cst.api.expression.ConstructorCall;
import io.codelaser.maddi.cst.api.expression.Expression;
import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.expression.VariableExpression;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.statement.LocalVariableCreation;
import io.codelaser.maddi.cst.api.variable.LocalVariable;
import io.codelaser.maddi.cst.api.variable.Variable;

/**
 * Passing by reference (maddi#239: {@link ParameterInfo#passing()}, {@link LocalVariable#passing()}), which a C# front
 * end builds and Java never does. Two writes the CST does not spell as an assignment:
 * <ul>
 *     <li>an argument at a {@code ref} or {@code out} parameter is the caller's variable itself, which the callee may
 *     assign ({@code Interlocked.CompareExchange(ref _entries, ..)}, {@code Volatile.Write(ref e.Transformed, v)}):
 *     {@link #assignedArguments};</li>
 *     <li>a plain assignment {@code x = v} to a {@code ref} local writes the location the local aliases, not the
 *     local ({@code ref int x = ref a[0]; x = 1;} writes a[0]): {@link RefLocals#locations}.</li>
 * </ul>
 * Both are assignments of the location to the prepwork (a field written so is not final, its owner's method
 * modifying) and to the link engine (the location's scopes are modified).
 */
public final class ByReference {
    private ByReference() {
    }

    /**
     * The arguments at a {@code ref} or {@code out} parameter that are variables (a local, a parameter, a field, an
     * array element): each may be assigned by the call. A varargs position takes the last parameter's passing.
     */
    public static List<Variable> assignedArguments(Expression call) {
        MethodInfo method;
        List<Expression> arguments;
        if (call instanceof MethodCall mc) {
            method = mc.methodInfo();
            arguments = mc.parameterExpressions();
        } else if (call instanceof ConstructorCall cc && cc.constructor() != null) {
            method = cc.constructor();
            arguments = cc.parameterExpressions();
        } else {
            return List.of();
        }
        List<ParameterInfo> parameters = method.parameters();
        if (parameters.isEmpty() || arguments.isEmpty()) return List.of();
        List<Variable> result = null;
        for (int i = 0; i < arguments.size(); i++) {
            ParameterInfo pi = parameters.get(Math.min(i, parameters.size() - 1));
            if (pi.passing().assignsArgument() && arguments.get(i) instanceof VariableExpression ve) {
                if (result == null) result = new ArrayList<>(2);
                result.add(ve.variable());
            }
        }
        return result == null ? List.of() : result;
    }

    /** The passing of the parameter an argument at this position goes to, VALUE for anything but a call. */
    public static ParameterInfo.Passing passingOfArgument(Expression call, int index) {
        MethodInfo method = call instanceof MethodCall mc ? mc.methodInfo()
                : call instanceof ConstructorCall cc ? cc.constructor() : null;
        if (method == null || method.parameters().isEmpty()) return ParameterInfo.Passing.VALUE;
        return method.parameters().get(Math.min(index, method.parameters().size() - 1)).passing();
    }

    /**
     * The locations each {@code ref} local of a body may alias: the variable of its initializer ({@code ref T x = ref
     * e}) and of every rebinding ({@code x = ref e2}), whatever their order (a may-alias, flow-insensitive). Keyed by
     * name, as {@link LocalVariable#equals} compares: two same-named ref locals of sibling scopes share their
     * locations, which only adds writes. A location that is not a variable (a method's ref return) is not recorded.
     */
    public record RefLocals(Map<String, Set<Variable>> byName) {
        public static final RefLocals EMPTY = new RefLocals(Map.of());

        public static RefLocals of(Element body) {
            if (body == null) return EMPTY;
            Map<String, Set<Variable>> map = new HashMap<>();
            body.visit(e -> {
                if (e instanceof LocalVariableCreation lvc) {
                    lvc.localVariableStream().forEach(lv -> {
                        if (lv.passing() == ParameterInfo.Passing.REF
                            && lv.assignmentExpression() instanceof VariableExpression ve) {
                            map.computeIfAbsent(lv.simpleName(), _ -> new LinkedHashSet<>()).add(ve.variable());
                        }
                    });
                } else if (e instanceof Assignment a && a.isRefReassignment()
                           && a.variableTarget() instanceof LocalVariable lv
                           && a.value() instanceof VariableExpression ve) {
                    map.computeIfAbsent(lv.simpleName(), _ -> new LinkedHashSet<>()).add(ve.variable());
                }
                return true;
            });
            return map.isEmpty() ? EMPTY : new RefLocals(Map.copyOf(map));
        }

        /**
         * The locations a plain assignment writes besides its target: those of the ref local it assigns. Empty for a
         * rebinding ({@code x = ref e}), which writes nothing, and for every other target.
         */
        public Set<Variable> locations(Assignment a) {
            if (byName.isEmpty() || a.isRefReassignment()) return Set.of();
            if (!(a.variableTarget() instanceof LocalVariable lv) || lv.passing() != ParameterInfo.Passing.REF) {
                return Set.of();
            }
            Set<Variable> direct = byName.get(lv.simpleName());
            if (direct == null) return Set.of();
            // a location that is itself a ref local ('ref int y = ref x'): the locations it aliases, transitively
            Set<Variable> result = new LinkedHashSet<>();
            Set<String> seen = new java.util.HashSet<>();
            seen.add(lv.simpleName());
            java.util.ArrayDeque<Variable> todo = new java.util.ArrayDeque<>(direct);
            while (!todo.isEmpty()) {
                Variable v = todo.poll();
                result.add(v);
                if (v instanceof LocalVariable l2 && l2.passing() == ParameterInfo.Passing.REF
                    && seen.add(l2.simpleName())) {
                    todo.addAll(byName.getOrDefault(l2.simpleName(), Set.of()));
                }
            }
            return result;
        }
    }
}
