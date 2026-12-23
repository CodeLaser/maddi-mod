package io.codelaser.maddi.modification.analyzer.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl.BoolImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;

/**
 * CodeLaser/maddi-mod#308: the early cutoff compares an element with its own counterpart of before the edit, also when
 * another method has the same fully qualified name (MethodInfo#identity; in Kotlin, another return type). By name, the
 * first constructor was compared with what the second one was, and its change went unnoticed.
 */
public class TestElementSummaryOfOneName extends CommonTest {

    private TypeInfo guard(TypeInfo X, boolean firstUnmodified, boolean secondUnmodified) {
        TypeInfo guard = runtime.newTypeInfo(X.compilationUnit(), "Guard");
        guard.builder().setTypeNature(runtime.typeNatureClass()).setParentClass(runtime.objectParameterizedType())
                .setAccess(runtime.accessPublic());
        for (boolean unmodified : new boolean[]{firstUnmodified, secondUnmodified}) {
            MethodInfo constructor = runtime.newConstructor(guard);
            constructor.setIdentity("constructor " + guard.builder().constructors().size());
            constructor.builder().addParameter("p", runtime.intParameterizedType());
            constructor.builder().setReturnType(runtime.parameterizedTypeReturnTypeOfConstructor())
                    .setMethodBody(runtime.emptyBlock()).setAccess(runtime.accessPublic()).commitParameters().commit();
            constructor.parameters().getFirst().analysis().set(PropertyImpl.UNMODIFIED_PARAMETER,
                    BoolImpl.from(unmodified));
            guard.builder().addConstructor(constructor);
        }
        guard.builder().commit();
        return guard;
    }

    @DisplayName("a change in the first of two constructors of one name is seen")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", "package a.b; class X { }");
        TypeInfo before = guard(X, true, false);
        Map<Info, String> prior = ElementSummary.ofTypes(Set.of(before));
        List<MethodInfo> after = guard(X, false, false).constructors();

        assertEquals(after.get(0).fullyQualifiedName(), after.get(1).fullyQualifiedName());
        assertNotEquals(prior.get(after.get(0)), ElementSummary.of(after.get(0)), "changed");
        assertEquals(prior.get(after.get(1)), ElementSummary.of(after.get(1)), "unchanged");
    }
}
