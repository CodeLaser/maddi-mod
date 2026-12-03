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

package io.codelaser.maddi.modification.analyzer.nullability;

import java.util.Set;

import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.variable.Variable;

/**
 * A graph node for a conditional null (CodeLaser/maddi-mod#194 part 2): the method's {@code m.get(p)} is null only
 * when its parameter {@code p} is not one of the constant keys the map is known to hold at that call
 * ({@link ConstantKey} or a {@code static final} field). Seeded where the lookup would have seeded its target, with an
 * edge to that target. For the callee's own verdicts it is just a seed; gap 9 treats it as it treats a parameter:
 * at a call, it lets the null through only when the argument is not a constant in {@code keys}.
 */
record KeyOutside(ParameterInfo parameter, Set<Variable> keys) {
    @Override
    public String toString() {
        return parameter.simpleName() + " not in " + keys;
    }
}
