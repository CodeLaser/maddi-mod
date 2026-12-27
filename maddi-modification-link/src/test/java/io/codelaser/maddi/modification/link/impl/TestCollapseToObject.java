package io.codelaser.maddi.modification.link.impl;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

import static io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl.METHOD_LINKS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CodeLaser/maddi-mod#285, opt-in COLLAPSETOOBJECT=n: a summary with more than n links that say 'may share something'
 * speaks of objects in those links, no longer of their parts.
 */
public class TestCollapseToObject extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.%s;
            import java.util.ArrayList;
            import java.util.List;
            class X {
                static class F { Object a; Object b; }
                static F field(Object s) { F f = new F(); f.a = s; f.b = s; return f; }
                static class R { final java.util.Map<String, F> map = new java.util.HashMap<>(); }
                final R r = new R();
                F oneOf(String s, F f) { f.a = r.map.get("x").a; r.map.put(s, f); return r.map.get(s); }
                static class P { final List<StringBuilder> l1 = new ArrayList<>(); final List<StringBuilder> l2 = new ArrayList<>(); }
                static class Q { final List<StringBuilder> m1 = new ArrayList<>(); final List<StringBuilder> m2 = new ArrayList<>(); }
                final Q q = new Q();
                final java.util.Set<Object> set = new java.util.HashSet<>();
                void content(java.util.Set<Object> s, Q q) { set.addAll(s); q.m1.addAll(q.m2); }
                void share(P p) {
                    q.m1.addAll(p.l1);
                    q.m2.addAll(p.l2);
                    q.m1.addAll(p.l2);
                }
                static class H { final List<Object> list = new ArrayList<>(); }
                static class G { final H h = new H(); }
                static void store(G g, Object s, Object t) { g.h.list.add(s); g.h.list.add(t); }
                static P result(Q a) {
                    P r = new P();
                    r.l1.addAll(a.m1);
                    r.l2.addAll(a.m2);
                    return r;
                }
            }
            """;

    private final int before = ExportCollapse.OBJECT_LEVEL;
    private final boolean allBefore = ExportCollapse.OBJECT_LEVEL_ALL;
    private final boolean contentBefore = ExportCollapse.OBJECT_CONTENT;
    private final boolean keepBefore = ExportCollapse.OBJECT_LEVEL_KEEP_ASSIGNED;
    private final boolean elementsBefore = ExportCollapse.OBJECT_LEVEL_KEEP_ELEMENTS;
    private final boolean ownBefore = ExportCollapse.OBJECT_LEVEL_OWN_DETAILS;

    @BeforeEach
    public void withoutContent() {
        ExportCollapse.OBJECT_LEVEL_KEEP_ASSIGNED = false;
        ExportCollapse.OBJECT_LEVEL_KEEP_ELEMENTS = false;
        ExportCollapse.OBJECT_CONTENT = false; // on by default; each test says what it wants
    }

    @AfterEach
    public void reset() {
        ExportCollapse.OBJECT_LEVEL = before;
        ExportCollapse.OBJECT_LEVEL_ALL = allBefore;
        ExportCollapse.OBJECT_CONTENT = contentBefore;
        ExportCollapse.OBJECT_LEVEL_OWN_DETAILS = ownBefore;
        ExportCollapse.OBJECT_LEVEL_KEEP_ASSIGNED = keepBefore;
        ExportCollapse.OBJECT_LEVEL_KEEP_ELEMENTS = elementsBefore;
    }

    private static final String SHARE = "[0:p.l1.§es~0:p.l2.§es,0:p.l1.§es~this.q.m1*.§es,0:p.l1.§es~this.q.m2*.§es,"
                                        + "0:p.l2.§es~this.q.m1*.§es,0:p.l2.§es~this.q.m2*.§es] --> -";

    @DisplayName("a field of 'this', a parameter and the result are objects; links within one object go")
    @Test
    public void tooComplicated() {
        assertEquals("[0:p∩this.q*] --> -", links(1, false, "share"));
        assertEquals("[-] --> result∩0:a", links(1, false, "result"));
    }

    @DisplayName("up to n links, the details stay")
    @Test
    public void unchanged() {
        assertEquals(SHARE, links(0, false, "share"));
        assertEquals(SHARE, links(5, false, "share"));
        assertEquals("[0:p∩this.q*] --> -", links(4, false, "share"));
    }

    @DisplayName("COLLAPSETOOBJECTALL: the other links move too, and say 'contains'")
    @Test
    public void all() {
        String details = links(0, false, "field");
        assertEquals(details, links(1, false, "field"));
        assertEquals("[-] --> field≥0:s", links(1, true, "field"));
    }

    @DisplayName("unless NOCOLLAPSETOOBJECTKEEPASSIGNED: 'is the same object' stays, it carries modifications")
    @Test
    public void keepAssigned() {
        ExportCollapse.OBJECT_LEVEL_KEEP_ASSIGNED = true;
        assertEquals("[-] --> field.a←0:s,field.b←0:s", links(1, true, "field"));
        assertEquals("[0:p∩this.q*] --> -", links(1, true, "share"));
    }

    @DisplayName("unless NOCOLLAPSETOOBJECTKEEPELEMENTS: an element is the object itself, 'is an element of' stays too")
    @Test
    public void keepElements() {
        ExportCollapse.OBJECT_LEVEL_KEEP_ASSIGNED = true;
        assertEquals("[0:g*≥1:s,0:g*≥2:t, 1:s≤0:g*, 2:t≤0:g*] --> -", links(1, true, "store"));
        ExportCollapse.OBJECT_LEVEL_KEEP_ELEMENTS = true;
        assertEquals("[0:g.h.list*.§es∋1:s,0:g.h.list*.§es∋2:t, 1:s∈0:g.h.list*.§es, 2:t∈0:g.h.list*.§es] --> -", links(1, true, "store"));
    }

    @DisplayName("'inside' and 'may share something' between the same two objects: 'inside' stays")
    @Test
    public void strongest() {
        assertEquals("[0:s≤this.r*, 1:f*≤this.r*] --> oneOf≤this.r*", links(1, true, "oneOf"));
    }

    @DisplayName("COLLAPSETOOBJECTCONTENT: the content of an object stays, what is deeper moves")
    @Test
    public void content() {
        ExportCollapse.OBJECT_CONTENT = true;
        String details = links(0, true, "content");
        assertEquals("[0:s.§es~this.set*.§es, 1:q.m1*.§es~1:q*.m2.§es] --> -", details);
        assertEquals("[0:s.§es~this.set*.§es, -] --> -", links(1, true, "content"));
        ExportCollapse.OBJECT_CONTENT = false;
        assertEquals("[0:s∩this.set*, -] --> -", links(1, true, "content"));
    }

    @DisplayName("COLLAPSETOOBJECTOWNDETAILS: the callers get objects, the method's own verdicts the details")
    @Test
    public void ownDetails() {
        ExportCollapse.OBJECT_LEVEL_OWN_DETAILS = true;
        MethodLinkedVariablesImpl reduced = summary(1, false, "share");
        assertEquals("[0:p∩this.q*] --> -", reduced.toString());
        assertEquals(SHARE, reduced.forOwnVerdicts().toString());
        assertEquals(reduced.modified(), reduced.forOwnVerdicts().modified());
        // below the maximum there is one summary for both
        MethodLinkedVariablesImpl unreduced = summary(5, false, "share");
        assertSame(unreduced, unreduced.forOwnVerdicts());
        ExportCollapse.OBJECT_LEVEL_OWN_DETAILS = false;
        MethodLinkedVariablesImpl without = summary(1, false, "share");
        assertSame(without, without.forOwnVerdicts());
    }

    @DisplayName("other details under the same objects are a change: the verdicts must be computed again")
    @Test
    public void changeInDetails() {
        MethodLinkedVariablesImpl details = summary(0, false, "share"), objects = summary(1, false, "share");
        MethodLinkedVariablesImpl with = objects.withDetails(details.ofReturnValue(), details.ofParameters());
        assertTrue(with.sameContent(objects.withDetails(details.ofReturnValue(), details.ofParameters())));
        assertFalse(with.sameContent(objects.withDetails(objects.ofReturnValue(), objects.ofParameters())));
    }

    @DisplayName("on by default, unless the environment says otherwise")
    @Test
    public void defaults() {
        Assumptions.assumeTrue(System.getenv("COLLAPSETOOBJECT") == null && System.getenv("NOCOLLAPSETOOBJECT") == null);
        assertEquals(500, before);
        assertTrue(allBefore && contentBefore);
        assertEquals(System.getenv("NOCOLLAPSETOOBJECTKEEPASSIGNED") == null, keepBefore);
    }

    private int count;

    private String links(int n, boolean all, String methodName) {
        return summary(n, all, methodName).toString();
    }

    private MethodLinkedVariablesImpl summary(int n, boolean all, String methodName) {
        ExportCollapse.OBJECT_LEVEL = n;
        ExportCollapse.OBJECT_LEVEL_ALL = all;
        String name = methodName + count++;
        TypeInfo X = javaInspector.parse("a." + name + ".X", INPUT.formatted(name));
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        new LinkComputerImpl(javaInspector).doPrimaryType(X);
        return X.methods().stream().filter(m -> methodName.equals(m.name())).findFirst().orElseThrow().analysis()
                .getOrNull(METHOD_LINKS, MethodLinkedVariablesImpl.class);
    }
}
