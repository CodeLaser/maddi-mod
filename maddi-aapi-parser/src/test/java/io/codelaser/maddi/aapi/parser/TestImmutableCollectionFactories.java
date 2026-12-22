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

package io.codelaser.maddi.aapi.parser;

import static io.codelaser.maddi.cst.impl.analysis.PropertyImpl.IMMUTABLE_METHOD;
import static io.codelaser.maddi.cst.impl.analysis.ValueImpl.ImmutableImpl.IMMUTABLE;
import static io.codelaser.maddi.cst.impl.analysis.ValueImpl.ImmutableImpl.IMMUTABLE_HC;
import static io.codelaser.maddi.cst.impl.analysis.ValueImpl.ImmutableImpl.MUTABLE;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.*;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.info.TypeInfo;

/**
 * The factories of {@code java.util.Collections} return immutable objects, as {@code List.of} does (maddi#271): the
 * empty ones {@code @ImmutableContainer}, those holding the caller's elements with hidden content. Each is checked
 * against the JDK too: no mutator changes the result.
 */
public class TestImmutableCollectionFactories extends CommonTest {

    private static final Map<String, Object> EMPTY = Map.of(
            "emptySet", Collections.emptySet(),
            "emptyList", Collections.emptyList(),
            "emptyMap", Collections.emptyMap(),
            "emptySortedSet", Collections.emptySortedSet(),
            "emptyNavigableSet", Collections.emptyNavigableSet(),
            "emptySortedMap", Collections.emptySortedMap(),
            "emptyNavigableMap", Collections.emptyNavigableMap());

    private static final Map<String, Object> WITH_ELEMENTS = Map.of(
            "singleton", Collections.singleton("a"),
            "singletonList", Collections.singletonList("a"),
            "singletonMap", Collections.singletonMap("a", "a"),
            "nCopies", Collections.nCopies(3, "a"));

    @DisplayName("the hints: immutable, with hidden content when there are elements")
    @Test
    public void hints() {
        TypeInfo collections = compiledTypesManager().typeIfLoaded(Collections.class);
        for (String name : EMPTY.keySet()) assertEquals(IMMUTABLE, immutable(collections, name), name);
        for (String name : WITH_ELEMENTS.keySet()) assertEquals(IMMUTABLE_HC, immutable(collections, name), name);
        // next() modifies an iterator; an unmodifiable view follows the collection behind it
        for (String name : List.of("emptyIterator", "emptyListIterator", "emptyEnumeration", "unmodifiableList")) {
            assertEquals(MUTABLE, immutable(collections, name), name);
        }
    }

    private static Value.Immutable immutable(TypeInfo collections, String name) {
        return collections.methods().stream().filter(m -> name.equals(m.name())).findFirst().orElseThrow()
                .analysis().getOrDefault(IMMUTABLE_METHOD, MUTABLE);
    }

    @DisplayName("the JDK: no mutator changes the result")
    @Test
    public void jdk() {
        EMPTY.forEach(TestImmutableCollectionFactories::unchanged);
        WITH_ELEMENTS.forEach(TestImmutableCollectionFactories::unchanged);
    }

    @SuppressWarnings("unchecked")
    private static void unchanged(String name, Object object) {
        String before = object.toString();
        List<Runnable> mutators = new ArrayList<>();
        if (object instanceof Collection<?> c) {
            Collection<Object> collection = (Collection<Object>) c;
            mutators.addAll(List.of(() -> collection.add("b"), () -> collection.remove("a"), collection::clear,
                    () -> collection.removeIf(_ -> true)));
            if (collection instanceof List<Object> list && !list.isEmpty()) {
                mutators.addAll(List.of(() -> list.set(0, "b"), () -> list.replaceAll(_ -> "b")));
            }
        } else {
            Map<Object, Object> map = (Map<Object, Object>) object;
            mutators.addAll(List.of(() -> map.put("b", "b"), () -> map.remove("a"), map::clear,
                    () -> map.replaceAll((_, _) -> "b"), () -> map.keySet().clear()));
            if (!map.isEmpty()) mutators.add(() -> map.entrySet().iterator().next().setValue("b"));
        }
        for (Runnable mutator : mutators) {
            try {
                mutator.run();
            } catch (UnsupportedOperationException _) {
                // as expected; on an empty collection, some do nothing instead
            }
            assertEquals(before, object.toString(), name);
        }
    }
}
