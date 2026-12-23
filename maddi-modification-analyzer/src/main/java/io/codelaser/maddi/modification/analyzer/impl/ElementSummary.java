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

import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;

import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Stream;

import io.codelaser.maddi.cst.api.analysis.Property;
import io.codelaser.maddi.cst.api.analysis.PropertyValueMap;
import io.codelaser.maddi.cst.api.element.Element;
import io.codelaser.maddi.cst.api.expression.Lambda;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;

/**
 * What a dependent can see of an element: its cross-type-derived values, and a method's parameters' values, as text
 * with names instead of identities, so that the summary of an element of one generation compares with the summary of
 * the element of the same name in the next. The early cutoff of a seeded analysis compares a re-parsed element's
 * summary with the previous generation's ({@link IteratingAnalyzerImpl#setPriorSummaries}): equal, its dependents'
 * carried values still hold.
 * <p>
 * A value whose text holds an identity makes two equal values differ; that costs a wake, never a wrong result.
 */
public class ElementSummary {

    private ElementSummary() {
    }

    public static String of(Info info) {
        StringBuilder sb = new StringBuilder();
        append(sb, "", info.analysis());
        if (info instanceof MethodInfo mi) {
            for (ParameterInfo pi : mi.parameters()) append(sb, pi.index() + ":", pi.analysis());
        }
        return withoutPositions(sb);
    }

    static String withoutPositions(CharSequence summary) {
        return POSITION.matcher(summary).replaceAll("");
    }

    /*
     A string literal in a link prints as its source position ("stringConstant@853-70:853-73"), which moves with every
     line added above it: after an edit, every method whose summary links to a literal read as moved, and the seeded
     run fell back to the cold analysis (fernflower's Statement.toString(int), maddi-mod#128). The position goes;
     which literal it is makes no difference to a dependent.
     Since #198 (6fd1ea947) a field of a scope that is no variable prints with the scope's short position as well,
     'stringConstant@853-70:853-73@853-70.§m' (Util.nonVariableScope): the '@853-70' was left, and the same method
     read as moved again (TestIncrementalFernflower, slowTest gate 47621084390). Both forms go.
     */
    private static final java.util.regex.Pattern POSITION =
            java.util.regex.Pattern.compile("@\\d+-\\d+(?::\\d+-\\d+)?");

    /**
     * The summaries of every element of {@code primaryTypes}, theirs and their nested types', anonymous and local
     * classes and lambdas included. By element, not by name: two methods can share one (another return type in
     * Kotlin, MethodInfo#identity, a second source set), and an element equals its counterpart of the previous
     * generation (CodeLaser/maddi-mod#308). The early cutoff compares each seed element with its entry here, and a
     * missing entry counts as moved: without the lambdas' types, every edit to a type that declares one fell back to
     * the cold analysis (fernflower's VarVersionsProcessor.$0, $1 on a comment-only edit).
     */
    public static Map<Info, String> ofTypes(Iterable<TypeInfo> primaryTypes) {
        Map<Info, String> map = new HashMap<>();
        Consumer<TypeInfo> put = type -> {
            map.put(type, of(type));
            type.constructorAndMethodStream().forEach(m -> map.put(m, of(m)));
            type.fields().forEach(f -> map.put(f, of(f)));
        };
        for (TypeInfo primaryType : primaryTypes) {
            primaryType.recursiveSubTypeStreamIncludingLocal().forEach(type -> {
                put.accept(type);
                lambdaTypes(type).forEach(put);
            });
        }
        return map;
    }

    /*
     Not compared: the values written after the iteration loop, which a seeded run has not written yet when the cutoff
     compares, and which are computed over the whole order afterwards anyway: nullability (NullabilityPass), the
     culprits, the explanations of a verdict (GuardAnalyzerImpl, TypeCulprit), which feed no other verdict, and the
     ownership pass's verdicts (OwnershipPass.write, after iterate). Its feed into the fixpoint, HANDED_OVER_PARAMETER,
     is checked on its own at the end of a seeded run (IteratingAnalyzerImpl, CodeLaser/maddi-mod#131).
     */
    private static final java.util.Set<String> OWNERSHIP = java.util.Set.of(PropertyImpl.FRESH_METHOD.key(),
            PropertyImpl.BORROWED_PARAMETER.key(), PropertyImpl.OWNED_FIELD.key(),
            PropertyImpl.OWNED_ELEMENTS_FIELD.key(), PropertyImpl.SHARED_IMMUTABLE_FIELD.key(),
            PropertyImpl.HANDED_OVER_PARAMETER.key());

    private static boolean afterTheLoop(Property property) {
        String key = property.key();
        return key.startsWith("nullability") || key.endsWith("Culprit") || key.contains("CulpritMethod")
               || OWNERSHIP.contains(key);
    }

    /*
     The types of the lambdas in a type's own code. localTypeStream() visits lambda bodies (it collects the
     anonymous and local classes declared in them) but not the lambdas themselves; a nested lambda is in the
     visit too, so this needs no recursion.
     */
    private static Stream<TypeInfo> lambdaTypes(TypeInfo type) {
        Stream.Builder<TypeInfo> builder = Stream.builder();
        Predicate<Element> collect = e -> {
            if (e instanceof Lambda lambda && lambda.methodInfo() != null) builder.add(lambda.methodInfo().typeInfo());
            return true;
        };
        type.fields().forEach(f -> {
            if (f.initializer() != null) f.initializer().visit(collect);
        });
        type.constructorAndMethodStream().filter(mi -> mi.methodBody() != null)
                .forEach(mi -> mi.methodBody().visit(collect));
        return builder.build();
    }

    private static void append(StringBuilder sb, String prefix, PropertyValueMap map) {
        TreeMap<String, String> sorted = new TreeMap<>();
        map.propertyValueStream()
                .filter(pv -> pv.property().analysisTier() == Property.AnalysisTier.CROSS_TYPE_DERIVED)
                .filter(pv -> !afterTheLoop(pv.property()))
                // a default is what an absent value reads as: a run that wrote it equals one that did not
                .filter(pv -> !pv.value().equals(pv.property().defaultValue()))
                .forEach(pv -> sorted.put(pv.property().key(), String.valueOf(pv.value())));
        sorted.forEach((k, v) -> sb.append(prefix).append(k).append('=').append(v).append('\n'));
    }
}
