package io.codelaser.maddi.modification.link.impl.basics;

import static io.codelaser.maddi.modification.link.impl.LinkNatureImpl.*;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.codelaser.maddi.modification.link.impl.LinkNatureImpl;
import io.codelaser.maddi.modification.prepwork.variable.LinkNature;

/*
 Ratchet, by implication where TestLinkNatureMonotone reports by rank (notes/alias-faces-design.md sections 20-22): composition is monotone in the implication between
 natures when 'a . c' gives at least what 'a2 . c2' gives, for every a2 that a implies and c2 that c implies.
 A monotone composition is what gives the closure one fixpoint, reached in any order. The written table has 82
 entries that give less; the number may only go down. Under MONOTABLE=raise there are none.
 */
public class TestLinkNatureImplication {

    private static final List<LinkNature> BASE = List.of(
            OBJECT_GRAPH_OVERLAPS, IS_IN_OBJECT_GRAPH, OBJECT_GRAPH_CONTAINS,
            SHARES_FIELDS, IS_FIELD_OF, CONTAINS_AS_FIELD,
            SHARES_ELEMENTS, IS_SUBSET_OF, IS_SUPERSET_OF, COULD_BE_ELEMENT_OF, COULD_CONTAIN_AS_MEMBER,
            IS_ELEMENT_OF, CONTAINS_AS_MEMBER, IS_DECORATED_WITH, CONTAINS_DECORATION,
            LinkNatureImpl.makeIdenticalTo(null), IS_ASSIGNED_FROM, IS_ASSIGNED_TO);

    private static final List<LinkNature> ALL = all();

    // MONOTABLE=raise,same adds '≡?'
    private static List<LinkNature> all() {
        List<LinkNature> list = new ArrayList<>(BASE);
        if (SAME) list.add(MAY_BE_SAME);
        return List.copyOf(list);
    }

    private static List<String> entriesThatGiveLess() {
        List<String> less = new ArrayList<>();
        for (LinkNature a : ALL) {
            for (LinkNature c : ALL) {
                LinkNature ac = a.combine(c);
                String witness = null;
                for (LinkNature a2 : ALL) {
                    if (!implies(a, a2)) continue;
                    for (LinkNature c2 : ALL) {
                        if (implies(c, c2) && !implies(ac, a2.combine(c2)) && witness == null) {
                            witness = a2 + " . " + c2 + " = " + a2.combine(c2);
                        }
                    }
                }
                if (witness != null) less.add(a + " . " + c + " = " + ac + ", though " + witness);
            }
        }
        return less;
    }

    @Test
    public void test() {
        List<String> less = entriesThatGiveLess();
        String raise = System.getenv("MONOTABLE");
        int expected = raise != null && List.of(raise.split(",")).contains("raise") ? 0 : 82;
        assertEquals(expected, less.size(), String.join("\n", less));
    }

    @Test
    public void reverseIsMonotone() {
        for (LinkNature a : ALL) {
            for (LinkNature b : ALL) {
                if (implies(a, b)) assertEquals(true, implies(a.reverse(), b.reverse()), a + " implies " + b);
            }
        }
    }
}
