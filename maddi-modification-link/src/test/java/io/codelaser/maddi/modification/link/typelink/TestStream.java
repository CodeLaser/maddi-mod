package io.codelaser.maddi.modification.link.typelink;

import static io.codelaser.maddi.modification.link.impl.LinkComputerImpl.VARIABLES_LINKED_TO_OBJECT;
import static io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.METHOD_LINKS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.util.AbstractMap;
import java.util.stream.Stream;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.statement.LocalVariableCreation;
import io.codelaser.maddi.cst.api.statement.Statement;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.link.impl.linkgraph.IdBackedGraph;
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

public class TestStream extends CommonTest {
    @Language("java")
    private static final String INPUT_IDENTITY = """
            package a.b;
            import java.util.List;
            import java.util.stream.Stream;
            public class C {
                public <Y> Y identity(Y y)  { return y; }
                public <X> List<X> method(List<X> list) {
                    return list.stream().map(this::identity).toList();
                }
                public <X> List<X> method1(List<X> list) {
                    Stream<X> stream1 = list.stream();
                    Stream<X> stream2 = stream1.map(this::identity);
                    List<X> result = stream2.toList();
                    return result;
                }
                public <X> List<X> method2(List<X> list) {
                    Stream<X> xStream = list.stream().map(this::identity);
                    return xStream.toList();
                }
                public <X> List<X> method3(List<X> list) {
                    List<X> res = list.stream().map(this::identity).toList();
                    return res;
                }
            }
            """;

    @DisplayName("identity function")
    @Test
    public void testIdentity() {
        TypeInfo C = javaInspector.parse("a.b.C", INPUT_IDENTITY);

        PrepAnalyzer analyzer = new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build());
        analyzer.doPrimaryType(C);
        LinkComputer tlc = new LinkComputerImpl(javaInspector);

        MethodInfo method1 = C.findUniqueMethod("method1", 1);
        MethodLinkedVariables mlv1 = method1.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(method1));

        VariableData vd0 = VariableDataImpl.of(method1.methodBody().statements().getFirst());
        VariableInfo viStream10 = vd0.variableInfo("stream1");
        Links lvStream10 = viStream10.linkedVariablesOrEmpty();
        assertEquals("stream1.§ts⊆0:list.§es", lvStream10.toString());

        VariableData vd1 = VariableDataImpl.of(method1.methodBody().statements().get(1));
        VariableInfo viStream21 = vd1.variableInfo("stream2");
        Links lvStream21 = viStream21.linkedVariablesOrEmpty();
        assertEquals("stream2.§ts⊆0:list.§es,stream2.§ts←stream1.§ts", lvStream21.toString());

        VariableData vd2 = VariableDataImpl.of(method1.methodBody().statements().get(2));
        VariableInfo viResult = vd2.variableInfo("result");
        Links lvResult = viResult.linkedVariablesOrEmpty();
        assertEquals("result.§es⊆stream1.§ts", lvResult.toString());
        // result.§xs⊆0:list.§xs, result.§xs⊆stream2.§xs dropped

        assertEquals("[-] --> method1.§es⊆0:list.§es,method1.§m←0:list.§m", mlv1.toString());

        MethodInfo method2 = C.findUniqueMethod("method2", 1);
        MethodLinkedVariables mlv2 = method2.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(method2));
        assertEquals("[-] --> method2.§es⊆0:list.§es,method2.§m←0:list.§m", mlv2.toString());

        MethodInfo method3 = C.findUniqueMethod("method3", 1);
        {
            LocalVariableCreation lvc = (LocalVariableCreation) method3.methodBody().statements().getFirst();
            MethodCall mc = (MethodCall) lvc.localVariable().assignmentExpression();
            assertNotNull(mc);
            assertEquals("java.util.List<X>", mc.parameterizedType().detailedString());
            assertEquals("Type java.util.List<X>", mc.concreteReturnType().toString());
            MethodCall mc2 = (MethodCall) mc.object();
            assertEquals("Type java.util.stream.Stream<X>", mc2.concreteReturnType().toString());
        }
        MethodLinkedVariables mlv3 = method3.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(method3));

        VariableData vd30 = VariableDataImpl.of(method3.methodBody().statements().getFirst());
        VariableInfo viRes = vd30.variableInfo("res");
        Links lvRes = viRes.linkedVariablesOrEmpty();
        assertEquals("res.§es⊆0:list.§es", lvRes.toString());

        assertEquals("[-] --> method3.§es⊆0:list.§es,method3.§m←0:list.§m", mlv3.toString());

        MethodInfo method = C.findUniqueMethod("method", 1);
        MethodLinkedVariables mlv = method.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(method));
        assertEquals("[-] --> method.§es⊆0:list.§es,method.§m←0:list.§m", mlv.toString());

        int propertiesChanged = tlc.propertiesChanged();
        // was 16: variablesLinkedToObject writes no longer count as property changes (they land on the freshly
        // re-materialized body each iteration and kept the iterating analyzer from converging); 11 -> 21 with the
        // structural twins of the method and parameter verdicts (CodeLaser/maddi-mod#25), written beside them
        assertEquals(21, propertiesChanged);
        tlc.doMethod(method);
        tlc.doMethod(method1);
        tlc.doMethod(method2);
        tlc.doMethod(method3);
        assertEquals(propertiesChanged, tlc.propertiesChanged());
    }

    @Language("java")
    private static final String INPUT_TAKE_FIRST = """
            package a.b;
            import java.util.List;
            import java.util.stream.Stream;
            abstract class C {
                <Y> Y first(Y[] ys)  { return ys[0]; }
                <X> List<X> method(List<X[]> list) {
                    return list.stream().map(this::first).toList();
                }
                <X> List<X> method1(List<X[]> list) {
                    Stream<X[]> stream1 = list.stream();
                    Stream<X> stream2 = stream1.map(this::first);
                    List<X> result = stream2.toList();
                    return result;
                }
                 <X> List<X> method3(List<X[]> list) {
                    Stream<X> stream = list.stream().map(this::first);
                    return stream.toList();
                }
                abstract <H> H[] hiddenContent(Stream<H> h);
                abstract <H> Stream<H> streamFromHiddenContent(H[] h);
                abstract <H> H[] createHcArray(int n);
            
                <X> List<X> method2(List<X[]> list) {
                    Stream<X[]> stream1 = list.stream();
                    // here starts replacement code
                    X[][] hcSource = hiddenContent(stream1);         // stream1.§xss
                    X[] hcTarget = createHcArray(hcSource.length);   // stream2.§xs
                    int i=0;
                    for(X[] element: hcSource) {
                        hcTarget[i] = first(element); // stream2.§xs == stream1.§xss[-1] OR stream2.§xs < stream1.§xss
                        ++i;
                    }
                    Stream<X> stream2 = streamFromHiddenContent(hcTarget);
                    // here ends replacement code
                    List<X> result = stream2.toList();
                    return result;
                }
            
                // mlv: mapApply.§hs < 0:in.§hss
                <H> Stream<H> mapApply(Stream<H[]> in) {
                    H[][] hcSource = hiddenContent(in); // stream1.§xss
                    H[] hcTarget = createHcArray(hcSource.length);   // stream2.§xs
                    int i=0;
                    for(H[] element: hcSource) {
                        hcTarget[i] = first(element); // stream2.§xs == stream1.§xss[-1] OR stream2.§xs < stream1.§xss
                        ++i;
                    }
                    return streamFromHiddenContent(hcTarget);
                }
            }
            """;

    @DisplayName("T[]->T, take first element")
    @Test
    public void testTakeFirst() {
        TypeInfo C = javaInspector.parse("a.b.C", INPUT_TAKE_FIRST);

        PrepAnalyzer analyzer = new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build());
        analyzer.doPrimaryType(C);
        LinkComputer tlc = new LinkComputerImpl(javaInspector);

        MethodInfo method1 = C.findUniqueMethod("method1", 1);
        MethodLinkedVariables mlv1 = method1.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(method1));

        VariableData vd0 = VariableDataImpl.of(method1.methodBody().statements().getFirst());
        VariableInfo viStream10 = vd0.variableInfo("stream1");
        Links lvStream10 = viStream10.linkedVariablesOrEmpty();
        assertEquals("stream1.§tss⊆0:list.§ess", lvStream10.toString());

        VariableData vd1 = VariableDataImpl.of(method1.methodBody().statements().get(1));
        VariableInfo viStream21 = vd1.variableInfo("stream2");
        Links lvStream21 = viStream21.linkedVariablesOrEmpty();
        assertEquals("stream2.§ts∈0:list.§ess,stream2.§ts∈stream1.§tss", lvStream21.toString());

        VariableData vd2 = VariableDataImpl.of(method1.methodBody().statements().get(2));
        VariableInfo viResult = vd2.variableInfo("result");
        Links lvResult = viResult.linkedVariablesOrEmpty();
        assertEquals("result.§es≤0:list.§ess,result.§es⊆stream2.§ts,result.§es≤stream1.§tss",
                lvResult.toString());

        assertEquals("[-] --> method1.§es≤0:list.§ess", mlv1.toString());

        MethodInfo method3 = C.findUniqueMethod("method3", 1);
        MethodLinkedVariables mlv3 = method3.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(method3));

        VariableData vd30 = VariableDataImpl.of(method3.methodBody().statements().getFirst());
        VariableInfo vi3Stream = vd30.variableInfo("stream");
        Links lv3Stream = vi3Stream.linkedVariablesOrEmpty();
        assertEquals("stream.§ts∈0:list.§ess", lv3Stream.toString());
        assertEquals("[-] --> method3.§es≤0:list.§ess", mlv3.toString());

        MethodInfo method = C.findUniqueMethod("method", 1);
        MethodLinkedVariables mlv = method.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(method));

        assertEquals("[-] --> method.§es≤0:list.§ess", mlv.toString());
    }

    @Language("java")
    private static final String INPUT_WRAP = """
            package a.b;
            import java.util.List;
            import java.util.stream.Stream;
            class C<X> {
                record R<V>(V v) { }
                <Y> R<Y> wrap(Y y)  { return new R<>(y); }
                List<R<X>> method(List<X> list) {
                    return list.stream().map(this::wrap).toList();
                }
                List<R<X>> method1(List<X> list) {
                    Stream<X> stream1 = list.stream();
                    Stream<R<X>> stream2 = stream1.map(this::wrap);
                    List<R<X>> result = stream2.toList();
                    return result;
                }
            }
            """;

    // because the type parameters of R<X> and X[] are the same, we do not introduce a container type
    // stream2.§xs is of type X[]
    @DisplayName("T->R(T), wrap")
    @Test
    public void testWrap() {
        TypeInfo C = javaInspector.parse("a.b.C", INPUT_WRAP);

        PrepAnalyzer analyzer = new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build());
        analyzer.doPrimaryType(C);
        LinkComputer tlc = new LinkComputerImpl(javaInspector);

        MethodInfo wrap = C.findUniqueMethod("wrap", 1);
        MethodLinkedVariables mlvWrap = wrap.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(wrap));
        assertEquals("[-] --> wrap.v←0:y", mlvWrap.toString());

        MethodInfo method1 = C.findUniqueMethod("method1", 1);
        MethodLinkedVariables mlv1 = method1.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(method1));

        VariableData vd0 = VariableDataImpl.of(method1.methodBody().statements().getFirst());
        VariableInfo viStream10 = vd0.variableInfo("stream1");
        Links lvStream10 = viStream10.linkedVariablesOrEmpty();
        assertEquals("stream1.§ts⊆0:list.§es", lvStream10.toString());

        VariableData vd1 = VariableDataImpl.of(method1.methodBody().statements().get(1));
        VariableInfo viStream21 = vd1.variableInfo("stream2");
        Links lvStream21 = viStream21.linkedVariablesOrEmpty();
        // wrapping in R is invisible
        assertEquals("stream2.§ts⊆0:list.§es,stream2.§ts←stream1.§ts", lvStream21.toString());

        VariableData vd2 = VariableDataImpl.of(method1.methodBody().statements().get(2));
        VariableInfo viResult = vd2.variableInfo("result");
        Links lvResult = viResult.linkedVariablesOrEmpty();
        assertEquals("result.§es⊆stream1.§ts", lvResult.toString());
        // result.§xs⊆0:list.§xs, result.§xs⊆stream2.§xs dropped

        assertEquals("[-] --> method1.§es⊆0:list.§es,method1.§m←0:list.§m", mlv1.toString());

        MethodInfo method = C.findUniqueMethod("method", 1);
        MethodLinkedVariables mlv = method.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(method));
        assertEquals("[-] --> method.§es⊆0:list.§es,method.§m←0:list.§m", mlv.toString());
    }


    @Language("java")
    private static final String INPUT_WRAP2 = """
            package a.b;
            import java.util.List;
            import java.util.stream.Stream;
            class C<X> {
                record R<V>(V v) { }
                <Y> List<R<Y>> wrap(Y y)  { return List.of(new R<>(y)); }
                List<List<R<X>>> method(List<X> list) {
                    return list.stream().map(this::wrap).toList();
                }
                List<List<R<X>>> method1(List<X> list) {
                    Stream<X> stream1 = list.stream();
                    Stream<List<R<X>>> stream2 = stream1.map(this::wrap);
                    List<List<R<X>>> result = stream2.toList();
                    return result;
                }
            }
            """;

    @DisplayName("T->R[](T), wrapped 2x")
    @Test
    public void testWrap2() {
        TypeInfo C = javaInspector.parse("a.b.C", INPUT_WRAP2);

        PrepAnalyzer analyzer = new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build());
        analyzer.doPrimaryType(C);
        LinkComputer tlc = new LinkComputerImpl(javaInspector);

        MethodInfo wrap = C.findUniqueMethod("wrap", 1);
        MethodLinkedVariables mlvWrap = wrap.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(wrap));
        assertEquals("[-] --> wrap.§es≥0:y", mlvWrap.toString());

        MethodInfo method1 = C.findUniqueMethod("method1", 1);
        MethodLinkedVariables mlv1 = method1.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(method1));

        VariableData vd0 = VariableDataImpl.of(method1.methodBody().statements().getFirst());
        VariableInfo viStream10 = vd0.variableInfo("stream1");
        Links lvStream10 = viStream10.linkedVariablesOrEmpty();
        assertEquals("stream1.§ts⊆0:list.§es", lvStream10.toString()); // stream1.§xs≤0:list dropped

        VariableData vd1 = VariableDataImpl.of(method1.methodBody().statements().get(1));
        VariableInfo viStream21 = vd1.variableInfo("stream2");

        VirtualFieldComputer virtualFieldComputer = new VirtualFieldComputer(javaInspector);
        VirtualFields vfStream2 = virtualFieldComputer.compute(viStream21.variable().parameterizedType(), false).virtualFields();
        assertEquals("§m - X[][] §xss", vfStream2.toString());

        Links lvStream21 = viStream21.linkedVariablesOrEmpty();
        // wrapping in another list is visible!
        assertEquals("stream2.§tss∩0:list.§es,stream2.§tss≥stream1.§ts", lvStream21.toString());

        VariableData vd2 = VariableDataImpl.of(method1.methodBody().statements().get(2));
        VariableInfo viResult = vd2.variableInfo("result");
        Links lvResult = viResult.linkedVariablesOrEmpty();
        assertEquals("result.§ess∩0:list.§es,result.§ess∩stream1.§ts,result.§ess⊆stream2.§tss", lvResult.toString());
        // result.§xss⊆stream2.§xss kept: redundancy is per nature group (RedundantLinks)

        VariableInfo viStream22 = vd2.variableInfo("stream2");
        Links lvStream22 = viStream22.linkedVariablesOrEmpty();
        // wrapping in another list is visible!
        assertEquals("stream2.§tss∩0:list.§es,stream2.§tss⊇result.§ess,stream2.§tss≥stream1.§ts", lvStream22.toString());
        // stream2.§xss⊇result.§xss dropped

        assertEquals("[-] --> method1.§ess∩0:list.§es", mlv1.toString());

        MethodInfo method = C.findUniqueMethod("method", 1);
        MethodLinkedVariables mlv = method.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(method));
        assertEquals("[-] --> method.§ess∩0:list.§es", mlv.toString());
    }

    @Language("java")
    private static final String INPUT1 = """
            package a.b;
            import java.util.AbstractMap;
            import java.util.Map;
            import java.util.Set;import java.util.stream.Collectors;
            import java.util.stream.Stream;
            public class C<X, Y> {
                private Map.Entry<Y, X> swap(Map.Entry<X, Y> entry) {
                    return new AbstractMap.SimpleEntry<>(entry.getValue(), entry.getKey());
                }
                public Stream<Map.Entry<Y,X>> reverse(Map<X, Y> map) {
                    Set<Map.Entry<X,Y>> entries = map.entrySet();
                    Stream<Map.Entry<X,Y>> stream1 = entries.stream();
                    Stream<Map.Entry<Y,X>> stream2 = stream1.map(this::swap);
                    return stream2;
                }
            }
            """;

    @DisplayName("MR to instance function swap")
    @Test
    public void test1() {
        TypeInfo C = javaInspector.parse("a.b.C", INPUT1);

        PrepAnalyzer analyzer = new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build());
        analyzer.doPrimaryType(C);
        LinkComputer tlc = new LinkComputerImpl(javaInspector);
        tlc.doPrimaryType(C);

        MethodInfo swap = C.findUniqueMethod("swap", 1);

        // test SimpleEntry constructor x, y
        // get(nested.class) resolves by canonical name, which the openjdk loader does not key nested types on;
        // fetch the enclosing type and navigate to the sub-type instead
        TypeInfo simpleEntry = javaInspector.compiledTypesManager().typeIfLoaded(AbstractMap.class).findSubType("SimpleEntry");
        MethodInfo constructor1 = simpleEntry.findConstructor(2);
        assertEquals("java.util.AbstractMap.SimpleEntry.<init>(Object,Object)", constructor1.fullyQualifiedName());
        MethodLinkedVariables tlvConstructor1 = constructor1.analysis().getOrNull(METHOD_LINKS,
                MethodLinkedVariablesImpl.class);
        assertEquals("[0:key→this*.§<$$>.§$, 1:value→this*.§<$$>.§$~2] --> -", tlvConstructor1.toString());

        MethodLinkedVariables tlvSwap = swap.analysis().getOrNull(METHOD_LINKS, MethodLinkedVariablesImpl.class);
        assertEquals("[-] --> swap.§<$$>~0:entry.§<$$>,swap.§<$$>.§$≡0:entry.§<$$>.§y,swap.§<$$>.§$~2≡0:entry.§<$$>.§x",
                tlvSwap.toString());

        // start reverse
        MethodInfo reverse = C.findUniqueMethod("reverse", 1);

        VariableData vd0 = VariableDataImpl.of(reverse.methodBody().statements().getFirst());
        VariableInfo viEntries0 = vd0.variableInfo("entries");
        Links tlvEntries0 = viEntries0.linkedVariablesOrEmpty();
        assertEquals("entries.§e<$$>s⊆0:map.§<$$>s,entries.§m≡0:map.§m", tlvEntries0.toString());

        Statement reverse1 = reverse.methodBody().statements().get(1);
        VariableData vd1 = VariableDataImpl.of(reverse1);
        VariableInfo viStream1 = vd1.variableInfo("stream1");

        MethodCall mcReverse1 = (MethodCall) ((LocalVariableCreation) reverse1).localVariable().assignmentExpression();
        Value.VariableBooleanMap tlvMcReverse1 = mcReverse1.analysis().getOrDefault(VARIABLES_LINKED_TO_OBJECT,
                ValueImpl.VariableBooleanMapImpl.EMPTY);
        assertEquals("a.b.C.reverse(java.util.Map):0:map=false, entries=true, stream1=false",
                nice(tlvMcReverse1.map()));

        Links tlvStream1 = viStream1.linkedVariablesOrEmpty();
        assertEquals("stream1.§t<$$>s⊆entries.§e<$$>s", tlvStream1.toString()); // stream1.§xys⊆0:map.§xys dropped

        TypeInfo stream = javaInspector.compiledTypesManager().typeIfLoaded(Stream.class);
        MethodInfo map = stream.findUniqueMethod("map", 1);
        MethodLinkedVariables tlvMap = map.analysis().getOrCreate(METHOD_LINKS, () -> tlc.doMethod(map));
        assertEquals("[-] --> map.§ts⊆Λ0:function", tlvMap.toString());

        // method reference this::swap
        Statement reverse2 = reverse.methodBody().statements().get(2);
        VariableData vd2 = VariableDataImpl.of(reverse2);
        VariableInfo viStream2 = vd2.variableInfo("stream2");
        Links tlvStream2 = viStream2.linkedVariablesOrEmpty();
        assertEquals("""
                stream2.§t<$$>s~entries.§e<$$>s,stream2.§t<$$>s≥stream1.§t<$$>s[-1],stream2.§t<$$>s≥stream1.§t<$$>s[-2],stream2.§t<$$>s[-1]≤0:map.§<$$>s,stream2.§t<$$>s[-1]≤entries.§e<$$>s,stream2.§t<$$>s[-1]≤stream1.§t<$$>s,stream2.§t<$$>s[-1]≡stream1.§t<$$>s[-2],stream2.§t<$$>s[-2]≤0:map.§<$$>s,stream2.§t<$$>s[-2]≤entries.§e<$$>s,stream2.§t<$$>s[-2]≤stream1.§t<$$>s,stream2.§t<$$>s[-2]≡stream1.§t<$$>s[-1]\
                """, tlvStream2.toString()); // stream2.§yxs~0:map.§xys, stream2.§yxs~stream1.§xys  dropped

        // link(0) is now the whole-face 'stream2.§yxs~entries.§xys' (index drift after the string re-pin;
        // the old link(0) was a Y[] slice link) — the virtual entry-content types are the correct ones here
        assertEquals("Type java.util.Map.Entry.§YX[]", tlvStream2.link(0).from().parameterizedType().toString());
        // the container of the two type parameters is one type with several names; the graph on ids gives another one
        assertEquals(IdBackedGraph.active() ? "Type java.util.Set.§XY[]" : "Type java.util.Map.Entry.§XY[]",
                tlvStream2.link(0).to().parameterizedType().toString());
       // assertEquals("Type param X[]", tlvStream2.link(1).from().parameterizedType().toString());
       // assertEquals("Type param X[]", tlvStream2.link(1).to().parameterizedType().toString());

        MethodCall mcReverse2 = (MethodCall) ((LocalVariableCreation) reverse2).localVariable().assignmentExpression();
        Value.VariableBooleanMap tlvMcReverse2 = mcReverse2.analysis().getOrDefault(VARIABLES_LINKED_TO_OBJECT,
                ValueImpl.VariableBooleanMapImpl.EMPTY);
        // These are the OBJECTS of the function
        // FIXME need a new version of the algorithm that makes a completion!
        assertEquals("""
                a.b.C.reverse(java.util.Map):0:map=false, entries=false, stream1=true, stream2=false\
                """, tlvMcReverse2.toString());

        MethodLinkedVariables mlvReverse = reverse.analysis().getOrNull(METHOD_LINKS, MethodLinkedVariablesImpl.class);
        assertEquals("[-] --> reverse.§t<$$>s~0:map.§<$$>s,reverse.§t<$$>s[-1]≤0:map.§<$$>s,reverse.§t<$$>s[-2]≤0:map.§<$$>s",
                mlvReverse.toString());
    }
}
