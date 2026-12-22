package io.codelaser.maddi.modification.prepwork;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.prepwork.variable.VariableData;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;

/**
 * One {@link MethodAnalyzer} serves every thread of a parallel prep. The locals of reassigned parameters
 * ({@link ParameterLocals}, CodeLaser/maddi-mod#9) were kept in its fields: a thread that ended a method cleared them
 * under another one, which then failed ('translationMap is null', the method lost under fault tolerance: never linked)
 * or prepared its method with another method's locals. Two runs of the same code then differed.
 */
public class TestParameterLocalsParallel extends CommonTest {
    private static final int TYPES = 60;
    private static final int METHODS = 20;

    // methods that reassign their parameter next to methods that do not: the state changes all the time
    private static String source(int i) {
        StringBuilder sb = new StringBuilder("package a.b;\nclass X" + i + " {\n");
        for (int m = 0; m < METHODS; m++) {
            sb.append("  static String r").append(m).append("(String s, int n) { while (s.length() < n) { s += \"x\"; } ")
                    .append("if (n > 3) { s = s.trim(); } return s + n; }\n");
            sb.append("  static String k").append(m).append("(String s, int n) { int c = 0; while (c < n) { c += s.length(); } ")
                    .append("return s + c; }\n");
        }
        return sb.append("}\n").toString();
    }

    @DisplayName("a parallel prep gives every method what a sequential one gives it")
    @Test
    public void parallelAsSequential() {
        List<TypeInfo> types = new ArrayList<>();
        for (int i = 0; i < TYPES; i++) types.add(javaInspector.parse("a.b.X" + i, source(i)));
        PrepAnalyzer analyzer = new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build());
        analyzer.doPrimaryTypesReturnComputeCallGraph(new LinkedHashSet<>(types), List.of(), _ -> false, true);

        String reassigned = null;
        String kept = null;
        for (TypeInfo type : types) {
            for (MethodInfo mi : type.methods()) {
                VariableData last = VariableDataImpl.of(mi.methodBody().lastStatement());
                assertNotNull(last, "no variable data: " + mi);
                // the variables by simple name: the same for every r-method, and for every k-method
                String names = last.variableInfoStream().map(vi -> vi.variable().simpleName()
                        + ":" + vi.assignments().indexOfDefinition()).sorted().toList().toString();
                if (mi.name().startsWith("r")) {
                    if (reassigned == null) reassigned = names;
                    assertEquals(reassigned.replaceAll("r\\d+", "r"), names.replaceAll("r\\d+", "r"), mi.fullyQualifiedName());
                } else {
                    if (kept == null) kept = names;
                    assertEquals(kept.replaceAll("k\\d+", "k"), names.replaceAll("k\\d+", "k"), mi.fullyQualifiedName());
                }
            }
        }
    }
}
