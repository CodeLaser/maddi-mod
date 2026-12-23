package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.impl.graph.IncrementalFixpointEngine;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** CodeLaser/maddi-mod#285: compositions that give nothing are not counted as work, and nothing else changes. */
public class TestFruitlessSteps extends CommonTest {

    private final boolean before = IncrementalFixpointEngine.fruitlessFree;

    @AfterEach
    public void reset() {
        IncrementalFixpointEngine.fruitlessFree = before;
    }

    private record Outcome(Map<String, String> summaries, long work) {
    }

    private Outcome run(String pkg, boolean free) {
        IncrementalFixpointEngine.fruitlessFree = free;
        TypeInfo X = javaInspector.parse(pkg + ".X", """
                package PACKAGE;
                import java.util.*;
                class X {
                    static class N { N parent; List<N> children = new ArrayList<>(); List<N> labels = new ArrayList<>(); }
                    N root;
                    void move(N from, N to, boolean b) {
                        N child = from.children.get(0);
                        if (b) { to.children.add(child); child.parent = to; } else { to.labels.addAll(from.labels); }
                        N first = to.children.get(0);
                        first.children.addAll(from.children);
                        for (N n : first.children) { n.parent = first; root = n; }
                        N last = root.parent;
                        last.labels.addAll(first.labels);
                    }
                    N find(N n) { for (N c : n.children) { if (c.labels.isEmpty()) return c; } return n.parent; }
                }
                """.replace("PACKAGE", pkg));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        LinkComputerImpl linkComputer = new LinkComputerImpl(javaInspector);
        linkComputer.recordWork();
        Map<String, String> summaries = new TreeMap<>();
        X.methods().forEach(m -> summaries.put(m.name(), String.valueOf(linkComputer.doMethod(m)).replace(pkg, "a.b")));
        long work = linkComputer.workOf().values().stream().mapToLong(LinkComputerImpl.WorkOf::work).sum();
        return new Outcome(summaries, work);
    }

    @DisplayName("the same links for less work")
    @Test
    public void test() {
        Outcome counted = run("a.c", false);
        Outcome free = run("a.d", true);
        assertEquals(counted.summaries, free.summaries);
        assertTrue(free.work < counted.work * 9 / 10, "work " + counted.work + " -> " + free.work);
    }
}
