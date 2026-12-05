package io.codelaser.maddi.modification.link.typelink;

import static io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.METHOD_LINKS;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Optional;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.link.impl.LinkComputerImpl;
import io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl;
import io.codelaser.maddi.modification.link.vf.VirtualFieldComputer;
import io.codelaser.maddi.modification.link.vf.VirtualFields;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.Links;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;
import io.codelaser.maddi.modification.prepwork.variable.VariableData;
import io.codelaser.maddi.modification.prepwork.variable.VariableInfo;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;

public class TestFunction extends CommonTest {
    @Language("java")
    private static final String INPUT1 = """
            package a.b;
            import java.util.List;
            import java.util.Optional;
            public class C<X> {
                public X method(Optional<List<X>> optional) {
                    Optional<X> optX = optional.map(List::getFirst);
                    return optX.orElseThrow();
                }
            }
            """;

    @Test
    public void test1() {
        TypeInfo C = javaInspector.parse("a.b.C", INPUT1);

        PrepAnalyzer analyzer = new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build());
        analyzer.doPrimaryType(C);
        LinkComputer tlc = new LinkComputerImpl(javaInspector);
        tlc.doPrimaryType(C);

        MethodInfo method = C.findUniqueMethod("method", 1);
        TypeInfo optional = javaInspector.compiledTypesManager().typeIfLoaded(Optional.class);
        MethodInfo map = optional.findUniqueMethod("map", 1);
        MethodLinkedVariables tlvMap = map.analysis().getOrNull(METHOD_LINKS,
                MethodLinkedVariablesImpl.class);
        assertEquals("[-] --> map.§t⊆Λ0:mapper", tlvMap.toString());

        VariableData vd0 = VariableDataImpl.of(method.methodBody().statements().getFirst());
        VariableInfo viX0 = vd0.variableInfo("optX");
        Links tlvX = viX0.linkedVariablesOrEmpty();
        assertEquals("optX.§t∈0:optional.§ts", tlvX.toString());

        assertEquals("[-] --> method∈0:optional.§ts",
                method.analysis().getOrNull(METHOD_LINKS, MethodLinkedVariablesImpl.class).toString());
    }

    @Language("java")
    private static final String INPUT2 = """
            package a.b;
            import java.util.List;
            import java.util.Map;
            import java.util.Optional;
            public class C<X, Y> {
                public Map.Entry<X, Y> method(Optional<List<Map.Entry<X, Y>>> optional) {
                    Optional<Map.Entry<X, Y>> optXY = optional.map(List::getFirst);
                    return optXY.orElseThrow();
                }
            }
            """;

    @Test
    public void test2() {
        TypeInfo C = javaInspector.parse("a.b.C", INPUT2);

        PrepAnalyzer analyzer = new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build());
        analyzer.doPrimaryType(C);
        LinkComputer tlc = new LinkComputerImpl(javaInspector);
        MethodInfo method = C.findUniqueMethod("method", 1);
        tlc.doPrimaryType(C);

        VirtualFieldComputer vfc = new VirtualFieldComputer(javaInspector);
        ParameterInfo optional = method.parameters().getFirst();
        VirtualFields vfOptional = vfc.compute(optional.parameterizedType(), true).virtualFields();
        assertEquals("§m - §XY[] §xys", vfOptional.toString());

        // IMPORTANT: just as in TestSupplier,2, the Map.Entry<X,Y> is seen as a single type
        VariableData vd0 = VariableDataImpl.of(method.methodBody().statements().getFirst());
        VariableInfo viX0 = vd0.variableInfo("optXY");
        Links tlvX = viX0.linkedVariablesOrEmpty();
        assertEquals("optXY.§t<$$>∈0:optional.§t<$$>s", tlvX.toString());

        assertEquals("[-] --> method∈0:optional.§t<$$>s",
                method.analysis().getOrNull(METHOD_LINKS, MethodLinkedVariablesImpl.class).toString());
    }
}
