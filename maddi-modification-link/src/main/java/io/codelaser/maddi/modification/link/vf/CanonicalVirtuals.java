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
 * The table is the model's, kept by its runtime ({@link Runtime#modelLocal}, D3), and always on: objects made while
 * loading stored summaries, or outside the analyzer, are canonical too, two models never share one, and the table
 * goes when the model goes.
 * <p>
 * Equality (stage 4, the default since stage 6; docs/design/virtual-identity-plan.md): every definition is given an
 * identity before it is published, and a virtual field equals another when it stands for the same position: the
 * owner, the slot (the modification, or the hidden content: the type parameter whose content it holds) and the
 * shape, never the name. One scope has one type, and so one modification and one hidden content of each shape: two
 * different positions of one scope cannot compare equal. A container is equal to another of the same layout (its
 * components' shapes), a component to the one at its index. The identity names the position
 * ({@link PositionIdentity}): variables through the field are named by it ({@code FieldInfo#variableName}),
 * whichever of the equal fields made them, so that a name never depends on which came first.
 * <p>
 * Gate {@code VFNAMECHECK=<file>}: a census of names shared by distinct objects ({@link VirtualNameCensus}).
 */
public final class CanonicalVirtuals {

    /*
     The identity of a definition: a container's. Equal by its number; hashed and ordered by its token, the equality key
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

    /** the identity of a position, with the name variables through it carry */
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
     * A container's component, by the container's identity and its index, with its name and the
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

    /**
     * Stage 5: a tie-break for two variables of one name, by the tokens of the identities along their chains. For a
     * sort by name: {@code comparing(Variable::fullyQualifiedName).thenComparing(TIE_BREAK)}.
     */
    public static final Comparator<Variable> TIE_BREAK = (a, b) -> {
        if (a == b) return 0;
        return chainToken(a).compareTo(chainToken(b));
    };

    /** Variable#compareTo, with the tie-break */
    public static final Comparator<Variable> VARIABLE_ORDER = ((Comparator<Variable>) Variable::compareTo)
            .thenComparing(TIE_BREAK);

    /** the tokens of the identities along a variable's chain, "" without identities */
    public static String chainToken(Variable v) {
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

    private record ReownedKey(Id field, Id owner) {
    }

    // #251 option A: the one real field of a name on a type that does not have it
    private record OneFieldKey(Id owner, String name) {
    }

    /** a real field's copy on a type that does not have it: two declarations of one name are two fields there (#251) */
    private record RealFieldIdentity(FieldInfo declaration, TypeInfo owner) {
    }

    // the type exactly (equals) and by the identity of the types it names (typeId); a virtual field's slot follows
    // (SlottedKey)
    private record UnifiedFieldKey(Id owner, String name, int typeId, ParameterizedType type) {
    }

    // a component: its name, its type id, and its type exactly where the container keeps it (null: a type
    // parameter's, which the container makes anew)
    private record Component(String name, int typeId, ParameterizedType type) {
    }

    /*
     Stage 3: a type as a key part, by small numbers: kind 0 a type (base: the id of the type it names), 1 a
     type parameter (base: its owner's id, and its index), 2 a type that names none ('?'); the outermost wildcard where
     it counts, the parameters' ids, the arrays. Interned per table to an id of its own, so that a key holds an int,
     and a lookup builds no string.
     */
    private record TypeShape(int kind, int base, int index, String wildcard, List<Integer> parameters, int arrays) {
    }


    /*
     The key a virtual field is compared by: its owner, its slot ('M' the modification, 'H' the hidden content; 'N' a
     field of a synthetic owner, which keeps its name), the type parameter whose content it holds (tp, a TypeShape
     number, 0 for none: P's and R's content on one owner are two positions, whatever they are bound to) and its shape
     (equalityTypeId). The modification of an array of a type parameter ('§mT') keeps its name: it is not '§m'.
     */
    private record PositionFieldKey(int owner, char slot, String name, int tp, int typeId, int component) {
    }

    /*
     'component': for a field made on a container from one of its components, under another name, the index of that
     component, else -1. The translation of '§k' and of '§v' of a '§KV' to a call whose K and V are both '$' gives two
     fields '§KV.§$', of one shape: without the index they were equal, at two positions, and which of them a map of
     variables answered with followed the order of arrival (notes/alias-faces-design.md section 30; Bart,
     2026-12-08: the position tells them apart, the name is for tests and decoration). Gate NOCOMPONENTIDENTITY.
     */
    private static final boolean COMPONENT_IDENTITY =
            !io.codelaser.maddi.modification.link.impl.Gate.isSet("NOCOMPONENTIDENTITY");

    /*
     The key a container is compared by: its layout, the shapes of its components. A component's index is its position:
     the index of the type parameter of the type whose content the container is, also for a translated container,
     which keeps the components in the order of the one it translates.
     */
    private record PositionContainerKey(List<Integer> typeIds) {
    }

    // kind: who made it, 'C' a computation (its components named as a computation names them), 'T' a translation
    private record UnifiedContainerKey(char kind, Id enclosing, String name, List<Component> components) {
    }

    private static final class Ref<T> extends WeakReference<T> {
        final Object key;

        Ref(T referent, Object key, ReferenceQueue<Object> queue) {
            super(referent, queue);
            this.key = key;
        }
    }

    /**
     * The objects of one model (D3: per model, as long as the model).
     */
    private static final class Table {
        final ReferenceQueue<Object> queue = new ReferenceQueue<>();
        final Map<Object, Ref<?>> cache = new ConcurrentHashMap<>();
        // an id per type or method named (a real one by its name, a synthetic one, whose name is not unique,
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
                    case PositionFieldKey(int owner, char slot, String name, int tp, int typeId, int component) ->
                            token(owner, visiting) + "." + slot + (name == null ? "" : name)
                            + (component < 0 ? "" : "#" + component)
                            + (tp == 0 ? "" : "@" + token(tp, visiting)) + ":" + token(typeId, visiting);
                    case PositionContainerKey(List<Integer> typeIds) -> {
                        StringBuilder sb = new StringBuilder("{");
                        for (int i = 0; i < typeIds.size(); i++) {
                            if (i > 0) sb.append(',');
                            sb.append(token(typeIds.get(i), visiting));
                        }
                        yield sb.append('}').toString();
                    }
                    case null, default -> "?" ;
                };
            } finally {
                visiting.remove(id);
            }
        }

        // stage 3: a type parameter to the topmost supertype parameter it is handed to unchanged
        final Map<Id, TypeParameter> roots = new ConcurrentHashMap<>();
        // the identity of a definition, by the key it is compared by; for the census also by the key it is made by
        final Map<Object, Integer> exactIds = new ConcurrentHashMap<>();
        final Map<Object, Integer> equalityIds = new ConcurrentHashMap<>();
        // a container's equality number, for the types that name it (equalityTypeId)
        final Map<Id, Integer> containerEqualityIds = new ConcurrentHashMap<>();
        // a re-owned real field, to the declaration it was made from
        final Map<Id, FieldInfo> declarations = new ConcurrentHashMap<>();
        // #251 option A (opt-out NOONEREALFIELD): per supertype and name, the instance fields of its subtypes that carry that
        // name, registered before linking (registerFieldDeclarations); and the fields made from them
        final Map<OneFieldKey, java.util.Set<FieldInfo>> declarationsBelow = new ConcurrentHashMap<>();
        final Map<Id, OneFieldKey> oneFields = new ConcurrentHashMap<>();
        // the type parameter of each tp number (PositionFieldKey.tp), for its name
        final Map<Integer, TypeParameter> slotTypeParameters = new ConcurrentHashMap<>();
        // a field a translation made from a container's component, on that container: the component's index
        // (componentOf)
        final Map<Id, Integer> componentIndex = new ConcurrentHashMap<>();
        // the slots of an owner's whole hierarchy (hierarchySlots)
        final Map<Id, java.util.Set<Integer>> hierarchySlots = new ConcurrentHashMap<>();
        // a supertype's slot to the owner's own type parameter's that it is bound to (ownSlots)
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
            componentIndex.clear();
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
                // its identity, before it is published; a racing maker of the same key gets the same numbers
                // fresh[0]: a new key made by (not one made again after its object was collected); fresh[1]: a new
                // equality identity
                boolean[] fresh = new boolean[2];
                if (VirtualNameCensus.ON) {
                    exactIds.computeIfAbsent(key, _ -> {
                        fresh[0] = true;
                        return counter.incrementAndGet();
                    });
                }
                Object eq = equalityKey.get();
                equalityIds.computeIfAbsent(eq, _ -> {
                    fresh[1] = true;
                    return number(eq);
                });
                if (VirtualNameCensus.ON && fresh[0]) VirtualNameCensus.identity(!fresh[1], made);
                int eqId = equalityIds.get(eq);
                if (made instanceof TypeInfo container) containerEqualityIds.put(new Id(container), eqId);
                givePositionIdentity(made, eqId, tokens.computeIfAbsent(eqId, this::token), eq);
            }
            Ref<?> raced = cache.compute(key, (_, current) -> {
                Object value = current == null ? null : current.get();
                return value != null ? current : new Ref<>(made, key, queue);
            });
            T winner = (T) raced.get();
            return winner != null ? winner : made;
        }

        /*
         The name of a position, from its key alone: the modification's own ('§m', '§mT'); for hidden
         content '§', the type parameter whose content it is, its shape and an 's' per array. The type parameter is
         written as a computed field writes it ('p', 'r'; exactly as declared when two of one owner lower-case alike)
         when it is one of the field's owner (of a container's enclosing type), else that and its owner in '‹›'; a
         shape is '$' for a type that is no container and '<' its components '>' for a container, a component's arrays
         written 'S', its shape left out when it has a type parameter and is no container (Map's '§<kv>s', a list of
         String arrays' '§$ss', P's content '§p'). A component is named so too, with the repeat mark for the second
         and later of one name ('§$', '§$~2'). Two positions of one owner never share a name.
         */
        // before the object is published, so that no hash of it was taken before
        private void givePositionIdentity(Object made, int id, String token, Object eq) {
            if (made instanceof FieldInfo fi) {
                if (fi.identity() == null) {
                    String name = eq instanceof PositionFieldKey(int owner, char slot, String own, int tp, int typeId, int component)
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

    // D3: one table per model, kept by its runtime
    private static Table table(Runtime runtime) {
        if (NAME_UNICITY) SEEN.put(runtime, Boolean.TRUE);
        return runtime.modelLocal(CanonicalVirtuals.class, Table::new);
    }

    /*
     Diagnostic NAMEUNICITY (no behaviour change): when an analysis ends, sharedNames on every model the analysis used,
     the check TestVirtualNameUnicity makes on one type, over a whole corpus. Prints "NAMEUNICITY <n> names" and the
     names, each with the identities behind it.
     */
    private static final boolean NAME_UNICITY = System.getenv("NAMEUNICITY") != null;
    private static final Map<Runtime, Boolean> SEEN = java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    private static void reportNameUnicity() {
        List<Runtime> runtimes;
        synchronized (SEEN) {
            runtimes = List.copyOf(SEEN.keySet());
        }
        for (Runtime runtime : runtimes) {
            List<String> shared = sharedNames(runtime);
            System.out.println("NAMEUNICITY " + shared.size() + " names, table " + size(runtime));
            shared.forEach(n -> System.out.println("NAMEUNICITY   " + n));
        }
    }

    private static final java.util.concurrent.atomic.AtomicInteger ANALYSES = new java.util.concurrent.atomic.AtomicInteger();

    private CanonicalVirtuals() {
    }

    /** an analysis starts: the census (VFNAMECHECK) counts from the first running one */
    public static void beginAnalysis() {
        if (ANALYSES.incrementAndGet() == 1) VirtualNameCensus.begin();
    }

    /** an analysis ends; when no other one runs, the census reports */
    public static void endAnalysis() {
        if (ANALYSES.decrementAndGet() <= 0) {
            ANALYSES.set(0);
            VirtualNameCensus.report();
            if (NAME_UNICITY) reportNameUnicity();
        }
    }

    /** for tests: the number of entries of the table this model uses */
    public static int size(Runtime runtime) {
        return table(runtime).cache.size();
    }

    /**
     * For tests (stage 6, the census as a check): the names that unequal virtual fields of this model's table give the
     * variables through them, as {@code FieldReference} writes a field's part of a name (its identity's owner name or
     * its owner's, and its identity's name), each with the identities behind it. Two positions never print alike, so
     * the list is empty; a field named otherwise than by its position shows here.
     */
    public static List<String> sharedNames(Runtime runtime) {
        Map<String, java.util.Set<Object>> byName = new java.util.TreeMap<>();
        for (Ref<?> ref : table(runtime).cache.values()) {
            if (!(ref.get() instanceof FieldInfo fi)) continue;
            String ownerName = fi.identity() instanceof FieldInfo.NamedIdentity named ? named.ownerName() : null;
            String name = (ownerName != null ? ownerName : fi.owner().fullyQualifiedName()) + "." + fi.variableName();
            byName.computeIfAbsent(name, _ -> new java.util.HashSet<>())
                    .add(fi.identity() != null ? fi.identity() : new Id(fi));
        }
        return byName.entrySet().stream().filter(e -> e.getValue().size() > 1)
                .map(e -> e.getKey() + " " + e.getValue()).toList();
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
     * the field it translates: it holds the content of the type parameter that one holds.
     */
    public static FieldInfo translatedField(Runtime runtime, TypeInfo owner, String name, ParameterizedType type,
                                            FieldInfo source, Supplier<FieldInfo> make) {
        return field(table(runtime), 'T', owner, name, type, source, make);
    }

    /**
     * A container made by a translation, one per enclosing type, name and fields. When the components carry the
     * names a computed container gives them, it is the computed container ({@code makeAsComputed}).
     */
    public static TypeInfo translatedContainer(Runtime runtime, TypeInfo enclosing, String name,
                                               List<FieldInfo> components, Supplier<TypeInfo> make,
                                               Supplier<TypeInfo> makeAsComputed) {
        Table t = table(runtime);
        if (components.stream()
                .allMatch(fi -> VirtualFieldComputer.baseComponentName(fi.name())
                        .equals(VirtualFieldComputer.computedComponentName(fi)))) {
            return container(t, 'C', enclosing, name, components, makeAsComputed);
        }
        return container(t, 'T', enclosing, name, components, make);
    }

    /**
     * A virtual field decoded from a stored summary, the one of its owner, name and type, as a computation
     * makes it.
     */
    public static FieldInfo decodedField(Runtime runtime, TypeInfo owner, String name, ParameterizedType type,
                                         Supplier<FieldInfo> make) {
        return decodedField(runtime, owner, name, type, (TypeParameter) null, make);
    }

    /**
     * A virtual field decoded with the type parameter whose content it holds ({@link #slot}), as it
     * was written: its type alone does not say it (P's content bound to String is a String '§$').
     */
    public static FieldInfo decodedField(Runtime runtime, TypeInfo owner, String name, ParameterizedType type,
                                         TypeParameter slot, Supplier<FieldInfo> make) {
        return field(table(runtime), 'C', owner, name, type, slot, make);
    }

    /**
     * A virtual field decoded with the component of its owner, a container, that it stands for
     * ({@link #component}), as it was written: name and type do not say it.
     */
    public static FieldInfo decodedComponentField(Runtime runtime, TypeInfo owner, String name, ParameterizedType type,
                                                  int component, Supplier<FieldInfo> make) {
        return fieldAt(table(runtime), 'C', owner, name, type, null, isContainerType(owner) ? component : null, make);
    }

    /** as {@link #decodedField}, with what {@link #slots} gave when the field was written */
    public static FieldInfo decodedField(Runtime runtime, TypeInfo owner, String name, ParameterizedType type,
                                         List<TypeParameter> slots, Supplier<FieldInfo> make) {
        Object source = slots.isEmpty() ? null : slots.size() == 1 ? slots.getFirst() : new DecodedSlots(slots);
        return field(table(runtime), 'C', owner, name, type, source, make);
    }

    /**
     * What is to be written with a virtual field for its slot: nothing, the type parameter whose
     * content it holds ({@link #slot}), or, for a container field of a supertype's type parameters, those.
     */
    public static List<TypeParameter> slots(Runtime runtime, FieldInfo field) {
        Table t = table(runtime);
        if (field.identity() instanceof PositionIdentity p
            && t.sources.get(p.id()) instanceof PositionFieldKey key) {
            List<Integer> tuple = t.tuple(key.tp());
            if (tuple != null) return tuple.stream().map(t.slotTypeParameters::get).toList();
        }
        TypeParameter one = slot(runtime, field);
        return one == null ? List.of() : List.of(one);
    }

    /**
     * The type parameter (a root) whose content a virtual field holds, to be written with it; null
     * when it holds none, or when its type says it already.
     */
    public static TypeParameter slot(Runtime runtime, FieldInfo field) {
        Table t = table(runtime);
        if (!(field.identity() instanceof PositionIdentity p)
            || !(t.sources.get(p.id()) instanceof PositionFieldKey key) || key.tp() == 0) {
            return null;
        }
        if (typeParameterSlot(t, field.owner(), field.name(), field.type(), null) == key.tp()) return null;
        return t.slotTypeParameters.get(key.tp());
    }

    /**
     * A container decoded from a stored summary, exchanged for the one of its definition, keyed as a
     * computation keys it when its components carry the names a computation gives them, else as a translation does;
     * itself when it is the first. It is made before it is keyed, as its fields' types may name it; such a container
     * names a type of its own in its key and so never matches another.
     */
    public static TypeInfo decodedContainer(Runtime runtime, TypeInfo made) {
        Table t = table(runtime);
        TypeInfo enclosing = made.compilationUnitOrEnclosingType().getRight();
        String simpleName = made.simpleName();
        String name = simpleName.startsWith("§") ? simpleName.substring(1) : simpleName;
        List<FieldInfo> fields = made.fields();
        boolean computed = fields.stream().allMatch(fi ->
                VirtualFieldComputer.baseComponentName(fi.name()).equals(VirtualFieldComputer.computedComponentName(fi)));
        return container(t, computed ? 'C' : 'T', enclosing, name, fields, () -> made);
    }

    /**
     * A field as seen through another owner ({@link FieldInfo#withOwner}), one per field and owner. A translation that
     * changes a field reference's scope re-owns its field to the scope's type, and withOwner makes a new field each time:
     * on fernflower 16M of them, 255k still live at the end of the analysis, each a distinct object under equal link
     * ends (2026-11-13). Every field, not only a virtual one, as every field is re-owned there.
     * <p>
     * A virtual field re-owned is the virtual field of that name and type on its new owner, made as a
     * computation makes it ({@link VirtualFieldComputer#newFieldKeepName}), so that the object does not depend on
     * which came first. A real field stays keyed by its declaration (a copy re-owned again by the declaration it was
     * made from): two declarations of one name and type (one hiding the other) are two fields on any owner.
     */
    public static FieldInfo reowned(Runtime runtime, FieldInfo field, TypeInfo newOwner) {
        Table t = table(runtime);
        if (field.owner() == newOwner) return field.withOwner(newOwner);
        FieldInfo r;
        if (field.name().startsWith(VirtualFieldComputer.VF_CHAR)) {
            FieldInfo component = componentOf(t, field, newOwner);
            if (component != null) return component;
            if (REOWN_TRAP && isContainerType(newOwner) && isContainerType(field.owner())) reownTrap(field, newOwner);
            String name = field.name();
            ParameterizedType type = field.type();
            Object key = new SlottedKey(new UnifiedFieldKey(new Id(newOwner), name, typeId(t, type, true), type),
                    typeParameterSlot(t, newOwner, name, type, field));
            r = t.get(key,
                    () -> equalityFieldKey(t, newOwner, name, type, field),
                    () -> VirtualFieldComputer.newFieldKeepName(runtime, name, type, newOwner));
        } else {
            // HIDDENREALFIELD (default since 12-22, opt-out NOHIDDENREALFIELD): on an owner that sees another field of
            // that name (ScheduledListeningDecorator.delegate re-owned onto ListeningDecorator, which declares its own
            // delegate), a copy, or a one field made there, would print as that field: the hiding declaration stays
            // itself and prints with a cast (NAMEUNICITY, Guava: ImmutableMap.keySet, MoreExecutors.ListeningDecorator
            // .delegate). Not for a one field (oneRealField finds it)
            if (HIDDEN_REAL_FIELD && !t.oneFields.containsKey(new Id(field))) {
                FieldInfo declaration = t.declarations.getOrDefault(new Id(field), field);
                FieldInfo visible = visibleField(newOwner, declaration.name());
                // not a @GetSet stand-in (an interface's accessor field, TestModificationFunctional's TryData
                // .throwingFunction): the implementations' fields are that field, not hidden by it
                if (visible != null && visible != declaration && !visible.isSynthetic()
                    && !visible.owner().isInterface()) {
                    return declaration;
                }
            }
            if (ONE_REAL_FIELD) {
                FieldInfo one = oneRealField(runtime, t, field, newOwner);
                if (one != null) return one;
            }
            // a copy re-owned again is its declaration re-owned: one object per declaration and owner
            FieldInfo declaration = t.declarations.getOrDefault(new Id(field), field);
            if (declaration.owner() == newOwner) return declaration;
            // decision 25 and its refinement (notes section 39): on an owner that has the field, by inheriting it,
            // a real field is its declaration (a copy there split one field in two: a subclass's constructor did
            // not see the modification of the superclass's field). On a type that does not have it (an interface
            // whose implementations each declare one) the copy is that type's one field, standing for them all.
            // REALFIELDKEEP=none: the copy on every owner, as before; =all: the declaration on every owner.
            // =identity: as by default, but the copies of two declarations are not equal (#251).
            if ("all".equals(REAL_FIELD_KEEP)) return declaration;
            // ONEREALFIELD: a declaration that does not merge with the others of its name below 'newOwner' stays itself,
            // and prints with a cast ('((OrderHolder)hold).delegate'): two fields, two names
            if (ONE_REAL_FIELD && unmergedSibling(t, declaration, newOwner)) return declaration;
            // On java.lang.Object (opt out with NOREALFIELDONOBJECT), which has no fields, a real field stays its declaration
            // and prints with a cast, as ONEREALFIELD's unmerged declarations do. A copy per declaration gave
            // 'java.lang.Object.array' for ImmutableList's, RegularImmutableMap's, ... array: distinct fields, one
            // name (NAMEUNICITY: Guava 34 names, vavr 7, fernflower 2, langchain4j 1)
            if (REAL_FIELD_ON_OBJECT && newOwner.isJavaLangObject()) return declaration;
            r = t.get(new ReownedKey(new Id(declaration), new Id(newOwner)), () -> {
                if (!"none".equals(REAL_FIELD_KEEP)
                    && newOwner.superTypesExcludingJavaLangObject().contains(declaration.owner())) {
                    return declaration;
                }
                // the owner of a scope typed by a type parameter is the type that declares the parameter: in
                // 'root.value.count', 'value' a T of Reference<T> holding a Node, 'count' became a field of Reference,
                // a second variable beside the node's own. Only a supertype of the declaring type stands for it
                if (REAL_FIELD_RELATED && !declaration.owner().superTypesExcludingJavaLangObject().contains(newOwner)
                    && !newOwner.isJavaLangObject()) {
                    return declaration;
                }
                if (UNRELATED_COPY_TRAP && !newOwner.isJavaLangObject()
                    && !declaration.owner().superTypesExcludingJavaLangObject().contains(newOwner)
                    && TRAPPED_COPIES.add(declaration.fullyQualifiedName() + " on " + newOwner.fullyQualifiedName())) {
                    StringBuilder sb = new StringBuilder("UNRELATEDCOPY " + declaration.fullyQualifiedName() + " on "
                                                         + newOwner.fullyQualifiedName());
                    StackTraceElement[] st = new Throwable().getStackTrace();
                    for (int i = 1; i < Math.min(st.length, 12); i++) sb.append("\n    at ").append(st[i]);
                    System.out.println(sb);
                }
                FieldInfo copy = declaration.withOwner(newOwner);
                // ONEREALFIELD: declarations that do not merge are distinct fields of one name on that owner
                if ("identity".equals(REAL_FIELD_KEEP)) copy.setIdentity(new RealFieldIdentity(declaration, newOwner));
                t.declarations.put(new Id(copy), declaration);
                return copy;
            });
        }
        if (VirtualNameCensus.ON) VirtualNameCensus.field('R', r);
        return r;
    }

    /*
     #251 option A (Bart, 2026-12-17; default 12-21, opt-out NOONEREALFIELD): a real field re-owned to a type that does not have it is that
     type's one field of that name, whichever declaration it came from, with one type: the closest common supertype
     of all declarations below it, known before linking. Per declaration (the default), 'MutableList.delegate' was an
     ArrayList through one adapter and a List through another, two variables with one name, and which type a summary
     showed depended on the order of the branches.
     */
    // default since 12-21, opt-out NOONEREALFIELD
    public static final boolean ONE_REAL_FIELD = !io.codelaser.maddi.modification.link.impl.Gate.isSet("NOONEREALFIELD");
    private static final boolean REAL_FIELD_ON_OBJECT = !io.codelaser.maddi.modification.link.impl.Gate.isSet("NOREALFIELDONOBJECT");
    private static final boolean HIDDEN_REAL_FIELD = !io.codelaser.maddi.modification.link.impl.Gate.isSet("NOHIDDENREALFIELD");
    private static final boolean ONE_REAL_FIELD_CENSUS =
            io.codelaser.maddi.modification.link.impl.Gate.isSet("ONEREALFIELDCENSUS");

    /**
     * Record the instance fields of {@code type} and its nested types under every supertype that does not declare
     * them, before linking: {@link #reowned} types the one field of a name by all of them, so that the type does not
     * depend on which declaration reaches it first. Idempotent.
     */
    public static void registerFieldDeclarations(Runtime runtime, TypeInfo type) {
        if (!ONE_REAL_FIELD) return;
        Table t = table(runtime);
        register(t, type);
    }

    private static void register(Table t, TypeInfo type) {
        for (FieldInfo fi : type.fields()) {
            if (fi.isStatic() || fi.name().startsWith(VirtualFieldComputer.VF_CHAR)) continue;
            for (TypeInfo st : type.superTypesExcludingJavaLangObject()) {
                if (st == type) continue;
                boolean added = t.declarationsBelow.computeIfAbsent(new OneFieldKey(new Id(st), fi.name()),
                        k -> ConcurrentHashMap.newKeySet()).add(fi);
                if (added && t.cache.containsKey(new OneFieldKey(new Id(st), fi.name()))) {
                    // the field was made before this declaration was known: its type may be too narrow
                    System.out.println("ONEREALFIELD late declaration " + fi.fullyQualifiedName() + " under "
                                       + st.fullyQualifiedName());
                }
            }
        }
        type.subTypes().forEach(sub -> register(t, sub));
    }

    // the field 'field' (a declaration, or the one field of a supertype) is on 'newOwner': the field Java finds by that
    // name from 'newOwner' when it has one, else newOwner's one field when declarations are registered below it;
    // null: neither, the per-declaration rule decides
    private static FieldInfo oneRealField(Runtime runtime, Table t, FieldInfo field, TypeInfo newOwner) {
        OneFieldKey from = t.oneFields.get(new Id(field));
        String name = field.name();
        if (from != null) {
            FieldInfo visible = visibleField(newOwner, name);
            if (visible != null) return visible;
        } else {
            FieldInfo declaration = t.declarations.getOrDefault(new Id(field), field);
            // on an owner that has the field by inheritance it stays its declaration (decision 25)
            if (newOwner.superTypesExcludingJavaLangObject().contains(declaration.owner())) return null;
        }
        OneFieldKey key = new OneFieldKey(new Id(newOwner), name);
        java.util.Set<FieldInfo> below = t.declarationsBelow.get(key);
        if (below == null || below.isEmpty()) return null;
        if (from == null && !below.contains(t.declarations.getOrDefault(new Id(field), field))) return null;
        List<FieldInfo> sorted = below.stream().sorted(Comparator.comparing(FieldInfo::fullyQualifiedName)).toList();
        FieldInfo first = sorted.getFirst();
        ParameterizedType common = first.type();
        for (FieldInfo other : sorted.subList(1, sorted.size())) {
            common = runtime.commonType(common, other.type());
        }
        if (!mergeable(sorted, common)) return null;
        ParameterizedType joined = common;
        return t.get(key, () -> {
            // keep the first declaration's type arguments where the join is one of its supertypes
            TypeInfo commonType = joined.typeInfo();
            ParameterizedType type = commonType != null && first.type().typeInfo() != null
                                     && first.type().arrays() == joined.arrays()
                                     && (first.type().typeInfo() == commonType
                                         || first.type().typeInfo().superTypesExcludingJavaLangObject().contains(commonType))
                    ? first.type().concreteSuperType(commonType.asParameterizedType())
                    : joined;
            FieldInfo made = runtime.newFieldInfo(name, false, type == null ? joined : type, newOwner);
            made.builder().setInitializer(runtime.newEmptyExpression()).commit();
            t.declarations.put(new Id(made), first);
            t.oneFields.put(new Id(made), key);
            if (ONE_REAL_FIELD_CENSUS) {
                System.out.println("ONEREALFIELD made " + newOwner.fullyQualifiedName() + "." + name + " n=" + sorted.size()
                                   + " type=" + made.type() + " from " + sorted.stream()
                                           .map(f -> f.owner().simpleName() + ":" + f.type()).limit(6).toList());
            }
            return made;
        });
    }

    // fields that only share a name are not one field: they merge only when one declaration's type covers all others,
    // i.e. the join is a declared type (List and ArrayList: List). A join that no declaration has (Object, a DTO base
    // class, Serializable) puts unrelated objects in one variable: 'Collection.size' joined int, long and Integer into
    // a Long, 'Serializable.array' Object[] and boolean[] into an Object, and Guava ran out of memory (12-21)
    private static boolean mergeable(List<FieldInfo> declarations, ParameterizedType common) {
        if (common == null || common.typeInfo() == null) return false;
        return declarations.stream().anyMatch(fi -> fi.type().typeInfo() == common.typeInfo()
                                                    && fi.type().arrays() == common.arrays());
    }

    /** a real field re-owned to {@code owner} that is not merged although other declarations of its name are below it */
    private static boolean unmergedSibling(Table t, FieldInfo declaration, TypeInfo owner) {
        java.util.Set<FieldInfo> below = t.declarationsBelow.get(new OneFieldKey(new Id(owner), declaration.name()));
        return below != null && below.size() > 1 && below.contains(declaration);
    }

    // the instance field named 'name' that Java finds from 'type': declared there or in a superclass
    private static FieldInfo visibleField(TypeInfo type, String name) {
        for (TypeInfo ti = type; ti != null && !ti.isJavaLangObject(); ) {
            for (FieldInfo fi : ti.fields()) {
                if (!fi.isStatic() && name.equals(fi.name())) return fi;
            }
            ParameterizedType parent = ti.parentClass();
            ti = parent == null ? null : parent.typeInfo();
        }
        return null;
    }

    /** the declaration that a real field is a re-owned copy of ({@link #reowned}), or the field itself */
    public static FieldInfo declaration(Runtime runtime, FieldInfo field) {
        return table(runtime).declarations.getOrDefault(new Id(field), field);
    }

    /*
     #251, option A for content (Bart, 2026-12-17): the content of a variable has one type, that
     of the variable, whatever cast its value went through. A virtual field equals another by owner, slot and shape,
     and 'type.§$' could hold the ParameterizedType of a cast where 'type' is declared a Type: one name, two types,
     and independence is judged by the type at a link's end. Gate NOCONTENTDECLARED: the type it came with.
     */
    private static final boolean CONTENT_DECLARED =
            !io.codelaser.maddi.modification.link.impl.Gate.isSet("NOCONTENTDECLARED");

    /**
     * The field holding the whole content ('§$') of a value of type {@code scopeType}, when {@code field}, taken from
     * another variable, is such a field: typed {@code scopeType}, as {@link VirtualFieldComputer} computes it. Null
     * when there is nothing to change: a field of another kind (the content of a type parameter, a container's
     * component, '§m', a real field), or a scope that has no such content (a type parameter, an array, a generic type).
     */
    public static FieldInfo ownContent(Runtime runtime, FieldInfo field, ParameterizedType scopeType) {
        if (!CONTENT_DECLARED || !OWN_CONTENT.equals(field.name()) || !OWN_CONTENT.equals(field.variableName())) {
            return null;
        }
        TypeInfo typeInfo = scopeType.typeInfo();
        if (typeInfo == null || scopeType.arrays() > 0 || !scopeType.parameters().isEmpty()
            || !typeInfo.typeParameters().isEmpty() || isContainerType(typeInfo)
            || typeInfo.isPrimitiveExcludingVoid() || typeInfo.isVoid()) {
            return null;
        }
        return field(runtime, typeInfo, OWN_CONTENT, scopeType,
                () -> VirtualFieldComputer.newFieldKeepName(runtime, OWN_CONTENT, scopeType, typeInfo));
    }

    private static final String OWN_CONTENT = VirtualFieldComputer.VF_CHAR + VirtualFieldComputer.VF_CONCRETE;

    private static final String REAL_FIELD_KEEP = System.getenv("REALFIELDKEEP");
    // UNRELATEDCOPYTRAP (#252, diagnostic): a real field copied onto a type unrelated to its declaring type
    private static final boolean UNRELATED_COPY_TRAP =
            io.codelaser.maddi.modification.link.impl.Gate.isSet("UNRELATEDCOPYTRAP");
    private static final java.util.Set<String> TRAPPED_COPIES = ConcurrentHashMap.newKeySet();
    // #252, default since 12-21 (opt-out NOREALFIELDRELATED): a real field on an owner unrelated to its declaring type
    // stays its declaration
    public static final boolean REAL_FIELD_RELATED =
            !io.codelaser.maddi.modification.link.impl.Gate.isSet("NOREALFIELDRELATED");

    private static FieldInfo field(Table t, char kind, TypeInfo owner, String name, ParameterizedType type,
                                   Object source, Supplier<FieldInfo> make) {
        // the type parameter whose content it holds is part of what it is: one name and type (a String '§$') can hold
        // P's content and R's, two objects
        Integer index = source instanceof FieldInfo s && isContainerType(owner) ? sourceIndex(t, s, owner) : null;
        return fieldAt(t, kind, owner, name, type, source, index, make);
    }

    // 'index': the component of the container 'owner' the field stands for, null for none
    private static FieldInfo fieldAt(Table t, char kind, TypeInfo owner, String name, ParameterizedType type,
                                     Object source, Integer index, Supplier<FieldInfo> make) {
        if (COMPONENT_NO_TWIN && index != null && index < owner.fields().size()) {
            FieldInfo component = owner.fields().get(index);
            if (component.name().equals(name)
                && equalityTypeId(t, component.type()) == equalityTypeId(t, type)) {
                return component;
            }
        }
        Object slotted = new SlottedKey(new UnifiedFieldKey(new Id(owner), name, typeId(t, type, true), type),
                typeParameterSlot(t, owner, name, type, source));
        // one object per component it stands for: K and V both a String give one name and one type at two positions
        Object key = COMPONENT_IDENTITY && index != null ? new ComponentKey(slotted, index) : slotted;
        FieldInfo r = t.get(key, () -> equalityFieldKey(t, owner, name, type, source, index), make);
        if (index != null && r != source) {
            Integer before = t.componentIndex.putIfAbsent(new Id(r), index);
            // COMPONENTINDEXCHECK: one field object remembered for two positions; the first to arrive stays
            if (COMPONENT_INDEX_CHECK && (before == null || !before.equals(index))) {
                System.out.println("COMPONENTINDEX\t" + r.owner().simpleName() + "." + r.name() + "\thas " + before
                                   + "\tnow " + index + "\tfrom " + ((FieldInfo) source).owner().simpleName() + "."
                                   + ((FieldInfo) source).name() + "\ton " + owner.simpleName()
                                   + "\tobject " + System.identityHashCode(r) + "\tidentity " + r.identity()
                                   + "\ttype " + r.type());
            }
        }
        if (VirtualNameCensus.ON) VirtualNameCensus.field(kind, r);
        return r;
    }

    /*
     A field re-owned onto a container is one of its components. A translation of a container's component ('§k' of
     SimpleEntry's §KV, its K now a Stream<K>[]) makes a field on the container it came from ('§ks'), and the
     translated container (§KSVS) makes its own components from it; re-owned onto §KSVS by the scope chain, that
     field became a field of §KSVS beside its components, keyed by name: one position, two variables. The analysis
     named one ('oneInstance.§ksvs.§ks'), the summary read back the other ('§$s', the component), and the two
     summaries differed (TestWriteAnalysis2.test4). The component at the index the field came from, or at the
     field's own index when it is a component of a container of the same position; null otherwise. Never by name:
     equal names on containers of other layouts are other positions.
     */
    // REOWNTRAP (#258, diagnostic): a container's component re-owned by name onto a container of another identity
    private static final boolean REOWN_TRAP = io.codelaser.maddi.modification.link.impl.Gate.isSet("REOWNTRAP");
    private static final java.util.Set<String> REOWN_TRAPPED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static void reownTrap(FieldInfo field, TypeInfo newOwner) {
        String key = field.owner().fullyQualifiedName() + "." + field.name() + " -> " + newOwner.fullyQualifiedName();
        if (!REOWN_TRAPPED.add(key)) return;
        StringBuilder sb = new StringBuilder("REOWNTRAP " + key + " | from " + describe(field.owner()) + " | onto "
                                             + describe(newOwner) + " | field type " + field.type());
        StackTraceElement[] st = new Throwable().getStackTrace();
        for (int i = 2; i < Math.min(st.length, 12); i++) sb.append("\n    at ").append(st[i]);
        System.out.println(sb);
    }

    private static String describe(TypeInfo container) {
        return container.fields().stream().map(f -> f.name() + ":" + f.type()).toList() + " identity "
               + container.identity() + " params " + container.typeParameters();
    }

    private static FieldInfo componentOf(Table t, FieldInfo field, TypeInfo newOwner) {
        if (!isContainerType(newOwner)) return null;
        List<FieldInfo> components = newOwner.fields();
        Integer index = t.componentIndex.get(new Id(field));
        if (index == null && isContainerType(field.owner()) && field.owner().identity() != null
            && field.owner().identity().equals(newOwner.identity())) {
            int own = indexOf(field.owner().fields(), field);
            if (own >= 0) index = own;
        }
        if (COMPONENT_INDEX_CHECK && index != null && index < components.size()) {
            System.out.println("COMPONENTOF\t" + field.owner().simpleName() + "." + field.name() + "\tindex " + index
                               + "\tmemo " + t.componentIndex.get(new Id(field)) + "\ton " + newOwner.simpleName()
                               + "\tgives " + components.get(index).name());
        }
        return index != null && index < components.size() ? components.get(index) : null;
    }

    /*
     One position, one field. A translation of a container's component onto that container, or onto another container
     object of its identity ('Map.Entry.§KV' and 'SimpleEntry.§KV' are one layout, and several objects carry each
     name), is that component when it keeps its name and shape: the type a translation gives it (the caller's K for
     Map.Entry's K) is no part of what a position is. Made as a field of its own beside the components, it was a
     second variable for the position ('$__rv5.§<$$>.§k' next to '$__rv5.§<$$>.§$'), and what became of it when it
     was re-owned depended on which of the container objects held it. Gate COMPONENTTWIN restores that.
     */
    // COMPONENTINDEXCHECK=written: only the fields written to a summary that carry a component's index (LinkCodec)
    public static final boolean COMPONENT_WRITTEN_CHECK =
            io.codelaser.maddi.modification.link.impl.Gate.isSet("COMPONENTINDEXCHECK");
    private static final boolean COMPONENT_INDEX_CHECK = COMPONENT_WRITTEN_CHECK
            && !"written".equals(io.codelaser.maddi.modification.link.impl.Gate.get("COMPONENTINDEXCHECK"));

    /** The index of the component a field on a container stands for under another name, else -1. */
    public static int component(Runtime runtime, FieldInfo field) {
        return field.identity() instanceof PositionIdentity p
               && table(runtime).sources.get(p.id()) instanceof PositionFieldKey key ? key.component() : -1;
    }
    private static final boolean COMPONENT_NO_TWIN = !io.codelaser.maddi.modification.link.impl.Gate.isSet("COMPONENTTWIN");

    // the index of the component a translation's source stands for, on a container of the position of 'owner'
    private static Integer sourceIndex(Table t, FieldInfo source, TypeInfo owner) {
        if (source.owner() != owner && !(COMPONENT_NO_TWIN && sameContainer(source.owner(), owner))) return null;
        int own = indexOf(source.owner().fields(), source);
        if (own >= 0) return own;
        return COMPONENT_NO_TWIN ? t.componentIndex.get(new Id(source)) : null;
    }

    private static boolean sameContainer(TypeInfo a, TypeInfo b) {
        return a != null && a.identity() instanceof VirtualIdentity ia && b.identity() instanceof VirtualIdentity ib
               && ia.equals(ib);
    }


    private static int indexOf(List<FieldInfo> fields, FieldInfo field) {
        for (int i = 0; i < fields.size(); i++) if (fields.get(i) == field) return i;
        return -1;
    }

    private static boolean isContainerType(TypeInfo typeInfo) {
        return typeInfo != null && typeInfo.isSynthetic()
               && typeInfo.simpleName().startsWith(VirtualFieldComputer.VF_CHAR) && !typeInfo.fields().isEmpty();
    }

    private static TypeInfo container(Table t, char kind, TypeInfo enclosing, String name, List<FieldInfo> components,
                                      Supplier<TypeInfo> make) {
        // a computed container makes its fields from the components' types alone (their names follow): the
        // components' owners are not part of it; a translated one adopts the components themselves
        List<Component> parts = components.stream()
                .map(fi -> kind == 'C'
                        // a type parameter's component is made anew, without the wildcard: '? extends E' is 'E'
                        ? new Component(VirtualFieldComputer.computedComponentName(fi),
                        typeId(t, fi.type(), fi.type().typeParameter() == null),
                        fi.type().typeParameter() == null ? fi.type() : null)
                        : new Component(fi.name(), typeId(t, fi.type(), true), fi.type()))
                .toList();
        Object key = new UnifiedContainerKey(kind, new Id(enclosing), name, parts);
        TypeInfo r = t.get(key, () -> new PositionContainerKey(components.stream()
                .map(fi -> equalityTypeId(t, fi.type())).toList()), make);
        if (VirtualNameCensus.ON) VirtualNameCensus.container(kind, r);
        return r;
    }

    private static Object equalityFieldKey(Table t, TypeInfo owner, String name, ParameterizedType type,
                                           Object source) {
        return equalityFieldKey(t, owner, name, type, source, null);
    }

    private static Object equalityFieldKey(Table t, TypeInfo owner, String name, ParameterizedType type,
                                           Object source, Integer component) {
        char slot = owner.isSynthetic() ? 'N' : isModification(name, type) ? 'M' : 'H';
        int tp = slot != 'H' ? 0 : typeParameterSlot(t, owner, name, type, source);
        return new PositionFieldKey(ownerId(t, owner), slot, slot == 'H' ? null : name, tp, equalityTypeId(t, type),
                COMPONENT_IDENTITY && slot == 'N' && component != null ? component : -1);
    }

    /*
     The owner's number in a field's position. A container is one by its position, its identity's number: by the
     object (an Id), two equal containers numbered apart when one was numbered before it had its identity, and a field
     of one name on each, kept by name ('N'), became two positions printing alike ('Map.Entry.§KV.§k' twice, the
     translations of K to another K; TestVirtualNameUnicity). Gate NOCONTAINEROWNERID.
     */
    private static final boolean NO_CONTAINER_OWNER_ID = System.getenv("NOCONTAINEROWNERID") != null;

    private static int ownerId(Table t, TypeInfo owner) {
        if (!NO_CONTAINER_OWNER_ID && owner.identity() instanceof VirtualIdentity(int id, String _)) return id;
        return t.infoId(owner);
    }

    private record SlottedKey(Object key, int tp) {
    }

    private record ComponentKey(Object key, int component) {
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
     The type parameter whose content a field holds: the one of its key when it has a position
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
     * The identity of the types a type names, as a key part, next to the type itself: a type parameter is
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

    /*
     A type as equality sees it: only the structure counts: whether the type is a container, which one (by its own
     equality: the layout of its components), and the arrays. A type parameter is a view as much as a concrete payload
     is: Guava's Ordering.max lost 'max ∈ iterable.§es' when a concrete type counted, §es typed by Iterable's E in one
     place, by the method's E in the other; a list's elements are one thing seen as ChatMessage or as SystemMessage
     (langchain4j SystemMessage.findAll, 2026-12-03).
     */
    private static int equalityTypeId(Table t, ParameterizedType pt) {
        TypeInfo ti = pt.typeInfo();
        Integer container = ti != null && ti.isSynthetic() ? t.containerEqualityIds.get(new Id(ti)) : null;
        return container != null ? t.typeId(new TypeShape(3, container, 0, null, List.of(), pt.arrays()))
                : t.typeId(new TypeShape(5, 0, 0, null, List.of(), pt.arrays()));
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
