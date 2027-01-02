package io.codelaser.maddi.modification.prepwork;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import io.codelaser.maddi.cst.api.statement.ExpressionAsStatement;
import io.codelaser.maddi.cst.api.statement.Statement;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.element.Element;
import io.codelaser.maddi.cst.api.expression.Assignment;
import io.codelaser.maddi.cst.api.expression.ConstructorCall;
import io.codelaser.maddi.cst.api.expression.Expression;
import io.codelaser.maddi.cst.api.expression.Lambda;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.runtime.Runtime;
import io.codelaser.maddi.cst.api.translate.TranslationMap;
import io.codelaser.maddi.cst.api.variable.LocalVariable;

/**
 * A parameter that the body reassigns holds another object afterwards, and '0:p' in a summary stands for the
 * caller's object only (CodeLaser/maddi-mod#9). Such a parameter gets a local of its name for the whole body, as if
 * the method began with {@code P p = p$0;}: the preparation and the link engine translate every expression of the
 * body with {@link #translation}, and start the local from the parameter before the first statement. Facts about the
 * local reach the parameter only through that first link, as for any local assigned from it.
 * <p>
 * A {@code ref} or {@code out} parameter is the caller's variable: the parameter stands for its value on entry, the local
 * for its value on exit, and the summary has the local's links at the end as the parameter's (LinkComputerImpl.filteredPi;
 * CodeLaser/maddi-mod#192).
 * <p>
 * Default since 2026-12-21 (Bart); opt-out NOPARAMLOCAL. One local per parameter, made once per runtime.
 */
public final class ParameterLocals {

    public static final boolean ON = System.getenv("NOPARAMLOCAL") == null;

    /*
     Translating a lambda or an anonymous class copies its type, even when nothing in it changes (the type refers to
     itself), and the copy has none of the analysis of the original: a parameter the lambda modifies ('h ->
     h.check(args)') was then unmodified in a method that reassigns another parameter. They keep their original;
     their bodies are prepared and linked on their own. A Java lambda or anonymous class cannot capture a reassigned
     parameter (it is not effectively final); where a language allows it, the body keeps reading the parameter.
     Gate PARAMLOCALCOPIESLAMBDA: the copy.
     */
    private static final boolean COPIES_LAMBDA = System.getenv("PARAMLOCALCOPIESLAMBDA") != null;

    private static final TranslationMap.PostTranslationHandler KEEP_LAMBDA = new TranslationMap.PostTranslationHandler() {
        @Override
        @SuppressWarnings("unchecked")
        public <T extends Element> T handle(T original, T translation) {
            if (original instanceof Lambda) return original;
            if (original instanceof ConstructorCall cc && cc.anonymousClass() != null
                && translation instanceof ConstructorCall tcc && sameElements(cc.parameterExpressions(),
                    tcc.parameterExpressions()) && cc.object() == tcc.object()) {
                return original;
            }
            return translation;
        }

        /*
         A statement in an expression is an arm of a switch: 'case A -> { p = f(p); yield p; }', 'case B -> throw new
         X(p)'. It is prepared and linked as a statement, translating its own expressions; a copy has no variable data,
         and the method's analysis ended in a NullPointerException. An arm that is an expression is linked as one.
         */
        @Override
        public <T extends Element> List<T> handle(T original, List<T> translation) {
            return original instanceof Statement && !(original instanceof ExpressionAsStatement) ? List.of(original)
                    : translation;
        }
    };

    private static boolean sameElements(java.util.List<Expression> a, java.util.List<Expression> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (a.get(i) != b.get(i)) return false;
        }
        return true;
    }

    private ParameterLocals() {
    }

    private record Made(MethodInfo methodInfo, Map<ParameterInfo, LocalVariable> locals, TranslationMap translation) {
    }

    /** the reassigned parameters of the method and their locals, in parameter order; empty when none or gate off */
    public static Map<ParameterInfo, LocalVariable> locals(Runtime runtime, MethodInfo methodInfo) {
        Made made = made(runtime, methodInfo);
        return made == null ? Map.of() : made.locals();
    }

    /** parameter → local for the body's expressions; null when there is nothing to translate */
    public static TranslationMap translation(Runtime runtime, MethodInfo methodInfo) {
        Made made = made(runtime, methodInfo);
        return made == null ? null : made.translation();
    }

    private static Made made(Runtime runtime, MethodInfo methodInfo) {
        if (!ON || methodInfo == null || methodInfo.parameters().isEmpty() || methodInfo.methodBody() == null
            || methodInfo.methodBody().isEmpty()) {
            return null;
        }
        Made made = made(runtime.modelLocal(ParameterLocals.class, ConcurrentHashMap::new), runtime, methodInfo);
        return made.locals().isEmpty() ? null : made;
    }

    /*
     The runtime outlives a re-parse, and the method of the new parse equals that of the old one, by name: after an edit
     that removed 'p = f(p)', p kept its local (TestPrepAfterRemoval). What was made for another object is replaced; the
     old key goes too, it would keep the previous generation reachable.
     */
    private static Made made(Map<MethodInfo, Made> all, Runtime runtime, MethodInfo methodInfo) {
        Made known = all.get(methodInfo);
        if (known != null && known.methodInfo() == methodInfo) return known;
        Made made = make(runtime, methodInfo);
        synchronized (all) {
            Made raced = all.get(methodInfo);
            if (raced != null && raced.methodInfo() == methodInfo) return raced;
            all.remove(methodInfo);
            all.put(methodInfo, made);
            return made;
        }
    }

    private static Made make(Runtime runtime, MethodInfo methodInfo) {
        java.util.Set<ParameterInfo> assigned = new java.util.HashSet<>();
        methodInfo.methodBody().visit(e -> {
            if (e instanceof Assignment a && a.variableTarget() instanceof ParameterInfo pi
                && pi.methodInfo() == methodInfo) {
                assigned.add(pi);
            }
            // handed on by reference to a method that may assign it: reassigned as well (#192)
            if (e instanceof MethodCall || e instanceof ConstructorCall) {
                for (Variable v : ByReference.assignedArguments((Expression) e)) {
                    if (v instanceof ParameterInfo pi && pi.methodInfo() == methodInfo) assigned.add(pi);
                }
            }
            return true;
        });
        Map<ParameterInfo, LocalVariable> locals = new LinkedHashMap<>();
        TranslationMap.Builder tmb = runtime.newTranslationMapBuilder();
        if (!COPIES_LAMBDA) tmb.setPostTranslationHandler(KEEP_LAMBDA);
        for (ParameterInfo pi : methodInfo.parameters()) {
            if (!assigned.contains(pi)) continue;
            LocalVariable lv = runtime.newLocalVariable(pi.name(), pi.parameterizedType(), runtime.newEmptyExpression());
            locals.put(pi, lv);
            tmb.put(pi, lv);
        }
        return new Made(methodInfo, java.util.Collections.unmodifiableMap(locals), locals.isEmpty() ? null : tmb.build());
    }
}
