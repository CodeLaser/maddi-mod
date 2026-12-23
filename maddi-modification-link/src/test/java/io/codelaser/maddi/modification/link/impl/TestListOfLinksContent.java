package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.variable.Links;
import io.codelaser.maddi.modification.prepwork.variable.impl.LinksImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** CodeLaser/maddi-mod#285: two lists of argument links with the same primaries and other links are not the same content. */
public class TestListOfLinksContent extends CommonTest {

    private final boolean before = ExpressionVisitor.ARGUMENT_LINKS_UNRECORDED;

    @AfterEach
    public void reset() {
        ExpressionVisitor.ARGUMENT_LINKS_UNRECORDED = before;
    }

    @DisplayName("equal by primary, different by content")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", """
                package a.b;
                class X { void m(Object a, Object b) { } }
                """);
        MethodInfo m = X.findUniqueMethod("m", 2);
        ParameterInfo a = m.parameters().get(0);
        ParameterInfo b = m.parameters().get(1);
        Links none = new LinksImpl.Builder(a).build();
        Links toB = new LinksImpl.Builder(a).add(LinkNatureImpl.IS_ASSIGNED_FROM, b).build();
        LinkComputerImpl.ListOfLinksImpl l1 = new LinkComputerImpl.ListOfLinksImpl(List.of(none));
        LinkComputerImpl.ListOfLinksImpl l2 = new LinkComputerImpl.ListOfLinksImpl(List.of(toB));
        assertEquals(l1, l2);
        ExpressionVisitor.ARGUMENT_LINKS_UNRECORDED = true;
        assertFalse(l1.sameContent(l2));
        assertTrue(l2.sameContent(new LinkComputerImpl.ListOfLinksImpl(List.of(toB))));
        ExpressionVisitor.ARGUMENT_LINKS_UNRECORDED = false;
        assertTrue(l1.sameContent(l2));
    }
}
