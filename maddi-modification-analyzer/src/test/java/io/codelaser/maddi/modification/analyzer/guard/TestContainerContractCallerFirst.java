package io.codelaser.maddi.modification.analyzer.guard;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * CodeLaser/maddi-mod#259: the parameter of an abstract method in a {@code @Container} interface is unmodified by contract, whichever element
 * the first pass reaches first. A caller that comes before the interface's own methods has the link computer analyse
 * the method (ShallowMethodAnalyzer, once per method) while the interface has no CONTAINER_TYPE yet: no value is
 * written, and the fold over the implementations and the reachability pass then leave the parameter alone, as decided
 * by contract. On several threads that order varies between runs.
 */
public class TestContainerContractCallerFirst extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import io.codelaser.maddi.annotation.Container;
            class X {
                static class Mutable {
                    private int value;
                    void set(int v) { this.value = v; }
                    int get() { return value; }
                }
                @Container
                interface HasAdd {
                    void add(Mutable m);
                }
                static class BadImpl implements HasAdd {
                    @Override
                    public void add(Mutable m) { m.set(3); }
                }
                static void use(HasAdd h, Mutable m) { h.add(m); }
            }
            """;

    private String verdicts(boolean callerFirst, boolean modReach) {
        return verdicts(INPUT, "HasAdd", callerFirst, modReach);
    }

    private String verdicts(String input, String subType, boolean callerFirst, boolean modReach) {
        TypeInfo X = javaInspector.parse("a.b.X", input);
        List<Info> order = new ArrayList<>(prepWork(X));
        MethodInfo use = X.findUniqueMethod("use", 2);
        if (callerFirst) {
            order.remove(use);
            order.addFirst(use);
        }
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10)
                .setModificationViaReachability(modReach)
                .build()).analyze(order);
        MethodInfo add = X.findSubType(subType).findUniqueMethod("add", 1);
        return "add:m=" + add.parameters().getFirst().analysis()
                .getOrNull(PropertyImpl.UNMODIFIED_PARAMETER, ValueImpl.BoolImpl.class)
               + ", use:m=" + use.parameters().get(1).analysis()
                .getOrNull(PropertyImpl.UNMODIFIED_PARAMETER, ValueImpl.BoolImpl.class);
    }

    @DisplayName("the interface first")
    @Test
    public void interfaceFirst() {
        assertEquals("add:m=true, use:m=true", verdicts(false, false));
    }

    @DisplayName("the interface first, reachability")
    @Test
    public void interfaceFirstReachability() {
        assertEquals("add:m=true, use:m=true", verdicts(false, true));
    }

    @DisplayName("the caller first")
    @Test
    public void callerFirst() {
        assertEquals("add:m=true, use:m=true", verdicts(true, false));
    }

    @DisplayName("the caller first, reachability")
    @Test
    public void callerFirstReachability() {
        assertEquals("add:m=true, use:m=true", verdicts(true, true));
    }

    @Language("java")
    private static final String INHERITED = """
            package a.b;
            import io.codelaser.maddi.annotation.Container;
            class X {
                static class Mutable {
                    private int value;
                    void set(int v) { this.value = v; }
                }
                @Container
                interface HasAdd {
                    void add(Mutable m);
                }
                interface Sub extends HasAdd {
                    @Override
                    void add(Mutable m);
                }
                static class BadImpl implements Sub {
                    @Override
                    public void add(Mutable m) { m.set(3); }
                }
                static void use(Sub h, Mutable m) { h.add(m); }
            }
            """;

    @DisplayName("the contract of an overridden declaration, the interface first")
    @Test
    public void inheritedInterfaceFirst() {
        assertEquals("add:m=true, use:m=true", verdicts(INHERITED, "Sub", false, false));
    }

    @DisplayName("the contract of an overridden declaration, the interface first, reachability")
    @Test
    public void inheritedInterfaceFirstReachability() {
        assertEquals("add:m=true, use:m=true", verdicts(INHERITED, "Sub", false, true));
    }

    @DisplayName("the contract of an overridden declaration, the caller first")
    @Test
    public void inheritedCallerFirst() {
        assertEquals("add:m=true, use:m=true", verdicts(INHERITED, "Sub", true, false));
    }

    @DisplayName("the contract of an overridden declaration, the caller first, reachability")
    @Test
    public void inheritedCallerFirstReachability() {
        assertEquals("add:m=true, use:m=true", verdicts(INHERITED, "Sub", true, true));
    }

    @Language("java")
    private static final String TYPE_LEVEL = """
            package a.b;
            import io.codelaser.maddi.annotation.Independent;
            import io.codelaser.maddi.annotation.ImmutableContainer;
            import java.util.*;
            class X {
                static class Mutable {
                    private int value;
                    void set(int v) { this.value = v; }
                }
                @Independent
                interface Holder {
                    List<Mutable> list();
                    void accept(List<Mutable> in);
                }
                static class HolderImpl implements Holder {
                    private List<Mutable> list = new ArrayList<>();
                    @Override public List<Mutable> list() { return list; }
                    @Override public void accept(List<Mutable> in) { this.list = in; }
                }
                @ImmutableContainer(hc = true)
                interface Imm {
                    int count(Mutable m);
                }
                static class ImmImpl implements Imm {
                    private int n;
                    @Override public int count(Mutable m) { m.set(2); return n++; }
                }
                static int use(Holder h, Imm i, Mutable m) {
                    h.accept(h.list());
                    return i.count(m);
                }
            }
            """;

    private String typeLevel(boolean callerFirst, boolean modReach) {
        TypeInfo X = javaInspector.parse("a.b.X", TYPE_LEVEL);
        List<Info> order = new ArrayList<>(prepWork(X));
        MethodInfo use = X.findUniqueMethod("use", 3);
        if (callerFirst) {
            order.remove(use);
            order.addFirst(use);
        }
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10)
                .setModificationViaReachability(modReach)
                .build()).analyze(order);
        MethodInfo list = X.findSubType("Holder").findUniqueMethod("list", 0);
        MethodInfo accept = X.findSubType("Holder").findUniqueMethod("accept", 1);
        MethodInfo count = X.findSubType("Imm").findUniqueMethod("count", 1);
        return "list=" + list.analysis().getOrNull(PropertyImpl.INDEPENDENT_METHOD, ValueImpl.IndependentImpl.class)
               + ", in=" + accept.parameters().getFirst().analysis()
                .getOrNull(PropertyImpl.INDEPENDENT_PARAMETER, ValueImpl.IndependentImpl.class)
               + ", count=" + count.analysis().getOrNull(PropertyImpl.NON_MODIFYING_METHOD, ValueImpl.BoolImpl.class)
               + ", m=" + count.parameters().getFirst().analysis()
                .getOrNull(PropertyImpl.UNMODIFIED_PARAMETER, ValueImpl.BoolImpl.class);
    }

    @DisplayName("@Independent and @ImmutableContainer on the type: the order makes no difference, the interface first")
    @Test
    public void typeLevelInterfaceFirst() {
        assertEquals("list=@Dependent, in=@Independent, count=true, m=true", typeLevel(false, false));
    }

    @DisplayName("@Independent and @ImmutableContainer on the type: the order makes no difference, the caller first")
    @Test
    public void typeLevelCallerFirst() {
        assertEquals("list=@Dependent, in=@Independent, count=true, m=true", typeLevel(true, false));
    }

    @DisplayName("@Independent and @ImmutableContainer on the type: the order makes no difference, the interface first, reachability")
    @Test
    public void typeLevelInterfaceFirstReachability() {
        assertEquals("list=@Dependent, in=@Dependent, count=false, m=true", typeLevel(false, true));
    }

    @DisplayName("@Independent and @ImmutableContainer on the type: the order makes no difference, the caller first, reachability")
    @Test
    public void typeLevelCallerFirstReachability() {
        assertEquals("list=@Dependent, in=@Dependent, count=false, m=true", typeLevel(true, true));
    }
}
