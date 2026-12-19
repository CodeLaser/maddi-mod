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

import io.codelaser.maddi.cst.api.analysis.Property;
import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * maddi-mod#272. The values of a source abstract method that follow from its types (containerMethod, immutableMethod,
 * immutableParameter, containerParameter) were written once, when the link computer first ran the shallow analyzer on
 * the method. A MODREACH round that weakens a verdict clears the whole immutability family and re-derives it, but the
 * shallow analyzer's claim stayed, so it never wrote them again: they went absent, and immutableMethod became the
 * abstract-method analyzer's default. Here {@code J.setSpan} is implemented by a superclass that knows nothing of
 * {@code J}: the reachability pass decides it modifying where the fixpoint left it undecided, the family is cleared,
 * and the four values must come back.
 */
public class TestAbstractMethodTypeDerivedValues extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.lang.annotation.*;
            import java.util.*;
            class X {
                @Retention(RetentionPolicy.RUNTIME)
                @interface P {
                    String[] names() default {};
                    int size() default 0;
                }
                enum Behavior {
                    LOWER { int index(int higherIndex) { return higherIndex - 1; } },
                    HIGHER { int index(int higherIndex) { return higherIndex; } };
                    abstract int index(int higherIndex);
                }
                interface Service {
                    String[] greetings(int count);
                }
                static class Slice { int start; void trim() { start++; } }
                static class Line { Slice slice = new Slice(); }
                static class Group {
                    private final Line[] lines = new Line[4];
                    private int count;
                    Line[] getLines() { return lines; }
                    void trim() { for (int i = 0; i < count; i++) getLines()[i].slice.trim(); }
                }
                interface J { void setSpan(int s); }
                static abstract class Base { int span; public void setSpan(int s) { span = s; } }
                static class C extends Base implements J { }
                static String name(P p) { return p.names().length + "/" + p.size(); }
            }
            """;

    private static String value(Info info, Property property) {
        Value v = info.analysis().getOrNull(property, Value.class);
        return v == null ? "-" : v.toString();
    }

    private static void method(StringBuilder sb, MethodInfo m) {
        sb.append(m.typeInfo().simpleName()).append('.').append(m.name())
                .append(" container=").append(value(m, PropertyImpl.CONTAINER_METHOD))
                .append(" immutable=").append(value(m, PropertyImpl.IMMUTABLE_METHOD));
        m.parameters().forEach(p -> sb.append(' ').append(p.name())
                .append(":container=").append(value(p, PropertyImpl.CONTAINER_PARAMETER))
                .append(",immutable=").append(value(p, PropertyImpl.IMMUTABLE_PARAMETER)));
        sb.append('\n');
    }

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10)
                .setModificationViaReachability(true)
                .build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        TypeInfo P = X.findSubType("P");
        P.methods().forEach(m -> method(sb, m));
        method(sb, X.findSubType("Behavior").findUniqueMethod("index", 1));
        method(sb, X.findSubType("Service").findUniqueMethod("greetings", 1));
        // the shape the reachability pass weakens (TestMissedModificationShapes): J.setSpan's implementation is
        // inherited from a superclass that knows nothing of J, so it decides null->FALSE and the family is cleared
        MethodInfo setSpan = X.findSubType("J").findUniqueMethod("setSpan", 1);
        sb.append("J.setSpan nonModifying=").append(value(setSpan, PropertyImpl.NON_MODIFYING_METHOD)).append('\n');
        // an int parameter is no container (typeContainer FALSE, the default, not written); a method without
        // implementations (P's members, Service.greetings) takes the abstract-method analyzer's @Immutable
        assertEquals("""
                P.names container=true immutable=@Immutable
                P.size container=true immutable=@Immutable
                Behavior.index container=true immutable=@Immutable higherIndex:container=-,immutable=@Immutable
                Service.greetings container=true immutable=@Immutable count:container=-,immutable=@Immutable
                J.setSpan nonModifying=false
                """, sb.toString());
    }
}
