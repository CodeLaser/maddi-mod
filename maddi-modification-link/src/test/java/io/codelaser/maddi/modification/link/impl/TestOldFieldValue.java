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
 * CodeLaser/maddi-mod#307: what is stored in the object a field held, through a local, stays in the summary when the field gets
 * another value, before or after the store.
 */
public class TestOldFieldValue extends CommonTest {

    @Language("java")
    private static final String INPUT = """
                package PACKAGE;
                class X {
                    static class T { int i; }
                    static class Q { T nt; }
                    static class Seq { Q latest = new Q(); }
                    Seq seq; Q q;
                    void plain(T t) { Q s = seq.latest; s.nt = t; }
                    void nullAfter(T t) { Q s = seq.latest; s.nt = t; seq = null; }
                    void nullBefore(T t) { Q s = seq.latest; seq = null; s.nt = t; }
                    void newBefore(T t) { Q s = seq.latest; seq = new Seq(); s.nt = t; }
                    void direct(T t) { Q s = q; q = null; s.nt = t; }
                    void directAfter(T t) { Q s = q; s.nt = t; q = null; }
                    void swap(T t, Q r) { Q s = q; q = r; s.nt = t; }
                    void modifyOld() { Q s = q; q = null; s.nt = null; }
                    void modifyOldAfter() { Q s = q; s.nt = null; q = null; }
                    Q returnOld() { Q s = q; q = null; return s; }
                    T returnPart() { Q s = seq.latest; seq = null; return s.nt; }
                    void viaSecond(T t) { Q s = q; Q r = s; q = null; r.nt = t; }
                    void branch(T t, boolean b) { Q s = q; if (b) { q = null; } s.nt = t; }
                    void otherField(T t, Q r) { Q s = q; q = r; r.nt = t; }
                    int[] data;
                    int swapLocals(X o) { int[] a = o.data; int[] b = data; if (data.length > a.length) { b = a; a = data; } return a[0] - b[0]; }
                    void localOnly(T t) { Q s = new Q(); s.nt = t; q = null; }
                    void reassignedLocal(T t, Q r) { Q s = q; q = null; s = new Q(); s.nt = t; }
                    void param(Q p, T t) { Q s = p; p = null; s.nt = t; }
                    void paramField(Seq p, T t) { Q s = p.latest; p.latest = null; s.nt = t; }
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
                plain [0:t→this.seq.latest*.nt] --> -
                nullAfter [0:t→this.seq.latest*.nt] --> -
                nullBefore [0:t→this.seq.latest*.nt] --> -
                newBefore [0:t→this.seq.latest*.nt] --> -
                direct [0:t→this.q*.nt] --> -
                directAfter [0:t→this.q*.nt] --> -
                swap [0:t→this.q*.nt, 1:r*→this.q*] --> -
                modifyOld [] --> -
                modifyOldAfter [] --> -
                returnOld [] --> returnOld←this*.q
                returnPart [] --> returnPart←this*.seq.latest.nt
                viaSecond [0:t→this.q*.nt] --> -
                branch [0:t→this.q*.nt, -] --> -
                otherField [0:t→1:r*.nt, 1:r*.nt←0:t,1:r*→this.q*] --> -
                swapLocals [0:o.data~this.data,0:o.data∋this.data[0],0:o.data[0]∈this.data,0:o.data[0]∈0:o.data] --> -
                localOnly [-] --> -
                reassignedLocal [-, -] --> -
                param [0:p*.nt←1:t, 1:t→0:p*.nt] --> -
                paramField [0:p.latest*←$_ce0, 1:t→0:p.latest*.nt] --> -
                """, summaries("a.b", true));
    }

    @DisplayName("without it, the links through the old value are lost")
    @Test
    public void off() {
        assertEquals("""
                plain [0:t→this.seq.latest*.nt] --> -
                nullAfter [-] --> -
                nullBefore [-] --> -
                newBefore [-] --> -
                direct [-] --> -
                directAfter [-] --> -
                swap [-, 1:r*→this.q*] --> -
                modifyOld [] --> -
                modifyOldAfter [] --> -
                returnOld [] --> returnOld←this*.q
                returnPart [] --> -
                viaSecond [-] --> -
                branch [0:t→this.q*.nt, -] --> -
                otherField [0:t→1:r*.nt, 1:r*.nt←0:t,1:r*→this.q*] --> -
                swapLocals [0:o.data~this.data,0:o.data∋this.data[0],0:o.data[0]∈this.data,0:o.data[0]∈0:o.data] --> -
                localOnly [-] --> -
                reassignedLocal [-, -] --> -
                param [0:p*.nt←1:t, 1:t→0:p*.nt] --> -
                paramField [0:p.latest*←$_ce0, -] --> -
                """, summaries("a.c", false));
    }
}
