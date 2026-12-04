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
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.info.TypeParameter;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.DependentVariable;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.Variable;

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
 * Under VFCANON ({@link #PER_MODEL}) the table is the model's, kept by its runtime, and always on; what this
 * paragraph says about the analysis then holds for the static table only.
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
     * ({@link #typeId}: a container's name is not unique). Only the origin is dropped. A computed container is keyed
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
    /**
     * Gate {@code VFIDENT} (stage 4, on top of VFCANON): a definition is given its identity, so that it equals exactly
     * the objects of its identity and variables through it compare by identity, not by name: {@code exact} (or any
     * value) by the key it is made by, {@code loose} by the key it is compared by (the looser rules). A container's
     * components get the container's identity and their position.
     */
    public static final boolean IDENT = UNIFIED && !VFCANON_OFF.contains("permodel") && System.getenv("VFIDENT") != null;
    /*
     VFIDENT=position: a virtual field is equal to another when it stands for the same position: the owner, the slot
     (the modification, or the hidden content) and the shape, never the name. One scope has one type, and so one
     modification and one hidden content of each shape: two different positions of one scope cannot compare equal.
     A container is equal to another of the same layout (its components' shapes). The identity names the position
     (PositionIdentity): variables through the field are named by it (FieldInfo#variableName), whichever of the equal
     fields made them, so that a name never depends on which came first.
     */
    public static final boolean IDENT_POSITION = IDENT && "position".equals(System.getenv("VFIDENT"));
    private static final boolean IDENT_SHAPE = IDENT && ("shape".equals(System.getenv("VFIDENT")) || IDENT_POSITION);
    private static final boolean IDENT_SLOT = IDENT && ("slot".equals(System.getenv("VFIDENT")) || IDENT_SHAPE);
    private static final boolean IDENT_LOOSE = IDENT && ("loose".equals(System.getenv("VFIDENT")) || IDENT_SLOT);

    /*
     The identity of a definition (VFIDENT). Equal by its number; hashed and ordered by its token, the equality key
     written out with names in place of numbers (Table#token): the number is creation order, which differs between
     threads and runs, and must reach neither a hash iteration order nor a sort (stage 5). Two identities can share a
     token (a synthetic type the token can only name); they stay two, a tie-break among them is not canonical.
     */
    public record VirtualIdentity(int id, String token) {
        @Override
        public boolean equals(Object o) {
            return o instanceof VirtualIdentity(int other, String _) && other == id;
        }

        @Override
        public int hashCode() {
            return token.hashCode();
        }
    }

    /** VFIDENT=position: the identity of a position, with the name variables through it carry */
    public record PositionIdentity(int id, String token, String name) implements FieldInfo.NamedIdentity {
        @Override
        public boolean equals(Object o) {
            return o instanceof PositionIdentity(int other, String _, String _) && other == id;
        }

        @Override
        public int hashCode() {
            return token.hashCode();
        }
    }

    /**
     * VFIDENT=position: a container's component, by the container's identity and its index, with its name and the
     * container's (its layout: equal containers are enclosed in different types and named after different bindings)
     */
    public record PositionComponentIdentity(int container, int index, String token, String name, String ownerName)
            implements FieldInfo.NamedIdentity {
        @Override
        public boolean equals(Object o) {
            return o instanceof PositionComponentIdentity(int c, int i, String _, String _, String _)
                   && c == container && i == index;
        }

        @Override
        public int hashCode() {
            return 31 * token.hashCode() + index;
        }
    }

    /** the identity of a container's component: the container's, and its position */
    public record ComponentIdentity(int container, int index, String token) {
        @Override
        public boolean equals(Object o) {
            return o instanceof ComponentIdentity(int c, int i, String _) && c == container && i == index;
        }

        @Override
        public int hashCode() {
            return 31 * token.hashCode() + index;
        }
    }

    /**
     * Stage 5: a tie-break for two variables of one name, by the tokens of the identities along their chains; 0
     * without VFIDENT. For a sort by name: {@code comparing(Variable::fullyQualifiedName).thenComparing(TIE_BREAK)}.
     */
    public static final Comparator<Variable> TIE_BREAK = (a, b) -> {
        if (!IDENT || a == b) return 0;
        return chainToken(a).compareTo(chainToken(b));
    };

    /** Variable#compareTo, with the tie-break */
    public static final Comparator<Variable> VARIABLE_ORDER = ((Comparator<Variable>) Variable::compareTo)
            .thenComparing(TIE_BREAK);

    /** the tokens of the identities along a variable's chain, "" without VFIDENT or identities */
    public static String chainToken(Variable v) {
        if (!IDENT) return "";
        StringBuilder sb = new StringBuilder();
        appendToken(v, sb);
        return sb.toString();
    }

    private static void appendToken(Variable v, StringBuilder sb) {
        if (v instanceof FieldReference fr) {
            sb.append(token(fr.fieldInfo().identity())).append('@');
            if (fr.scopeVariable() != null) appendToken(fr.scopeVariable(), sb);
        } else if (v instanceof DependentVariable dv) {
            if (dv.arrayVariable() != null) appendToken(dv.arrayVariable(), sb);
            sb.append('[');
            if (dv.indexVariable() != null) appendToken(dv.indexVariable(), sb);
            sb.append(']');
        }
    }

    /**
     * Stage 5: the canonical token of an identity a field or type carries, "" for none; for a tie-break where two
     * different things share a name.
     */
    public static String token(Object identity) {
        return switch (identity) {
            case VirtualIdentity v -> v.token();
            case ComponentIdentity c -> c.token() + "#" + c.index();
            case PositionIdentity p -> p.token();
            case PositionComponentIdentity c -> c.token() + "#" + c.index();
            case null, default -> "";
        };
    }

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

    // VFCANON: no origin; the type exactly (equals) and by the identity of the types it names (typeId)
    private record UnifiedFieldKey(Id owner, String name, int typeId, ParameterizedType type) {
    }

    // a component: its name, its owner's id where it counts (else 0), its type id, and its type exactly where the
    // container keeps it (null: a type parameter's, which the container makes anew)
    private record Component(String name, int owner, int typeId, ParameterizedType type) {
    }

    /*
     VFCANON, stage 3: a type as a key part, by small numbers: kind 0 a type (base: the id of the type it names), 1 a
     type parameter (base: its owner's id, and its index), 2 a type that names none ('?'); the outermost wildcard where
     it counts, the parameters' ids, the arrays. Interned per table to an id of its own, so that a key holds an int,
     and a lookup builds no string.
     */
    private record TypeShape(int kind, int base, int index, String wildcard, List<Integer> parameters, int arrays) {
    }

    /*
     VFCANON, stage 3: the key a definition is compared by, next to the one it is made by. The type with the looser
     rules (looseTypeId): a wildcard '? extends X' is X and '?' Object, a type's type parameter the topmost supertype
     parameter it is handed to unchanged; no nullability or annotations. Two definitions made apart may be equal.
     */
    private record EqualityFieldKey(int owner, String name, int typeId) {
    }

    // without the enclosing type: a translation encloses a container in the type that owned the field it came from, so
    // that one container of K and V is Set.§KV in one place and Map.Entry.§KV in another (VFIDENT, 2026-12-03)
    private record EqualityContainerKey(String name, List<String> names, List<Integer> typeIds) {
    }

    /*
     VFIDENT=position: a virtual field by its owner, its slot ('M' the modification, 'H' the hidden content; 'N' a
     field of a synthetic owner, which keeps its name), the type parameter whose content it holds (tp, a TypeShape
     number, 0 for none: P's and R's content on one owner are two positions, whatever they are bound to) and its shape
     (equalityTypeId). The modification of an array of a type parameter ('§mT') keeps its name: it is not '§m'.
     */
    private record PositionFieldKey(int owner, char slot, String name, int tp, int typeId) {
    }

    /*
     VFIDENT=position: a container by its layout, the shapes of its components. A component's index is its position:
     the index of the type parameter of the type whose content the container is, also for a translated container,
     which keeps the components in the order of the one it translates.
     */
    private record PositionContainerKey(List<Integer> typeIds) {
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

    /**
     * The objects of one model (VFCANON, D3: per model, as long as the model) or of the running analyses (the static
     * table, emptied when the last ends).
     */
    private static final class Table {
        final ReferenceQueue<Object> queue = new ReferenceQueue<>();
        final Map<Object, Ref<?>> cache = new ConcurrentHashMap<>();
        // VFCANON: an id per type or method named (a real one by its name, a synthetic one, whose name is not unique,
        // by identity), and per type shape (TypeShape); the numbers are creation order: they never reach output
        final Map<Object, Integer> infoIds = new ConcurrentHashMap<>();
        final Map<TypeShape, Integer> typeIds = new ConcurrentHashMap<>();
        final java.util.concurrent.atomic.AtomicInteger counter = new java.util.concurrent.atomic.AtomicInteger();

        int infoId(TypeInfo ti) {
            return infoIds.computeIfAbsent(ti.isSynthetic() ? new Id(ti) : ti.fullyQualifiedName(), this::number);
        }

        int methodId(String methodFqn) {
            return infoIds.computeIfAbsent(new MethodName(methodFqn), this::number);
        }

        int typeId(TypeShape shape) {
            return typeIds.computeIfAbsent(shape, this::number);
        }

        // a new number, and what it numbers (an info's key, a TypeShape, an equality key), for its token
        int number(Object numbered) {
            int id = counter.incrementAndGet();
            numbered(id, numbered);
            return id;
        }

        private void numbered(int id, Object numbered) {
            sources.put(id, numbered);
        }

        // stage 5: what each number stands for, and the tokens of the equality numbers given as identities
        final Map<Integer, Object> sources = new ConcurrentHashMap<>();
        final Map<Integer, String> tokens = new ConcurrentHashMap<>();

        /*
         A number written out with names, never with other numbers: a real type or method by its name, a container by
         its equality key, a type shape by its parts, an equality key by owner, name and type. The same for the same
         structure in every run. A container's type parameter can lead back to the container: 'visiting' cuts it.
         */
        String token(int id) {
            String known = tokens.get(id);
            return known != null ? known : token(id, new java.util.HashSet<>());
        }

        private String token(int id, java.util.Set<Integer> visiting) {
            if (!visiting.add(id)) return "^";
            try {
                return switch (sources.get(id)) {
                    case String fqn -> fqn;
                    case MethodName(String fqn) -> fqn + "()";
                    case Id typeInfo -> {
                        Integer eq = containerEqualityIds.get(typeInfo);
                        yield eq != null ? token(eq, visiting) : "~" + ((TypeInfo) typeInfo.o()).fullyQualifiedName();
                    }
                    case TypeShape(int kind, int base, int index, String wildcard, List<Integer> parameters,
                                   int arrays) -> {
                        StringBuilder sb = new StringBuilder();
                        if (wildcard != null) sb.append(wildcard).append(' ');
                        switch (kind) {
                            case 1 -> sb.append(token(base, visiting)).append('#').append(index);
                            case 2 -> sb.append('?');
                            case 3 -> sb.append('§').append(token(base, visiting));
                            case 5 -> sb.append('*');
                            case 6 -> sb.append('&');
                            default -> sb.append(token(base, visiting));
                        }
                        if (!parameters.isEmpty()) {
                            sb.append('<');
                            for (int i = 0; i < parameters.size(); i++) {
                                if (i > 0) sb.append(',');
                                sb.append(token(parameters.get(i), visiting));
                            }
                            sb.append('>');
                        }
                        sb.append("[]".repeat(arrays));
                        yield sb.toString();
                    }
                    case EqualityFieldKey(int owner, String name, int typeId) ->
                            token(owner, visiting) + "." + name + ":" + token(typeId, visiting);
                    case PositionFieldKey(int owner, char slot, String name, int tp, int typeId) ->
                            token(owner, visiting) + "." + slot + (name == null ? "" : name)
                            + (tp == 0 ? "" : "@" + token(tp, visiting)) + ":" + token(typeId, visiting);
                    case PositionContainerKey(List<Integer> typeIds) -> {
                        StringBuilder sb = new StringBuilder("{");
                        for (int i = 0; i < typeIds.size(); i++) {
                            if (i > 0) sb.append(',');
                            sb.append(token(typeIds.get(i), visiting));
                        }
                        yield sb.append('}').toString();
                    }
                    case EqualityContainerKey(String name, List<String> names, List<Integer> typeIds) -> {
                        StringBuilder sb = new StringBuilder(name).append('{');
                        for (int i = 0; i < names.size(); i++) {
                            if (i > 0) sb.append(',');
                            sb.append(names.get(i)).append(':').append(token(typeIds.get(i), visiting));
                        }
                        yield sb.append('}').toString();
                    }
                    case null, default -> "?" ;
                };
            } finally {
                visiting.remove(id);
            }
        }

        // VFCANON, stage 3: a type parameter to the topmost supertype parameter it is handed to unchanged
        final Map<Id, TypeParameter> roots = new ConcurrentHashMap<>();
        // VFCANON, stage 3: the identity of a definition, by the key it is made by and by the key it is compared by
        final Map<Object, Integer> exactIds = new ConcurrentHashMap<>();
        final Map<Object, Integer> equalityIds = new ConcurrentHashMap<>();
        // a container's equality number, for the types that name it (looseTypeId)
        final Map<Id, Integer> containerEqualityIds = new ConcurrentHashMap<>();
        // VFCANON: a re-owned real field, to the declaration it was made from
        final Map<Id, FieldInfo> declarations = new ConcurrentHashMap<>();
        // VFIDENT=position: the type parameter of each tp number (PositionFieldKey.tp), for its name
        final Map<Integer, TypeParameter> slotTypeParameters = new ConcurrentHashMap<>();
        // VFIDENT=position: the slots of an owner's whole hierarchy (hierarchySlots)
        final Map<Id, java.util.Set<Integer>> hierarchySlots = new ConcurrentHashMap<>();
        // VFIDENT=position: a supertype's slot to the owner's own type parameter's that it is bound to (ownSlots)
        final Map<Id, Map<Integer, Integer>> ownSlots = new ConcurrentHashMap<>();

        void clear() {
            cache.clear();
            infoIds.clear();
            typeIds.clear();
            sources.clear();
            tokens.clear();
            roots.clear();
            exactIds.clear();
            equalityIds.clear();
            containerEqualityIds.clear();
            declarations.clear();
            slotTypeParameters.clear();
            hierarchySlots.clear();
            ownSlots.clear();
            while (queue.poll() != null) {
                // drained: the entries they belonged to are gone
            }
        }

        <T> T get(Object key, Supplier<T> make) {
            return get(key, null, make);
        }

        @SuppressWarnings("unchecked")
        <T> T get(Object key, Supplier<Object> equalityKey, Supplier<T> make) {
            expunge();
            Ref<?> ref = cache.get(key);
            T known = ref == null ? null : (T) ref.get();
            if (known != null) return known;
            // made outside the map's lock: making may make other virtual fields and containers (re-entrant)
            T made = make.get();
            if (equalityKey != null) {
                // its identity, before it is published (stage 4 gives it to the object here); a racing maker of the
                // same key gets the same numbers
                // fresh[0]: a new exact identity (not one made again after its object was collected); fresh[1]: a new
                // equality identity
                boolean[] fresh = new boolean[2];
                exactIds.computeIfAbsent(key, _ -> {
                    fresh[0] = true;
                    return counter.incrementAndGet();
                });
                Object eq = equalityKey.get();
                equalityIds.computeIfAbsent(eq, _ -> {
                    fresh[1] = true;
                    return number(eq);
                });
                if (VirtualNameCensus.ON && fresh[0]) VirtualNameCensus.identity(!fresh[1], made);
                if (made instanceof TypeInfo container) containerEqualityIds.put(new Id(container), equalityIds.get(eq));
                if (IDENT) {
                    // the token of the equality key, also for an exact identity: one exact key has one equality key
                    int eqId = equalityIds.get(eq);
                    String token = tokens.computeIfAbsent(eqId, this::token);
                    if (IDENT_POSITION) givePositionIdentity(made, eqId, token, eq);
                    else giveIdentity(made, IDENT_LOOSE ? eqId : exactIds.get(key), token);
                }
            }
            Ref<?> raced = cache.compute(key, (_, current) -> {
                Object value = current == null ? null : current.get();
                return value != null ? current : new Ref<>(made, key, queue);
            });
            T winner = (T) raced.get();
            return winner != null ? winner : made;
        }

        // VFIDENT: before the object is published, so that no hash of it was taken before
        private static void giveIdentity(Object made, int id, String token) {
            if (made instanceof FieldInfo fi) {
                if (fi.identity() == null) fi.setIdentity(new VirtualIdentity(id, token));
            } else if (made instanceof TypeInfo ti && ti.identity() == null) {
                ti.setIdentity(new VirtualIdentity(id, token));
                List<FieldInfo> fields = ti.fields();
                for (int i = 0; i < fields.size(); i++) {
                    if (fields.get(i).identity() == null) {
                        fields.get(i).setIdentity(new ComponentIdentity(id, i, token));
                    }
                }
            }
        }

        /*
         VFIDENT=position: the name of a position, from its key alone: the modification's own ('§m', '§mT'); for hidden
         content '§', the type parameter whose content it is, its shape and an 's' per array. The type parameter is
         written as a computed field writes it ('p', 'r'; exactly as declared when two of one owner lower-case alike)
         when it is one of the field's owner (of a container's enclosing type), else that and its owner in '‹›'; a
         shape is '$' for a type that is no container and '<' its components '>' for a container, a component's arrays
         written 'S', its shape left out when it has a type parameter and is no container (Map's '§<kv>s', a list of
         String arrays' '§$ss', P's content '§p'). A component is named so too, with the repeat mark for the second
         and later of one name ('§$', '§$~2'). Two positions of one owner never share a name.
         */
        private void givePositionIdentity(Object made, int id, String token, Object eq) {
            if (made instanceof FieldInfo fi) {
                if (fi.identity() == null) {
                    String name = eq instanceof PositionFieldKey(int owner, char slot, String own, int tp, int typeId)
                            ? switch (slot) {
                        case 'H' -> VirtualFieldComputer.VF_CHAR + contentName(tp, typeId, fi.owner());
                        default -> own;
                    } : fi.name();
                    fi.setIdentity(new PositionIdentity(id, token, name));
                }
            } else if (made instanceof TypeInfo ti && ti.identity() == null) {
                ti.setIdentity(new VirtualIdentity(id, token));
                List<FieldInfo> fields = ti.fields();
                PositionContainerKey key = eq instanceof PositionContainerKey k && k.typeIds().size() == fields.size()
                        ? k : null;
                TypeInfo context = key == null ? null : contextOf(ti);
                // the container's name by its layout alone, as shapeName writes a container
                String ownerName = key == null ? null : VirtualFieldComputer.VF_CHAR + layoutName(key.typeIds(), null);
                java.util.Map<String, Integer> seen = new java.util.HashMap<>();
                for (int i = 0; i < fields.size(); i++) {
                    FieldInfo field = fields.get(i);
                    if (field.identity() != null) continue;
                    String name;
                    if (key == null) {
                        name = field.name();
                    } else {
                        int typeId = key.typeIds().get(i);
                        String base = VirtualFieldComputer.VF_CHAR + contentName(0, typeId, context);
                        int arrays = arrays(typeId);
                        String bare = base.substring(0, base.length() - arrays);
                        int count = seen.merge(bare, 1, Integer::sum);
                        name = (count == 1 ? bare : bare + VirtualFieldComputer.VF_REPEAT + count) + "s".repeat(arrays);
                    }
                    field.setIdentity(new PositionComponentIdentity(id, i, token, name, ownerName));
                }
            }
        }

        // the type a container's type parameters belong to, as a rule: the one it is enclosed in
        private static TypeInfo contextOf(TypeInfo container) {
            var enclosing = container.compilationUnitOrEnclosingType();
            return enclosing.isRight() ? enclosing.getRight() : null;
        }

        // a type parameter and a shape, with its arrays as 's', as a name (without the '§')
        private String contentName(int tp, int typeId, TypeInfo context) {
            String shape = shapeName(typeId, context);
            String s = "s".repeat(arrays(typeId));
            if (tp == 0) return shape + s;
            List<Integer> tuple = tuple(tp);
            if (tuple != null) {
                // a container of the type parameters of a supertype: the layout, each component with its own
                TypeShape container = (TypeShape) sources.get(typeId);
                if (container.kind() == 3 && sources.get(container.base()) instanceof PositionContainerKey(
                        List<Integer> ids) && ids.size() == tuple.size()) {
                    StringBuilder sb = new StringBuilder("<");
                    for (int i = 0; i < ids.size(); i++) {
                        int arrays = arrays(ids.get(i));
                        String name = contentName(tuple.get(i), ids.get(i), context);
                        sb.append(name, 0, name.length() - arrays).append("S".repeat(arrays));
                    }
                    return sb.append('>').append(s).toString();
                }
                return shape + s + "‹" + token(tp) + "›";
            }
            return tpName(tp, context) + ("$".equals(shape) ? "" : shape) + s;
        }

        // the slots of a container field's components, when its slot is such a list (containerSlot); else null
        List<Integer> tuple(int tp) {
            return tp != 0 && sources.get(tp) instanceof TypeShape shape && shape.kind() == 6 ? shape.parameters()
                    : null;
        }

        /*
         a type parameter (a root) by the name of the context's own type parameter that has it as its root; else by its
         own name and owner
         */
        private String tpName(int tp, TypeInfo context) {
            TypeParameter rootTp = slotTypeParameters.get(tp);
            if (rootTp == null) return "?" + token(tp);
            TypeParameter typeParameter = rootTp;
            boolean own = false;
            if (context != null) {
                for (TypeParameter candidate : context.typeParameters()) {
                    if (root(this, candidate) == rootTp) {
                        typeParameter = candidate;
                        own = true;
                        break;
                    }
                }
            }
            TypeParameter named = typeParameter;
            String simple = named.simpleName();
            String lower = VirtualFieldComputer.hiddenContentBaseName(simple);
            List<TypeParameter> siblings = named.getOwner().isLeft()
                    ? named.getOwner().getLeft().typeParameters()
                    : named.getOwner().getRight().typeParameters();
            boolean clash = siblings.stream().anyMatch(other -> other != named
                    && VirtualFieldComputer.hiddenContentBaseName(other.simpleName()).equals(lower));
            String name = clash ? simple : lower;
            return own ? name : name + "‹" + token(((TypeShape) sources.get(tp)).base()) + "›";
        }

        private int arrays(int typeId) {
            return ((TypeShape) sources.get(typeId)).arrays();
        }

        // a shape without its arrays: '$', or '<' the components' names, each with an 'S' per array, '>'
        private String shapeName(int typeId, TypeInfo context) {
            TypeShape shape = (TypeShape) sources.get(typeId);
            if (shape.kind() != 3
                || !(sources.get(shape.base()) instanceof PositionContainerKey(List<Integer> ids))) {
                return "$";
            }
            return layoutName(ids, context);
        }

        private String layoutName(List<Integer> ids, TypeInfo context) {
            StringBuilder sb = new StringBuilder("<");
            for (int component : ids) {
                int arrays = arrays(component);
                String name = contentName(0, component, context);
                sb.append(name, 0, name.length() - arrays).append("S".repeat(arrays));
            }
            return sb.append('>').toString();
        }

        private void expunge() {
            java.lang.ref.Reference<?> r;
            while ((r = queue.poll()) != null) {
                if (r instanceof Ref<?> ref) cache.remove(ref.key, ref);
            }
        }
    }

    private record MethodName(String fqn) {
    }

    private static final Table STATIC = new Table();

    /**
     * VFCANON, stage 2 (D3): one table per model, kept by its runtime ({@link Runtime#modelLocal}), always on: objects
     * made while loading stored summaries, or outside the analyzer, are canonical too, two models never share one,
     * and the table goes when the model goes. VFCANON_OFF=permodel keeps the static table.
     */
    public static final boolean PER_MODEL = UNIFIED && !VFCANON_OFF.contains("permodel");

    private static Table table(Runtime runtime) {
        if (OFF) return null;
        if (PER_MODEL) return runtime.modelLocal(CanonicalVirtuals.class, Table::new);
        return ANALYSES.get() > 0 ? STATIC : null;
    }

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
            STATIC.clear();
        }
    }

    /** for tests: the number of entries of the static table */
    public static int size() {
        return STATIC.cache.size();
    }

    /** for tests: the number of entries of the table this model uses (its own under VFCANON, else the static one) */
    public static int size(Runtime runtime) {
        Table t = table(runtime);
        return t == null ? 0 : t.cache.size();
    }

    static FieldInfo field(Runtime runtime, TypeInfo owner, String name, ParameterizedType type,
                           Supplier<FieldInfo> make) {
        return field(table(runtime), 'C', owner, name, type, null, make);
    }

    /**
     * A computed virtual field holding the content of {@code formal}, a type parameter of its owner, whatever its type
     * (the elements of an {@code Iterable<T>} or an {@code Iterable<String>} are {@code Iterable}'s {@code E}'s).
     */
    static FieldInfo field(Runtime runtime, TypeInfo owner, String name, ParameterizedType type, TypeParameter formal,
                           Supplier<FieldInfo> make) {
        return field(table(runtime), 'C', owner, name, type, formal, make);
    }

    static TypeInfo container(Runtime runtime, TypeInfo enclosing, String name, List<FieldInfo> components,
                              Supplier<TypeInfo> make) {
        return container(table(runtime), 'C', enclosing, name, components, make);
    }

    /**
     * A virtual field made by a translation (method call, varargs), one per owner, name and type. {@code source} is
     * the field it translates: under VFIDENT=position, it holds the content of the type parameter that one holds.
     */
    public static FieldInfo translatedField(Runtime runtime, TypeInfo owner, String name, ParameterizedType type,
                                            FieldInfo source, Supplier<FieldInfo> make) {
        return field(table(runtime), 'T', owner, name, type, source, make);
    }

    /**
     * A container made by a translation, one per enclosing type, name and fields. Under VFCANON, when the components
     * carry the names a computed container gives them, it is the computed container ({@code makeAsComputed}).
     */
    public static TypeInfo translatedContainer(Runtime runtime, TypeInfo enclosing, String name,
                                               List<FieldInfo> components, Supplier<TypeInfo> make,
                                               Supplier<TypeInfo> makeAsComputed) {
        Table t = table(runtime);
        if (UNIFIED && !KEEP_CONTAINER_ORIGIN && !KEEP_TRANSLATED_CONTAINER && components.stream()
                .allMatch(fi -> VirtualFieldComputer.baseComponentName(fi.name())
                        .equals(VirtualFieldComputer.computedComponentName(fi)))) {
            return container(t, 'C', enclosing, name, components, makeAsComputed);
        }
        return container(t, 'T', enclosing, name, components, make);
    }

    /**
     * VFCANON: a virtual field decoded from a stored summary, the one of its owner, name and type, as a computation
     * makes it.
     */
    public static FieldInfo decodedField(Runtime runtime, TypeInfo owner, String name, ParameterizedType type,
                                         Supplier<FieldInfo> make) {
        return decodedField(runtime, owner, name, type, (TypeParameter) null, make);
    }

    /**
     * VFIDENT=position: a virtual field decoded with the type parameter whose content it holds ({@link #slot}), as it
     * was written: its type alone does not say it (P's content bound to String is a String '§$').
     */
    public static FieldInfo decodedField(Runtime runtime, TypeInfo owner, String name, ParameterizedType type,
                                         TypeParameter slot, Supplier<FieldInfo> make) {
        return DECODED ? field(table(runtime), 'C', owner, name, type, slot, make) : make.get();
    }

    /** as {@link #decodedField}, with what {@link #slots} gave when the field was written */
    public static FieldInfo decodedField(Runtime runtime, TypeInfo owner, String name, ParameterizedType type,
                                         List<TypeParameter> slots, Supplier<FieldInfo> make) {
        Object source = slots.isEmpty() ? null : slots.size() == 1 ? slots.getFirst() : new DecodedSlots(slots);
        return DECODED ? field(table(runtime), 'C', owner, name, type, source, make) : make.get();
    }

    /**
     * VFIDENT=position: what is to be written with a virtual field for its slot: nothing, the type parameter whose
     * content it holds ({@link #slot}), or, for a container field of a supertype's type parameters, those.
     */
    public static List<TypeParameter> slots(Runtime runtime, FieldInfo field) {
        if (!IDENT_POSITION) return List.of();
        Table t = table(runtime);
        if (t != null && field.identity() instanceof PositionIdentity p
            && t.sources.get(p.id()) instanceof PositionFieldKey key) {
            List<Integer> tuple = t.tuple(key.tp());
            if (tuple != null) return tuple.stream().map(t.slotTypeParameters::get).toList();
        }
        TypeParameter one = slot(runtime, field);
        return one == null ? List.of() : List.of(one);
    }

    /**
     * VFIDENT=position: the type parameter (a root) whose content a virtual field holds, to be written with it; null
     * when it holds none, when its type says it already, or without the gate.
     */
    public static TypeParameter slot(Runtime runtime, FieldInfo field) {
        if (!IDENT_POSITION) return null;
        Table t = table(runtime);
        if (t == null || !(field.identity() instanceof PositionIdentity p)
            || !(t.sources.get(p.id()) instanceof PositionFieldKey key) || key.tp() == 0) {
            return null;
        }
        if (typeParameterSlot(t, field.owner(), field.name(), field.type(), null) == key.tp()) return null;
        return t.slotTypeParameters.get(key.tp());
    }

    /**
     * VFCANON: a container decoded from a stored summary, exchanged for the one of its definition, keyed as a
     * computation keys it when its components carry the names a computation gives them, else as a translation does;
     * itself when it is the first. It is made before it is keyed, as its fields' types may name it; such a container
     * names a type of its own in its key and so never matches another.
     */
    public static TypeInfo decodedContainer(Runtime runtime, TypeInfo made) {
        Table t = DECODED ? table(runtime) : null;
        if (t == null) return made;
        TypeInfo enclosing = made.compilationUnitOrEnclosingType().getRight();
        String simpleName = made.simpleName();
        String name = simpleName.startsWith("§") ? simpleName.substring(1) : simpleName;
        List<FieldInfo> fields = made.fields();
        boolean computed = !KEEP_CONTAINER_ORIGIN && fields.stream().allMatch(fi ->
                VirtualFieldComputer.baseComponentName(fi.name()).equals(VirtualFieldComputer.computedComponentName(fi)));
        return container(t, computed ? 'C' : 'T', enclosing, name, fields, () -> made);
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
        Table t = table(runtime);
        if (t == null || field.owner() == newOwner) return field.withOwner(newOwner);
        FieldInfo r;
        if (UNIFIED && !KEEP_REOWNED && field.name().startsWith(VirtualFieldComputer.VF_CHAR)) {
            String name = field.name();
            ParameterizedType type = field.type();
            Object key = new UnifiedFieldKey(new Id(newOwner), name, typeId(t, type, true), type);
            if (IDENT_POSITION) key = new SlottedKey(key, typeParameterSlot(t, newOwner, name, type, field));
            r = t.get(key,
                    () -> equalityFieldKey(t, newOwner, name, type, field),
                    () -> VirtualFieldComputer.newFieldKeepName(runtime, name, type, newOwner));
        } else if (UNIFIED && !KEEP_REOWNED) {
            // a copy re-owned again is its declaration re-owned: one object per declaration and owner
            FieldInfo declaration = t.declarations.getOrDefault(new Id(field), field);
            if (declaration.owner() == newOwner) return declaration;
            r = t.get(new ReownedKey(new Id(declaration), new Id(newOwner)), () -> {
                FieldInfo copy = declaration.withOwner(newOwner);
                t.declarations.put(new Id(copy), declaration);
                return copy;
            });
        } else {
            r = t.get(new ReownedKey(new Id(field), new Id(newOwner)), () -> field.withOwner(newOwner));
        }
        if (VirtualNameCensus.ON) VirtualNameCensus.field('R', r);
        return r;
    }

    private static FieldInfo field(Table t, char kind, TypeInfo owner, String name, ParameterizedType type,
                                   Object source, Supplier<FieldInfo> make) {
        if (t == null) return make.get();
        Object key = UNIFIED ? new UnifiedFieldKey(new Id(owner), (KEEP_ORIGIN ? kind + ":" : "") + name,
                typeId(t, type, true), type)
                : new FieldKey(kind, new Id(owner), name, TypeKey.of(type));
        // VFIDENT=position: the type parameter whose content it holds is part of what it is: one name and type (a
        // String '§$') can hold P's content and R's, two objects
        if (IDENT_POSITION && UNIFIED) key = new SlottedKey(key, typeParameterSlot(t, owner, name, type, source));
        FieldInfo r = t.get(key, UNIFIED ? () -> equalityFieldKey(t, owner, name, type, source) : null, make);
        if (VirtualNameCensus.ON) VirtualNameCensus.field(kind, r);
        return r;
    }

    private static TypeInfo container(Table t, char kind, TypeInfo enclosing, String name, List<FieldInfo> components,
                                      Supplier<TypeInfo> make) {
        if (t == null) return make.get();
        Object key;
        if (UNIFIED) {
            // a computed container makes its fields from the components' types alone (their names follow): the
            // components' owners are not part of it; a translated one adopts the components themselves
            List<Component> parts = components.stream()
                    .map(fi -> kind == 'C' && !KEEP_CONTAINER_ORIGIN
                            // a type parameter's component is made anew, without the wildcard: '? extends E' is 'E'
                            ? new Component(VirtualFieldComputer.computedComponentName(fi), 0,
                            typeId(t, fi.type(), fi.type().typeParameter() == null),
                            fi.type().typeParameter() == null ? fi.type() : null)
                            : new Component(fi.name(), OWN_CONTAINER_FIELDS ? 0 : t.infoId(fi.owner()),
                            typeId(t, fi.type(), true), fi.type()))
                    .toList();
            key = new UnifiedContainerKey(kind, new Id(enclosing), name, parts);
        } else {
            List<FieldKey> parts = components.stream()
                    .map(fi -> new FieldKey('F', new Id(fi.owner()), fi.name(), TypeKey.of(fi.type())))
                    .toList();
            key = new ContainerKey(kind, new Id(enclosing), name, parts);
        }
        TypeInfo r = t.get(key, IDENT_POSITION ? () -> new PositionContainerKey(components.stream().map(fi -> equalityTypeId(t, fi.type())).toList())
                : UNIFIED ? () -> new EqualityContainerKey(name,
                components.stream().map(fi -> VirtualFieldComputer.baseComponentName(fi.name())).toList(),
                components.stream().map(fi -> equalityTypeId(t, fi.type())).toList()) : null, make);
        if (VirtualNameCensus.ON) VirtualNameCensus.container(kind, r);
        return r;
    }

    private static Object equalityFieldKey(Table t, TypeInfo owner, String name, ParameterizedType type,
                                           Object source) {
        if (!IDENT_POSITION) return new EqualityFieldKey(t.infoId(owner), name, equalityTypeId(t, type));
        char slot = owner.isSynthetic() ? 'N' : isModification(name, type) ? 'M' : 'H';
        int tp = slot != 'H' ? 0 : typeParameterSlot(t, owner, name, type, source);
        return new PositionFieldKey(t.infoId(owner), slot, slot == 'H' ? null : name, tp, equalityTypeId(t, type));
    }

    private record SlottedKey(Object key, int tp) {
    }

    private static TypeInfo enclosing(TypeInfo typeInfo) {
        var e = typeInfo.compilationUnitOrEnclosingType();
        return e.isRight() ? e.getRight() : null;
    }

    // the type parameter whose content a hidden-content field holds, from what it is made of (see slotOf); 0 for none
    private static int typeParameterSlot(Table t, TypeInfo owner, String name, ParameterizedType type, Object source) {
        if (owner.isSynthetic() || isModification(name, type)) return 0;
        if (isContainer(type)) {
            int kept = containerSlot(t, owner, type, source);
            if (kept != 0) return kept;
        }
        int candidate = switch (source) {
            case FieldInfo field -> slotOf(t, field);
            case TypeParameter formal -> typeParameterSlot(t, formal);
            case null, default -> typeParameterSlot(t, type);
        };
        // a list of slots that is not kept counts as none
        return onOwner(t, owner, type, t.tuple(candidate) != null ? 0 : candidate);
    }

    private static boolean isContainer(ParameterizedType type) {
        return type.typeInfo() != null && type.typeInfo().isSynthetic();
    }

    // the slots of a container field decoded from a stored summary, as they were written (slots)
    private record DecodedSlots(List<TypeParameter> typeParameters) {
    }

    /*
     The slot of a container field: the list of its components' slots, when they are type parameters of the owner's
     hierarchy and not the owner's own, one by one; else 0, and the rules for one slot hold. A type's own container
     has one component per type parameter of the type: its components' slots are the type's own. Re-owned onto a
     subtype they stay what they are: for 'interface Quad<A, B, C, D> extends P1<A, B>, P2<C, D>', P1's container
     and P2's are two positions of a Quad, of one layout (review, 2026-12-04).
     */
    private static int containerSlot(Table t, TypeInfo owner, ParameterizedType type, Object source) {
        List<Integer> slots = switch (source) {
            case FieldInfo field -> componentSlots(t, field);
            case DecodedSlots(List<TypeParameter> tps) -> tps.stream().map(tp -> typeParameterSlot(t, tp)).toList();
            case null, default -> null;
        };
        if (slots == null || slots.size() != type.typeInfo().fields().size()) return 0;
        Map<Integer, Integer> toOwn = ownSlots(t, owner);
        slots = slots.stream().map(slot -> toOwn.getOrDefault(slot, slot)).toList();
        List<Integer> own = owner.typeParameters().stream().map(tp -> typeParameterSlot(t, tp)).toList();
        if (slots.equals(own) || !hierarchySlots(t, owner).containsAll(slots)) return 0;
        return t.typeId(new TypeShape(6, 0, 0, null, List.copyOf(slots), 0));
    }

    // the slots of the components of a container field: those of its key, else its owner's own type parameters
    private static List<Integer> componentSlots(Table t, FieldInfo field) {
        if (!isContainer(field.type())) return null;
        if (field.identity() instanceof PositionIdentity p && t.sources.get(p.id()) instanceof PositionFieldKey key) {
            List<Integer> tuple = t.tuple(key.tp());
            if (tuple != null) return tuple;
        }
        List<TypeParameter> own = field.owner().typeParameters();
        if (own.size() != field.type().typeInfo().fields().size()) return null;
        return own.stream().map(tp -> typeParameterSlot(t, tp)).toList();
    }

    /*
     A position is the owner's: a slot taken from a field of another owner (a translation that moves Optional's T
     content onto the List it holds) is one of the owner's own type parameters, or, when the owner has exactly one,
     that one, as a computed field of that owner has it (TestSupplier: 'xList.§es' and 'xList.§t‹Optional›s' were
     one list's elements). An owner of several keeps the slot it was given: which of them it is, is not known. An
     owner without type parameters has one, the content (slot 0), unless the slot is one of an enclosing type's: an
     inner class of a Map<K, V> can hold K's content and V's apart (TestToArrayFaceLink: 'concrete.§t‹Iterable›s'
     on a String[]).
     First of all: a slot that is one of several the owner has through its whole hierarchy stays what it is. K's and
     V's content of a 'class SS extends HashMap<String, String>' or a 'class One<X> extends HashMap<X, String>' are
     two positions, though SS declares no type parameter and One a single one (review, 2026-12-04). With one
     position in the hierarchy the rules above hold: there is nothing to keep apart.
     */
    // (the rule for a container field's slot is containerSlot)
    private static int onOwner(Table t, TypeInfo owner, ParameterizedType type, int candidate) {
        List<TypeParameter> own = owner.typeParameters();
        // one of several positions the owner has through its supertypes: its own, whatever the owner declares.
        // Not for a field typed by a method's type parameter: its owner is the type that declares the method, a
        // home for the field and not what holds the content (Guava's CompactHashMap.KeySetView.toArray(T[]):
        // 'toArray.§$s' and 'toArray.§t‹Iterable›s' were two, KeySetView having K's and V's position)
        boolean home = type.typeParameter() != null && type.typeParameter().getOwner().isRight();
        if (candidate != 0 && !home) candidate = ownSlots(t, owner).getOrDefault(candidate, candidate);
        if (candidate != 0 && !home) {
            java.util.Set<Integer> slots = hierarchySlots(t, owner);
            if (slots.size() > 1 && slots.contains(candidate)) return candidate;
        }
        if (own.isEmpty()) {
            if (candidate == 0) return 0;
            for (TypeInfo outer = enclosing(owner); outer != null; outer = enclosing(outer)) {
                for (TypeParameter tp : outer.typeParameters()) {
                    if (typeParameterSlot(t, tp) == candidate) return candidate;
                }
            }
            return 0;
        }
        for (TypeParameter tp : own) {
            if (typeParameterSlot(t, tp) == candidate) return candidate;
        }
        return own.size() == 1 ? typeParameterSlot(t, own.getFirst()) : candidate;
    }

    /*
     A supertype's type parameter that the owner binds to one of its own, through any path of its hierarchy, is that
     own one. The root of a type parameter follows one path only, the first supertype it is handed to: for
     'interface OneSize<T, E> extends Subject<T>, Container<T, E>', T's root is Subject's, and Container's T was
     another position of a OneSize, though it is T (Guava's OneSizeTestContainerGenerator, 2026-12-04).
     */
    private static Map<Integer, Integer> ownSlots(Table t, TypeInfo owner) {
        Id key = new Id(owner);
        Map<Integer, Integer> known = t.ownSlots.get(key);
        if (known != null) return known;
        Map<Integer, Integer> result = new java.util.HashMap<>();
        if (!owner.typeParameters().isEmpty()) {
            Map<TypeParameter, TypeParameter> self = new java.util.IdentityHashMap<>();
            for (TypeParameter tp : owner.typeParameters()) self.put(tp, tp);
            bind(t, owner, self, result, new java.util.HashSet<>());
        }
        Map<Integer, Integer> copy = Map.copyOf(result);
        t.ownSlots.put(key, copy);
        return copy;
    }

    // bound: the type parameters of 'type' that are, unchanged, one of the owner's
    private static void bind(Table t, TypeInfo type, Map<TypeParameter, TypeParameter> bound,
                             Map<Integer, Integer> result, java.util.Set<TypeInfo> seen) {
        if (!seen.add(type)) return;
        List<ParameterizedType> supers = new java.util.ArrayList<>();
        if (type.parentClass() != null) supers.add(type.parentClass());
        supers.addAll(type.interfacesImplemented());
        for (ParameterizedType st : supers) {
            TypeInfo sti = st.typeInfo();
            if (sti == null) continue;
            List<ParameterizedType> ps = st.parameters();
            List<TypeParameter> formals = sti.typeParameters();
            Map<TypeParameter, TypeParameter> next = new java.util.IdentityHashMap<>();
            for (int i = 0; i < ps.size() && i < formals.size(); i++) {
                ParameterizedType p = ps.get(i);
                TypeParameter own = p.typeParameter() == null || p.arrays() != 0 || p.wildcard() != null ? null
                        : bound.get(p.typeParameter());
                if (own == null) continue;
                next.put(formals.get(i), own);
                int from = typeParameterSlot(t, formals.get(i));
                int to = typeParameterSlot(t, own);
                if (from != to) result.putIfAbsent(from, to);
            }
            if (!next.isEmpty()) bind(t, sti, next, result, seen);
        }
    }

    // the type parameters (as slots, by their roots) of a type and of all its supertypes
    private static java.util.Set<Integer> hierarchySlots(Table t, TypeInfo owner) {
        Id key = new Id(owner);
        java.util.Set<Integer> known = t.hierarchySlots.get(key);
        if (known != null) return known;
        java.util.Set<Integer> slots = new java.util.HashSet<>();
        for (TypeParameter tp : owner.typeParameters()) slots.add(typeParameterSlot(t, tp));
        for (TypeInfo superType : owner.superTypesExcludingJavaLangObject()) {
            for (TypeParameter tp : superType.typeParameters()) slots.add(typeParameterSlot(t, tp));
        }
        java.util.Set<Integer> result = java.util.Set.copyOf(slots);
        t.hierarchySlots.put(key, result);
        return result;
    }

    /*
     VFIDENT=position: the type parameter whose content a field holds: the one of its key when it has a position
     (a field made by a translation inherits it from the field it translates, see translatedField), else its own
     type's, when that is a type parameter
     */
    private static int slotOf(Table t, FieldInfo field) {
        Object identity = field.identity();
        if (identity instanceof PositionIdentity p && t.sources.get(p.id()) instanceof PositionFieldKey key) {
            return key.tp();
        }
        return typeParameterSlot(t, field.type());
    }

    private static int typeParameterSlot(Table t, ParameterizedType type) {
        return type.typeParameter() == null ? 0 : typeParameterSlot(t, type.typeParameter());
    }

    // by its root (see root): Collection's E and List's E are one position of a List, its elements
    private static int typeParameterSlot(Table t, TypeParameter declared) {
        TypeParameter tp = root(t, declared);
        int owner = tp.getOwner().isLeft() ? t.infoId(tp.getOwner().getLeft())
                : t.methodId(tp.getOwner().getRight().fullyQualifiedName());
        int id = t.typeId(new TypeShape(1, owner, tp.getIndex(), null, List.of(), 0));
        t.slotTypeParameters.putIfAbsent(id, tp);
        return id;
    }

    // the modification field: '§m', or '§m' and a type parameter's name for an array of it, of type AtomicBoolean (a
    // hidden-content field never starts with '§m' with that type: a type parameter M's is '§m'', typed M)
    static boolean isModification(String name, ParameterizedType type) {
        return type.arrays() == 0 && type.typeInfo() != null
               && "java.util.concurrent.atomic.AtomicBoolean".equals(type.typeInfo().fullyQualifiedName())
               && name.startsWith(VirtualFieldComputer.VF_CHAR + "m");
    }

    /**
     * The identity of the types a type names, as a key part (VFCANON), next to the type itself: a type parameter is
     * its owner (a type or a method) and index, a synthetic type (a container) a number of its own, as its name is
     * not unique. Nullability and annotations are left to the type's equals.
     *
     * @param wildcard whether the outermost wildcard counts
     */
    private static int typeId(Table t, ParameterizedType pt, boolean wildcard) {
        TypeParameter tp = pt.typeParameter();
        String w = wildcard && pt.wildcard() != null ? pt.wildcard().toString() : null;
        TypeShape shape;
        if (tp != null) {
            int owner = tp.getOwner().isLeft() ? t.infoId(tp.getOwner().getLeft())
                    : t.methodId(tp.getOwner().getRight().fullyQualifiedName());
            shape = new TypeShape(1, owner, tp.getIndex(), w, List.of(), pt.arrays());
        } else if (pt.typeInfo() == null) {
            shape = new TypeShape(2, 0, 0, w, List.of(), pt.arrays());
        } else {
            List<ParameterizedType> ps = pt.parameters();
            List<Integer> parameters;
            if (ps.isEmpty()) {
                parameters = List.of();
            } else {
                Integer[] ids = new Integer[ps.size()];
                for (int i = 0; i < ids.length; i++) ids[i] = typeId(t, ps.get(i), true);
                parameters = List.of(ids);
            }
            shape = new TypeShape(0, t.infoId(pt.typeInfo()), 0, w, parameters, pt.arrays());
        }
        return t.typeId(shape);
    }

    /**
     * VFCANON, stage 3: a type as equality sees it: a wildcard '? extends X' is X and '?' Object ('? super X' stays),
     * a type's type parameter is the topmost supertype parameter it is handed to unchanged; nullability and annotations
     * do not count.
     */
    /*
     VFIDENT=slot: a virtual field or component whose type is a concrete type (not a type parameter, not a container)
     is a slot, whatever the payload's static type: a list's elements are one thing seen as ChatMessage or as
     SystemMessage (langchain4j SystemMessage.findAll: under 'loose' the result's elements were no longer a subset of
     the argument's, 2026-12-03). Only the arrays count.
     */
    /*
     VFIDENT=shape: only the structure counts: whether the type is a container, which one (by its own equality: the
     layout of its components), and the arrays. A type parameter is a view as much as a concrete payload is: Guava's
     Ordering.max lost 'max ∈ iterable.§es' under 'slot', §es typed by Iterable's E in one place, by the method's E in
     the other (2026-12-03).
     */
    private static int equalityTypeId(Table t, ParameterizedType pt) {
        if (IDENT_SHAPE) {
            TypeInfo ti = pt.typeInfo();
            Integer container = ti != null && ti.isSynthetic() ? t.containerEqualityIds.get(new Id(ti)) : null;
            return container != null ? t.typeId(new TypeShape(3, container, 0, null, List.of(), pt.arrays()))
                    : t.typeId(new TypeShape(5, 0, 0, null, List.of(), pt.arrays()));
        }
        // '?' (no type named) is a slot too: requireStringList's 'List<?>' elements are its result's String ones
        if (IDENT_SLOT && pt.typeParameter() == null && (pt.typeInfo() == null || !pt.typeInfo().isSynthetic())) {
            return t.typeId(new TypeShape(5, 0, 0, null, List.of(), pt.arrays()));
        }
        return looseTypeId(t, pt);
    }

    private static int looseTypeId(Table t, ParameterizedType pt) {
        TypeParameter tp = pt.typeParameter();
        String w = pt.wildcard() != null && pt.wildcard().isSuper() ? pt.wildcard().toString() : null;
        TypeShape shape;
        if (tp != null) {
            TypeParameter root = root(t, tp);
            int owner = root.getOwner().isLeft() ? t.infoId(root.getOwner().getLeft())
                    : t.methodId(root.getOwner().getRight().fullyQualifiedName());
            shape = new TypeShape(1, owner, root.getIndex(), w, List.of(), pt.arrays());
        } else if (pt.typeInfo() == null) {
            int object = t.infoIds.computeIfAbsent("java.lang.Object", t::number);
            shape = new TypeShape(0, object, 0, w, List.of(), pt.arrays());
        } else {
            List<ParameterizedType> ps = pt.parameters();
            List<Integer> parameters;
            if (ps.isEmpty()) {
                parameters = List.of();
            } else {
                Integer[] ids = new Integer[ps.size()];
                for (int i = 0; i < ids.length; i++) ids[i] = looseTypeId(t, ps.get(i));
                parameters = List.of(ids);
            }
            // a container by its equality number: two containers of one definition for equality are one type
            Integer container = pt.typeInfo().isSynthetic() ? t.containerEqualityIds.get(new Id(pt.typeInfo())) : null;
            shape = container != null ? new TypeShape(3, container, 0, w, parameters, pt.arrays())
                    : new TypeShape(0, t.infoId(pt.typeInfo()), 0, w, parameters, pt.arrays());
        }
        return t.typeId(shape);
    }

    // a type's type parameter handed on unchanged to a supertype ('class B<E> extends A<E>') is that supertype's;
    // the parent class first, then the interfaces in declaration order
    private static TypeParameter root(Table t, TypeParameter tp) {
        if (!tp.getOwner().isLeft()) return tp;
        return t.roots.computeIfAbsent(new Id(tp), _ -> {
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
                        if (p.typeParameter() == current && p.arrays() == 0 && p.wildcard() == null) {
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
}
