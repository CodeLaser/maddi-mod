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
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import io.codelaser.maddi.cst.api.analysis.Property;
import io.codelaser.maddi.cst.api.analysis.PropertyValueMap;
import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.ConsumptionEdgeRecorder;

/**
 * docs/design/pessimistic-finish.md, "Which elements are settled": the clock behind the pessimistic finish. Per
 * element, when its last analysis started, and when its analysis map last changed: by its own analysis
 * ({@link #end}), or by anyone else (seen at the next {@link #baseline}). With the consumption edges
 * ({@link ConsumptionEdgeRecorder}: every element whose analysis map an element's analysis touched), an element is
 * stale when something it touched changed after its analysis started, or its own map was changed by someone else
 * since; the unsettled set is the stale elements closed over their consumers.
 * <p>
 * One run at a time per JVM, as the recorder: {@link #ACTIVE} is static, so the analyzers it hooks need no wiring.
 */
final class SettledTracker {
    static volatile SettledTracker ACTIVE;

    private final AtomicLong clock = new AtomicLong();
    private final Map<Info, Long> started = new ConcurrentHashMap<>();
    private final Map<Info, Long> changedOwn = new ConcurrentHashMap<>();
    private final Map<Info, Long> changedByOthers = new ConcurrentHashMap<>();
    private final Map<Info, Map<Property, Value>> snapshot = new ConcurrentHashMap<>();
    private final boolean armedRecorder;
    // filled by unsettled(): per element what it consumed (recorded, plus the enclosing-method bond), and the reverse
    Map<Info, Set<Info>> inputs = Map.of();
    Map<Info, Set<Info>> consumers = Map.of();

    SettledTracker() {
        armedRecorder = !ConsumptionEdgeRecorder.ENABLED;
        if (armedRecorder) {
            ConsumptionEdgeRecorder.reset();
            ConsumptionEdgeRecorder.ENABLED = true;
        }
    }

    void close() {
        if (armedRecorder) {
            ConsumptionEdgeRecorder.ENABLED = false;
            ConsumptionEdgeRecorder.reset();
        }
    }

    static Info normalize(Info info) {
        return info instanceof ParameterInfo pi ? pi.methodInfo() : info;
    }

    // the element and the infos whose maps count as its own: a method's parameters
    private static void own(Info info, java.util.function.Consumer<Info> consumer) {
        consumer.accept(info);
        if (info instanceof MethodInfo mi) mi.parameters().forEach(consumer);
    }

    static void begin(Info info) {
        SettledTracker t = ACTIVE;
        if (t == null || info == null) return;
        ConsumptionEdgeRecorder.setCurrent(info);
        t.started.put(normalize(info), t.clock.incrementAndGet());
    }

    static void end(Info info) {
        SettledTracker t = ACTIVE;
        if (t == null || info == null) return;
        ConsumptionEdgeRecorder.clearCurrent();
        long now = t.clock.incrementAndGet();
        Info element = normalize(info);
        own(element, i -> {
            if (t.update(i)) t.changedOwn.put(element, now);
        });
    }

    /** Between passes and at the finish: what changed outside an element's own analysis. */
    void baseline(Collection<Info> elements) {
        long now = clock.incrementAndGet();
        for (Info e : elements) {
            own(e, i -> {
                if (update(i)) changedByOthers.put(normalize(i), now);
            });
        }
    }

    private boolean update(Info info) {
        Map<Property, Value> now = state(info.analysis());
        Map<Property, Value> before = snapshot.put(info, now);
        return before == null ? !now.isEmpty() : !before.equals(now);
    }

    private static Map<Property, Value> state(PropertyValueMap map) {
        return map.propertyValueStream().collect(Collectors.toMap(PropertyValueMap.PropertyValue::property,
                PropertyValueMap.PropertyValue::value, (a, b) -> b, HashMap::new));
    }

    private long lastChange(Info element) {
        return Math.max(changedOwn.getOrDefault(element, 0L), changedByOthers.getOrDefault(element, 0L));
    }

    /**
     * @return the elements that are not provably final: never analyzed, or stale, and everything that consumes
     * them, transitively
     */
    Set<Info> unsettled(List<Info> analysisOrder, Map<Info, Set<Info>> consumed) {
        Map<Info, Set<Info>> inputs = new HashMap<>();
        this.inputs = inputs;
        consumed.forEach((k, v) -> inputs.computeIfAbsent(normalize(k), _ -> new HashSet<>()).addAll(v));
        // what the recorder cannot see: statement-level maps of a local or anonymous type's enclosing method
        Set<Info> order = new HashSet<>(analysisOrder);
        for (Info e : analysisOrder) {
            TypeInfo owner = e instanceof TypeInfo ti ? ti : ownerOf(e);
            MethodInfo enclosing = owner == null ? null : owner.nearestEnclosingMethod();
            if (enclosing != null && order.contains(enclosing)) {
                inputs.computeIfAbsent(e, _ -> new HashSet<>()).add(enclosing);
                inputs.computeIfAbsent(enclosing, _ -> new HashSet<>()).add(e);
            }
        }
        Map<Info, Set<Info>> consumers = new HashMap<>();
        this.consumers = consumers;
        inputs.forEach((k, v) -> v.forEach(i -> consumers.computeIfAbsent(normalize(i), _ -> new HashSet<>()).add(k)));
        Set<Info> stale = new HashSet<>();
        for (Info e : analysisOrder) {
            Long s = started.get(e);
            if (s == null || changedByOthers.getOrDefault(e, 0L) > s) {
                stale.add(e);
                continue;
            }
            for (Info i : inputs.getOrDefault(e, Set.of())) {
                Info n = normalize(i);
                if (n != e && lastChange(n) > s) {
                    stale.add(e);
                    break;
                }
            }
        }
        return closeOverConsumers(stale, consumers, order);
    }

    // DIAGNOSTIC (PFEXPLAIN): the clock's view of one element
    String explain(Info e) {
        Long s = started.get(e);
        StringBuilder sb = new StringBuilder("started=" + s + " own=" + changedOwn.get(e) + " others="
                                             + changedByOthers.get(e) + " inputs:");
        for (Info i : inputs.getOrDefault(e, Set.of())) {
            Info n = normalize(i);
            sb.append(' ').append(n.fullyQualifiedName()).append('@').append(lastChange(n));
        }
        return sb.toString();
    }

    static Set<Info> closeOverConsumers(Set<Info> from, Map<Info, Set<Info>> consumers, Set<Info> order) {
        Set<Info> result = new HashSet<>();
        Deque<Info> todo = new ArrayDeque<>(from);
        while (!todo.isEmpty()) {
            Info e = normalize(todo.removeFirst());
            if (!order.contains(e) || !result.add(e)) continue;
            todo.addAll(consumers.getOrDefault(e, Set.of()));
        }
        return result;
    }

    private static TypeInfo ownerOf(Info info) {
        try {
            return info.typeInfo();
        } catch (UnsupportedOperationException e) {
            return null;
        }
    }
}
