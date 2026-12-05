package io.codelaser.maddi.modification.link.typelink;

import static io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.METHOD_LINKS;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.link.impl.LinkComputerImpl;
import io.codelaser.maddi.modification.link.vf.VirtualFieldComputer;
import io.codelaser.maddi.modification.link.vf.VirtualFields;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.Link;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;

public class TestShallowPrefix extends CommonTest {
    @Language("java")
    private static final String INPUT1 = """
            package a.b;
            import java.util.AbstractMap;
            import java.util.Map;
            import java.util.stream.Collectors;
            import java.util.stream.Stream;
            public class C<X, Y> {
            
                public Stream<Map.Entry<X, Y>> oneInstance(X x, Y y) {
                    return Stream.of(new AbstractMap.SimpleEntry<>(x, y));
                }
            
                public static <X, Y> Stream<Map.Entry<X, Y>> oneStatic(X x, Y y) {
                    return Stream.of(new AbstractMap.SimpleEntry<>(x, y));
                }
            }
            """;


    // see also TestPrefix,1 and 2
    @Test
    public void test1() {
        TypeInfo C = javaInspector.parse("a.b.C", INPUT1);

        PrepAnalyzer analyzer = new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build());
        analyzer.doPrimaryType(C);
        LinkComputer tlc = new LinkComputerImpl(javaInspector, LinkComputer.Options.FORCE_SHALLOW);
        VirtualFieldComputer vfc = new VirtualFieldComputer(javaInspector);

        MethodInfo oneStatic = C.findUniqueMethod("oneStatic", 2);
        VirtualFields vfOneStatic = vfc.compute(oneStatic.returnType(), false).virtualFields();
        assertEquals("§m - §XY[] §xys", vfOneStatic.toString());

        MethodInfo oneInstance = C.findUniqueMethod("oneInstance", 2);
        VirtualFields vfOneInstance = vfc.compute(oneStatic.returnType(), false).virtualFields();
        assertEquals("§m - §XY[] §xys", vfOneInstance.toString());

        MethodLinkedVariables tlv1Static = oneStatic.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(oneStatic));
        assertEquals("[-, -] --> oneStatic.§t<$$>s[-1]∋0:x,oneStatic.§t<$$>s[-2]∋1:y", tlv1Static.toString());
        Link l1 = tlv1Static.ofReturnValue().stream().findFirst().orElseThrow();
        assertEquals("return oneStatic.§t<$$>s[-1]", l1.from().toString());
        assertEquals("Type param X[]", l1.from().parameterizedType().toString());

        VirtualFields vfThis = vfc.compute(C);
        // see TestVirtualFieldComputer,10
        assertEquals("§m - §XY §xy", vfThis.toString());

        MethodLinkedVariables tlv1Instance = oneInstance.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(oneInstance));
        assertEquals("""
                [0:x→this*.§<$$>.§$, 1:y→this*.§<$$>.§$~2] --> oneInstance.§t<$$>s∋this*.§<$$>,oneInstance.§m≡this*.§m\
                """, tlv1Instance.toString());
    }

    @Language("java")
    private static final String INPUT2 = """
            package a.b;
            import java.util.AbstractMap;
            import java.util.Map;
            import java.util.stream.Stream;
            public class C<X, Y> {
            
                public Map.Entry<Stream<X>, Stream<Y>> oneInstance(X x, Y y) {
                    return new AbstractMap.SimpleEntry<>(Stream.of(x), Stream.of(y));
                }
            
                public static <X, Y> Map.Entry<Stream<X>, Stream<Y>> oneStatic(X x, Y y) {
                    return new AbstractMap.SimpleEntry<>(Stream.of(x), Stream.of(y));
                }
            }
            """;

    // see also TestPrefix,3, which analyses the statements
    @Test
    public void test2() {
        TypeInfo C = javaInspector.parse("a.b.C", INPUT2);

        PrepAnalyzer analyzer = new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build());
        analyzer.doPrimaryType(C);
        LinkComputer tlc = new LinkComputerImpl(javaInspector, LinkComputer.Options.FORCE_SHALLOW);

        MethodInfo oneInstance = C.findUniqueMethod("oneInstance", 2);
        MethodInfo oneStatic = C.findUniqueMethod("oneStatic", 2);

        VirtualFieldComputer vfc = new VirtualFieldComputer(javaInspector);
        assertEquals("§m - §XSYS §xsys",
                vfc.compute(oneStatic.returnType(), false).virtualFields().toString());
        assertEquals("§m - §XSYS §xsys",
                vfc.compute(oneInstance.returnType(), false).virtualFields().toString());

        MethodLinkedVariables mlv1Static = oneStatic.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(oneStatic));
        assertEquals("[-, -] --> oneStatic.§<$S$S>.§$s∋0:x,oneStatic.§<$S$S>.§$~2s∋1:y", mlv1Static.toString());

        VirtualFields vfThis = vfc.compute(C);
        // see TestVirtualFieldComputer,10
        assertEquals("§m - §XY §xy", vfThis.toString());

        MethodLinkedVariables tlv1Instance = oneInstance.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(oneInstance));
        assertEquals("""
                [0:x→this*.§<$$>.§$, 1:y→this*.§<$$>.§$~2] --> oneInstance.§<$S$S>.§$s∋this*.§<$$>.§$,oneInstance.§<$S$S>.§$~2s∋this*.§<$$>.§$~2,oneInstance.§m≡this*.§m\
                """, tlv1Instance.toString());
    }

    @Language("java")
    private static final String INPUT3 = """
            package a.b;
            import java.util.AbstractMap;
            import java.util.Map;
            import java.util.Optional;
            public class C<X, Y> {
            
                public Optional<Map.Entry<X, Y>> oneInstance(X x, Y y) {
                    return Optional.of(new AbstractMap.SimpleEntry<>(x, y));
                }
            
                public static <X, Y> Optional<Map.Entry<X, Y>> oneStatic(X x, Y y) {
                    return Optional.of(new AbstractMap.SimpleEntry<>(x, y));
                }
            }
            """;

    @Test
    public void test3() {
        TypeInfo C = javaInspector.parse("a.b.C", INPUT3);

        PrepAnalyzer analyzer = new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build());
        analyzer.doPrimaryType(C);
        LinkComputer tlc = new LinkComputerImpl(javaInspector, LinkComputer.Options.FORCE_SHALLOW);
        VirtualFieldComputer vfc = new VirtualFieldComputer(javaInspector);

        MethodInfo oneStatic = C.findUniqueMethod("oneStatic", 2);
        VirtualFields vfOneStatic = vfc.compute(oneStatic.returnType(), false).virtualFields();
        assertEquals("§m - §XY §xy", vfOneStatic.toString());

        MethodInfo oneInstance = C.findUniqueMethod("oneInstance", 2);
        VirtualFields vfOneInstance = vfc.compute(oneStatic.returnType(), false).virtualFields();
        assertEquals("§m - §XY §xy", vfOneInstance.toString());

        MethodLinkedVariables tlv1Instance = oneInstance.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(oneInstance));
        assertEquals("""
                [0:x→this*.§<$$>.§$, 1:y→this*.§<$$>.§$~2] --> oneInstance.§t<$$>←this*.§<$$>,oneInstance.§m≡this*.§m\
                """, tlv1Instance.toString());

        MethodLinkedVariables tlv1Static = oneStatic.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(oneStatic));
        assertEquals("[-, -] --> oneStatic.§t<$$>.§$←0:x,oneStatic.§t<$$>.§$~2←1:y", tlv1Static.toString());
    }


}
