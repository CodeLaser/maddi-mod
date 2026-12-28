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

package io.codelaser.maddi.modification.analyzer.shadow;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Predicate;

import io.codelaser.maddi.cst.api.element.Element;
import io.codelaser.maddi.cst.api.expression.ConstructorCall;
import io.codelaser.maddi.cst.api.expression.EnclosedExpression;
import io.codelaser.maddi.cst.api.expression.Expression;
import io.codelaser.maddi.cst.api.expression.Lambda;
import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.expression.MethodReference;
import io.codelaser.maddi.cst.api.expression.VariableExpression;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.statement.LocalTypeDeclaration;
import io.codelaser.maddi.cst.api.statement.ReturnStatement;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.This;

/**
 * Can a method get at what certain fields of its object hold? Read off the source: the method, or a method it calls on
 * the same object, mentions such a field, or hands its object to code that is not followed. "No" is certain, every
 * doubt is a "yes". Used for {@code new B(m).build()} (CodeLaser/maddi-mod#318) and {@code iterator().next()}
 * (CodeLaser/maddi-mod#317).
 */
final class ReachesField {

    /** the fields asked about are those of {@code key}, or all that {@code fields} accepts */
    private record Question(MethodInfo method, TypeInfo exactType, Object key) {
    }

    private final Map<Question, Boolean> answers = new HashMap<>();

    /**
     * @param exactType the type of the object when it is known exactly ('new B(m)'), null when a subtype is possible
     * @param key       identifies the predicate, for the cache
     */
    boolean mayReach(MethodInfo method, TypeInfo exactType, Object key, Predicate<FieldInfo> fields) {
        return answers.computeIfAbsent(new Question(method, exactType, key),
                _ -> mayReach(method, exactType, fields, new HashSet<>()));
    }

    /**
     * The method, and those it calls on the same object, directly or not, in lambdas too; null when some code is not
     * followed: the object is passed on, or goes into an anonymous or inner class.
     *
     * @param overriding the methods that override a given one, in the code that is analysed
     */
    static Set<MethodInfo> onSameObject(MethodInfo method, Function<MethodInfo, Set<MethodInfo>> overriding) {
        return onSameObject(method, overriding, _ -> false, (_, _) -> false);
    }

    /**
     * The 'this' of an enclosing type, in a method of an inner or anonymous class: another object than the method's.
     * Not when the method's type is also a subtype of the enclosing one: which object is meant is then not looked at.
     */
    static boolean isOuter(MethodInfo method, This t) {
        TypeInfo type = method.typeInfo();
        if (type == t.typeInfo() || type.superTypesExcludingJavaLangObject().contains(t.typeInfo())) return false;
        for (TypeInfo e = type.enclosingType(); e != null; e = e.enclosingType()) {
            if (e == t.typeInfo()) return true;
        }
        return false;
    }

    /**
     * @param withoutThis the anonymous classes that are known not to use the object they are made in
     * @param other       a 'this' in the method that is not the method's object
     */
    static Set<MethodInfo> onSameObject(MethodInfo method, Function<MethodInfo, Set<MethodInfo>> overriding,
                                        Predicate<TypeInfo> withoutThis, BiPredicate<MethodInfo, This> other) {
        Set<MethodInfo> all = new LinkedHashSet<>();
        Deque<MethodInfo> todo = new ArrayDeque<>(List.of(method));
        boolean[] lost = {false};
        while (!todo.isEmpty() && !lost[0]) {
            MethodInfo m = todo.poll();
            if (!all.add(m) || m.methodBody() == null) continue;
            Set<Expression> harmless = Collections.newSetFromMap(new IdentityHashMap<>());
            m.methodBody().visit((Element e) -> {
                if (lost[0]) return false;
                switch (e) {
                    case LocalTypeDeclaration _ -> lost[0] = true;
                    case ConstructorCall cc when cc.anonymousClass() != null && withoutThis.test(cc.anonymousClass()) -> {
                        // made here, but it does not get the object
                    }
                    case ConstructorCall cc when cc.anonymousClass() != null
                                                 || cc.constructor() != null && cc.constructor().typeInfo().isInnerClass() ->
                            lost[0] = true;
                    case ReturnStatement rs -> markHarmless(rs.expression(), harmless);
                    case MethodReference mr when isThis(mr.scope()) != null && other.test(m, (This) isThis(mr.scope()).variable()) ->
                            markHarmless(mr.scope(), harmless);
                    case MethodCall mc when isThis(mc.object()) != null && other.test(m, (This) isThis(mc.object()).variable()) ->
                            markHarmless(mc.object(), harmless);
                    case MethodReference mr when isThis(mr.scope()) != null ->
                            follow(mr.methodInfo(), isThis(mr.scope()), mr.scope(), harmless, overriding, todo);
                    case MethodCall mc when isThis(mc.object()) != null ->
                            follow(mc.methodInfo(), isThis(mc.object()), mc.object(), harmless, overriding, todo);
                    case VariableExpression ve when ve.variable() instanceof This t -> {
                        if (!harmless.contains(ve) && !other.test(m, t)) lost[0] = true;
                    }
                    case VariableExpression ve when ve.variable() instanceof FieldReference fr ->
                            markHarmless(fr.scope(), harmless);
                    default -> {
                    }
                }
                return !lost[0];
            });
        }
        return lost[0] ? null : all;
    }

    private static void follow(MethodInfo callee, VariableExpression self, Expression object, Set<Expression> harmless,
                               Function<MethodInfo, Set<MethodInfo>> overriding, Deque<MethodInfo> todo) {
        markHarmless(object, harmless);
        if (callee.isStatic()) return;
        todo.add(callee);
        if (!((This) self.variable()).writeSuper()) todo.addAll(overriding.apply(callee));
    }

    private static boolean mayReach(MethodInfo method, TypeInfo exactType, Predicate<FieldInfo> fields,
                                    Set<MethodInfo> seen) {
        if (!seen.add(method)) return false; // recursion: the first visit answers
        if (method.isAbstract() || method.methodBody() == null || method.methodBody().isEmpty()) return true;
        boolean[] reaches = {false};
        // 'this' as the object of a call, the scope of a field, or the value returned: it goes nowhere else
        Set<Expression> harmless = Collections.newSetFromMap(new IdentityHashMap<>());
        method.methodBody().visit((Element e) -> {
            if (reaches[0]) return false;
            switch (e) {
                case Lambda _, LocalTypeDeclaration _ -> reaches[0] = true;
                case MethodReference mr when isThis(mr.scope()) != null -> reaches[0] = true;
                case ConstructorCall cc when cc.anonymousClass() != null
                                             || cc.constructor() != null && cc.constructor().typeInfo().isInnerClass() ->
                        reaches[0] = true;
                case ReturnStatement rs -> markHarmless(rs.expression(), harmless);
                case MethodCall mc -> {
                    VariableExpression self = isThis(mc.object());
                    if (self != null) {
                        markHarmless(mc.object(), harmless);
                        MethodInfo callee = mc.methodInfo();
                        if (!callee.isStatic()) {
                            boolean known = ((This) self.variable()).writeSuper() || notOverridden(callee, exactType);
                            if (!known || mayReach(callee, exactType, fields, seen)) reaches[0] = true;
                        }
                    }
                }
                case VariableExpression ve -> {
                    if (ve.variable() instanceof This) {
                        if (!harmless.contains(ve)) reaches[0] = true;
                    } else if (ve.variable().variableStreamDescend()
                            .anyMatch(v -> v instanceof FieldReference fr && fields.test(fr.fieldInfo()))) {
                        reaches[0] = true;
                    } else if (ve.variable() instanceof FieldReference fr) {
                        markHarmless(fr.scope(), harmless);
                    }
                }
                default -> {
                }
            }
            return !reaches[0];
        });
        return reaches[0];
    }

    private static VariableExpression isThis(Expression e) {
        Expression x = e;
        while (x instanceof EnclosedExpression enclosed) x = enclosed.expression();
        return x instanceof VariableExpression ve && ve.variable() instanceof This ? ve : null;
    }

    private static void markHarmless(Expression e, Set<Expression> harmless) {
        VariableExpression self = e == null ? null : isThis(e);
        if (self != null) harmless.add(self);
    }

    /** the body that a call on 'this' runs is the callee's own */
    private static boolean notOverridden(MethodInfo callee, TypeInfo exactType) {
        if (callee.access().isPrivate() || callee.isFinal() || callee.typeInfo().isFinal()) return true;
        TypeInfo t = exactType;
        while (t != null) {
            if (t == callee.typeInfo()) return true;
            if (t.methods().stream().anyMatch(m -> m.overrides().contains(callee))) return false;
            t = t.parentClass() == null ? null : t.parentClass().typeInfo();
        }
        return false; // unknown exact type, or a default method
    }
}
