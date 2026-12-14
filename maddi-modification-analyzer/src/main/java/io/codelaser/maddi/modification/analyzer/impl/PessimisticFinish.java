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
package io.codelaser.maddi.modification.analyzer.impl;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.codelaser.maddi.cst.api.analysis.Property;
import io.codelaser.maddi.cst.api.analysis.PropertyValueMap;
import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.statement.Block;
import io.codelaser.maddi.cst.api.statement.Statement;
import io.codelaser.maddi.cst.api.variable.FieldReference;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.cst.impl.analysis.ConsumptionEdgeRecorder;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.shadow.ShadowModificationPass;
import io.codelaser.maddi.modification.prepwork.variable.VariableData;
import io.codelaser.maddi.modification.prepwork.variable.VariableInfo;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;

/**
 * The finishing step of a run cut short by a cap (docs/design/pessimistic-finish.md): the verdicts of the elements
 * that are not provably final go to their weak end, and so does every verdict still undecided. A coarser analysis
 * may give weaker verdicts, never a wrong unmodified. Gate {@code NOPESSIMISTICFINISH}.
 */
final class PessimisticFinish {
    private static final Logger LOGGER = LoggerFactory.getLogger(PessimisticFinish.class);
    static final boolean DISABLED = System.getenv("NOPESSIMISTICFINISH") != null;

    private static final Value FALSE = ValueImpl.BoolImpl.FALSE;
    private static final Value DEPENDENT = ValueImpl.IndependentImpl.DEPENDENT;
    private static final Value MUTABLE = ValueImpl.ImmutableImpl.MUTABLE;
    private static final Set<String> EVENTUAL_KEYS = Set.of(
            PropertyImpl.EVENTUAL_METHOD.key(),
            PropertyImpl.EVENTUALLY_NON_MODIFYING_METHOD.key(),
            PropertyImpl.EVENTUALLY_UNMODIFIED_PARAMETER.key(),
            PropertyImpl.EVENTUALLY_IMMUTABLE_TYPE.key());

    private PessimisticFinish() {
    }

    record Result(int unsettled, int reachabilityRounds, int weakened, int undecided) {
    }

    /**
     * @param all        every element is unsettled (a pass the clock does not cover: ownership, nullability)
     * @param tracker    the clock of the run; null with {@code all}
     * @param contracted a declared contract decides this element's value: not the analyzer's to weaken
     * @param shadowPass a fresh reachability pass, when modification is decided by reachability; else null
     */
    static Result go(List<Info> analysisOrder, boolean all, SettledTracker tracker, Predicate<Info> contracted,
                     Supplier<ShadowModificationPass> shadowPass, Set<Info> onceFalse) {
        Set<Info> order = new HashSet<>(analysisOrder);
        Set<Info> unsettled;
        if (all || tracker == null) {
            unsettled = order;
        } else {
            tracker.baseline(analysisOrder);
            unsettled = tracker.unsettled(analysisOrder, ConsumptionEdgeRecorder.edgesSnapshot());
        }
        int[] weakened = {0};
        String explain = System.getenv("PFEXPLAIN");
        if (explain != null && tracker != null) {
            for (Info info : analysisOrder) {
                if (info.fullyQualifiedName().contains(explain)) {
                    LOGGER.info("PFEXPLAIN {} unsettled={} {} values {}", info.fullyQualifiedName(),
                            unsettled.contains(info), tracker.explain(info), info.analysis().propertyValueStream()
                                    .filter(pv -> pv.property().key().contains("odif"))
                                    .map(pv -> pv.property().key() + "=" + pv.value()).toList());
                }
            }
        }
        weakenAll(unsettled, contracted, weakened);
        int rounds = 0;
        if (shadowPass != null && unsettled.size() < order.size()) {
            /*
             The reachability pass decides the three modification properties from every method's links: a global
             function, so no consumer edge stands for it. On the current state, with every unsettled element's own
             nodes and every field it can come to name as extra seeds, its reach holds every node any completion of
             the run can reach; a settled node inside it that is not yet modified is weakened, and what consumed it is
             unsettled in turn. Repeat until a round weakens nothing.
             */
            while (true) {
                rounds++;
                ShadowModificationPass pass = shadowPass.get();
                Set<Object> frontierIncomplete = pass.go(analysisOrder).frontierIncomplete();
                Set<Object> extra = extraSeeds(unsettled, tracker == null ? Map.of() : tracker.inputs, order);
                Set<Object> reached = pass.reachedWith(extra, false);
                Set<Object> reachedStructural = pass.reachedWith(extra, true);
                Set<Info> moved = new HashSet<>();
                for (Info info : analysisOrder) {
                    if (unsettled.contains(info)) continue;
                    ownNodes(info, node -> {
                        if (contracted.test(node)) return;
                        int n = 0;
                        /*
                         Not every value of the three is the pass's function of the graph. A node with an incomplete
                         frontier keeps what the fixpoint had when the first round froze it, and a node that oscillated
                         over the rounds settles at FALSE (#137): both depend on the run's history, which a capped run
                         does not share with the full one. Their TRUE goes.
                         */
                        boolean historic = frontierIncomplete.contains(node) || onceFalse.contains(node);
                        if (explain != null && node.fullyQualifiedName().contains(explain)) {
                            LOGGER.info("PFEXPLAIN round {} reached={} structural={} frontierIncomplete={} "
                                        + "onceFalse={} extra={}", node.fullyQualifiedName(),
                                    reached.contains(node), reachedStructural.contains(node),
                                    frontierIncomplete.contains(node), onceFalse.contains(node), extra.contains(node));
                        }
                        if (reached.contains(node) || historic) n += force(node.analysis(), deep(node), FALSE);
                        if (reachedStructural.contains(node) || historic) n += force(node.analysis(), structural(node), FALSE);
                        if (n > 0) {
                            weakened[0] += n;
                            moved.add(info);
                        }
                    });
                }
                if (moved.isEmpty()) break;
                Set<Info> more = SettledTracker.closeOverConsumers(moved,
                        tracker == null ? Map.of() : tracker.consumers, order);
                more.addAll(moved);
                more.removeAll(unsettled);
                weakenAll(more, contracted, weakened);
                unsettled = new HashSet<>(unsettled);
                unsettled.addAll(more);
            }
        }
        int[] undecided = {0};
        for (Info info : analysisOrder) {
            ownNodes(info, member -> {
                if (!contracted.test(member)) undecided[0] += decideUndecided(member);
            });
        }
        if (explain != null) {
            for (Info info : analysisOrder) {
                if (info.fullyQualifiedName().contains(explain)) {
                    LOGGER.info("PFEXPLAIN final {} unsettled={} values {}", info.fullyQualifiedName(),
                            unsettled.contains(info), info.analysis().propertyValueStream()
                                    .filter(pv -> pv.property().key().contains("odif"))
                                    .map(pv -> pv.property().key() + "=" + pv.value()).toList());
                }
            }
        }
        Result result = new Result(unsettled.size(), rounds, weakened[0], undecided[0]);
        LOGGER.info("Pessimistic finish: {} unsettled element(s) of {}, {} reachability round(s), {} value(s) "
                    + "weakened, {} undecided value(s) decided weak", result.unsettled(), analysisOrder.size(),
                result.reachabilityRounds(), result.weakened(), result.undecided());
        return result;
    }

    private static void weakenAll(Set<Info> elements, Predicate<Info> contracted, int[] weakened) {
        for (Info info : elements) {
            ownNodes(info, member -> {
                if (!contracted.test(member)) weakened[0] += weaken(member);
            });
        }
    }

    // an element and the infos whose values are its own: a method's parameters
    private static void ownNodes(Info info, Consumer<Info> consumer) {
        consumer.accept(info);
        if (info instanceof MethodInfo mi) mi.parameters().forEach(consumer);
    }

    private static Property deep(Info info) {
        return switch (info) {
            case MethodInfo _ -> PropertyImpl.NON_MODIFYING_METHOD;
            case ParameterInfo _ -> PropertyImpl.UNMODIFIED_PARAMETER;
            case FieldInfo _ -> PropertyImpl.UNMODIFIED_FIELD;
            default -> null;
        };
    }

    private static Property structural(Info info) {
        return switch (info) {
            case MethodInfo _ -> PropertyImpl.STRUCTURALLY_NON_MODIFYING_METHOD;
            case ParameterInfo _ -> PropertyImpl.STRUCTURALLY_UNMODIFIED_PARAMETER;
            case FieldInfo _ -> PropertyImpl.STRUCTURALLY_UNMODIFIED_FIELD;
            default -> null;
        };
    }

    /*
     What an unsettled element can come to modify: its own nodes, and every field its links can come to name. A
     method's links name the variables of its body and those of the summaries it reads; a settled method's summary is
     final and names only variables of its own statements, so the fields of the statements of the method itself and of
     every method it consumed bound them. Fields it consumed directly count too.
     */
    private static Set<Object> extraSeeds(Set<Info> unsettled, Map<Info, Set<Info>> inputs, Set<Info> order) {
        Set<Object> extra = new HashSet<>();
        Set<MethodInfo> scanned = new HashSet<>();
        for (Info info : unsettled) {
            ownNodes(info, extra::add);
            if (info instanceof MethodInfo mi) fieldsOf(mi, scanned, extra);
            for (Info input : inputs.getOrDefault(info, Set.of())) {
                Info in = SettledTracker.normalize(input);
                if (in instanceof FieldInfo fi) extra.add(fi);
                else if (in instanceof MethodInfo m) fieldsOf(m, scanned, extra);
            }
        }
        extra.removeIf(o -> o instanceof FieldInfo fi && !order.contains(fi));
        return extra;
    }

    private static void fieldsOf(MethodInfo mi, Set<MethodInfo> scanned, Set<Object> out) {
        if (!scanned.add(mi)) return;
        Block body = mi.methodBody();
        if (body != null) fieldsOf(body, out);
        // an abstract method's summary is the union over its implementations'
        Value.SetOfMethodInfo implementations = mi.analysis().getOrDefault(PropertyImpl.IMPLEMENTATIONS,
                ValueImpl.SetOfMethodInfoImpl.EMPTY);
        for (MethodInfo implementation : implementations.methodInfoSet()) fieldsOf(implementation, scanned, out);
    }

    private static void fieldsOf(Block block, Set<Object> out) {
        for (Statement statement : block.statements()) {
            statement.subBlockStream().forEach(sb -> fieldsOf(sb, out));
            VariableData vd = VariableDataImpl.of(statement);
            if (vd == null) continue;
            for (String name : vd.knownVariableNames()) {
                VariableInfo vi = vd.variableInfo(name);
                if (vi == null) continue;
                fields(vi.variable(), out);
                vi.linkedVariablesOrEmpty().stream().forEach(link -> {
                    fields(link.from(), out);
                    fields(link.to(), out);
                });
            }
        }
    }

    private static void fields(Variable variable, Set<Object> out) {
        if (variable == null) return;
        variable.variableStreamDescendIntoScope().forEach(v -> {
            if (v instanceof FieldReference fr) out.add(fr.fieldInfo());
        });
    }

    private static int weaken(Info info) {
        PropertyValueMap map = info.analysis();
        int n = 0;
        switch (info) {
            case MethodInfo _ -> {
                n += force(map, PropertyImpl.NON_MODIFYING_METHOD, FALSE);
                n += force(map, PropertyImpl.STRUCTURALLY_NON_MODIFYING_METHOD, FALSE);
                n += force(map, PropertyImpl.INDEPENDENT_METHOD, DEPENDENT);
                n += force(map, PropertyImpl.IMMUTABLE_METHOD, MUTABLE);
                n += removeEventual(map);
            }
            case ParameterInfo _ -> {
                n += force(map, PropertyImpl.UNMODIFIED_PARAMETER, FALSE);
                n += force(map, PropertyImpl.STRUCTURALLY_UNMODIFIED_PARAMETER, FALSE);
                n += force(map, PropertyImpl.INDEPENDENT_PARAMETER, DEPENDENT);
                n += force(map, PropertyImpl.IMMUTABLE_PARAMETER, MUTABLE);
                n += removeEventual(map);
            }
            case FieldInfo _ -> {
                n += force(map, PropertyImpl.UNMODIFIED_FIELD, FALSE);
                n += force(map, PropertyImpl.STRUCTURALLY_UNMODIFIED_FIELD, FALSE);
                n += force(map, PropertyImpl.INDEPENDENT_FIELD, DEPENDENT);
                n += force(map, PropertyImpl.IMMUTABLE_FIELD, MUTABLE);
            }
            case TypeInfo _ -> {
                n += force(map, PropertyImpl.IMMUTABLE_TYPE, MUTABLE);
                n += force(map, PropertyImpl.INDEPENDENT_TYPE, DEPENDENT);
                n += removeEventual(map);
            }
            default -> {
            }
        }
        return n;
    }

    private static int decideUndecided(Info info) {
        PropertyValueMap map = info.analysis();
        return switch (info) {
            case MethodInfo _ -> ifAbsent(map, PropertyImpl.NON_MODIFYING_METHOD, FALSE)
                                 + ifAbsent(map, PropertyImpl.INDEPENDENT_METHOD, DEPENDENT);
            case ParameterInfo _ -> ifAbsent(map, PropertyImpl.UNMODIFIED_PARAMETER, FALSE)
                                    + ifAbsent(map, PropertyImpl.INDEPENDENT_PARAMETER, DEPENDENT);
            case FieldInfo _ -> ifAbsent(map, PropertyImpl.UNMODIFIED_FIELD, FALSE)
                                + ifAbsent(map, PropertyImpl.INDEPENDENT_FIELD, DEPENDENT);
            case TypeInfo _ -> ifAbsent(map, PropertyImpl.IMMUTABLE_TYPE, MUTABLE)
                               + ifAbsent(map, PropertyImpl.INDEPENDENT_TYPE, DEPENDENT);
            default -> 0;
        };
    }

    // remove, then set: past the controlled overwrite (which only strengthens) and the MODREACH freeze
    private static int force(PropertyValueMap map, Property property, Value weak) {
        if (property == null) return 0;
        Value now = map.getOrNull(property, Value.class);
        if (weak.equals(now)) return 0;
        map.removeIf(p -> p.key().equals(property.key()));
        map.set(property, weak);
        return 1;
    }

    private static int ifAbsent(PropertyValueMap map, Property property, Value weak) {
        if (map.getOrNull(property, Value.class) != null) return 0;
        map.set(property, weak);
        return 1;
    }

    private static int removeEventual(PropertyValueMap map) {
        int[] n = {0};
        map.removeIf(p -> {
            boolean remove = EVENTUAL_KEYS.contains(p.key());
            if (remove) n[0]++;
            return remove;
        });
        return n[0];
    }
}
