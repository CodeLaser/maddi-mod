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

package io.codelaser.maddi.modification.link.impl.basics;

import static io.codelaser.maddi.modification.link.impl.LinkNatureImpl.*;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.BinaryOperator;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.impl.LinkNatureImpl;
import io.codelaser.maddi.modification.prepwork.variable.LinkNature;

/*
 The identity with exceptions ('☷{remove}': the modifications of 'remove' pass, no others; the plain '≡' lets all
 pass) in the engine's operations: the join of two labels on one pair, composition, implication, reverse.
 It reports, it does not assert; see notes/alias-faces-design.md, section 39.
 */
public class TestLinkNaturePass extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            class X {
                private int i;
                void add() { i++; }
                void remove() { i--; }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        MethodInfo add = X.findUniqueMethod("add", 0);
        MethodInfo remove = X.findUniqueMethod("remove", 0);
        Map<String, LinkNature> l = new LinkedHashMap<>();
        l.put("≡", LinkNatureImpl.makeIdenticalTo(null));
        l.put("☷{add}", LinkNatureImpl.makeIdenticalTo(Set.of(add)));
        l.put("☷{remove}", LinkNatureImpl.makeIdenticalTo(Set.of(remove)));
        l.put("☷{add,remove}", LinkNatureImpl.makeIdenticalTo(Set.of(add, remove)));
        l.put("←", IS_ASSIGNED_FROM);
        l.put("→", IS_ASSIGNED_TO);
        l.put("∈", IS_ELEMENT_OF);
        l.put("~", SHARES_ELEMENTS);
        if (COMBO_LABELS) l.put("{∈ *}", LinkNatureImpl.join(IS_ELEMENT_OF, SHARES_FIELDS));
        BinaryOperator<LinkNature> join = COMBO_LABELS ? LinkNatureImpl::join : LinkNature::best;
        System.out.println("### labels: " + (COMBO_LABELS ? "COMBOLABELS" : "production"));
        for (var a : l.entrySet()) {
            for (var b : l.entrySet()) {
                if (a.getValue().pass().isEmpty() && b.getValue().pass().isEmpty()) continue;
                LinkNature ab = join.apply(a.getValue(), b.getValue());
                LinkNature ba = join.apply(b.getValue(), a.getValue());
                System.out.println("### join " + a.getKey() + " , " + b.getKey() + " = " + show(ab)
                                   + (ab.equals(ba) ? "" : "   OTHER ORDER: " + show(ba)));
            }
        }
        for (var a : l.entrySet()) {
            for (var b : l.entrySet()) {
                if (a.getValue().pass().isEmpty() && b.getValue().pass().isEmpty()) continue;
                System.out.println("### " + a.getKey() + " . " + b.getKey() + " = "
                                   + show(a.getValue().combine(b.getValue())));
            }
        }
        for (var a : l.entrySet()) {
            for (var b : l.entrySet()) {
                if (a.getValue().pass().isEmpty() && b.getValue().pass().isEmpty()) continue;
                System.out.println("### implies " + a.getKey() + " => " + b.getKey() + ": "
                                   + LinkNatureImpl.implies(a.getValue(), b.getValue()));
            }
        }
        for (var a : l.entrySet()) {
            if (!a.getValue().pass().isEmpty()) System.out.println("### reverse " + a.getKey() + " = " + show(a.getValue().reverse()));
        }
    }

    private static String show(LinkNature ln) {
        return ln + (ln.pass().isEmpty() ? "" : ln.pass().stream().map(MethodInfo::name).sorted().toList().toString());
    }
}
