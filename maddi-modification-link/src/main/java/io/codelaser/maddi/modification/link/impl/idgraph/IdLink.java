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

import io.codelaser.maddi.modification.prepwork.variable.LinkNature;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTable;

/**
 * A link between two vertices of a {@link VertexTable}: {@code LinksImpl.LinkImpl} on ids. As there, two
 * links are equal when their ends are, whatever their natures and flags.
 */
public record IdLink(int from, LinkNature linkNature, int to, boolean mediated, boolean derived) {

    public IdLink(int from, LinkNature linkNature, int to) {
        this(from, linkNature, to, false, false);
    }

    public IdLink(int from, LinkNature linkNature, int to, boolean mediated) {
        this(from, linkNature, to, mediated, false);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof IdLink l && l.from == from && l.to == to;
    }

    @Override
    public int hashCode() {
        return 31 * from + to;
    }
}
