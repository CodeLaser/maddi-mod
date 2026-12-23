package io.codelaser.maddi.modification.link.impl.core;

import java.io.File;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import io.codelaser.maddi.modification.link.impl.Gate;

/**
 * The link core: what makes a method's {@link CoreTable} and its {@link CoreGraph}. Java's side reaches the core only
 * through these three interfaces (and the values they carry), so that another core can stand in for the Java one.
 * <p>
 * {@code LINKCORE=<class>}: the core to use, a class with a public no-argument constructor implementing this
 * interface. Without it, the Java core ({@value #JAVA_CORE}). {@code LINKCORE_CLASSPATH=<jars or directories>},
 * separated as a class path is: where to find that class when it is not on the application's class path. An
 * environment variable reaches every forked test JVM, a class path needs a build change.
 * <p>
 * {@code LINKCORE=check}, {@code LINKCORE_CHECKED=<class>}: the Java core, with that core beside it, every answer
 * compared ({@link CheckLinkCore}).
 */
public interface LinkCore {

    String JAVA_CORE = "io.codelaser.maddi.modification.link.impl.idgraph.JavaLinkCore";
    String CHECK = "check";

    /** The core of this run ({@code LINKCORE}), made once. */
    static LinkCore get() {
        return Loaded.CORE;
    }

    /** For messages and logs. */
    String name();

    /** Whether this is the Java core, or a wrapper around it: the white-box tests read its table and graph. */
    default boolean isJava() {
        return false;
    }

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
        static final LinkCore CORE = GraphLog.around(ofRun());

        private static LinkCore ofRun() {
            if (!Gate.isSet("LINKCORE")) return load(JAVA_CORE);
            if (!CHECK.equals(Gate.get("LINKCORE"))) return load(Gate.get("LINKCORE"));
            if (!Gate.isSet("LINKCORE_CHECKED")) {
                throw new IllegalStateException("LINKCORE=check: LINKCORE_CHECKED=<class> names the core to check");
            }
            return CheckLinkCore.ofRun(load(JAVA_CORE), load(Gate.get("LINKCORE_CHECKED")));
        }

        private static LinkCore load(String className) {
            try {
                return (LinkCore) Class.forName(className, true, classLoader()).getConstructor().newInstance();
            } catch (ReflectiveOperationException | ClassCastException e) {
                throw new IllegalStateException("LINKCORE=" + className + ": not a link core that can be made", e);
            }
        }

        private static ClassLoader classLoader() {
            ClassLoader application = LinkCore.class.getClassLoader();
            if (!Gate.isSet("LINKCORE") || !Gate.isSet("LINKCORE_CLASSPATH")) return application;
            return classLoader(Gate.get("LINKCORE_CLASSPATH"), application);
        }

        // a missing entry is an error: a class path skips it, and the message would be about the class
        static ClassLoader classLoader(String classPath, ClassLoader parent) {
            List<URL> urls = new ArrayList<>();
            for (String entry : classPath.split(File.pathSeparator)) {
                if (entry.isBlank()) continue;
                Path path = Path.of(entry);
                if (!Files.exists(path)) {
                    throw new IllegalStateException("LINKCORE_CLASSPATH: " + entry + " does not exist");
                }
                try {
                    urls.add(path.toUri().toURL());
                } catch (MalformedURLException e) {
                    throw new IllegalStateException("LINKCORE_CLASSPATH: " + entry, e);
                }
            }
            return new URLClassLoader(urls.toArray(URL[]::new), parent);
        }
    }
}
