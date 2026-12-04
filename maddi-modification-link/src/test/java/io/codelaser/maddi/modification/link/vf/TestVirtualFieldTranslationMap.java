package io.codelaser.maddi.modification.link.vf;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.expression.VariableExpression;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.info.TypeParameter;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.Util;
import io.codelaser.maddi.modification.prepwork.variable.ReturnVariable;
import io.codelaser.maddi.modification.prepwork.variable.VirtualFieldTranslationMap;
import io.codelaser.maddi.modification.prepwork.variable.impl.ReturnVariableImpl;

public class TestVirtualFieldTranslationMap extends CommonTest {

    @DisplayName("translate type parameter")
    @Test
    public void test1() {
        TypeInfo iterable = javaInspector.compiledTypesManager().type(Iterable.class);
        TypeParameter iterableTp = iterable.typeParameters().getFirst();

        TypeInfo arrayList = javaInspector.compiledTypesManager().type(ArrayList.class);
        TypeParameter arrayListTp = arrayList.typeParameters().getFirst();

        VirtualFieldTranslationMap ftm = new VirtualFieldTranslationMapImpl(null, runtime);
        ftm.put(arrayListTp, iterableTp.asParameterizedType());

        ReturnVariable rv = new ReturnVariableImpl(arrayList.findUniqueMethod("get", 1));
        assertEquals("Type param E", rv.parameterizedType().toString());

        VariableExpression veRv = runtime.newVariableExpression(rv);
        VariableExpression tVeRv = (VariableExpression) veRv.translate(ftm);
        assertEquals("return get", tVeRv.toString());
        assertEquals("Type param T", tVeRv.parameterizedType().toString());
    }

    @DisplayName("translate array VF")
    @Test
    public void test2() {
        VirtualFieldComputer vfc = new VirtualFieldComputer(javaInspector);
        TypeInfo optional = javaInspector.compiledTypesManager().type(Optional.class);
        TypeInfo list = javaInspector.compiledTypesManager().type(List.class);
        ParameterizedType tpArray = optional.asParameterizedType().parameters().getFirst().copyWithArrays(1);
        ParameterizedType listTpArray = runtime.newParameterizedType(list, List.of(tpArray));
        assertEquals("java.util.List<T[]>", listTpArray.descriptor());
        VirtualFieldComputer.VfTm vfTmListTpArray = vfc.compute(listTpArray, true);
        VirtualFields vfListTpArray = vfTmListTpArray.virtualFields();
        assertEquals("§m - T[][] §tss", vfListTpArray.toString());

        TypeParameter list0 = list.typeParameters().getFirst();
        {
            // replace type parameter by other type parameter
            VirtualFieldTranslationMap ftm = new VirtualFieldTranslationMapImpl(vfc, runtime);
            ftm.put(optional.typeParameters().getFirst(), list0.asParameterizedType());

            FieldReference fr = runtime.newFieldReference(vfListTpArray.hiddenContent());
            Variable tFr = ftm.translateVariableRecursively(fr);
            assertEquals("§ess", tFr.simpleName());
            assertEquals("Type param E[][]", tFr.parameterizedType().toString());
            assertEquals("E=TP#0 in List []", tFr.parameterizedType().typeParameter().toStringWithTypeBounds());
        }
        {
            // inject array VF into array VF
            VirtualFieldTranslationMap ftm = new VirtualFieldTranslationMapImpl(vfc, runtime);
            ftm.put(optional.typeParameters().getFirst(), list0.asParameterizedType().copyWithArrays(1));

            FieldReference fr = runtime.newFieldReference(vfListTpArray.hiddenContent());
            Variable tFr = ftm.translateVariableRecursively(fr);
            assertEquals("§esss", tFr.simpleName());
            assertEquals("Type param E[][][]", tFr.parameterizedType().toString());
            assertEquals("E=TP#0 in List []", tFr.parameterizedType().typeParameter().toStringWithTypeBounds());
        }
        {
            // inject ordinary type into array VF
            VirtualFieldTranslationMap ftm = new VirtualFieldTranslationMapImpl(vfc, runtime);
            ftm.put(optional.typeParameters().getFirst(), runtime.stringParameterizedType());

            FieldReference fr = runtime.newFieldReference(vfListTpArray.hiddenContent());
            Variable tFr = ftm.translateVariableRecursively(fr);
            assertEquals("§$ss", tFr.simpleName());
            assertEquals("Type String[][]", tFr.parameterizedType().toString());
        }
        {
            // inject container VF into array VF
            TypeInfo map = javaInspector.compiledTypesManager().type(Map.class);
            ParameterizedType mapTE = runtime.newParameterizedType(map, List.of(
                    optional.asParameterizedType().parameters().getFirst(),
                    list.asParameterizedType().parameters().getFirst()
            ));
            assertEquals("java.util.Map<T,E>", mapTE.descriptor());
            VirtualFieldComputer.VfTm vfTmMapTE = vfc.compute(mapTE, true);
            VirtualFields vfMapTE = vfTmMapTE.virtualFields();
            assertEquals("§m - §TE[] §tes", vfMapTE.toString());

            VirtualFieldTranslationMap ftm = new VirtualFieldTranslationMapImpl(vfc, runtime);
            ftm.put(optional.typeParameters().getFirst(), vfMapTE.hiddenContent().type());

            FieldReference fr = runtime.newFieldReference(vfListTpArray.hiddenContent());
            Variable tFr = ftm.translateVariableRecursively(fr);
            assertEquals("§tesss", tFr.simpleName());
            assertEquals("Type java.util.Map.§TE[][][]", tFr.parameterizedType().toString());
            assertTrue(Util.isContainerType(tFr.parameterizedType().typeInfo()));
        }
    }

    @DisplayName("translate container VF")
    @Test
    public void test3() {
        VirtualFieldComputer vfc = new VirtualFieldComputer(javaInspector);

        TypeInfo map = javaInspector.compiledTypesManager().type(Map.class);
        TypeInfo optional = javaInspector.compiledTypesManager().type(Optional.class);
        TypeInfo list = javaInspector.compiledTypesManager().type(List.class);
        ParameterizedType mapTE = runtime.newParameterizedType(map, List.of(
                optional.asParameterizedType().parameters().getFirst(),
                list.asParameterizedType().parameters().getFirst()
        ));
        assertEquals("java.util.Map<T,E>", mapTE.descriptor());
        VirtualFieldComputer.VfTm vfTmMapTE = vfc.compute(mapTE, true);
        VirtualFields vfMapTE = vfTmMapTE.virtualFields();
        assertEquals("§m - §TE[] §tes", vfMapTE.toString());

        TypeParameter map0 = map.typeParameters().getFirst();
        {
            // replace type parameter
            VirtualFieldTranslationMap ftm = new VirtualFieldTranslationMapImpl(vfc, runtime);
            ftm.put(optional.typeParameters().getFirst(), map0.asParameterizedType());

            FieldReference fr = runtime.newFieldReference(vfMapTE.hiddenContent());
            Variable tFr = ftm.translateVariableRecursively(fr);
            assertEquals("§kes", tFr.simpleName());
            assertEquals("Type java.util.Map.§KE[]", tFr.parameterizedType().toString());
        }
        {
            // inject array VF
            VirtualFieldTranslationMap ftm = new VirtualFieldTranslationMapImpl(vfc, runtime);
            ftm.put(optional.typeParameters().getFirst(), map0.asParameterizedType());
            TypeParameter map1 = map.typeParameters().getLast();
            ftm.put(list.typeParameters().getFirst(), map1.asParameterizedType().copyWithArrays(1));

            FieldReference fr = runtime.newFieldReference(vfMapTE.hiddenContent());
            Variable tFr = ftm.translateVariableRecursively(fr);
            assertEquals("§kvss", tFr.simpleName());
            assertEquals("Type java.util.Map.§KVS[]", tFr.parameterizedType().toString());
        }
        {
            // inject ordinary type as the second parameter
            VirtualFieldTranslationMap ftm = new VirtualFieldTranslationMapImpl(vfc, runtime);
            ftm.put(list.typeParameters().getFirst(), runtime.stringParameterizedType());

            FieldReference fr = runtime.newFieldReference(vfMapTE.hiddenContent());
            Variable tFr = ftm.translateVariableRecursively(fr);
            assertEquals("§t$s", tFr.simpleName());
            assertEquals("Type java.util.Map.§T$[]", tFr.parameterizedType().toString());
        }
        {
            // inject ordinary type array String[] as the second parameter
            VirtualFieldTranslationMap ftm = new VirtualFieldTranslationMapImpl(vfc, runtime);
            ftm.put(list.typeParameters().getFirst(), runtime.stringParameterizedType().copyWithArrays(1));

            FieldReference fr = runtime.newFieldReference(vfMapTE.hiddenContent());
            Variable tFr = ftm.translateVariableRecursively(fr);
            assertEquals("§t$ss", tFr.simpleName());
            assertEquals("Type java.util.Map.§T$S[]", tFr.parameterizedType().toString());
        }
        {
            TypeParameter X = runtime.newTypeParameter(0, "X", runtime.objectTypeInfo());
            X.builder().commit();
            TypeParameter Y = runtime.newTypeParameter(1, "Y", runtime.objectTypeInfo());
            Y.builder().commit();
            // inject other vf as the second parameter
            ParameterizedType mapXY = runtime.newParameterizedType(map, List.of(X.asParameterizedType(),
                    Y.asParameterizedType()));

            assertEquals("java.util.Map<X,Y>", mapXY.descriptor());
            VirtualFieldComputer.VfTm vfTmMapXY = vfc.compute(mapXY, true);
            VirtualFields vfMapXY = vfTmMapXY.virtualFields();
            assertEquals("§m - §XY[] §xys", vfMapXY.toString());

            VirtualFieldTranslationMap ftm = new VirtualFieldTranslationMapImpl(vfc, runtime);
            ftm.put(list.typeParameters().getFirst(), vfMapXY.hiddenContent().type());

            FieldReference fr = runtime.newFieldReference(vfMapTE.hiddenContent());
            Variable tFr = ftm.translateVariableRecursively(fr);
            assertEquals("§txyss", tFr.simpleName());
            assertEquals("Type java.util.Map.§TXYS[]", tFr.parameterizedType().toString());
        }
    }

    @Language("java")
    private static final String INPUT4 = """
            package a.b;
            import java.util.Set;
            import java.util.HashSet;
            import java.util.List;
            public class C<X> {
                interface I { }
                class II implements I { }
                Set<II> set = new HashSet<>();
                void add(II ii) {
                    set.add(ii);
                }
                void add2(II ii) {
                    add(ii);
                }
                void method(List<II> list) {
                   list.forEach(j -> add(j));
                }
            }
            """;

    @DisplayName("concrete set: no virtual fields, but actual ones")
    @Test
    public void test4() {
        TypeInfo C = javaInspector.parse("a.b.C", INPUT4);
        PrepAnalyzer analyzer = new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build());
        analyzer.doPrimaryType(C);

        TypeInfo set = javaInspector.compiledTypesManager().type(Set.class);
        VirtualFieldComputer vfc = new VirtualFieldComputer(javaInspector);
        VirtualFields vfSet = vfc.compute(set);
        assertEquals("§m - E[] §es", vfSet.toString());

        TypeInfo II = C.findSubType("II");
        assertEquals("/ - /", vfc.compute(C).toString());
        ParameterizedType setII = runtime.newParameterizedType(set, List.of(II.asParameterizedType()));
        VirtualFieldComputer.VfTm vfTm = vfc.compute(setII, true);
        assertEquals("§m - /", vfTm.virtualFields().toString());

        FieldReference fr = runtime.newFieldReference(vfSet.hiddenContent());
        Variable translated = vfTm.formalToConcrete().translateVariableRecursively(fr);
        // VFIDENT=position names the position: Set's E's content, whatever it is bound to
        assertEquals(CanonicalVirtuals.IDENT_POSITION ? "this.§es" : "this.§$s", translated.toString());

        FieldInfo setF = C.getFieldByName("set", true);
        VirtualFieldComputer.VfTm vfTmSetF = vfc.compute(setF.type(), true);
        assertEquals("""
                E=TP#0 in Collection [] --> a.b.C.II
                E=TP#0 in Set [] --> a.b.C.II
                T=TP#0 in Iterable [] --> a.b.C.II\
                """, vfTmSetF.formalToConcrete().toString());
        // FIXME / ?? should Set not have a virtual field?
        assertEquals("§m - /", vfTmSetF.virtualFields().toString());
    }


    @Language("java")
    private static final String INPUT4b = """
            package a.b;
            import java.util.Set;
            import java.util.HashSet;
            import java.util.List;
            public class C<X> {
                interface I { }
                class II implements I { }
                Set set = new HashSet<>();
                void add(II ii) {
                    set.add(ii);
                }
                void add2(II ii) {
                    add(ii);
                }
                void method(List list) {
                   list.forEach(j -> add((II)j));
                }
            }
            """;

    // FIXME should we use Object?
    @DisplayName("concrete set, without type parameters")
    @Test
    public void test4b() {
        TypeInfo C = javaInspector.parse("a.b.C", INPUT4b);
        PrepAnalyzer analyzer = new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build());
        analyzer.doPrimaryType(C);
        VirtualFieldComputer vfc = new VirtualFieldComputer(javaInspector);

        FieldInfo set = C.getFieldByName("set", true);
        assertEquals("Type java.util.Set", set.type().toString());
        VirtualFieldComputer.VfTm vfTm = vfc.compute(set.type(), true);
        assertEquals("§m - Set §$", vfTm.virtualFields().toString());
        assertNull(vfTm.formalToConcrete());
    }

    // CodeLaser/maddi-mod#176: hidden content translated onto a type parameter M is '§m'', never the modification
    // field's name '§m' (guava-testlib MultimapTestSuiteBuilder: 'this.multimapGenerator.§m' was both)
    @Test
    public void translatedOntoTypeParameterM() {
        VirtualFieldComputer vfc = new VirtualFieldComputer(javaInspector);
        TypeInfo optional = javaInspector.compiledTypesManager().type(Optional.class);
        TypeInfo oneM = javaInspector.parse("a.b.OneM", "package a.b; interface OneM<M> { M get(); }");
        VirtualFields vfOptional = vfc.compute(optional);
        assertEquals("/ - T §t", vfOptional.toString());

        VirtualFieldTranslationMap ftm = new VirtualFieldTranslationMapImpl(vfc, runtime);
        ftm.put(optional.typeParameters().getFirst(), oneM.typeParameters().getFirst().asParameterizedType());
        Variable tFr = ftm.translateVariableRecursively(runtime.newFieldReference(vfOptional.hiddenContent()));
        assertEquals("§m'", tFr.simpleName());
        assertEquals("Type param M", tFr.parameterizedType().toString());
    }

    /*
     The contents of two type parameters, bound to one type, become one variable: K's and V's content of a
     Map<String, String> are both 'm.§$', one name, one owner, one type, so equal (and, canonicalized, one object).
     A link into one is a link into the other. VFIDENT=position keeps them apart (the type parameter is part of the
     position); without it, this is the behaviour today.
     */
    @DisplayName("the contents of K and V, both bound to String, are one variable unless VFIDENT=position")
    @Test
    public void twoTypeParametersBoundAlike() {
        VirtualFieldComputer vfc = new VirtualFieldComputer(javaInspector);
        TypeInfo map = javaInspector.compiledTypesManager().type(Map.class);
        TypeParameter k = map.typeParameters().get(0);
        TypeParameter v = map.typeParameters().get(1);
        ParameterizedType mapStringString = runtime.newParameterizedType(map,
                List.of(runtime.stringParameterizedType(), runtime.stringParameterizedType()));
        VariableExpression m = runtime.newVariableExpression(runtime.newLocalVariable("m", mapStringString));
        FieldInfo kContent = vfc.compute(k.asParameterizedType(), false).virtualFields().hiddenContent();
        FieldInfo vContent = vfc.compute(v.asParameterizedType(), false).virtualFields().hiddenContent();
        Variable mk = runtime.newFieldReference(kContent, m, kContent.type());
        Variable mv = runtime.newFieldReference(vContent, m, vContent.type());
        assertNotEquals(mk, mv);

        VirtualFieldTranslationMap ftm = new VirtualFieldTranslationMapImpl(vfc, runtime);
        ftm.put(k, runtime.stringParameterizedType());
        ftm.put(v, runtime.stringParameterizedType());
        Variable tk = ftm.translateVariableRecursively(mk);
        Variable tv = ftm.translateVariableRecursively(mv);
        if (CanonicalVirtuals.IDENT_POSITION) {
            assertNotEquals(tk, tv);
            assertEquals("m.§k", tk.toString());
            assertEquals("m.§v", tv.toString());
        } else {
            assertEquals("m.§$", tk.toString());
            assertEquals(tk, tv, "confounded: K's and V's content are one variable");
        }
    }

    @Language("java")
    private static final String INPUT_SUBTYPES = """
            package a.b;
            import java.util.HashMap;
            public class D {
                static class SS extends HashMap<String, String> { }
                static class One<X> extends HashMap<X, String> { }
            }
            """;

    /*
     K's and V's content stay two positions on a subtype of Map that declares no type parameter, or one: the positions
     of an owner are those of its whole hierarchy. Without VFIDENT they are apart by name.
     */
    @DisplayName("the contents of K and V stay apart on a subtype of Map with fewer type parameters")
    @Test
    public void twoTypeParametersOnASubtype() {
        TypeInfo d = javaInspector.parse("a.b.D", INPUT_SUBTYPES);
        VirtualFieldComputer vfc = new VirtualFieldComputer(javaInspector);
        TypeInfo map = javaInspector.compiledTypesManager().type(Map.class);
        FieldInfo kContent = vfc.compute(map.typeParameters().get(0).asParameterizedType(), false)
                .virtualFields().hiddenContent();
        FieldInfo vContent = vfc.compute(map.typeParameters().get(1).asParameterizedType(), false)
                .virtualFields().hiddenContent();
        for (String name : List.of("SS", "One")) {
            TypeInfo owner = d.findSubType(name);
            FieldInfo k = CanonicalVirtuals.reowned(runtime, kContent, owner);
            FieldInfo v = CanonicalVirtuals.reowned(runtime, vContent, owner);
            assertNotEquals(k, v, name);
            assertNotEquals(k.variableName(), v.variableName(), name);
            assertEquals(k, CanonicalVirtuals.reowned(runtime, kContent, owner));
        }
        if (CanonicalVirtuals.IDENT_POSITION) {
            TypeInfo one = d.findSubType("One");
            // One's X is Map's K
            assertEquals("§x", CanonicalVirtuals.reowned(runtime, kContent, one).variableName());
            assertEquals("§v‹java.util.Map›", CanonicalVirtuals.reowned(runtime, vContent, one).variableName());
        }
    }

    @DisplayName("VFIDENT=position: equal components of equal containers give variables of one fully qualified name")
    @Test
    public void componentsOfEqualContainers() {
        VirtualFieldComputer vfc = new VirtualFieldComputer(javaInspector);
        TypeInfo map = javaInspector.compiledTypesManager().type(Map.class);
        TypeInfo cMap = vfc.compute(map).hiddenContent().type().typeInfo();
        TypeInfo cEntry = vfc.compute(map.findSubType("Entry")).hiddenContent().type().typeInfo();
        VariableExpression x = runtime.newVariableExpression(runtime.newLocalVariable("x",
                runtime.objectParameterizedType()));
        for (int i = 0; i < 2; i++) {
            FieldInfo f1 = cMap.fields().get(i);
            FieldInfo f2 = cEntry.fields().get(i);
            Variable v1 = runtime.newFieldReference(f1, x, f1.type());
            Variable v2 = runtime.newFieldReference(f2, x, f2.type());
            if (CanonicalVirtuals.IDENT_POSITION) {
                assertEquals(v1, v2);
                assertEquals(v1.fullyQualifiedName(), v2.fullyQualifiedName());
                assertEquals(i == 0 ? "§<$$>.§$#x" : "§<$$>.§$~2#x", v1.fullyQualifiedName());
            } else {
                assertNotEquals(v1, v2);
            }
        }
    }

    @Language("java")
    private static final String INPUT_TWO_PAIRS = """
            package a.b;
            public class E {
                interface P1<K, V> { K k(); V v(); }
                interface P2<S, T> { S s(); T t(); }
                interface Quad<A, B, C, D> extends P1<A, B>, P2<C, D> { }
                interface Same<K, V> extends P1<K, V> { }
                interface Sub<T> { T sub(); }
                interface OneSize<T, E> extends Sub<T>, P1<T, E> { }
            }
            """;

    @DisplayName("VFIDENT=position: the containers of two supertypes, of one layout, are two positions of a subtype")
    @Test
    public void twoContainersOfOneLayout() {
        org.junit.jupiter.api.Assumptions.assumeTrue(CanonicalVirtuals.IDENT_POSITION);
        TypeInfo e = javaInspector.parse("a.b.E", INPUT_TWO_PAIRS);
        VirtualFieldComputer vfc = new VirtualFieldComputer(javaInspector);
        TypeInfo quad = e.findSubType("Quad");
        FieldInfo c1 = vfc.compute(e.findSubType("P1")).hiddenContent();
        FieldInfo c2 = vfc.compute(e.findSubType("P2")).hiddenContent();
        FieldInfo q1 = CanonicalVirtuals.reowned(runtime, c1, quad);
        FieldInfo q2 = CanonicalVirtuals.reowned(runtime, c2, quad);
        assertNotEquals(q1, q2);
        assertEquals("§<ab>", q1.variableName());
        assertEquals("§<cd>", q2.variableName());
        assertEquals(q1, CanonicalVirtuals.reowned(runtime, c1, quad));

        // a subtype that hands on both type parameters: the container is its own
        TypeInfo same = e.findSubType("Same");
        FieldInfo s1 = CanonicalVirtuals.reowned(runtime, c1, same);
        assertEquals("§<$$>", s1.variableName());

        // a type parameter handed to two supertypes is one position: P1's container is OneSize's own, P1's K is T
        TypeInfo oneSize = e.findSubType("OneSize");
        assertEquals("§<$$>", CanonicalVirtuals.reowned(runtime, c1, oneSize).variableName());
        FieldInfo p1k = vfc.compute(e.findSubType("P1").typeParameters().getFirst().asParameterizedType(), false)
                .virtualFields().hiddenContent();
        FieldInfo subT = vfc.compute(e.findSubType("Sub").typeParameters().getFirst().asParameterizedType(), false)
                .virtualFields().hiddenContent();
        assertEquals(CanonicalVirtuals.reowned(runtime, subT, oneSize), CanonicalVirtuals.reowned(runtime, p1k, oneSize));
        assertEquals("§t", CanonicalVirtuals.reowned(runtime, p1k, oneSize).variableName());

        // read from a stored summary with its slots, it is the one the analysis made
        assertEquals(2, CanonicalVirtuals.slots(runtime, q2).size());
        assertTrue(CanonicalVirtuals.slots(runtime, s1).isEmpty());
        FieldInfo decoded = CanonicalVirtuals.decodedField(runtime, quad, q2.name(), q2.type(),
                CanonicalVirtuals.slots(runtime, q2),
                () -> VirtualFieldComputer.newFieldKeepName(runtime, q2.name(), q2.type(), quad));
        assertEquals(q2, decoded);
        assertNotEquals(q1, decoded);
    }
}
