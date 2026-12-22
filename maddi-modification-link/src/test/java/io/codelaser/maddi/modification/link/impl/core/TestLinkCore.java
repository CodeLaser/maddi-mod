package io.codelaser.maddi.modification.link.impl.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.codelaser.maddi.modification.link.impl.idgraph.JavaLinkCore;

public class TestLinkCore {

    @DisplayName("LINKCORE_CLASSPATH: found in its directory, over the application's classes")
    @Test
    public void classPath(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("only-here.txt"), "x");
        ClassLoader parent = LinkCore.class.getClassLoader();
        ClassLoader loader = LinkCore.Loaded.classLoader(dir + File.pathSeparator + dir, parent);
        try (InputStream is = loader.getResourceAsStream("only-here.txt")) {
            assertEquals("x", new String(is.readAllBytes()));
        }
        assertEquals(parent, loader.getParent());
    }

    @DisplayName("LINKCORE_CLASSPATH: a missing entry is an error that names it")
    @Test
    public void missingEntry(@TempDir Path dir) {
        String missing = dir.resolve("no.jar").toString();
        Exception e = assertThrows(IllegalStateException.class,
                () -> LinkCore.Loaded.classLoader(missing, LinkCore.class.getClassLoader()));
        assertTrue(e.getMessage().contains(missing));
    }

    @DisplayName("a core is not the Java core unless it says so")
    @Test
    public void isJava() {
        assertTrue(new JavaLinkCore().isJava());
        assertFalse(new LinkCore() {
            @Override
            public String name() {
                return "other";
            }

            @Override
            public CoreTable newTable() {
                return null;
            }

            @Override
            public CoreGraph newGraph(CoreTable table, boolean o, boolean n, boolean a) {
                return null;
            }
        }.isJava());
    }

    @DisplayName("the checking core: a graph is not used after close")
    @Test
    public void afterClose() {
        LinkCore core = new CheckingLinkCore();
        CoreGraph graph = core.newGraph(core.newTable(), false, false, false);
        assertEquals(0, graph.size());
        graph.close();
        assertThrows(AssertionError.class, graph::size);
    }
}
