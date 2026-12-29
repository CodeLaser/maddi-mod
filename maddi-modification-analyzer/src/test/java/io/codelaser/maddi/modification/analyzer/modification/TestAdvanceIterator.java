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
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.link.impl.Gate;

/**
 * CodeLaser/maddi-mod#332, guava's {@code ImmutableCollection.asList}: {@code iterator().next()} modifies the iterator;
 * it modifies the collection only when what {@code next()} modifies is the collection's too.
 */
public class TestAdvanceIterator extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            class X {
                static class Item { int i; void touch() { i++; } }

                // the iterator's own position
                static abstract class PosIt<E> { abstract boolean hasNext(); abstract E next(); }
                static class IndexIt<E> extends PosIt<E> {
                    final E[] es; int position;
                    IndexIt(E[] es) { this.es = es; }
                    boolean hasNext() { return position < es.length; }
                    E next() { return es[position++]; }
                }
                static abstract class PosColl<E> {
                    abstract PosIt<E> iterator();
                    E okFirst() { return iterator().next(); }
                    E okFirstLocal() { PosIt<E> it = iterator(); return it.next(); }
                    int okCount() { int n = 0; PosIt<E> it = iterator(); while (it.hasNext()) { it.next(); n++; } return n; }
                }
                static class PosArray<E> extends PosColl<E> {
                    final E[] es;
                    PosArray(E[] es) { this.es = es; }
                    PosIt<E> iterator() { return new IndexIt<>(es); }
                }
                static class ItemColl {
                    final Item[] es = { new Item() };
                    PosIt<Item> iterator() { return new IndexIt<>(es); }
                    int okRead() { return iterator().next().i; }
                    void modElement() { iterator().next().touch(); }
                    void modElementLocal() { Item item = iterator().next(); item.touch(); }
                    void modElementLoop() { PosIt<Item> it = iterator(); while (it.hasNext()) { Item item = it.next(); item.touch(); } }
                    void modElementOfLocal() { PosIt<Item> it = iterator(); it.next().touch(); }
                    void modElementArgument() { touchIt(iterator().next()); }
                    void modElementLocalArgument() { Item item = iterator().next(); touchIt(item); }
                    void modElementField() { iterator().next().i = 3; }
                    void modElementLocalField() { Item item = iterator().next(); item.i = 3; }
                    void modElementHelper() { touchFirst(iterator()); }
                    void modElementTwoLocals() { Item a = iterator().next(); Item b = a; b.touch(); }
                    int okCountLocal() { PosIt<Item> it = new IndexIt<>(es); return it.next().i; }
                    static int countAll(PosIt<Item> it) { int n = 0; while (it.hasNext()) { it.next(); n++; } return n; }
                    int okCountHelper() { return countAll(iterator()); }
                    void okOther() { PosIt<Item> it = new IndexIt<>(new Item[] { new Item() }); it.next().touch(); }
                    void modElementHelperLocal() { PosIt<Item> it = iterator(); touchFirst(it); }
                    static void touchIt(Item item) { item.touch(); }
                    static void touchFirst(PosIt<Item> it) { it.next().touch(); }
                }

                // the same with an abstract iterator()
                static abstract class AbstractItems {
                    abstract PosIt<Item> iterator();
                    int okRead() { return iterator().next().i; }
                    void modElement() { iterator().next().touch(); }
                    void modElementLocal() { Item item = iterator().next(); item.touch(); }
                    void modElementLoop() { PosIt<Item> it = iterator(); while (it.hasNext()) { Item item = it.next(); item.touch(); } }
                    void modElementArgument() { ItemColl.touchIt(iterator().next()); }
                    void modElementHelper() { ItemColl.touchFirst(iterator()); }
                    void modElementHelperLocal() { PosIt<Item> it = iterator(); ItemColl.touchFirst(it); }
                    int okCountHelper() { return ItemColl.countAll(iterator()); }
                    void modElementAssigned() { PosIt<Item> it = iterator(); Item item; while (it.hasNext()) { item = it.next(); item.touch(); } }
                    void modElementInList() { List<Item> l = new ArrayList<>(); l.add(iterator().next()); l.get(0).touch(); }
                    void modElementInBox() { Box b = new Box(iterator().next()); b.item.touch(); }
                    void modElementByBox() { Box b = new Box(iterator().next()); b.touchItem(); }
                    void modElementTernary(Item other) { Item item = other == null ? iterator().next() : other; item.touch(); }
                    void modElementLocalInList() { Item i = iterator().next(); List<Item> l = new ArrayList<>(); l.add(i); l.get(0).touch(); }
                    void modElementLocalInBox() { Item i = iterator().next(); Box b = new Box(i); b.touchItem(); }
                    void modElementLocalSetInBox() { Item i = iterator().next(); SetBox b = new SetBox(); b.set(i); b.touchItem(); }
                    void modElementLocalInAnonymous() { Item i = iterator().next(); Runnable r = new Runnable() { public void run() { i.touch(); } }; r.run(); }
                    void modElementLocalInLambda() { Item i = iterator().next(); Runnable r = () -> i.touch(); r.run(); }
                    void modElementLocalInArray() { Item i = iterator().next(); Item[] a = { i }; a[0].touch(); }
                    Item modElementReturned() { Item item = iterator().next(); item.i = 4; return item; }
                    Item okElementReturned() { return iterator().next(); }
                }
                static class Box { final Item item; Box(Item item) { this.item = item; } void touchItem() { item.touch(); } }
                static class SetBox { Item item; void set(Item item) { this.item = item; } void touchItem() { item.touch(); } }
                static class Items extends AbstractItems {
                    final Item[] es = { new Item() };
                    PosIt<Item> iterator() { return new IndexIt<>(es); }
                }
                // guava's Ordering.min(Iterable): the helper knows the elements as T only
                static abstract class Order<T> {
                    abstract int compare(T a, T b);
                    <E extends T> E min(Iterator<E> it) {
                        E min = it.next();
                        while (it.hasNext()) { E e = it.next(); if (compare(e, min) < 0) min = e; }
                        return min;
                    }
                    final List<T> ts = new ArrayList<>();
                    T okMinBound() { return min(ts.iterator()); }
                }
                static class ByHash<T> extends Order<T> { int compare(T a, T b) { return Integer.compare(System.identityHashCode(a), System.identityHashCode(b)); } }
                static class Generic {
                    static <T extends Item> void touchBound(Iterator<T> it) { while (it.hasNext()) it.next().touch(); }
                    void modBound() { touchBound(items.iterator()); }
                    static <T> T min(Iterator<T> it, Comparator<T> c) {
                        T min = it.next();
                        while (it.hasNext()) { T t = it.next(); if (c.compare(t, min) < 0) min = t; }
                        return min;
                    }
                    final List<Item> items = new ArrayList<>();
                    Item okMin(Comparator<Item> c) { return min(items.iterator(), c); }
                    static void touchAll(Iterator<Item> it) { while (it.hasNext()) it.next().touch(); }
                    void modAll() { touchAll(items.iterator()); }
                }
                // an element of a library collection is not new, its iterator is
                static class Lib {
                    final List<Item> items = new ArrayList<>(); final Map<String, Item> map = new HashMap<>();
                    void modGet() { Item i = items.get(0); i.touch(); }
                    void modMapGet() { Item i = map.get("a"); i.touch(); }
                    void modNext() { Item i = items.iterator().next(); i.touch(); }
                    void modNextLocal() { Iterator<Item> it = items.iterator(); Item i = it.next(); i.touch(); }
                    void modRemove() { Iterator<Item> it = items.iterator(); it.next(); it.remove(); }
                    void modSubList() { List<Item> l = items.subList(0, 1); l.clear(); }
                    int okRead() { Iterator<Item> it = items.iterator(); return it.next().i; }
                    void okCopy() { List<Item> l = new ArrayList<>(items); l.clear(); }
                    void modCopy() { List<Item> l = new ArrayList<>(items); l.get(0).touch(); }
                }
                // the class of the new object says which method runs: here get(), elsewhere it modifies more
                static abstract class GetIt<E> {
                    int position;
                    E next() { return get(position++); }
                    abstract E get(int i);
                }
                static class GetArray<E> extends GetIt<E> {
                    static final GetIt<Object> EMPTY = new GetArray<>(new Object[0]);
                    final E[] es;
                    GetArray(E[] es) { this.es = es; }
                    E get(int i) { return es[i]; }
                }
                static class GetRemoving<E> extends GetIt<E> {
                    final List<E> els;
                    GetRemoving(List<E> els) { this.els = els; }
                    E get(int i) { return els.remove(i); }
                }
                static abstract class GetColl<E> { abstract GetIt<E> iterator(); E okFirst() { return iterator().next(); } }
                static class GetCollArray<E> extends GetColl<E> {
                    final E[] es;
                    GetCollArray(E[] es) { this.es = es; }
                    GetIt<E> iterator() { return new GetArray<>(es); }
                }
                static abstract class GetRemColl<E> { abstract GetIt<E> iterator(); E modFirst() { return iterator().next(); } }
                static class GetRemCollList<E> extends GetRemColl<E> {
                    final List<E> els = new ArrayList<>();
                    GetIt<E> iterator() { return new GetRemoving<>(els); }
                }
                // a static iterator of the collection's own class is its state
                static abstract class StatColl { abstract PosIt<Object> iterator(); Object modFirst() { return iterator().next(); } }
                static class StatOwn extends StatColl {
                    static final PosIt<Object> ONE = new IndexIt<>(new Object[1]);
                    PosIt<Object> iterator() { return ONE; }
                }
                // next() makes an object of an anonymous class, that does not get the iterator
                static abstract class View<E> { abstract E get(); }
                static abstract class PairIt<E> { abstract View<E> next(); }
                static class PairArray<E> extends PairIt<E> {
                    final E[] es; int n;
                    PairArray(E[] es) { this.es = es; }
                    View<E> next() { final E e = es[n++]; return new View<E>() { E get() { return e; } }; }
                }
                static abstract class PairColl<E> { abstract PairIt<E> iterator(); E okFirst() { return iterator().next().get(); } }
                static class PairNew<E> extends PairColl<E> {
                    final E[] es;
                    PairNew(E[] es) { this.es = es; }
                    PairIt<E> iterator() { return new PairArray<>(es); }
                }
                // iterator() leads back to iterator()
                static abstract class LoopIt<E> { abstract E next(); }
                static class LoopArray<E> extends LoopIt<E> {
                    final E[] es; int n;
                    LoopArray(E[] es) { this.es = es; }
                    E next() { return es[n++]; }
                }
                static abstract class LoopColl<E> {
                    abstract LoopIt<E> iterator();
                    abstract LoopColl<E> asList();
                    E okFirst() { return iterator().next(); }
                }
                static class LoopList<E> extends LoopColl<E> {
                    final E[] es;
                    LoopList(E[] es) { this.es = es; }
                    LoopIt<E> iterator() { return new LoopArray<>(es); }
                    LoopColl<E> asList() { return this; }
                }
                static class LoopSet<E> extends LoopColl<E> {
                    final E[] es;
                    LoopSet(E[] es) { this.es = es; }
                    LoopIt<E> iterator() { return asList().iterator(); }
                    LoopColl<E> asList() { return new LoopList<>(es); }
                }
                // ... and one of them removes
                static abstract class LoopRemIt<E> { abstract E next(); }
                static class LoopRemoving<E> extends LoopRemIt<E> {
                    final List<E> els;
                    LoopRemoving(List<E> els) { this.els = els; }
                    E next() { return els.remove(0); }
                }
                static abstract class LoopRemColl<E> {
                    abstract LoopRemIt<E> iterator();
                    abstract LoopRemColl<E> asList();
                    E modFirst() { return iterator().next(); }
                }
                static class LoopRemList<E> extends LoopRemColl<E> {
                    final List<E> els = new ArrayList<>();
                    LoopRemIt<E> iterator() { return new LoopRemoving<>(els); }
                    LoopRemColl<E> asList() { return this; }
                }
                static class LoopRemSet<E> extends LoopRemColl<E> {
                    final LoopRemList<E> list = new LoopRemList<>();
                    LoopRemIt<E> iterator() { return asList().iterator(); }
                    LoopRemColl<E> asList() { return list; }
                }
                // guava's ImmutableList.listIterator: the anonymous iterator reads the list it was made in
                static abstract class OuterIt<E> { int position; abstract E get(int i); E next() { return get(position++); } }
                static abstract class OuterColl<E> { abstract OuterIt<E> iterator(); E okFirst() { return iterator().next(); } }
                static class OuterList<E> extends OuterColl<E> {
                    final List<E> els = new ArrayList<>();
                    static int size(OuterList<?> list) { return list.els.size(); }
                    E get(int i) { if (i >= size(this)) throw new NoSuchElementException(); return els.get(i); }
                    OuterIt<E> iterator() { return new OuterIt<E>() { E get(int i) { return OuterList.this.get(i); } }; }
                }
                // ... or takes from it
                static abstract class OuterRemColl<E> { abstract OuterIt<E> iterator(); E modFirst() { return iterator().next(); } }
                static class OuterRemList<E> extends OuterRemColl<E> {
                    final List<E> els = new ArrayList<>();
                    E get(int i) { return els.remove(i); }
                    OuterIt<E> iterator() { return new OuterIt<E>() { E get(int i) { return OuterRemList.this.get(i); } }; }
                }
                // ... or counts in it
                static abstract class OuterCountColl<E> { abstract OuterIt<E> iterator(); E modFirst() { return iterator().next(); } }
                static class OuterCountList<E> extends OuterCountColl<E> {
                    final List<E> els = new ArrayList<>(); int count;
                    OuterIt<E> iterator() { return new OuterIt<E>() { E get(int i) { count++; return els.get(i); } }; }
                }
                // each next to an iterator that is linked to its collection
                static class OuterArrayIt<E> extends OuterIt<E> {
                    final E[] es;
                    OuterArrayIt(E[] es) { this.es = es; }
                    E get(int i) { return es[i]; }
                }
                static class OuterArray<E> extends OuterColl<E> {
                    final E[] es;
                    OuterArray(E[] es) { this.es = es; }
                    OuterIt<E> iterator() { return new OuterArrayIt<>(es); }
                }
                static class OuterRemArray<E> extends OuterRemColl<E> {
                    final E[] es;
                    OuterRemArray(E[] es) { this.es = es; }
                    OuterIt<E> iterator() { return new OuterArrayIt<>(es); }
                }
                static class OuterCountArray<E> extends OuterCountColl<E> {
                    final E[] es;
                    OuterCountArray(E[] es) { this.es = es; }
                    OuterIt<E> iterator() { return new OuterArrayIt<>(es); }
                }
                // guava's Iterators.unmodifiableIterator: the parameter gets a second name
                static abstract class AliasColl<E> {
                    abstract PosIt<E> make();
                    static <E> PosIt<E> same(PosIt<E> it) { if (it instanceof IndexIt) { IndexIt<E> result = (IndexIt<E>) it; return result; } return it; }
                    E okFirst() { return same(make()).next(); }
                }
                static class AliasArray<E> extends AliasColl<E> {
                    final E[] es;
                    AliasArray(E[] es) { this.es = es; }
                    PosIt<E> make() { return new IndexIt<>(es); }
                }
                // ... by which it is kept
                static abstract class AliasKeepColl<E> {
                    PosIt<E> last;
                    abstract PosIt<E> make();
                    PosIt<E> keep(PosIt<E> it) { PosIt<E> second = it; PosIt<E> third; third = second; last = third; return it; }
                    E modFirst() { return keep(make()).next(); }
                }
                static class AliasKeepArray<E> extends AliasKeepColl<E> {
                    final E[] es;
                    AliasKeepArray(E[] es) { this.es = es; }
                    PosIt<E> make() { return new IndexIt<>(es); }
                }
                // someone else holds the new iterator
                static class Shares {
                    final Item[] es = { new Item() }; PosIt<Item> last; final List<PosIt<Item>> all = new ArrayList<>();
                    PosIt<Item> kept() { PosIt<Item> it = new IndexIt<>(es); this.last = it; return it; }
                    PosIt<Item> listed() { PosIt<Item> it = new IndexIt<>(es); all.add(it); return it; }
                    PosIt<Item> assigned() { return last = new IndexIt<>(es); }
                    PosIt<Item> lazy() { if (last == null) last = new IndexIt<>(es); return last; }
                    void modKept() { kept().next(); }
                    void modListed() { listed().next(); }
                    void modAssigned() { assigned().next(); }
                    void modLazy() { lazy().next(); }
                    void modHere() { PosIt<Item> it = new IndexIt<>(es); last = it; it.next(); }
                }

                // next() takes the element out of the collection
                static abstract class DrainIt<E> { abstract E next(); }
                static class DrainList<E> extends DrainIt<E> {
                    final List<E> els; int n;
                    DrainList(List<E> els) { this.els = els; }
                    E next() { n++; return els.remove(0); }
                }
                static abstract class DrainColl<E> {
                    abstract DrainIt<E> iterator();
                    E modFirst() { return iterator().next(); }
                    E modFirstLocal() { DrainIt<E> it = iterator(); return it.next(); }
                }
                static class DrainArray<E> extends DrainColl<E> {
                    final List<E> els = new ArrayList<>();
                    DrainIt<E> iterator() { return new DrainList<>(els); }
                    E modFirstHere() { return iterator().next(); }
                }

                // remove() reaches the collection, next() does not
                static abstract class RemIt<E> { abstract E next(); abstract void remove(); }
                static class RemList<E> extends RemIt<E> {
                    final List<E> els; int pos;
                    RemList(List<E> els) { this.els = els; }
                    E next() { return els.get(pos++); }
                    void remove() { els.remove(pos); }
                }
                static abstract class RemColl<E> {
                    abstract RemIt<E> iterator();
                    E okFirst() { return iterator().next(); }
                    void modRemove() { iterator().remove(); }
                    void modRemoveLocal() { RemIt<E> it = iterator(); it.remove(); }
                }
                static class RemArray<E> extends RemColl<E> {
                    final List<E> els = new ArrayList<>();
                    RemIt<E> iterator() { return new RemList<>(els); }
                }

                // the position is the collection's: an inner class, and a cursor object that is passed on
                static abstract class CurIt { abstract int next(); }
                static abstract class CurColl {
                    abstract CurIt iterator();
                    int modFirst() { return iterator().next(); }
                }
                static class Ring extends CurColl {
                    int cursor;
                    class RingIt extends CurIt { int next() { return cursor++; } }
                    CurIt iterator() { return new RingIt(); }
                }
                static class Cursor { int at; void advance() { at++; } }
                static abstract class CuIt { abstract int next(); }
                static class CursorIt extends CuIt {
                    final Cursor cursor;
                    CursorIt(Cursor cursor) { this.cursor = cursor; }
                    int next() { cursor.advance(); return 1; }
                }
                static abstract class CuColl {
                    abstract CuIt iterator();
                    int modFirst() { return iterator().next(); }
                }
                static class CuShared extends CuColl {
                    final Cursor cursor = new Cursor();
                    CuIt iterator() { return new CursorIt(cursor); }
                }

                // the iterator itself is the collection's
                static abstract class KeptIt { abstract int next(); }
                static class KeptCount extends KeptIt { int n; int next() { return n++; } }
                static abstract class KeptColl {
                    abstract KeptIt iterator();
                    int modFirst() { return iterator().next(); }
                }
                static class Keeper extends KeptColl {
                    final KeptIt it = new KeptCount();
                    KeptIt iterator() { return it; }
                }
                // ... or the collection is its own iterator
                static abstract class SelfIt { abstract SelfIt iterator(); abstract int next(); int modFirst() { return iterator().next(); } }
                static class Self extends SelfIt { int n; SelfIt iterator() { return this; } int next() { return n++; } }
                // no implementation known
                static abstract class OpenIt { int n; int next() { return n++; } }
                public static abstract class OpenColl { public abstract OpenIt iterator(); int modFirst() { return iterator().next(); } }

                // an anonymous iterator, advancing a library iterator
                static class Wrap<E> {
                    final List<E> els = new ArrayList<>();
                    Iterator<E> okIterator() {
                        final Iterator<E> it = els.iterator();
                        return new Iterator<E>() {
                            public boolean hasNext() { return it.hasNext(); }
                            public E next() { return it.next(); }
                        };
                    }
                    E okFirst() { return okIterator().next(); }
                }
                // ... removing from it
                static class WrapRemove<E> {
                    final List<E> els = new ArrayList<>();
                    Iterator<E> modIterator() {
                        final Iterator<E> it = els.iterator();
                        return new Iterator<E>() {
                            public boolean hasNext() { return it.hasNext(); }
                            public E next() { E e = it.next(); it.remove(); return e; }
                        };
                    }
                    E modFirst() { return modIterator().next(); }
                }
                // ... counting in the collection
                static class WrapCount<E> {
                    final List<E> els = new ArrayList<>(); int count;
                    Iterator<E> modIterator() {
                        final Iterator<E> it = els.iterator();
                        return new Iterator<E>() {
                            public boolean hasNext() { return it.hasNext(); }
                            public E next() { count++; return it.next(); }
                        };
                    }
                    E modFirst() { return modIterator().next(); }
                }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                .setModificationViaReachability(true).build()).analyze(ao);
        // the name says what is expected; missed with and without the rule, unless FIELDOFRESULT is on: what next() takes
        // out of the collection when iterator() is not abstract (CodeLaser/maddi-mod#317)
        String missed = Gate.isSet("FIELDOFRESULT") ? "" : "DrainArray.modFirstHere";
        String tooCautious = "AbstractItems.okElementReturned, AbstractItems.okRead, AliasColl.okFirst, GetColl.okFirst, ItemColl.okRead, LoopColl.okFirst, OuterColl.okFirst, PairColl.okFirst, PosColl.okCount, PosColl.okFirst, "
                             + "PosColl.okFirstLocal, RemColl.okFirst, Wrap.okFirst, Wrap.okIterator";
        assertEquals(missed, wrong(ao, "mod"));
        assertEquals(Gate.isSet("NONEWRESULT") ? tooCautious : "", wrong(ao, "ok"));
    }

    private static String wrong(List<Info> ao, String prefix) {
        return ao.stream().filter(i -> i instanceof MethodInfo mi && mi.name().matches(prefix + "[A-Z].*"))
                .map(i -> (MethodInfo) i)
                .filter(mi -> prefix.equals("ok") != mi.isNonModifying())
                .map(mi -> mi.typeInfo().simpleName() + "." + mi.name()).sorted().collect(Collectors.joining(", "));
    }

    // guava's Closer: another implementation than the constant's modifies
    @Language("java")
    private static final String CONSTANTS = """
            package a.b;
            class X {
                final Holder h = new Holder();
                int plain() { h.touch(); return Closing.plain().close(1); }
                int counting() { h.touch(); return Closing.counting().close(1); }
                int fn() { h.touch(); return FnClosing.create().close("a"); }
            }
            class Holder { int i; void touch() { i++; } }
            abstract class Rule { abstract int apply(int i); }
            class PlainRule extends Rule { int apply(int i) { return i; } }
            class CountingRule extends Rule { int n; int apply(int i) { return n += i; } }
            final class Closing {
                private static final Rule PLAIN = new PlainRule();
                private static final Rule COUNTING = new CountingRule();
                final Rule rule;
                Closing(Rule rule) { this.rule = rule; }
                static Closing plain() { return new Closing(PLAIN); }
                static Closing counting() { return new Closing(COUNTING); }
                int close(int i) { return rule.apply(i); }
            }
            interface Fn { int apply(String s); }
            class CountingFn implements Fn { int n; public int apply(String s) { return ++n; } }
            final class FnClosing {
                private static final Fn FN = s -> s.length();
                final Fn fn;
                FnClosing(Fn fn) { this.fn = fn; }
                static FnClosing create() { return new FnClosing(FN); }
                int close(String s) { return fn.apply(s); }
            }
            """;

    @Test
    public void constants() {
        TypeInfo X = javaInspector.parse("a.b.X", CONSTANTS);
        List<Info> ao = prepAnalyzer.doPrimaryTypes(java.util.Set.copyOf(X.compilationUnit().types()));
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                .setModificationViaReachability(true).build()).analyze(ao);
        String modified = ao.stream().filter(i -> i instanceof FieldInfo f && f.isStatic() && !f.isUnmodified())
                .map(Info::simpleName).sorted().collect(Collectors.joining(", "));
        // without the rule, the modification of COUNTING is missed
        assertEquals(Gate.isSet("NONEWRESULT") ? "" : "COUNTING", modified);
    }
}
