package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.Link;

/**
 * The content of a variable has one type, that of the variable, whatever cast its value goes through
 * (CodeLaser/maddi-mod#251): '0:type.§$' held the ParameterizedType of the cast, and independence is judged by the
 * type at a link's end.
 */
public class TestContentTypeAfterCast extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            import java.lang.reflect.Type;
            import java.lang.reflect.ParameterizedType;
            class X {
                final Map<String, Type> table = new HashMap<>();
                Type reassigned(Type type, boolean b) {
                    Type t = type;
                    if (b) { t = ((ParameterizedType) type).getOwnerType(); table.put("a", t); }
                    t = (ParameterizedType) type;
                    table.put("b", t);
                    return t;
                }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        new LinkComputerImpl(javaInspector).doPrimaryType(X);
        MethodInfo reassigned = X.findUniqueMethod("reassigned", 2);
        MethodLinkedVariablesImpl mlv = reassigned.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                MethodLinkedVariablesImpl.class);

        List<String> types = mlv.ofParameters().getFirst().stream()
                .map(Link::from)
                .filter(v -> isContentOf(v, reassigned.parameters().getFirst()))
                .map(v -> v.parameterizedType().typeInfo().fullyQualifiedName()
                          + "/" + ((FieldReference) v).fieldInfo().type().typeInfo().fullyQualifiedName())
                .distinct().toList();
        assertEquals(List.of("java.lang.reflect.Type/java.lang.reflect.Type"), types);
    }

    private static boolean isContentOf(Variable v, Variable scope) {
        return v instanceof FieldReference fr && "§$".equals(fr.fieldInfo().name()) && scope.equals(fr.scopeVariable());
    }
}
