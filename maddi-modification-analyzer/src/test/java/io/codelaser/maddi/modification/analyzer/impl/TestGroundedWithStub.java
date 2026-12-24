package io.codelaser.maddi.modification.analyzer.impl;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;

/**
 * A class that is missing from the class path becomes a stub without a source set. The search for a mark reaches it
 * through a field, and its negative memo asked the stub for its source set: on trino, whose configuration misses some
 * libraries, the analysis of 510 types ended in a NullPointerException.
 */
public class TestGroundedWithStub extends CommonTest {

    @DisplayName("a field of a stub's type does not break the search for a mark")
    @Test
    public void test() {
        TypeInfo stub = type(runtime.newTypeInfo(runtime.newCompilationUnitBuilder().setPackageName("x").build(), "Stub"));
        assertNull(stub.compilationUnit().sourceSet());
        stub.builder().commit();
        TypeInfo parsed = javaInspector.parse("a.b.X", "package a.b; class X { }");
        TypeInfo holder = type(runtime.newTypeInfo(parsed.compilationUnit(), "Holder"));
        FieldInfo field = runtime.newFieldInfo("stub", false, runtime.newParameterizedType(stub, 0), holder);
        field.builder().setInitializer(runtime.newEmptyExpression()).setAccess(runtime.accessPrivate()).commit();
        holder.builder().addField(field).commit();

        EventualCluster cluster = new EventualCluster();
        assertFalse(cluster.isGroundedInMark(holder));
        assertFalse(cluster.isGroundedInMark(holder), "from the memo");
    }

    private TypeInfo type(TypeInfo typeInfo) {
        typeInfo.builder().setTypeNature(runtime.typeNatureClass()).setParentClass(runtime.objectParameterizedType())
                .setAccess(runtime.accessPublic());
        return typeInfo;
    }
}
