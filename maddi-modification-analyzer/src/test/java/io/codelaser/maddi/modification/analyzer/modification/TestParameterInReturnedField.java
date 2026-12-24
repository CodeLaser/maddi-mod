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

package io.codelaser.maddi.modification.analyzer.modification;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * A static factory that writes its parameter into a field of the new object stores it as a constructor does: whoever
 * modifies the field modifies the argument. From vavr's {@code ConcatIterator.Cell}: {@code of(it)} and
 * {@code append(it)} came out unmodified, while {@code advance} moves the very iterator they were given
 * (ShadowModificationPass.returnedFieldEdges, gate NORETURNEDFIELD). The label that nothing modifies stays unmodified.
 */
public class TestParameterInReturnedField extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            public class X {
                static final class Counter { int count; void inc() { count++; } int get() { return count; } }
                static final class Cell {
                    Counter it;
                    Counter label;
                    Cell next;
                    static Cell of(Counter it, Counter label) {
                        Cell cell = new Cell();
                        cell.it = it;
                        cell.label = label;
                        return cell;
                    }
                    Cell append(Counter it, Counter label) {
                        Cell cell = of(it, label);
                        next = cell;
                        return cell;
                    }
                }
                static final class Queue {
                    private Counter curr;
                    private Cell tail;
                    private Cell last;
                    void append(Counter it, Counter label) {
                        if (tail == null) { tail = last = Cell.of(it, label); } else { last = last.append(it, label); }
                    }
                    int advance() {
                        curr = tail.it;
                        tail = tail.next;
                        curr.inc();
                        return tail.label.get();
                    }
                }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(20)
                .setModificationViaReachability(true).build()).analyze(ao);
        TypeInfo cell = X.findSubType("Cell");
        StringBuilder sb = new StringBuilder();
        sb.append("field it ").append(cell.getFieldByName("it", true).isModified());
        for (String name : new String[]{"of", "append"}) {
            cell.findUniqueMethod(name, 2).parameters().forEach(pi ->
                    sb.append(", ").append(name).append(' ').append(pi.name()).append(' ').append(pi.isModified()));
        }
        assertEquals("field it true, of it true, of label false, append it true, append label false", sb.toString(),
                "modified or not");
    }
}
