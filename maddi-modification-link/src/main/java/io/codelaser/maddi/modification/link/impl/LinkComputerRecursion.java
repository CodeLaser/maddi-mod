package io.codelaser.maddi.modification.link.impl;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;

interface LinkComputerRecursion {
    void doAnonymousType(TypeInfo typeInfo);

    /** CodeLaser/maddi-mod#158: are the two methods in one call cycle (mutual recursion)? */
    default boolean sameCallCycle(MethodInfo a, MethodInfo b) {
        return false;
    }

    /** see {@link io.codelaser.maddi.modification.link.LinkComputer#setLockComputeDisabled(boolean)} */
    default boolean lockComputeDisabled() {
        return false;
    }

    /**
     * CodeLaser/maddi-mod#127: {@code method} calls itself while its links are being computed. Null in the first
     * round (the call links nothing), the first round's summary in the second.
     */
    default MethodLinkedVariables selfSummary(MethodInfo method) {
        return null;
    }

    /** see {@link io.codelaser.maddi.modification.link.LinkComputer#recordSummaryConsumption} */
    default void recordSummaryConsumption(MethodInfo consumer, MethodInfo consumed) {
        // no-op by default
    }

    MethodLinkedVariables doMethod(MethodInfo methodInfo);

    MethodLinkedVariables recurseMethod(MethodInfo methodInfo);

    MethodLinkedVariables doMethodShallowDoNotWrite(MethodInfo methodInfo);

    /** a callee's summary computed and stored, recorded for LinkComputer#clearWritten (CodeLaser/maddi-mod#171) */
    default boolean writeSummary(MethodInfo methodInfo, MethodLinkedVariables mlv) {
        return io.codelaser.maddi.modification.common.util.TolerantWrite.setAllowControlledOverwrite(
                methodInfo.analysis(), MethodLinkedVariablesImpl.METHOD_LINKS, mlv, methodInfo);
    }

    /** a callee's stored summary, else computed, stored and recorded (CodeLaser/maddi-mod#171) */
    default MethodLinkedVariables getOrCreateSummary(MethodInfo methodInfo) {
        return methodInfo.analysis().getOrCreate(MethodLinkedVariablesImpl.METHOD_LINKS, () -> doMethod(methodInfo));
    }
}
