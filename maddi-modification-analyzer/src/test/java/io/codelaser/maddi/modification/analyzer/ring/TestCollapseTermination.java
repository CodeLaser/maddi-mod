/*
 * maddi: a modification analyzer for duplication detection and immutability.
 * Copyright 2020-2026, CodeLaser BV, https://github.com/CodeLaser/maddi
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.codelaser.maddi.modification.analyzer.ring;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.link.impl.LinkComputerImpl;
import io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl;

/**
 * Timefold's DefaultConstructionHeuristicPhase.solve, reduced (convergence-in-call-cycles.adoc, collapse at the
 * export): the termination status, a record of primitives, is stored in a field and must stay unmodified. It does
 * not: {@code Status.regular(scope.nextIndex())} copies an int of the scope into the record, the engine links
 * {@code status.stepCount ← scope.next} and derives {@code scope ≈ status}, and {@code scope.end()} modifies the
 * status over it. With or without collapse at the export (NOCOLLAPSEEXPORT). Fixed by the default rule of CodeLaser/maddi-mod#174 (NOPRIMITIVESHARES turns it off).
 */
public class TestCollapseTermination extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            class X {
                record Status(boolean terminated, boolean early, int stepCount) {
                    static Status NOT = new Status(false, false, -1);
                    static Status early(int n) { return new Status(true, true, n); }
                    static Status regular(int n) { return new Status(true, false, n); }
                }
                static class Scope { int next; int nextIndex() { return next; } void end() { next++; } }
                static Status translate(Scope scope, Status early, boolean more) {
                    if (early == null || !more) return Status.regular(scope.nextIndex());
                    return early;
                }
                private Status status = Status.NOT;
                void solve(Scope scope, int max) {
                    status = Status.NOT;
                    Status early = null;
                    for (int i = 0; i < max; i++) {
                        scope.end();
                        if (i > 3) { early = Status.early(scope.nextIndex()); break; }
                    }
                    status = translate(scope, early, max > 2);
                    scope.end();
                }
                Status getStatus() { return status; }
            }
            """;

    @AfterEach
    public void restore() {
        LinkComputerImpl.PRIMITIVE_SHARES = System.getenv("NOPRIMITIVESHARES") == null;
        io.codelaser.maddi.modification.common.util.Culprits.ENABLED = System.getenv("CULPRITS") != null;
    }

    @Test
    public void test() {
        LinkComputerImpl.PRIMITIVE_SHARES = true;
        io.codelaser.maddi.modification.common.util.Culprits.ENABLED = true;
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(true).build()).analyze(ao);
        MethodInfo solve = X.findUniqueMethod("solve", 2);
        FieldInfo status = X.getFieldByName("status", true);
        // today: [0:scope*.next→this.status*.stepCount,0:scope*≈this.status*,0:scope*≈oc:5-45,0:scope*≈oc:6-47, -] --> -
        System.out.println("SOLVE " + solve.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                MethodLinkedVariablesImpl.class));
        System.out.println("CULPRIT " + status.analysis().getOrNull(io.codelaser.maddi.cst.impl.analysis.PropertyImpl.MODIFIED_CULPRIT,
                io.codelaser.maddi.cst.impl.analysis.ValueImpl.CulpritImpl.class));
        assertEquals(true, status.isUnmodified());
    }
    @Language("java")
    private static final String INPUT2 = """
            package a.b;
            class Y {
                record Status(boolean terminated, boolean early, int stepCount) {
                    static Status NOT = new Status(false, false, -1);
                    static Status early(int n) { return new Status(true, true, n); }
                    static Status regular(int n) { return new Status(true, false, n); }
                }
                static class Step { final Phase phase; int stepIndex; Step(Phase p) { phase = p; } int getStepIndex() { return stepIndex; } }
                static class Phase {
                    Step lastCompleted; int count;
                    int getNextStepIndex() { return lastCompleted.getStepIndex() + 1; }
                    void setLastCompleted(Step s) { lastCompleted = s; }
                    void ended() { count++; }
                }
                static abstract class Base {
                    protected static Status translate(Phase phase, Status early, boolean more) {
                        if (early == null || !more) return Status.regular(phase.getNextStepIndex());
                        return early;
                    }
                }
                static class Impl extends Base {
                    private Status status = Status.NOT;
                    void phaseEnded(Phase phase) { phase.ended(); }
                    void solve(Phase phase, int max) {
                        Status early = null;
                        for (int i = 0; i < max; i++) {
                            Step step = new Step(phase);
                            if (i > 5) { early = Status.early(phase.getNextStepIndex()); break; }
                            phase.setLastCompleted(step);
                            if (i > 3) { early = Status.regular(phase.getNextStepIndex()); break; }
                        }
                        status = translate(phase, early, max > 2);
                        phaseEnded(phase);
                    }
                    Status getStatus() { return status; }
                }
            }
            """;

    @Test
    public void timefoldShape() {
        LinkComputerImpl.PRIMITIVE_SHARES = true;
        io.codelaser.maddi.modification.common.util.Culprits.ENABLED = true;
        TypeInfo Y = javaInspector.parse("a.b.Y", INPUT2);
        List<Info> ao = prepWork(Y);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(true).build()).analyze(ao);
        TypeInfo impl = Y.findSubType("Impl");
        MethodInfo solve = impl.findUniqueMethod("solve", 2);
        FieldInfo status = impl.getFieldByName("status", true);
        System.out.println("SOLVE2 " + solve.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                MethodLinkedVariablesImpl.class));
        System.out.println("CULPRIT2 " + status.analysis().getOrNull(io.codelaser.maddi.cst.impl.analysis.PropertyImpl.MODIFIED_CULPRIT,
                io.codelaser.maddi.cst.impl.analysis.ValueImpl.CulpritImpl.class));
        assertEquals(true, status.isUnmodified());
    }
}
