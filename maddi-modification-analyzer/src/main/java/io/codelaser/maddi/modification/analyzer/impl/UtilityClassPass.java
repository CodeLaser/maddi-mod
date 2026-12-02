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

import java.util.*;
import java.util.function.Predicate;

import io.codelaser.maddi.cst.api.analysis.Message;
import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.element.Element;
import io.codelaser.maddi.cst.api.expression.AnnotationExpression;
import io.codelaser.maddi.cst.api.expression.Assignment;
import io.codelaser.maddi.cst.api.expression.ConstructorCall;
import io.codelaser.maddi.cst.api.expression.EmptyExpression;
import io.codelaser.maddi.cst.api.expression.Expression;
import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.expression.VariableExpression;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.type.NullableState;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.This;
import io.codelaser.maddi.cst.impl.analysis.MessageImpl;
import io.codelaser.maddi.cst.impl.analysis.NullAnnotations;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;

/**
 * Computes {@code @UtilityClass}, {@code @Singleton} and {@code @ExtensionClass} (CodeLaser/maddi-mod#78): one pass
 * after the main analysis, over the converged immutability and nullability verdicts. It adds properties, changes
 * none, and nothing in the analysis reads them.
 * <p>
 * The candidates are the classes nobody but they themselves instantiate: a class whose constructors are all private
 * (and which no type extends), a Kotlin {@code object} (the K2 front end gives it a compiler-made static
 * {@code INSTANCE} field of its own type), or a Kotlin file facade (no constructor, only static members; its
 * extension functions take their receiver as first parameter). Then:
 * <table>
 *     <tr><th>instances</th><th>state</th><th>instance used as a value</th><th>result</th></tr>
 *     <tr><td>one, by itself</td><td>yes</td><td></td><td>{@code @Singleton}</td></tr>
 *     <tr><td>one, by itself</td><td>no</td><td>yes</td><td>{@code @Singleton}</td></tr>
 *     <tr><td>one, by itself</td><td>no</td><td>no</td><td>{@code @UtilityClass}</td></tr>
 *     <tr><td>none</td><td></td><td></td><td>{@code @ExtensionClass(of=E.class)} in the extension shape, else
 *     {@code @UtilityClass}</td></tr>
 * </table>
 * State is a field that is not static and final, the field holding the instance excepted. The instance is used as a
 * value when it is passed, stored, returned or compared, rather than only used to call a method or read a field;
 * or when the type has a supertype other than {@code Object}. {@code @UtilityClass} and {@code @ExtensionClass}
 * need the type {@code @Immutable}.
 * <p>
 * The extension shape, after the annotation's Javadoc: every non-private static method with parameters has a first
 * parameter of the same erased type {@code E}, not nullable; every one without returns a non-nullable {@code E};
 * at least one has parameters. A primitive or an array {@code E} does not qualify, nor does a subtype of {@code E}.
 * "Not nullable" rather than "non-null": the nullability pass may not have run, and in the null-marked world it
 * assumes, an unannotated parameter is non-null.
 * <p>
 * A hand-written annotation is a contract and wins: its value is written, and a computed verdict that does not
 * uphold it is a guard message. A computed {@code @ExtensionClass} upholds an authored {@code @UtilityClass}: the
 * more specific verdict stays. With {@code absent=true}, the verdict is not written.
 */
public class UtilityClassPass {
    static final String UTILITY_CLASS_FQN = "io.codelaser.maddi.annotation.type.UtilityClass";
    static final String SINGLETON_FQN = "io.codelaser.maddi.annotation.type.Singleton";
    static final String EXTENSION_CLASS_FQN = "io.codelaser.maddi.annotation.type.ExtensionClass";
    static final String CONTRACT_VIOLATION = GuardAnalyzerImpl.CONTRACT_VIOLATION;

    public enum Kind {NONE, UTILITY_CLASS, SINGLETON, EXTENSION_CLASS}

    public record Verdict(Kind kind, TypeInfo extensionOf) {
        static final Verdict NONE = new Verdict(Kind.NONE, null);
        static final Verdict UTILITY = new Verdict(Kind.UTILITY_CLASS, null);
        static final Verdict SINGLETON = new Verdict(Kind.SINGLETON, null);
    }

    /** What each candidate's instances are, collected in one walk over all the code. */
    private static final class Usage {
        int creations;               // `new T(...)` sites, the Kotlin object's own instance included
        boolean usedAsValue;         // the instance itself is passed, stored, returned, ...
        final Set<FieldInfo> holders = new HashSet<>(); // the static fields holding the instance
    }

    public Map<TypeInfo, Verdict> go(List<Info> analysisOrder) {
        List<TypeInfo> types = analysisOrder.stream().filter(i -> i instanceof TypeInfo)
                .map(i -> (TypeInfo) i).toList();
        Set<TypeInfo> extended = new HashSet<>();
        for (TypeInfo t : types) {
            if (t.parentClass() != null && t.parentClass().typeInfo() != null) extended.add(t.parentClass().typeInfo());
        }
        Map<TypeInfo, Usage> candidates = new LinkedHashMap<>();
        for (TypeInfo t : types) {
            if (extended.contains(t)) continue;
            if (kotlinObject(t) != null) {
                Usage usage = new Usage();
                usage.creations = 1;
                usage.holders.add(kotlinObject(t));
                candidates.put(t, usage);
            } else if (privateConstructorsOnly(t) || staticContainer(t)) {
                candidates.put(t, new Usage());
            }
        }
        if (candidates.isEmpty()) return Map.of();
        walk(types, candidates);
        Map<TypeInfo, Verdict> verdicts = new LinkedHashMap<>();
        candidates.forEach((t, usage) -> verdicts.put(t, verdict(t, usage)));
        return verdicts;
    }

    private static Verdict verdict(TypeInfo t, Usage usage) {
        boolean immutable = t.analysis().getOrDefault(PropertyImpl.IMMUTABLE_TYPE, ValueImpl.ImmutableImpl.MUTABLE)
                .isImmutable();
        if (usage.creations == 1) {
            boolean state = t.fields().stream().anyMatch(f -> !usage.holders.contains(f)
                                                              && !(f.isStatic() && f.isFinal()));
            if (state || usage.usedAsValue || hasSupertype(t)) return Verdict.SINGLETON;
            return immutable ? Verdict.UTILITY : Verdict.NONE;
        }
        if (usage.creations > 1 || !immutable) return Verdict.NONE;
        TypeInfo e = extensionOf(t);
        return e == null ? Verdict.UTILITY : new Verdict(Kind.EXTENSION_CLASS, e);
    }

    private static boolean hasSupertype(TypeInfo t) {
        return t.parentClass() != null && t.parentClass().typeInfo() != null
               && !t.parentClass().typeInfo().isJavaLangObject()
               || !t.interfacesImplemented().isEmpty();
    }

    // a Java class whose constructors (at least one) are all private
    private static boolean privateConstructorsOnly(TypeInfo t) {
        if (!t.typeNature().isClass() || t.isInterface() || t.typeNature().isEnum() || t.typeNature().isRecord()
            || t.isAnnotation()) {
            return false;
        }
        return !t.constructors().isEmpty() && t.constructors().stream().allMatch(c -> c.access().isPrivate());
    }

    /*
     No constructor at all, and only static members: a Kotlin file facade ({@code StringsKt}, the home of the
     top-level and extension functions), which the JVM cannot instantiate. A Java class always has one: javac's
     default constructor, which the front end keeps.
     */
    private static boolean staticContainer(TypeInfo t) {
        return t.typeNature().isClass() && !t.isInterface() && t.constructors().isEmpty()
               && t.methods().stream().allMatch(MethodInfo::isStatic)
               && t.fields().stream().allMatch(FieldInfo::isStatic);
    }

    // the K2 front end's INSTANCE field of a Kotlin `object`: static, final, of the object's own type, compiler-made
    private static FieldInfo kotlinObject(TypeInfo t) {
        for (FieldInfo f : t.fields()) {
            if ("INSTANCE".equals(f.name()) && f.isStatic() && f.isFinal() && f.type().typeInfo() == t
                && f.type().arrays() == 0 && f.initializer() instanceof EmptyExpression) {
                return f;
            }
        }
        return null;
    }

    /*
     The extension shape: the E of the first parameters, and of the parameterless methods' return values. Null when
     the type does not have the shape.
     */
    private static TypeInfo extensionOf(TypeInfo t) {
        TypeInfo e = null;
        boolean withParameters = false;
        for (MethodInfo m : t.methods()) {
            if (!m.isStatic() || m.access().isPrivate() || m.isSynthetic()) continue;
            TypeInfo here;
            Info nullable;
            if (m.parameters().isEmpty()) {
                here = erasure(m.returnType());
                nullable = m;
            } else {
                withParameters = true;
                ParameterInfo first = m.parameters().getFirst();
                if (first.isVarArgs()) return null;
                here = erasure(first.parameterizedType());
                nullable = first;
            }
            if (here == null || e != null && e != here || isNullable(nullable)) return null;
            e = here;
        }
        return withParameters ? e : null;
    }

    // a type parameter, a primitive or an array is no E
    private static TypeInfo erasure(ParameterizedType pt) {
        if (pt.arrays() > 0 || pt.typeParameter() != null || !pt.isReferenceType()) return null;
        return pt.typeInfo();
    }

    private static boolean isNullable(Info info) {
        if (NullAnnotations.explicitState(info) == NullableState.NULLABLE) return true;
        Value.Nullability n = info.analysis().getOrDefault(info instanceof MethodInfo ? PropertyImpl.NULLABILITY_METHOD
                : PropertyImpl.NULLABILITY_PARAMETER, ValueImpl.NullabilityImpl.UNSPECIFIED);
        return n.state() == NullableState.NULLABLE;
    }

    // ---- the walk: creations, holders, and the uses of the instance ----

    private static void walk(List<TypeInfo> types, Map<TypeInfo, Usage> candidates) {
        for (TypeInfo t : types) {
            for (FieldInfo f : t.fields()) {
                Expression init = f.initializer();
                if (init == null || init instanceof EmptyExpression) continue;
                if (init instanceof ConstructorCall cc && holds(f, cc, candidates)) {
                    // `static final T INSTANCE = new T()`: the creation, stored in its holder; its arguments still count
                    candidates.get(f.owner()).creations++;
                    cc.parameterExpressions().forEach(pe -> pe.visit(visitor(candidates)));
                } else {
                    init.visit(visitor(candidates));
                }
            }
            t.constructorAndMethodStream().filter(m -> m.methodBody() != null)
                    .forEach(m -> m.methodBody().visit(visitor(candidates)));
        }
    }

    // f is a static field of the candidate whose instance cc creates
    private static boolean holds(FieldInfo f, ConstructorCall cc, Map<TypeInfo, Usage> candidates) {
        TypeInfo created = created(cc);
        if (created == null || f.owner() != created || !f.isStatic() || f.type().typeInfo() != created) return false;
        Usage usage = candidates.get(created);
        if (usage == null) return false;
        usage.holders.add(f);
        return true;
    }

    private static TypeInfo created(ConstructorCall cc) {
        if (cc.anonymousClass() != null) {
            ParameterizedType parent = cc.anonymousClass().parentClass();
            return parent == null ? null : parent.typeInfo();
        }
        return cc.constructor() == null ? null : cc.constructor().typeInfo();
    }

    private static Predicate<Element> visitor(Map<TypeInfo, Usage> candidates) {
        // the expressions that only use the instance: a method call's object, a field read's scope, a holder written
        Set<Expression> notAValue = Collections.newSetFromMap(new IdentityHashMap<>());
        return e -> {
            switch (e) {
                case Assignment a when a.value() instanceof ConstructorCall cc
                                       && a.variableTarget() instanceof FieldReference fr
                                       && holds(fr.fieldInfo(), cc, candidates) -> {
                    candidates.get(fr.fieldInfo().owner()).creations++;
                    notAValue.add(a.target());
                    notAValue.add(cc);
                }
                case Assignment a when a.variableTarget() instanceof FieldReference fr
                                       && isHolder(fr.fieldInfo(), candidates) -> notAValue.add(a.target());
                case MethodCall mc -> {
                    if (mc.object() != null) notAValue.add(mc.object());
                }
                case ConstructorCall cc -> {
                    TypeInfo created = created(cc);
                    Usage usage = created == null ? null : candidates.get(created);
                    if (usage != null && !notAValue.contains(cc)) {
                        // created and not stored in a holder: used as a value at once (`return new T()`)
                        usage.creations++;
                        usage.usedAsValue = true;
                    }
                }
                case VariableExpression ve -> {
                    if (ve.variable() instanceof FieldReference fr && fr.scope() != null) notAValue.add(fr.scope());
                    if (notAValue.contains(ve)) return true;
                    TypeInfo of = switch (ve.variable()) {
                        case FieldReference fr when isHolder(fr.fieldInfo(), candidates) -> fr.fieldInfo().owner();
                        case This th -> th.typeInfo();
                        default -> null;
                    };
                    Usage usage = of == null ? null : candidates.get(of);
                    if (usage != null) usage.usedAsValue = true;
                }
                default -> {
                }
            }
            return true;
        };
    }

    private static boolean isHolder(FieldInfo f, Map<TypeInfo, Usage> candidates) {
        Usage usage = candidates.get(f.owner());
        return usage != null && f.isStatic() && f.type().typeInfo() == f.owner() && f.type().arrays() == 0;
    }

    // ---- writing, with the authored annotations as contracts ----

    /** Writes the verdicts; returns the guard messages for the authored annotations they do not uphold. */
    public static List<Message> write(Map<TypeInfo, Verdict> verdicts, List<Info> analysisOrder) {
        List<Message> messages = new ArrayList<>();
        for (Info info : analysisOrder) {
            if (!(info instanceof TypeInfo t)) continue;
            Verdict computed = verdicts.getOrDefault(t, Verdict.NONE);
            Verdict written = computed;
            for (AnnotationExpression ae : t.annotations()) {
                String fqn = ae.typeInfo().fullyQualifiedName();
                Kind kind = switch (fqn) {
                    case UTILITY_CLASS_FQN -> Kind.UTILITY_CLASS;
                    case SINGLETON_FQN -> Kind.SINGLETON;
                    case EXTENSION_CLASS_FQN -> Kind.EXTENSION_CLASS;
                    default -> null;
                };
                if (kind == null) continue;
                boolean claimed = upholds(computed, kind, kind == Kind.EXTENSION_CLASS ? ae.extractTypeInfo("of") : null);
                if (ae.extractBoolean("absent")) {
                    if (claimed) {
                        messages.add(violation(t, "type " + t.fullyQualifiedName() + " is " + describe(computed)
                                                  + ", violating its contract @" + ae.typeInfo().simpleName()
                                                  + "(absent=true)"));
                        written = Verdict.NONE;
                    }
                } else if (!claimed) {
                    messages.add(violation(t, "type " + t.fullyQualifiedName() + " is not @"
                                              + ae.typeInfo().simpleName() + ", violating its contract; computed: "
                                              + describe(computed)));
                    written = new Verdict(kind, kind == Kind.EXTENSION_CLASS ? ae.extractTypeInfo("of") : null);
                }
            }
            switch (written.kind()) {
                case UTILITY_CLASS -> t.analysis().setAllowControlledOverwrite(PropertyImpl.UTILITY_CLASS,
                        ValueImpl.BoolImpl.TRUE);
                case SINGLETON -> t.analysis().setAllowControlledOverwrite(PropertyImpl.SINGLETON,
                        ValueImpl.BoolImpl.TRUE);
                case EXTENSION_CLASS -> {
                    t.analysis().setAllowControlledOverwrite(PropertyImpl.UTILITY_CLASS, ValueImpl.BoolImpl.TRUE);
                    if (written.extensionOf() != null) {
                        t.analysis().setAllowControlledOverwrite(PropertyImpl.EXTENSION_CLASS,
                                new ValueImpl.SetOfTypeInfoImpl(Set.of(written.extensionOf())));
                    }
                }
                case NONE -> {
                }
            }
        }
        return messages;
    }

    // an extension class is a utility class
    private static boolean upholds(Verdict computed, Kind claimed, TypeInfo of) {
        return switch (claimed) {
            case UTILITY_CLASS -> computed.kind() == Kind.UTILITY_CLASS || computed.kind() == Kind.EXTENSION_CLASS;
            case EXTENSION_CLASS -> computed.kind() == Kind.EXTENSION_CLASS
                                    && (of == null || of == computed.extensionOf());
            case SINGLETON -> computed.kind() == Kind.SINGLETON;
            case NONE -> computed.kind() == Kind.NONE;
        };
    }

    private static String describe(Verdict v) {
        return switch (v.kind()) {
            case NONE -> "neither a utility class nor a singleton";
            case UTILITY_CLASS -> "@UtilityClass";
            case SINGLETON -> "@Singleton";
            case EXTENSION_CLASS -> "@ExtensionClass(of=" + v.extensionOf().simpleName() + ".class)";
        };
    }

    private static Message violation(TypeInfo t, String text) {
        return MessageImpl.error(t, CONTRACT_VIOLATION, text,
                MessageImpl.cause(t, "the hand-written annotation on " + t.simpleName()));
    }
}
