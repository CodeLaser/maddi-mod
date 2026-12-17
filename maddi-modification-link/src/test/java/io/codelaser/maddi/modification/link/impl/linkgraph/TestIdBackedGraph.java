package io.codelaser.maddi.modification.link.impl.linkgraph;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class TestIdBackedGraph {

    // what only Graph's own computation, MakeGraph and LinkGraph call, and setOverlapWanted/overlapWanted, a setting
    // that FollowGraph reads back
    private static final Set<String> INHERITED = Set.of("addField", "addStatementLink", "afterGroupForming",
            "beforeGroupForming", "canonicalGroupNames", "clear", "composesBetweenBatchEnds", "dropDetached",
            "dropReassignedFaces", "evictReassignedSources", "forgetMembers", "formsGroup", "groupedFieldsOf",
            "isAlternativesRecipient", "markDirect", "markFreshObjectReturn", "markMediated",
            "markMultiValuedRecipients", "markPatternBindingAliasInternal", "mergeEdgeBi", "overlapWanted",
            "removeEquivalence", "removeInternal", "setOverlapWanted", "simpleAddToGraph", "survivingAlias");

    @DisplayName("the graph on ids answers every question itself: an inherited one is asked of an empty graph")
    @Test
    public void test() {
        assertEquals(new TreeSet<>(INHERITED), Arrays.stream(Graph.class.getDeclaredMethods())
                .filter(m -> !m.isSynthetic() && !Modifier.isStatic(m.getModifiers())
                             && !Modifier.isPrivate(m.getModifiers()) && !overridden(m))
                .map(Method::getName).collect(Collectors.toCollection(TreeSet::new)));
    }

    private static boolean overridden(Method m) {
        try {
            IdBackedGraph.class.getDeclaredMethod(m.getName(), m.getParameterTypes());
            return true;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }
}
