package io.codelaser.maddi.modification.link.impl.core;

import io.codelaser.maddi.modification.link.impl.idgraph.IdAssembly;
import io.codelaser.maddi.modification.link.impl.idgraph.IdGraph;
import io.codelaser.maddi.modification.link.impl.idgraph.IdSharedVariable;

/**
 * The work of one graph that tests bound (TestBuilderChainBench, TestAlternativeSources), for a core that cannot count
 * in Java's static counters itself: {@link CoreGraph#counts}, added to them when the graph is closed.
 *
 * @param assignmentSourceComputations see {@link IdSharedVariable#assignmentSourceComputations()}
 * @param forwardAssignmentRebuilds    see {@link IdSharedVariable#forwardAssignmentRebuilds()}
 * @param groupVisits                  see {@link IdAssembly#groupVisits()}
 * @param alternativesMarked           see {@link IdGraph#ALT_MARKS}
 */
public record CoreCounts(long assignmentSourceComputations, long forwardAssignmentRebuilds, long groupVisits,
                         long alternativesMarked) {

    public static final CoreCounts NONE = new CoreCounts(0, 0, 0, 0);

    /** Adds these counts to the static ones. */
    public void addToTotals() {
        IdSharedVariable.addCoreLoopCounts(assignmentSourceComputations, forwardAssignmentRebuilds);
        IdAssembly.addGroupVisits(groupVisits);
        IdGraph.ALT_MARKS.addAndGet(alternativesMarked);
    }
}
