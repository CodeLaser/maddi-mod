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
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntBinaryOperator;

import io.codelaser.maddi.cst.api.expression.Expression;
import io.codelaser.maddi.cst.api.expression.IntConstant;
import io.codelaser.maddi.cst.api.expression.NullConstant;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.DependentVariable;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.LocalVariable;
import io.codelaser.maddi.cst.api.variable.This;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.modification.common.AnalysisHelper;
import io.codelaser.maddi.modification.link.impl.localvar.AppliedFunctionalInterfaceVariable;
import io.codelaser.maddi.modification.link.impl.localvar.FunctionalInterfaceVariable;
import io.codelaser.maddi.modification.link.impl.localvar.IntermediateVariable;
import io.codelaser.maddi.modification.link.impl.localvar.MarkerVariable;
import io.codelaser.maddi.modification.link.impl.localvar.SharedVariable;
import io.codelaser.maddi.modification.link.impl.translate.VariableTranslationMap;
import io.codelaser.maddi.modification.link.impl.vertex.VertexTable.Kind;
import io.codelaser.maddi.modification.link.vf.CanonicalVirtuals;
import io.codelaser.maddi.modification.link.vf.VirtualFieldComputer;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.variable.ObjectCreationVariable;
import io.codelaser.maddi.modification.prepwork.variable.ReturnVariable;

/**
 * The translation from variables to the integer ids of a {@link VertexTable}: equal variables get one id, and the CST
 * is read once per variable, field and type. A field reference or element whose scope is a variable is added through
 * the table's own derivation ({@link VertexTable#field}, {@link VertexTable#element}), so that a vertex the graph
 * derives and the variable the CST builds for it are one id.
 * <p>
 * Not thread-safe: one per method computation, {@code LinkGraph.vertexIds()}.
 */
public final class VertexTableBuilder {

    private static final String OBJECT = "java.lang.Object";

    private final VertexTable table;
    private final Map<Object, Integer> ids = new HashMap<>();

    /*
     #123 LOCALBYDECL: a local of the source is one variable per declaration (Bart, 2026-12-16), not per name. Two
     same-named locals of sibling blocks are equal as Variables; here they get two vertices, and every variable
     built on them (a field, an element) too. The first declaration of a name keeps the name as its key, a later
     one gets its ordinal ('result⁂1'); the printed name stays. Locals the engine makes ('$_ce7', '$__sv_x') are
     one variable per name: each of their copies has a declaration of its own.
     */
    private static final boolean FIELD_TYPE_UNRELATED = !io.codelaser.maddi.modification.link.impl.Gate.isSet("NOFIELDTYPEUNRELATED"); // default since 12-21
    private static final boolean LOCAL_BY_DECL = io.codelaser.maddi.modification.link.impl.Gate.isSet("LOCALBYDECL");
    private final Map<String, List<Object>> declarationsByName = new HashMap<>();

    private record DeclarationKey(Variable variable, List<Object> declarations) {
        @Override
        public boolean equals(Object o) {
            if (!(o instanceof DeclarationKey(Variable v, List<Object> d)) || !variable.equals(v)) return false;
            if (d.size() != declarations.size()) return false;
            for (int i = 0; i < d.size(); i++) if (d.get(i) != declarations.get(i)) return false;
            return true;
        }

        @Override
        public int hashCode() {
            return variable.hashCode();
        }
    }

    private static boolean sourceLocal(Variable v) {
        return v instanceof LocalVariable lv && !lv.fullyQualifiedName().startsWith("$");
    }

    // the declarations of the source locals 'v' is built on, in a fixed order
    private static void declarations(Variable v, List<Object> out) {
        switch (v) {
            case LocalVariable lv when sourceLocal(lv) -> out.add(lv.declarationId());
            case FieldReference fr when fr.scopeVariable() != null -> declarations(fr.scopeVariable(), out);
            case DependentVariable dv -> {
                if (dv.arrayVariable() != null) declarations(dv.arrayVariable(), out);
                if (dv.indexVariable() != null) declarations(dv.indexVariable(), out);
            }
            default -> {
            }
        }
    }

    private Object idKey(Variable variable) {
        if (!LOCAL_BY_DECL) return variable;
        List<Object> d = new ArrayList<>(2);
        declarations(variable, d);
        return d.isEmpty() ? variable : new DeclarationKey(variable, d);
    }

    // the key of a source local's root vertex: its name for the first declaration of the name, else name⁂ordinal
    private String localKey(LocalVariable lv) {
        List<Object> decls = declarationsByName.computeIfAbsent(lv.fullyQualifiedName(), _ -> new ArrayList<>(1));
        int i = 0;
        while (i < decls.size() && decls.get(i) != lv.declarationId()) i++;
        if (i == decls.size()) decls.add(lv.declarationId());
        return i == 0 ? lv.fullyQualifiedName() : lv.fullyQualifiedName() + "⁂" + i;
    }
    private final Map<Integer, Variable> variablesById = new HashMap<>();
    // by the type, and for a virtual-field container by its components' types too: two instances of one container
    // identity are equal types whose components can be typed differently (IdExpandSlice reads the instance at hand)
    private final Map<Object, Integer> types = new HashMap<>();
    private final Map<FieldInfo, Integer> fields = new HashMap<>();
    private final Map<Integer, FieldInfo> fieldInfos = new HashMap<>();
    private final Map<Integer, TypeInfo> typeInfos = new HashMap<>();
    private final Map<TypeInfo, Integer> typeInfoIds = new HashMap<>();
    // by the table's type info id: containers of one identity are equal type infos under several names
    // ('Map.§KV', 'Map.Entry.§KV'), and each name's fields are read
    private final Set<Integer> containersSent = new HashSet<>();
    private final AnalysisHelper analysisHelper = new AnalysisHelper();

    public VertexTableBuilder(VertexTable table) {
        this.table = table;
    }

    /** The first variable seen with this id, or null (a vertex a derivation made, for which no variable was given). */
    public Variable variable(int id) {
        return variablesById.get(id);
    }

    /**
     * The variable of this id: the first one seen, or for a vertex a derivation made, one built from its parts (a field
     * of a variable, an element of one). Null when a part is a vertex no variable was given for, a group representative.
     */
    public Variable variable(int id, Runtime runtime) {
        Variable known = variablesById.get(id);
        if (known != null) return known;
        int parent = table.parent(id);
        Variable scope = parent == VertexTable.NONE ? null : variable(parent, runtime);
        if (scope == null) return null;
        return switch (table.kind(id)) {
            case FIELD -> runtime.newFieldReference(fieldInfos.get(table.fieldOf(id)), runtime.newVariableExpression(scope),
                    typeOfId.get(table.type(id)));
            case ELEMENT -> {
                int index = table.indexVertex(id);
                Long constant = table.indexConstantOrNull(id);
                if (index == VertexTable.NONE && constant == null) yield null; // an expression: not kept
                Variable indexVariable = index == VertexTable.NONE ? null : variable(index, runtime);
                if (index != VertexTable.NONE && indexVariable == null) yield null;
                yield runtime.newDependentVariable(runtime.newVariableExpression(scope), indexVariable == null
                        ? runtime.newInt(constant.intValue()) : runtime.newVariableExpression(indexVariable));
            }
            default -> null;
        };
    }

    // per id the variable materialize() gave last, and the type the vertex had then
    private Variable[] made = new Variable[256];
    private int[] madeType = new int[256];
    // an index that is no variable, by its key part: 'a[i+1]' rebuilt on another array
    private final Map<String, Expression> indexExpressions = new HashMap<>();

    /**
     * The variable of this id, for a caller outside the graph: the instance given, or one built from the vertex's parts
     * when a derivation made the vertex, a group representative included. One instance per id, as long as the vertex
     * keeps its type.
     */
    public Variable materialize(int id, Runtime runtime) {
        int type = table.type(id);
        if (id < made.length && made[id] != null && madeType[id] == type) return made[id];
        Variable given = variablesById.get(id);
        Variable v = given != null && type(given.parameterizedType()) == type ? given : build(id, type, runtime);
        if (v == null) v = given;
        if (v == null) {
            throw new IllegalStateException("No variable for vertex " + table.key(id) + ", " + table.kind(id));
        }
        if (given == null) {
            variablesById.put(id, v);
            ids.putIfAbsent(idKey(v), id);
        }
        remember(id, v, type);
        return v;
    }

    private void remember(int id, Variable v, int type) {
        if (id >= made.length) {
            int size = Math.max(id + 1, 2 * made.length);
            made = Arrays.copyOf(made, size);
            madeType = Arrays.copyOf(madeType, size);
        }
        made[id] = v;
        madeType[id] = type;
    }

    /** As {@link #retypeAs}, and {@link #materialize} gives this instance from now on. */
    public int enterAs(Variable v) {
        int id = retypeAs(v);
        remember(id, v, table.type(id));
        return id;
    }

    private Variable build(int id, int type, Runtime runtime) {
        ParameterizedType pt = typeOfId.get(type);
        if (table.kind(id) == Kind.SHARED) return new SharedVariable(table.name(id), pt, runtime);
        int parent = table.parent(id);
        if (parent == VertexTable.NONE) return null;
        Expression scope = runtime.newVariableExpression(materialize(parent, runtime));
        return switch (table.kind(id)) {
            case FIELD -> runtime.newFieldReference(fieldInfo(table.fieldOf(id), type), scope, pt);
            case ELEMENT -> {
                int index = table.indexVertex(id);
                Long constant = table.indexConstantOrNull(id);
                Expression ix = index != VertexTable.NONE ? runtime.newVariableExpression(materialize(index, runtime))
                        : constant != null ? runtime.newInt(constant.intValue())
                        : indexExpressions.get(table.indexKey(id));
                yield ix == null ? null : runtime.newDependentVariable(scope, ix, pt);
            }
            default -> null;
        };
    }

    // the field infos of one field after the first: equal by identity, with another name and type ('§kvs', '§vks')
    private final Map<Integer, List<FieldInfo>> otherFieldInfos = new HashMap<>();

    private void otherInfo(int field, FieldInfo fi) {
        if (fieldInfos.get(field) == fi) return;
        List<FieldInfo> others = otherFieldInfos.computeIfAbsent(field, _ -> new ArrayList<>());
        for (FieldInfo other : others) if (other == fi) return;
        others.add(fi);
    }

    /** The field of this id whose own type is {@code type}; else the first one seen. */
    private FieldInfo fieldInfo(int field, int type) {
        FieldInfo first = fieldInfos.get(field);
        List<FieldInfo> others = otherFieldInfos.get(field);
        if (others == null || type(first.type()) == type) return first;
        for (FieldInfo other : others) if (type(other.type()) == type) return other;
        return first;
    }

    /** whether an equal variable was given an id before */
    public boolean known(Variable variable) {
        return ids.containsKey(idKey(variable));
    }

    public VertexTable table() {
        return table;
    }

    /*
     #123 LOCALDECLCHECK (diagnostic): a local's name reached with another declaration than before, in this table.
     Prints the method, the name, both declarations' types and assignment expressions, and whether each was seen
     in a LocalVariableCreation (a declaration in the source) or only as a reference.
     */
    private static final boolean LOCAL_DECL_CHECK = io.codelaser.maddi.modification.link.impl.Gate.isSet("LOCALDECLCHECK");
    private static final java.util.concurrent.atomic.AtomicLong LOCAL_DECL_CLASHES = new java.util.concurrent.atomic.AtomicLong();
    // engine-made locals ('$_ce7', '$__sv_x'): every copy has its own declaration; counted, not printed
    private static final java.util.concurrent.atomic.AtomicLong LOCAL_DECL_ENGINE = new java.util.concurrent.atomic.AtomicLong();
    static {
        if (LOCAL_DECL_CHECK) java.lang.Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println(
                "LOCALDECLTOTALS source " + LOCAL_DECL_CLASHES.get() + ", engine-made " + LOCAL_DECL_ENGINE.get())));
    }
    private Map<String, List<LocalVariable>> localDeclarations;

    private void checkLocalDeclaration(LocalVariable lv) {
        if (localDeclarations == null) localDeclarations = new HashMap<>();
        List<LocalVariable> seen = localDeclarations.computeIfAbsent(lv.fullyQualifiedName(), _ -> new ArrayList<>());
        for (LocalVariable s : seen) if (s.declarationId() == lv.declarationId()) return;
        if (!seen.isEmpty()) {
            LocalVariable first = seen.getFirst();
            if (lv.fullyQualifiedName().startsWith("$")) {
                LOCAL_DECL_ENGINE.incrementAndGet();
                seen.add(lv);
                return;
            }
            long n = LOCAL_DECL_CLASHES.incrementAndGet();
            if (n <= 20000) {
                System.out.println("LOCALDECL " + io.codelaser.maddi.modification.link.impl.LinkComputerImpl.currentMethod() + " | " + lv.fullyQualifiedName()
                                   + " | " + seen.size() + " before | first " + first.parameterizedType() + " = "
                                   + first.assignmentExpression() + " | now " + lv.parameterizedType() + " = "
                                   + lv.assignmentExpression());
            }
        }
        seen.add(lv);
    }

    public int id(Variable variable) {
        if (LOCAL_DECL_CHECK && variable instanceof LocalVariable lv) checkLocalDeclaration(lv);
        Object idKey = idKey(variable);
        Integer known = ids.get(idKey);
        if (known != null) {
            if (variable instanceof FieldReference && variablesById.get(known) != variable) reachedThrough(variable);
            return known;
        }
        int id = compute(variable);
        ids.put(idKey, id);
        variablesById.putIfAbsent(id, variable);
        return id;
    }

    // an equal variable, another instance: the 'this' at the root of its chain can be another one (VertexTable.otherThis)
    private void reachedThrough(Variable variable) {
        for (Variable v = variable; v != null; ) {
            if (v instanceof FieldReference fr) {
                if (fr.scopeVariable() instanceof This thisVar) {
                    if (!fr.isStatic()) {
                        Integer field = ids.get(idKey(fr));
                        table.reachedThrough(field != null ? field : id(fr), id(thisVar));
                    }
                    return;
                }
                v = fr.scopeVariable();
            } else if (v instanceof DependentVariable dv) {
                v = dv.arrayVariable();
            } else {
                return;
            }
        }
    }

    private int compute(Variable v) {
        int t = type(v.parameterizedType());
        if (v instanceof FieldReference fr) {
            int f = field(fr.fieldInfo());
            if (fr.scopeVariable() != null && !fr.isStatic()) {
                return table.field(id(fr.scopeVariable()), f, t, type(fr.scopeVariable().parameterizedType()));
            }
            // a field with an identity is equal by it (and its scope), not by name
            String key = fr.fieldInfo().identity() == null ? v.fullyQualifiedName()
                    : fr.isStatic() ? table.fieldKey(f) : table.fieldKey(f) + "#" + v.fullyQualifiedName();
            int opaque = table.addOpaqueField(key, v.fullyQualifiedName(), f, t, vertexFlags(v));
            if (!NO_EXPRESSION_SCOPE_FIELD && expressionScoped(v)) table.setExpressionScopedRoot(opaque);
            return opaque;
        }
        if (v instanceof DependentVariable dv) {
            Variable array = dv.arrayVariable();
            Variable index = dv.indexVariable();
            Long constant = index == null && dv.indexExpression() instanceof IntConstant ic ? (long) ic.constant() : null;
            if (array != null) {
                int a = id(array);
                if (index != null) return table.element(a, id(index), t);
                String fqn = v.fullyQualifiedName();
                String indexKey = fqn.substring(array.fullyQualifiedName().length() + 1, fqn.length() - 1);
                if (constant == null) indexExpressions.putIfAbsent(indexKey, dv.indexExpression());
                String simple = v.simpleName();
                String indexSimple = simple.substring(array.simpleName().length() + 1, simple.length() - 1);
                return table.elementAt(a, VertexTable.NONE, indexKey, indexSimple, constant, t);
            }
            int ix = index == null ? VertexTable.NONE : id(index);
            return table.addOpaqueElement(v.fullyQualifiedName(), v.simpleName(), ix,
                    index == null ? null : index.fullyQualifiedName(), index == null ? null : index.simpleName(),
                    constant, t, vertexFlags(v));
        }
        int parameterIndex = v instanceof ParameterInfo pi ? pi.index() : VertexTable.NONE;
        if (LOCAL_BY_DECL && sourceLocal(v)) {
            return table.addRoot(localKey((LocalVariable) v), v.fullyQualifiedName(), v.simpleName(), kind(v), t,
                    vertexFlags(v), parameterIndex);
        }
        return table.addRoot(v.fullyQualifiedName(), v.simpleName(), kind(v), t, vertexFlags(v), parameterIndex);
    }

    private static final boolean NO_EXPRESSION_SCOPE_FIELD = io.codelaser.maddi.modification.link.impl.Gate.isSet("NOEXPRSCOPEFIELD");

    // WriteLinksAndModification.expressionScoped
    private static boolean expressionScoped(Variable variable) {
        Variable v = variable;
        while (v instanceof FieldReference fr) {
            Variable scope = fr.scopeVariable();
            if (scope == null) {
                return fr.scope() != null
                       && !(fr.scope() instanceof io.codelaser.maddi.cst.api.expression.VariableExpression);
            }
            v = scope;
        }
        return false;
    }

    private int vertexFlags(Variable v) {
        int f = 0;
        try {
            if (Util.hasVirtualFields(v)) f |= VertexTable.HAS_VIRTUAL_FIELDS;
        } catch (RuntimeException e) {
            // a wildcard or otherwise type-less variable
        }
        if (v instanceof MarkerVariable m) {
            if (m.isSomeValue()) f |= VertexTable.SOME_VALUE;
            if (m.isConstant()) f |= VertexTable.CONSTANT_MARKER;
            if (m.isConstant() && m.assignmentExpression() instanceof NullConstant) f |= VertexTable.NULL_CONSTANT;
        }
        if (v instanceof IntermediateVariable iv && iv.isNewObject()) f |= VertexTable.NEW_OBJECT;
        if (v instanceof IntermediateVariable iv && iv.isInlineCondition()) f |= VertexTable.INLINE_CONDITION;
        if (v instanceof ParameterInfo pi && pi.isUnnamed()) f |= VertexTable.UNNAMED;
        return f;
    }

    /**
     * Give the vertex of {@code v} the type of this instance (see {@link VertexTable#retype}). The engine keeps
     * the instance with which a vertex entered it, until the vertex is removed; the caller retypes exactly then: when
     * an instance enters the graph through a link while its vertex is absent.
     */
    public int retypeAs(Variable v) {
        int id = id(v);
        int type = type(v.parameterizedType());
        if (type != table.type(id)) {
            boolean derived = table.parent(id) != VertexTable.NONE;
            table.retype(id, type, derived ? table.flagsOfDerivedType(type) : vertexFlags(v));
        }
        // and the type each reference on its chain gives its scope: one name can carry another scope type per
        // instance ('$__rv5.§kv.§k' owned by SimpleImmutableEntry.§KV on a scope typed Map.Entry.§KV), and
        // re-scoping re-owns by it (VariableTranslationMap)
        for (Variable c = v; c instanceof FieldReference fr && fr.scopeVariable() != null; c = fr.scopeVariable()) {
            table.rescopeType(id(c), type(fr.scopeVariable().parameterizedType()));
        }
        return id;
    }

    public static Kind kindOf(Variable v) {
        return kind(v);
    }

    private static Kind kind(Variable v) {
        return switch (v) {
            case This _ -> Kind.THIS;
            case ParameterInfo _ -> Kind.PARAMETER;
            case ReturnVariable _ -> Kind.RETURN;
            case SharedVariable _ -> Kind.SHARED;
            case FunctionalInterfaceVariable _ -> Kind.FUNCTIONAL;
            case AppliedFunctionalInterfaceVariable _ -> Kind.APPLIED_FUNCTIONAL;
            case MarkerVariable _ -> Kind.MARKER;
            case IntermediateVariable _ -> Kind.INTERMEDIATE;
            case ObjectCreationVariable _ -> Kind.OBJECT_CREATION;
            case FieldReference _ -> Kind.FIELD;
            case DependentVariable _ -> Kind.ELEMENT;
            case LocalVariable _ -> Kind.LOCAL;
            default -> Kind.OTHER;
        };
    }

    public int field(FieldInfo fi) {
        Integer known = fields.get(fi);
        if (known != null) {
            otherInfo(known, fi);
            if (table.checksClashes() && fieldInfos.get(known) != fi && type(fieldInfos.get(known).type()) != type(fi.type())) {
                table.fieldWithTwoTypes(known);
            }
            return known;
        }
        int flags = 0;
        if (Util.virtual(fi)) flags |= VertexTable.F_VIRTUAL;
        if (Util.isVirtualModificationField(fi)) flags |= VertexTable.F_MODIFICATION;
        if (fi.isStatic()) flags |= VertexTable.F_STATIC;
        int tp = fi.type().typeParameter() == null ? VertexTable.NONE : fi.type().typeParameter().getIndex();
        int fieldType = type(fi.type());
        String fqn = variableFqn(fi);
        // FieldInfo.equals is by identity when there is one: one key per identity, whatever the name
        String key = fi.identity() == null ? fqn : "⟨" + fields.size() + "⟩" + fqn;
        int id = table.addField(key, fqn, fi.name(), fi.variableName(), flags, typeInfo(fi.owner()), tp, fieldType);
        fields.put(fi, id);
        if (fieldInfos.putIfAbsent(id, fi) == null) table.setFieldToken(id, CanonicalVirtuals.token(fi.identity()));
        if ((flags & VertexTable.F_MODIFICATION) != 0) table.setAtomicBooleanType(fieldType);
        return id;
    }

    // FieldReferenceImpl.fieldFqn: by the name the field's identity gives, and the owner name it gives, if any
    private static String variableFqn(FieldInfo fi) {
        String name = fi.variableName();
        String ownerName = fi.identity() instanceof FieldInfo.NamedIdentity named ? named.ownerName() : null;
        if (ownerName != null) return ownerName + "." + name;
        return name.equals(fi.name()) ? fi.fullyQualifiedName() : fi.owner().fullyQualifiedName() + "." + name;
    }

    private int typeInfo(TypeInfo ti) {
        if (ti == null) return VertexTable.NONE;
        Integer known = typeInfoIds.get(ti);
        if (known != null) return known;
        // TypeInfo.equals is by identity when there is one: one key per identity, whatever the name
        String fqn = ti.fullyQualifiedName();
        int id = table.typeInfo(ti.identity() == null ? fqn : "⟨t" + typeInfoIds.size() + "⟩" + fqn, fqn);
        typeInfoIds.put(ti, id);
        typeInfos.putIfAbsent(id, ti);
        if (ti.identity() instanceof CanonicalVirtuals.VirtualIdentity(int identity, String _)) {
            table.setContainerIdentity(id, identity);
        }
        return id;
    }

    private final Map<Integer, ParameterizedType> typeOfId = new HashMap<>();

    /**
     * The fields the table's derivations make: a re-owning by {@code CanonicalVirtuals.reowned}, a type's
     * '§m' by {@code VirtualFieldComputer.newMField}, so that each is the field, with the identity, the CST has.
     */
    public VertexTable.FieldMaker fieldMaker(Runtime runtime, VirtualFieldComputer vfc) {
        return new VertexTable.FieldMaker() {
            @Override
            public int reowned(int field, int ownerTypeInfo) {
                FieldInfo fi = fieldInfos.get(field);
                TypeInfo owner = typeInfos.get(ownerTypeInfo);
                if (fi == null || owner == null) return VertexTable.NONE;
                return VertexTableBuilder.this.field(CanonicalVirtuals.reowned(runtime, fi, owner));
            }

            @Override
            public String describe(int field, int type) {
                FieldInfo fi = fieldInfos.get(field);
                ParameterizedType pt = typeOfId.get(type);
                TypeInfo st = pt == null ? null : pt.typeInfo();
                TypeInfo owner = pt == null ? null : VariableTranslationMap.owner(runtime, pt);
                return "fieldInfo " + (fi == null ? "null" : fi.owner().fullyQualifiedName() + "." + fi.name() + " : " + fi.type()
                        + " owner fields " + fi.owner().fields().stream().map(f -> f.name() + ":" + f.type()).toList()
                        + " identity " + fi.owner().identity()) + " || scope type " + pt + " typeInfo "
                       + (st == null ? "null" : st.fullyQualifiedName() + " fields "
                          + st.fields().stream().map(f -> f.name() + ":" + f.type()).toList() + " identity " + st.identity())
                       + " || translation owner " + (owner == null ? "null" : owner.fullyQualifiedName());
            }

            @Override
            public int reownedForType(int field, int type) {
                FieldInfo fi = fieldInfos.get(field);
                ParameterizedType pt = typeOfId.get(type);
                if (fi == null || pt == null) return VertexTable.NONE;
                TypeInfo owner = VariableTranslationMap.owner(runtime, pt);
                if (owner == null) return VertexTable.NONE;
                return VertexTableBuilder.this.field(CanonicalVirtuals.reowned(runtime, fi, owner));
            }

            @Override
            public int ownContent(int field, int type) {
                ParameterizedType pt = typeOfId.get(type);
                if (pt == null) return VertexTable.NONE;
                FieldInfo content = CanonicalVirtuals.ownContent(runtime, fieldInfos.get(field), pt);
                return content == null ? VertexTable.NONE : VertexTableBuilder.this.field(content);
            }

            @Override
            public int mFieldForType(int type) {
                ParameterizedType pt = typeOfId.get(type);
                if (pt == null) return VertexTable.NONE;
                return VertexTableBuilder.this.field(vfc.newMField(
                        VariableTranslationMap.owner(runtime, pt)));
            }

            @Override
            public int mField(int ownerTypeInfo) {
                TypeInfo owner = typeInfos.get(ownerTypeInfo);
                if (owner == null) return VertexTable.NONE;
                return VertexTableBuilder.this.field(vfc.newMField(owner));
            }

            /*
             #275 (opt-out NOFIELDTYPEFROMSCOPE): the type of 'field' on a scope of 'scopeType', as RuntimeImpl.concreteFieldType
             gives a field reference: the declared type, with the owner's type parameters substituted through the
             scope's type (its concrete super type when the field is inherited)
             */
            @Override
            public int fieldTypeIn(int field, int scopeType) {
                FieldInfo fi = fieldInfos.get(field);
                ParameterizedType st = typeOfId.get(scopeType);
                if (fi == null || st == null) return VertexTable.NONE;
                ParameterizedType declared = fi.type();
                TypeInfo owner = fi.owner();
                if (owner == null || owner.typeParameters().isEmpty()) return VertexTableBuilder.this.type(declared);
                if (st.typeInfo() == null || st.arrays() > 0) return VertexTableBuilder.this.type(declared);
                ParameterizedType concreteOwner;
                try {
                    concreteOwner = st.typeInfo() == owner ? st : st.concreteSuperType(owner.asParameterizedType());
                } catch (RuntimeException e) {
                    return FIELD_TYPE_UNRELATED ? wildcardOwner(declared, owner) : VertexTable.NONE;
                }
                if (concreteOwner == null) return FIELD_TYPE_UNRELATED ? wildcardOwner(declared, owner) : VertexTable.NONE;
                java.util.Map<io.codelaser.maddi.cst.api.type.NamedType, ParameterizedType> map = concreteOwner.initialTypeParameterMap();
                if (map.isEmpty()) return VertexTableBuilder.this.type(declared);
                return VertexTableBuilder.this.type(declared.applyTranslation(runtime, map));
            }

            // the decision of VirtualFieldComputer.addModificationFieldEquivalence, on the two types
            @Override
            public int modificationEquivalence(int fromType, int toType) {
                ParameterizedType from = typeOfId.get(fromType);
                ParameterizedType to = typeOfId.get(toType);
                if (from == null || to == null) return 0;
                return vfc.modificationEquivalence(from, to) ? 1 : 0;
            }

            // #275 FIELDTYPEUNRELATED (default, opt-out NOFIELDTYPEUNRELATED): a scope whose type is not a subtype of the field's owner (a hiding or
            // unmerged declaration reached through a cast) gave NONE, and each derivation's instance type won in turn
            // ('$__rv6.delegate' EnumSet<?> <-> Collection<?>, 96 retypes in TestUtil.sanityCheckSet): the declared
            // type with the owner's parameters unknown
            private int wildcardOwner(ParameterizedType declared, TypeInfo owner) {
                java.util.Map<io.codelaser.maddi.cst.api.type.NamedType, ParameterizedType> map = new java.util.HashMap<>();
                owner.typeParameters().forEach(tp -> map.put(tp, runtime.parameterizedTypeWildcard()));
                return VertexTableBuilder.this.type(declared.applyTranslation(runtime, map));
            }

            @Override
            public int elementType(int type) {
                ParameterizedType pt = typeOfId.get(type);
                return pt == null || pt.arrays() == 0 ? VertexTable.NONE
                        : VertexTableBuilder.this.type(pt.copyWithOneFewerArrays());
            }

            @Override
            public int sliceType(int type, int negativeIndex) {
                // by the vertex's type, not its field's: one field has several names, each with its own container
                // ('§kvs' and '§vks' of one map), and the id stands for all of them
                ParameterizedType pt = typeOfId.get(type);
                TypeInfo container = pt == null ? null : pt.typeInfo();
                if (container == null || container.fields().size() < -negativeIndex) return VertexTable.NONE;
                return VertexTableBuilder.this.type(container.fields().get(-1 - negativeIndex).type().copyWithOneMoreArray());
            }
        };
    }

    /** The answer to {@link VertexTable#typeOrder}: {@code IdSharedVariables.typeOrder} on the types of two ids. */
    public IntBinaryOperator typeOrder(Runtime runtime) {
        return (id1, id2) -> {
            ParameterizedType a = typeOfId.get(id1);
            ParameterizedType b = typeOfId.get(id2);
            if (a == null || b == null) return a == b ? 0 : a == null ? 1 : -1;
            if (a.equals(b)) return 0;
            boolean aTakesB, bTakesA;
            try {
                aTakesB = a.isAssignableFrom(runtime, b);
                bTakesA = b.isAssignableFrom(runtime, a);
            } catch (RuntimeException e) {
                aTakesB = bTakesA = false;
            }
            if (aTakesB != bTakesA) return aTakesB ? 1 : -1;
            return a.detailedString().compareTo(b.detailedString());
        };
    }

    private static Object typeKey(ParameterizedType pt) {
        TypeInfo ti = pt == null ? null : pt.typeInfo();
        if (ti == null || !ti.simpleName().startsWith("§")) return pt;
        return List.of(pt, ti.fields().stream().map(FieldInfo::type).toList());
    }

    public int type(ParameterizedType pt) {
        if (pt == null) {
            return types.computeIfAbsent(null, _ -> table.addType(VertexTable.NONE, table.typeInfo(OBJECT), 0, 0,
                    new int[0]));
        }
        Object typeKey = typeKey(pt);
        Integer known = types.get(typeKey);
        if (known != null) return known;
        int flags = 0;
        if (pt.isPrimitiveStringClass()) flags |= VertexTable.T_PRIMITIVE_STRING_CLASS;
        if (pt.isPrimitiveExcludingVoid()) flags |= VertexTable.T_PRIMITIVE;
        if (pt.isJavaLangString()) flags |= VertexTable.T_STRING;
        try {
            if (analysisHelper.typeImmutableClass(pt).isMutable()) flags |= VertexTable.T_MUTABLE;
        } catch (RuntimeException | AssertionError e) {
            // no verdict for this type
        }
        TypeInfo best = pt.typeInfo() != null ? pt.typeInfo()
                : pt.typeParameter() != null ? pt.typeParameter().typeInfo() : null;
        if (best != null && (best.isAbstract() || best.compilationUnit().externalLibrary())) {
            flags |= VertexTable.T_HAS_VIRTUAL_FIELDS;
        }
        int[] args = pt.parameters().stream().mapToInt(p -> typeInfo(p.typeInfo())).toArray();
        int owner = pt.typeParameter() != null ? typeInfo(pt.typeParameter().typeInfo())
                : pt.typeInfo() != null ? typeInfo(pt.typeInfo()) : table.typeInfo(OBJECT);
        int id = table.addType(typeInfo(pt.typeInfo()), owner, pt.arrays(), flags, args);
        types.put(typeKey, id);
        typeOfId.put(id, pt);
        // a virtual-field container type ('§KV'): IdExpandSlice reads its fields and their types
        TypeInfo ti = pt.typeInfo();
        if (ti != null && ti.simpleName().startsWith("§")) {
            List<Integer> components = ti.fields().stream().map(this::field).toList();
            if (containersSent.add(typeInfo(ti))) table.setContainerFields(typeInfo(ti), components);
            table.setTypeContainerFields(id, components, ti.fields().stream().map(f -> type(f.type())).toList());
        }
        return id;
    }
}
