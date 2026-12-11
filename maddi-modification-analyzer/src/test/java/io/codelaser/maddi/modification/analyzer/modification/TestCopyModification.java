/*
 * maddi: a modification analyzer for duplication detection and immutability.
 * Copyright 2020-2026, CodeLaser BV, https://github.com/CodeLaser/maddi
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.codelaser.maddi.modification.analyzer.modification;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * A mutable copy shares the objects its original holds: {@code Box b = box.copy()} links {@code this.box ≈ b}. When
 * one of two such variables is modified, the link engine counts the other modified too. A setter on the copy that
 * only assigns the copy's own field ({@code b.set(..)}) changes none of the objects the two share, and so leaves the
 * original alone (CodeLaser/maddi-mod#224; MethodModification.slotOnlyReceiver,
 * WriteLinksAndModification.slotOnlyShares; gate NOSLOTONLYSHARES).
 * <p>
 * The controls: a call on the copy that modifies a shared object ({@code b.add(..)}, the list both boxes hold)
 * modifies the original, and so does a call on a copy that does not name what it modifies (an abstract method).
 * <p>
 * {@code setOnCopy} is a separate gap: {@code b.set(new ArrayList<>())} replaces the copy's list inside the callee,
 * but the caller keeps the link {@code this.box.l.§m ≡ b.l.§m} that {@code copy()} made, and the new list, modified by
 * its own construction, reaches {@code this.box.l} through it.
 */
public class TestCopyModification extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            public class X {
                static final class Box {
                    private List<String> l;
                    private int n;
                    Box(List<String> l) { this.l = l; }
                    Box copy() { return new Box(l); }
                    void set(List<String> x) { l = x; }
                    void count() { n++; }
                    void add(String s) { l.add(s); }
                }
                static abstract class Sink { abstract void take(Box b); }
                private final Box box = new Box(new ArrayList<>());
                private final Sink sink;
                X(Sink sink) { this.sink = sink; }
                int setOnCopy() { Box b = box.copy(); b.set(new ArrayList<>()); return b.l.size(); }
                int countOnCopy() { Box b = box.copy(); b.count(); return b.n; }
                void addOnCopy() { Box b = box.copy(); b.add("x"); }
                void sinkCopy() { Box b = box.copy(); sink.take(b); }
            }
            """;

    @Test
    public void defaultMode() {
        assertEquals("countOnCopy=NM addOnCopy=M sinkCopy=M ", run("countOnCopy", "addOnCopy", "sinkCopy"));
    }

    @Disabled("KNOWN GAP: a field the callee replaces keeps the caller's link to the original's field (see the class comment)")
    @Test
    public void setterReplacingTheSharedField() {
        assertEquals("setOnCopy=NM ", run("setOnCopy"));
    }

    private String run(String... methods) {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String m : methods) {
            sb.append(m).append('=').append(X.findUniqueMethod(m, 0).isNonModifying() ? "NM" : "M").append(' ');
        }
        return sb.toString();
    }
}
