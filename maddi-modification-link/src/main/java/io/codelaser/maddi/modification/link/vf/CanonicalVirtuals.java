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
import io.codelaser.maddi.cst.api.runtime.Runtime;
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
     * Gate {@code VFCANON}: one virtual field per owner, name and type, whoever makes it (a computation, a translation,
     * a re-owning). The type is compared exactly (its {@code equals}: nullability, annotations and wildcards included,
     * as code compares virtual field types with {@code equals}), and by the identity of every type it names
     * ({@link #token}: a container's name is not unique). Only the origin is dropped. A computed container is keyed
     * by what it is made of (its components' names and types, not their owners); a translated container whose
     * components carry the names a computed one gives them is made as the computed one.
     * <p>
     * Looser rules (a wildcard as its bound, a type parameter as the supertype's it is handed to) were tried here
     * and are wrong for objects: they belong to equality (docs/design/virtual-identity-plan.md, stage 3).
     */
    public static final boolean UNIFIED = System.getenv("VFCANON") != null;
    // VFCANON parts, for bisecting: a comma-separated list of rules left out: origin (fields keep their origin),
    // container (containers keyed as before), tcontainer (translated containers keep their own form), reowned
    // (re-owned fields keyed as before), ctp (computed containers without type parameters), own (translated
    // containers adopt their components), dup (equally named components keep one name), decoded (decoded containers
    // and fields stay outside the table), lfi (LinkFunctionalInterface re-owns a hidden-content field itself)
    private static final java.util.Set<String> VFCANON_OFF = System.getenv("VFCANON_OFF") == null ? java.util.Set.of()
            : java.util.Set.of(System.getenv("VFCANON_OFF").split(","));
    private static final boolean KEEP_ORIGIN = VFCANON_OFF.contains("origin");
    private static final boolean KEEP_CONTAINER_ORIGIN = VFCANON_OFF.contains("container");
    private static final boolean KEEP_TRANSLATED_CONTAINER = VFCANON_OFF.contains("tcontainer");
    private static final boolean KEEP_REOWNED = VFCANON_OFF.contains("reowned");
    // stage 1, D1: a computed container carries its components' type parameters (VFCANON_OFF=ctp leaves it out)
    public static final boolean CONTAINER_TYPE_PARAMETERS = UNIFIED && !VFCANON_OFF.contains("ctp");
    // stage 1, D1: a translated container has fields of its own, not the components it is given (VFCANON_OFF=own)
    public static final boolean OWN_CONTAINER_FIELDS = UNIFIED && !VFCANON_OFF.contains("own");
    // stage 1, D2: equally named components of one container get a repeat mark (VFCANON_OFF=dup)
    public static final boolean UNIQUE_COMPONENT_NAMES = UNIFIED && !VFCANON_OFF.contains("dup");
    // stage 2: containers and virtual fields decoded from a stored summary, and the function-interface re-owning,
    // go through the table (VFCANON_OFF=decoded, VFCANON_OFF=lfi)
    private static final boolean DECODED = UNIFIED && !VFCANON_OFF.contains("decoded");
    public static final boolean LFI_REOWNED = UNIFIED && !VFCANON_OFF.contains("lfi");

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

    // VFCANON: no origin; the type exactly (equals) and by the identity of the types it names (token)
    private record UnifiedFieldKey(Id owner, String name, String token, ParameterizedType type) {
    }

    // a component: its name and token, and its type exactly where the container keeps it (null: a type parameter's,
    // which the container makes anew)
    private record Component(String nameAndToken, ParameterizedType type) {
    }

    private record UnifiedContainerKey(char kind, Id enclosing, String name, List<Component> components) {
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

    // VFCANON: a re-owned real field, to the declaration it was made from
    private static final Map<Id, FieldInfo> DECLARATIONS = new ConcurrentHashMap<>();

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
            DECLARATIONS.clear();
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
                .allMatch(fi -> VirtualFieldComputer.baseComponentName(fi.name())
                        .equals(VirtualFieldComputer.computedComponentName(fi)))) {
            return container('C', enclosing, name, components, makeAsComputed);
        }
        return container('T', enclosing, name, components, make);
    }

    /**
     * VFCANON: a virtual field decoded from a stored summary, the one of its owner, name and type, as a computation
     * makes it.
     */
    public static FieldInfo decodedField(TypeInfo owner, String name, ParameterizedType type,
                                         Supplier<FieldInfo> make) {
        return DECODED ? field('C', owner, name, type, make) : make.get();
    }

    /**
     * VFCANON: a container decoded from a stored summary, exchanged for the one of its definition, keyed as a
     * computation keys it when its components carry the names a computation gives them, else as a translation does;
     * itself when it is the first. It is made before it is keyed, as its fields' types may name it; such a container
     * names a type of its own in its key and so never matches another.
     */
    public static TypeInfo decodedContainer(TypeInfo made) {
        if (!DECODED || !active()) return made;
        TypeInfo enclosing = made.compilationUnitOrEnclosingType().getRight();
        String simpleName = made.simpleName();
        String name = simpleName.startsWith("§") ? simpleName.substring(1) : simpleName;
        List<FieldInfo> fields = made.fields();
        boolean computed = !KEEP_CONTAINER_ORIGIN && fields.stream().allMatch(fi ->
                VirtualFieldComputer.baseComponentName(fi.name()).equals(VirtualFieldComputer.computedComponentName(fi)));
        return container(computed ? 'C' : 'T', enclosing, name, fields, () -> made);
    }

    /**
     * A field as seen through another owner ({@link FieldInfo#withOwner}), one per field and owner. A translation that
     * changes a field reference's scope re-owns its field to the scope's type, and withOwner makes a new field each time:
     * on fernflower 16M of them, 255k still live at the end of the analysis, each a distinct object under equal link
     * ends (2026-11-13). Every field, not only a virtual one, as every field is re-owned there.
     * <p>
     * VFCANON: a virtual field re-owned is the virtual field of that name and type on its new owner, made as a
     * computation makes it ({@link VirtualFieldComputer#newFieldKeepName}), so that the object does not depend on
     * which came first. A real field stays keyed by its declaration (a copy re-owned again by the declaration it was
     * made from): two declarations of one name and type (one hiding the other) are two fields on any owner.
     */
    public static FieldInfo reowned(Runtime runtime, FieldInfo field, TypeInfo newOwner) {
        if (!active() || field.owner() == newOwner) return field.withOwner(newOwner);
        FieldInfo r;
        if (UNIFIED && !KEEP_REOWNED && field.name().startsWith(VirtualFieldComputer.VF_CHAR)) {
            String name = field.name();
            ParameterizedType type = field.type();
            r = get(new UnifiedFieldKey(new Id(newOwner), name, token(type), type),
                    () -> VirtualFieldComputer.newFieldKeepName(runtime, name, type, newOwner));
        } else if (UNIFIED && !KEEP_REOWNED) {
            // a copy re-owned again is its declaration re-owned: one object per declaration and owner
            FieldInfo declaration = DECLARATIONS.getOrDefault(new Id(field), field);
            if (declaration.owner() == newOwner) return declaration;
            r = get(new ReownedKey(new Id(declaration), new Id(newOwner)), () -> {
                FieldInfo copy = declaration.withOwner(newOwner);
                DECLARATIONS.put(new Id(copy), declaration);
                return copy;
            });
        } else {
            r = get(new ReownedKey(new Id(field), new Id(newOwner)), () -> field.withOwner(newOwner));
        }
        if (VirtualNameCensus.ON) VirtualNameCensus.field('R', r);
        return r;
    }

    private static FieldInfo field(char kind, TypeInfo owner, String name, ParameterizedType type,
                                   Supplier<FieldInfo> make) {
        if (!active()) return make.get();
        Object key = UNIFIED ? new UnifiedFieldKey(new Id(owner), (KEEP_ORIGIN ? kind + ":" : "") + name, token(type), type)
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
            List<Component> parts = components.stream()
                    .map(fi -> kind == 'C' && !KEEP_CONTAINER_ORIGIN
                            // a type parameter's component is made anew, without the wildcard: '? extends E' is 'E'
                            ? new Component(VirtualFieldComputer.computedComponentName(fi) + ":"
                                            + (fi.type().typeParameter() == null ? token(fi.type())
                                    : token(fi.type(), false)),
                            fi.type().typeParameter() == null ? fi.type() : null)
                            : new Component(fi.name() + ":" + (OWN_CONTAINER_FIELDS ? "" : ownerToken(fi.owner()))
                                            + ":" + token(fi.type()), fi.type()))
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
     * The identity of the types a type names, as a key part (VFCANON), next to the type itself: a type parameter is
     * its owner (a type or a method) and index, a synthetic type (a container) a number of its own, as its name is
     * not unique. Nullability and annotations are left to the type's equals.
     */
    static String token(ParameterizedType pt) {
        return token(pt, true);
    }

    // wildcard: whether the outermost wildcard counts
    private static String token(ParameterizedType pt, boolean wildcard) {
        StringBuilder sb = new StringBuilder();
        append(sb, pt, wildcard);
        return sb.toString();
    }

    private static void append(StringBuilder sb, ParameterizedType pt) {
        append(sb, pt, true);
    }

    private static void append(StringBuilder sb, ParameterizedType pt, boolean wildcard) {
        TypeParameter tp = pt.typeParameter();
        if (wildcard && pt.wildcard() != null) sb.append(pt.wildcard()).append(' ');
        if (tp != null) {
            if (tp.getOwner().isLeft()) {
                appendTypeInfo(sb, tp.getOwner().getLeft());
            } else {
                sb.append(tp.getOwner().getRight().fullyQualifiedName());
            }
            sb.append(':').append(tp.getIndex());
        } else if (pt.typeInfo() == null) {
            sb.append('?');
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
