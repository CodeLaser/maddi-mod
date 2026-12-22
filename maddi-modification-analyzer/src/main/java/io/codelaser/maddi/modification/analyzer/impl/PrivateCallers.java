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

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.codelaser.maddi.cst.api.element.Element;
import io.codelaser.maddi.cst.api.expression.ConstructorCall;
import io.codelaser.maddi.cst.api.expression.Lambda;
import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.statement.ExplicitConstructorInvocation;
import io.codelaser.maddi.modification.link.impl.Gate;

/**
 * Who calls the private constructors and methods of a type (CodeLaser/maddi-mod#288). Rule 3 of road §050 exempts
 * their parameters, as no outside caller reaches them; what a caller passes can still be shared:
 * {@code static A of(List<X> l) { return new A(l); }}. All callers are known, they are in the primary type (road §055,
 * "Transfer"). A private caller's own parameter is again only as shared as what its callers pass, so they count too.
 * Gate NOPRIVATECALLERINDEP.
 */
final class PrivateCallers {
    static final boolean OFF = Gate.isSet("NOPRIVATECALLERINDEP");

    private PrivateCallers() {
    }

    /** The methods, constructors and lambda bodies that reach a private constructor or method of {@code owner}. */
    static Set<MethodInfo> of(TypeInfo owner) {
        if (OFF || owner.constructorAndMethodStream().noneMatch(mi -> mi.access().isPrivate()
                                                                      && !mi.parameters().isEmpty())) {
            return Set.of();
        }
        // callee -> its callers in the primary type
        Map<MethodInfo, Set<MethodInfo>> callers = new LinkedHashMap<>();
        owner.primaryType().recursiveSubTypeStreamIncludingLocal().flatMap(TypeInfo::constructorAndMethodStream)
                .forEach(mi -> calls(mi, callers, new HashSet<>()));
        Set<MethodInfo> result = new LinkedHashSet<>();
        Deque<MethodInfo> todo = new ArrayDeque<>(owner.constructorAndMethodStream()
                .filter(mi -> mi.access().isPrivate()).toList());
        while (!todo.isEmpty()) {
            for (MethodInfo caller : callers.getOrDefault(todo.removeFirst(), Set.of())) {
                if (result.add(caller) && caller.access().isPrivate()) todo.addLast(caller);
            }
        }
        return result;
    }

    private static void calls(MethodInfo caller, Map<MethodInfo, Set<MethodInfo>> callers, Set<MethodInfo> visited) {
        if (caller.methodBody() == null || caller.methodBody().isEmpty() || !visited.add(caller)) return;
        caller.methodBody().visit((Element e) -> {
            if (e instanceof Lambda lambda) {
                // its body has variable data of its own
                calls(lambda.methodInfo(), callers, visited);
                return false;
            }
            MethodInfo callee = switch (e) {
                case ConstructorCall cc -> cc.constructor();
                case MethodCall mc -> mc.methodInfo();
                case ExplicitConstructorInvocation eci -> eci.methodInfo();
                default -> null;
            };
            if (callee != null) callers.computeIfAbsent(callee, _ -> new LinkedHashSet<>()).add(caller);
            return true;
        });
    }

    static List<MethodInfo> ofField(io.codelaser.maddi.cst.api.info.FieldInfo fieldInfo) {
        return fieldInfo.isStatic() || !fieldInfo.access().isPrivate() ? List.of() : List.copyOf(of(fieldInfo.owner()));
    }
}
