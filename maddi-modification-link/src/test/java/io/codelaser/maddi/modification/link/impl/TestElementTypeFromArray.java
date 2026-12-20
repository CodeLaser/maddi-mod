package io.codelaser.maddi.modification.link.impl;

import static io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.METHOD_LINKS;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;

/**
 * #275: an element's type follows its array (ELEMTYPEFROMARRAY, opt-out NOELEMTYPEFROMARRAY), not the variable it
 * was linked to. Cut down from Guava's {@code RegularImmutableMap.createEntrySet}: the entry array goes into a list
 * holder as an {@code Object[]}; the singleton branch reads {@code elements[0]} cast to {@code E}. Typed by the cast,
 * the element {@code array[0]} of the {@code Object[]} lost its {@code §m}; typed by its array it keeps it, and the
 * entry set shares its entries' modification with the map's.
 */
public class TestElementTypeFromArray extends CommonTest {
    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            class X {
                static abstract class IList<E> {
                    @SuppressWarnings("unchecked")
                    static <E> IList<E> asList(Object[] elements) {
                        switch (elements.length) {
                            case 1: return new SList<>((E) elements[0]);
                            default: return new RList<>(elements);
                        }
                    }
                }
                static class SList<E> extends IList<E> {
                    final E element;
                    SList(E element) { this.element = element; }
                }
                static class RList<E> extends IList<E> {
                    final Object[] array;
                    RList(Object[] array) { this.array = array; }
                }
                static class ESet<K, V> {
                    private final Map<K, V> map;
                    private final IList<Map.Entry<K, V>> entries;
                    ESet(Map<K, V> map, Map.Entry<K, V>[] entries) { this(map, IList.asList(entries)); }
                    ESet(Map<K, V> map, IList<Map.Entry<K, V>> entries) { this.map = map; this.entries = entries; }
                }
                static class RMap<K, V> extends AbstractMap<K, V> {
                    final Map.Entry<K, V>[] entries;
                    RMap(Map.Entry<K, V>[] entries) { this.entries = entries; }
                    public Set<Map.Entry<K, V>> entrySet() { return null; }
                    ESet<K, V> createEntrySet() { return new ESet<>(this, entries); }
                }
            }
            """;

    @DisplayName("an element of an Object[] keeps its array's element type through a cast: its §m is shared")
    @Test
    public void createEntrySet() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        LinkComputer tlc = new LinkComputerImpl(javaInspector);
        for (String name : List.of("IList", "SList", "RList", "ESet", "RMap")) {
            X.findSubType(name).constructorAndMethodStream()
                    .forEach(m -> m.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(m)));
        }
        MethodInfo createEntrySet = X.findSubType("RMap").findUniqueMethod("createEntrySet", 0);
        MethodLinkedVariables mlv = createEntrySet.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(createEntrySet));
        // without the rule: no createEntrySet.entries.array[0].§m≡this.entries[0].§m
        assertEquals("[] --> createEntrySet.map←this,createEntrySet.entries.array∋createEntrySet.entries.element,createEntrySet.entries.array←this.entries,createEntrySet.entries.array∋this.entries[0],createEntrySet.entries.array[0]∈createEntrySet.entries.array,createEntrySet.entries.array[0]→createEntrySet.entries.element,createEntrySet.entries.array[0]∈this.entries,createEntrySet.entries.array[0]←this.entries[0],createEntrySet.entries.element∈this.entries,createEntrySet.entries.element←this.entries[0],createEntrySet.entries.array.§m≡this.entries.§m,createEntrySet.entries.array[0].§m≡this.entries[0].§m,createEntrySet.map.entries.§m≡createEntrySet.entries.array.§m,createEntrySet.map.entries.§m≡this.entries.§m,createEntrySet.map.entries[0].§m≡this.entries[0].§m,createEntrySet.map.entries→createEntrySet.entries.array,createEntrySet.map.entries←this.entries,createEntrySet.map.entries[0]→createEntrySet.entries.element,createEntrySet.map.entries[0]←this.entries[0],createEntrySet.map.§m≡this.§m", mlv.toString());
    }
}
