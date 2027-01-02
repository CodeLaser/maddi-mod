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
import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * CodeLaser/maddi-mod#350: an object in the field of a holder, the holder in an array or a list and read back from
 * it: a modification of the object through what was read back is one of the object.
 */
public class TestHolderReadBack extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            class X {
                static class Container {
                    final List<String> children = new ArrayList<>();
                    void removeFirst() { children.remove(0); }
                    int size() { return children.size(); }
                }
                static class Item {
                    final Container container;
                    int count;
                    Item(Container c) { container = c; }
                    Container getContainer() { return container; }
                }
                static class Two { final Container first, second; Two(Container a, Container b) { first = a; second = b; } }
                static class Slot { Container c; Slot(Container c) { this.c = c; } }
                static void modSameConstant(Container d) {
                    Item[] items = new Item[4]; items[0] = new Item(d); items[0].container.removeFirst();
                }
                static void modSameVariable(Container d, int k) {
                    Item[] items = new Item[4]; items[k] = new Item(d); items[k].container.removeFirst();
                }
                static void modOtherIndex(Container d, int k) {
                    Item[] items = new Item[4]; items[0] = new Item(d); items[k].container.removeFirst();
                }
                static void modConstantRead(Container d, int k) {
                    Item[] items = new Item[4]; items[k] = new Item(d); items[0].container.removeFirst();
                }
                static void modList(Container d) {
                    List<Item> items = new ArrayList<>(); items.add(new Item(d)); items.get(0).container.removeFirst();
                }
                static void modListLocal(Container d) {
                    List<Item> items = new ArrayList<>(); items.add(new Item(d)); Item i = items.get(0); i.container.removeFirst();
                }
                static void modListLoop(Container d) {
                    List<Item> items = new ArrayList<>(); items.add(new Item(d)); for (Item i : items) i.container.removeFirst();
                }
                static void modNoHolder(Container d, int k) {
                    Container[] items = new Container[4]; items[0] = d; items[k].removeFirst();
                }
                static void modNoHolderList(Container d) {
                    List<Container> items = new ArrayList<>(); items.add(d); items.get(0).removeFirst();
                }
                static void modStack(Container d) {
                    Item[] stack = new Item[10]; int count = 0;
                    stack[count++] = new Item(d);
                    while (count > 0) { stack[count - 1].container.removeFirst(); count--; }
                }
                static void modGetter(Container d) {
                    List<Item> items = new ArrayList<>(); items.add(new Item(d)); items.get(0).getContainer().removeFirst();
                }
                static void modGetterArray(Container d, int k) {
                    Item[] items = new Item[4]; items[0] = new Item(d); items[k].getContainer().removeFirst();
                }
                static void modArgument(Container d) {
                    List<Item> items = new ArrayList<>(); items.add(new Item(d)); clear(items.get(0).container);
                }
                static void modInner(Container d, int k) {
                    Item[] items = new Item[4]; items[0] = new Item(d); items[k].container.children.clear();
                }
                static void modNamedHolder(Container d) {
                    List<Item> items = new ArrayList<>(); Item h = new Item(d); items.add(h); items.get(0).container.removeFirst();
                }
                static void modDeque(Container d) {
                    Deque<Item> items = new ArrayDeque<>(); items.push(new Item(d)); items.peek().container.removeFirst();
                }
                static void modMap(Container d) {
                    Map<String, Item> items = new HashMap<>(); items.put("a", new Item(d)); items.get("a").container.removeFirst();
                }
                static void modArrayInitializer(Container d, int k) {
                    Item[] items = { new Item(d) }; items[k].container.removeFirst();
                }
                static void clear(Container c) { c.removeFirst(); }
                static void okOtherField(Container d, Container e) {
                    List<Two> l = new ArrayList<>(); l.add(new Two(d, e)); l.get(0).second.removeFirst();
                }
                static void okOtherFieldArray(Container d, Container e, int k) {
                    Two[] l = new Two[3]; l[0] = new Two(d, e); l[k].second.removeFirst();
                }
                static void okOtherList(Container d, Container e) {
                    List<Item> a = new ArrayList<>(); List<Item> b = new ArrayList<>();
                    a.add(new Item(d)); b.add(new Item(e)); b.get(0).container.removeFirst();
                }
                static void okMutableFieldReplaced(Container d, int k) {
                    Slot[] l = new Slot[3]; l[0] = new Slot(d); l[k].c = new Container();
                }
                static int okArrayReads(Container d, int k) {
                    Item[] items = new Item[4]; items[0] = new Item(d); return items[k].container.size();
                }
                static int okListReads(Container d) {
                    List<Item> items = new ArrayList<>(); items.add(new Item(d)); return items.get(0).container.size();
                }
                static void okHolderItself(Container d) {
                    List<Item> items = new ArrayList<>(); items.add(new Item(d)); items.get(0).count = 3;
                }
                static void okHolderItselfArray(Container d, int k) {
                    Item[] items = new Item[4]; items[0] = new Item(d); items[k].count = 3;
                }
                static void okListItself(Container d) {
                    List<Item> items = new ArrayList<>(); items.add(new Item(d)); items.remove(0);
                }
            }
            """;

    @DisplayName("what is read back from an array or a list is what was stored")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                .setModificationViaReachability(true).build()).analyze(ao);
        // not yet: the links say nothing of an object made inside an array initializer, '{ new Item(d) }'
        assertEquals("modArrayInitializer", X.methods().stream().filter(m -> m.name().matches("(ok|mod)[A-Z].*"))
                .filter(m -> m.name().startsWith("ok") != m.parameters().getFirst().isUnmodified())
                .map(MethodInfo::name).sorted().collect(Collectors.joining(", ")));
    }
}
