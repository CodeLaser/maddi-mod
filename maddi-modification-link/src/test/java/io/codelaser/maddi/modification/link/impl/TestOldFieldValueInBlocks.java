package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * CodeLaser/maddi-mod#307: as {@link TestOldFieldValue}, with the local declared in a block, a branch or a try (guava's
 * {@code ExecutionSequencer}), and without a local: {@code list.add(t); list = new ArrayList<>()}.
 */
public class TestOldFieldValueInBlocks extends CommonTest {

    @Language("java")
    private static final String INPUT = """
                package PACKAGE;
                import java.util.*;
                class X {
                    static class T { int i; }
                    static class Q { T nt; Thread thread; }
                    static class Seq { Q latest = new Q(); }
                    Seq seq; T task; Thread submitting;
                    void top(T t) { Q s = seq.latest; seq = null; s.nt = t; }
                    void block(T t) { { Q s = seq.latest; seq = null; s.nt = t; } }
                    void inIf(T t, boolean b) { if (b) { Q s = seq.latest; seq = null; s.nt = t; } }
                    void topIf(T t, boolean b) { Q s = seq.latest; if (b) { seq = null; s.nt = t; } }
                    void topIfElse(T t, boolean b) { Q s = seq.latest; if (b) { seq = null; s.nt = t; } else { this.task = t; } }
                    void blockIfElse(T t, boolean b) { { Q s = seq.latest; if (b) { seq = null; s.nt = t; } else { this.task = t; } } }
                    void inTry(T t) { try { Q s = seq.latest; seq = null; s.nt = t; } finally { submitting = null; } }
                    void noLocal(T t) { seq.latest.nt = t; seq = null; }
                    void clearedAfter(T t) { { Q s = seq.latest; s.nt = t; } seq = null; }
                    void ifThenStore(T t, boolean b) { Q s = seq.latest; if (b) { seq = null; } s.nt = t; }
                    T returnInBlock(boolean b) { if (b) { Q s = seq.latest; seq = null; return s.nt; } return null; }
                    void loop(T t, int n) { for (int i = 0; i < n; i++) { Q s = seq.latest; seq = new Seq(); s.nt = t; } }
                    void newLocal(T t, boolean b) { if (b) { Q s = seq.latest; s = new Q(); seq = null; s.nt = t; } }
                    List<T> list = new ArrayList<>();
                    void intoList(T t) { list.add(t); list = new ArrayList<>(); }
                    void intoListLocal(T t) { List<T> l = list; list = new ArrayList<>(); l.add(t); }
                    void fieldItself(T t) { task = t; task = null; }
                    void ownObject(T t) { seq = new Seq(); seq.latest.nt = t; seq = null; }
                    void ofParam(Seq p, T t) { p.latest.nt = t; p.latest = null; }
                    void clearedInIf(T t, boolean b) { seq.latest.nt = t; if (b) { seq = null; } }
                    void overwritten(T t) { seq.latest.nt = t; seq.latest.nt = null; seq = null; }
                    void guava(T t) { try { Q s = seq.latest; if (s.thread == submitting) { seq = null; s.nt = t; } else { this.task = t; } } finally { submitting = null; } }
                    void guavaNoAssign(T t) { try { Q s = seq.latest; if (s.thread == submitting) { s.nt = t; } else { this.task = t; } } finally { submitting = null; } }
                }
                """;

    private final boolean before = LinkComputerImpl.oldFieldValue;

    @AfterEach
    public void reset() {
        LinkComputerImpl.oldFieldValue = before;
    }

    private String summaries(String pkg, boolean on) {
        LinkComputerImpl.oldFieldValue = on;
        TypeInfo X = javaInspector.parse(pkg + ".X", INPUT.replace("PACKAGE", pkg));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        LinkComputer linkComputer = new LinkComputerImpl(javaInspector);
        return X.methods().stream().filter(m -> !m.isConstructor())
                .map(m -> m.name() + " " + linkComputer.doMethod(m) + "\n").collect(Collectors.joining());
    }

    @DisplayName("the field's name stands for its old value as well")
    @Test
    public void on() {
        assertEquals("""
                top [0:t→this.seq.latest*.nt] --> -
                block [0:t→this.seq.latest*.nt] --> -
                inIf [0:t→this.seq.latest*.nt, -] --> -
                topIf [0:t→this.seq.latest*.nt, -] --> -
                topIfElse [0:t→this*.task,0:t→this.seq.latest*.nt, -] --> -
                blockIfElse [0:t→this*.task,0:t→this.seq.latest*.nt, -] --> -
                inTry [0:t→this.seq.latest*.nt] --> -
                noLocal [0:t→this.seq.latest*.nt] --> -
                clearedAfter [0:t→this.seq.latest*.nt] --> -
                ifThenStore [0:t→this.seq.latest*.nt, -] --> -
                returnInBlock [-] --> returnInBlock←this*.seq.latest.nt
                loop [0:t→this.seq.latest*.nt, -] --> -
                newLocal [-, -] --> -
                intoList [0:t∈this.list*.§es] --> -
                intoListLocal [0:t∈this.list*.§es] --> -
                fieldItself [-] --> -
                ownObject [-] --> -
                ofParam [0:p.latest*←$_ce0, 1:t→0:p.latest*.nt] --> -
                clearedInIf [0:t→this.seq.latest*.nt, -] --> -
                overwritten [-] --> -
                guava [0:t→this*.task,0:t→this.seq.latest*.nt] --> -
                guavaNoAssign [0:t→this.seq.latest*.nt,0:t→this*.task] --> -
                """, summaries("a.b", true));
    }

    @DisplayName("without it, the links through the old value are lost")
    @Test
    public void off() {
        assertEquals("""
                top [-] --> -
                block [-] --> -
                inIf [-, -] --> -
                topIf [-, -] --> -
                topIfElse [0:t→this*.task, -] --> -
                blockIfElse [0:t→this*.task, -] --> -
                inTry [-] --> -
                noLocal [-] --> -
                clearedAfter [-] --> -
                ifThenStore [0:t→this.seq.latest*.nt, -] --> -
                returnInBlock [-] --> -
                loop [-, -] --> -
                newLocal [-, -] --> -
                intoList [-] --> -
                intoListLocal [-] --> -
                fieldItself [-] --> -
                ownObject [-] --> -
                ofParam [0:p.latest*←$_ce0, -] --> -
                clearedInIf [0:t→this.seq.latest*.nt, -] --> -
                overwritten [-] --> -
                guava [0:t→this*.task,0:t→this.seq.latest*.nt] --> -
                guavaNoAssign [0:t→this.seq.latest*.nt,0:t→this*.task] --> -
                """, summaries("a.c", false));
    }
}
