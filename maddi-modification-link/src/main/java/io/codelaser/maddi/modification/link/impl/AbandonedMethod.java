package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.element.Element;
import io.codelaser.maddi.cst.api.expression.ConstructorCall;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.statement.LocalTypeDeclaration;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;

/**
 * What is still known of a method whose analysis was abandoned ({@code DEGRADED_ANALYSIS_METHOD}: the work ceiling, a
 * crash, no prep data). Without evidence every parameter counts as modified and dependent; but a parameter that the
 * body never mentions is neither, whatever the engine did not get to: Markdig's {@code ProcessEmphasis(processor, ..)}
 * trips the ceiling and never uses {@code processor} (CodeLaser/maddi-mod#285, #239).
 */
public final class AbandonedMethod {
    private static final boolean NO_UNMENTIONED = Gate.isSet("NOUNMENTIONEDPARAMETER");

    private AbandonedMethod() {
    }

    /**
     * True for a parameter of an abandoned source method whose body does not mention it, in a lambda, an anonymous or
     * a local class neither. It speaks for the body only: an override can still modify its own.
     * Not for constructors: a record's compact one assigns its parameters without a mention.
     * Gate NOUNMENTIONEDPARAMETER.
     */
    public static boolean leavesAlone(ParameterInfo pi) {
        if (NO_UNMENTIONED) return false;
        MethodInfo methodInfo = pi.methodInfo();
        return methodInfo.analysis().getOrDefault(PropertyImpl.DEGRADED_ANALYSIS_METHOD, ValueImpl.BoolImpl.FALSE).isTrue()
               && !methodInfo.isConstructor() && !methodInfo.isAbstract()
               && methodInfo.methodBody() != null && !methodInfo.methodBody().isEmpty()
               && !mentions(methodInfo.methodBody(), pi);
    }

    private static boolean mentions(Element element, ParameterInfo pi) {
        boolean[] found = new boolean[1];
        element.visit(e -> {
            if (found[0]) return false;
            if (e.variableStreamDescend().anyMatch(pi::equals)
                // the walk does not enter these
                || e instanceof ConstructorCall cc && cc.anonymousClass() != null && mentions(cc.anonymousClass(), pi)
                || e instanceof LocalTypeDeclaration ltd && mentions(ltd.typeInfo(), pi)) {
                found[0] = true;
            }
            return !found[0];
        });
        return found[0];
    }

    private static boolean mentions(TypeInfo typeInfo, ParameterInfo pi) {
        return typeInfo.recursiveSubTypeStream().anyMatch(t ->
                t.fields().stream().map(FieldInfo::initializer).anyMatch(i -> i != null && mentions(i, pi))
                || t.constructorAndMethodStream().anyMatch(m -> m.methodBody() != null && mentions(m.methodBody(), pi)));
    }
}
