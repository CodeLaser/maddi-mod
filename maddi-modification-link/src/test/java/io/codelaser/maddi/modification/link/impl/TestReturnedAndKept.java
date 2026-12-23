package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * CodeLaser/maddi-mod#306: 'T apply(T t) { seen.add(t); return t; }' has t \@Independent(hc=true, dependentReturnValue=true). The
 * shallow summary of the abstract method it implements kept the link to the result and lost the one into the object
 * (vavr's API.Match.of).
 */
public class TestReturnedAndKept extends CommonTest {

    private final boolean before = ShallowMethodLinkComputer.hcBesideReturned;

    @AfterEach
    public void reset() {
        ShallowMethodLinkComputer.hcBesideReturned = before;
    }

    private String summary(String pkg, int level) {
        TypeInfo X = javaInspector.parse(pkg + ".X", """
                package PACKAGE;
                class X {
                    interface Case<T> { T apply(T t); }
                }
                """.replace("PACKAGE", pkg));
        new PrepAnalyzer(runtime).doPrimaryType(X);
        MethodInfo apply = X.findSubType("Case").findUniqueMethod("apply", 1);
        // what the analyzer computes from the implementations: the level, and 'returned'
        apply.parameters().getFirst().analysis().set(PropertyImpl.INDEPENDENT_PARAMETER,
                new ValueImpl.IndependentImpl(level, Map.of(-1, 0), List.of()));
        LinkComputer linkComputer = new LinkComputerImpl(javaInspector);
        return String.valueOf(linkComputer.doMethodShallow(apply));
    }

    @DisplayName("returned and kept: both links")
    @Test
    public void both() {
        ShallowMethodLinkComputer.hcBesideReturned = true;
        assertEquals("[0:t→this*.§t] --> apply←this*.§t", summary("a.b", 1));
    }

    @DisplayName("without it, the link into the object is lost")
    @Test
    public void lost() {
        ShallowMethodLinkComputer.hcBesideReturned = false;
        assertEquals("[-] --> apply←this*.§t", summary("a.c", 1));
    }

    @DisplayName("only returned: no link into the object")
    @Test
    public void returnedOnly() {
        ShallowMethodLinkComputer.hcBesideReturned = true;
        assertEquals("[-] --> apply←this*.§t", summary("a.d", 0));
    }
}
