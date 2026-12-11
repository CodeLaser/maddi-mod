package io.codelaser.maddi.modification.analyzer.modification;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.element.CompilationUnit;
import io.codelaser.maddi.cst.api.element.Source;
import io.codelaser.maddi.cst.api.expression.Expression;
import io.codelaser.maddi.cst.api.expression.VariableExpression;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.statement.Block;
import io.codelaser.maddi.cst.api.statement.Statement;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.LocalVariable;
import io.codelaser.maddi.inspection.resource.SourceSetImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;

/**
 * Passing by reference (maddi#239, ByReference), which a C# front end builds and Java cannot write: the CST is built
 * by hand. An argument at a {@code ref} or {@code out} parameter may be assigned by the callee, and {@code x = v} to a
 * {@code ref} local writes the location the local aliases. Before, both read as reads: a method that wrote a field or
 * an array element through them was non-modifying (markdig's TransformedStringCache.EntryGroup.TryAdd, through
 * {@code Interlocked.CompareExchange(ref _entries, ..)} and {@code Volatile.Write(ref entry.Transformed, ..)}).
 * <pre>
 * class X {
 *     object cache;
 *     static void Write(ref object location, object value) { location = value; }
 *     static void Keep(object location, object value) { location = value; }
 *     void Store(object v) { Write(ref cache, v); }               // modifying
 *     static void Put(object[] arr, object v) { Write(ref arr[0], v); }     // arr modified
 *     static void PutValue(object[] arr, object v) { Keep(arr[0], v); }     // arr unmodified
 *     static void Peek(ref object location, object value) { value = location; }
 *     static void Look(object[] arr, object v) { Peek(ref arr[0], v); }     // arr unmodified: a ref only read
 *     static void Forward(ref object location, object value) { Write(ref location, value); }
 *     static void PutForward(object[] arr, object v) { Forward(ref arr[0], v); }   // arr modified
 *     static void Bump(int[] a) { ref int x = ref a[0]; x = 5; }            // a modified
 *     static void Rebind(int[] a, int[] b) { ref int x = ref a[0]; x = ref b[0]; }   // neither
 * }
 * </pre>
 */
public class TestByReference extends CommonTest {

    private Runtime r;
    private TypeInfo x;

    @Test
    public void test() {
        r = javaInspector.runtime();
        CompilationUnit cu = r.newCompilationUnitBuilder().setPackageName("com.example")
                .setSourceSet(new SourceSetImpl.Builder().setName("byref").setUri(URI.create("file:/")).build())
                .setURI(URI.create("file:/com/example/X.cs")).build();
        x = r.newTypeInfo(cu, "X");
        x.builder().setTypeNature(r.typeNatureClass()).setParentClass(r.objectParameterizedType())
                .setAccess(r.accessPublic()).addTypeModifier(r.typeModifierPublic());
        ParameterizedType object = r.objectParameterizedType();
        ParameterizedType objectArray = object.copyWithArrays(1);
        ParameterizedType intArray = r.intParameterizedType().copyWithArrays(1);

        FieldInfo cache = r.newFieldInfo("cache", false, object, x);
        cache.builder().addFieldModifier(r.fieldModifierPrivate()).setAccess(r.accessPrivate())
                .setInitializer(r.newEmptyExpression()).commit();
        x.builder().addField(cache);

        MethodInfo write = writer("Write", ParameterInfo.Passing.REF);
        MethodInfo keep = writer("Keep", ParameterInfo.Passing.VALUE);

        // void Store(object v) { Write(ref cache, v); }
        MethodInfo store = r.newMethod(x, "Store", r.methodTypeMethod());
        ParameterInfo storeV = store.builder().addParameter("v", object);
        storeV.builder().commit();
        finish(store, false, block(statement(call(write, r.newVariableExpression(r.newFieldReference(cache)),
                r.newVariableExpression(storeV)), "0")));

        // static void Put(object[] arr, object v) { Write(ref arr[0], v); }, and Keep(arr[0], v) for PutValue
        MethodInfo put = arrayPut("Put", write, objectArray, object);
        MethodInfo putValue = arrayPut("PutValue", keep, objectArray, object);

        // static void Peek(ref object location, object value) { value = location; }: a ref only read
        MethodInfo peek = byRef("Peek", (location, value) -> statement(r.newAssignmentBuilder()
                .setTarget(r.newVariableExpression(value)).setValue(r.newVariableExpression(location)).build(), "0"));
        MethodInfo look = arrayPut("Look", peek, objectArray, object);
        // static void Forward(ref object location, object value) { Write(ref location, value); }: passed on
        MethodInfo forward = byRef("Forward", (location, value) -> statement(call(write,
                r.newVariableExpression(location), r.newVariableExpression(value)), "0"));
        MethodInfo putForward = arrayPut("PutForward", forward, objectArray, object);

        // static void Bump(int[] a) { ref int x = ref a[0]; x = 5; }
        MethodInfo bump = r.newMethod(x, "Bump", r.methodTypeStaticMethod());
        ParameterInfo bumpA = bump.builder().addParameter("a", intArray);
        bumpA.builder().commit();
        LocalVariable bx = r.newLocalVariable("x", r.intParameterizedType(), element(bumpA, 0))
                .withPassing(ParameterInfo.Passing.REF);
        finish(bump, true, block(
                r.newLocalVariableCreationBuilder().setSource(source("0")).setLocalVariable(bx).build(),
                statement(r.newAssignmentBuilder().setTarget(r.newVariableExpression(bx)).setValue(r.newInt(5)).build(),
                        "1")));

        // static void Rebind(int[] a, int[] b) { ref int x = ref a[0]; x = ref b[0]; }
        MethodInfo rebind = r.newMethod(x, "Rebind", r.methodTypeStaticMethod());
        ParameterInfo rebindA = rebind.builder().addParameter("a", intArray);
        rebindA.builder().commit();
        ParameterInfo rebindB = rebind.builder().addParameter("b", intArray);
        rebindB.builder().commit();
        LocalVariable rx = r.newLocalVariable("x", r.intParameterizedType(), element(rebindA, 0))
                .withPassing(ParameterInfo.Passing.REF);
        finish(rebind, true, block(
                r.newLocalVariableCreationBuilder().setSource(source("0")).setLocalVariable(rx).build(),
                statement(r.newAssignmentBuilder().setTarget(r.newVariableExpression(rx)).setValue(element(rebindB, 0))
                        .setRefReassignment(true).build(), "1")));

        // maddi#248, form 2: static void Redirect(object[] arr, object[] other)
        //   { object[] y = other; ref object[] x = ref y; x = arr; y[0] = null; }
        MethodInfo redirect = r.newMethod(x, "Redirect", r.methodTypeStaticMethod());
        ParameterInfo redirectArr = redirect.builder().addParameter("arr", objectArray);
        redirectArr.builder().commit();
        ParameterInfo redirectOther = redirect.builder().addParameter("other", objectArray);
        redirectOther.builder().commit();
        LocalVariable ry = r.newLocalVariable("y", objectArray, r.newVariableExpression(redirectOther));
        LocalVariable rrx = r.newLocalVariable("x", objectArray, r.newVariableExpression(ry))
                .withPassing(ParameterInfo.Passing.REF);
        finish(redirect, true, block(
                r.newLocalVariableCreationBuilder().setSource(source("0")).setLocalVariable(ry).build(),
                r.newLocalVariableCreationBuilder().setSource(source("1")).setLocalVariable(rrx).build(),
                statement(r.newAssignmentBuilder().setTarget(r.newVariableExpression(rrx))
                        .setValue(r.newVariableExpression(redirectArr)).build(), "2"),
                statement(r.newAssignmentBuilder().setTarget((VariableExpression) r.newVariableExpression(
                                r.newDependentVariable(r.newVariableExpression(ry), r.newInt(0))))
                        .setValue(r.nullConstant()).build(), "3")));

        x.builder().commit();
        cu.setTypes(List.of(x));

        List<Info> ao = prepWork(x);
        analyzer.go(ao);

        assertTrue(store.isModifying(), "Store: Write(ref cache, v) may assign the field");
        assertFalse(put.parameters().getFirst().isUnmodified(), "Put: Write(ref arr[0], v) may assign the element");
        assertTrue(putValue.parameters().getFirst().isUnmodified(), "PutValue: arr[0] passed by value");
        assertTrue(look.parameters().getFirst().isUnmodified(), "Look: Peek only reads its ref parameter");
        assertFalse(putForward.parameters().getFirst().isUnmodified(), "PutForward: Forward passes it on to Write");
        assertFalse(bump.parameters().getFirst().isUnmodified(), "Bump: x = 5 writes a[0]");
        assertTrue(rebind.parameters().getFirst().isUnmodified(), "Rebind: x = ref b[0] writes nothing");
        assertTrue(rebind.parameters().get(1).isUnmodified(), "Rebind: x = ref b[0] writes nothing");
        assertFalse(redirect.parameters().getFirst().isUnmodified(),
                "Redirect: x = arr writes y, the local x aliases, and y[0] = null then writes arr (maddi#248)");
    }

    // static void <name>(<passing> object location, object value) { location = value; }
    private MethodInfo writer(String name, ParameterInfo.Passing passing) {
        MethodInfo m = r.newMethod(x, name, r.methodTypeStaticMethod());
        ParameterInfo location = m.builder().addParameter("location", r.objectParameterizedType());
        location.builder().setPassing(passing).commit();
        ParameterInfo value = m.builder().addParameter("value", r.objectParameterizedType());
        value.builder().commit();
        finish(m, true, block(statement(r.newAssignmentBuilder().setTarget(r.newVariableExpression(location))
                .setValue(r.newVariableExpression(value)).build(), "0")));
        return m;
    }

    // static void <name>(ref object location, object value) { <body> }
    private MethodInfo byRef(String name, java.util.function.BiFunction<ParameterInfo, ParameterInfo, Statement> body) {
        MethodInfo m = r.newMethod(x, name, r.methodTypeStaticMethod());
        ParameterInfo location = m.builder().addParameter("location", r.objectParameterizedType());
        location.builder().setPassing(ParameterInfo.Passing.REF).commit();
        ParameterInfo value = m.builder().addParameter("value", r.objectParameterizedType());
        value.builder().commit();
        finish(m, true, block(body.apply(location, value)));
        return m;
    }

    private MethodInfo arrayPut(String name, MethodInfo callee, ParameterizedType arrayType, ParameterizedType object) {
        MethodInfo m = r.newMethod(x, name, r.methodTypeStaticMethod());
        ParameterInfo arr = m.builder().addParameter("arr", arrayType);
        arr.builder().commit();
        ParameterInfo v = m.builder().addParameter("v", object);
        v.builder().commit();
        finish(m, true, block(statement(call(callee, (VariableExpression) element(arr, 0), r.newVariableExpression(v)),
                "0")));
        return m;
    }

    private void finish(MethodInfo m, boolean isStatic, Block body) {
        var b = m.builder().setReturnType(r.voidParameterizedType()).setAccess(r.accessPublic())
                .addMethodModifier(r.methodModifierPublic());
        if (isStatic) b.addMethodModifier(r.methodModifierStatic());
        b.setMethodBody(body).commitParameters().commit();
        x.builder().addMethod(m);
    }

    private Expression call(MethodInfo m, VariableExpression first, Expression second) {
        return r.newMethodCallBuilder()
                .setObject(r.newTypeExpression(x.asSimpleParameterizedType(), r.diamondNo())) // static callees only
                .setObjectIsImplicit(true).setMethodInfo(m)
                .setParameterExpressions(List.of(first, second))
                .setConcreteReturnType(m.returnType()).build();
    }

    private Expression element(ParameterInfo array, int index) {
        return r.newVariableExpression(r.newDependentVariable(r.newVariableExpression(array), r.newInt(index)));
    }

    private Block block(Statement... statements) {
        var b = r.newBlockBuilder();
        for (Statement s : statements) b.addStatement(s);
        return b.build();
    }

    private Source source(String index) {
        return r.newParserSource(index, 0, 0, 0, 0);
    }

    private Statement statement(Expression e, String index) {
        return r.newExpressionAsStatementBuilder().setSource(source(index)).setExpression(e).build();
    }
}
