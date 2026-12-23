package io.codelaser.maddi.modification.link.impl.core;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.stream.Stream;

import io.codelaser.maddi.modification.link.impl.Gate;
import io.codelaser.maddi.modification.link.impl.idgraph.IdVirtualModificationIdenticals.Group;
import io.codelaser.maddi.modification.link.impl.graph.DegradedAnalysisException;
import io.codelaser.maddi.modification.link.impl.idgraph.JavaLinkCore;

/**
 * The Java core with one mistake, for {@code LINKCORE=check}: does the check see it? {@code WRONGCORE=}
 * {@code groups}: another object for an unchanged group each time, which the rust binding had; {@code table}: an
 * element gets the type of its array; {@code order}: the names of a representative in reverse;
 * {@code unserved}: the table does not serve {@code element};
 * {@code degraded}: it gives up there.
 */
public class WrongLinkCore implements LinkCore {
    private final LinkCore java = new JavaLinkCore();
    private final String mistake;

    public WrongLinkCore() {
        this(Gate.get("WRONGCORE"));
    }

    WrongLinkCore(String mistake) {
        this.mistake = mistake;
    }

    @Override
    public String name() {
        return "wrong:" + mistake;
    }

    @Override
    public CoreTable newTable() {
        CoreTable table = java.newTable();
        return (CoreTable) Proxy.newProxyInstance(CoreTable.class.getClassLoader(), new Class<?>[]{CoreTable.class},
                new Wrong(table));
    }

    @Override
    public CoreGraph newGraph(CoreTable table, boolean objectGraphLinks, boolean nullTerminal, boolean altSourcesOff) {
        CoreTable inner = (CoreTable) ((Wrong) Proxy.getInvocationHandler(table)).target;
        return (CoreGraph) Proxy.newProxyInstance(CoreGraph.class.getClassLoader(), new Class<?>[]{CoreGraph.class},
                new Wrong(java.newGraph(inner, objectGraphLinks, nullTerminal, altSourcesOff)));
    }

    private final class Wrong implements java.lang.reflect.InvocationHandler {
        private final Object target;

        private Wrong(Object target) {
            this.target = target;
        }

        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) throws Throwable {
            try {
                if ("unserved".equals(mistake) && "element".equals(method.getName())) {
                    throw new UnsupportedOperationException("element");
                }
                if ("degraded".equals(mistake) && "element".equals(method.getName())) {
                    throw new DegradedAnalysisException(DegradedAnalysisException.Reason.EXPANSION_ROUNDS);
                }
                if ("table".equals(mistake) && "element".equals(method.getName())) {
                    args[2] = ((CoreTable) target).type((int) args[0]);
                }
                Object result = method.invoke(target, args);
                if ("groups".equals(mistake) && "eqGroups".equals(method.getName())) {
                    return ((Stream<?>) result).map(g -> new Group(((Group) g).linkNature(), ((Group) g).members()));
                }
                if ("order".equals(mistake) && "expandRepToMembers".equals(method.getName())) {
                    return ((Stream<?>) result).toList().reversed().stream();
                }
                return result;
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        }
    }
}
