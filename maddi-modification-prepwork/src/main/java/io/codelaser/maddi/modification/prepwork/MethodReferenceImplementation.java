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

import java.util.function.BiConsumer;

import io.codelaser.maddi.cst.api.expression.ConstructorCall;
import io.codelaser.maddi.cst.api.expression.MethodReference;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.statement.LocalTypeDeclaration;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.element.Element;
import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;

/**
 * CodeLaser/maddi-mod#282: a method reference that implements a source functional interface's single abstract method.
 * Its target is recorded in {@link PropertyImpl#METHOD_REFERENCE_IMPLEMENTATIONS} of that method, and the readers that
 * fold over implementations map the abstract method's parameters onto the target's:
 * <ul>
 *     <li>{@link Kind#STATIC} {@code X::m} and {@link Kind#CONSTRUCTOR} {@code T::new}: parameter i is the target's
 *     parameter i; the functional object holds nothing, so it is not modified by the call;</li>
 *     <li>{@link Kind#BOUND} {@code expr::m}, {@code this::m}: parameter i is the target's parameter i, and the
 *     functional object holds the receiver: the target modifying its receiver modifies the functional object;</li>
 *     <li>{@link Kind#UNBOUND} {@code T::m}: parameter 0 is the target's receiver, parameter i the target's parameter
 *     i - 1; the functional object holds nothing.</li>
 * </ul>
 */
public final class MethodReferenceImplementation {
    private MethodReferenceImplementation() {
    }

    public enum Kind {STATIC, BOUND, UNBOUND, CONSTRUCTOR}

    /** Index meaning "the target's receiver" in {@link #targetIndex}. */
    public static final int RECEIVER = -1;

    private static final boolean NO_METHOD_REFERENCE_IMPLEMENTATION =
            System.getenv("NOMETHODREFERENCEIMPLEMENTATION") != null;

    /** The kind of reference from {@code target} to {@code sam}, or null when the parameters do not align. */
    public static Kind kind(MethodInfo sam, MethodInfo target) {
        int s = sam.parameters().size();
        int t = target.parameters().size();
        if (target.isConstructor()) return t == s ? Kind.CONSTRUCTOR : null;
        if (target.isStatic()) return t == s ? Kind.STATIC : null;
        if (t == s) return Kind.BOUND;
        if (t == s - 1) return Kind.UNBOUND;
        return null; // varargs, or a shape this does not model
    }

    /** The index of the target's parameter that the abstract method's parameter {@code samIndex} is, or RECEIVER. */
    public static int targetIndex(Kind kind, int samIndex) {
        return kind == Kind.UNBOUND ? samIndex - 1 : samIndex;
    }

    public static Iterable<MethodInfo> of(MethodInfo sam) {
        return sam.analysis().getOrDefault(PropertyImpl.METHOD_REFERENCE_IMPLEMENTATIONS,
                ValueImpl.SetOfMethodInfoImpl.EMPTY).methodInfoSet();
    }

    public static boolean any(MethodInfo sam) {
        return of(sam).iterator().hasNext();
    }

    /**
     * Records the method references in the code of {@code typeInfo}: its constructors' and methods' bodies and its
     * field initializers, lambdas included. Prep repeats it on every run, for kept types too, as it does
     * {@code IMPLEMENTATIONS}. A reference in test sources does not count for an interface of the main sources
     * (conservative: as before, it is no implementation there). Gate NOMETHODREFERENCEIMPLEMENTATION.
     */
    static void register(TypeInfo typeInfo, ImplementationSets sets) {
        forEach(typeInfo, (sam, target) -> sets.add(sam, PropertyImpl.METHOD_REFERENCE_IMPLEMENTATIONS, target));
    }

    /** Undoes {@link #register}, for a type that was replaced or removed. */
    static void unregister(TypeInfo typeInfo, ImplementationSets sets) {
        forEach(typeInfo, (sam, target) -> sets.remove(sam, PropertyImpl.METHOD_REFERENCE_IMPLEMENTATIONS, target));
    }

    private static void forEach(TypeInfo typeInfo, BiConsumer<MethodInfo, MethodInfo> sets) {
        if (NO_METHOD_REFERENCE_IMPLEMENTATION) return;
        boolean inTest = inTestSources(typeInfo);
        typeInfo.recursiveSubTypeStream().forEach(type -> registerOwn(type, inTest, sets));
    }

    // a type's own code; visit descends into lambdas, not into anonymous classes or local types, so those recurse
    private static void registerOwn(TypeInfo type, boolean inTest, BiConsumer<MethodInfo, MethodInfo> sets) {
        type.constructorAndMethodStream().forEach(mi -> {
            if (mi.methodBody() != null) register(mi.methodBody(), inTest, sets);
        });
        for (FieldInfo fi : type.fields()) {
            if (fi.initializer() != null) register(fi.initializer(), inTest, sets);
        }
    }

    private static void register(Element root, boolean inTest, BiConsumer<MethodInfo, MethodInfo> sets) {
        root.visit(e -> {
            if (e instanceof MethodReference mr) register(mr, inTest, sets);
            if (e instanceof ConstructorCall cc && cc.anonymousClass() != null) {
                cc.anonymousClass().recursiveSubTypeStream().forEach(t -> registerOwn(t, inTest, sets));
            }
            if (e instanceof LocalTypeDeclaration ltd) {
                ltd.typeInfo().recursiveSubTypeStream().forEach(t -> registerOwn(t, inTest, sets));
            }
            return true;
        });
    }

    private static void register(MethodReference mr, boolean inTest, BiConsumer<MethodInfo, MethodInfo> sets) {
        MethodInfo target = mr.methodInfo();
        TypeInfo functional = mr.parameterizedType().typeInfo();
        if (target == null || functional == null) return;
        MethodInfo sam = functional.singleAbstractMethod();
        if (sam == null || sam.typeInfo().compilationUnit().externalLibrary()) return;
        if (inTest && !inTestSources(sam.typeInfo())) return;
        if (kind(sam, target) == null) return;
        sets.accept(sam, target);
    }

    private static boolean inTestSources(TypeInfo typeInfo) {
        var sourceSet = typeInfo.primaryType().compilationUnit().sourceSet();
        return sourceSet != null && sourceSet.test();
    }
}
