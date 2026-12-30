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

package io.codelaser.maddi.modification.prepwork;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.InfoMapView;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;

/**
 * The view {@link CarryDerived} rewires through: as the re-parse's own, but a declaration that the new generation no
 * longer has is {@link Gone}, whichever way the map would answer. Private members are not part of what makes a
 * dependent parsed again ({@code DeclarationSignature}), so a rewired type's analyzer output can still name one that
 * was renamed or removed: {@code c.list} in the links of a caller of {@code c.add(x)} (CodeLaser/maddi-mod#353). The map
 * itself throws a {@code NullPointerException} when the changed type was copied as well as parsed again (one source
 * set), and answers with the old object when it was only parsed again (a source set of its own).
 * <p>
 * Only declarations are judged: the link engine's virtual fields, its containers, and the types and members declared
 * inside a method body go to the map as they are.
 */
class CarryView implements InfoMapView {

    /** A value names a declaration that the new generation does not have. */
    static final class Gone extends RuntimeException {
        Gone(String what) {
            super(what, null, false, false);
        }
    }

    private final InfoMapView view;
    private final Map<Object, Boolean> checked = new IdentityHashMap<>();

    CarryView(InfoMapView view) {
        this.view = view;
    }

    private void check(Object info, String name, Supplier<Boolean> isGone) {
        Boolean gone = checked.get(info);
        if (gone == null) {
            gone = isGone.get();
            checked.put(info, gone);
        }
        if (gone) throw new Gone(name);
    }

    private void check(TypeInfo type) {
        check(type, type.fullyQualifiedName(), () -> {
            if (type.compilationUnitOrEnclosingType().isLeft()) return false;
            check(type.compilationUnitOrEnclosingType().getRight());
            return isDeclared(type) && view.typeInfoNullIfAbsent(type) == null;
        });
    }

    // a primary type, or a member type of a declared one; not an anonymous or local type, or a container made by the
    // analysis (nor what is nested in one): the map makes those on demand
    private static boolean isDeclared(TypeInfo type) {
        if (type.compilationUnitOrEnclosingType().isLeft()) return true;
        TypeInfo enclosing = type.compilationUnitOrEnclosingType().getRight();
        return enclosing.subTypes().stream().anyMatch(s -> s == type) && isDeclared(enclosing);
    }

    private void check(MethodInfo method) {
        TypeInfo owner = method.typeInfo();
        check(owner);
        check(method, method.fullyQualifiedName(), () -> {
            TypeInfo now = view.typeInfoNullIfAbsent(owner);
            return now != null && now != owner && isDeclared(owner)
                   && owner.constructorAndMethodStream().anyMatch(m -> m == method)
                   && now.constructorAndMethodStream().noneMatch(method::equals);
        });
    }

    private void check(FieldInfo field) {
        check(field.owner());
        check(field, field.fullyQualifiedName(), () -> {
            TypeInfo declaring = declaring(field);
            if (declaring == null || !isDeclared(declaring)) return false;
            TypeInfo now = view.typeInfoNullIfAbsent(declaring);
            return now != null && now != declaring && now.getFieldByName(field.name(), false) == null;
        });
    }

    // the type that declares the field: its owner, or for an inherited field seen through a subtype, a supertype
    // (InfoMapImpl.rewiredNonMember); null for a virtual field
    private static TypeInfo declaring(FieldInfo field) {
        TypeInfo owner = field.owner();
        if (owner.getFieldByName(field.name(), false) != null) return owner;
        for (TypeInfo superType : owner.superTypesExcludingJavaLangObject()) {
            if (superType.getFieldByName(field.name(), false) != null) return superType;
        }
        return null;
    }

    @Override
    public TypeInfo typeInfo(TypeInfo typeInfo) {
        check(typeInfo);
        return view.typeInfo(typeInfo);
    }

    @Override
    public TypeInfo typeInfoRecurseAllPhases(TypeInfo typeInfo) {
        check(typeInfo);
        return view.typeInfoRecurseAllPhases(typeInfo);
    }

    @Override
    public MethodInfo methodInfo(MethodInfo methodInfo) {
        check(methodInfo);
        return view.methodInfo(methodInfo);
    }

    @Override
    public FieldInfo fieldInfo(FieldInfo fieldInfo) {
        check(fieldInfo);
        return view.fieldInfo(fieldInfo);
    }

    @Override
    public ParameterInfo parameterInfo(ParameterInfo parameterInfo) {
        check(parameterInfo.methodInfo());
        return view.parameterInfo(parameterInfo);
    }

    @Override
    public Set<TypeInfo> rewiredTypes() {
        return view.rewiredTypes();
    }

    @Override
    public TypeInfo typeInfoNullIfAbsent(TypeInfo typeInfo) {
        return view.typeInfoNullIfAbsent(typeInfo);
    }

    @Override
    public <T> T rewired(T original, Supplier<T> rewire) {
        return view.rewired(original, rewire);
    }

    @Override
    public <T> T rewiredIfPresent(T original) {
        return view.rewiredIfPresent(original);
    }

    @Override
    public void releaseRewireMemo() {
        view.releaseRewireMemo();
    }

    @Override
    public void registerRewired(Object original, Object rewired) {
        view.registerRewired(original, rewired);
    }

    @Override
    public boolean carryIntrinsic() {
        return view.carryIntrinsic();
    }
}
