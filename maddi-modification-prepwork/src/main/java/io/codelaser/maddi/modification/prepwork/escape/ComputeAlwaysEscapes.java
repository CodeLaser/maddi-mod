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

package io.codelaser.maddi.modification.prepwork.escape;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import io.codelaser.maddi.cst.api.expression.ConstructorCall;
import io.codelaser.maddi.cst.api.expression.Expression;
import io.codelaser.maddi.cst.api.expression.Lambda;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.statement.*;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;


public class ComputeAlwaysEscapes {

    /*
    How control can leave a statement (subtree):
     - fallsThrough: it can complete normally, reaching the point right after it;
     - breaksOut:    it can execute a 'break' that targets the nearest enclosing loop or switch;
     - breakLabels:  the labels L for which it can execute a 'break L' that leaves it;
     - continueLabels: the labels L for which it can execute a 'continue L' that leaves it, to the loop with that label.
    A statement "always escapes" (return/throw, or an infinite loop) exactly when it can do none of these.

    These facts are independent: '{ if(c) break; return x; }' never falls through yet can break out. A single
    ordinal lattice cannot represent that, which is why a 'break' followed by an unconditional escape used to hide
    the break from the enclosing loop.
     */
    private record Flow(boolean fallsThrough, boolean breaksOut, Set<String> breakLabels,
                        Set<String> continueLabels) {
        static final Flow ESCAPES = new Flow(false, false, Set.of(), Set.of());
        static final Flow FALLS_THROUGH = new Flow(true, false, Set.of(), Set.of());
        static final Flow BREAKS = new Flow(false, true, Set.of(), Set.of());

        boolean alwaysEscapes() {
            return !fallsThrough && !breaksOut && breakLabels.isEmpty() && continueLabels.isEmpty();
        }

        Flow union(Flow other) {
            return new Flow(fallsThrough || other.fallsThrough, breaksOut || other.breaksOut,
                    union(breakLabels, other.breakLabels), union(continueLabels, other.continueLabels));
        }

        // the flow of a statement with this label: a 'break label' inside it goes to the point right after it; a
        // 'continue label' stays in it, for the next iteration
        Flow labelled(String label) {
            if (!breakLabels.contains(label) && !continueLabels.contains(label)) return this;
            return new Flow(fallsThrough || breakLabels.contains(label), breaksOut,
                    without(breakLabels, label), without(continueLabels, label));
        }

        private static Set<String> without(Set<String> labels, String label) {
            return labels.stream().filter(l -> !l.equals(label)).collect(Collectors.toUnmodifiableSet());
        }

        static Set<String> union(Set<String> s1, Set<String> s2) {
            if (s1.isEmpty()) return s2;
            if (s2.isEmpty()) return s1;
            return Stream.concat(s1.stream(), s2.stream()).collect(Collectors.toUnmodifiableSet());
        }
    }

    public static void go(MethodInfo methodInfo) {
        alwaysEscapes(methodInfo.methodBody());
    }

    public static void go(Block methodBody) {
        alwaysEscapes(methodBody);
    }

    private static void alwaysEscapes(Expression expression) {
        if (expression != null) {
            expression.visit(e -> {
                if (e instanceof Lambda lambda) {
                    alwaysEscapes(lambda.methodBody());
                } else if (e instanceof ConstructorCall cc && cc.anonymousClass() != null) {
                    cc.anonymousClass().methodStream().forEach(ComputeAlwaysEscapes::go);
                }
                return true;
            });
        }
    }

    private static Flow alwaysEscapes(Statement statement) {
        if (statement instanceof EmptyStatement) return Flow.FALLS_THROUGH;

        alwaysEscapes(statement.expression());
        Flow flow;
        if (statement instanceof Block block) {
            flow = sequence(block.statements());
        } else if (statement instanceof ThrowStatement || statement instanceof ReturnStatement) {
            flow = Flow.ESCAPES;
        } else if (statement instanceof BreakStatement bs) {
            flow = bs.goToLabel() == null ? Flow.BREAKS : new Flow(false, false, Set.of(bs.goToLabel()), Set.of());
        } else if (statement instanceof ContinueStatement cs && cs.goToLabel() != null) {
            flow = new Flow(false, false, Set.of(), Set.of(cs.goToLabel()));
        } else if (statement instanceof IfElseStatement ifElse) {
            // the if takes either branch, so its outcomes are the union of the two branches' outcomes
            flow = alwaysEscapes(ifElse.block()).union(alwaysEscapes(ifElse.elseBlock()));
        } else if (statement instanceof LoopStatement loop) {
            Flow body = alwaysEscapes(loop.block());
            // a 'break' in the body leaves THIS loop, so the body's breaks are consumed here. An infinite loop
            // ('while(true)', 'for(;;)') completes normally only via such a break; any other loop can also complete
            // by its condition turning false.
            boolean infinite = loop.expression().isBoolValueTrue();
            flow = new Flow(infinite ? body.breaksOut() : true, false, body.breakLabels(), body.continueLabels());
        } else if (statement instanceof TryStatement ts) {
            flow = tryFlow(ts);
        } else if (statement instanceof SwitchStatementNewStyle newStyle) {
            flow = switchNewStyle(newStyle);
        } else if (statement instanceof SwitchStatementOldStyle oldStyle) {
            flow = switchOldStyle(oldStyle);
        } else if (statement instanceof SynchronizedStatement sync) {
            flow = alwaysEscapes(sync.block());
        } else if (statement instanceof FixedStatement fixed) {
            // C#'s fixed (maddi#239): its declaration, then its body, once
            fixed.declaration().localVariableStream().forEach(lv -> alwaysEscapes(lv.assignmentExpression()));
            flow = alwaysEscapes(fixed.block());
        } else {
            if (statement instanceof ExplicitConstructorInvocation eci) {
                eci.parameterExpressions().forEach(ComputeAlwaysEscapes::alwaysEscapes);
            } else if (statement instanceof LocalVariableCreation lvc) {
                lvc.localVariableStream().forEach(lv -> alwaysEscapes(lv.assignmentExpression()));
            }
            // includes 'continue' without a label: it does not escape the method and does not break out of a loop
            flow = Flow.FALLS_THROUGH;
        }

        return mark(statement, statement.label() == null ? flow : flow.labelled(statement.label()));
    }

    private static Flow mark(Statement statement, Flow flow) {
        if (flow.alwaysEscapes() && !statement.analysis().haveAnalyzedValueFor(PropertyImpl.ALWAYS_ESCAPES)) {
            statement.analysis().set(PropertyImpl.ALWAYS_ESCAPES, ValueImpl.BoolImpl.TRUE);
        }
        return flow;
    }

    // statements run in order; a statement is reached only if all before it fall through. The block falls through iff
    // the last reached statement does, and can break out if any reached statement can. (All statements are still
    // visited, to set the flag on nested statements, even where source were to contain unreachable code.)
    private static Flow sequence(List<Statement> statements) {
        return sequence(statements, Set.of());
    }

    // 'entries': positions in the list that can also be reached from elsewhere, whatever the statements before them do
    private static Flow sequence(List<Statement> statements, Set<Integer> entries) {
        boolean fallsThrough = true;
        boolean breaksOut = false;
        Set<String> breakLabels = Set.of();
        Set<String> continueLabels = Set.of();
        for (int i = 0; i < statements.size(); i++) {
            Flow f = alwaysEscapes(statements.get(i));
            if (fallsThrough || entries.contains(i)) {
                breaksOut = breaksOut || f.breaksOut();
                breakLabels = Flow.union(breakLabels, f.breakLabels());
                continueLabels = Flow.union(continueLabels, f.continueLabels());
                fallsThrough = f.fallsThrough();
            }
        }
        return new Flow(fallsThrough, breaksOut, breakLabels, continueLabels);
    }

    private static Flow tryFlow(TryStatement ts) {
        Flow main = alwaysEscapes(ts.block());
        // the try completes normally if the main block or any catch block does; it escapes only if all of them do
        Flow mainAndCatch = ts.catchClauses().stream()
                .map(cc -> alwaysEscapes(cc.block()))
                .reduce(main, Flow::union);
        Flow fin = alwaysEscapes(ts.finallyBlock());
        if (!fin.fallsThrough()) {
            // the finally always runs; if it never falls through, it determines the try's outcome outright
            return fin;
        }
        // the finally completes normally: the try's outcome is main/catch, plus any break the finally itself adds
        return new Flow(mainAndCatch.fallsThrough(), mainAndCatch.breaksOut() || fin.breaksOut(),
                Flow.union(mainAndCatch.breakLabels(), fin.breakLabels()),
                Flow.union(mainAndCatch.continueLabels(), fin.continueLabels()));
    }

    private static Flow switchNewStyle(SwitchStatementNewStyle newStyle) {
        // without a 'default' an unmatched selector falls straight through (we do not prove enum/sealed exhaustiveness)
        boolean canFallThrough = !hasDefault(newStyle.entries().stream().flatMap(e -> e.conditions().stream()).toList());
        Set<String> breakLabels = Set.of();
        Set<String> continueLabels = Set.of();
        for (SwitchEntry entry : newStyle.entries()) {
            Flow f = alwaysEscapes(entry.statement());
            // a 'break' inside an arm leaves the switch (it completes normally), as does an arm that falls through
            if (f.fallsThrough() || f.breaksOut()) canFallThrough = true;
            breakLabels = Flow.union(breakLabels, f.breakLabels());
            continueLabels = Flow.union(continueLabels, f.continueLabels());
        }
        // a switch consumes the unlabelled breaks of its arms
        return new Flow(canFallThrough, false, breakLabels, continueLabels);
    }

    private static Flow switchOldStyle(SwitchStatementOldStyle oldStyle) {
        boolean hasDefault = oldStyle.switchLabels().stream().anyMatch(l -> l.literal().isEmpty());
        // the selector jumps to any label, so the statement after a label is reached even when the case before it
        // returns; a label with no statement after it, 'default: }', goes straight to the end of the switch
        Set<Integer> starts = oldStyle.switchLabels().stream()
                .map(SwitchStatementOldStyle.SwitchLabel::startFromPosition).collect(Collectors.toSet());
        List<Statement> statements = oldStyle.block().statements();
        Flow cases = sequence(statements, starts);
        boolean labelAtEnd = starts.stream().anyMatch(start -> start >= statements.size());
        Flow body = mark(oldStyle.block(), labelAtEnd ? cases.union(Flow.FALLS_THROUGH) : cases);
        // a 'break' inside the switch leaves the switch (it completes normally); the body falling off its end, or no
        // 'default' for an unmatched selector, also lets the switch complete
        boolean canFallThrough = !hasDefault || body.fallsThrough() || body.breaksOut();
        // a switch consumes the unlabelled breaks of its cases
        return new Flow(canFallThrough, false, body.breakLabels(), body.continueLabels());
    }

    private static boolean hasDefault(List<Expression> conditions) {
        return conditions.stream().anyMatch(Expression::isEmpty);
    }
}
