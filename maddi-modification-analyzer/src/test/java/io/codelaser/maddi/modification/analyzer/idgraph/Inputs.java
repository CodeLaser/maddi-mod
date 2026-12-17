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

package io.codelaser.maddi.modification.analyzer.idgraph;

import static io.codelaser.maddi.inspection.resource.SourceSetImpl.testProtocolSourceSet;
import static io.codelaser.maddi.modification.prepwork.io.LoadAnalysisResults.ANALYZED_RESULTS;

import java.util.List;

import io.codelaser.maddi.cst.api.element.SourceSet;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.inspection.api.integration.JavaInspector;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.common.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.io.LoadAnalysisResults;

/** Small inputs for the id graph, and the analyzer run over one of them. */
final class Inputs {

    static final String GRAPH_WALK = """
            package a.b;
            import java.util.*;
            public class X {
                static class E {
                    private final S destination;
                    E(S destination) { this.destination = destination; }
                    S getDestination() { return destination; }
                }
                static class S {
                    S first;
                    final List<E> succ = new ArrayList<>();
                    List<S> r() { List<S> res = new ArrayList<>(); add(first, res); return res; }
                    static void add(S root, List<? super S> lst) {
                        LinkedList<S> stack = new LinkedList<>();
                        Set<S> visited = new HashSet<>();
                        stack.add(root);
                        while (!stack.isEmpty()) {
                            S node = stack.removeLast();
                            if (!visited.add(node)) continue;
                            lst.add(node);
                            for (E e : node.succ) stack.add(e.getDestination());
                        }
                    }
                }
            }
            """;

    // the smallest methods of langchain4j whose closure depended on vertex order (#173)
    static final String SMALL = """
            package a.b;
            import java.util.*;
            public class X {
                interface ChatMessage { }
                static class SystemMessage implements ChatMessage { }
                public static boolean isNullOrBlank(String string) {
                    return string == null || string.trim().isEmpty();
                }
                public static boolean isNotNullOrBlank(String string) {
                    return !isNullOrBlank(string);
                }
                public static List<SystemMessage> findAll(List<ChatMessage> messages) {
                    return messages.stream()
                            .filter(message -> message instanceof SystemMessage)
                            .map(message -> (SystemMessage) message)
                            .toList();
                }
            }
            """;

    // guava-testlib's MultimapTestSuiteBuilder<K, V, M extends Multimap<K, V>>: a type parameter M (#176)
    static final String TYPE_PARAM_M = """
            package a.b;
            import java.util.*;
            public class X {
                interface OneSize<T, E> {
                    T create(Object... elements);
                    T[] createArray(int length);
                    Iterable<E> order(List<E> insertionOrder);
                    Collection<E> samples();
                }
                static class Builder<K, V, M extends Map<K, V>> {
                    static class Reserialized<K, V, M extends Map<K, V>> implements OneSize<M, Map.Entry<K, V>> {
                        final OneSize<M, Map.Entry<K, V>> multimapGenerator;
                        Reserialized(OneSize<M, Map.Entry<K, V>> g) { multimapGenerator = g; }
                        public M create(Object... elements) { return multimapGenerator.create(elements); }
                        public M[] createArray(int length) { return multimapGenerator.createArray(length); }
                        public Iterable<Map.Entry<K, V>> order(List<Map.Entry<K, V>> insertionOrder) {
                            return multimapGenerator.order(insertionOrder);
                        }
                        public Collection<Map.Entry<K, V>> samples() { return multimapGenerator.samples(); }
                    }
                }
            }
            """;


    // guava's JdkBackedImmutableMap.create: map entries in an array, replaced in place, read back (§kv). The entry's
    // fields exist under two owners (SimpleImmutableEntry.§KV, Map.Entry.§KV) with one print; mirroring re-owns by
    // the scope type of the reference, which the core must take from the instance the graph keeps
    static final String ENTRY_ARRAY = """
            package a.b;
            import java.util.*;
            public class X {
                static class IME<K, V> extends AbstractMap.SimpleImmutableEntry<K, V> {
                    IME(K key, V value) { super(key, value); }
                }
                static <K, V> IME<K, V> makeImmutable(Map.Entry<K, V> entry) {
                    return new IME<>(entry.getKey(), entry.getValue());
                }
                static <K, V> Map<K, V> create(int n, Map.Entry<K, V>[] entryArray) {
                    Map<K, V> delegateMap = new HashMap<>(n);
                    Map<K, V> duplicates = null;
                    for (int i = 0; i < n; i++) {
                        entryArray[i] = makeImmutable(Objects.requireNonNull(entryArray[i]));
                        K key = entryArray[i].getKey();
                        V value = entryArray[i].getValue();
                        V oldValue = delegateMap.put(key, value);
                        if (oldValue != null) {
                            if (duplicates == null) duplicates = new HashMap<>();
                            duplicates.put(key, value);
                        }
                    }
                    return delegateMap;
                }
            }
            """;

    // guava-testlib's testers: SampleElements<E> in a generic base tester, E bound to Map.Entry<K, V> in a subclass
    static final String SAMPLE_ENTRIES = """
            package a.b;
            import java.util.*;
            public class X {
                static class SampleElements<E> {
                    private final E e0;
                    private final E e1;
                    SampleElements(E e0, E e1) { this.e0 = e0; this.e1 = e1; }
                    E e0() { return e0; }
                    E e1() { return e1; }
                }
                abstract static class AbstractContainerTester<C, E> {
                    protected SampleElements<E> samples;
                    protected C container;
                    protected E e0() { return samples.e0(); }
                }
                static class MapTester<K, V> extends AbstractContainerTester<Map<K, V>, Map.Entry<K, V>> {
                    K k0() { return e0().getKey(); }
                    V v0() { return e0().getValue(); }
                    Map.Entry<K, V> entry0() { return samples.e0(); }
                    boolean testContains() { return container.containsKey(samples.e0().getKey()); }
                    V testPut() { return container.put(samples.e1().getKey(), samples.e0().getValue()); }
                    V v1() { return samples.e1().getValue(); }
                    @SafeVarargs final void resetContainer(Map.Entry<K, V>... entries) {
                        container = new HashMap<>();
                        for (Map.Entry<K, V> e : entries) container.put(e.getKey(), e.getValue());
                    }
                    interface Gen<T> { T create(Object... elements); }
                    Gen<Map<K, V>> generator;
                    K k3() { return samples.e1().getKey(); }
                    V v3() { return samples.e1().getValue(); }
                    boolean testPutAll() {
                        Map<K, V> source = generator.create(mapEntry(k0(), v3()), mapEntry(k3(), v3()));
                        container.putAll(source);
                        return container.containsKey(k3());
                    }
                    void testRemove() {
                        resetContainer(mapEntry(k0(), v0()), mapEntry(k0(), v1()), mapEntry(k0(), v0()));
                        container.remove(k0());
                    }
                }
                static <K, V> Map.Entry<K, V> mapEntry(K key, V value) {
                    return Collections.singletonMap(key, value).entrySet().iterator().next();
                }
            }
            """;

    static final String BRANCHES = """
            package a.b;
            import java.util.*;
            import java.util.function.*;
            public class X {
                private final Map<String, List<Integer>> map = new HashMap<>();
                private List<Integer> last;
                List<Integer> get(String k, boolean create) {
                    List<Integer> l = map.get(k);
                    if (l == null) {
                        if (create) { l = new ArrayList<>(); map.put(k, l); } else { return List.of(); }
                    } else if (l.isEmpty()) {
                        l = last;
                    }
                    last = l;
                    return l;
                }
                int[] copy(int[] a, int n) { int[] b = new int[n]; for (int i = 0; i < n; i++) b[i] = a[i]; return b; }
                void each(Consumer<List<Integer>> c) { map.values().forEach(c); }
                Object pick(Object[] xs, int i) { Object o = i < xs.length ? xs[i] : null; return switch (i) { case 0 -> xs; case 1 -> o; default -> last; }; }
            }
            """;

    // langchain4j WebSearchOrganicResult.copyToMetadata: a map field's entries copied into a new map
    static final String MAP_FIELD_COPY = """
            package a.b;
            import java.util.*;
            public class X {
                static class Meta { private final Map<String, Object> m = new HashMap<>(); void put(String k, Object v) { m.put(k, v); } }
                private final Map<String, String> metadata;
                private final String url;
                X(String url, Map<String, String> metadata) { this.url = url; this.metadata = Map.copyOf(metadata); }
                Meta copyToMetadata() {
                    Meta docMetadata = new Meta();
                    docMetadata.put("url", url);
                    for (Map.Entry<String, String> entry : metadata.entrySet()) {
                        docMetadata.put(entry.getKey(), entry.getValue());
                    }
                    return docMetadata;
                }
            }
            """;

    // langchain4j ToolCallBuilder.buildAndReset: a fluent builder fed from fields, the fields reset after
    static final String BUILD_AND_RESET = """
            package a.b;
            import java.util.*;
            public class X {
                static class Req {
                    final String id; final String name; final String args;
                    Req(Builder b) { id = b.id; name = b.name; args = b.args; }
                    static Builder builder() { return new Builder(); }
                    static class Builder {
                        String id; String name; String args;
                        Builder id(String id) { this.id = id; return this; }
                        Builder name(String name) { this.name = name; return this; }
                        Builder args(String args) { this.args = args; return this; }
                        Req build() { return new Req(this); }
                    }
                }
                record Done(int index, Req req) {}
                private int index;
                private String id;
                private String name;
                private final StringBuilder arguments = new StringBuilder();
                private final Queue<Req> reqs = new ArrayDeque<>();
                Done buildAndReset() {
                    String arguments = this.arguments.toString();
                    if (arguments.isEmpty()) {
                        arguments = "{}";
                    }
                    Req req = Req.builder().id(this.id).name(this.name).args(arguments).build();
                    reqs.add(req);
                    reset();
                    return new Done(this.index, req);
                }
                private void reset() { id = null; name = null; arguments.setLength(0); }
            }
            """;

    // guava Tables.AbstractCell.equals: three components of one container, read through a cast's group
    static final String CELL_EQUALS = """
            package a.b;
            import java.util.Objects;
            public class X {
                interface Cell<R, C, V> { R getRowKey(); C getColumnKey(); V getValue(); }
                abstract static class AbstractCell<R, C, V> implements Cell<R, C, V> {
                    @Override
                    public boolean equals(Object obj) {
                        if (obj == this) return true;
                        if (obj instanceof Cell) {
                            Cell<?, ?, ?> other = (Cell<?, ?, ?>) obj;
                            return Objects.equals(getRowKey(), other.getRowKey())
                                   && Objects.equals(getColumnKey(), other.getColumnKey())
                                   && Objects.equals(getValue(), other.getValue());
                        }
                        return false;
                    }
                }
            }
            """;

    // TestAdapterChainGrowth: the '≡' groups of the delegates' §m
    static final String ADAPTER_CHAIN = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            import java.util.RandomAccess;
            class X {
                interface MutableList<E> extends Iterable<E> { int size(); void add(E e); }
                interface MutableListFactory { <E> MutableList<E> withAll(Iterable<E> items); }
                static class MutableListFactoryImpl implements MutableListFactory {
                    @Override public <E> MutableList<E> withAll(Iterable<E> items) { return FastList.newList(items); }
                }
                static class Lists { static final MutableListFactory mutable = new MutableListFactoryImpl(); }
                static class ListAdapter<E> implements MutableList<E> {
                    final List<E> delegate;
                    ListAdapter(List<E> delegate) {
                        if (delegate == null) { throw new NullPointerException("may not wrap null"); }
                        if (delegate instanceof RandomAccess) { throw new IllegalArgumentException("use the other"); }
                        this.delegate = delegate;
                    }
                    @Override public int size() { return delegate.size(); }
                    @Override public void add(E e) { delegate.add(e); }
                    @Override public java.util.Iterator<E> iterator() { return delegate.iterator(); }
                    static <E> MutableList<E> adapt(List<E> list) {
                        if (list instanceof MutableList) {
                            return (MutableList<E>) list;
                        }
                        if (list instanceof ArrayList) {
                            return ArrayListAdapter.adapt((ArrayList<E>) list);
                        }
                        if (list instanceof RandomAccess) {
                            return new RandomAccessListAdapter<>(list);
                        }
                        return new ListAdapter<>(list);
                    }
                }
                static class ArrayListAdapter<E> implements MutableList<E> {
                    final ArrayList<E> delegate;
                    ArrayListAdapter(ArrayList<E> delegate) {
                        if (delegate == null) { throw new NullPointerException("may not wrap null"); }
                        this.delegate = delegate;
                    }
                    @Override public int size() { return delegate.size(); }
                    @Override public void add(E e) { delegate.add(e); }
                    @Override public java.util.Iterator<E> iterator() { return delegate.iterator(); }
                    static <E> ArrayListAdapter<E> adapt(ArrayList<E> list) { return new ArrayListAdapter<>(list); }
                }
                static class RandomAccessListAdapter<E> implements MutableList<E> {
                    final List<E> delegate;
                    RandomAccessListAdapter(List<E> delegate) {
                        if (delegate == null) { throw new NullPointerException("may not wrap null"); }
                        if (!(delegate instanceof RandomAccess)) { throw new IllegalArgumentException("not random access"); }
                        this.delegate = delegate;
                    }
                    @Override public int size() { return delegate.size(); }
                    @Override public void add(E e) { delegate.add(e); }
                    @Override public java.util.Iterator<E> iterator() { return delegate.iterator(); }
                    static <E> RandomAccessListAdapter<E> adapt(List<E> list) { return new RandomAccessListAdapter<>(list); }
                }
                static class FastList<E> implements MutableList<E> {
                    final ArrayList<E> items = new ArrayList<>();
                    @Override public int size() { return items.size(); }
                    @Override public void add(E e) { items.add(e); }
                    @Override public java.util.Iterator<E> iterator() { return items.iterator(); }
                    static <E> FastList<E> newList(Iterable<E> iterable) {
                        FastList<E> list = new FastList<>();
                        for (E e : iterable) list.items.add(e);
                        return list;
                    }
                }
                static class CollectionAdapter<E> implements MutableList<E> {
                    final java.util.Collection<E> delegate;
                    CollectionAdapter(java.util.Collection<E> delegate) {
                        if (delegate == null) { throw new NullPointerException("may not wrap null"); }
                        this.delegate = delegate;
                    }
                    @Override public int size() { return delegate.size(); }
                    @Override public void add(E e) { delegate.add(e); }
                    @Override public java.util.Iterator<E> iterator() { return delegate.iterator(); }
                    static <E> MutableList<E> wrapList(Iterable<E> iterable) {
                        if (iterable instanceof MutableList) {
                            return (MutableList<E>) iterable;
                        }
                        if (iterable instanceof ArrayList) {
                            return ArrayListAdapter.adapt((ArrayList<E>) iterable);
                        }
                        if (iterable instanceof RandomAccess) {
                            return RandomAccessListAdapter.adapt((List<E>) iterable);
                        }
                        if (iterable instanceof List) {
                            return ListAdapter.adapt((List<E>) iterable);
                        }
                        return Lists.mutable.withAll(iterable);
                    }
                    static <E> MutableList<E> adapt(java.util.Collection<E> collection) {
                        if (collection instanceof MutableList) {
                            return (MutableList<E>) collection;
                        }
                        if (collection instanceof List) {
                            return CollectionAdapter.wrapList(collection);
                        }
                        return new CollectionAdapter<>(collection);
                    }
                }
            }
            """;

    // TestConstantFaces
    static final String CONSTANT_FACES = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            class X {
                static class Tok {
                    final Object runtimeType; Object owner; List<String> names;
                    Tok(Object t) { runtimeType = t; }
                }
                static Tok of(Object t) {
                    Tok k = new Tok(t);
                    k.owner = String.class;
                    k.names = List.of("a", "b");
                    return k;
                }
                static Object use(Object a, Object b, boolean c) {
                    Tok x = of(a);
                    Tok y = of(b);
                    Tok z = c ? x : y;
                    List<String> n = z.names;
                    Object o = z.owner;
                    return c ? o : n;
                }
                static void copyInto(List<Object> dst, List<Object> src) { dst.addAll(src); }
                static Tok wrap(Object a, Tok b) { Tok t = new Tok(a); t.names = b.names; return t; }
                static Object args(List<Object> dst) {
                    copyInto(dst, null);
                    Tok t = wrap("%s is a subtype of %s", null);
                    return t;
                }
                static List<String> copy(Tok t) {
                    List<String> l = new ArrayList<>(t.names);
                    l.add("c");
                    return l;
                }
            }
            """;

    // TestStaticValuesRecord,6: a constant index, replaced in a link the graph respelled
    static final String INDEXED_BUILDER = """
            package a.b;
            import java.util.Set;
            import java.util.List;import java.util.function.Function;
            public class X {
                record R(Function<String,Integer> function, Object[] variables) {}
                static class Builder {
                    Function<String,Integer> function;
                    Object[] variables;
                    Builder setFunction(Function<String, Integer> f) { function = f; return this; }
                    Builder setVariable(int pos, Object value) { variables[pos]=value; return this; }
                    R build() { return new R(function, variables); }
                }
                Function<String, Integer> method(Set<String> in) {
                    Builder b = new Builder().setFunction(String::length).setVariable(0, "a");
                    R r = b.build();
                    return r.function;
                }
                Function<String, Integer> method2(Set<String> in) {
                    Builder b = new Builder().setFunction(String::length).setVariable(0, "a");
                    R r = b.build();
                    return r.function();
                }
                Object[] method3(String in) {
                    Builder b = new Builder().setFunction(String::length).setVariable(0, in);
                    R r = b.build();
                    return r.variables();
                }
                String method4(String t) {
                    Builder b = new Builder().setFunction(String::length).setVariable(1, t);
                    R r = b.build();
                    return (String)r.variables[1];
                }
                String method5(String t) {
                    R r = new Builder().setFunction(String::length).setVariable(1, t).build();
                    return (String)r.variables[1];
                }
            }
            """;

    // langchain4j, InvocationParametersTest.test4: a field assigned from a Map, declared as a ConcurrentHashMap
    static final String MAP_WRAPPER = """
            package a.b;
            import java.util.HashMap;
            import java.util.Map;
            import java.util.Objects;
            import java.util.concurrent.ConcurrentHashMap;
            public class X {
                static class Parameters {
                    private final ConcurrentHashMap<String, Object> map;
                    Parameters() { this.map = new ConcurrentHashMap<>(); }
                    Parameters(Map<String, Object> map) {
                        Objects.requireNonNull(map, "map");
                        this.map = new ConcurrentHashMap<>(map);
                    }
                    Map<String, Object> asMap() { return map; }
                    <T> T get(String key) { return (T) map.get(key); }
                    <T> void put(String key, T value) { map.put(key, value); }
                    static Parameters from(Map<String, Object> map) { return new Parameters(map); }
                }
                static <K, V> Map<K, V> same(Map<K, V> in) { return in; }
                static void containsOnly(Map<String, Object> map, Map.Entry<String, Object> entry) {
                    if (!map.containsKey(entry.getKey())) throw new AssertionError();
                }
                void test4() {
                    Map<String, Object> seedMap = new HashMap<>();
                    seedMap.put("key1", "value1");
                    Parameters parameters = Parameters.from(seedMap);
                    containsOnly(same(parameters.asMap()), Map.entry("key1", "value1"));
                    seedMap.put("key2", "value2");
                    parameters.put("key3", "value3");
                    same(seedMap).containsKey("key1");
                    same(parameters.asMap()).containsKey("key1");
                }
            }
            """;

    // guava, ConverterTest.testReverse
    static final String CONVERTER_REVERSE = """
            package a.b;
            import java.util.Objects;
            import java.util.function.Function;
            public class X {
                static abstract class Converter<A, B> implements Function<A, B> {
                    private final boolean handleNull;
                    private transient Converter<B, A> reverse;
                    protected Converter() { this(true); }
                    Converter(boolean handleNull) { this.handleNull = handleNull; }
                    protected abstract B doForward(A a);
                    protected abstract A doBackward(B b);
                    public final B convert(A a) { return correctedDoForward(a); }
                    B correctedDoForward(A a) {
                        if (handleNull) return a == null ? null : Objects.requireNonNull(doForward(a));
                        return uncheckedDoForward(a);
                    }
                    A correctedDoBackward(B b) {
                        if (handleNull) return b == null ? null : Objects.requireNonNull(doBackward(b));
                        return uncheckedDoBackward(b);
                    }
                    private B uncheckedDoForward(A a) { return doForward(a); }
                    private A uncheckedDoBackward(B b) { return doBackward(b); }
                    public Converter<B, A> reverse() {
                        Converter<B, A> result = reverse;
                        return (result == null) ? reverse = new ReverseConverter<>(this) : result;
                    }
                    public final B apply(A a) { return convert(a); }
                    private static final class ReverseConverter<A, B> extends Converter<B, A> {
                        final Converter<A, B> original;
                        ReverseConverter(Converter<A, B> original) { this.original = original; }
                        protected A doForward(B b) { throw new AssertionError(); }
                        protected B doBackward(A a) { throw new AssertionError(); }
                        A correctedDoForward(B b) { return original.correctedDoBackward(b); }
                        B correctedDoBackward(A a) { return original.correctedDoForward(a); }
                        public Converter<A, B> reverse() { return original; }
                    }
                }
                private static final Converter<String, Long> STR_TO_LONG = new Converter<String, Long>() {
                    protected Long doForward(String object) { return Long.valueOf(object); }
                    protected String doBackward(Long object) { return String.valueOf(object); }
                };
                private static final Long LONG_VAL = 12345L;
                private static final String STR_VAL = "12345";
                static void same(Object a, Object b) { if (!a.equals(b)) throw new AssertionError(); }
                public void testReverse() {
                    Converter<Long, String> reverseConverter = STR_TO_LONG.reverse();
                    same(STR_VAL, reverseConverter.convert(LONG_VAL));
                    same(LONG_VAL, reverseConverter.reverse().convert(STR_VAL));
                }
            }
            """;

    // guava, Iterators.partitionImpl; differs with nullability only
    static final String PARTITION = """
            package a.b;
            import java.util.*;
            import java.util.function.*;
            class X {
                static <T> Iterator<List<T>> partition(Iterator<T> iterator, int size, boolean pad) {
                    return new Iterator<List<T>>() {
                        public boolean hasNext() { return iterator.hasNext(); }
                        public List<T> next() {
                            if (!hasNext()) throw new NoSuchElementException();
                            Object[] array = new Object[size];
                            int count = 0;
                            for (; count < size && iterator.hasNext(); count++) { array[count] = iterator.next(); }
                            for (int i = count; i < size; i++) { array[i] = null; }
                            List<T> list = Collections.unmodifiableList(Arrays.asList((T[]) array));
                            return (pad || count == size) ? list : list.subList(0, count);
                        }
                    };
                }
            }
            """;

    // guava, TreeMultiset.AvlNode.floor
    static final String NODE_FLOOR = """
            package a.b;
            import java.util.*;
            class X {
                static <T> T firstNonNull(T first, T second) {
                    if (first != null) return first;
                    if (second != null) return second;
                    throw new NullPointerException();
                }
                static class Node<E> {
                    final E elem;
                    Node<E> left;
                    Node<E> right;
                    Node(E elem) { this.elem = elem; }
                    E getElement() { return elem; }
                    Node<E> floor(Comparator<? super E> comparator, E e) {
                        int cmp = comparator.compare(e, getElement());
                        if (cmp > 0) {
                            return (right == null) ? this : firstNonNull(right.floor(comparator, e), this);
                        } else if (cmp == 0) {
                            return this;
                        } else {
                            return (left == null) ? null : left.floor(comparator, e);
                        }
                    }
                }
            }
            """;

    // guava, MoreExecutors.listeningDecorator: a field that hides the one of its superclass
    static final String HIDDEN_FIELD = """
            package a.b;
            import java.util.*;
            class X {
                interface Decorator<E> extends Collection<E> { }
                static abstract class Base<E> extends AbstractCollection<E> implements Decorator<E> {
                    private final Collection<E> delegate;
                    Base(Collection<E> delegate) { this.delegate = delegate; }
                    public boolean add(E e) { return delegate.add(e); }
                    public Iterator<E> iterator() { return delegate.iterator(); }
                    public int size() { return delegate.size(); }
                }
                static final class ListDecorator<E> extends Base<E> {
                    final List<E> delegate;
                    ListDecorator(List<E> delegate) { super(delegate); this.delegate = delegate; }
                    public void clear() { delegate.clear(); }
                }
                static <E> Collection<E> decorate(List<E> delegate) {
                    return (delegate instanceof Decorator) ? delegate : new ListDecorator<>(delegate);
                }
            }
            """;

    // guava, CompactHashSet.toArray
    static final String TO_ARRAY = """
            package a.b;
            import java.util.*;
            class X<E> {
                Object table;
                Object[] elements;
                int size;
                @SuppressWarnings("unchecked")
                Set<E> delegateOrNull() {
                    if (table instanceof Set) return (Set<E>) table;
                    return null;
                }
                static <T> T[] toArrayImpl(Object[] src, int offset, int len, T[] dst) {
                    if (dst.length < len) dst = Arrays.copyOf(dst, len);
                    else if (dst.length > len) dst[len] = null;
                    System.arraycopy(src, offset, dst, 0, len);
                    return dst;
                }
                <T> T[] toArray(T[] a) {
                    if (table == null) {
                        if (a.length > 0) a[0] = null;
                        return a;
                    }
                    Set<E> delegate = delegateOrNull();
                    return (delegate != null) ? delegate.toArray(a) : toArrayImpl(elements, 0, size, a);
                }
            }
            """;

    // guava, Range.encloseAll
    static final String ENCLOSE_ALL = """
            package a.b;
            import java.util.*;
            class X {
                static <T> T checkNotNull(T t) {
                    if (t == null) throw new NullPointerException();
                    return t;
                }
                static class Order<T> {
                    final Comparator<T> comparator;
                    Order(Comparator<T> comparator) { this.comparator = comparator; }
                    <E extends T> E min(E a, E b) { return comparator.compare(a, b) <= 0 ? a : b; }
                    <E extends T> E max(E a, E b) { return comparator.compare(a, b) >= 0 ? a : b; }
                }
                static class Range<C> {
                    final C lower;
                    final C upper;
                    Range(C lower, C upper) { this.lower = lower; this.upper = upper; }
                }
                static <C> Range<C> closed(C lower, C upper) { return new Range<>(lower, upper); }
                static <C> Range<C> encloseAll(Iterable<C> values, Order<C> order) {
                    checkNotNull(values);
                    if (values instanceof SortedSet) {
                        SortedSet<C> set = (SortedSet<C>) values;
                        Comparator<?> comparator = set.comparator();
                        if (order.equals(comparator) || comparator == null) {
                            return closed(set.first(), set.last());
                        }
                    }
                    Iterator<C> valueIterator = values.iterator();
                    C min = checkNotNull(valueIterator.next());
                    C max = min;
                    while (valueIterator.hasNext()) {
                        C value = checkNotNull(valueIterator.next());
                        min = order.min(min, value);
                        max = order.max(max, value);
                    }
                    return closed(min, max);
                }
            }
            """;

    // guava, ImmutableSetMultimap.readObject: a builder filled in a nested loop
    static final String NESTED_BUILDERS = """
            package a.b;
            import java.util.*;
            class X {
                static class SetBuilder<E> {
                    Object[] contents = new Object[4];
                    int size;
                    SetBuilder<E> add(E e) { contents[size++] = e; return this; }
                    @SuppressWarnings("unchecked")
                    Set<E> build() { return new HashSet<>((List<E>) Arrays.asList(contents)); }
                }
                static class MapBuilder<K, V> {
                    final List<Map.Entry<K, V>> entries = new ArrayList<>();
                    MapBuilder<K, V> put(K k, V v) { entries.add(new AbstractMap.SimpleImmutableEntry<>(k, v)); return this; }
                    Map<K, V> build() {
                        Map<K, V> map = new HashMap<>();
                        for (Map.Entry<K, V> e : entries) map.put(e.getKey(), e.getValue());
                        return map;
                    }
                }
                static <T> T requireNonNull(T t) { if (t == null) throw new NullPointerException(); return t; }
                static <V> SetBuilder<V> valuesBuilder(Comparator<? super V> c) {
                    return c == null ? new SetBuilder<V>() : new SetBuilder<>();
                }
                Map<Object, Set<Object>> map;
                void read(Iterator<Object> in, int keyCount, Comparator<Object> valueComparator) {
                    MapBuilder<Object, Set<Object>> builder = new MapBuilder<>();
                    for (int i = 0; i < keyCount; i++) {
                        Object key = requireNonNull(in.next());
                        int valueCount = (Integer) in.next();
                        SetBuilder<Object> valuesBuilder = valuesBuilder(valueComparator);
                        for (int j = 0; j < valueCount; j++) {
                            valuesBuilder.add(requireNonNull(in.next()));
                        }
                        Set<Object> valueSet = valuesBuilder.build();
                        if (valueSet.size() != valueCount) throw new IllegalStateException("duplicate " + key);
                        builder.put(key, valueSet);
                    }
                    map = builder.build();
                }
            }
            """;

    // guava, MoreExecutorsTest: a decorator whose subclass hides the field with one of a more specific type
    static final String DECORATORS = """
            package a.b;
            import java.util.*;
            import java.util.concurrent.*;
            class X {
                static <T> T checkNotNull(T t) {
                    if (t == null) throw new NullPointerException();
                    return t;
                }
                interface Listening extends Executor { boolean stopped(); }
                interface ListeningScheduled extends Listening { void later(Runnable r); }
                static class Decorator implements Listening {
                    private final ExecutorService delegate;
                    Decorator(ExecutorService delegate) { this.delegate = checkNotNull(delegate); }
                    public void execute(Runnable r) { delegate.execute(r); }
                    public boolean stopped() { return delegate.isShutdown(); }
                }
                static class ScheduledDecorator extends Decorator implements ListeningScheduled {
                    final ScheduledExecutorService delegate;
                    ScheduledDecorator(ScheduledExecutorService delegate) {
                        super(delegate);
                        this.delegate = checkNotNull(delegate);
                    }
                    public void later(Runnable r) { delegate.schedule(r, 1, TimeUnit.SECONDS); }
                }
                static Listening decorate(ExecutorService d) {
                    return d instanceof Listening l ? l
                        : d instanceof ScheduledExecutorService s ? new ScheduledDecorator(s) : new Decorator(d);
                }
                static ListeningScheduled decorate(ScheduledExecutorService d) {
                    return d instanceof ListeningScheduled l ? l : new ScheduledDecorator(d);
                }
                static void use(ScheduledExecutorService s, Runnable r) {
                    Listening l = decorate((ExecutorService) s);
                    l.execute(r);
                    ListeningScheduled ls = decorate(s);
                    ls.later(r);
                    ls.execute(r);
                }
            }
            """;

    // guava, Lists.ReverseList.removeRange: the field seen on a subclass that declares none
    static final String REVERSE_LIST = """
            package a.b;
            import java.util.*;
            class X {
                static <T> List<T> reverse(List<T> list) {
                    if (list instanceof ReverseList<T> r) return r.getForwardList();
                    if (list instanceof RandomAccess) return new RandomAccessReverseList<>(list);
                    return new ReverseList<>(list);
                }
                static class ReverseList<T> extends AbstractList<T> {
                    private final List<T> forwardList;
                    ReverseList(List<T> forwardList) { this.forwardList = forwardList; }
                    List<T> getForwardList() { return forwardList; }
                    public T get(int i) { return forwardList.get(size() - 1 - i); }
                    public int size() { return forwardList.size(); }
                    public List<T> subList(int from, int to) { return reverse(forwardList.subList(size() - to, size() - from)); }
                    protected void removeRange(int from, int to) { subList(from, to).clear(); }
                }
                static class RandomAccessReverseList<T> extends ReverseList<T> implements RandomAccess {
                    RandomAccessReverseList(List<T> forwardList) { super(forwardList); }
                }
            }
            """;

    // guava, ImmutableMap.Builder: the array of lastEntryForEachKey, in every caller of build()
    static final String LAST_ENTRIES = """
            package a.b;
            import java.util.*;
            class X {
                static <K, V> Map.Entry<K, V>[] lastEntryForEachKey(Map.Entry<K, V>[] entries, int size) {
                    Set<K> seen = new HashSet<>();
                    BitSet dups = new BitSet();
                    for (int i = size - 1; i >= 0; i--) {
                        if (!seen.add(entries[i].getKey())) dups.set(i);
                    }
                    if (dups.isEmpty()) return null;
                    @SuppressWarnings({"rawtypes", "unchecked"})
                    Map.Entry<K, V>[] newEntries = new Map.Entry[size - dups.cardinality()];
                    for (int inI = 0, outI = 0; inI < size; inI++) {
                        if (!dups.get(inI)) newEntries[outI++] = entries[inI];
                    }
                    return newEntries;
                }
                static class Built<K, V> {
                    final Map.Entry<K, V>[] entries;
                    Built(Map.Entry<K, V>[] entries) { this.entries = entries; }
                    static <K, V> Built<K, V> of(K k, V v) {
                        @SuppressWarnings({"rawtypes", "unchecked"})
                        Map.Entry<K, V>[] one = new Map.Entry[1];
                        one[0] = new AbstractMap.SimpleImmutableEntry<>(k, v);
                        return new Built<>(one);
                    }
                }
                static class Builder<K, V> {
                    Map.Entry<K, V>[] entries;
                    int size;
                    boolean entriesUsed;
                    @SuppressWarnings({"rawtypes", "unchecked"})
                    Builder() { this.entries = new Map.Entry[4]; }
                    Builder<K, V> put(K key, V value) {
                        entries[size++] = new AbstractMap.SimpleImmutableEntry<>(key, value);
                        return this;
                    }
                    Built<K, V> build(boolean keepLast) {
                        Map.Entry<K, V>[] localEntries;
                        int localSize = size;
                        if (!keepLast) {
                            localEntries = entries;
                        } else {
                            if (entriesUsed) entries = Arrays.copyOf(entries, size);
                            localEntries = entries;
                            Map.Entry<K, V>[] unique = lastEntryForEachKey(localEntries, size);
                            if (unique != null) {
                                localEntries = unique;
                                localSize = unique.length;
                            }
                        }
                        if (localSize == 1) {
                            Map.Entry<K, V> only = Objects.requireNonNull(localEntries[0]);
                            return Built.of(only.getKey(), only.getValue());
                        }
                        entriesUsed = true;
                        return new Built<>(localEntries);
                    }
                    Built<K, V> buildOrThrow() { return build(false); }
                    Built<K, V> buildKeepingLast() { return build(true); }
                }
                static <K, V> Built<K, Set<V>> multi(Map<K, Set<V>> map) {
                    Builder<K, Set<V>> builder = new Builder<>();
                    for (Map.Entry<K, Set<V>> e : map.entrySet()) builder.put(e.getKey(), new HashSet<>(e.getValue()));
                    return builder.buildOrThrow();
                }
            }
            """;

    // guava, ImmutableMap.Builder.buildOrThrow: entries kept in an Object[], or as the one element of a singleton
    static final String ENTRIES_AS_OBJECTS = """
            package a.b;
            import java.util.*;
            class X {
                static abstract class Coll<E> implements Iterable<E> {
                    abstract Object[] toArray();
                }
                static class ArrayColl<E> extends Coll<E> {
                    static final ArrayColl<Object> EMPTY = new ArrayColl<>(new Object[0]);
                    final Object[] array;
                    ArrayColl(Object[] array) { this.array = array; }
                    Object[] toArray() { return array; }
                    @SuppressWarnings("unchecked")
                    E get(int i) { return (E) array[i]; }
                    public Iterator<E> iterator() {
                        return new Iterator<E>() {
                            int i;
                            public boolean hasNext() { return i < array.length; }
                            public E next() { return get(i++); }
                        };
                    }
                }
                static class Single<E> extends Coll<E> {
                    final E element;
                    Single(E element) { this.element = element; }
                    Object[] toArray() { return new Object[] { element }; }
                    public Iterator<E> iterator() { return Collections.singleton(element).iterator(); }
                }
                static class IMap<K, V> {
                    static final IMap<Object, Object> EMPTY = new IMap<>(new ArrayColl<>(new Object[0]));
                    final Coll<Map.Entry<K, V>> entries;
                    IMap(Coll<Map.Entry<K, V>> entries) { this.entries = entries; }
                    static <K, V> IMap<K, V> of(K k, V v) {
                        return new IMap<>(new Single<>(new AbstractMap.SimpleImmutableEntry<>(k, v)));
                    }
                    @SuppressWarnings("unchecked")
                    static <K, V> IMap<K, V> fromEntryArray(int n, Map.Entry<K, V>[] entryArray) {
                        if (n == 0) return (IMap<K, V>) EMPTY;
                        Map.Entry<K, V>[] entries = n == entryArray.length ? entryArray : new Map.Entry[n];
                        for (int i = 0; i < n; i++) {
                            Map.Entry<K, V> e = Objects.requireNonNull(entryArray[i]);
                            entries[i] = new AbstractMap.SimpleImmutableEntry<>(e.getKey(), e.getValue());
                        }
                        return new IMap<>(new ArrayColl<>(entries));
                    }
                }
                static class Builder<K, V> {
                    Map.Entry<K, V>[] entries;
                    int size;
                    @SuppressWarnings({"rawtypes", "unchecked"})
                    Builder() { this.entries = new Map.Entry[4]; }
                    Builder<K, V> put(K key, V value) {
                        entries[size++] = new AbstractMap.SimpleImmutableEntry<>(key, value);
                        return this;
                    }
                    @SuppressWarnings({"rawtypes", "unchecked"})
                    static <K, V> Map.Entry<K, V>[] last(Map.Entry<K, V>[] entries, int size) {
                        Map.Entry<K, V>[] newEntries = new Map.Entry[size];
                        for (int i = 0, o = 0; i < size; i++) newEntries[o++] = entries[i];
                        return size == 0 ? null : newEntries;
                    }
                    IMap<K, V> build(boolean keepLast) {
                        if (size == 1) {
                            Map.Entry<K, V> only = Objects.requireNonNull(entries[0]);
                            return IMap.of(only.getKey(), only.getValue());
                        }
                        Map.Entry<K, V>[] localEntries = entries;
                        int localSize = size;
                        if (keepLast) {
                            Map.Entry<K, V>[] l = last(localEntries, size);
                            if (l != null) {
                                localEntries = l;
                                localSize = l.length;
                            }
                        }
                        return IMap.fromEntryArray(localSize, localEntries);
                    }
                    IMap<K, V> buildOrThrow() { return build(false); }
                }
                static <K, V> IMap<K, V> two(K k1, V v1, K k2, V v2) {
                    return new Builder<K, V>().put(k1, v1).put(k2, v2).buildOrThrow();
                }
            }
            """;

    // guava, TypeToken.getGenericSuperclass: an element of a call's result, wrapped
    static final String CALL_ELEMENT = """
            package a.b;
            import java.lang.reflect.*;
            class X {
                static <T> T checkNotNull(T t) { if (t == null) throw new NullPointerException(); return t; }
                static abstract class Token<T> {
                    final Type runtimeType;
                    Token(Type type) { this.runtimeType = checkNotNull(type); }
                    static Token<?> of(Type type) { return new SimpleToken<>(type); }
                    Class<?> rawType() { return runtimeType instanceof Class<?> c ? c : Object.class; }
                    Token<? super T> superclass() {
                        if (runtimeType instanceof TypeVariable) {
                            return bound(((TypeVariable<?>) runtimeType).getBounds()[0]);
                        }
                        if (runtimeType instanceof WildcardType) {
                            return bound(((WildcardType) runtimeType).getUpperBounds()[0]);
                        }
                        return null;
                    }
                    @SuppressWarnings("unchecked")
                    private Token<? super T> bound(Type bound) {
                        Token<?> token = of(bound);
                        if (token.rawType().isInterface()) return null;
                        return (Token<? super T>) token;
                    }
                }
                static class SimpleToken<T> extends Token<T> {
                    SimpleToken(Type type) { super(type); }
                }
            }
            """;

    // guava, TreeMultiset: a field of type T holding a node, whose own fields are reached through it
    static final String ROOT_REFERENCE = """
            package a.b;
            import java.util.*;
            class X {
                static class Reference<T> {
                    private T value;
                    T get() { return value; }
                    void checkAndSet(T expected, T newValue) {
                        if (value != expected) throw new ConcurrentModificationException();
                        value = newValue;
                    }
                    void clear() { value = null; }
                }
                static class Node<E> {
                    E elem;
                    int count;
                    Node<E> left;
                    Node<E> right;
                    Node<E> pred;
                    Node<E> succ;
                    Node(E elem, int count) { this.elem = elem; this.count = count; }
                    Node<E> add(Comparator<? super E> c, E e, int n, int[] result) {
                        int cmp = c.compare(e, elem);
                        if (cmp < 0) {
                            Node<E> l = left;
                            if (l == null) {
                                left = new Node<>(e, n);
                                successor(pred, left, this);
                                return this;
                            }
                            left = l.add(c, e, n, result);
                            return this;
                        } else if (cmp > 0) {
                            Node<E> r = right;
                            if (r == null) {
                                right = new Node<>(e, n);
                                successor(this, right, succ);
                                return this;
                            }
                            right = r.add(c, e, n, result);
                            return this;
                        }
                        result[0] = count;
                        count += n;
                        return this;
                    }
                }
                static <T> void successor(Node<T> a, Node<T> b) { a.succ = b; b.pred = a; }
                static <T> void successor(Node<T> a, Node<T> b, Node<T> c) { successor(a, b); successor(b, c); }
                static class Multi<E> {
                    final Reference<Node<E>> rootReference = new Reference<>();
                    final Node<E> header = new Node<>(null, 1);
                    final Comparator<? super E> comparator;
                    Multi(Comparator<? super E> comparator) {
                        this.comparator = comparator;
                        successor(header, header);
                    }
                    static <E extends Comparable<E>> Multi<E> create() { return new Multi<>(Comparator.naturalOrder()); }
                    int add(E e, int n) {
                        Node<E> root = rootReference.get();
                        if (root == null) {
                            Node<E> newRoot = new Node<>(e, n);
                            successor(header, newRoot, header);
                            rootReference.checkAndSet(root, newRoot);
                            return 0;
                        }
                        int[] result = new int[1];
                        Node<E> newRoot = root.add(comparator, e, n, result);
                        rootReference.checkAndSet(root, newRoot);
                        return result[0];
                    }
                    int count(E e) {
                        Node<E> root = rootReference.get();
                        return root == null ? 0 : root.count;
                    }
                }
                static int use() {
                    Multi<String> ms = Multi.create();
                    ms.add("a", 1);
                    ms.add("b", 2);
                    ms.add("c", 3);
                    return ms.count("a") + ms.count("b") + ms.count("c");
                }
            }
            """;

    static String input(String name) {
        return switch (name) {
            case "ROOT_REFERENCE" -> ROOT_REFERENCE;
            case "CALL_ELEMENT" -> CALL_ELEMENT;
            case "ENTRIES_AS_OBJECTS" -> ENTRIES_AS_OBJECTS;
            case "LAST_ENTRIES" -> LAST_ENTRIES;
            case "DECORATORS" -> DECORATORS;
            case "REVERSE_LIST" -> REVERSE_LIST;
            case "ENCLOSE_ALL" -> ENCLOSE_ALL;
            case "NESTED_BUILDERS" -> NESTED_BUILDERS;
            case "NODE_FLOOR" -> NODE_FLOOR;
            case "HIDDEN_FIELD" -> HIDDEN_FIELD;
            case "TO_ARRAY" -> TO_ARRAY;
            case "CONVERTER_REVERSE" -> CONVERTER_REVERSE;
            case "PARTITION" -> PARTITION;
            case "GRAPH_WALK" -> GRAPH_WALK;
            case "BRANCHES" -> BRANCHES;
            case "SMALL" -> SMALL;
            case "TYPE_PARAM_M" -> TYPE_PARAM_M;
            case "ENTRY_ARRAY" -> ENTRY_ARRAY;
            case "SAMPLE_ENTRIES" -> SAMPLE_ENTRIES;
            case "MAP_FIELD_COPY" -> MAP_FIELD_COPY;
            case "BUILD_AND_RESET" -> BUILD_AND_RESET;
            case "CELL_EQUALS" -> CELL_EQUALS;
            case "ADAPTER_CHAIN" -> ADAPTER_CHAIN;
            case "MAP_WRAPPER" -> MAP_WRAPPER;
            case "INDEXED_BUILDER" -> INDEXED_BUILDER;
            case "CONSTANT_FACES" -> CONSTANT_FACES;
            default -> throw new IllegalArgumentException(name);
        };
    }

    /** Parse and prepare {@code a.b.X}; {@code beforeAnalysis} runs between the preparation and the analysis. */
    static TypeInfo analyze(String name, boolean nullability, Runnable beforeAnalysis) throws java.io.IOException {
        SourceSet testProtocol = testProtocolSourceSet();
        JavaInspector ji = CommonTest.javaInspectorWithExtras(testProtocol, List.of(), List.of());
        ji.setParameterNames(true);
        ji.onlyPreload();
        new LoadAnalysisResults(ji.runtime(), testProtocol).go(ANALYZED_RESULTS);
        PrepAnalyzer prep = new PrepAnalyzer(ji.runtime(), new PrepAnalyzer.Options.Builder().build());
        TypeInfo x = ji.parse("a.b.X", input(name));
        List<Info> order = prep.doPrimaryType(x);
        beforeAnalysis.run();
        new IteratingAnalyzerImpl(ji, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                .setNullability(nullability).setTrackObjectCreations(nullability).build())
                .analyze(order);
        return x;
    }
}
