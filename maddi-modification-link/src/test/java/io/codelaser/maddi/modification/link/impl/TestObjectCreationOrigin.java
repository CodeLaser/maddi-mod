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

package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import java.util.TreeSet;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.statement.Statement;
import io.codelaser.maddi.inspection.api.parser.ParseResult;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.VariableData;
import io.codelaser.maddi.modification.prepwork.variable.VariableInfo;
import io.codelaser.maddi.modification.prepwork.variable.impl.ObjectCreationVariableImpl;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;

/**
 * CodeLaser/maddi-mod#181, gate OCORIGIN: a created-object marker is named by the position of its 'new' and its
 * type. Caller.go and Callee.make each create a Holder at line 4, column 23, of their own file: without the gate the
 * two objects were one marker (without the origin) in go's graph, and 'mine' and 'theirs' were linked through it. Since
 * a callee's object is named by the call as well (#260), they are two with and without the gate.
 */
public class TestObjectCreationOrigin extends CommonTest {

    @Language("java")
    private static final String HOLDER = """
            package a.b;
            class Holder { Object value; Holder(Object v) { value = v; } }
            """;

    @Language("java")
    private static final String CALLER = """
            package a.b;
            class Caller {
                static Object go(Object x, Object y) {
                    Holder mine = new Holder(x);
                    Holder theirs = Callee.make(y);
                    return mine;
                }
            }
            """;

    @Language("java")
    private static final String CALLEE = """
            package a.b;
            class Callee {
                static Holder make(Object x) {
                    Holder mine = new Holder(x);
                    return mine;
                }
            }
            """;

    @AfterEach
    public void restore() {
        ObjectCreationVariableImpl.ORIGIN = System.getenv("NOOCORIGIN") == null;
    }

    @Test
    public void off() {
        ObjectCreationVariableImpl.ORIGIN = false;
        TreeSet<String> links = linksOfMine();
        System.out.println("off: " + links);
        assertEquals(System.getenv("NOCALLSITEOC") != null, links.stream().anyMatch(s -> s.contains("theirs")));
    }

    @Test
    public void on() {
        ObjectCreationVariableImpl.ORIGIN = true;
        TreeSet<String> links = linksOfMine();
        System.out.println("on: " + links);
        assertEquals(false, links.stream().anyMatch(s -> s.contains("theirs")));
    }

    private TreeSet<String> linksOfMine() {
        ParseResult parseResult = javaInspector.parse(Map.of("a.b.Holder", HOLDER, "a.b.Caller", CALLER,
                "a.b.Callee", CALLEE), javaInspector.failFast()).parseResult();
        TypeInfo caller = parseResult.findType("a.b.Caller");
        TypeInfo callee = parseResult.findType("a.b.Callee");
        TypeInfo holder = parseResult.findType("a.b.Holder");
        PrepAnalyzer prep = new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build());
        prep.doPrimaryType(holder);
        prep.doPrimaryType(callee);
        prep.doPrimaryType(caller);
        LinkComputerImpl lc = new LinkComputerImpl(javaInspector, LinkComputer.Options.PRODUCTION);
        lc.doPrimaryType(holder);
        lc.doPrimaryType(callee);
        lc.doPrimaryType(caller);
        MethodInfo go = caller.findUniqueMethod("go", 2);
        Statement st = go.methodBody().statements().get(1);
        VariableData vd = VariableDataImpl.of(st);
        TreeSet<String> out = new TreeSet<>();
        for (VariableInfo vi : vd.variableInfoIterable()) {
            if (!vi.variable().simpleName().equals("mine") || vi.linkedVariables() == null) continue;
            vi.linkedVariables().forEach(l -> out.add(l.toString()));
        }
        return out;
    }
}
