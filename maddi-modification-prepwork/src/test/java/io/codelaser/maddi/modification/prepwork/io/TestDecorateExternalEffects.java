package io.codelaser.maddi.modification.prepwork.io;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Set;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.expression.AnnotationExpression;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.prepwork.CommonTest;

/**
 * {@code DecoratorImpl} must print a computed or contracted {@code EXTERNAL_EFFECTS_METHOD} as
 * {@code @ExternalEffects}, with its kinds: without it {@code File.delete()} and its callers read as
 * {@code @NotModified} only, in the IDEs and in written hints.
 */
public class TestDecorateExternalEffects extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            public class X {
                public X() { }
                public void one() { }
                public void two() { }
                public void none() { }
                public void undecided() { }
            }
            """;

    private AnnotationExpression effects(MethodInfo mi) {
        DecoratorImpl d = new DecoratorImpl(runtime, javaInspector.mainSources());
        return d.annotations(mi).stream().filter(a -> "ExternalEffects".equals(a.typeInfo().simpleName()))
                .findFirst().orElse(null);
    }

    private static void set(MethodInfo mi, String... kinds) {
        mi.analysis().set(PropertyImpl.EXTERNAL_EFFECTS_METHOD, new ValueImpl.SetOfStringsImpl(Set.of(kinds)));
    }

    @DisplayName("the kinds are printed, sorted, and can be read back; no effects, no annotation")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        MethodInfo constructor = X.findConstructor(0);
        MethodInfo one = X.findUniqueMethod("one", 0);
        MethodInfo two = X.findUniqueMethod("two", 0);
        MethodInfo none = X.findUniqueMethod("none", 0);
        set(constructor, "network");
        set(one, "fileSystem");
        set(two, "process", "fileSystem");
        set(none);

        assertEquals("@ExternalEffects(\"network\")", print(effects(constructor)));
        assertEquals("@ExternalEffects(\"fileSystem\")", print(effects(one)));
        assertEquals("@ExternalEffects({\"fileSystem\",\"process\"})", print(effects(two)));
        assertArrayEquals(new String[]{"fileSystem"}, effects(one).extractStringArray("value"));
        assertArrayEquals(new String[]{"fileSystem", "process"}, effects(two).extractStringArray("value"));
        assertNull(effects(none));
        assertNull(effects(X.findUniqueMethod("undecided", 0)));
    }

    private String print(AnnotationExpression ae) {
        assertNotNull(ae);
        return ae.print(runtime.qualificationSimpleNames()).toString();
    }
}
