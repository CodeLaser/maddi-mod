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

package io.codelaser.maddi.modification.link.impl.vertex;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.IntBinaryOperator;
import java.util.function.IntPredicate;
import java.util.function.IntUnaryOperator;

import io.codelaser.maddi.modification.link.impl.Gate;

/**
 * The variables of one method's link graph as integer ids ("vertices"), with what the graph layer asks of a variable:
 * its scope, field, index, type and the questions of {@code Util}, answered on ids without the CST. It also makes the
 * derived vertices: a field of a vertex, an element of a vertex, a vertex re-scoped onto another.
 * {@link VertexTableBuilder} fills it from {@link io.codelaser.maddi.cst.api.variable.Variable}s.
 * <p>
 * A vertex is identified by its key, which follows {@code Variable.equals}: the fully qualified name, except where the
 * variable's chain holds a field with an identity ({@code FieldInfo.identity()}), whose part of the key is the field's
 * identity, not its name: two fields of one name can be two variables, and two of different names one. Its name, the
 * fully qualified name, is {@code Variable.compareTo}. A derived vertex's key and name are built from its parts by the
 * rules of {@code FieldReferenceImpl} and {@code DependentVariableImpl}, so that a derivation finds the vertex of the
 * variable the CST would have built.
 * <p>
 * Not thread-safe: one table per method computation.
 */
public final class VertexTable {

    public static final int NONE = -1;

    public enum Kind { THIS, PARAMETER, LOCAL, FIELD, ELEMENT, RETURN, SHARED, MARKER, INTERMEDIATE, OBJECT_CREATION,
        FUNCTIONAL, APPLIED_FUNCTIONAL, OTHER }

    // vertex flags
    public static final int HAS_VIRTUAL_FIELDS = 1;   // Util.hasVirtualFields
    public static final int NULL_CONSTANT = 2;        // a constant marker of 'null'
    public static final int SOME_VALUE = 4;           // the someValue marker '$_v'
    public static final int CONSTANT_MARKER = 8;      // MarkerVariable.isConstant
    public static final int NEW_OBJECT = 16;          // IntermediateVariable.isNewObject
    public static final int UNNAMED = 32;             // an unnamed parameter '_'
    public static final int INLINE_CONDITION = 64;    // IntermediateVariable.isInlineCondition: '$__ic'

    // field flags
    public static final int F_VIRTUAL = 1;            // a virtual field: '§...'
    public static final int F_MODIFICATION = 2;       // the modification field '§m' (an AtomicBoolean)
    public static final int F_STATIC = 4;

    // type flags
    public static final int T_PRIMITIVE_STRING_CLASS = 1;
    public static final int T_MUTABLE = 2;            // AnalysisHelper.typeImmutable(..).isMutable(), at build time
    public static final int T_HAS_VIRTUAL_FIELDS = 4; // its type info is abstract or from a library
    public static final int T_PRIMITIVE = 8;          // isPrimitiveExcludingVoid
    public static final int T_STRING = 16;            // isJavaLangString

    // the method whose graph this table serves, for traces: set by the Java side, not looked up
    private String methodName = "?";

    public void setMethodName(String methodName) {
        if (tap == null) setMethodName0(methodName);
        else tap.run("setMethodName", () -> setMethodName0(methodName), methodName);
    }

    private void setMethodName0(String methodName) {
        this.methodName = methodName;
    }

    public String methodName() {
        return methodName;
    }

    // ---- vertices
    private final Map<String, Integer> byKey = new HashMap<>();
    // the same answers as byKey for a field of a scope, and for an element at an index variable, by their ids
    private final IdPairMap fieldOfScope = new IdPairMap();
    private final IdPairMap elementAtIndex = new IdPairMap();
    private final List<String> keys = new ArrayList<>();
    private final List<String> names = new ArrayList<>();     // Variable.fullyQualifiedName: the order
    private final List<String> printed = new ArrayList<>();   // LinkGraph.vertexPrinter
    private final List<String> simple = new ArrayList<>();    // Variable.simpleName
    private final List<Kind> kinds = new ArrayList<>();
    private int[] parent = new int[64];      // field scope / element array, NONE
    private int[] field = new int[64];       // FIELD: the field id
    private int[] indexVertex = new int[64]; // ELEMENT: the index variable, NONE
    private long[] indexConstant = new long[64]; // ELEMENT without index variable and an int constant index
    private boolean[] hasIndexConstant = new boolean[64];
    private final List<String> indexKey = new ArrayList<>(); // ELEMENT: the index's key part, for derived keys
    private final List<String> indexName = new ArrayList<>(); // ELEMENT: the index's name part, for derived names
    private final List<String> indexSimple = new ArrayList<>();
    private int[] type = new int[64];
    private int[] flags = new int[64];
    private int[] parameterIndex = new int[64];
    // FIELD: the type of the scope as this reference holds it, which can be more specific or other than the scope
    // vertex's ('result.value' typed MyPojo inside 'result.value.name', where the vertex 'result.value' is a T)
    private int[] scopeType = new int[64];

    // ---- fields
    private final Map<String, Integer> fieldByKey = new HashMap<>();
    private final List<String> fieldKeys = new ArrayList<>(); // the field's part of a key: its identity, else its fqn
    private final List<String> fieldFqns = new ArrayList<>();
    private final List<String> fieldNames = new ArrayList<>();
    // the name a variable of the field carries (FieldInfo.variableName: its position's under position identity, e.g.
    // 'List.§es' for a field named '§$s'): its key and printed form; the simple name stays the field's own
    private final List<String> fieldVariableNames = new ArrayList<>();
    // CanonicalVirtuals.token(FieldInfo.identity()): "" without an identity; the builder sets it
    private final List<String> fieldTokens = new ArrayList<>();
    private final List<Integer> fieldFlags = new ArrayList<>();
    private final List<Integer> fieldOwner = new ArrayList<>();          // type info id
    private final List<Integer> fieldTypeParameter = new ArrayList<>();  // the field type's type parameter index, or NONE
    private final List<Integer> fieldTypes = new ArrayList<>();          // the field's declared type

    // ---- types (ParameterizedType) and type infos
    private final List<Integer> typeInfoOf = new ArrayList<>();
    private final List<Integer> typeArrays = new ArrayList<>();
    private final List<Integer> typeFlags = new ArrayList<>();
    private final List<int[]> typeParameterInfos = new ArrayList<>(); // type info id per type argument, NONE when none
    private final List<Integer> typeOwner = new ArrayList<>(); // VariableTranslationMap.owner: the owner of its fields
    private final Map<String, Integer> typeInfoByFqn = new HashMap<>();
    private final List<String> typeInfoFqns = new ArrayList<>();
    private final Map<Integer, List<Integer>> containerFields = new HashMap<>(); // a '§' container type info's fields
    private int atomicBooleanType = NONE;

    // ---------------------------------------------------------------- building (VertexTableBuilder calls these)

    public int typeInfo(String fqn) {
        return typeInfo(fqn, fqn);
    }

    /**
     * @param key a key of the type info's identity where it has one ({@code TypeInfo.equals} follows it: two
     *            virtual containers of one name can be two types, and one type can have two names), else its fqn
     */
    public int typeInfo(String key, String fqn) {
        return tap == null ? typeInfo0(key, fqn) : tap.call("typeInfo", () -> typeInfo0(key, fqn), key, fqn);
    }

    private int typeInfo0(String key, String fqn) {
        Integer known = typeInfoByFqn.get(key);
        if (known != null) return known;
        typeInfoByFqn.put(key, typeInfoFqns.size());
        typeInfoFqns.add(fqn);
        return typeInfoFqns.size() - 1;
    }

    /*
     The order of two types, by their ids: negative when the first comes first (IdSharedVariables.typeOrder: the
     more specific of two first, then by their detailed strings). The builder has the types and answers; without an
     answer every pair is equal.
     */
    private IntBinaryOperator typeOrder = (a, b) -> 0;

    /**
     * Sees every table call Java's side makes (diagnostic {@code GRAPHLOG}, see {@code GraphLog}); null: none. The
     * tap decides which calls are Java's: one the core makes while it works is the core's own.
     */
    public interface Tap {
        <T> T call(String op, java.util.function.Supplier<T> body, Object... args);

        default void run(String op, Runnable body, Object... args) {
            call(op, () -> {
                body.run();
                return null;
            }, args);
        }
    }

    private Tap tap;

    public void setTap(Tap tap) {
        this.tap = tap;
    }

    public Tap tap() {
        return tap;
    }

    public IntBinaryOperator typeOrder() {
        return typeOrder;
    }

    public FieldMaker fieldMaker() {
        return fieldMaker;
    }

    public void setTypeOrder(IntBinaryOperator typeOrder) {
        Memo memo = new Memo("typeOrder");
        this.typeOrder = (a, b) -> memo.get(pair(a, b), () -> typeOrder.applyAsInt(a, b));
    }

    public int typeOrder(int type1, int type2) {
        return type1 == type2 ? 0 : typeOrder.applyAsInt(type1, type2);
    }

    /**
     * @param owner the type info that owns a field read on a value of this type ({@code VariableTranslationMap.owner}:
     *              a type parameter's declaring type, else the type's own, else {@code java.lang.Object})
     */
    public int addType(int typeInfo, int owner, int arrays, int flags, int[] parameterInfos) {
        return tap == null ? addType0(typeInfo, owner, arrays, flags, parameterInfos) : tap.call("addType", () -> addType0(typeInfo, owner, arrays, flags, parameterInfos), typeInfo, owner, arrays, flags, parameterInfos);
    }

    private int addType0(int typeInfo, int owner, int arrays, int flags, int[] parameterInfos) {
        typeOwner.add(owner);
        typeInfoOf.add(typeInfo);
        typeArrays.add(arrays);
        typeFlags.add(flags);
        typeParameterInfos.add(parameterInfos);
        return typeInfoOf.size() - 1;
    }

    public int addField(String fqn, String name, int flags, int ownerTypeInfo, int typeParameter, int fieldType) {
        return addField(fqn, name, name, flags, ownerTypeInfo, typeParameter, fieldType);
    }

    /**
     * @param fqn          the field's part of a variable's key ({@code FieldReferenceImpl.fieldFqn}): its owner's name
     *                     and {@code variableName}
     * @param variableName the name its variables print, {@code FieldInfo.variableName}
     */
    public int addField(String fqn, String name, String variableName, int flags, int ownerTypeInfo, int typeParameter,
                        int fieldType) {
        return addField(fqn, fqn, name, variableName, flags, ownerTypeInfo, typeParameter, fieldType);
    }

    /**
     * @param key the field's part of a variable's key: for a field with an identity, a key of that identity (two
     *            fields are one exactly when {@code FieldInfo.equals} says so), else {@code fqn}
     */
    public int addField(String key, String fqn, String name, String variableName, int flags, int ownerTypeInfo,
                        int typeParameter, int fieldType) {
        return tap == null ? addField0(key, fqn, name, variableName, flags, ownerTypeInfo, typeParameter, fieldType) : tap.call("addField", () -> addField0(key, fqn, name, variableName, flags, ownerTypeInfo, typeParameter, fieldType), key, fqn, name, variableName, flags, ownerTypeInfo, typeParameter, fieldType);
    }

    private int addField0(String key, String fqn, String name, String variableName, int flags, int ownerTypeInfo,
                        int typeParameter, int fieldType) {
        Integer known = fieldByKey.get(key);
        if (known != null) {
            if (clash != null && fieldTypes.get(known) != fieldType) fieldWithTwoTypes(known);
            return known;
        }
        fieldTypes.add(fieldType);
        int id = fieldFqns.size();
        fieldByKey.put(key, id);
        fieldKeys.add(key);
        fieldFqns.add(fqn);
        fieldNames.add(name);
        fieldVariableNames.add(variableName);
        fieldTokens.add("");
        fieldFlags.add(flags);
        fieldOwner.add(ownerTypeInfo);
        fieldTypeParameter.add(typeParameter);
        return id;
    }

    /** A vertex the builder names: not a field or element of another vertex (those come with their parts). */
    public int addRoot(String key, String simpleName, Kind kind, int type, int flags, int parameterIndex) {
        return addRoot(key, key, simpleName, kind, type, flags, parameterIndex);
    }

    /** As {@link #addRoot(String, String, Kind, int, int, int)}, with a key other than the name (#123). */
    public int addRoot(String key, String name, String simpleName, Kind kind, int type, int flags, int parameterIndex) {
        return tap == null ? addRoot0(key, name, simpleName, kind, type, flags, parameterIndex) : tap.call("addRoot", () -> addRoot0(key, name, simpleName, kind, type, flags, parameterIndex), key, name, simpleName, kind, type, flags, parameterIndex);
    }

    private int addRoot0(String key, String name, String simpleName, Kind kind, int type, int flags, int parameterIndex) {
        Integer known = byKey.get(key);
        if (known != null) return known;
        int id = newVertex(key, name, kind, NONE, type, flags);
        this.parameterIndex[id] = parameterIndex;
        simple.set(id, simpleName);
        setPrinted(id, kind == Kind.PARAMETER ? ((flags & UNNAMED) != 0 ? "_" : parameterIndex + ":" + simpleName)
                : simpleName);
        return id;
    }

    /**
     * A field reference whose key is not derivable (a static field, a field on a scope that is no variable): the key
     * comes from the builder, as for a root, but it remembers its field.
     */
    public int addOpaqueField(String key, int field, int type, int flags) {
        return addOpaqueField(key, key, field, type, flags);
    }

    /** As {@link #addOpaqueField(String, int, int, int)}, with a key other than the name (a field with an identity). */
    public int addOpaqueField(String key, String name, int field, int type, int flags) {
        return tap == null ? addOpaqueField0(key, name, field, type, flags) : tap.call("addOpaqueField", () -> addOpaqueField0(key, name, field, type, flags), key, name, field, type, flags);
    }

    private int addOpaqueField0(String key, String name, int field, int type, int flags) {
        Integer known = byKey.get(key);
        if (known != null) return known;
        int id = newVertex(key, name, Kind.FIELD, NONE, type, flags);
        this.field[id] = field;
        simple.set(id, fieldNames.get(field));
        setPrinted(id, fieldVariableNames.get(field));
        return id;
    }

    /** An element whose array is no variable: opaque key, as {@link #addOpaqueField}. */
    public int addOpaqueElement(String key, String simpleName, int indexVertex, String indexKey, String indexSimple,
                                Long indexConstant, int type, int flags) {
        return tap == null ? addOpaqueElement0(key, simpleName, indexVertex, indexKey, indexSimple, indexConstant, type, flags) : tap.call("addOpaqueElement", () -> addOpaqueElement0(key, simpleName, indexVertex, indexKey, indexSimple, indexConstant, type, flags), key, simpleName, indexVertex, indexKey, indexSimple, indexConstant, type, flags);
    }

    private int addOpaqueElement0(String key, String simpleName, int indexVertex, String indexKey, String indexSimple,
                                Long indexConstant, int type, int flags) {
        Integer known = byKey.get(key);
        if (known != null) return known;
        int id = newVertex(key, key, Kind.ELEMENT, NONE, type, flags);
        setIndex(id, indexVertex, indexKey, indexKey, indexSimple, indexConstant);
        simple.set(id, simpleName);
        setPrinted(id, simpleName);
        return id;
    }

    // ---------------------------------------------------------------- derived vertices (the graph layer calls these)

    /**
     * The field {@code field} of {@code scope}, typed {@code type}: {@code FieldReferenceImpl}'s naming, i.e. the
     * field's own name on {@code this}, else {@code fieldFqn#scopeKey}.
     */
    public int field(int scope, int field, int type) {
        return field(scope, field, type, this.type[scope]);
    }

    /*
     A field on 'this' is named by the field alone (FieldReferenceImpl), so an inherited field read as Base.this.f (the
     default scope of an unqualified 'f') and as Sub.this.f is one variable, one vertex. Its parent is the first 'this'
     it came with; the others are kept here, so that replacing any of them finds the field (translate). The graph on
     Variables has the instance at hand, and replaces the 'this' that one holds.
     */
    private final Map<Integer, int[]> otherThis = new HashMap<>();

    /** {@code field}, a field on 'this', was met with {@code thisVertex} as its scope */
    public void reachedThrough(int field, int thisVertex) {
        if (tap == null) reachedThrough0(field, thisVertex);
        else tap.run("reachedThrough", () -> reachedThrough0(field, thisVertex), field, thisVertex);
    }

    private void reachedThrough0(int field, int thisVertex) {
        if (parent[field] == thisVertex) return;
        int[] known = otherThis.get(field);
        if (known == null) {
            reachedThroughs++;
            otherThis.put(field, new int[]{thisVertex});
            return;
        }
        for (int t : known) if (t == thisVertex) return;
        reachedThroughs++;
        int[] extended = Arrays.copyOf(known, known.length + 1);
        extended[known.length] = thisVertex;
        otherThis.put(field, extended);
    }

    /** the 'this' that {@code map} replaces among those {@code field} was reached through; its parent when none is */
    private int replacedThis(int field, IntUnaryOperator map) {
        int p = parent[field];
        int[] others = otherThis.get(field);
        if (others == null || map.applyAsInt(p) != p) return p;
        for (int t : others) if (map.applyAsInt(t) != t) return t;
        return p;
    }

    /** As {@link #field(int, int, int)}, with the type the reference gives its scope. */
    // #275 (opt-out NOFIELDTYPEFROMSCOPE): a field vertex's type is a function of its scope's type and its field, not of the
    // instance that made or re-entered it
    // default since 12-20; opt-out NOFIELDTYPEFROMSCOPE
    private static final boolean FIELD_TYPE_FROM_SCOPE = !io.codelaser.maddi.modification.link.impl.Gate.isSet("NOFIELDTYPEFROMSCOPE");

    private int canonicalFieldType(int scope, int field, int type) {
        if (!FIELD_TYPE_FROM_SCOPE || fieldMaker == null || scope < 0 || this.type[scope] == NONE) return type;
        // a virtual field's container is made per instantiation ('Map.§VK' of a Map<V, K>): its type is not a
        // declared type in terms of the owner's parameters
        if ((fieldFlags.get(field) & F_VIRTUAL) != 0) return type;
        int t = fieldMaker.fieldTypeIn(field, this.type[scope]);
        return t == NONE ? type : t;
    }

    /*
     #275 SCOPETYPEFROMPARENT: the type a field reference gives its scope is the scope vertex's own type, not the
     instance's ('create.entryHelper.§m' had its scope typed InternalEntryHelper<?,?,?,?> or <?,?,InternalEntry,
     Segment>, per instance); the scope's type follows its own name (FIELDTYPEFROMSCOPE, ELEMTYPEFROMARRAY)
     */
    private static final boolean SCOPE_TYPE_FROM_PARENT = io.codelaser.maddi.modification.link.impl.Gate.isSet("SCOPETYPEFROMPARENT");

    private static final boolean M_FIELD_FROM_SCOPE = !io.codelaser.maddi.modification.link.impl.Gate.isSet("NOMFIELDFROMSCOPE"); // default since 12-21
    private static final boolean M_FIELD_BY_OWNER = "owner".equals(io.codelaser.maddi.modification.link.impl.Gate.get("MFIELDFROMSCOPE"));

    private int scopeTypeFor(int scope, int scopeTypeOfReference) {
        if (!SCOPE_TYPE_FROM_PARENT || scope < 0 || this.type[scope] == NONE) return scopeTypeOfReference;
        return this.type[scope];
    }

    public int field(int scope, int field, int type, int scopeTypeOfReference) {
        return tap == null ? field0(scope, field, type, scopeTypeOfReference) : tap.call("field", () -> field0(scope, field, type, scopeTypeOfReference), scope, field, type, scopeTypeOfReference);
    }

    private int field0(int scope, int field, int type, int scopeTypeOfReference) {
        type = canonicalFieldType(scope, field, type);
        scopeTypeOfReference = scopeTypeFor(scope, scopeTypeOfReference);
        int known = fieldOfScope.get(scope, field);
        boolean plain = kinds.get(scope) == Kind.THIS;
        String key = null;
        if (known == NONE) {
            key = plain ? fieldKeys.get(field) : fieldKeys.get(field) + "#" + keys.get(scope);
            known = byKey.getOrDefault(key, NONE);
            if (known != NONE) fieldOfScope.put(scope, field, known);
        }
        if (known != NONE) {
            if (plain) reachedThrough(known, scope);
            // a derivation makes a new instance in the CST; when its vertex is not in the graph, that instance is the
            // one the graph keeps, with the type and the scope type this derivation gives it (see derivingIn)
            if (absent != null && absent.test(known)) {
                if (scopeTypeOfReference != NONE && scopeType[known] != scopeTypeOfReference) {
                    rescopes++;
                    if (REHOME_CHECK) traceRetype("REHOMERESCOPE", printed.get(known) + ": scope " + typeName(scopeType[known]) + " -> " + typeName(scopeTypeOfReference));
                    scopeType[known] = scopeTypeOfReference;
                }
                if (this.type[known] != type) retype(known, type, flagsOfDerived(type));
            }
            return known;
        }
        String name = plain ? fieldFqns.get(field) : fieldFqns.get(field) + "#" + names.get(scope);
        int f = flagsOfDerived(type);
        int id = newVertex(key, name, Kind.FIELD, scope, type, f);
        fieldOfScope.put(scope, field, id);
        this.field[id] = field;
        this.scopeType[id] = scopeTypeOfReference;
        simple.set(id, fieldNames.get(field));
        setPrinted(id, printed.get(scope) + "." + fieldVariableNames.get(field));
        if (FIELD_TRAP != null && printed.get(id).endsWith(FIELD_TRAP)) fieldTrap(id, scope, field);
        return id;
    }

    // PRINTDUP (#173, diagnostic): a vertex that prints as an earlier, distinct vertex of this table; its key and
    // the earlier one's say what tells them apart. Once per pair of keys, process-wide
    private static final boolean PRINT_CANON = io.codelaser.maddi.modification.link.impl.Gate.isSet("PRINTCANON");
    private static final boolean PRINT_DUP = io.codelaser.maddi.modification.link.impl.Gate.isSet("PRINTDUP")
                                             && !"live".equals(io.codelaser.maddi.modification.link.impl.Gate.get("PRINTDUP"));
    private static final java.util.Set<String> PRINT_DUP_SEEN = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private Map<String, Integer> byPrinted;

    private void setPrinted(int id, String s) {
        printed.set(id, s);
        if (!PRINT_DUP || s == null) return;
        if (byPrinted == null) byPrinted = new HashMap<>();
        Integer earlier = byPrinted.putIfAbsent(s, id);
        if (earlier == null || earlier == id) return;
        String line = "PRINTDUP " + s + " | " + kinds.get(earlier) + " " + keys.get(earlier) + " : " + typeName(type[earlier])
                      + " | " + kinds.get(id) + " " + keys.get(id) + " : " + typeName(type[id]);
        if (PRINT_DUP_SEEN.add(keys.get(earlier) + " | " + keys.get(id))) System.out.println(line);
    }

    // FIELDTRAP=<printed suffix> (#258, diagnostic): where a field vertex of that spelling is made, once per call path
    private static final String FIELD_TRAP = System.getenv("FIELDTRAP");
    private static final java.util.Set<String> FIELD_TRAPPED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private void fieldTrap(int id, int scope, int field) {
        StackTraceElement[] st = new Throwable().getStackTrace();
        StringBuilder path = new StringBuilder();
        for (int i = 2; i < Math.min(st.length, 22); i++) path.append("\n    at ").append(st[i]);
        if (!FIELD_TRAPPED.add(path.toString())) return;
        System.out.println("FIELDTRAP " + printed.get(id) + " : " + typeName(type[id]) + " | scope " + printed.get(scope)
                           + " : " + typeName(type[scope]) + " | field " + fieldFqns.get(field)
                           + (fieldMaker == null ? "" : " | " + fieldMaker.describe(field, type[scope])) + path);
    }

    /** The element of {@code array} at the index of {@code like} (an ELEMENT vertex), typed {@code type}. */
    public int elementLike(int array, int like, int type) {
        if (indexVertex[like] != NONE) return element(array, indexVertex[like], type);
        return element(array, indexVertex[like], indexKey.get(like), indexName.get(like), indexSimple.get(like),
                hasIndexConstant[like] ? indexConstant[like] : null, type);
    }

    /** The element of {@code array} at the variable {@code index}. */
    public int element(int array, int index, int type) {
        return tap == null ? element0(array, index, type) : tap.call("element", () -> element0(array, index, type), array, index, type);
    }

    private int element0(int array, int index, int type) {
        int known = elementAtIndex.get(array, index);
        if (known != NONE && clash == null) {
            if (absent != null && this.type[known] != type && absent.test(known)) {
                retype(known, type, flagsOfDerived(type));
            }
            return known;
        }
        int id = element(array, index, keys.get(index), names.get(index), simple.get(index), null, type);
        elementAtIndex.put(array, index, id);
        return id;
    }

    /**
     * The element of {@code array} at an index given by its key part: a variable ({@code index}), or an expression
     * ({@code index} NONE), possibly an int constant ({@code constant}, a slice when negative).
     */
    public int elementAt(int array, int index, String indexKeyPart, String indexSimplePart, Long constant, int type) {
        return tap == null ? elementAt0(array, index, indexKeyPart, indexSimplePart, constant, type) : tap.call("elementAt", () -> elementAt0(array, index, indexKeyPart, indexSimplePart, constant, type), array, index, indexKeyPart, indexSimplePart, constant, type);
    }

    private int elementAt0(int array, int index, String indexKeyPart, String indexSimplePart, Long constant, int type) {
        return element(array, index, index == NONE ? indexKeyPart : keys.get(index),
                index == NONE ? indexKeyPart : names.get(index), indexSimplePart, constant, type);
    }

    private int element(int array, int index, String indexKeyPart, String indexNamePart, String indexSimplePart,
                        Long constant, int type) {
        String key = keys.get(array) + "[" + indexKeyPart + "]";
        Integer known = byKey.get(key);
        if (known != null) {
            if (clash != null && kinds.get(known) != Kind.ELEMENT) clash.accept("kinds", key);
            if (absent != null && this.type[known] != type && absent.test(known)) {
                retype(known, type, flagsOfDerived(type));
            }
            return known;
        }
        String name = names.get(array) + "[" + indexNamePart + "]";
        int id = newVertex(key, name, Kind.ELEMENT, array, type, flagsOfDerived(type));
        setIndex(id, index, indexKeyPart, indexNamePart, indexSimplePart, constant);
        String s = simple.get(array) + "[" + indexSimplePart + "]";
        simple.set(id, s);
        // PRINTCANON (#173, opt-in): an element prints by its array's printed name, as LinkGraph.canonicalVertexPrinter
        // does: by the simple name, 'map.§<$$>s[-2]' and '$__sv_map.§<$$>s[-2]' were both '§$$s[-2]', two live
        // vertices of one name (PRINTDUP=live: ~90% of them, langchain4j and Guava)
        setPrinted(id, PRINT_CANON ? printed.get(array) + "[" + (index != NONE ? printed.get(index) : indexSimplePart) + "]" : s);
        return id;
    }

    /** {@code field} as owned by {@code owner}: {@code CanonicalVirtuals.reowned}, i.e. {@code FieldInfo.withOwner}. */
    public int reowned(int field, int owner) {
        if (owner == NONE || fieldOwner.get(field) == owner) return field;
        if (fieldMaker != null) {
            int f = fieldMaker.reowned(field, owner);
            if (f != NONE) return f;
        }
        Integer identity = containerIdentity.get(owner);
        if (identity != null && identity.equals(containerIdentity.get(fieldOwner.get(field)))) return field;
        return addField(typeInfoFqns.get(owner) + "." + fieldVariableNames.get(field), fieldNames.get(field),
                fieldVariableNames.get(field),
                fieldFlags.get(field), owner, fieldTypeParameter.get(field), fieldTypes.get(field));
    }

    /**
     * {@code field} as owned by the owner of {@code type} ({@code VariableTranslationMap}'s re-owning onto a scope of
     * that type). It re-owns unless the owner is the very object the field has: an owner equal by identity but
     * another object (a container of one identity, typed another way) gets its own component, so the maker is
     * asked with the type, which stands for the instance.
     */
    public int reownedForType(int field, int type) {
        if (fieldMaker != null && type != NONE) {
            int f = fieldMaker.reownedForType(field, type);
            if (f != NONE) return f;
        }
        return reowned(field, type == NONE ? NONE : typeOwner.get(type));
    }

    /**
     * {@code CanonicalVirtuals.ownContent}: the whole content of a value of {@code type}, which is that field's type
     * too, when {@code field} is the content of another variable; NONE when there is nothing to change.
     */
    public int ownContent(int field, int type) {
        return fieldMaker == null || type == NONE ? NONE : fieldMaker.ownContent(field, type);
    }

    /** {@code VirtualFieldComputer.newMField(VariableTranslationMap.owner(type))}, on the owner instance of the type */
    public int mFieldForType(int type) {
        if (fieldMaker != null) {
            int f = fieldMaker.mFieldForType(type);
            if (f != NONE) return f;
        }
        return mField(typeOwner.get(type));
    }

    /** {@code VirtualFieldComputer.newMField(owner)}: the modification field '§m' of a type, an AtomicBoolean. */
    public int mField(int owner) {
        if (fieldMaker != null) {
            int f = fieldMaker.mField(owner);
            if (f != NONE) return f;
        }
        return addField(typeInfoFqns.get(owner) + ".§m", "§m", F_VIRTUAL | F_MODIFICATION, owner, NONE,
                atomicBooleanType());
    }

    /**
     * {@code VirtualFieldComputer.addModificationFieldEquivalence(from, to)}: the pair 'from.§m ≡ to.§m', each on the
     * '§m' of the owner of its vertex's type; null when the pair carries none.
     */
    public int[] modificationFieldEquivalence(int from, int to) {
        return tap == null ? modificationFieldEquivalence0(from, to) : tap.call("mfe", () -> modificationFieldEquivalence0(from, to), from, to);
    }

    private int[] modificationFieldEquivalence0(int from, int to) {
        if (fieldMaker == null || type[from] == NONE || type[to] == NONE
            || fieldMaker.modificationEquivalence(type[from], type[to]) == 0) {
            return null;
        }
        int m1 = field(from, mFieldForType(type[from]), atomicBooleanType());
        int m2 = field(to, mFieldForType(type[to]), atomicBooleanType());
        return new int[]{m1, m2};
    }

    /** The type of the '§m' fields; the builder sets it when it meets one, else a stand-in is made. */
    public int atomicBooleanType() {
        if (atomicBooleanType == NONE) {
            int ti = typeInfo("java.util.concurrent.atomic.AtomicBoolean");
            atomicBooleanType = addType(ti, ti, 0, 0, new int[0]);
        }
        return atomicBooleanType;
    }

    public void setAtomicBooleanType(int type) {
        if (tap == null) setAtomicBooleanType0(type);
        else tap.run("setAtomicBooleanType", () -> setAtomicBooleanType0(type), type);
    }

    private void setAtomicBooleanType0(int type) {
        if (atomicBooleanType == NONE) atomicBooleanType = type;
    }

    /*
     The fields a derivation makes, made with {@code CanonicalVirtuals}: which field a re-owning or a type's '§m' is,
     and so its identity, depends on equivalences the table does not hold. Without a maker they are built by name.
     */
    public interface FieldMaker {
        /** FIELDTRAP: what the CST says about a field and about a type (diagnostic) */
        default String describe(int field, int type) {
            return "";
        }

        /** NONE when it cannot be made there */
        int reowned(int field, int ownerTypeInfo);

        /** {@code field} re-owned onto the owner of a value of {@code type}; NONE when it cannot be made there */
        default int reownedForType(int field, int type) {
            return NONE;
        }

        /** see {@link VertexTable#ownContent}; NONE when there is nothing to change */
        default int ownContent(int field, int type) {
            return NONE;
        }

        /** the '§m' of the owner of a value of {@code type}; NONE when it cannot be made there */
        default int mFieldForType(int type) {
            return NONE;
        }

        /** NONE when it cannot be made there */
        int mField(int ownerTypeInfo);

        /**
         * {@code VirtualFieldComputer.addModificationFieldEquivalence} on values of these two types: 1 when the pair
         * carries a '§m' equivalence (both need virtual fields, and one of them is mutable or undecided), else 0
         */
        default int modificationEquivalence(int fromType, int toType) {
            return 0;
        }

        /** the type of {@code field} on a scope of {@code scopeType} (#275); NONE: unknown, keep the given one */
        default int fieldTypeIn(int field, int scopeType) {
            return NONE;
        }

        /** the type of an element of an array of {@code type}; NONE when {@code type} is not an array */
        default int elementType(int type) {
            return NONE;
        }

        /** the type of the slice {@code x[negativeIndex]} of a field with container type {@code type}; NONE: no slice */
        default int sliceType(int type, int negativeIndex) {
            return NONE;
        }
    }

    private FieldMaker fieldMaker;

    public void setFieldMaker(FieldMaker fieldMaker) {
        this.fieldMaker = fieldMaker == null ? null : new MemoFieldMaker(fieldMaker);
    }

    /*
     The field maker and the type order are the core's calls into Java (core-boundary.txt), and the core asks the same
     questions over and over: on langchain4j 31 M calls in 70 K statements, of which 1.2% distinct within a method's
     graph (BOUNDARYSTATS). Every answer is a function of its int arguments within one table, so the table keeps
     them. Gate NOFIELDMAKERMEMO asks Java every time; FIELDMAKERMEMOCHECK asks Java on every hit as well and counts
     the answers that differ from the kept one (printed at exit).
     */
    private static final boolean NO_MEMO = Gate.isSet("NOFIELDMAKERMEMO");
    private static final boolean MEMO_CHECK = Gate.isSet("FIELDMAKERMEMOCHECK");
    private static final Map<String, java.util.concurrent.atomic.AtomicLong> MEMO_CHECKED = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<String, java.util.concurrent.atomic.AtomicLong> MEMO_DIFFER = new java.util.concurrent.ConcurrentHashMap<>();

    static {
        if (MEMO_CHECK) {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> MEMO_CHECKED.forEach((what, n) ->
                    System.out.println("FIELDMAKERMEMOCHECK " + what + " hits checked " + n.get() + ", differ "
                                       + MEMO_DIFFER.computeIfAbsent(what, _ -> new java.util.concurrent.atomic.AtomicLong()).get()))));
        }
    }

    private static long pair(int a, int b) {
        return ((long) a << 32) ^ (b & 0xffffffffL);
    }

    private static final class Memo {
        private final String what;
        private final Map<Long, Integer> answers = new HashMap<>();

        Memo(String what) {
            this.what = what;
        }

        int get(long key, java.util.function.IntSupplier ask) {
            if (NO_MEMO) return ask.getAsInt();
            Integer known = answers.get(key);
            if (known == null) {
                int answer = ask.getAsInt();
                answers.put(key, answer);
                return answer;
            }
            if (MEMO_CHECK) {
                MEMO_CHECKED.computeIfAbsent(what, _ -> new java.util.concurrent.atomic.AtomicLong()).incrementAndGet();
                if (ask.getAsInt() != known) {
                    MEMO_DIFFER.computeIfAbsent(what, _ -> new java.util.concurrent.atomic.AtomicLong()).incrementAndGet();
                }
            }
            return known;
        }
    }

    private static final class MemoFieldMaker implements FieldMaker {
        private final FieldMaker maker;
        private final Memo reowned = new Memo("reowned");
        private final Memo reownedForType = new Memo("reownedForType");
        private final Memo ownContent = new Memo("ownContent");
        private final Memo mFieldForType = new Memo("mFieldForType");
        private final Memo mField = new Memo("mField");
        private final Memo fieldTypeIn = new Memo("fieldTypeIn");
        private final Memo elementType = new Memo("elementType");
        private final Memo sliceType = new Memo("sliceType");
        private final Memo modificationEquivalence = new Memo("modificationEquivalence");

        MemoFieldMaker(FieldMaker maker) {
            this.maker = maker;
        }

        @Override
        public String describe(int field, int type) {
            return maker.describe(field, type);
        }

        @Override
        public int reowned(int field, int ownerTypeInfo) {
            return reowned.get(pair(field, ownerTypeInfo), () -> maker.reowned(field, ownerTypeInfo));
        }

        @Override
        public int reownedForType(int field, int type) {
            return reownedForType.get(pair(field, type), () -> maker.reownedForType(field, type));
        }

        @Override
        public int ownContent(int field, int type) {
            return ownContent.get(pair(field, type), () -> maker.ownContent(field, type));
        }

        @Override
        public int mFieldForType(int type) {
            return mFieldForType.get(type, () -> maker.mFieldForType(type));
        }

        @Override
        public int mField(int ownerTypeInfo) {
            return mField.get(ownerTypeInfo, () -> maker.mField(ownerTypeInfo));
        }

        @Override
        public int modificationEquivalence(int fromType, int toType) {
            return modificationEquivalence.get(pair(fromType, toType),
                    () -> maker.modificationEquivalence(fromType, toType));
        }

        @Override
        public int fieldTypeIn(int field, int scopeType) {
            return fieldTypeIn.get(pair(field, scopeType), () -> maker.fieldTypeIn(field, scopeType));
        }

        @Override
        public int elementType(int type) {
            return elementType.get(type, () -> maker.elementType(type));
        }

        @Override
        public int sliceType(int type, int negativeIndex) {
            return sliceType.get(pair(type, negativeIndex), () -> maker.sliceType(type, negativeIndex));
        }
    }

    private final Map<Integer, Integer> containerIdentity = new HashMap<>();

    /**
     * The identity of a container type info: containers of one identity are one owner (
     * {@code TypeInfo.equals}), whatever type encloses them ('Map.Entry.§KV' and 'SimpleEntry.§KV').
     */
    public void setContainerIdentity(int typeInfo, int identity) {
        if (tap == null) setContainerIdentity0(typeInfo, identity);
        else tap.run("setContainerIdentity", () -> setContainerIdentity0(typeInfo, identity), typeInfo, identity);
    }

    private void setContainerIdentity0(int typeInfo, int identity) {
        containerIdentity.putIfAbsent(typeInfo, identity);
    }

    /** The fields of a container type info (a '§' type of the virtual-field machinery), in declaration order. */
    public void setContainerFields(int typeInfo, List<Integer> fields) {
        if (tap == null) setContainerFields0(typeInfo, fields);
        else tap.run("setContainerFields", () -> setContainerFields0(typeInfo, fields), typeInfo, fields);
    }

    private void setContainerFields0(int typeInfo, List<Integer> fields) {
        containerFields.putIfAbsent(typeInfo, List.copyOf(fields));
    }

    /**
     * {@code variable} with {@code from} replaced by {@code to} on its scope chain and in its indexes:
     * {@code VariableTranslationMap.translateVariableRecursively} with the single entry {@code from -> to}. A field on a
     * changed scope is re-owned by the new scope's type; the modification face of a virtual field's scope
     * ('x.§$s' becoming the scope of '§m') moves to the real variable ('x.§m').
     */
    public int rehome(int variable, int from, int to) {
        if (REHOME_CHECK && variable >= 0 && from >= 0 && to >= 0) return rehomeChecked(variable, from, to);
        return translate(variable, v -> v == from ? to : v);
    }

    /*
     #275 diagnostic REHOMECHECK: remembers every rehome with the counts of the table's in-place changes at that moment
     (retype, a field's scope type, a field reached through another 'this'); when the same call later gives another
     vertex, prints both, and which of those changes happened in between.
     */
    private static final boolean REHOME_CHECK = io.codelaser.maddi.modification.link.impl.Gate.isSet("REHOMECHECK");
    // REHOMECHECK=<method substring>: only that method, no cap, and every retype with the code that asked for it
    // REHOMECHECK=all: every call that gives another vertex, no cap, no retype traces
    private static final boolean REHOME_ALL = "all".equals(io.codelaser.maddi.modification.link.impl.Gate.get("REHOMECHECK"));
    private static final String REHOME_FILTER = "1".equals(io.codelaser.maddi.modification.link.impl.Gate.get("REHOMECHECK"))
            || REHOME_ALL ? null : io.codelaser.maddi.modification.link.impl.Gate.get("REHOMECHECK");

    private boolean rehomeReport(java.util.concurrent.atomic.AtomicInteger counter, int cap) {
        if (REHOME_FILTER == null) return counter.incrementAndGet() <= cap;
        return methodName.contains(REHOME_FILTER);
    }
    private static final java.util.concurrent.atomic.AtomicInteger REHOME_REPORTS = new java.util.concurrent.atomic.AtomicInteger();
    private int retypes, rescopes, reachedThroughs;
    private String lastRetype;
    private static final java.util.concurrent.atomic.AtomicInteger REHOME_SIDE = new java.util.concurrent.atomic.AtomicInteger();
    private Map<List<Integer>, int[]> rehomeSeen;

    private static final java.util.concurrent.atomic.AtomicLong REHOME_CALLS = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong REHOME_DIFFER = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong REHOME_RETYPING = new java.util.concurrent.atomic.AtomicLong();

    static {
        if (REHOME_CHECK) {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("REHOMETOTALS calls "
                    + REHOME_CALLS.get() + ", another vertex than before " + REHOME_DIFFER.get()
                    + ", a repeated call that retyped or rescoped " + REHOME_RETYPING.get())));
        }
    }

    private int rehomeChecked(int variable, int from, int to) {
        if (REHOME_CALLS.incrementAndGet() % 1_000_000 == 0) {
            System.out.println("REHOMETOTALS calls " + REHOME_CALLS.get() + ", another vertex than before "
                               + REHOME_DIFFER.get() + ", a repeated call that retyped or rescoped " + REHOME_RETYPING.get());
        }
        if (REHOME_REPORTS.get() == 0 && REHOME_REPORTS.compareAndSet(0, 1)) System.out.println("REHOMECHECK active");
        int r0 = retypes, s0 = rescopes, t0 = reachedThroughs, n0 = keys.size();
        lastRetype = null;
        int result = translate(variable, v -> v == from ? to : v);
        if (rehomeSeen == null) rehomeSeen = new HashMap<>();
        boolean again = rehomeSeen.containsKey(List.of(variable, from, to));
        if (again && (retypes != r0 || rescopes != s0)) REHOME_RETYPING.incrementAndGet();
        if (again && (retypes != r0 || rescopes != s0 || reachedThroughs != t0 || keys.size() != n0)
            && rehomeReport(REHOME_SIDE, 300)) {
            System.out.println("REHOMESIDE " + methodName + " | rehome(" + printed.get(variable)
                               + ", " + printed.get(from) + ", " + printed.get(to) + ") = "
                               + (result < 0 ? "NONE" : printed.get(result)) + " | retypes " + (retypes - r0)
                               + ", rescopes " + (rescopes - s0) + ", reachedThrough " + (reachedThroughs - t0)
                               + ", new vertices " + (keys.size() - n0) + (lastRetype == null ? "" : " | " + lastRetype));
        }
        List<Integer> key = List.of(variable, from, to);
        int[] seen = rehomeSeen.get(key);
        int[] now = {result, retypes, rescopes, reachedThroughs};
        if (seen != null && seen[0] != result) REHOME_DIFFER.incrementAndGet();
        if (seen != null && seen[0] != result && (REHOME_ALL || rehomeReport(REHOME_REPORTS, 200))) {
                        System.out.println("REHOMECHECK " + methodName + " | rehome(" + printed.get(variable) + ", " + printed.get(from)
                               + ", " + printed.get(to) + ") was " + (seen[0] < 0 ? "NONE" : printed.get(seen[0]))
                               + " now " + (result < 0 ? "NONE" : printed.get(result)) + " | since: retypes "
                               + (retypes - seen[1]) + ", rescopes " + (rescopes - seen[2]) + ", reachedThrough "
                               + (reachedThroughs - seen[3]));
        }
        rehomeSeen.put(key, now);
        return result;
    }

    /**
     * {@code VariableTranslationMap.translateVariableRecursively}: {@code map} gives a vertex's replacement (itself
     * when it has none), applied to the vertex as a whole first, else along its scope chain and indexes.
     */
    public int translate(int variable, IntUnaryOperator map) {
        return (int) translateWithElementType(variable, map);
    }

    /*
     The vertex in the low half. In the high half, for an element that is rebuilt, the type it gets from its new array
     (NONE: it keeps its own). One walk gives both: an element's type needs that of the array it is in, which can be an
     element too, and a walk for each of them doubles the work with every level of 'a[..][..][..]'.
     */
    private long translateWithElementType(int variable, IntUnaryOperator map) {
        int direct = map.applyAsInt(variable);
        if (direct != variable) return rebuilt(direct, NONE);
        return switch (kinds.get(variable)) {
            case FIELD -> {
                int p = replacedThis(variable, map);
                if (p == NONE) yield rebuilt(variable, NONE);
                long newParent = translateWithElementType(p, map);
                int np = (int) newParent;
                if (np == p) yield rebuilt(variable, NONE);
                // the new scope's type: the replacement's own when the scope itself was replaced, else the type
                // this reference gives its scope, which the rebuilt scope keeps (VariableTranslationMap)
                boolean replaced = map.applyAsInt(p) != p;
                int elementType = (int) (newParent >> 32);
                int st = replaced || scopeType[variable] == NONE ? type[np]
                        : kinds.get(p) == Kind.ELEMENT && elementType != NONE ? elementType
                        : scopeType[variable];
                st = scopeTypeFor(np, st);
                // #275 MFIELDFROMSCOPE: '§m' is one per owner; owned by the scope's own type, not by the type this
                // derivation gives the scope, so a rescope does not make a second 'x.entrySet.§m'
                if (M_FIELD_FROM_SCOPE && isVirtualModification(variable) && type[np] != NONE) {
                    st = type[np];
                    // MFIELDFROMSCOPE=owner: one '§m' per class of the scope, whatever its type arguments or retypes
                    if (M_FIELD_BY_OWNER && !(virtual(np) && !isVirtualModification(np))) {
                        int mf = mField(typeOwner.get(st));
                        if (mf != NONE) yield rebuilt(field(np, mf, type[variable], st), NONE);
                    }
                }
                if (virtual(np) && !isVirtualModification(np) && isVirtualModification(variable)) {
                    np = firstRealVariable(np);
                    st = type[np];
                }
                int ownContent = ownContent(field[variable], st);
                if (ownContent != NONE) yield rebuilt(field(np, ownContent, st, st), NONE);
                int f = reownedForType(field[variable], st);
                yield rebuilt(field(np, f, type[variable], st), NONE);
            }
            case ELEMENT -> {
                int p = parent[variable];
                int ix = indexVertex[variable];
                long newParent = p == NONE ? rebuilt(NONE, NONE) : translateWithElementType(p, map);
                int np = (int) newParent;
                int nix = ix == NONE ? NONE : translate(ix, map);
                if (np == p && nix == ix) yield rebuilt(variable, NONE);
                if (np == NONE) yield rebuilt(variable, NONE); // an opaque array: no key to build on
                int elementType = rebuiltElementType(variable, np, (int) (newParent >> 32), map);
                int et = elementType == NONE ? type[variable] : elementType;
                yield rebuilt(nix == ix ? elementLike(np, variable, et) : element(np, nix, et), elementType);
            }
            default -> rebuilt(variable, NONE);
        };
    }

    /**
     * The type of an element of {@code array}: what the array holds ('Object' in an Object[]), as a translation along
     * the array gives it (rebuiltElementType), a slice's for a negative constant index of {@code like}; {@code fallback}
     * when the array is not typed as one. #275.
     */
    public int elementTypeIn(int array, int like, int fallback) {
        if (fieldMaker == null || array < 0 || type[array] == NONE) return fallback;
        if (like >= 0 && hasIndexConstant[like] && indexConstant[like] < 0 && kinds.get(array) == Kind.FIELD) {
            int slice = fieldMaker.sliceType(type[array], (int) indexConstant[like]);
            return slice == NONE ? fallback : slice;
        }
        int et = fieldMaker.elementType(type[array]);
        return et == NONE ? fallback : et;
    }

    private static long rebuilt(int vertex, int elementType) {
        return (long) elementType << 32 | vertex & 0xffffffffL;
    }

    /*
     The type of an element translated along its array or index (VariableTranslationMap): a slice's of the new array
     field, else what the new array holds ('a[0]', an Object, is an Entry once 'a' is replaced by an Entry[]), else,
     the new array not being typed as one, its own (NONE). 'typeFromArray' is this answer for the array itself.
     */
    private int rebuiltElementType(int element, int newArray, int typeFromArray, IntUnaryOperator map) {
        if (fieldMaker == null) return NONE;
        int array = parent[element];
        if (hasIndexConstant[element] && indexConstant[element] < 0 && kinds.get(newArray) == Kind.FIELD) {
            int slice = fieldMaker.sliceType(type[newArray], (int) indexConstant[element]);
            if (slice != NONE) return slice;
        }
        // a rebuilt array keeps the type it has in the original, whatever the vertex got from another derivation
        int arrayType = newArray == array || map.applyAsInt(array) != array ? type[newArray]
                : kinds.get(array) == Kind.ELEMENT && typeFromArray != NONE ? typeFromArray : type[array];
        return fieldMaker.elementType(arrayType);
    }

    /** A group representative the graph creates ({@code IdSharedVariables.create}): a local variable named {@code name}. */
    public int addShared(String name, int type) {
        Integer known = byKey.get(name);
        if (known != null) {
            if (clash != null && kinds.get(known) != Kind.SHARED) clash.accept("kinds", name);
            // the name of an earlier group's representative, no longer in the graph: a new representative, with the
            // type of the variable it is made for (it decides which fields the expansion derives)
            if (absent != null && this.type[known] != type && absent.test(known)) {
                retype(known, type, flagsOfDerived(type));
            }
            return known;
        }
        int id = newVertex(name, name, Kind.SHARED, NONE, type, flagsOfDerived(type));
        simple.set(id, name);
        setPrinted(id, name);
        return id;
    }

    private int flagsOfDerived(int type) {
        return (typeFlags.get(type) & T_HAS_VIRTUAL_FIELDS) != 0 ? HAS_VIRTUAL_FIELDS : 0;
    }

    // an index's scope-chain parts -> the elements indexed through them ('a[i]', 'a[this.k]'): IdGraph re-keys them
    // with the part when it joins a group (CodeLaser/maddi-mod#262)
    private final Map<Integer, List<Integer>> elementsByIndexPart = new HashMap<>();

    /** The elements whose index is {@code part} or is spelled through it. */
    public List<Integer> elementsIndexedThrough(int part) {
        return elementsByIndexPart.getOrDefault(part, List.of());
    }

    private void setIndex(int id, int index, String key, String name, String simpleName, Long constant) {
        if (index != NONE) {
            for (int part : variableAndScopes(index)) {
                elementsByIndexPart.computeIfAbsent(part, _ -> new ArrayList<>()).add(id);
            }
        }
        indexVertex[id] = index;
        indexKey.set(id, key);
        indexName.set(id, name);
        indexSimple.set(id, simpleName);
        hasIndexConstant[id] = constant != null;
        indexConstant[id] = constant == null ? 0 : constant;
    }

    private int newVertex(String key, String name, Kind kind, int parentId, int typeId, int flagBits) {
        int id = keys.size();
        if (id == parent.length) grow();
        byKey.put(key, id);
        keys.add(key);
        names.add(name);
        printed.add(null);
        simple.add(null);
        kinds.add(kind);
        indexKey.add(null);
        indexName.add(null);
        indexSimple.add(null);
        parent[id] = parentId;
        field[id] = NONE;
        indexVertex[id] = NONE;
        type[id] = typeId;
        flags[id] = flagBits;
        parameterIndex[id] = NONE;
        scopeType[id] = NONE;
        return id;
    }

    private void grow() {
        int n = parent.length * 2;
        parent = Arrays.copyOf(parent, n);
        field = Arrays.copyOf(field, n);
        indexVertex = Arrays.copyOf(indexVertex, n);
        indexConstant = Arrays.copyOf(indexConstant, n);
        hasIndexConstant = Arrays.copyOf(hasIndexConstant, n);
        type = Arrays.copyOf(type, n);
        flags = Arrays.copyOf(flags, n);
        parameterIndex = Arrays.copyOf(parameterIndex, n);
        scopeType = Arrays.copyOf(scopeType, n);
    }

    /**
     * A vertex's type changes when its name is taken by a variable of another type (a local of a later block, the
     * catch variable 'e' of the next clause): equality is by name, and the engine re-adds the vertex with the
     * new instance. The builder reports the change; derived vertices made before keep theirs.
     */
    public void retype(int v, int type, int flagBits) {
        if (tap == null) retype0(v, type, flagBits);
        else tap.run("retype", () -> retype0(v, type, flagBits), v, type, flagBits);
    }

    private void retype0(int v, int type, int flagBits) {
        if (FIELD_TYPE_FROM_SCOPE && kinds.get(v) == Kind.FIELD && parent[v] != NONE) {
            int canonical = canonicalFieldType(parent[v], field[v], type);
            if (canonical != type) {
                type = canonical;
                flagBits = flagsOfDerived(type);
            }
        }
        if (this.type[v] != type) {
            retypes++;
            if (REHOME_CHECK) {
                lastRetype = printed.get(v) + ": " + typeName(this.type[v]) + " -> " + typeName(type);
                traceRetype("REHOMERETYPE", lastRetype);
            }
        }
        this.type[v] = type;
        this.flags[v] = flagBits;
    }

    private IntPredicate absent;

    /**
     * Told when a name is used for a second thing: 'kinds', a representative named as an element ('$__sv_a[0]'), 'fields',
     * a field of one name with another type (a field re-owned to an interface), 'virtual' when it is a virtual field. For
     * a check; null: nobody listens.
     */
    public void onClash(BiConsumer<String, String> clash) {
        this.clash = clash;
    }

    boolean checksClashes() {
        return clash != null;
    }

    void fieldWithTwoTypes(int field) {
        clash.accept(fieldFlag(field, F_VIRTUAL) ? "virtual" : "fields", fieldKeys.get(field));
    }

    private BiConsumer<String, String> clash;

    /**
     * Which vertices are not in the graph that derives vertices here. A derived variable whose vertex is absent takes
     * the type, and a field reference the scope type, of the derivation, as a new instance would: the type of one
     * variable can differ per instance (a cast in one branch), and decides which '§m' a later derivation makes.
     */
    public void derivingIn(IntPredicate absent) {
        this.absent = absent;
    }

    /** The type a field reference gives its scope, as the instance that brings the vertex into a graph has it. */
    public void rescopeType(int v, int scopeTypeOfReference) {
        if (tap == null) rescopeType0(v, scopeTypeOfReference);
        else tap.run("rescopeType", () -> rescopeType0(v, scopeTypeOfReference), v, scopeTypeOfReference);
    }

    private void rescopeType0(int v, int scopeTypeOfReference) {
        if (parent[v] != NONE) scopeTypeOfReference = scopeTypeFor(parent[v], scopeTypeOfReference);
        if (kinds.get(v) == Kind.FIELD && this.scopeType[v] != scopeTypeOfReference) {
            rescopes++;
            if (REHOME_CHECK) traceRetype("REHOMERESCOPE", printed.get(v) + ": scope " + typeName(this.scopeType[v]) + " -> " + typeName(scopeTypeOfReference));
            this.scopeType[v] = scopeTypeOfReference;
        }
    }

    public int flagsOfDerivedType(int type) {
        return flagsOfDerived(type);
    }

    // ---------------------------------------------------------------- reading

    public int size() {
        return keys.size();
    }

    public Integer byKey(String key) {
        return byKey.get(key);
    }

    public String key(int v) {
        return keys.get(v);
    }

    /** the variable's fully qualified name, {@code Variable.compareTo} */
    public String name(int v) {
        return names.get(v);
    }

    public String fieldKey(int field) {
        return fieldKeys.get(field);
    }

    /** {@code FieldInfo.variableName} */
    public String fieldVariableName(int field) {
        return fieldVariableNames.get(field);
    }

    public void setFieldToken(int field, String token) {
        if (tap == null) setFieldToken0(field, token);
        else tap.run("setFieldToken", () -> setFieldToken0(field, token), field, token);
    }

    private void setFieldToken0(int field, String token) {
        fieldTokens.set(field, token);
    }

    /**
     * {@code CanonicalVirtuals.chainToken}: the identity tokens along the vertex's chain, "" without identities. With
     * the name, the canonical order of two variables ({@code CanonicalVirtuals.TIE_BREAK}).
     */
    public String chainToken(int v) {
        StringBuilder sb = new StringBuilder();
        appendToken(v, sb);
        return sb.toString();
    }

    private void appendToken(int v, StringBuilder sb) {
        Kind k = kinds.get(v);
        if (k == Kind.FIELD) {
            sb.append(fieldTokens.get(field[v])).append('@');
            if (parent[v] != NONE) appendToken(parent[v], sb);
        } else if (k == Kind.ELEMENT) {
            if (parent[v] != NONE) appendToken(parent[v], sb);
            sb.append('[');
            int index = indexVertex(v);
            if (index != NONE) appendToken(index, sb);
            sb.append(']');
        }
    }

    /** {@code Util.isPartOfComparator} */
    public int isPartOfComparator(int v1, int v2) {
        Kind k1 = kinds.get(v1), k2 = kinds.get(v2);
        if (k1 == Kind.FIELD && k2 == Kind.FIELD) {
            int c = fieldVariableNames.get(field[v1]).compareTo(fieldVariableNames.get(field[v2]));
            if (c != 0) return c;
            if (parent[v1] != NONE && parent[v2] != NONE) return isPartOfComparator(parent[v1], parent[v2]);
        }
        if (k1 == Kind.ELEMENT && k2 == Kind.ELEMENT && parent[v1] != NONE && parent[v2] != NONE) {
            int c = isPartOfComparator(parent[v1], parent[v2]);
            if (c != 0) return c;
        }
        return names.get(v1).compareTo(names.get(v2));
    }

    /** {@code Util.isPrimary} */
    public boolean isPrimary(int v) {
        return primary(v) == v;
    }

    /** {@code Util.acceptModificationLink} */
    public boolean acceptModificationLink(int from, int to) {
        return isVirtualModification(from) == isVirtualModification(to);
    }

    public int fieldOwner(int field) {
        return fieldOwner.get(field);
    }

    public String printed(int v) {
        return printed.get(v);
    }

    public String simpleName(int v) {
        return simple.get(v);
    }

    public Kind kind(int v) {
        return kinds.get(v);
    }

    // the opaque fields whose chain starts at an expression, not at a variable ('m().f'): set by the builder
    private final java.util.BitSet expressionScopedRoot = new java.util.BitSet();

    public void setExpressionScopedRoot(int v) {
        if (tap == null) setExpressionScopedRoot0(v);
        else tap.run("setExpressionScopedRoot", () -> setExpressionScopedRoot0(v), v);
    }

    private void setExpressionScopedRoot0(int v) {
        expressionScopedRoot.set(v);
    }

    /** {@code WriteLinksAndModification.expressionScoped}: a field whose scope chain starts at an expression. */
    public boolean expressionScoped(int v) {
        int x = v;
        while (kinds.get(x) == Kind.FIELD) {
            if (parent[x] == NONE) return expressionScopedRoot.get(x);
            x = parent[x];
        }
        return false;
    }

    public int parent(int v) {
        return parent[v];
    }

    public int fieldOf(int v) {
        return field[v];
    }

    public int indexVertex(int v) {
        return indexVertex[v];
    }

    public int type(int v) {
        return type[v];
    }

    public int scopeType(int v) {
        return scopeType[v];
    }

    public boolean flag(int v, int f) {
        return (flags[v] & f) != 0;
    }

    public String fieldName(int f) {
        return fieldNames.get(f);
    }

    public boolean fieldFlag(int f, int flag) {
        return (fieldFlags.get(f) & flag) != 0;
    }

    public int typeOwner(int type) {
        return typeOwner.get(type);
    }

    public int typeInfoOfType(int type) {
        return typeInfoOf.get(type);
    }

    public String fieldFqn(int field) {
        return fieldFqns.get(field);
    }

    public int fieldType(int field) {
        return fieldTypes.get(field);
    }

    /** {@code Util.isContainerType}: the simple name of a virtual-field container type starts with '§'. */
    public boolean isContainerTypeInfo(int typeInfo) {
        String fqn = typeInfoFqns.get(typeInfo);
        return fqn.substring(fqn.lastIndexOf('.') + 1).startsWith("§");
    }

    private final Map<Integer, List<Integer>> typeContainerFields = new HashMap<>();
    private final Map<Integer, List<Integer>> typeContainerFieldTypes = new HashMap<>();

    /**
     * The components of a container type as this type has them: one per typing of the container's components. The
     * components of two such types can be equal fields (one identity) with other types; {@code fieldTypes} are this
     * type's.
     */
    public void setTypeContainerFields(int type, List<Integer> fields, List<Integer> fieldTypes) {
        if (tap == null) setTypeContainerFields0(type, fields, fieldTypes);
        else tap.run("setTypeContainerFields", () -> setTypeContainerFields0(type, fields, fieldTypes), type, fields, fieldTypes);
    }

    private void setTypeContainerFields0(int type, List<Integer> fields, List<Integer> fieldTypes) {
        typeContainerFields.putIfAbsent(type, List.copyOf(fields));
        typeContainerFieldTypes.putIfAbsent(type, List.copyOf(fieldTypes));
    }

    /** The types of a container type's components as that type has them; else the components' own types. */
    public List<Integer> containerFieldTypesOfType(int type) {
        List<Integer> own = type == NONE ? null : typeContainerFieldTypes.get(type);
        if (own != null) return own;
        List<Integer> fields = containerFieldsOfType(type);
        return fields == null ? null : fields.stream().map(this::fieldType).toList();
    }

    /** A container type's components as that type has them, else its type info's; null when none were sent. */
    public List<Integer> containerFieldsOfType(int type) {
        if (type == NONE) return null;
        List<Integer> own = typeContainerFields.get(type);
        return own != null ? own : containerFields(typeInfoOfType(type));
    }

    /** A container type info's fields, or null when the builder did not send them. */
    public List<Integer> containerFields(int typeInfo) {
        return typeInfo == NONE ? null : containerFields.get(typeInfo);
    }

    /** An element's index when it is an int constant (no index variable), else null. */
    /** the key part of an element's index */
    public String indexKey(int v) {
        return indexKey.get(v);
    }

    public Long indexConstantOrNull(int v) {
        return kinds.get(v) == Kind.ELEMENT && hasIndexConstant[v] ? indexConstant[v] : null;
    }

    /** Two elements at one index: the same variable, or the same expression. */
    public boolean sameIndex(int element1, int element2) {
        return indexKey.get(element1).equals(indexKey.get(element2));
    }

    public String typeInfoFqn(int typeInfo) {
        return typeInfoFqns.get(typeInfo);
    }

    public int arrays(int type) {
        return typeArrays.get(type);
    }

    public boolean typeFlag(int type, int flag) {
        return (typeFlags.get(type) & flag) != 0;
    }

    public int compare(int v1, int v2) {
        return names.get(v1).compareTo(names.get(v2));
    }

    // ---------------------------------------------------------------- the questions of prepwork's Util, on ids

    /** Util.virtual(Variable) */
    public boolean virtual(int v) {
        return switch (kinds.get(v)) {
            case FIELD -> fieldFlag(field[v], F_VIRTUAL);
            case ELEMENT -> parent[v] != NONE && virtual(parent[v]) || isSliceIndex(v);
            default -> false;
        };
    }

    /**
     * {@code LinksImpl.LinkImpl.doNotStackMOnTopOfVirtualField}: false for a modification face '§m' whose scope is a
     * virtual field ('x.§$s.§m'), which a link cannot carry.
     */
    public boolean doNotStackMOnTopOfVirtualField(int v) {
        return !(isVirtualModification(v) && parent[v] != NONE && kinds.get(parent[v]) == Kind.FIELD
                 && fieldFlag(field[parent[v]], F_VIRTUAL));
    }

    /** Util.isVirtualModification */
    public boolean isVirtualModification(int v) {
        return kinds.get(v) == Kind.FIELD && fieldFlag(field[v], F_MODIFICATION);
    }

    /** Util.isSlice */
    public boolean isSlice(int v) {
        return kinds.get(v) == Kind.ELEMENT && isSliceIndex(v);
    }

    private boolean isSliceIndex(int v) {
        return indexVertex[v] == NONE && hasIndexConstant[v] && indexConstant[v] < 0;
    }

    /** Util.primary */
    public int primary(int v) {
        int x = v;
        while (true) {
            Kind k = kinds.get(x);
            if (k == Kind.FIELD && parent[x] != NONE
                && (kinds.get(parent[x]) != Kind.THIS || fieldFlag(field[x], F_VIRTUAL))) {
                x = parent[x];
            } else if (k == Kind.ELEMENT) {
                if (parent[x] == NONE) return x; // 'f()[i]': no array variable, its own primary (#197)
                x = parent[x];
            } else {
                return x;
            }
        }
    }

    /** Util.firstRealVariable */
    public int firstRealVariable(int v) {
        int x = v;
        while (true) {
            Kind k = kinds.get(x);
            if (k == Kind.FIELD && parent[x] != NONE && fieldFlag(field[x], F_VIRTUAL)) {
                x = parent[x];
            } else if (k == Kind.ELEMENT && isSliceIndex(x)) {
                if (parent[x] == NONE) return x;
                x = parent[x];
            } else {
                return x;
            }
        }
    }

    /** Util.notOwnFieldPath: neither real variable is a real field path or array access of the other. */
    public boolean notOwnFieldPath(int v1, int v2) {
        int r1 = firstRealVariable(v1);
        int r2 = firstRealVariable(v2);
        if (r1 == r2) return true;
        if (r1 == NONE || r2 == NONE) return true; // Util would fail on a null first real variable
        return !isPartOf(r2, r1) && !isPartOf(r1, r2);
    }

    /** Util.isPartOf: {@code base} is {@code sub} or on its scope chain */
    public boolean isPartOf(int base, int sub) {
        for (int x = sub; x != NONE; x = parent[x]) {
            if (x == base) return true;
        }
        return false;
    }

    /** Util.scopeVariables: the scope chain without the vertex itself */
    public Set<Integer> scopeVariables(int v) {
        Set<Integer> result = new LinkedHashSet<>();
        for (int x = parent[v]; x != NONE; x = parent[x]) result.add(x);
        return result;
    }

    /** Util.variableAndScopes: outermost scope first */
    public List<Integer> variableAndScopes(int v) {
        List<Integer> result = new ArrayList<>();
        for (int x = v; x != NONE; x = parent[x]) result.add(x);
        return result.reversed();
    }

    /** Util.fieldsOf: the fields on the chain of field scopes, outermost first */
    public List<Integer> fieldsOf(int v) {
        List<Integer> result = new ArrayList<>();
        for (int x = v; x != NONE && kinds.get(x) == Kind.FIELD; x = parent[x]) result.add(field[x]);
        return result.reversed();
    }

    /**
     * Util.realTypeStream, as type info ids: per field on the chain, the field's owner, or the type argument its
     * type parameter stands for in the scope's type; a virtual field contributes nothing.
     */
    public List<Integer> realTypes(int v) {
        List<Integer> result = new ArrayList<>();
        for (int x = v; x != NONE; x = parent[x]) {
            Kind k = kinds.get(x);
            if (k == Kind.FIELD) {
                int f = field[x];
                if (!fieldFlag(f, F_VIRTUAL)) {
                    int tp = fieldTypeParameter.get(f);
                    int[] args = parent[x] == NONE ? null : typeParameterInfos.get(type[parent[x]]);
                    if (tp != NONE && args != null && tp < args.length) {
                        if (args[tp] != NONE) result.add(args[tp]);
                    } else {
                        result.add(fieldOwner.get(f));
                    }
                }
            } else if (k != Kind.ELEMENT) {
                break;
            }
        }
        return result;
    }

    private void traceRetype(String what, String change) {
        if (REHOME_FILTER != null && rehomeReport(REHOME_SIDE, 0)) {
            String by = java.util.Arrays.stream(Thread.currentThread().getStackTrace()).skip(3).limit(8)
                    .map(e -> e.getClassName().substring(e.getClassName().lastIndexOf('.') + 1) + "." + e.getMethodName()
                              + ":" + e.getLineNumber()).collect(java.util.stream.Collectors.joining(" < "));
            System.out.println(what + " " + methodName + " | " + change + " | " + by);
        }
    }

    public String typeName(int t) {
        if (t < 0) return "NONE";
        int ti = typeInfoOf.get(t);
        int[] args = typeParameterInfos.get(t);
        String a = args == null || args.length == 0 ? "" : java.util.Arrays.stream(args)
                .mapToObj(x -> x < 0 ? "?" : typeInfoFqns.get(x).substring(typeInfoFqns.get(x).lastIndexOf('.') + 1))
                .collect(java.util.stream.Collectors.joining(",", "<", ">"));
        return "#" + t + " " + (ti < 0 ? "?" : typeInfoFqns.get(ti)) + a + "[]".repeat(Math.max(0, typeArrays.get(t)));
    }
}
