package io.codelaser.maddi.modification.link.impl.core;

import java.util.List;
import java.util.function.IntBinaryOperator;

/**
 * The vertex table of one method's link core, as Java's side uses it: Java enters the method's variables as vertices
 * ({@code VertexTableBuilder}) and reads them back; the core derives the rest (fields, elements, group
 * representatives). Ids are the core's. Made by {@link LinkCore#newTable}; a table only serves a graph of the same
 * core. See id-graph.md, and {@code core-boundary.txt} for the calls Java's side makes.
 * <p>
 * The constants, {@link Kind} and {@link FieldMaker} are the table's protocol: both sides use the same values.
 */
public interface CoreTable {

    int NONE = -1;

    enum Kind {
        THIS, PARAMETER, LOCAL, FIELD, ELEMENT, RETURN, SHARED, MARKER, INTERMEDIATE, OBJECT_CREATION,
        FUNCTIONAL, APPLIED_FUNCTIONAL, OTHER
    }

    // vertex flags
    int HAS_VIRTUAL_FIELDS = 1;   // Util.hasVirtualFields
    int NULL_CONSTANT = 2;        // a constant marker of 'null'
    int SOME_VALUE = 4;           // the someValue marker '$_v'
    int CONSTANT_MARKER = 8;      // MarkerVariable.isConstant
    int NEW_OBJECT = 16;          // IntermediateVariable.isNewObject
    int UNNAMED = 32;             // an unnamed parameter '_'
    int INLINE_CONDITION = 64;    // IntermediateVariable.isInlineCondition: '$__ic'

    // field flags
    int F_VIRTUAL = 1;            // a virtual field: '§...'
    int F_MODIFICATION = 2;       // the modification field '§m' (an AtomicBoolean)
    int F_STATIC = 4;

    // type flags
    int T_PRIMITIVE_STRING_CLASS = 1;
    int T_MUTABLE = 2;            // AnalysisHelper.typeImmutable(..).isMutable(), at build time
    int T_HAS_VIRTUAL_FIELDS = 4; // its type info is abstract or from a library
    int T_PRIMITIVE = 8;          // isPrimitiveExcludingVoid
    int T_STRING = 16;            // isJavaLangString

    /*
     The fields a derivation makes, made with {@code CanonicalVirtuals}: which field a re-owning or a type's '§m' is,
     and so its identity, depends on equivalences the table does not hold. Without a maker they are built by name.
     Implemented by Java's side: the core calls it.
     */
    interface FieldMaker {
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

        /** see {@code VertexTable.ownContent}; NONE when there is nothing to change */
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

    /**
     * The switches this table runs with, read by the core itself: whether a field's type follows its scope's type,
     * whether a scope's type follows its parent, whether '§m' follows the scope's type, whether '§m' is one per
     * owner, whether elements print canonically. Tab-separated {@code true}/{@code false}, in that order; for
     * {@link GraphLog}'s create line, so a replay runs with what the core ran with.
     */
    String switches();

    // ---- set up by Java's side, before the first vertex

    void setMethodName(String methodName);

    String methodName();

    void setFieldMaker(FieldMaker fieldMaker);

    /** {@code isAssignableFrom} on two types' ids, Java's answer (a call into Java). */
    void setTypeOrder(IntBinaryOperator typeOrder);

    // ---- types

    int typeInfo(String fqn);

    int typeInfo(String key, String fqn);

    int addType(int typeInfo, int owner, int arrays, int flags, int[] parameterInfos);

    void retype(int v, int type, int flagBits);

    void rescopeType(int v, int scopeTypeOfReference);

    int flagsOfDerivedType(int type);

    String typeName(int t);

    void setAtomicBooleanType(int type);

    void setContainerFields(int typeInfo, List<Integer> fields);

    void setContainerIdentity(int typeInfo, int identity);

    void setTypeContainerFields(int type, List<Integer> fields, List<Integer> fieldTypes);

    // ---- vertices Java enters

    int addRoot(String key, String simpleName, Kind kind, int type, int flags, int parameterIndex);

    int addRoot(String key, String name, String simpleName, Kind kind, int type, int flags, int parameterIndex);

    int addField(String key, String fqn, String name, String variableName, int flags, int ownerTypeInfo,
                 int typeParameter, int fieldType);

    void setFieldToken(int field, String token);

    int addOpaqueField(String key, String name, int field, int type, int flags);

    /** {@code indexKey} and {@code indexSimple} may be null. */
    int addOpaqueElement(String key, String simpleName, int indexVertex, String indexKey, String indexSimple,
                         Long indexConstant, int type, int flags);

    void setExpressionScopedRoot(int v);

    void reachedThrough(int field, int thisVertex);

    /** Whether the table reports a field entered with two types ({@link #fieldWithTwoTypes}). */
    boolean checksClashes();

    void fieldWithTwoTypes(int field);

    // ---- derived vertices

    int field(int scope, int field, int type, int scopeTypeOfReference);

    int element(int array, int index, int type);

    int elementAt(int array, int index, String indexKeyPart, String indexSimplePart, Long constant, int type);

    // ---- reading a vertex

    Kind kind(int v);

    String key(int v);

    String name(int v);

    String printed(int v);

    int parent(int v);

    int type(int v);

    int fieldOf(int v);

    String fieldKey(int field);

    int indexVertex(int v);

    String indexKey(int v);

    Long indexConstantOrNull(int v);

    int[] modificationFieldEquivalence(int from, int to);
}
