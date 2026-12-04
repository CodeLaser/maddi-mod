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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.expression.VariableExpression;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.statement.ReturnStatement;
import io.codelaser.maddi.cst.api.variable.DependentVariable;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.Variable;

/**
 * An element of an array that is no variable, {@code p.tokens()[0]}: its DependentVariable has no array variable.
 * The walkers of Util that go down a chain of scopes and arrays end there, as they end at a field of a call result,
 * {@code p.holder().x}. Util.primary returned null for it (the link engine then threw, TestPrimaryOfElementOfCallResult
 * in maddi-modification-link); oneBelowThis, firstRealVariable and isPartOfComparator recursed into the same null.
 */
public class TestElementOfCallResult extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            class X {
              static class Token { java.util.List<Long> ids; }
              static class Holder { Token x; }
              interface Path { Token[] tokens(); Holder holder(); }
              static Token element(Path p) { return p.tokens()[0]; }
              static java.util.List<Long> fieldOfElement(Path p) { return p.tokens()[0].ids; }
              static Token fieldOfCall(Path p) { return p.holder().x; }
              static Token elementOfLocal(Token[] local) { return local[0]; }
            }
            """;

    private Variable returned(TypeInfo x, String method) {
        ReturnStatement rs = (ReturnStatement) x.findUniqueMethod(method, 1).methodBody().statements().getFirst();
        return ((VariableExpression) rs.expression()).variable();
    }

    @Test
    public void test() {
        TypeInfo x = javaInspector.parse(ABX, INPUT);
        DependentVariable element = assertInstanceOf(DependentVariable.class, returned(x, "element"));
        assertNull(element.arrayVariable(), "the premise: no variable for the array 'p.tokens()'");
        FieldReference fieldOfElement = assertInstanceOf(FieldReference.class, returned(x, "fieldOfElement"));
        DependentVariable scope = assertInstanceOf(DependentVariable.class, fieldOfElement.scopeVariable());
        assertNull(scope.arrayVariable());
        FieldReference fieldOfCall = assertInstanceOf(FieldReference.class, returned(x, "fieldOfCall"));
        assertNull(fieldOfCall.scopeVariable(), "the precedent: no variable for the scope 'p.holder()'");
        DependentVariable elementOfLocal = assertInstanceOf(DependentVariable.class, returned(x, "elementOfLocal"));

        // the element is the end of its chain, as the field of a call result is
        assertSame(fieldOfCall, Util.primary(fieldOfCall));
        assertSame(element, Util.primary(element));
        assertTrue(Util.isPrimary(element));
        assertSame(scope, Util.primary(fieldOfElement));
        assertFalse(Util.isPrimary(fieldOfElement));
        assertSame(element, Util.oneBelowThis(element));
        assertSame(element, Util.firstRealVariable(element));
        assertEquals(List.of(scope, fieldOfElement), Util.variableAndScopes(fieldOfElement).toList());
        assertEquals(Set.of(scope), Util.scopeVariables(fieldOfElement));
        assertTrue(Util.isPartOf(scope, fieldOfElement));
        // another method's 'p.tokens()[0]': another call, another element
        assertFalse(Util.isPartOf(element, fieldOfElement));
        assertFalse(Util.isPartOf(fieldOfCall, fieldOfElement));
        assertFalse(Util.virtual(element));

        // a comparator: no exception, antisymmetric, against an element of a local array and against itself
        assertEquals(0, Util.isPartOfComparator(element, element));
        int c = Util.isPartOfComparator(element, elementOfLocal);
        assertTrue(c != 0);
        assertEquals(-Integer.signum(c), Integer.signum(Util.isPartOfComparator(elementOfLocal, element)));
    }
}
