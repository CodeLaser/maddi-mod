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

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import io.codelaser.maddi.modification.link.impl.vertex.VertexTable;
import io.codelaser.maddi.modification.prepwork.variable.LinkNature;

/**
 * {@code LinksImpl.Builder} on ids: a list in order, no deduplication, and a link with a '§m' on top of a virtual
 * field is not represented; {@code contains} asks about (from, label, to), whatever the flags.
 */
final class IdLinksBuilder {
    private record Triplet(int from, LinkNature linkNature, int to) {
    }

    private final VertexTable t;
    private final int primary;
    private final List<IdLink> links = new ArrayList<>();
    private final Set<Triplet> triplets = new HashSet<>();

    IdLinksBuilder(VertexTable t, int primary) {
        this.t = t;
        this.primary = primary;
    }

    int primary() {
        return primary;
    }

    int size() {
        return links.size();
    }

    List<IdLink> links() {
        return links;
    }

    void add(int from, LinkNature linkNature, int to) {
        add(from, linkNature, to, false, false);
    }

    void add(int from, LinkNature linkNature, int to, boolean mediated, boolean derived) {
        if (!t.doNotStackMOnTopOfVirtualField(from) || !t.doNotStackMOnTopOfVirtualField(to)) return;
        links.add(new IdLink(from, linkNature, to, mediated, derived));
        triplets.add(new Triplet(from, linkNature, to));
    }

    boolean contains(int from, LinkNature linkNature, int to) {
        return triplets.contains(new Triplet(from, linkNature, to));
    }

    IdLinks build() {
        return new IdLinks(primary, List.copyOf(links));
    }
}
