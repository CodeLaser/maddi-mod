package io.codelaser.maddi.modification.link.typelink;

import static io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.METHOD_LINKS;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.link.impl.LinkComputerImpl;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;

/*
CodeLaser/maddi-mod#273: one functional value whose parameter links to nothing, passed to an external (here: JDK)
method inside two arguments of an enclosing call to that method. Each inner call leaves an entry for the lambda's
parameter in its extra, with empty links and no primary; the enclosing call merged the two, and LinksImpl.merge
failed on the null primary.
 */
public class TestLambdaInTwoArguments extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.List;
            import java.util.function.Consumer;
            public class X {
                static Object form() {
                    Consumer<String> onInput = event -> { };
                    return List.of(List.of(List.of(onInput)), List.of(List.of(onInput)));
                }
                static Object formUsingParameter(List<String> sink) {
                    Consumer<String> onInput = event -> sink.add(event);
                    return List.of(List.of(List.of(onInput)), List.of(List.of(onInput)));
                }
            }
            """;

    @DisplayName("lambda with an unlinked parameter, in two arguments of one external call")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        LinkComputer tlc = new LinkComputerImpl(javaInspector);

        MethodInfo form = X.findUniqueMethod("form", 0);
        MethodLinkedVariables mlv = form.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(form));
        assertEquals("[] --> - MOD[]", mlv + " MOD[" + mlv.sortedModifiedString() + "]");

        MethodInfo form2 = X.findUniqueMethod("formUsingParameter", 1);
        MethodLinkedVariables mlv2 = form2.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(form2));
        assertEquals("[-] --> - MOD[a.b.X.formUsingParameter(java.util.List):0:sink]", mlv2 + " MOD[" + mlv2.sortedModifiedString() + "]");
    }
}
