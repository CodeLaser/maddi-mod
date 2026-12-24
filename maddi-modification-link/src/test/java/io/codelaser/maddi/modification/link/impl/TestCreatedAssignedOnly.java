package io.codelaser.maddi.modification.link.impl;

import java.util.stream.Stream;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CodeLaser/maddi-mod#285, CREATEDASSIGNEDONLY: a summary leaves out the links to created objects that do not say who is one.
 * They stay where such an object is all that connects two: Guava's RegularContiguousSet.headSetImpl(toElement).
 */
public class TestCreatedAssignedOnly extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package PACKAGE;
            class X {
                static class Cut<C> { final C endpoint; Cut(C c) { this.endpoint = c; } }
                static class Range<C> { final Cut<C> lower; final Cut<C> upper; Range(Cut<C> l, Cut<C> u) { this.lower = l; this.upper = u; } }
                static class CSet<C> { final Range<C> r; CSet(Range<C> r) { this.r = r; } }
                static class Reg<C> extends CSet<C> { Reg(Range<C> r) { super(r); } }
                static <C> Range<C> upTo(C e) { return new Range<>(null, new Cut<>(e)); }
                static <C> CSet<C> create(Range<C> q) { return new Reg<C>(q); }
                static <C> CSet<C> head(C to) { return create(upTo(to)); }
            }
            """;

    private final boolean before = ExportCollapse.CREATED_ASSIGNED_ONLY;

    @AfterEach
    public void reset() {
        ExportCollapse.CREATED_ASSIGNED_ONLY = before;
    }

    private String head(String pkg, boolean on) {
        ExportCollapse.CREATED_ASSIGNED_ONLY = on;
        TypeInfo X = javaInspector.parse(pkg + ".X", INPUT.replace("PACKAGE", pkg));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        LinkComputerImpl linkComputer = new LinkComputerImpl(javaInspector,
                new LinkComputer.Options.Builder().setTrackObjectCreations(true).build());
        // three rounds: a caller needs the summaries of its callees
        for (int i = 0; i < 3; i++) {
            Stream.concat(X.recursiveSubTypeStream(), Stream.of(X)).distinct()
                    .flatMap(TypeInfo::constructorAndMethodStream)
                    .forEach(m -> m.analysis().overwrite(MethodLinkedVariablesImpl.METHOD_LINKS, linkComputer.doMethod(m)));
        }
        return String.valueOf(X.findUniqueMethod("head", 1).analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                MethodLinkedVariablesImpl.class));
    }

    @DisplayName("the argument in the Cut in the Range in the result")
    @Test
    public void test() {
        String off = head("a.off", false);
        assertTrue(off.startsWith("[0:to≤oc:"), off);
        String on = head("a.on", true);
        // through the Cut only: stays, on both sides
        assertTrue(on.startsWith("[0:to≤oc:"), on);
        assertTrue(on.contains("head.r.upper←oc:"), on);
        // the lower bound has nothing to do with the argument
        assertTrue(off.contains("head.r.lower≤oc:"), off);
        assertFalse(on.contains("head.r.lower≤oc:"), on);
    }
}
