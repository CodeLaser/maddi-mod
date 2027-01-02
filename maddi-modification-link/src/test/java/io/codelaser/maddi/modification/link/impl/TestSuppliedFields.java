package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.Link;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** CodeLaser/maddi-mod#209, SUPPLIEDFIELDS: the fields of what a supplier returns keep the links the supplier gives them. */
public class TestSuppliedFields extends CommonTest {

    private static final String INPUT = """
            package a.b;
            import java.util.Map;
            import java.util.function.Supplier;
            class X {
                interface Info { String name(); }
                interface Owner extends Info { Owner primary(); void rename(String name); }
                interface Box { Owner owner(); }
                static class BoxImpl implements Box {
                    private final Owner owner;
                    BoxImpl(Owner owner) { this.owner = owner; }
                    public Owner owner() { return owner; }
                }
                private final Map<Owner, Map<Info, Info>> map;
                X(Map<Owner, Map<Info, Info>> map) { this.map = map; }
                <T> T call(T t, Supplier<T> supplier) {
                    T result = supplier.get();
                    return result == null ? t : result;
                }
                Owner find(Owner o) {
                    Map<Info, Info> m = map.get(o.primary());
                    if (m == null) return o;
                    return (Owner) m.get(o);
                }
                Box supplied(Box b) { return call(b, () -> new BoxImpl(find(b.owner()))); }
                Box direct(Box b) { return new BoxImpl(find(b.owner())); }
            }
            """;

    private MethodLinkedVariables links(String method, boolean suppliedFields) {
        boolean before = LinkFunctionalInterface.SUPPLIED_FIELDS;
        LinkFunctionalInterface.SUPPLIED_FIELDS = suppliedFields;
        try {
            TypeInfo X = javaInspector.parse("a.b.X", INPUT);
            new PrepAnalyzer(runtime).doPrimaryType(X);
            LinkComputerImpl lc = new LinkComputerImpl(javaInspector, new LinkComputer.Options.Builder()
                    .setRecurse(true).setTrackObjectCreations(true).build());
            lc.doPrimaryType(X);
            MethodInfo m = X.findUniqueMethod(method, 1);
            return m.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS, MethodLinkedVariablesImpl.class);
        } finally {
            LinkFunctionalInterface.SUPPLIED_FIELDS = before;
        }
    }

    private static boolean has(MethodLinkedVariables mlv, String link) {
        return mlv.ofReturnValue().stream().map(Link::toString).anyMatch(link::equals);
    }

    private static boolean mapModified(MethodLinkedVariables mlv) {
        return mlv.toString().contains("this*.map");
    }

    @Test
    public void supplied() {
        MethodLinkedVariables mlv = links("supplied", true);
        assertTrue(has(mlv, "supplied.owner≤this.map"), mlv.toString());
        assertFalse(has(mlv, "supplied.owner←this.map"), mlv.toString());
        assertFalse(mapModified(mlv), mlv.toString());
    }

    // the same object, made without a supplier
    @Test
    public void direct() {
        MethodLinkedVariables mlv = links("direct", true);
        assertTrue(has(mlv, "direct.owner≤this.map"), mlv.toString());
        assertFalse(mapModified(mlv), mlv.toString());
    }

    // the owner is the map, and the map is modified
    @Test
    public void without() {
        MethodLinkedVariables mlv = links("supplied", false);
        assertTrue(mapModified(mlv), mlv.toString());
    }
}
