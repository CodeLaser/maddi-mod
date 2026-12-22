package io.codelaser.maddi.modification.link.impl.core;

import io.codelaser.maddi.modification.link.impl.Gate;

/**
 * The link core: what makes a method's {@link CoreTable} and its {@link CoreGraph}. Java's side reaches the core only
 * through these three interfaces (and the values they carry), so that another core can stand in for the Java one.
 * <p>
 * {@code LINKCORE=<class>}: the core to use, a class with a public no-argument constructor implementing this
 * interface, on the class path. Without it, the Java core ({@value #JAVA_CORE}).
 */
public interface LinkCore {

    String JAVA_CORE = "io.codelaser.maddi.modification.link.impl.idgraph.JavaLinkCore";

    /** The core of this run ({@code LINKCORE}), made once. */
    static LinkCore get() {
        return Loaded.CORE;
    }

    /** For messages and logs. */
    String name();

    CoreTable newTable();

    /**
     * A graph on {@code table}, which this core must have made ({@link #newTable}); an
     * {@link IllegalArgumentException} for a table of another core.
     *
     * @param objectGraphLinks {@code Options.objectGraphLinks}
     * @param nullTerminal     {@code Options.nullTerminal}
     * @param altSourcesOff    this attempt at the method computes without alternatives: the retry after a work
     *                         ceiling ({@code LinkComputerImpl})
     */
    CoreGraph newGraph(CoreTable table, boolean objectGraphLinks, boolean nullTerminal, boolean altSourcesOff);

    final class Loaded {
        private Loaded() {
        }

        // GRAPHLOG=<dir>: the core of the run, logged (GraphLog)
        static final LinkCore CORE = GraphLog.around(load(Gate.isSet("LINKCORE") ? Gate.get("LINKCORE") : JAVA_CORE));

        private static LinkCore load(String className) {
            try {
                return (LinkCore) Class.forName(className).getConstructor().newInstance();
            } catch (ReflectiveOperationException | ClassCastException e) {
                throw new IllegalStateException("LINKCORE=" + className + ": not a link core that can be made", e);
            }
        }
    }
}
