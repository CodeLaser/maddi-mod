package io.codelaser.maddi.modification.analyzer.eventual;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.EventualCluster;
import io.codelaser.maddi.modification.analyzer.impl.TypeEventualAnalyzerImpl;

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
              // another implementation, with its own transition: E's label is the union of both
              static class U extends E {
                private final EventuallyFinalOnDemand<String> other = new EventuallyFinalOnDemand<>();
                public void commitOther(String s) { other.setFinal(s); }
                @Override int size() { return other.get().length(); }
              }
              // an inner class reaches the field of the object it is made in, a static nested one does not
              static class Outer {
                private final EventuallyFinalOnDemand<String> inspection = new EventuallyFinalOnDemand<>();
                public void commit(String s) { inspection.setFinal(s); }
                final class Inner extends E { @Override int size() { return 5; } }
                static final class Nested extends E { @Override int size() { return 4; } }
              }
              // a sibling: E's label 'inspection' names no field of it
              static final class Plain extends E {
                @Override int size() { return 3; }
              }
            }
            """;

    @Test
    public void test() {
        boolean saved = EventualCluster.ENABLED;
        boolean savedOwn = TypeEventualAnalyzerImpl.ownEventualLabels;
        TypeEventualAnalyzerImpl.ownEventualLabels = true;
        EventualCluster.ENABLED = true;
        try {
            TypeInfo P = javaInspector.parse("P", INPUT);
            analyzer.go(prepWork(P));
            StringBuilder sb = new StringBuilder();
            for (String n : java.util.List.of("E", "T", "TLeaf", "U", "Plain")) {
                sb.append(n).append(' ').append(eventual(P, n).isEventual() ? eventual(P, n).markLabel() : "-").append('\n');
            }
            for (String n : java.util.List.of("Inner", "Nested")) {
                var ev = (ValueImpl.EventuallyImmutableImpl) P.findSubType("Outer").findSubType(n).analysis().getOrDefault(
                        PropertyImpl.EVENTUALLY_IMMUTABLE_TYPE, ValueImpl.EventuallyImmutableImpl.NOT_EVENTUAL);
                sb.append(n).append(' ').append(ev.isEventual() ? ev.markLabel() : "-").append('\n');
            }
            // the abstract type carries its implementations' labels, a concrete class its own or its superclasses'
            assertEquals("""
                    E inspection,other
                    T inspection
                    TLeaf inspection
                    U other
                    Plain -
                    Inner inspection
                    Nested -
                    """, sb.toString());
        } finally {
            EventualCluster.ENABLED = saved;
            TypeEventualAnalyzerImpl.ownEventualLabels = savedOwn;
        }
    }

    private static ValueImpl.EventuallyImmutableImpl eventual(TypeInfo P, String name) {
        return (ValueImpl.EventuallyImmutableImpl) P.findSubType(name).analysis().getOrDefault(
                PropertyImpl.EVENTUALLY_IMMUTABLE_TYPE, ValueImpl.EventuallyImmutableImpl.NOT_EVENTUAL);
    }
}
