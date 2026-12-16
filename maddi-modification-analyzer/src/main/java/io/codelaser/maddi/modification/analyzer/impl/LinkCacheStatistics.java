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

import java.util.Map;
import java.util.TreeMap;

/**
 * How the link cache (SingleIterationAnalyzerImpl.LINK_CACHE, #76) did over one {@code analyze}. A cache that stops
 * working changes no verdict, only the running time, so the tests pin its {@link #hitRate()}.
 *
 * @param hits      link computations skipped, because every value the previous one read was unchanged
 * @param misses    lookups that had to compute, by the first changed input ("new": no usable recording). The first
 *                  pass looks nothing up, and is not counted
 * @param notStored computations, those of the first pass included, whose recording was unusable, by reason
 */
public record LinkCacheStatistics(int hits, Map<String, Integer> misses, Map<String, Integer> notStored) {
    public static final LinkCacheStatistics NONE = new LinkCacheStatistics(0, Map.of(), Map.of());

    public int missCount() {
        return sum(misses);
    }

    public int notStoredCount() {
        return sum(notStored);
    }

    public int lookups() {
        return hits + missCount();
    }

    /** the fraction of the lookups that were hits, 0 without lookups */
    public double hitRate() {
        return lookups() == 0 ? 0 : (double) hits / lookups();
    }

    LinkCacheStatistics plus(LinkCacheStatistics other) {
        return new LinkCacheStatistics(hits + other.hits, merge(misses, other.misses),
                merge(notStored, other.notStored));
    }

    private static Map<String, Integer> merge(Map<String, Integer> a, Map<String, Integer> b) {
        Map<String, Integer> map = new TreeMap<>(a);
        b.forEach((k, v) -> map.merge(k, v, Integer::sum));
        return map;
    }

    private static int sum(Map<String, Integer> map) {
        return map.values().stream().mapToInt(Integer::intValue).sum();
    }

    @Override
    public String toString() {
        return "%d hit(s) in %d lookup(s), %.1f%%; misses by first changed property %s; %d not stored %s"
                .formatted(hits, lookups(), 100 * hitRate(), misses, notStoredCount(), notStored);
    }
}
