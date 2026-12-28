package io.codelaser.maddi.modification.link.impl;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.link.impl.idgraph.IdGraph;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CodeLaser/maddi-mod#285: a field of a variable that is in a group gets a group of its own; what was said of its parts
 * before that was left behind at the name of the first group. Guava's RegularContiguousSet.headSetImpl.
 */
public class TestSlotNames extends CommonTest {

    private final boolean slotNames = IdGraph.SLOT_NAMES;
    private final boolean batchUpdate = IdGraph.BATCH_UPDATE;
    private final boolean created = ExportCollapse.CREATED_ASSIGNED_ONLY;

    @AfterEach
    public void reset() {
        IdGraph.SLOT_NAMES = slotNames;
        IdGraph.BATCH_UPDATE = batchUpdate;
        ExportCollapse.CREATED_ASSIGNED_ONLY = created;
    }

    private static final String SOURCE = """
            package PKG;
            class X {
              static <T> T nn(T t) { if (t == null) throw new NullPointerException(); return t; }
              static abstract class Cut<C extends Comparable> { final C endpoint; Cut(C c) { this.endpoint = c; } abstract boolean lt(C v);
                int compareTo(Cut<C> o) { return endpoint.compareTo(o.endpoint); }
                static <C extends Comparable> Cut<C> below(C e) { return new Below<>(e); }
                static <C extends Comparable> Cut<C> above(C e) { return new Above<>(e); } }
              static final class Below<C extends Comparable> extends Cut<C> { Below(C e) { super(X.nn(e)); } boolean lt(C v) { return endpoint.compareTo(v) <= 0; } }
              static final class Above<C extends Comparable> extends Cut<C> { Above(C e) { super(X.nn(e)); } boolean lt(C v) { return endpoint.compareTo(v) < 0; } }
              static final class All extends Cut<Comparable<?>> { static final All INSTANCE = new All(); All() { super(""); } boolean lt(Comparable<?> v) { return true; } }
              static final class Range<C extends Comparable> { final Cut<C> lower; final Cut<C> upper; Range(Cut<C> l, Cut<C> u) { this.lower = X.nn(l); this.upper = X.nn(u); }
                static <C extends Comparable<?>> Range<C> create(Cut<C> l, Cut<C> u) { return new Range<>(l, u); }
                static <C extends Comparable<?>> Range<C> lessThan(C e) { return create((Cut<C>) (Cut<?>) All.INSTANCE, Cut.below(e)); }
                static <C extends Comparable<?>> Range<C> atMost(C e) { return create((Cut<C>) (Cut<?>) All.INSTANCE, Cut.above(e)); }
                static <C extends Comparable<?>> Range<C> upTo(C e, boolean b) { if (b) return lessThan(e); return atMost(e); }
                boolean connected(Range<C> o) { return lower.compareTo(o.upper) <= 0; }
                Range<C> intersection(Range<C> o) { int lc = lower.compareTo(o.lower); int uc = upper.compareTo(o.upper); if (lc >= 0 && uc <= 0) { return this; } else if (lc <= 0 && uc >= 0) { return o; } else { Cut<C> l = lc >= 0 ? lower : o.lower; Cut<C> u = uc <= 0 ? upper : o.upper; return create(l, u); } } }
              static abstract class CSet<C extends Comparable> { final C dom; CSet(C d) { this.dom = d; }
                static <C extends Comparable> CSet<C> make(Range<C> q, C d) { Range<C> e = q; if (q.lower.lt(d)) { e = e.intersection(Range.atMost(d)); } return e.upper.lt(d) ? new Emp<C>(d) : new Reg<C>(e, d); } }
              static final class Emp<C extends Comparable> extends CSet<C> { Emp(C d) { super(d); } }
              static final class Reg<C extends Comparable> extends CSet<C> { final Range<C> range; Reg(Range<C> r, C d) { super(d); this.range = r; }
                CSet<C> inCurrent(Range<C> other) { return range.connected(other) ? CSet.make(range.intersection(other), dom) : new Emp<C>(dom); }
                Range<C> viaRange(C to, boolean b) { return range.intersection(Range.upTo(to, b)); }
                CSet<C> head(C to, boolean b) { return inCurrent(Range.upTo(to, b)); } } }
            """;

    private String links(String pkg, String method, boolean createdAssignedOnly, boolean slotNames) {
        ExportCollapse.CREATED_ASSIGNED_ONLY = createdAssignedOnly;
        IdGraph.SLOT_NAMES = slotNames;
        TypeInfo X = javaInspector.parse(pkg + ".X", SOURCE.replace("PKG", pkg));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        // five rounds: the methods call later ones
        for (int round = 0; round < 5; round++) {
            LinkComputerImpl linkComputer = new LinkComputerImpl(javaInspector,
                    new LinkComputer.Options.Builder().setTrackObjectCreations(true).build());
            java.util.stream.Stream.concat(java.util.stream.Stream.of(X), X.recursiveSubTypeStream()).distinct()
                    .flatMap(TypeInfo::constructorAndMethodStream).filter(m -> !m.isAbstract())
                    .forEach(m -> m.analysis().overwrite(MethodLinkedVariablesImpl.METHOD_LINKS, linkComputer.doMethod(m)));
        }
        return X.findSubType("Reg").findUniqueMethod(method, 2).analysis()
                .getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS, MethodLinkedVariablesImpl.class).toString();
    }

    @DisplayName("the argument is in the range of the result")
    @Test
    public void head() {
        String links = links("a.b", "head", true, true);
        assertTrue(links.contains("head.range.upper.§c←0:to"), links);
        links = links("a.c", "head", false, true);
        assertTrue(links.contains("head.range.upper.§c←0:to"), links);
    }

    @DisplayName("without it, no direct link; the links to created objects reduced: through the Cut that the result contains")
    @Test
    public void headWithout() {
        // renamed together, the vertices keep the link without it as well
        IdGraph.BATCH_UPDATE = false;
        String links = links("a.d", "head", true, false);
        assertFalse(links.contains("head.range.upper.§c←0:to"), links);
        // ExportCollapse.containedThroughPart
        assertTrue(links.contains("head.range.upper≥0:to"), links);
    }
}
