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

package io.codelaser.maddi.modification.link.impl.idgraph;

import java.util.List;
import java.util.function.IntUnaryOperator;
import java.util.stream.Stream;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTable;

/**
 * {@code Links} on ids: the links of one variable, its {@code primary}, in insertion order. Adding a link
 * through the builder skips a face a link cannot carry, as {@code LinksImpl.Builder} does.
 */
public record IdLinks(int primary, List<IdLink> links) {

    public static final IdLinks EMPTY = new IdLinks(VertexTable.NONE, List.of());

    public int size() {
        return links.size();
    }

    public IdLink link(int i) {
        return links.get(i);
    }

    public boolean isEmpty() {
        return links.isEmpty();
    }

    public Stream<IdLink> stream() {
        return links.stream();
    }

    public IdLinks merge(IdLinks other) {
        return new IdLinks(primary, Stream.concat(links.stream(), other.links.stream()).toList());
    }

    /** {@code Links.translate}: both ends of every link and the primary, through {@code map}; NONE drops all. */
    public IdLinks translate(IntUnaryOperator map) {
        if (primary == VertexTable.NONE) return EMPTY;
        int newPrimary = map.applyAsInt(primary);
        if (newPrimary == VertexTable.NONE) return EMPTY;
        return new IdLinks(newPrimary, links.stream().map(l -> new IdLink(map.applyAsInt(l.from()), l.linkNature(),
                map.applyAsInt(l.to()), l.mediated(), l.derived())).toList());
    }

    public static final class Builder {
        private final VertexTable t;
        private final int primary;
        private final java.util.ArrayList<IdLink> links = new java.util.ArrayList<>();

        public Builder(VertexTable t, int primary) {
            this.t = t;
            this.primary = primary;
        }

        public Builder add(int from, io.codelaser.maddi.modification.prepwork.variable.LinkNature linkNature, int to,
                           boolean mediated) {
            if (!t.doNotStackMOnTopOfVirtualField(from) || !t.doNotStackMOnTopOfVirtualField(to)) return this;
            links.add(new IdLink(from, linkNature, to, mediated, false));
            return this;
        }

        public IdLinks build() {
            return new IdLinks(primary, List.copyOf(links));
        }
    }
}
