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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.info.TypeParameter;
import io.codelaser.maddi.cst.api.type.NullableState;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.modification.link.CommonTest;

/**
 * One object per definition, and equality by position (docs/design/virtual-identity-plan.md, stages 0 to 4).
 */
public class TestCanonicalVirtuals extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            class X {
                static class P { String s; }
                static class C extends P { String s; }
                static class D extends C { }
                interface I { }
                static class J implements I { String s; }
                static class K implements I { String s; }
                static class G<K> { K k; }
                static class H<P, R> { P p; R r; }
            }
            """;

    private TypeInfo x;

    // P
    private TypeInfo parse() {
        x = javaInspector.parse("a.b.X", INPUT);
        return type(x, "P");
    }

    private TypeInfo type(TypeInfo any, String simpleName) {
        return x.subTypes().stream().filter(t -> simpleName.equals(t.simpleName())).findFirst().orElseThrow();
    }

    @DisplayName("a real field is its declaration on an owner that inherits it, one hiding the other stay two")
    @Test
    public void realFieldsKeepTheirDeclaration() {
        TypeInfo p = parse();
        TypeInfo c = type(p, "C");
        TypeInfo d = type(p, "D");
        FieldInfo ps = p.getFieldByName("s", true);
        FieldInfo cs = c.getFieldByName("s", true);
        CanonicalVirtuals.beginAnalysis();
        try {
            // D inherits both: each is its declaration, read through D
            assertSame(ps, CanonicalVirtuals.reowned(runtime, ps, d));
            assertSame(cs, CanonicalVirtuals.reowned(runtime, cs, d));
            assertSame(ps, CanonicalVirtuals.reowned(runtime, ps, c));
            assertSame(ps, CanonicalVirtuals.reowned(runtime, ps, p));
        } finally {
            CanonicalVirtuals.endAnalysis();
        }
    }

    @DisplayName("a real field read through a type that does not have it is that type's field of the name")
    @Test
    public void realFieldOnATypeWithoutIt() {
        parse();
        TypeInfo i = type(x, "I");
        TypeInfo j = type(x, "J");
        TypeInfo k = type(x, "K");
        FieldInfo js = j.getFieldByName("s", true);
        FieldInfo ks = k.getFieldByName("s", true);
        CanonicalVirtuals.beginAnalysis();
        try {
            FieldInfo jsOnI = CanonicalVirtuals.reowned(runtime, js, i);
            FieldInfo ksOnI = CanonicalVirtuals.reowned(runtime, ks, i);
            assertSame(i, jsOnI.owner());
            assertSame(jsOnI, CanonicalVirtuals.reowned(runtime, js, i));
            // one object per declaration, and equal: one variable under a scope of the interface's type
            assertNotSame(jsOnI, ksOnI);
            assertEquals(jsOnI, ksOnI);
            // back on the implementation it is the declaration again
            assertSame(js, CanonicalVirtuals.reowned(runtime, jsOnI, j));
        } finally {
            CanonicalVirtuals.endAnalysis();
        }
    }

    @DisplayName("a computed and a translated virtual field of one owner, name and type are one object")
    @Test
    public void computedAndTranslatedAreOne() {
        TypeInfo d = type(parse(), "D");
        ParameterizedType string = runtime.stringParameterizedType();
        CanonicalVirtuals.beginAnalysis();
        try {
            FieldInfo computed = CanonicalVirtuals.field(runtime, d, "§x", string,
                    () -> VirtualFieldComputer.newFieldKeepName(runtime, "§x", string, d));
            FieldInfo translated = CanonicalVirtuals.translatedField(runtime, d, "§x", string, null,
                    () -> VirtualFieldComputer.newTranslatedField(runtime, "§x", string, d));
            assertSame(computed, translated);
        } finally {
            CanonicalVirtuals.endAnalysis();
        }
    }

    @DisplayName("a re-owned virtual field is the one made on its new owner, whichever comes first")
    @Test
    public void reownedVirtualIsTheDirectOne() {
        TypeInfo p = parse();
        TypeInfo d = type(p, "D");
        ParameterizedType string = runtime.stringParameterizedType();
        CanonicalVirtuals.beginAnalysis();
        try {
            // re-owned first, then made directly
            FieldInfo onP1 = CanonicalVirtuals.field(runtime, p, "§y", string,
                    () -> VirtualFieldComputer.newFieldKeepName(runtime, "§y", string, p));
            FieldInfo reowned1 = CanonicalVirtuals.reowned(runtime, onP1, d);
            FieldInfo direct1 = CanonicalVirtuals.field(runtime, d, "§y", string,
                    () -> VirtualFieldComputer.newFieldKeepName(runtime, "§y", string, d));
            assertSame(reowned1, direct1);
            assertSame(d, reowned1.owner());

            // made directly first, then re-owned
            FieldInfo direct2 = CanonicalVirtuals.field(runtime, d, "§z", string,
                    () -> VirtualFieldComputer.newFieldKeepName(runtime, "§z", string, d));
            FieldInfo onP2 = CanonicalVirtuals.field(runtime, p, "§z", string,
                    () -> VirtualFieldComputer.newFieldKeepName(runtime, "§z", string, p));
            assertSame(direct2, CanonicalVirtuals.reowned(runtime, onP2, d));

            // either order gives a field made the same way: no modifiers taken over from the source
            assertEquals(direct2.modifiers(), reowned1.modifiers());
            assertEquals(direct2.isFinal(), reowned1.isFinal());
        } finally {
            CanonicalVirtuals.endAnalysis();
        }
    }

    @DisplayName("a computed container carries its components' type parameters, as a translated one does")
    @Test
    public void computedContainerHasTypeParameters() {
        TypeInfo g = type(parse(), "G");
        FieldInfo k = g.getFieldByName("k", true);
        TypeInfo computed = VirtualFieldComputer.makeComputedContainer(runtime, g, "K", java.util.List.of(k));
        assertEquals(g.typeParameters(), computed.typeParameters());
        TypeInfo translated = VirtualFieldComputer.makeContainer(runtime, g, "K", java.util.List.of(k));
        assertEquals(translated.typeParameters(), computed.typeParameters());
    }

    @DisplayName("a translated container has fields of its own, made as a computed one's are")
    @Test
    public void translatedContainerOwnsItsFields() {
        TypeInfo g = type(parse(), "G");
        FieldInfo k = g.getFieldByName("k", true);
        TypeInfo translated = VirtualFieldComputer.makeContainer(runtime, g, "K", java.util.List.of(k));
        TypeInfo computed = VirtualFieldComputer.makeComputedContainer(runtime, g, "K", java.util.List.of(k));
        FieldInfo own = translated.fields().getFirst();
        assertNotSame(k, own);
        assertSame(translated, own.owner());
        assertEquals(k.type(), own.type());
        assertEquals(computed.fields().getFirst().modifiers(), own.modifiers());
    }

    @DisplayName("computed containers of 'E' and of '? extends E' are one, as they are made alike")
    @Test
    public void computedContainerIgnoresComponentWildcard() {
        TypeInfo g = type(parse(), "G");
        FieldInfo k = g.getFieldByName("k", true);
        ParameterizedType kType = k.type();
        ParameterizedType extendsK = runtime.newParameterizedType(kType.typeParameter(), 0, runtime.wildcardExtends());
        FieldInfo kExtends = VirtualFieldComputer.newFieldKeepName(runtime, "§k", extendsK, g);
        CanonicalVirtuals.beginAnalysis();
        try {
            TypeInfo c1 = CanonicalVirtuals.container(runtime, g, "K", java.util.List.of(k),
                    () -> VirtualFieldComputer.makeComputedContainer(runtime, g, "K", java.util.List.of(k)));
            TypeInfo c2 = CanonicalVirtuals.container(runtime, g, "K", java.util.List.of(kExtends),
                    () -> VirtualFieldComputer.makeComputedContainer(runtime, g, "K", java.util.List.of(kExtends)));
            assertSame(c1, c2);
        } finally {
            CanonicalVirtuals.endAnalysis();
        }
    }

    @DisplayName("equally named components of one container get a repeat mark, before the array 's'es")
    @Test
    public void repeatedComponentNames() {
        TypeInfo g = type(parse(), "G");
        ParameterizedType string = runtime.stringParameterizedType();
        ParameterizedType strings = string.copyWithArrays(1);
        java.util.List<FieldInfo> components = java.util.List.of(
                VirtualFieldComputer.newFieldKeepName(runtime, "§x", string, g),
                VirtualFieldComputer.newFieldKeepName(runtime, "§y", string, g),
                VirtualFieldComputer.newFieldKeepName(runtime, "§z", strings, g),
                VirtualFieldComputer.newFieldKeepName(runtime, "§w", strings, g));
        TypeInfo computed = VirtualFieldComputer.makeComputedContainer(runtime, g, "$$$S$S", components);
        assertEquals(java.util.List.of("§$", "§$~2", "§$s", "§$~2s"),
                computed.fields().stream().map(FieldInfo::name).toList());
        // a translated container given the computed one's fields keeps their names
        TypeInfo translated = VirtualFieldComputer.makeContainer(runtime, g, "$$$S$S", computed.fields());
        assertEquals(java.util.List.of("§$", "§$~2", "§$s", "§$~2s"),
                translated.fields().stream().map(FieldInfo::name).toList());
        assertEquals("§$s", VirtualFieldComputer.baseComponentName("§$~2s"));
        assertEquals("§k", VirtualFieldComputer.baseComponentName("§k~12"));
        assertEquals("§k", VirtualFieldComputer.baseComponentName("§k"));
        // two references to the two components through one scope are two variables
        var scope = runtime.newVariableExpression(runtime.newLocalVariable("c",
                runtime.newParameterizedType(computed, 0)));
        assertNotEquals(runtime.newFieldReference(computed.fields().get(0), scope, string),
                runtime.newFieldReference(computed.fields().get(1), scope, string));
    }

    @DisplayName("a decoded container is exchanged for the one computed before, and a decoded field likewise")
    @Test
    public void decodedIsCanonical() {
        TypeInfo g = type(parse(), "G");
        FieldInfo k = g.getFieldByName("k", true);
        ParameterizedType string = runtime.stringParameterizedType();
        CanonicalVirtuals.beginAnalysis();
        try {
            TypeInfo computed = CanonicalVirtuals.container(runtime, g, "K", java.util.List.of(k),
                    () -> VirtualFieldComputer.makeComputedContainer(runtime, g, "K", java.util.List.of(k)));
            // a decoder makes its own, with fields of its own, then asks for the canonical one
            TypeInfo decoded = VirtualFieldComputer.makeContainer(runtime, g, "§K", computed.fields());
            assertNotSame(computed, decoded);
            assertSame(computed, CanonicalVirtuals.decodedContainer(runtime, decoded));

            FieldInfo direct = CanonicalVirtuals.field(runtime, g, "§q", string,
                    () -> VirtualFieldComputer.newFieldKeepName(runtime, "§q", string, g));
            assertSame(direct, CanonicalVirtuals.decodedField(runtime, g, "§q", string,
                    () -> VirtualFieldComputer.newFieldKeepName(runtime, "§q", string, g)));
        } finally {
            CanonicalVirtuals.endAnalysis();
        }
    }

    @DisplayName("per model: one object per definition outside an analysis too")
    @Test
    public void perModelOutsideAnAnalysis() {
        TypeInfo d = type(parse(), "D");
        ParameterizedType string = runtime.stringParameterizedType();
        FieldInfo a = CanonicalVirtuals.field(runtime, d, "§v", string,
                () -> VirtualFieldComputer.newFieldKeepName(runtime, "§v", string, d));
        assertSame(a, CanonicalVirtuals.field(runtime, d, "§v", string,
                () -> VirtualFieldComputer.newFieldKeepName(runtime, "§v", string, d)));
    }

    @DisplayName("two virtual fields of one name are two variables through one scope; one definition is one")
    @Test
    public void identityEquality() {
        TypeInfo d = type(parse(), "D");
        ParameterizedType string = runtime.stringParameterizedType();
        // a container's field and a plain one: two under every rule ('slot' makes concrete types one slot, 'shape'
        // every non-container type)
        TypeInfo g = type(d, "G");
        FieldInfo k = g.getFieldByName("k", true);
        TypeInfo container = CanonicalVirtuals.container(runtime, g, "K", List.of(k),
                () -> VirtualFieldComputer.makeComputedContainer(runtime, g, "K", List.of(k)));
        ParameterizedType integer = runtime.newParameterizedType(container, 0);
        FieldInfo s1 = CanonicalVirtuals.field(runtime, d, "§u", string,
                () -> VirtualFieldComputer.newFieldKeepName(runtime, "§u", string, d));
        FieldInfo i1 = CanonicalVirtuals.field(runtime, d, "§u", integer,
                () -> VirtualFieldComputer.newFieldKeepName(runtime, "§u", integer, d));
        assertEquals(s1.fullyQualifiedName(), i1.fullyQualifiedName(), "one name");
        assertNotEquals(s1, i1);
        var scope = runtime.newVariableExpression(runtime.newLocalVariable("v", d.asParameterizedType()));
        assertNotEquals(runtime.newFieldReference(s1, scope, string), runtime.newFieldReference(i1, scope, integer));
        assertEquals(runtime.newFieldReference(s1, scope, string), runtime.newFieldReference(s1, scope, string));
    }

    @DisplayName("gated, stage 5: hash and order of an identity do not depend on the order things are made in")
    @Test
    public void identityTokenIsCanonical() throws java.io.IOException {
        List<Object> first = twoOfOneName(true);
        beforeEach(); // a new model, a new table: numbers start again
        List<Object> second = twoOfOneName(false);
        assertEquals(first, second);
        assertNotEquals(first.get(0), first.get(1), "two tokens");
        assertNotEquals(0, first.getLast(), "ordered apart");
    }

    // the tokens and hashes of a String-typed and a container-typed '§u' on D, and the order of their references
    private List<Object> twoOfOneName(boolean stringFirst) {
        TypeInfo d = type(parse(), "D");
        ParameterizedType string = runtime.stringParameterizedType();
        TypeInfo g = type(d, "G");
        FieldInfo k = g.getFieldByName("k", true);
        FieldInfo[] made = new FieldInfo[2];
        for (int round = 0; round < 2; round++) {
            if ((round == 0) == stringFirst) {
                made[0] = CanonicalVirtuals.field(runtime, d, "§u", string,
                        () -> VirtualFieldComputer.newFieldKeepName(runtime, "§u", string, d));
            } else {
                TypeInfo container = CanonicalVirtuals.container(runtime, g, "K", List.of(k),
                        () -> VirtualFieldComputer.makeComputedContainer(runtime, g, "K", List.of(k)));
                ParameterizedType c = runtime.newParameterizedType(container, 0);
                made[1] = CanonicalVirtuals.field(runtime, d, "§u", c,
                        () -> VirtualFieldComputer.newFieldKeepName(runtime, "§u", c, d));
            }
        }
        var scope = runtime.newVariableExpression(runtime.newLocalVariable("v", d.asParameterizedType()));
        var r0 = runtime.newFieldReference(made[0], scope, made[0].type());
        var r1 = runtime.newFieldReference(made[1], scope, made[1].type());
        // each is named by its position: '§$' and '§<$>'
        return List.of(CanonicalVirtuals.token(made[0].identity()), CanonicalVirtuals.token(made[1].identity()),
                made[0].identity().hashCode(), made[1].identity().hashCode(), r0.hashCode(), r1.hashCode(),
                Integer.signum(CanonicalVirtuals.VARIABLE_ORDER.compare(r0, r1)));
    }

    @DisplayName("equal by owner, slot and shape, named by the position, never by the field's name")
    @Test
    public void positionEquality() {
        TypeInfo d = type(parse(), "D");
        TypeInfo g = type(d, "G");
        ParameterizedType string = runtime.stringParameterizedType();
        ParameterizedType kType = g.typeParameters().getFirst().asParameterizedType();
        ParameterizedType atomic = javaInspector.compiledTypesManager()
                .type(java.util.concurrent.atomic.AtomicBoolean.class).asParameterizedType();
        FieldInfo k = field(g, "§k", kType);
        FieldInfo kAsString = CanonicalVirtuals.translatedField(runtime, g, "§$", string, k,
                () -> VirtualFieldComputer.newTranslatedField(runtime, "§$", string, g));
        FieldInfo concrete = field(g, "§$", string);
        FieldInfo concretes = field(g, "§$s", string.copyWithArrays(1));
        FieldInfo m = field(g, "§m", atomic);
        FieldInfo mK = field(g, "§mK", atomic);
        FieldInfo onD = field(d, "§$", string);
        FieldInfo kField = g.getFieldByName("k", true);
        TypeInfo container = CanonicalVirtuals.container(runtime, g, "K", List.of(kField),
                () -> VirtualFieldComputer.makeComputedContainer(runtime, g, "K", List.of(kField)));
        FieldInfo inContainer = field(g, "§k", runtime.newParameterizedType(container, 0));

        assertNotSame(k, kAsString);
        assertEquals(k, kAsString, "K's content, seen as K or, translated, as String");
        assertEquals(k, concrete, "G has one type parameter: all its content is K's");
        assertNotEquals(m, mK, "the modification of the K[] is not that of the object");
        assertNotEquals(k, m);
        assertNotEquals(concrete, concretes, "another shape");
        assertNotEquals(concrete, onD, "another owner");
        assertNotEquals(concrete, inContainer, "a container is another shape");
        assertEquals("§k", k.variableName());
        assertEquals("§k", kAsString.variableName());
        assertEquals("§k", concrete.variableName(), "K's position");
        assertEquals("§ks", concretes.variableName());
        assertEquals("§m", m.variableName());
        assertEquals("§mK", mK.variableName());
        assertEquals("§k<$>", inContainer.variableName());
        assertEquals("§$", container.fields().getFirst().variableName());

        var scope = runtime.newVariableExpression(runtime.newLocalVariable("v", g.asParameterizedType()));
        var vk = runtime.newFieldReference(k, scope, k.type());
        var vkAsString = runtime.newFieldReference(kAsString, scope, kAsString.type());
        assertEquals(vk, vkAsString);
        assertEquals(vk.hashCode(), vkAsString.hashCode());
        assertEquals(vk.fullyQualifiedName(), vkAsString.fullyQualifiedName(), "one name, whichever is kept");
        assertEquals(0, CanonicalVirtuals.VARIABLE_ORDER.compare(vk, vkAsString));
        assertEquals("v.§k", vk.toString());
    }

    @DisplayName("the contents of two type parameters stay two, also when both are bound to String")
    @Test
    public void positionKeepsTypeParametersApart() {
        TypeInfo h = type(parse(), "H");
        ParameterizedType string = runtime.stringParameterizedType();
        FieldInfo p = field(h, "§p", h.typeParameters().get(0).asParameterizedType());
        FieldInfo r = field(h, "§r", h.typeParameters().get(1).asParameterizedType());
        FieldInfo pString = CanonicalVirtuals.translatedField(runtime, h, "§$", string, p,
                () -> VirtualFieldComputer.newTranslatedField(runtime, "§$", string, h));
        FieldInfo rString = CanonicalVirtuals.translatedField(runtime, h, "§$", string, r,
                () -> VirtualFieldComputer.newTranslatedField(runtime, "§$", string, h));
        assertNotEquals(p, r);
        assertNotEquals(pString, rString, "P and R both bound to String");
        assertEquals(p, pString);
        assertEquals(r, rString);
        assertEquals("§p", pString.variableName());
        assertEquals("§r", rString.variableName());
        // the varargs downgrade translates a translated field: the type parameter goes along
        FieldInfo rStrings = CanonicalVirtuals.translatedField(runtime, h, "§$s", string.copyWithArrays(1), rString,
                () -> VirtualFieldComputer.newTranslatedField(runtime, "§$s", string.copyWithArrays(1), h));
        assertEquals("§rs", rStrings.variableName());
    }

    @DisplayName("a field read from a stored summary with its slot is the one the analysis made")
    @Test
    public void positionDecodedWithSlot() {
        TypeInfo h = type(parse(), "H");
        ParameterizedType string = runtime.stringParameterizedType();
        TypeParameter tpP = h.typeParameters().get(0);
        TypeParameter tpR = h.typeParameters().get(1);
        FieldInfo p = field(h, "§p", tpP.asParameterizedType());
        FieldInfo r = field(h, "§r", tpR.asParameterizedType());
        FieldInfo pString = CanonicalVirtuals.translatedField(runtime, h, "§$", string, p,
                () -> VirtualFieldComputer.newTranslatedField(runtime, "§$", string, h));
        FieldInfo rString = CanonicalVirtuals.translatedField(runtime, h, "§$", string, r,
                () -> VirtualFieldComputer.newTranslatedField(runtime, "§$", string, h));

        assertNull(CanonicalVirtuals.slot(runtime, p), "its type says it");
        assertSame(tpP, CanonicalVirtuals.slot(runtime, pString));
        assertSame(tpR, CanonicalVirtuals.slot(runtime, rString));

        FieldInfo decodedP = CanonicalVirtuals.decodedField(runtime, h, "§$", string,
                CanonicalVirtuals.slot(runtime, pString),
                () -> VirtualFieldComputer.newFieldKeepName(runtime, "§$", string, h));
        FieldInfo decodedR = CanonicalVirtuals.decodedField(runtime, h, "§$", string,
                CanonicalVirtuals.slot(runtime, rString),
                () -> VirtualFieldComputer.newFieldKeepName(runtime, "§$", string, h));
        assertSame(pString, decodedP);
        assertSame(rString, decodedR);
        // without its slot (a summary written before), it is neither: a split, never a merge
        FieldInfo decodedBare = CanonicalVirtuals.decodedField(runtime, h, "§$", string,
                () -> VirtualFieldComputer.newFieldKeepName(runtime, "§$", string, h));
        assertNotEquals(pString, decodedBare);
        assertNotEquals(rString, decodedBare);
    }

    @DisplayName("two components of a container translated to one name and type are two fields, each its position")
    @Test
    public void componentsUnderOneNameStayApart() {
        TypeInfo h = type(parse(), "H");
        ParameterizedType string = runtime.stringParameterizedType();
        FieldInfo p = field(h, "§p", h.typeParameters().get(0).asParameterizedType());
        FieldInfo r = field(h, "§r", h.typeParameters().get(1).asParameterizedType());
        TypeInfo container = VirtualFieldComputer.makeComputedContainer(runtime, h, "PR", java.util.List.of(p, r));
        FieldInfo first = container.fields().get(0);
        FieldInfo second = container.fields().get(1);
        // P and R both a String at the call: one name, one type, two positions
        FieldInfo firstString = CanonicalVirtuals.translatedField(runtime, container, "§$", string, first,
                () -> VirtualFieldComputer.newTranslatedField(runtime, "§$", string, container));
        FieldInfo secondString = CanonicalVirtuals.translatedField(runtime, container, "§$", string, second,
                () -> VirtualFieldComputer.newTranslatedField(runtime, "§$", string, container));
        assertNotSame(firstString, secondString);
        assertNotEquals(firstString, secondString);
        assertEquals(0, CanonicalVirtuals.component(runtime, firstString));
        assertEquals(1, CanonicalVirtuals.component(runtime, secondString));
        assertEquals(-1, CanonicalVirtuals.component(runtime, first), "a component under its own name");

        // read back from a stored summary with the component it stands for, each is the one the analysis made
        assertSame(firstString, CanonicalVirtuals.decodedComponentField(runtime, container, "§$", string, 0,
                () -> VirtualFieldComputer.newFieldKeepName(runtime, "§$", string, container)));
        assertSame(secondString, CanonicalVirtuals.decodedComponentField(runtime, container, "§$", string, 1,
                () -> VirtualFieldComputer.newFieldKeepName(runtime, "§$", string, container)));
    }

    private FieldInfo field(TypeInfo owner, String name, ParameterizedType type) {
        return CanonicalVirtuals.field(runtime, owner, name, type,
                () -> VirtualFieldComputer.newFieldKeepName(runtime, name, type, owner));
    }

    @DisplayName("virtual fields whose types differ only in nullability are two objects")
    @Test
    public void nullabilityIsPartOfTheKey() {
        TypeInfo d = type(parse(), "D");
        ParameterizedType string = runtime.stringParameterizedType();
        ParameterizedType nullableString = string.withNullable(NullableState.NULLABLE);
        CanonicalVirtuals.beginAnalysis();
        try {
            FieldInfo a = CanonicalVirtuals.field(runtime, d, "§w", string,
                    () -> VirtualFieldComputer.newFieldKeepName(runtime, "§w", string, d));
            FieldInfo b = CanonicalVirtuals.field(runtime, d, "§w", nullableString,
                    () -> VirtualFieldComputer.newFieldKeepName(runtime, "§w", nullableString, d));
            assertNotSame(a, b);
        } finally {
            CanonicalVirtuals.endAnalysis();
        }
    }
}
