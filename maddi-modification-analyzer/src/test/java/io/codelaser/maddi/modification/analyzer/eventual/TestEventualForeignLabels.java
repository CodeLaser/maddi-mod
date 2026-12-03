package io.codelaser.maddi.modification.analyzer.eventual;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.EventualCluster;

/**
 * CodeLaser/maddi-mod#184 (guava's CharMatcher subclasses): the objects of a concrete class have its own and its
 * superclasses' fields, so its eventual labels must name those. A markless concrete class used to inherit the labels
 * of an abstract supertype that names its siblings' fields (JavaLetter took "first,original,predicate,second" from
 * And, Negated and ForPredicate), a transition its objects never make.
 */
public class TestEventualForeignLabels extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            import io.codelaser.maddi.support.EventuallyFinalOnDemand;

            public class P {
              abstract static class E { abstract int size(); }
              static class T extends E {
                private final EventuallyFinalOnDemand<String> inspection = new EventuallyFinalOnDemand<>();
                public void commit(String s) { inspection.setFinal(s); }
                @Override int size() { return inspection.get().length(); }
              }
              // inherits T's field, and with it T's transition
              static final class TLeaf extends T { }
              // a sibling: E's label 'inspection' names no field of it
              static final class Plain extends E {
                @Override int size() { return 3; }
              }
            }
            """;

    @Test
    public void test() {
        boolean saved = EventualCluster.ENABLED;
        EventualCluster.ENABLED = true;
        try {
            TypeInfo P = javaInspector.parse("P", INPUT);
            analyzer.go(prepWork(P));
            assertEquals("inspection", eventual(P, "E").markLabel(), "the abstract type carries its implementations'");
            assertEquals("inspection", eventual(P, "T").markLabel());
            assertTrue(eventual(P, "TLeaf").isEventual(), "inspection is TLeaf's inherited field");
            assertFalse(eventual(P, "Plain").isEventual(), "inspection is no field of Plain");
        } finally {
            EventualCluster.ENABLED = saved;
        }
    }

    private static ValueImpl.EventuallyImmutableImpl eventual(TypeInfo P, String name) {
        return (ValueImpl.EventuallyImmutableImpl) P.findSubType(name).analysis().getOrDefault(
                PropertyImpl.EVENTUALLY_IMMUTABLE_TYPE, ValueImpl.EventuallyImmutableImpl.NOT_EVENTUAL);
    }
}
