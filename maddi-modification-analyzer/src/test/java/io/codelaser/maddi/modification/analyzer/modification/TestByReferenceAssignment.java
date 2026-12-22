package io.codelaser.maddi.modification.analyzer.modification;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.element.CompilationUnit;
import io.codelaser.maddi.cst.api.element.Source;
import io.codelaser.maddi.cst.api.expression.Expression;
import io.codelaser.maddi.cst.api.expression.VariableExpression;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.statement.Block;
import io.codelaser.maddi.cst.api.statement.Statement;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.api.variable.LocalVariable;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.inspection.resource.SourceSetImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * CodeLaser/maddi-mod#192: what a method assigns to a {@code ref} or {@code out} parameter, the caller's variable holds
 * after the call. Java cannot write this, so the CST is built by hand (as in {@link TestByReference}). Each user
 * method writes an element of its local {@code x} after the call; the parameter that {@code x} then may hold is modified.
 * <pre>
 * class X {
 *     object[] cache;
 *     static void Set(ref object[] loc, object[] value) { loc = value; }
 *     static void Out(out object[] loc, object[] value) { loc = value; }
 *     static void Copy(object[] loc, object[] value) { loc = value; }               // by value
 *     static void Swap(ref object[] p, ref object[] q) { object[] t = p; p = q; q = t; }
 *     static void Mut(ref object[] loc, object[] value) { loc = value; loc[0] = null; }
 *     static void Forward(ref object[] loc, object[] value) { Set(ref loc, value); }
 *     static void Try(bool c, ref object[] loc, object[] value) { if (c) loc = value; }       // may keep
 *     static void Early(bool c, out object[] loc, object[] v, object[] w) { if (c) { loc = v; return; } loc = w; }
 *     void Get(out object[] loc) { loc = cache; }
 *     void SetI(ref object[] loc, object[] value) { loc = value; }                   // not static
 *
 *     static void UseSet(object[] a, object[] b) { object[] x = b; Set(ref x, a); x[0] = null; }
 *     static void UseOut(object[] a, object[] b) { object[] x = b; Out(out x, a); x[0] = null; }     // b is replaced
 *     static void UseCopy(object[] a, object[] b) { object[] x = b; Copy(x, a); x[0] = null; }       // a not reached
 *     static void UseForward(object[] a, object[] b) { object[] x = b; Forward(ref x, a); x[0] = null; }
 *     static void UseSwap(object[] a, object[] b) { object[] x = a; object[] y = b; Swap(ref x, ref y); x[0] = null; }
 *     void UseSetI(object[] a, object[] b) { object[] x = b; SetI(ref x, a); x[0] = null; }
 *     static void UseTry(bool c, object[] a, object[] b) { object[] x = b; Try(c, ref x, a); x[0] = null; }
 *     static void UseEarly(bool c, object[] a, object[] b) { object[] x = null; Early(c, out x, a, b); x[0] = null; }
 *     void UseGet() { object[] x = null; Get(out x); x[0] = null; }                                  // modifies this
 *     void Fill(object[] a, object[] b) { Set(ref cache, a); }                       // a is held by the field
 * }
 * </pre>
 */
public class TestByReferenceAssignment extends CommonTest {

    private static final String EXPECTED = """
            Set loc=unmodified value=unmodified
            Out loc=unmodified value=unmodified
            Mut value=modified
            Get non-modifying
            UseSet a=modified
            UseOut a=modified b=unmodified
            UseCopy a=unmodified b=modified
            UseForward a=modified
            UseSwap b=modified
            UseSetI non-modifying a=modified
            UseTry a=modified b=modified
            UseEarly a=modified b=modified
            UseGet modifying
            Fill modifying a=dependent b=independent
            """;

    private Runtime r;
    private TypeInfo x;
    private ParameterizedType array;

    @DisplayName("an assignment to a ref or out parameter reaches the caller's variable")
    @Test
    public void test() {
        assertEquals(EXPECTED, run(false));
    }

    @DisplayName("... and with the reachability pass")
    @Test
    public void testModReach() {
        assertEquals(EXPECTED, run(true));
    }

    private String run(boolean modReach) {
        r = javaInspector.runtime();
        CompilationUnit cu = r.newCompilationUnitBuilder().setPackageName("com.example")
                .setSourceSet(new SourceSetImpl.Builder().setName("byref").setUri(URI.create("file:/")).build())
                .setURI(URI.create("file:/com/example/X.cs")).build();
        x = r.newTypeInfo(cu, "X");
        x.builder().setTypeNature(r.typeNatureClass()).setParentClass(r.objectParameterizedType())
                .setAccess(r.accessPublic()).addTypeModifier(r.typeModifierPublic());
        array = r.objectParameterizedType().copyWithArrays(1);
        FieldInfo cache = r.newFieldInfo("cache", false, array, x);
        cache.builder().addFieldModifier(r.fieldModifierPrivate()).setAccess(r.accessPrivate())
                .setInitializer(r.newEmptyExpression()).commit();
        x.builder().addField(cache);
        Variable thisCache = r.newFieldReference(cache);
        var ref = ParameterInfo.Passing.REF;
        var out = ParameterInfo.Passing.OUT;
        var val = ParameterInfo.Passing.VALUE;

        MethodInfo set = method("Set", true, List.of(p("loc", ref), p("value", val)));
        finish(set, assign(set.parameters().get(0), ve(set.parameters().get(1))));
        MethodInfo outM = method("Out", true, List.of(p("loc", out), p("value", val)));
        finish(outM, assign(outM.parameters().get(0), ve(outM.parameters().get(1))));
        MethodInfo copy = method("Copy", true, List.of(p("loc", val), p("value", val)));
        finish(copy, assign(copy.parameters().get(0), ve(copy.parameters().get(1))));
        MethodInfo swap = method("Swap", true, List.of(p("p", ref), p("q", ref)));
        LocalVariable t = r.newLocalVariable("t", array, ve(swap.parameters().get(0)));
        finish(swap, t, assign(swap.parameters().get(0), ve(swap.parameters().get(1))),
                assign(swap.parameters().get(1), ve(t)));
        MethodInfo mut = method("Mut", true, List.of(p("loc", ref), p("value", val)));
        finish(mut, assign(mut.parameters().get(0), ve(mut.parameters().get(1))), write(mut.parameters().get(0)));
        MethodInfo forward = method("Forward", true, List.of(p("loc", ref), p("value", val)));
        finish(forward, call(set, ve(forward.parameters().get(0)), ve(forward.parameters().get(1))));
        MethodInfo get = method("Get", false, List.of(p("loc", out)));
        finish(get, assign(get.parameters().get(0), ve(thisCache)));

        MethodInfo setI = method("SetI", false, List.of(p("loc", ref), p("value", val)));
        finish(setI, assign(setI.parameters().get(0), ve(setI.parameters().get(1))));

        MethodInfo useSetI = method("UseSetI", false, List.of(p("a", val), p("b", val)));
        LocalVariable ix = r.newLocalVariable("x", array, ve(useSetI.parameters().get(1)));
        finish(useSetI, ix, call(setI, ve(ix), ve(useSetI.parameters().get(0))), write(ix));
        MethodInfo tryM = conditional("Try", ref, 1);
        finish(tryM, r.newIfElseBuilder().setExpression(ve(tryM.parameters().get(0)))
                .setIfBlock(block("0.0", assign(tryM.parameters().get(1), ve(tryM.parameters().get(2)))))
                .setElseBlock(r.emptyBlock()).setSource(source("0")).build());
        MethodInfo early = conditional("Early", out, 2);
        finish(early, r.newIfElseBuilder().setExpression(ve(early.parameters().get(0)))
                        .setIfBlock(block("0.0", assign(early.parameters().get(1), ve(early.parameters().get(2))),
                                r.newReturnBuilder().setExpression(r.newEmptyExpression()).setSource(source("0.0.1"))
                                        .build()))
                        .setElseBlock(r.emptyBlock()).setSource(source("0")).build(),
                assign(early.parameters().get(1), ve(early.parameters().get(3))));
        MethodInfo useTry = conditional("UseTry", null, 2);
        LocalVariable tx = r.newLocalVariable("x", array, ve(useTry.parameters().get(2)));
        finish(useTry, tx, call(tryM, ve(useTry.parameters().get(0)), ve(tx), ve(useTry.parameters().get(1))), write(tx));
        MethodInfo useEarly = conditional("UseEarly", null, 2);
        LocalVariable ex = r.newLocalVariable("x", array, r.nullConstant());
        finish(useEarly, ex, call(early, ve(useEarly.parameters().get(0)), ve(ex), ve(useEarly.parameters().get(1)),
                ve(useEarly.parameters().get(2))), write(ex));
        MethodInfo useSet = user("UseSet", set);
        MethodInfo useOut = user("UseOut", outM);
        MethodInfo useCopy = user("UseCopy", copy);
        MethodInfo useForward = user("UseForward", forward);
        MethodInfo useSwap = method("UseSwap", true, List.of(p("a", val), p("b", val)));
        LocalVariable sx = r.newLocalVariable("x", array, ve(useSwap.parameters().get(0)));
        LocalVariable sy = r.newLocalVariable("y", array, ve(useSwap.parameters().get(1)));
        finish(useSwap, sx, sy, call(swap, ve(sx), ve(sy)), write(sx));
        MethodInfo useGet = method("UseGet", false, List.of());
        LocalVariable gx = r.newLocalVariable("x", array, r.nullConstant());
        finish(useGet, gx, call(get, ve(gx)), write(gx));
        MethodInfo fill = method("Fill", false, List.of(p("a", val), p("b", val)));
        finish(fill, call(set, ve(thisCache), ve(fill.parameters().get(0))));

        x.builder().commit();
        cu.setTypes(List.of(x));
        List<Info> ao = prepWork(x);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(10)
                .setModificationViaReachability(modReach).build()).analyze(ao);

        return "Set" + mod(set, 0) + mod(set, 1) + "\nOut" + mod(outM, 0) + mod(outM, 1) + "\nMut" + mod(mut, 1)
               + "\nGet" + mod(get) + "\nUseSet" + mod(useSet, 0) + "\nUseOut" + mod(useOut, 0) + mod(useOut, 1)
               + "\nUseCopy" + mod(useCopy, 0) + mod(useCopy, 1) + "\nUseForward" + mod(useForward, 0)
               + "\nUseSwap" + mod(useSwap, 1) + "\nUseSetI" + mod(useSetI) + mod(useSetI, 0) + "\nUseTry" + mod(useTry, 1) + mod(useTry, 2)
               + "\nUseEarly" + mod(useEarly, 1) + mod(useEarly, 2) + "\nUseGet" + mod(useGet)
               + "\nFill" + mod(fill) + independent(fill, 0) + independent(fill, 1) + "\n";
    }

    private static String mod(MethodInfo m) {
        return m.isModifying() ? " modifying" : " non-modifying";
    }

    private static String mod(MethodInfo m, int index) {
        ParameterInfo pi = m.parameters().get(index);
        return " " + pi.name() + (pi.isModified() ? "=modified" : "=unmodified");
    }

    private static String independent(MethodInfo m, int index) {
        ParameterInfo pi = m.parameters().get(index);
        return " " + pi.name() + (pi.analysis().getOrDefault(
                io.codelaser.maddi.cst.impl.analysis.PropertyImpl.INDEPENDENT_PARAMETER,
                io.codelaser.maddi.cst.impl.analysis.ValueImpl.IndependentImpl.DEPENDENT).isIndependent()
                ? "=independent" : "=dependent");
    }

    private record P(String name, ParameterInfo.Passing passing) {
    }

    private static P p(String name, ParameterInfo.Passing passing) {
        return new P(name, passing);
    }

    private MethodInfo method(String name, boolean isStatic, List<P> parameters) {
        MethodInfo m = r.newMethod(x, name, isStatic ? r.methodTypeStaticMethod() : r.methodTypeMethod());
        for (P p : parameters) {
            ParameterInfo pi = m.builder().addParameter(p.name, array);
            pi.builder().setPassing(p.passing).commit();
        }
        if (isStatic) m.builder().addMethodModifier(r.methodModifierStatic());
        return m;
    }

    // static void <name>(bool c, [<passing> object[] loc,] object[] a [, object[] b])
    private MethodInfo conditional(String name, ParameterInfo.Passing passing, int values) {
        MethodInfo m = r.newMethod(x, name, r.methodTypeStaticMethod());
        m.builder().addParameter("c", r.booleanParameterizedType()).builder().commit();
        if (passing != null) m.builder().addParameter("loc", array).builder().setPassing(passing).commit();
        for (int i = 0; i < values; i++) m.builder().addParameter(i == 0 ? "a" : "b", array).builder().commit();
        m.builder().addMethodModifier(r.methodModifierStatic());
        return m;
    }

    private Source source(String index) {
        return r.newParserSource(index, 0, 0, 0, 0);
    }

    // the block of statement 'index': its statements are index.0, index.1, ...
    private Block block(String index, Object... body) {
        Block.Builder block = r.newBlockBuilder().setSource(source(index));
        for (int i = 0; i < body.length; i++) {
            block.addStatement(body[i] instanceof Statement s ? s : r.newExpressionAsStatementBuilder()
                    .setSource(source(index + "." + i)).setExpression((Expression) body[i]).build());
        }
        return block.build();
    }

    // static void <name>(object[] a, object[] b) { object[] x = b; <callee>(x, a); x[0] = null; }
    private MethodInfo user(String name, MethodInfo callee) {
        MethodInfo m = method(name, true, List.of(p("a", ParameterInfo.Passing.VALUE),
                p("b", ParameterInfo.Passing.VALUE)));
        LocalVariable lx = r.newLocalVariable("x", array, ve(m.parameters().get(1)));
        finish(m, lx, call(callee, ve(lx), ve(m.parameters().get(0))), write(lx));
        return m;
    }

    // the statements: a statement, a local variable to declare, or an expression
    private void finish(MethodInfo m, Object... body) {
        List<Statement> statements = new ArrayList<>();
        for (Object o : body) {
            Source source = source("" + statements.size());
            statements.add(o instanceof Statement s ? s : o instanceof LocalVariable lv
                    ? r.newLocalVariableCreationBuilder().setSource(source).setLocalVariable(lv).build()
                    : r.newExpressionAsStatementBuilder().setSource(source).setExpression((Expression) o).build());
        }
        Block.Builder block = r.newBlockBuilder();
        statements.forEach(block::addStatement);
        m.builder().setReturnType(r.voidParameterizedType()).setAccess(r.accessPublic())
                .addMethodModifier(r.methodModifierPublic()).setMethodBody(block.build()).commitParameters().commit();
        x.builder().addMethod(m);
    }

    private VariableExpression ve(Variable v) {
        return r.newVariableExpression(v);
    }

    private Expression assign(Variable target, Expression value) {
        return r.newAssignmentBuilder().setTarget(ve(target)).setValue(value).build();
    }

    // v[0] = null
    private Expression write(Variable v) {
        return assign(r.newDependentVariable(ve(v), r.newInt(0)), r.nullConstant());
    }

    private Expression call(MethodInfo m, Expression... arguments) {
        return r.newMethodCallBuilder()
                .setObject(m.isStatic() ? r.newTypeExpression(x.asSimpleParameterizedType(), r.diamondNo())
                        : ve(r.newThis(x.asParameterizedType())))
                .setObjectIsImplicit(true).setMethodInfo(m)
                .setParameterExpressions(List.of(arguments))
                .setConcreteReturnType(m.returnType()).build();
    }
}
