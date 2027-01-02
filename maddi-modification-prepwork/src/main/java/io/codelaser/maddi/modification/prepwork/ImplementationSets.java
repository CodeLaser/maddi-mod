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
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.codelaser.maddi.cst.api.analysis.Property;
import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.info.InfoOrder;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;

/**
 * The sets of implementing methods that a prep fills ({@code IMPLEMENTATIONS}, {@code EXTERNAL_IMPLEMENTATIONS},
 * {@code METHOD_REFERENCE_IMPLEMENTATIONS}). Each lives on the overridden method, and every implementing type adds to
 * it; in a parallel prep, from several threads at once.
 * <ul>
 * <li>An addition locks the set, a plain {@code HashSet}: two at the same time could lose an implementation.</li>
 * <li>Once every type is prepped, {@link #order} gives the sets an order that does not depend on the threads. Methods
 * that share a hash bucket are iterated in the order they were added, and a reader that stops at the first modifying
 * implementation ({@link Util#implementationModifies}) reads, and records for the link cache, what comes before it:
 * the number of times a method was computed varied between identical runs (CodeLaser/maddi-mod#293).</li>
 * </ul>
 */
final class ImplementationSets {
    private final Set<Value.SetOfMethodInfo> filled =
            Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));

    void add(MethodInfo overridden, Property property, MethodInfo implementation) {
        Value.SetOfMethodInfo set = overridden.analysis().getOrCreate(property, ValueImpl.SetOfMethodInfoImpl::new);
        synchronized (set) {
            set.add(implementation);
        }
        filled.add(set);
    }

    private final Map<MethodInfo, Set<Property>> removedFrom = Collections.synchronizedMap(new IdentityHashMap<>());

    /**
     * Before a prep, from several threads too: the implementation, of a type that was replaced or removed, leaves the set. A prep
     * adds the methods of every type again, so what is still there comes back.
     */
    void remove(MethodInfo overridden, Property property, MethodInfo implementation) {
        if (!overridden.analysis().haveAnalyzedValueFor(property)) return;
        Value.SetOfMethodInfo set = overridden.analysis().getOrDefault(property, ValueImpl.SetOfMethodInfoImpl.EMPTY);
        synchronized (set) {
            if (set.isEmpty() || !set.remove(implementation)) return;
        }
        synchronized (removedFrom) {
            removedFrom.computeIfAbsent(overridden, _ -> new HashSet<>()).add(property);
        }
    }

    /** After the prep: a set that lost its last method is no value at all, as when there never was one. */
    void dropEmptied() {
        removedFrom.forEach((overridden, properties) -> overridden.analysis().removeIf(p -> properties.contains(p)
                && overridden.analysis().getOrDefault(p, ValueImpl.SetOfMethodInfoImpl.EMPTY).isEmpty()));
        removedFrom.clear();
    }

    /** After the parallel part of a prep, on one thread. {@code add} moves a present method to the end of its bucket. */
    void order() {
        for (Value.SetOfMethodInfo set : filled) {
            List<MethodInfo> methods = new ArrayList<>();
            set.methodInfoSet().forEach(methods::add);
            if (methods.size() > 1) {
                methods.sort(InfoOrder.INSTANCE);
                methods.forEach(set::add);
            }
        }
        filled.clear();
    }
}
