package io.codelaser.maddi.modification.link.impl.basics;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.InfoOrder;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.impl.LinkNatureImpl;
import io.codelaser.maddi.modification.prepwork.variable.LinkNature;

/**
 * CodeLaser/maddi-mod#308: the pass set of '☷' tells two methods of one fully qualified name apart, as their equality does.
 */
public class TestPassSetIdentity extends CommonTest {

    private MethodInfo method(TypeInfo typeInfo, Object identity, boolean returnsInt) {
        MethodInfo mi = runtime.newMethod(typeInfo, "guard", runtime.methodTypeMethod());
        mi.builder().setReturnType(returnsInt ? runtime.intParameterizedType() : runtime.voidParameterizedType())
                .setMethodBody(runtime.emptyBlock()).setAccess(runtime.accessPublic()).commitParameters().commit();
        if (identity != null) mi.setIdentity(identity);
        return mi;
    }

    private static void apart(MethodInfo m1, MethodInfo m2) {
        assertEquals(m1.fullyQualifiedName(), m2.fullyQualifiedName());
        assertNotEquals(m1, m2);
        LinkNature n1 = LinkNatureImpl.makeIdenticalTo(Set.of(m1));
        LinkNature n2 = LinkNatureImpl.makeIdenticalTo(Set.of(m2));
        LinkNature both = LinkNatureImpl.makeIdenticalTo(Set.of(m1, m2));
        assertEquals(2, both.pass().size());
        assertNotEquals(n1, n2);
        assertNotEquals(n1, both);
        assertFalse(n1.pass().contains(m2));
        assertTrue(both.pass().containsAll(List.of(m1, m2)));
        assertEquals(both, LinkNatureImpl.makeIdenticalTo(List.of(m2, m1)));
    }

    @DisplayName("two identities, or two return types")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", "package a.b; class X { }");
        apart(method(X, "List<A>", false), method(X, "List<B>", false));
        apart(method(X, null, false), method(X, null, true));
    }

    @DisplayName("one method in two places of its type, as after an edit, is one method")
    @Test
    public void otherPlace() {
        TypeInfo X = javaInspector.parse("a.b.X", "package a.b; class X { void other() { } void guard() { } }");
        MethodInfo guard = X.findUniqueMethod("guard", 0);
        guard.setIdentity("guard");
        MethodInfo again = method(X, "guard", false); // not among the methods of the type
        assertEquals(guard, again);
        assertNotEquals(0, InfoOrder.INSTANCE.compare(guard, again));
        LinkNature nature = LinkNatureImpl.makeIdenticalTo(Set.of(guard));
        assertEquals(nature, LinkNatureImpl.makeIdenticalTo(Set.of(again)));
        assertTrue(nature.pass().contains(again));
    }
}
