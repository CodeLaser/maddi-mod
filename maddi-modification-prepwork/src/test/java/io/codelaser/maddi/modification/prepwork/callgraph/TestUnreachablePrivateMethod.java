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

package io.codelaser.maddi.modification.prepwork.callgraph;

import static io.codelaser.maddi.modification.prepwork.callgraph.ComputePartOfConstructionFinalField.EMPTY_PART_OF_CONSTRUCTION;
import static io.codelaser.maddi.modification.prepwork.callgraph.ComputePartOfConstructionFinalField.PART_OF_CONSTRUCTION;
import static io.codelaser.maddi.modification.prepwork.callgraph.ComputePartOfConstructionFinalField.UNREACHABLE;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.analysis.Property;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.prepwork.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/**
 * CodeLaser/maddi-mod#83: a private method nothing calls cannot write a field. Its writes count neither for the
 * field's finality nor as modifications. Each nested type is one shape; per type the line lists the unreachable
 * methods, the part of construction (minus the constructors), and which fields stay effectively final.
 */
public class TestUnreachablePrivateMethod extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.io.IOException;
            import java.io.ObjectInputStream;
            import java.io.ObjectOutputStream;
            import java.util.function.Consumer;
            class X {
                @interface Subscribe { }

                static class Person {
                    private String name;
                    private int age;
                    Person(String name, int age) { this.name = name; this.age = age; }
                    public String getName() { return name; }
                    private void setName(String name) { this.name = name; }
                    public int getAge() { return age; }
                    private void setAge(int age) { this.age = age; }
                }

                static class Chain {
                    private String a;
                    private String b;
                    Chain(String a) { this.a = a; this.b = a; }
                    public String get() { return a + b; }
                    private void setA(String a) { this.a = a; setB(a); }
                    private void setB(String b) { this.b = b; }
                }

                static class FromPublic {
                    private String name;
                    FromPublic(String name) { this.name = name; }
                    public void rename(String n) { setName(n); }
                    private void setName(String name) { this.name = name; }
                }

                static class ByMethodReference {
                    private String name;
                    ByMethodReference(String name) { this.name = name; }
                    public Consumer<String> renamer() { return this::setName; }
                    private void setName(String name) { this.name = name; }
                }

                static class ByLambda {
                    private String name;
                    ByLambda(String name) { this.name = name; }
                    public Consumer<String> renamer() { return n -> setName(n); }
                    private void setName(String name) { this.name = name; }
                }

                static class ByAnonymous {
                    private String name;
                    ByAnonymous(String name) { this.name = name; }
                    public Consumer<String> renamer() {
                        return new Consumer<String>() {
                            @Override public void accept(String n) { setName(n); }
                        };
                    }
                    private void setName(String name) { this.name = name; }
                }

                static class Annotated {
                    private String name;
                    Annotated(String name) { this.name = name; }
                    @Subscribe private void onEvent(String name) { set(name); }
                    private void set(String name) { this.name = name; }
                    @SuppressWarnings("unused") private void unused(String name) { this.name = name; }
                }

                static class StaticBlock {
                    private static final java.util.Map<Double, String> NAMES = new java.util.HashMap<>();
                    private static String last;
                    static {
                        NAMES.put(Math.PI, "PI");
                        remember("PI");
                    }
                    private static void remember(String s) { last = s; }
                    public static String name(double d) { return NAMES.get(d) + last; }
                }

                static class Serial implements java.io.Serializable {
                    private transient String cache;
                    private String written;
                    Serial(String s) { cache = s; written = s; }
                    public String get() { return cache + written; }
                    private void readObject(ObjectInputStream in) throws IOException, ClassNotFoundException {
                        in.defaultReadObject();
                        cache = "";
                    }
                    private void writeObject(ObjectOutputStream out) throws IOException {
                        written = "";
                        out.defaultWriteObject();
                    }
                }
            }
            """;

    private static final String EXPECTED = """
            Annotated: unreachable [unused] construction [] final [name=false]
            ByAnonymous: unreachable [] construction [] final [name=false]
            ByLambda: unreachable [] construction [] final [name=false]
            ByMethodReference: unreachable [] construction [] final [name=false]
            Chain: unreachable [setA, setB] construction [] final [a=true, b=true]
            FromPublic: unreachable [] construction [] final [name=false]
            Person: unreachable [setAge, setName] construction [] final [age=true, name=true]
            Serial: unreachable [] construction [readObject] final [cache=true, written=false]
            StaticBlock: unreachable [] construction [] final [NAMES=true, last=false]
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse(ABX, INPUT);
        new PrepAnalyzer(runtime).doPrimaryType(X);
        String result = X.subTypes().stream()
                .filter(st -> !st.simpleName().equals("Subscribe"))
                .map(st -> st.simpleName() + ": unreachable " + names(st, UNREACHABLE)
                           + " construction " + names(st, PART_OF_CONSTRUCTION)
                           + " final " + st.fields().stream()
                                   .map(f -> f.name() + "=" + f.isPropertyFinal()).sorted().toList())
                .sorted().collect(Collectors.joining("\n", "", "\n"));
        assertEquals(EXPECTED, result);
    }

    private static String names(TypeInfo typeInfo, Property property) {
        return typeInfo.analysis().getOrDefault(property, EMPTY_PART_OF_CONSTRUCTION).infoSet().stream()
                .filter(i -> !(i instanceof MethodInfo mi && mi.isConstructor()))
                .map(i -> ((MethodInfo) i).name()).sorted().toList().toString();
    }
}
