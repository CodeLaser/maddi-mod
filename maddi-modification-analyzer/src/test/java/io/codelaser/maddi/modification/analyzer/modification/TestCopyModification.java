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
 * A field of the copy reassigned ({@code b.l = new ArrayList<>()}) leaves the shared group of the two lists, and the
 * group's containment by b goes with it (Graph.dropOwnerContainment, gate NOCLEARMEMBERSPINE); the assignment
 * modifies b in its own field only (gate NOSLOTONLYASSIGN), so a copy that still shares another list ({@code Two}) is
 * not modified through it either. A call that certainly replaces the field ({@code b.set(..)} on a final type, as a
 * statement of its own) clears it the same way (DefinitelyAssigned, gate NOCLEARBYCALL); after it, adding to the
 * copy's list leaves the original alone. The controls: an alias, a list still shared and added to, a setter that may
 * return first, one in an expression that may not evaluate it, and one an override may replace.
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
                    void maybeSet(boolean c, List<String> x) { if (c) return; l = x; }
                    boolean trySet(List<String> x) { l = x; return true; }
                }
                static class Open {
                    List<String> l;
                    Open(List<String> l) { this.l = l; }
                    Open copy() { return new Open(l); }
                    void set(List<String> x) { l = x; }
                }
                static final class Two {
                    List<String> l;
                    List<String> k;
                    Two(List<String> l, List<String> k) { this.l = l; this.k = k; }
                    Two copy() { return new Two(l, k); }
                }
                static abstract class Sink { abstract void take(Box b); }
                private final Box box = new Box(new ArrayList<>());
                private final Sink sink;
                private final Open open = new Open(new ArrayList<>());
                private final Two two = new Two(new ArrayList<>(), new ArrayList<>());
                X(Sink sink) { this.sink = sink; }
                int setOnCopy() { Box b = box.copy(); b.set(new ArrayList<>()); return b.l.size(); }
                int assignOnCopy() { Box b = box.copy(); b.l = new ArrayList<>(); return b.l.size(); }
                int assignOnAlias() { Box b = box; b.l = new ArrayList<>(); return b.l.size(); }
                int assignOneOfTwo() { Two t = two.copy(); t.l = new ArrayList<>(); return t.l.size(); }
                int assignOneOfTwoAddOther() { Two t = two.copy(); t.l = new ArrayList<>(); t.k.add("x"); return 0; }
                int maybeSetOnCopy(boolean c) { Box b = box.copy(); b.maybeSet(c, new ArrayList<>()); b.add("x"); return 0; }
                int trySetOnCopy(boolean c) { Box b = box.copy(); boolean d = c && b.trySet(new ArrayList<>()); b.add("x"); return 0; }
                int setOnOpenCopy() { Open o = open.copy(); o.set(new ArrayList<>()); o.l.add("x"); return 0; }
                int setThenAdd() { Box b = box.copy(); b.set(new ArrayList<>()); b.add("x"); return 0; }
                int countOnCopy() { Box b = box.copy(); b.count(); return b.n; }
                void addOnCopy() { Box b = box.copy(); b.add("x"); }
                void sinkCopy() { Box b = box.copy(); sink.take(b); }
            }
            """;

    @Test
    public void defaultMode() {
        assertEquals("countOnCopy=NM addOnCopy=M sinkCopy=M ", run("countOnCopy", "addOnCopy", "sinkCopy"));
    }

    @Test
    public void reassignedField() {
        assertEquals("assignOnCopy=NM assignOnAlias=M assignOneOfTwo=NM assignOneOfTwoAddOther=M ",
                run("assignOnCopy", "assignOnAlias", "assignOneOfTwo", "assignOneOfTwoAddOther"));
    }

    @Test
    public void setterReplacingTheSharedField() {
        assertEquals("setOnCopy=NM setThenAdd=NM maybeSetOnCopy=M trySetOnCopy=M setOnOpenCopy=M ",
                run("setOnCopy", "setThenAdd", "maybeSetOnCopy", "trySetOnCopy", "setOnOpenCopy"));
    }

    // #263: the same with the reachability pass, which takes only what a constructor's body modifies at a 'new'; the
    // copy holds the receiver's field ('new Box(l)'), and what is done to the copy reaches it
    @Test
    public void reachability() {
        String[] all = {"countOnCopy", "addOnCopy", "sinkCopy", "assignOnCopy", "assignOnAlias", "assignOneOfTwo",
                "assignOneOfTwoAddOther", "setOnCopy", "setThenAdd", "maybeSetOnCopy", "trySetOnCopy", "setOnOpenCopy"};
        reach = true;
        // assignOneOfTwo: modified, as before #263 (when all twelve were): the engine's summary of it has this.two
        assertEquals("countOnCopy=NM addOnCopy=M sinkCopy=M assignOnCopy=NM assignOnAlias=M assignOneOfTwo=M"
                     + " assignOneOfTwoAddOther=M setOnCopy=NM setThenAdd=NM maybeSetOnCopy=M trySetOnCopy=M"
                     + " setOnOpenCopy=M ", run(all));
    }

    private boolean reach;

    private String run(String... methods) {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(reach).build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String m : methods) {
            sb.append(m).append('=').append(X.methodStream().filter(mi -> mi.name().equals(m)).findFirst().orElseThrow().isNonModifying() ? "NM" : "M").append(' ');
        }
        return sb.toString();
    }
}
