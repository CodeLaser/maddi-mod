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

package io.codelaser.maddi.modification.link.vf;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.info.TypeParameter;
import io.codelaser.maddi.cst.api.type.ParameterizedType;

/**
 * One virtual field per owner, name and type, and one container type per definition. The virtual field computer is
 * made per method and made both afresh on every call: on fernflower, 367k virtual {@link FieldInfo}s stood for a few
 * thousand definitions (2026-11-13), and every link end naming one was a distinct object, so that the link-end
 * interner, which shares an end only with an end of the same field object, could not share them.
 * <p>
 * Keys hold their parts by identity (an owner or container type is one object per definition, as made here, and two
 * containers of one name are different definitions), a type by its equals; values are weak.
 * <p>
 * Only while an analysis runs ({@link #beginAnalysis()}, {@link #endAnalysis()}); when the last running analysis ends,
 * the cache is emptied, and outside an analysis every call makes a new object, as before 2026-11-13. A key holds its
 * owner and types strongly, and an owner reaches, through its analysis, the fields its entries' weak values refer to,
 * so that entries are never cleared by themselves: kept beyond the analysis, the cache kept a model the refactor
 * server had dropped alive (8.6 GB, 2026-11-13). Weak keys would not do: a type compared by anything but its equals
 * moved verdicts on four of the six proving corpora.
 * <p>
 * Gate {@code VFNAMECHECK=<file>}: a census of names shared by distinct objects ({@link VirtualNameCensus}).
 * <p>
 * Gate {@code NOCANONICALVF} (presence): every call makes a new object, the behaviour before 2026-11-13.
 */
public final class CanonicalVirtuals {
    private static final boolean OFF = System.getenv("NOCANONICALVF") != null;
    /**
     * Gate {@code VFCANON}: one virtual field per owner, name and canonical type, whoever makes it (a computation or a
     * translation). The canonical type ({@link #token}) ignores nullability and annotations only: an object keeps every
     * part of its type that code reads. Containers keep their origin. Opt-in, and wrong for objects (they belong to
     * equality): VFCANON_WILDCARD reads a wildcard as its bound, VFCANON_ROOT a type parameter as the topmost supertype
     * parameter it is handed to unchanged.
     */
    public static final boolean UNIFIED = System.getenv("VFCANON") != null;
    // VFCANON parts, for bisecting: a comma-separated list of rules left out (origin, wildcard, root, nullable)
    private static final java.util.Set<String> VFCANON_OFF = System.getenv("VFCANON_OFF") == null ? java.util.Set.of()
            : java.util.Set.of(System.getenv("VFCANON_OFF").split(","));
    private static final boolean KEEP_ORIGIN = VFCANON_OFF.contains("origin");
    // containers: computed ones keyed without their components' owners, translated ones made as computed ones when
    // their components are named alike
    private static final boolean KEEP_CONTAINER_ORIGIN = VFCANON_OFF.contains("container");
    // only the second half: translated containers keep their own form
    private static final boolean KEEP_TRANSLATED_CONTAINER = VFCANON_OFF.contains("tcontainer");
    // (a) a wildcard as its bound: opt-in, VFCANON_WILDCARD. Merged objects then hand a caller a field typed '?' where
    // it expects a type (an NPE in ShallowMethodLinkComputer.arraysAligned, langchain4j 2026-12-02). Like (b), it
    // belongs to equality, not to the objects.
    private static final boolean KEEP_WILDCARD = System.getenv("VFCANON_WILDCARD") == null
                                                 || VFCANON_OFF.contains("wildcard");
    // (b) a type parameter as its topmost supertype parameter: opt-in, VFCANON_ROOT. Merging objects that way hands a
    // subtype a field typed with the supertype's parameter, which the translation maps (keyed by the subtype's own
    // parameter) do not translate: 8 analyzer classes lost links (2026-12-02). It belongs to equality, not to objects.
    private static final boolean KEEP_TP = System.getenv("VFCANON_ROOT") == null || VFCANON_OFF.contains("root");

    private record Id(Object o) {
        @Override
        public boolean equals(Object other) {
            return other instanceof Id(Object p) && p == o;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(o);
        }
    }

    // a type, the object it names compared by identity as well: equal types of two containers of one name are not one
    private record TypeKey(ParameterizedType type, Id typeInfo) {
        static TypeKey of(ParameterizedType type) {
            return new TypeKey(type, new Id(type.typeInfo()));
        }
    }

    // kind: who made it, so that objects made differently (a computed field has its initializer committed, a field
    // made by a translation does not) are never given for one another
    private record FieldKey(char kind, Id owner, String name, TypeKey type) {
    }

    private record ReownedKey(Id field, Id owner) {
    }

    // VFCANON: no origin, the type by its canonical token
    private record UnifiedFieldKey(Id owner, String name, String type) {
    }

    private record UnifiedContainerKey(char kind, Id enclosing, String name, List<String> components) {
    }

    private record ContainerKey(char kind, Id enclosing, String name, List<FieldKey> components) {
    }

    private static final class Ref<T> extends WeakReference<T> {
        final Object key;

        Ref(T referent, Object key, ReferenceQueue<Object> queue) {
            super(referent, queue);
            this.key = key;
        }
    }

    private static final ReferenceQueue<Object> QUEUE = new ReferenceQueue<>();
    private static final Map<Object, Ref<?>> CACHE = new ConcurrentHashMap<>();

    // VFCANON: a synthetic type (a container) has no unique name; it is named by a number of its own
    private static final Map<Id, Integer> SYNTHETIC_IDS = new ConcurrentHashMap<>();
    private static final java.util.concurrent.atomic.AtomicInteger SYNTHETIC_COUNTER =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final Map<Id, TypeParameter> ROOTS = new ConcurrentHashMap<>();

    private static final java.util.concurrent.atomic.AtomicInteger ANALYSES = new java.util.concurrent.atomic.AtomicInteger();

    private CanonicalVirtuals() {
    }

    /** an analysis starts: from now on, until it ends, virtual fields and containers are shared */
    public static void beginAnalysis() {
        if (ANALYSES.incrementAndGet() == 1) VirtualNameCensus.begin();
    }

    /** an analysis ends; when no other one runs, nothing of any model stays in the cache */
    public static void endAnalysis() {
        if (ANALYSES.decrementAndGet() <= 0) {
            ANALYSES.set(0);
            VirtualNameCensus.report();
            CACHE.clear();
            SYNTHETIC_IDS.clear();
            ROOTS.clear();
            while (QUEUE.poll() != null) {
                // drained: the entries they belonged to are gone
            }
        }
    }

    /** for tests: the number of entries */
    public static int size() {
        return CACHE.size();
    }

    private static boolean active() {
        return !OFF && ANALYSES.get() > 0;
    }

    static FieldInfo field(TypeInfo owner, String name, ParameterizedType type, Supplier<FieldInfo> make) {
        return field('C', owner, name, type, make);
    }

    static TypeInfo container(TypeInfo enclosing, String name, List<FieldInfo> components, Supplier<TypeInfo> make) {
        return container('C', enclosing, name, components, make);
    }

    /** a virtual field made by a translation (method call, varargs), one per owner, name and type */
    public static FieldInfo translatedField(TypeInfo owner, String name, ParameterizedType type,
                                            Supplier<FieldInfo> make) {
        return field('T', owner, name, type, make);
    }

    /**
     * A container made by a translation, one per enclosing type, name and fields. Under VFCANON, when the components
     * carry the names a computed container gives them, it is the computed container ({@code makeAsComputed}).
     */
    public static TypeInfo translatedContainer(TypeInfo enclosing, String name, List<FieldInfo> components,
                                               Supplier<TypeInfo> make, Supplier<TypeInfo> makeAsComputed) {
        if (UNIFIED && !KEEP_CONTAINER_ORIGIN && !KEEP_TRANSLATED_CONTAINER && components.stream()
                .allMatch(fi -> fi.name().equals(VirtualFieldComputer.computedComponentName(fi)))) {
            return container('C', enclosing, name, components, makeAsComputed);
        }
        return container('T', enclosing, name, components, make);
    }

    /**
     * A field as seen through another owner ({@link FieldInfo#withOwner}), one per field and owner. A translation that
     * changes a field reference's scope re-owns its field to the scope's type, and withOwner makes a new field each time:
     * on fernflower 16M of them, 255k still live at the end of the analysis, each a distinct object under equal link
     * ends (2026-11-13). Every field, not only a virtual one, as every field is re-owned there.
     */
    public static FieldInfo reowned(FieldInfo field, TypeInfo newOwner) {
        if (!active() || field.owner() == newOwner) return field.withOwner(newOwner);
        // VFCANON: a field re-owned is the field of that name and type on its new owner, however often and from
        // wherever it was re-owned; a virtual one is the one made there directly, a real one a key of its own
        Object key = UNIFIED && !VFCANON_OFF.contains("reowned")
                ? (field.name().startsWith(VirtualFieldComputer.VF_CHAR)
                ? new UnifiedFieldKey(new Id(newOwner), field.name(), token(field.type()))
                : new UnifiedFieldKey(new Id(newOwner), "real " + field.name(), token(field.type())))
                : new ReownedKey(new Id(field), new Id(newOwner));
        FieldInfo r = get(key, () -> field.withOwner(newOwner));
        if (VirtualNameCensus.ON) VirtualNameCensus.field('R', r);
        return r;
    }

    private static FieldInfo field(char kind, TypeInfo owner, String name, ParameterizedType type,
                                   Supplier<FieldInfo> make) {
        if (!active()) return make.get();
        Object key = UNIFIED ? new UnifiedFieldKey(new Id(owner), (KEEP_ORIGIN ? kind + ":" : "") + name, token(type))
                : new FieldKey(kind, new Id(owner), name, TypeKey.of(type));
        FieldInfo r = get(key, make);
        if (VirtualNameCensus.ON) VirtualNameCensus.field(kind, r);
        return r;
    }

    private static TypeInfo container(char kind, TypeInfo enclosing, String name, List<FieldInfo> components,
                                      Supplier<TypeInfo> make) {
        if (!active()) return make.get();
        Object key;
        if (UNIFIED) {
            // a computed container makes its fields from the components' types alone (their names follow): the
            // components' owners are not part of it; a translated one adopts the components themselves
            List<String> parts = components.stream()
                    .map(fi -> kind == 'C' && !KEEP_CONTAINER_ORIGIN
                            ? VirtualFieldComputer.computedComponentName(fi) + ":" + token(fi.type())
                            : fi.name() + ":" + ownerToken(fi.owner()) + ":" + token(fi.type()))
                    .toList();
            key = new UnifiedContainerKey(kind, new Id(enclosing), name, parts);
        } else {
            List<FieldKey> parts = components.stream()
                    .map(fi -> new FieldKey('F', new Id(fi.owner()), fi.name(), TypeKey.of(fi.type())))
                    .toList();
            key = new ContainerKey(kind, new Id(enclosing), name, parts);
        }
        TypeInfo r = get(key, make);
        if (VirtualNameCensus.ON) VirtualNameCensus.container(kind, r);
        return r;
    }

    private static String ownerToken(TypeInfo ti) {
        StringBuilder sb = new StringBuilder();
        appendTypeInfo(sb, ti);
        return sb.toString();
    }

    /**
     * The canonical form of a type, as a key (VFCANON): no nullability, no annotations; a wildcard is its bound
     * ({@code ?} is Object); a type's type parameter is the topmost supertype parameter it is handed to unchanged
     * ({@code E} of {@code RegularImmutableAsList} is {@code E} of {@code ImmutableAsList}, ...); a method's type
     * parameter is itself; a synthetic type (a container) is a number of its own, as its name is not unique.
     */
    static String token(ParameterizedType pt) {
        StringBuilder sb = new StringBuilder();
        append(sb, pt);
        return sb.toString();
    }

    private static void append(StringBuilder sb, ParameterizedType pt) {
        TypeParameter tp = pt.typeParameter();
        if (KEEP_WILDCARD && pt.wildcard() != null) sb.append(pt.wildcard()).append(' ');
        if (tp != null) {
            TypeParameter root = KEEP_TP ? tp : root(tp);
            if (root.getOwner().isLeft()) {
                appendTypeInfo(sb, root.getOwner().getLeft());
            } else {
                sb.append(root.getOwner().getRight().fullyQualifiedName());
            }
            sb.append(':').append(root.getIndex());
        } else if (pt.typeInfo() == null) {
            sb.append(KEEP_WILDCARD ? "?" : "java.lang.Object");
        } else {
            appendTypeInfo(sb, pt.typeInfo());
            List<ParameterizedType> parameters = pt.parameters();
            if (!parameters.isEmpty()) {
                sb.append('<');
                for (int i = 0; i < parameters.size(); i++) {
                    if (i > 0) sb.append(',');
                    append(sb, parameters.get(i));
                }
                sb.append('>');
            }
        }
        for (int i = 0; i < pt.arrays(); i++) sb.append("[]");
    }

    private static void appendTypeInfo(StringBuilder sb, TypeInfo ti) {
        if (ti.isSynthetic()) {
            int n = SYNTHETIC_IDS.computeIfAbsent(new Id(ti), _ -> SYNTHETIC_COUNTER.incrementAndGet());
            sb.append(ti.simpleName()).append('#').append(n);
        } else {
            sb.append(ti.fullyQualifiedName());
        }
    }

    // a type's type parameter handed on unchanged to a supertype ('class B<E> extends A<E>') is that supertype's;
    // the parent class first, then the interfaces in declaration order
    private static TypeParameter root(TypeParameter tp) {
        if (!tp.getOwner().isLeft()) return tp;
        return ROOTS.computeIfAbsent(new Id(tp), _ -> {
            TypeParameter current = tp;
            java.util.Set<TypeInfo> seen = new java.util.HashSet<>();
            outer:
            while (current.getOwner().isLeft() && seen.add(current.getOwner().getLeft())) {
                TypeInfo owner = current.getOwner().getLeft();
                List<ParameterizedType> supers = new java.util.ArrayList<>();
                if (owner.parentClass() != null) supers.add(owner.parentClass());
                supers.addAll(owner.interfacesImplemented());
                for (ParameterizedType st : supers) {
                    TypeInfo sti = st.typeInfo();
                    if (sti == null) continue;
                    List<ParameterizedType> ps = st.parameters();
                    List<TypeParameter> formals = sti.typeParameters();
                    for (int i = 0; i < ps.size() && i < formals.size(); i++) {
                        ParameterizedType p = ps.get(i);
                        if (p.typeParameter() == current && p.arrays() == 0
                            && p.wildcard() == null) {
                            current = formals.get(i);
                            continue outer;
                        }
                    }
                }
                break;
            }
            return current;
        });
    }

    @SuppressWarnings("unchecked")
    private static <T> T get(Object key, Supplier<T> make) {
        expunge();
        Ref<?> ref = CACHE.get(key);
        T known = ref == null ? null : (T) ref.get();
        if (known != null) return known;
        // made outside the map's lock: making may make other virtual fields and containers (re-entrant)
        T made = make.get();
        Ref<?> raced = CACHE.compute(key, (_, current) -> {
            Object value = current == null ? null : current.get();
            return value != null ? current : new Ref<>(made, key, QUEUE);
        });
        T winner = (T) raced.get();
        return winner != null ? winner : made;
    }

    private static void expunge() {
        java.lang.ref.Reference<?> r;
        while ((r = QUEUE.poll()) != null) {
            if (r instanceof Ref<?> ref) CACHE.remove(ref.key, ref);
        }
    }
}
