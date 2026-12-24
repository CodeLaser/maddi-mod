package io.codelaser.maddi.modification.link.impl;

import java.util.List;

import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.info.TypeParameter;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.variable.LinkNature;

/*
 CodeLaser/maddi-mod#205, on by default, opt-out NOCONTENTOFFIELDS: 'interface Ref<V>' speaks of its content, '§v'; its implementation
 'Strong<V> { final V referent; }' of a field. Where a Strong meets a summary in terms of Ref (an abstract setter that keeps its
 argument, an abstract factory that returns a new Strong), the field is what the content is.
 */
class ContentOfFields {
    private ContentOfFields() {
    }

    // settable for tests
    static boolean enabled = !Gate.isSet("NOCONTENTOFFIELDS");

    record Held(Variable content, LinkNature nature) {
    }

    /**
     * What of 'target', content of the shape of 'content', is in 'field' of an implementation of type 'as': all of it, or for
     * 'Ref<K, V>', whose content is a pair, the V. Null when it need not be.
     */
    static Held holds(Runtime runtime, FieldInfo content, Variable target, FieldInfo field, ParameterizedType as) {
        TypeParameter ofField = field.type().typeParameter();
        if (field.isStatic() || Util.virtual(field) || ofField == null || field.type().arrays() > 0
            || ofField.getOwner().isRight() || as.typeInfo() == null) return null;
        TypeParameter ofContent = seenAs(ofField, as.typeInfo());
        return ofContent == null ? null : part(runtime, content, target, ofContent.getIndex(), as);
    }

    /** The content of 'as' that is of its type parameter with this index. */
    static Held part(Runtime runtime, FieldInfo content, Variable target, int index, ParameterizedType as) {
        ParameterizedType type = content.type();
        if (type.typeParameter() != null) {
            if (type.arrays() == 0) return new Held(target, LinkNatureImpl.IS_ASSIGNED_FROM);
            return type.arrays() == 1 ? new Held(target, LinkNatureImpl.CONTAINS_AS_MEMBER) : null;
        }
        TypeInfo container = target.parameterizedType().typeInfo();
        if (type.arrays() > 0 || !isPair(container) || !isPair(type.typeInfo())
            || container.fields().size() != type.typeInfo().fields().size()
            || index >= container.fields().size()
            || container.fields().size() != as.typeInfo().typeParameters().size()) return null;
        FieldInfo part = container.fields().get(index);
        return new Held(runtime.newFieldReference(part, runtime.newVariableExpression(target), part.type()),
                LinkNatureImpl.IS_ASSIGNED_FROM);
    }

    // V of Strong is V of Ref. A field named through the interface (#251) has the interface for owner; the type parameter is
    // still that of the class
    private static TypeParameter seenAs(TypeParameter ofField, TypeInfo as) {
        TypeInfo owner = ofField.getOwner().getLeft();
        if (owner == as) return ofField;
        ParameterizedType superType = owner.asParameterizedType().concreteSuperType(as.asParameterizedType());
        if (superType == null) return null;
        for (int i = 0; i < superType.parameters().size() && i < as.typeParameters().size(); i++) {
            if (ofField.equals(superType.parameters().get(i).typeParameter())) return as.typeParameters().get(i);
        }
        return null;
    }

    // the container of the contents of two or more type parameters; not a class that is the content, the ZipEntry of a Ref<ZipEntry>
    static boolean isPair(TypeInfo typeInfo) {
        return typeInfo != null && typeInfo.fields().size() > 1 && typeInfo.fields().stream().allMatch(Util::virtual);
    }

    static List<FieldInfo> fields(TypeInfo typeInfo) {
        return typeInfo.isInterface() || typeInfo.compilationUnit().externalLibrary() ? List.of() : typeInfo.fields();
    }
}
