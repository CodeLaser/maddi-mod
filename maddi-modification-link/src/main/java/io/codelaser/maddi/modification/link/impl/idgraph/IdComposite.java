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
 * The composite filters {@code LinkComputerImpl} gives the link engine, on ids: which vertices may end a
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

    /** No composite fact targets a return variable, nor an opaque someValue marker (gate NOACM). */
    public Predicate<Integer> acceptForComposite() {
        return v -> t.kind(v) != Kind.RETURN
                    && (Gate.isSet("NOACM") || !(isMarker(v) && t.flag(v, VertexTable.SOME_VALUE)));
    }

    public BiPredicate<Fact<Integer, LinkNature>, Integer> acceptComposite() {
        return (fact, middle) -> !isConstantMarker(middle)
                                 && (!nullTerminal || nullOnlyAssigned(fact))
                                 && sharesAtElementDepth(fact, middle)
                                 && (t.notOwnFieldPath(fact.source(), fact.target())
                                     || !(fact.label().isIdenticalTo() || fact.label() == LinkNatureImpl.IS_ASSIGNED_FROM
                                          || fact.label() == LinkNatureImpl.IS_ASSIGNED_TO
                                          || fact.label() == LinkNatureImpl.MAY_BE_SAME));
    }

    public Predicate<Integer> implicitMiddleOk() {
        return v -> !isConstantMarker(v);
    }

    public BiPredicate<Integer, Integer> implicitPairOk() {
        return (a, b) -> !nullTerminal || !isNullConstant(a) && !isNullConstant(b);
    }

    // '~' derived through a shared member holds only one array dimension below each end (TestArrayRowsRead)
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
