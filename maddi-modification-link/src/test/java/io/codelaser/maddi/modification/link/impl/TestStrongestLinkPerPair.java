package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.variable.LinkNature;
import io.codelaser.maddi.modification.prepwork.variable.Links;
import io.codelaser.maddi.modification.prepwork.variable.impl.LinksImpl;

/*
 CodeLaser/maddi-mod#294. One branch can have two links on a pair, from two groups that hold the same slot; the merge
 into the statement keeps one per pair. It kept the first: in fernflower's SSAConstructorSparseEx.processExprent the
 '∩' between a parameter's array and a field's content, and not the '~' that makes the parameter dependent.
 */
public class TestStrongestLinkPerPair extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.List;
            class X {
                static void method(List<Object> a, List<Object> b, List<Object> c) { }
            }
            """;

    @DisplayName("the nature that implies the other is kept, in either order")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        LinkNature overlap = LinkNatureImpl.OBJECT_GRAPH_OVERLAPS;
        LinkNature shares = LinkNatureImpl.SHARES_ELEMENTS;
        assertEquals("0:a~1:b,0:a∩2:c", merged(X, overlap, shares).toString());
        assertEquals("0:a~1:b,0:a∩2:c", merged(X, shares, overlap).toString());
    }

    @DisplayName("neither implies the other: the first")
    @Test
    public void unrelated() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        assertEquals("0:a←1:b,0:a∩2:c",
                merged(X, LinkNatureImpl.IS_ASSIGNED_FROM, LinkNatureImpl.IS_ASSIGNED_TO).toString());
    }

    @DisplayName("across branches the first is kept: '~' in one and '⊆' in the other is not '⊆'")
    @Test
    public void twoBranches() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        Links.Builder collect = new LinksImpl.Builder(parameter(X, 0));
        LinkComputerImpl.SourceMethodComputer.addAlternative(collect, links(X, LinkNatureImpl.SHARES_ELEMENTS));
        LinkComputerImpl.SourceMethodComputer.addAlternative(collect, links(X, LinkNatureImpl.IS_SUBSET_OF));
        assertEquals("0:a~1:b", collect.build().toString());
    }

    private static Links links(TypeInfo X, LinkNature nature) {
        return new LinksImpl.Builder(parameter(X, 0)).add(nature, parameter(X, 1)).build();
    }

    // one branch with 'first' and 'second' on the pair a, b, merged into a statement that has no links yet
    private static Links merged(TypeInfo X, LinkNature first, LinkNature second) {
        Links branch = new LinksImpl.Builder(parameter(X, 0))
                .add(first, parameter(X, 1))
                .add(LinkNatureImpl.OBJECT_GRAPH_OVERLAPS, parameter(X, 2))
                .add(second, parameter(X, 1))
                .build();
        Links.Builder collect = new LinksImpl.Builder(parameter(X, 0));
        LinkComputerImpl.SourceMethodComputer.addAlternative(collect, branch);
        return collect.build();
    }

    private static ParameterInfo parameter(TypeInfo X, int index) {
        return X.findUniqueMethod("method", 3).parameters().get(index);
    }
}
