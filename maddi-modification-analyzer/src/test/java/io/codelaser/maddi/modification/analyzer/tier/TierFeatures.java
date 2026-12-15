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
package io.codelaser.maddi.modification.analyzer.tier;

import java.util.*;

import io.codelaser.maddi.cst.api.element.Element;
import io.codelaser.maddi.cst.api.expression.*;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.statement.*;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.DependentVariable;

/**
 * The language features of one test input, read from its parsed CST: what makes the input complicated for the linking
 * engine and the analyzer. Recursion is a cycle in the input's own call graph (lambdas included); a recursive type
 * holds itself through its fields. Library calls are split by whether the callee carries an analysis hint (an
 * analysis loaded with the results) or not.
 */
public final class TierFeatures {
    /**
     * The features that make an input more than basic. Generic types and methods are basic (Bart, 2026-12-14): a type
     * parameter is hidden content, the plainest case the engine has.
     */
    public static final Set<String> COMPLICATED = Set.of("loop", "for-each", "lambda", "method-reference",
            "library-functional", "cast", "instanceof", "switch", "try", "throw", "recursion", "recursive-type",
            "inner-class", "anonymous-class", "local-type", "varargs-call", "varargs-array-call", "own-hierarchy",
            "own-override", "array", "array-access", "array-field", "synchronized",
            "mutable-static-field", "if-else-alternatives");

    /*
     Features that nearly always come together count as one concept: an override needs a hierarchy of one's own, an
     indexed write to a field an array field, a lambda handed to the JDK a library functional interface. Counted apart,
     two thirds of the 'two features' tier was one idea counted twice. The level is the number of concepts; the
     feature column keeps the fine names.
     */
    public static final Map<String, String> CONCEPT = Map.of(
            "own-hierarchy", "hierarchy", "own-override", "hierarchy",
            "array", "array", "array-access", "array", "array-field", "array",
            "cast", "type-test", "instanceof", "type-test",
            "lambda", "functional", "method-reference", "functional", "library-functional", "functional");

    /** the complicated concepts among these features, in a stable order */
    public static List<String> concepts(Collection<String> features) {
        return features.stream().filter(COMPLICATED::contains).map(f -> CONCEPT.getOrDefault(f, f))
                .distinct().sorted().toList();
    }

    private final String pkg;
    private final Map<String, Integer> counts = new TreeMap<>();
    public final Set<String> hinted = new TreeSet<>();
    public final Set<String> unhinted = new TreeSet<>();
    final Map<MethodInfo, Set<MethodInfo>> calls = new HashMap<>();
    final Set<TypeInfo> own = new HashSet<>();

    public TierFeatures(String pkg) { this.pkg = pkg; }

    void add(String f) { counts.merge(f, 1, Integer::sum); }

    boolean isOwn(TypeInfo t) { return t != null && t.fullyQualifiedName().startsWith(pkg + "."); }

    /** Scans every type of the input: all top-level types of its compilation unit, and their nested types. */
    public void scan(TypeInfo anyPrimary) {
        anyPrimary.compilationUnit().types().forEach(p -> p.recursiveSubTypeStream().forEach(own::add));
        // a snapshot: anonymous classes join 'own' during the scan (their methods are scanned where they are found)
        for (TypeInfo t : List.copyOf(own)) {
            if (t.compilationUnitOrEnclosingType().isRight()) add(t.isStatic() ? "nested-static-type" : "inner-class");
            if (!t.typeParameters().isEmpty()) add("generic-type");
            if (t.isInterface()) add("interface");
            ParameterizedType parent = t.parentClass();
            if (parent != null && isOwn(parent.typeInfo())) add("own-hierarchy");
            for (ParameterizedType i : t.interfacesImplemented()) if (isOwn(i.typeInfo())) add("own-hierarchy");
            for (FieldInfo fi : t.fields()) {
                ParameterizedType ft = fi.type();
                if (ft.arrays() > 0) add("array-field");
                if (fi.isStatic() && !fi.isFinal()) add("mutable-static-field");
            }
            t.constructorAndMethodStream().forEach(mi -> scanMethod(mi));
        }
        // a type that holds itself, directly or through other own types: a recursive data structure
        Map<TypeInfo, Set<TypeInfo>> holds = new HashMap<>();
        for (TypeInfo t : own) {
            Set<TypeInfo> s = new HashSet<>();
            for (FieldInfo fi : t.fields()) {
                TypeInfo ft = fi.type().typeInfo();
                if (isOwn(ft)) s.add(ft);
                fi.type().parameters().forEach(p -> { if (isOwn(p.typeInfo())) s.add(p.typeInfo()); });
            }
            holds.put(t, s);
        }
        if (hasCycle(holds)) add("recursive-type");
        if (hasCycle(calls)) add("recursion");
        for (MethodInfo mi : calls.keySet()) {
            if (!mi.overrides().isEmpty() && mi.overrides().stream().anyMatch(o -> isOwn(o.typeInfo()))) add("own-override");
        }
    }

    void scanMethod(MethodInfo mi) {
        if (!mi.typeParameters().isEmpty()) add("generic-method");
        Set<MethodInfo> callees = calls.computeIfAbsent(mi, x -> new HashSet<>());
        if (mi.methodBody() == null) return;
        mi.methodBody().visit((Element e) -> {
            switch (e) {
                case LoopStatement ls -> add(ls instanceof ForEachStatement ? "for-each" : "loop");
                case SwitchStatementNewStyle s -> add("switch");
                case SwitchStatementOldStyle s -> add("switch");
                case SwitchExpression s -> add("switch");
                case TryStatement s -> add("try");
                case ThrowStatement s -> add("throw");
                case SynchronizedStatement s -> add("synchronized");
                case LocalTypeDeclaration s -> add("local-type");
                case Lambda l -> {
                    add("lambda");
                    callees.add(l.methodInfo());
                    if (l.methodInfo().methodBody() != null) scanMethod(l.methodInfo());
                }
                case MethodReference r -> add("method-reference");
                case Cast c -> add("cast");
                case InstanceOf i -> add("instanceof");
                case InlineConditional i -> add("conditional-expression");
                case IfElseStatement ie -> {
                    if (endsInReturnOrAssigns(ie.block()) && endsInReturnOrAssigns(ie.elseBlock())) {
                        add("if-else-alternatives");
                    }
                }
                case ArrayInitializer a -> add("array");
                case ConstructorCall cc -> {
                    if (cc.anonymousClass() != null) {
                        add("anonymous-class");
                        own.add(cc.anonymousClass());
                        cc.anonymousClass().constructorAndMethodStream().forEach(this::scanMethod);
                    }
                    if (cc.parameterizedType() != null && cc.parameterizedType().arrays() > 0) add("array");
                    if (cc.constructor() != null && !isOwn(cc.constructor().typeInfo())
                        && cc.anonymousClass() == null && cc.parameterizedType().arrays() == 0) {
                        library(cc.constructor());
                    }
                }
                case MethodCall mc -> {
                    MethodInfo callee = mc.methodInfo();
                    if (isOwn(callee.typeInfo())) callees.add(callee);
                    else library(callee);
                    List<ParameterInfo> ps = callee.parameters();
                    if (!ps.isEmpty() && ps.getLast().isVarArgs()) {
                        List<Expression> args = mc.parameterExpressions();
                        boolean expanded = args.size() != ps.size()
                                           || args.getLast().parameterizedType().arrays() < ps.getLast().parameterizedType().arrays();
                        add(expanded ? "varargs-call" : "varargs-array-call");
                    }
                }
                case VariableExpression ve when ve.variable() instanceof DependentVariable -> add("array-access");
                default -> { }
            }
            return true;
        });
    }

    // a branch that gives a value: a return, or an assignment as its last statement
    private static boolean endsInReturnOrAssigns(Block block) {
        if (block == null || block.isEmpty()) return false;
        Statement last = block.statements().getLast();
        return last instanceof ReturnStatement
               || last instanceof ExpressionAsStatement eas && eas.expression() instanceof Assignment;
    }

    void library(MethodInfo callee) {
        String name = callee.typeInfo().fullyQualifiedName() + "." + callee.name();
        boolean hint = !callee.analysis().isEmpty();
        (hint ? hinted : unhinted).add(name);
        if (callee.typeInfo().isInterface() && callee.parameters().stream()
                .anyMatch(p -> p.parameterizedType().isFunctionalInterface())) add("library-functional");
    }

    public List<String> features() {
        List<String> l = new ArrayList<>();
        counts.forEach((k, v) -> l.add(k));
        if (!hinted.isEmpty() || !unhinted.isEmpty()) l.add("library-calls");
        return l;
    }

    static <T> boolean hasCycle(Map<T, Set<T>> g) {
        Map<T, Integer> state = new HashMap<>();
        for (T t : g.keySet()) if (dfs(t, g, state)) return true;
        return false;
    }

    static <T> boolean dfs(T t, Map<T, Set<T>> g, Map<T, Integer> state) {
        Integer s = state.get(t);
        if (s != null) return s == 1;
        state.put(t, 1);
        for (T n : g.getOrDefault(t, Set.of())) if (dfs(n, g, state)) return true;
        state.put(t, 2);
        return false;
    }
}
