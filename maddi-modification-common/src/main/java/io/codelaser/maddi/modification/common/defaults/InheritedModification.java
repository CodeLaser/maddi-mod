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
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;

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
 */
public final class InheritedModification {

    /** On a type: the inherited methods that modify a receiver of this type (or below). Written in the results. */
    public static final Property INHERITED_MODIFYING = new PropertyImpl("inheritedModifying",
            ValueImpl.SetOfMethodInfoImpl.EMPTY);

    /** On a method: some type below its own lists it in {@link #INHERITED_MODIFYING}. Set by the loader only. */
    public static final Property HINTED_BELOW = new PropertyImpl("inheritedModifyingBelow");

    private InheritedModification() {
    }

    /** Mark the methods {@code typeInfo} lists, after its results were loaded. */
    public static void markListedMethods(TypeInfo typeInfo) {
        Value.SetOfMethodInfo set = typeInfo.analysis().getOrNull(INHERITED_MODIFYING,
                ValueImpl.SetOfMethodInfoImpl.class);
        if (set == null) return;
        for (MethodInfo methodInfo : set.methodInfoSet()) {
            if (!methodInfo.analysis().haveAnalyzedValueFor(HINTED_BELOW)) {
                methodInfo.analysis().set(HINTED_BELOW, ValueImpl.BoolImpl.TRUE);
            }
        }
    }

    /**
     * Does a call of {@code callee} on a receiver of static type {@code receiverType} modify the receiver, by a hint
     * on the receiver's type or one of its supertypes below the callee's own type?
     */
    public static boolean modifiesReceiver(MethodInfo callee, ParameterizedType receiverType) {
        if (callee == null || receiverType == null
            || !callee.analysis().getOrDefault(HINTED_BELOW, ValueImpl.BoolImpl.FALSE).isTrue()) {
            return false;
        }
        TypeInfo receiver = receiverType.bestTypeInfo();
        if (receiver == null || receiver == callee.typeInfo()) return false;
        if (lists(receiver, callee)) return true;
        for (TypeInfo superType : receiver.superTypesExcludingJavaLangObject()) {
            if (superType != callee.typeInfo() && lists(superType, callee)) return true;
        }
        return false;
    }

    private static boolean lists(TypeInfo typeInfo, MethodInfo callee) {
        Value.SetOfMethodInfo set = typeInfo.analysis().getOrNull(INHERITED_MODIFYING,
                ValueImpl.SetOfMethodInfoImpl.class);
        if (set == null) return false;
        for (MethodInfo mi : set.methodInfoSet()) {
            if (mi == callee) return true;
        }
        return false;
    }
}
