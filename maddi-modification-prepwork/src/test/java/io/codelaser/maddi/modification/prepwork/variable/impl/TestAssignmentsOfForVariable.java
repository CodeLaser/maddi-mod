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

package io.codelaser.maddi.modification.prepwork.variable.impl;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class TestAssignmentsOfForVariable {

    @DisplayName("for (int i = 0; i < n; i++) { if (..) i += 2; }: the update i++ is added before the assignment in the body")
    @Test
    public void updateBeforeBody() {
        Assignments declared = Assignments.newAssignment(List.of("1+E"), new Assignments("1+E"));
        Assignments updated = Assignments.newAssignment(List.of("1:E"), declared);
        Assignments i = Assignments.newAssignment(List.of("1.0.1.0.0"), updated);
        assertTrue(i.between("1.0.1.0.0", "1.0.1.0.0~"), "the statement i += 2 assigns i: " + i);
        assertTrue(i.between("1.0.0", "1.0.1~"), "the body of the loop assigns i: " + i);
        assertTrue(i.contains("1.0.1.0.0"), "i += 2 is one of the assignments: " + i);
        assertFalse(i.between("1.0.0", "1.0.0~"), "the first statement of the body does not assign i: " + i);
    }
}
