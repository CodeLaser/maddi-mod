package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.expression.MethodCall;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.common.AnalysisHelper;

/**
 * CodeLaser/maddi-mod#280: a static final constant that is deeply immutable ({@code @Immutable}, not
 * {@code hc = true}) is no link end. Nothing in it can be modified, and sharing it says nothing about two results:
 * everything built from one empty constant was linked to everything else built from it. Reading one is reading a
 * literal. With hidden content it stays a link end: its elements can be modified.
 * <p>
 * Monotone: only what is known before linking counts, so the answer is the same in every iteration. That is an
 * annotation in the hints, of the constant's library type ({@code String}) or of the library method that its
 * initializer calls ({@code List.of()}; {@code List.of(x)} is {@code hc = true}, and as immutable as its type
 * arguments). A type of the sources never counts, whatever the analysis finds.
 */
final class ImmutableConstant {
    /** Gate IMMUTABLECONSTANT (opt-in). */
    private static final boolean ON = Gate.isSet("IMMUTABLECONSTANT");

    private ImmutableConstant() {
    }

    static boolean is(FieldInfo fieldInfo) {
        if (!ON || !fieldInfo.isStatic() || !fieldInfo.isFinal()) return false;
        return knownImmutable(fieldInfo.type())
               || fieldInfo.initializer() instanceof MethodCall mc && immutableResult(mc.methodInfo(), fieldInfo.type());
    }

    private static boolean immutableResult(MethodInfo methodInfo, ParameterizedType type) {
        if (!library(methodInfo.typeInfo())) return false;
        Value.Immutable result = methodInfo.analysis().getOrNull(PropertyImpl.IMMUTABLE_METHOD,
                ValueImpl.ImmutableImpl.class);
        if (result == null) return false;
        if (result.isImmutable()) return true;
        return result.isAtLeastImmutableHC() && !type.parameters().isEmpty() && type.arrays() == 0
               && type.parameters().stream().allMatch(ImmutableConstant::knownImmutable);
    }

    private static boolean knownImmutable(ParameterizedType type) {
        return onlyLibraryTypes(type) && new AnalysisHelper().typeImmutable(type).isImmutable();
    }

    private static boolean onlyLibraryTypes(ParameterizedType type) {
        TypeInfo best = type.bestTypeInfo();
        return best != null && (best.isPrimitiveExcludingVoid() || library(best))
               && type.parameters().stream().allMatch(ImmutableConstant::onlyLibraryTypes);
    }

    private static boolean library(TypeInfo typeInfo) {
        return typeInfo.compilationUnit().externalLibrary();
    }
}
