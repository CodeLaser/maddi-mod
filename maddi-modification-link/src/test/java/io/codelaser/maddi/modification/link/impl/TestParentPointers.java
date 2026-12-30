package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.link.impl.idgraph.IdGraph;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * CodeLaser/maddi-mod#209: a tree whose nodes point both ways, children in an array and a parent, all through getters and
 * setters. After 'row.add(cell)', 'cell.parent' is 'row', and names went round: 'row.children[row.children[row.count].block.
 * parent.count].block.parent...'. With OWNERNAMES=all one variable was written with hundreds of thousands of links; OWNERSFACTSONCE
 * (in the summary of 'add') and ACYCLICNAMES (in the expansion of a group's names) prevent it. The largest number of links written
 * for one variable, and the work, on 2026-12-30:
 * <pre>
 *                            both off                       both on
 *   normalize  OWNERNAMES    184,658  ceiling (10M)            321  3,286,742
 *              default            95  122,374                   17     12,821
 *   terminate  OWNERNAMES    362,424  given up               1,715    214,099
 *              default           108   43,107                   32     13,986
 * </pre>
 */
public class TestParentPointers extends CommonTest {

    private static final String INPUT = """
            package %s;
            import java.util.*;
            class X {
            static class Block {
                private Container parent; private int end; private Doc document;
                Container getParent() { return parent; }
                    void setDocument(Doc d) { document = d; }
                void setParent(Container p) { parent = p; }
                int getEnd() { return end; }
                void setEnd(int e) { end = e; }
                void updateEnd(int e) {
                    Container p = getParent();
                    while (p != null) { if (e > p.getEnd()) p.setEnd(e); p = p.getParent(); }
                }
            }
            static class Blank extends Block { }
            static class Wrapper { final Block block; final int kind; Wrapper(Block b) { block = b; kind = b.getEnd(); } }
            static class Container extends Block {
                private Wrapper[] children = new Wrapper[0];
                private int count;
                int getCount() { return count; }
                void setCount(int c) { count = c; }
                Block lastChild() {
                    Wrapper[] c = children; int index = getCount() - 1;
                    if (index < c.length) return c[index].block; else return null;
                }
                void add(Block item) {
                    if (item.getParent() != null) throw new IllegalArgumentException();
                    if (getCount() == children.length) grow();
                    children[getCount()] = new Wrapper(item);
                    setCount(getCount() + 1);
                    item.setParent(this);
                    updateEnd(item.getEnd());
                }
                private void grow() {
                    if (children.length == 0) { children = new Wrapper[4]; }
                    else {
                        Wrapper[] n = new Wrapper[children.length * 2];
                        System.arraycopy(children, 0, n, 0, getCount());
                        children = n;
                    }
                }
                void insert(int index, Block item) {
                    if (item.getParent() != null) throw new IllegalArgumentException();
                    if (getCount() == children.length) grow();
                    if (index < getCount()) System.arraycopy(children, index, children, index + 1, getCount() - index);
                    children[index] = new Wrapper(item);
                    setCount(getCount() + 1);
                    item.setParent(this);
                }
                void removeAt(int index) {
                    setCount(getCount() - 1);
                    Block item = children[index].block;
                    item.setParent(null);
                    if (index < getCount()) System.arraycopy(children, index + 1, children, index, getCount() - index);
                    children[getCount()] = null;
                }
                Block get(int index) {
                    Wrapper[] a = children;
                    if (index >= a.length || index >= getCount()) { return null; }
                    return a[index].block;
                }
            }
            static class Doc extends Container { }
            static class Cell extends Container { private int column; int getColumn() { return column; } void setColumn(int c) { column = c; } }
            static class Row extends Container { }
            static class Slice { private Cell current; Cell getCurrent() { return current; } void setCurrent(Cell c) { current = c; } }
            static class Table extends Container {
                void normalize() {
                    if (getCount() == 0) return;
                    int max = 0;
                    Row header = (Row) get(0);
                    if (header != null) max = header.getCount();
                    for (int i = 0; i < getCount(); i++) {
                        if (get(i) instanceof Row row) {
                            for (int j = row.getCount(); j < max; j++) { row.add(new Cell()); }
                            for (int j = max; j < row.getCount(); j++) { row.removeAt(j); }
                        }
                    }
                }
            }
            static void terminate(List<Slice> columns, Table table, boolean last) {
                Row currentRow = null;
                for (int i = 0; i < columns.size(); i++) {
                    Slice slice = columns.get(i);
                    if (slice.getCurrent() != null) {
                        if (currentRow == null) currentRow = new Row();
                        if (slice.getCurrent().getParent() == null) { currentRow.add(slice.getCurrent()); }
                        if (last) slice.setCurrent(null);
                    }
                }
                if (currentRow != null) table.add(currentRow);
            }
                static void throughParent(Table table, Cell cell, Doc doc) {
                    table.add(cell);
                    cell.getParent().setDocument(doc);
                }
                static class Pair { Block a; Block b; }
                static class Holder { Block p; }
                static class Edge { Block source; }
                static class Node { final List<Block> sources = new ArrayList<>();
                    void change(Edge edge, Block value) { sources.add(value); edge.source = value; } }
                static void either(boolean c, Holder x, Pair y) { x.p = c ? y.a : y.b; }
            }
            """;

    private record Outcome(MethodLinkedVariables mlv, long work, boolean tripped, int mostLinks) {
    }

    // the callees first, as the analyzer does
    private static final List<String> ORDER = List.of("grow", "updateEnd", "lastChild", "get", "add", "insert", "removeAt",
            "normalize", "terminate", "throughParent", "either", "change");

    private Map<String, Outcome> compute(String pkg, String ownerNames, boolean rules) {
        String ownerNamesBefore = WriteLinksAndModification.ownerNames;
        boolean ownersFactsBefore = ExportCollapse.OWNERS_FACTS_ONCE;
        boolean acyclicBefore = IdGraph.acyclicNames;
        WriteLinksAndModification.ownerNames = ownerNames;
        ExportCollapse.OWNERS_FACTS_ONCE = rules;
        IdGraph.acyclicNames = rules;
        try {
            TypeInfo X = javaInspector.parse(pkg + ".X", INPUT.formatted(pkg));
            new PrepAnalyzer(runtime).doPrimaryType(X);
            LinkComputerImpl linkComputer = new LinkComputerImpl(javaInspector,
                    new LinkComputer.Options.Builder().setRecurse(true).setTrackObjectCreations(true).build());
            linkComputer.recordWork();
            Map<String, Outcome> outcomes = new HashMap<>();
            for (String name : ORDER) {
                MethodInfo method = X.recursiveSubTypeStream().flatMap(TypeInfo::methodStream)
                        .filter(m -> name.equals(m.name())).findFirst().orElseThrow();
                MethodLinkedVariables done = method.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                        MethodLinkedVariablesImpl.class);
                MethodLinkedVariables mlv = done != null ? done : linkComputer.doMethod(method);
                LinkComputerImpl.WorkOf workOf = linkComputer.workOf().get(method.fullyQualifiedName());
                int[] most = {0};
                method.methodBody().visit(e -> {
                    if (e instanceof io.codelaser.maddi.cst.api.statement.Statement s && VariableDataImpl.of(s) != null) {
                        VariableDataImpl.of(s).variableInfoStream().filter(vi -> vi.linkedVariables() != null)
                                .forEach(vi -> most[0] = Math.max(most[0], vi.linkedVariables().size()));
                    }
                    return true;
                });
                outcomes.put(name, new Outcome(mlv, workOf == null ? 0 : workOf.work(), workOf != null && workOf.tripped(),
                        most[0]));
            }
            return outcomes;
        } finally {
            WriteLinksAndModification.ownerNames = ownerNamesBefore;
            ExportCollapse.OWNERS_FACTS_ONCE = ownersFactsBefore;
            IdGraph.acyclicNames = acyclicBefore;
        }
    }

    private static void atMost(int links, long work, Outcome outcome) {
        assertFalse(outcome.tripped, "reached the ceiling");
        assertTrue(outcome.mostLinks <= links, "links " + outcome.mostLinks + ", at most " + links);
        assertTrue(outcome.work <= work, "work " + outcome.work + ", at most " + work);
    }

    @DisplayName("the names of a tree that points both ways do not go round")
    @Test
    public void size() {
        Map<String, Outcome> all = compute("all", "all", true);
        atMost(350, 3_620_000, all.get("normalize"));
        atMost(1_890, 236_000, all.get("terminate"));
        Map<String, Outcome> off = compute("off", null, true);
        atMost(20, 14_200, off.get("normalize"));
        atMost(36, 15_400, off.get("terminate"));
    }

    @DisplayName("what the caller needs stays in the summary")
    @Test
    public void nothingHidden() {
        for (String ownerNames : new String[]{null, "all"}) {
            Map<String, Outcome> without = compute("w" + ownerNames, ownerNames, false);
            Map<String, Outcome> with = compute("x" + ownerNames, ownerNames, true);
            for (String name : List.of("add", "insert", "removeAt", "throughParent", "either")) {
                assertEquals(modified(without.get(name)), modified(with.get(name)), name + ", OWNERNAMES=" + ownerNames);
            }
            String add = with.get("add").mlv.toString();
            assertTrue(add.contains("0:item.parent*←this*"), add);
            // the table is modified through its new child, and the document ends up in it
            MethodLinkedVariables through = with.get("throughParent").mlv;
            assertTrue(through.modified().stream().anyMatch(v -> "table".equals(v.simpleName())), through.toString());
            assertTrue(through.toString().contains("table") && through.toString().contains("2:doc"), through.toString());
            // the edge shares 'value' with the node: its own links have to say so (fernflower's Statement.changeEdgeNode)
            String change = with.get("change").mlv.ofParameters().getFirst().toString();
            assertEquals(without.get("change").mlv.ofParameters().getFirst().toString(), change);
            assertTrue(change.contains("0:edge.source∈this.sources.§es"), change);
            // each of two alternatives stays
            String either = with.get("either").mlv.toString();
            assertEquals(without.get("either").mlv.toString().replace("w" + ownerNames, "x" + ownerNames), either);
            assertTrue(either.contains("2:y.a") && either.contains("2:y.b"), either);
        }
    }

    private static List<String> modified(Outcome outcome) {
        return outcome.mlv.modified().stream().map(v -> v.toString().replaceAll("\\b[wx](null|all)\\.", "")).sorted().toList();
    }
}
