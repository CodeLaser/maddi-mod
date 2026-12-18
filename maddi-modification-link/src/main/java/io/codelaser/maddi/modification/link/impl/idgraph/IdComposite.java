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

import java.util.function.BiPredicate;
import java.util.function.Predicate;

import io.codelaser.maddi.modification.link.impl.vertex.VertexTable.Kind;
import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.LinkNatureImpl;
import io.codelaser.maddi.modification.link.impl.graph.Fact;
import io.codelaser.maddi.modification.prepwork.variable.LinkNature;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTable;

/**
 * The composite filters of the link engine: which vertices may end a
 * composite fact, which middles may compose, and the implicit '∩''s filters. {@code nullTerminal} is
 * {@code Options.nullConstantReturns() && !NULLCOMPOSE}.
 */
public record IdComposite(VertexTable t, boolean nullTerminal) {

    private static final boolean NO_ARRAY_DEPTH_SHARE = Gate.isSet("NOARRAYDEPTHSHARE");

    private boolean isMarker(int v) {
        Kind k = t.kind(v);
        return k == Kind.MARKER || k == Kind.FUNCTIONAL || k == Kind.APPLIED_FUNCTIONAL;
    }

    private boolean isConstantMarker(int v) {
        return isMarker(v) && t.flag(v, VertexTable.CONSTANT_MARKER);
    }

    private boolean isNullConstant(int v) {
        return t.flag(v, VertexTable.NULL_CONSTANT);
    }

    // composite facts must not TARGET a return variable (feature #9) nor an opaque someValue
    // marker ('add[0] ∈ $_v' — a fresh unanalyzable value takes no derived content facts;
    // the direct 'add ← $_v' edge itself stays)
    public Predicate<Integer> acceptForComposite() {
        return v -> t.kind(v) != Kind.RETURN
                    && (Gate.isSet("NOACM") || !(isMarker(v) && t.flag(v, VertexTable.SOME_VALUE)));
    }

    // no derived identity or assignment between a variable and its own real field path
    // ('rv ≡ rv.delegate'). The join of an if/else is a union (Graph.join): 'rv ← rep' from
    // 'return iterable' and 'rv.delegate ← rep' from 'return new Adapter(iterable)' compose
    // ('← ∘ → = ≡') to a fact no execution makes, and from there to
    // 'rv.delegate.delegate ≡ rv.delegate' without bound (EC's CollectionAdapter.wrapList ground
    // the work ceiling for 72 min; TestAdapterChainGrowth). Containment, sharing ('x ≈ x.§$$',
    // TestConsumers reaches '∩ 0:e' through it) and the weaker natures build no path and stay.
    // A direct edge of that shape is a seed, not a composite, and stays. The same rule guards the
    // reconstructed edges (WriteLinksAndModification.isInternalSelfFieldLink).
    // Nor is a constant marker ever the MIDDLE of a composition: a callee's 'return null' is one
    // marker ($_ce12) at every call site, and 'bucket.zero ← $_ce12' + '$_ce12 → bucket.one'
    // composed to 'bucket.zero ≡ bucket.one' -- four slots of a bucket "identical" because each
    // was once assigned null (EC's UnifiedSet.removeFromChain: 64,586 such composites, 26M work;
    // TestRemoveChainWork). Two variables assigned from the same constant share no object.
    // Under Options.nullConstantReturns a NULL constant is an endpoint of a composition only as
    // what a variable is assigned from ('y ← x' + 'x ← $_ce' = 'y ← $_ce': a local carrying a
    // null to the return, which the summary must export). Not of a membership: '∋' is written
    // for a read as for a write, so 'map.§$s ∋ ret' + 'ret ← $_ce' made null an element of the map
    // the value was READ from (guava Maps.safeGet, 238 noise). A container takes a null only on a
    // direct link, from a literal argument; a null carried by a variable is the nullability
    // pass's to follow, as it follows every write into a slot from the call site. Modification
    // never reads a null-marker fact. Gate NULLCOMPOSE restores.
    public BiPredicate<Fact<Integer, LinkNature>, Integer> acceptComposite() {
        return (fact, middle) -> !isConstantMarker(middle)
                                 && (!nullTerminal || nullOnlyAssigned(fact))
                                 && sharesAtElementDepth(fact, middle)
                                 // the label first: the path walk is the expensive half (optimization 3)
                                 && (!(fact.label().isIdenticalTo() || fact.label() == LinkNatureImpl.IS_ASSIGNED_FROM
                                       || fact.label() == LinkNatureImpl.IS_ASSIGNED_TO
                                       || fact.label() == LinkNatureImpl.MAY_BE_SAME)
                                     || t.notOwnFieldPath(fact.source(), fact.target()));
    }

    // the implicit '∩' (#92) has the same filters: a constant marker is never the middle of a composition, and under
    // nullConstantReturns a null constant is an endpoint only of an assignment
    public Predicate<Integer> implicitMiddleOk() {
        return v -> !isConstantMarker(v);
    }

    public BiPredicate<Integer, Integer> implicitPairOk() {
        return (a, b) -> !nullTerminal || !isNullConstant(a) && !isNullConstant(b);
    }

    /*
     '~' is sharing ELEMENTS. Derived through a shared member ('A ∋ a', 'a ∈ B'), it holds only when a is an
     element of both, one array dimension below each. The natures do not count dimensions (a '∋' two dimensions
     deep prints as '∋∋'), so the closure turned 'copy[i][j] = matrix[i][j]' ('copy ∋∋ matrix[i][j]',
     'matrix[i][j] ∈∈ matrix') into 'copy ~ matrix': the rows shared. That made a fresh row a tentative element
     of the parameter ('copy[i] ∈? matrix'), whose modification #152 carries to the container: every array
     copied, transposed or packed row by row came out @Modified (TestArrayRowsRead; the shadow clone-bench's
     70 reverse divergences of 2026-11-30). A middle with fewer dimensions than both array endpoints is such a
     member; a middle of the endpoints' own depth ('A ⊆ M ~ B') is a container, not judged here.
     Gate NOARRAYDEPTHSHARE.
     */
    private boolean sharesAtElementDepth(Fact<Integer, LinkNature> fact, int middle) {
        if (NO_ARRAY_DEPTH_SHARE || fact.label() != LinkNatureImpl.SHARES_ELEMENTS) return true;
        int a = fact.source();
        int b = fact.target();
        if (t.virtual(a) || t.virtual(b) || t.virtual(middle)) return true;
        int da = t.arrays(t.type(a));
        int db = t.arrays(t.type(b));
        int dm = t.arrays(t.type(middle));
        if (da == 0 || db == 0 || dm >= da || dm >= db) return true;
        return da - dm == 1 && db - dm == 1;
    }

    // a composite with a null constant at an end: only 'x ← $_ce', or its mirror '$_ce → x'
    private boolean nullOnlyAssigned(Fact<Integer, LinkNature> fact) {
        boolean source = isNullConstant(fact.source());
        boolean target = isNullConstant(fact.target());
        if (!source && !target) return true;
        if (source && target) return false;
        return target ? fact.label() == LinkNatureImpl.IS_ASSIGNED_FROM : fact.label() == LinkNatureImpl.IS_ASSIGNED_TO;
    }
}
