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
package io.codelaser.maddi.modification.prepwork;

import java.util.*;

import io.codelaser.maddi.cst.api.analysis.Codec;
import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.info.InfoMapView;
import io.codelaser.maddi.cst.api.info.InfoOrder;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.variable.Variable;

/**
 * Per variable of a method's summary that the method modifies, the methods its modification comes from
 * (Util.VARIABLE_CAUSES): the method itself where its own body modifies it (an assignment, a lambda, a parameter's
 * verdict), and otherwise the methods whose verdicts the calls it makes consulted, a source callee replaced by its own
 * causes for the variable it modifies. Not written to a results file: a callee without them counts as the cause of
 * what it modifies, the reading before #224.
 */
public final class VariableCauses implements Value {
    public static final VariableCauses EMPTY = new VariableCauses(Map.of());

    private final Map<Variable, Set<MethodInfo>> causes;

    public VariableCauses(Map<Variable, Set<MethodInfo>> causes) {
        this.causes = causes;
    }

    /** null when nothing is known about the variable */
    public Set<MethodInfo> get(Variable variable) {
        return causes.get(variable);
    }

    public Map<Variable, Set<MethodInfo>> map() {
        return causes;
    }

    @Override
    public boolean isDefault() {
        return causes.isEmpty();
    }

    /*
     Written to the results files: a seeded run reads it for the methods outside the cone, and without it a caller
     takes the callee itself as the cause (the oracle of TestIncrementalFernflower saw ConstExprent.toString's
     modificationCauses differ). A list of [variable, method...] entries, as methodLinks writes its variables.
     */
    @Override
    public Codec.EncodedValue encode(Codec codec, Codec.Context context) {
        if (causes.isEmpty()) return null;
        List<Codec.EncodedValue> list = new ArrayList<>();
        causes.keySet().stream().sorted().forEach(v -> {
            List<Codec.EncodedValue> entry = new ArrayList<>();
            entry.add(codec.encodeVariable(context, v));
            causes.get(v).stream().sorted(InfoOrder.INSTANCE)
                    .forEach(mi -> entry.add(codec.encodeMethodInfo(context, mi)));
            list.add(codec.encodeList(context, entry));
        });
        return codec.encodeList(context, list);
    }

    public static Value decode(Codec codec, Codec.Context context, Codec.EncodedValue ev) {
        Map<Variable, Set<MethodInfo>> map = new HashMap<>();
        for (Codec.EncodedValue e : codec.decodeList(context, ev)) {
            List<Codec.EncodedValue> entry = codec.decodeList(context, e);
            Variable v = codec.decodeVariable(context, entry.getFirst());
            Set<MethodInfo> set = new HashSet<>();
            entry.stream().skip(1).forEach(m -> set.add(codec.decodeMethodInfo(context, m)));
            map.put(v, Set.copyOf(set));
        }
        return new VariableCauses(Map.copyOf(map));
    }

    @Override
    public boolean overwriteAllowed(Value newValue) {
        return true;
    }

    @Override
    public Value rewire(InfoMapView infoMap) {
        Map<Variable, Set<MethodInfo>> map = new HashMap<>();
        causes.forEach((v, set) -> {
            Set<MethodInfo> s = new HashSet<>();
            set.forEach(mi -> s.add(infoMap.methodInfo(mi)));
            map.put(v.rewire(infoMap), Set.copyOf(s));
        });
        return new VariableCauses(Map.copyOf(map));
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof VariableCauses vc && causes.equals(vc.causes);
    }

    @Override
    public int hashCode() {
        return causes.hashCode();
    }

    @Override
    public String toString() {
        return "VariableCauses" + causes;
    }
}
