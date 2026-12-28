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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.codelaser.maddi.cst.api.analysis.Property;
import io.codelaser.maddi.cst.api.analysis.PropertyValueMap;
import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.DependencyGraph;

/**
 * The finishing step of a run cut short by a cap (docs/design/pessimistic-finish.md): the verdicts of the elements
 * that had not settled go to their weak end, and so does every verdict still undecided. A coarser analysis may give
 * weaker verdicts, never a wrong unmodified. Gate {@code NOPESSIMISTICFINISH}.
 */
final class PessimisticFinish {
    private static final Logger LOGGER = LoggerFactory.getLogger(PessimisticFinish.class);
    static final boolean DISABLED = System.getenv("NOPESSIMISTICFINISH") != null;

    private static final Value FALSE = ValueImpl.BoolImpl.FALSE;
    private static final Value DEPENDENT = ValueImpl.IndependentImpl.DEPENDENT;
    private static final Value MUTABLE = ValueImpl.ImmutableImpl.MUTABLE;
    private static final Set<String> EVENTUAL_KEYS = Set.of(
            PropertyImpl.EVENTUAL_METHOD.key(),
            PropertyImpl.EVENTUALLY_NON_MODIFYING_METHOD.key(),
            PropertyImpl.EVENTUALLY_UNMODIFIED_PARAMETER.key(),
            PropertyImpl.EVENTUALLY_IMMUTABLE_TYPE.key());

    private PessimisticFinish() {
    }

    record Result(int unsettled, int weakened, int undecided) {
    }

    /**
     * @param all        every element is unsettled (a cut pass that ran without a worklist)
     * @param seeds      the elements that had not settled at a cut
     * @param contracted a declared contract decides this element's value: not the analyzer's to weaken
     */
    static Result go(List<Info> analysisOrder, DependencyGraph dependencyGraph, boolean all, Set<Info> seeds,
                     Predicate<Info> contracted) {
        Set<Info> unsettled = all ? new HashSet<>(analysisOrder) : close(analysisOrder, dependencyGraph, seeds);
        int[] weakened = {0};
        for (Info info : unsettled) {
            forEachMember(info, member -> {
                if (!contracted.test(member)) weakened[0] += weaken(member);
            });
        }
        int[] undecided = {0};
        for (Info info : analysisOrder) {
            forEachMember(info, member -> {
                if (!contracted.test(member)) undecided[0] += decideUndecided(member);
            });
        }
        Result result = new Result(unsettled.size(), weakened[0], undecided[0]);
        LOGGER.info("Pessimistic finish: {} unsettled element(s) of {}, {} value(s) weakened, {} undecided value(s) "
                    + "decided weak", result.unsettled(), analysisOrder.size(), result.weakened(), result.undecided());
        return result;
    }

    /*
     The readers of what did not settle, transitively: the sources of the dependency graph's edges into an element
     (who calls or reads it), the methods an unsettled method overrides (their verdict is the union over their
     implementations), and the type owning an element with that type's fields (they read its methods).
     */
    private static Set<Info> close(List<Info> analysisOrder, DependencyGraph dependencyGraph, Set<Info> seeds) {
        Map<Info, Set<Info>> readers = new HashMap<>();
        if (dependencyGraph != null) {
            dependencyGraph.forEachEdge((from, to) ->
                    readers.computeIfAbsent(to, _ -> new HashSet<>()).add(from));
        }
        Set<Info> result = new HashSet<>();
        Deque<Info> todo = new ArrayDeque<>(seeds);
        while (!todo.isEmpty()) {
            Info info = todo.removeFirst();
            if (info == null || !result.add(info)) continue;
            todo.addAll(readers.getOrDefault(info, Set.of()));
            if (info instanceof MethodInfo mi) {
                todo.addAll(mi.overrides());
            }
            if (info instanceof ParameterInfo pi) {
                todo.add(pi.methodInfo());
            }
            TypeInfo owner = info instanceof TypeInfo ti ? ti : ownerOf(info);
            if (owner != null) {
                todo.add(owner);
                todo.addAll(owner.fields());
            }
            // a field's readers are its owner's methods: their summaries read its verdict, not a graph edge
            if (info instanceof FieldInfo fi && fi.owner() != null) {
                fi.owner().constructorAndMethodStream().forEach(todo::add);
            }
        }
        return result;
    }

    private static TypeInfo ownerOf(Info info) {
        try {
            return info.typeInfo();
        } catch (UnsupportedOperationException e) {
            return null; // a module descriptor
        }
    }

    private static void forEachMember(Info info, java.util.function.Consumer<Info> consumer) {
        consumer.accept(info);
        if (info instanceof MethodInfo mi) {
            mi.parameters().forEach(consumer);
        } else if (info instanceof TypeInfo ti) {
            ti.fields().forEach(consumer);
        }
    }

    private static int weaken(Info info) {
        PropertyValueMap map = info.analysis();
        int n = 0;
        switch (info) {
            case MethodInfo _ -> {
                n += force(map, PropertyImpl.NON_MODIFYING_METHOD, FALSE);
                n += force(map, PropertyImpl.STRUCTURALLY_NON_MODIFYING_METHOD, FALSE);
                n += force(map, PropertyImpl.INDEPENDENT_METHOD, DEPENDENT);
                n += force(map, PropertyImpl.IMMUTABLE_METHOD, MUTABLE);
                n += removeEventual(map);
            }
            case ParameterInfo _ -> {
                n += force(map, PropertyImpl.UNMODIFIED_PARAMETER, FALSE);
                n += force(map, PropertyImpl.STRUCTURALLY_UNMODIFIED_PARAMETER, FALSE);
                n += force(map, PropertyImpl.INDEPENDENT_PARAMETER, DEPENDENT);
                n += force(map, PropertyImpl.IMMUTABLE_PARAMETER, MUTABLE);
                n += removeEventual(map);
            }
            case FieldInfo _ -> {
                n += force(map, PropertyImpl.UNMODIFIED_FIELD, FALSE);
                n += force(map, PropertyImpl.STRUCTURALLY_UNMODIFIED_FIELD, FALSE);
                n += force(map, PropertyImpl.INDEPENDENT_FIELD, DEPENDENT);
                n += force(map, PropertyImpl.IMMUTABLE_FIELD, MUTABLE);
            }
            case TypeInfo _ -> {
                n += force(map, PropertyImpl.IMMUTABLE_TYPE, MUTABLE);
                n += force(map, PropertyImpl.INDEPENDENT_TYPE, DEPENDENT);
                n += removeEventual(map);
            }
            default -> {
            }
        }
        return n;
    }

    private static int decideUndecided(Info info) {
        PropertyValueMap map = info.analysis();
        return switch (info) {
            case MethodInfo _ -> ifAbsent(map, PropertyImpl.NON_MODIFYING_METHOD, FALSE)
                                 + ifAbsent(map, PropertyImpl.INDEPENDENT_METHOD, DEPENDENT);
            case ParameterInfo _ -> ifAbsent(map, PropertyImpl.UNMODIFIED_PARAMETER, FALSE)
                                    + ifAbsent(map, PropertyImpl.INDEPENDENT_PARAMETER, DEPENDENT);
            case FieldInfo _ -> ifAbsent(map, PropertyImpl.UNMODIFIED_FIELD, FALSE)
                                + ifAbsent(map, PropertyImpl.INDEPENDENT_FIELD, DEPENDENT);
            case TypeInfo _ -> ifAbsent(map, PropertyImpl.IMMUTABLE_TYPE, MUTABLE)
                               + ifAbsent(map, PropertyImpl.INDEPENDENT_TYPE, DEPENDENT);
            default -> 0;
        };
    }

    // remove, then set: past the controlled overwrite (which only strengthens) and the MODREACH freeze
    private static int force(PropertyValueMap map, Property property, Value weak) {
        Value now = map.getOrNull(property, Value.class);
        if (weak.equals(now)) return 0;
        map.removeIf(p -> p.key().equals(property.key()));
        map.set(property, weak);
        return 1;
    }

    private static int ifAbsent(PropertyValueMap map, Property property, Value weak) {
        if (map.getOrNull(property, Value.class) != null) return 0;
        map.set(property, weak);
        return 1;
    }

    private static int removeEventual(PropertyValueMap map) {
        int[] n = {0};
        map.removeIf(p -> {
            boolean remove = EVENTUAL_KEYS.contains(p.key());
            if (remove) n[0]++;
            return remove;
        });
        return n[0];
    }
}
