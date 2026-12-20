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

package io.codelaser.maddi.modification.common.util;

import java.util.Set;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;

/**
 * Can a call be dropped when its result is not used? Only when it has no effect at all: it modifies neither its
 * receiver (a method) nor its arguments, no other type's static state ({@code STATIC_SIDE_EFFECTS_METHOD}), and has no
 * effect outside the heap ({@code EXTERNAL_EFFECTS_METHOD}: {@code File.delete()}, {@code Class.forName}). A method
 * that is merely non-modifying is not enough (CodeLaser/deduplication#13). Undecided counts as an effect.
 */
public final class EffectFree {
    private EffectFree() {
    }

    /** The kinds of effect outside the heap {@code methodInfo} has; empty when none, or not known. */
    public static Set<String> externalEffects(MethodInfo methodInfo) {
        return methodInfo.analysis().getOrDefault(PropertyImpl.EXTERNAL_EFFECTS_METHOD,
                ValueImpl.SetOfStringsImpl.EMPTY_SET).set();
    }

    /** May a call of {@code methodInfo} (or of a constructor, {@code new X(..)}) whose result is unused be removed? */
    public static boolean removableIfResultUnused(MethodInfo methodInfo) {
        if (!methodInfo.isConstructor()) {
            ValueImpl.BoolImpl nonModifying = methodInfo.analysis().getOrNull(PropertyImpl.NON_MODIFYING_METHOD,
                    ValueImpl.BoolImpl.class);
            if (nonModifying == null || !nonModifying.isTrue()) return false;
        }
        for (ParameterInfo pi : methodInfo.parameters()) {
            ValueImpl.BoolImpl unmodified = pi.analysis().getOrNull(PropertyImpl.UNMODIFIED_PARAMETER,
                    ValueImpl.BoolImpl.class);
            if (unmodified == null || !unmodified.isTrue()) return false;
        }
        if (methodInfo.analysis().getOrDefault(PropertyImpl.STATIC_SIDE_EFFECTS_METHOD, ValueImpl.BoolImpl.FALSE)
                .isTrue()) {
            return false;
        }
        return externalEffects(methodInfo).isEmpty();
    }
}
