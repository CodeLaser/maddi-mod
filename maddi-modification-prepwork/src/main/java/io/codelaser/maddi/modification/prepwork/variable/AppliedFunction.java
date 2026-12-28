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

package io.codelaser.maddi.modification.prepwork.variable;

import java.util.List;

import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.variable.Variable;

/**
 * The application of a function that is a parameter of the method, 'c.accept(this.t)': the target of a link
 * 'c ↗ $_afi'. For the analyzer, which cannot see the link module's own variables.
 */
public interface AppliedFunction extends Variable {

    ParameterInfo sourceOfFunctionalInterface();

    /** the links of the arguments, each with the argument as its primary; those without links or primary are left out, so an index
     *  is not the argument's position */
    List<Links> linksOfArguments();
}
