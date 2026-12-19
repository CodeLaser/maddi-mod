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
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * CodeLaser/maddi-mod#178, the gap of the supertype receiver: the hinted (or one-shot) type is lost before the call,
 * whose receiver is typed {@code Iterable}.
 * <ul>
 *     <li>a local of the supertype holding a value of the hinted type ({@code local}, {@code headLocal});</li>
 *     <li>a parameter of the supertype: the caller decides with its argument's type ({@code passed},
 *     {@code passedTwice}, {@code headOf}), the parameter itself stays unmodified ({@code process});</li>
 *     <li>an override counts as a listing: {@code DirectoryStream.iterator()} is {@code @Modified} under
 *     {@code Iterable.iterator()} ({@code firstOf}), and so is the computed {@code OneShot.iterator()}; the
 *     computed {@code Many.iterator()} is not ({@code headMany}).</li>
 * </ul>
 * The value printed is the first parameter's {@code isUnmodified()}.
 */
public class TestSupertypeReceiver extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.nio.file.DirectoryStream;
            import java.nio.file.Path;
            import java.util.Iterator;
            import java.util.List;
            class Y {
                static void local(DirectoryStream<Path> ds, List<Path> out) {
                    Iterable<Path> it = ds;
                    it.forEach(out::add);
                }
                static void localList(List<Path> list, List<Path> out) {
                    Iterable<Path> it = list;
                    it.forEach(out::add);
                }
                static void process(Iterable<Path> it, List<Path> out) { it.forEach(out::add); }
                static void passed(DirectoryStream<Path> ds, List<Path> out) { process(ds, out); }
                static void passedList(List<Path> list, List<Path> out) { process(list, out); }
                static void passedOn(Iterable<Path> it, List<Path> out) { process(it, out); }
                static void passedTwice(DirectoryStream<Path> ds, List<Path> out) { passedOn(ds, out); }

                static Path first(Iterable<Path> it) { return it.iterator().next(); }
                static Path firstOf(DirectoryStream<Path> ds) { return first(ds); }
                static Path firstOfList(List<Path> list) { return first(list); }

                static class OneShot implements Iterable<String> {
                    private final Iterator<String> source;
                    private boolean used;
                    OneShot(Iterator<String> source) { this.source = source; }
                    @Override
                    public Iterator<String> iterator() {
                        if (used) throw new IllegalStateException();
                        used = true;
                        return source;
                    }
                }
                static String head(Iterable<String> it) { return it.iterator().next(); }
                static String headOf(OneShot o) { return head(o); }
                static String headLocal(OneShot o) {
                    Iterable<String> it = o;
                    return it.iterator().next();
                }
                static String headList(List<String> list) { return head(list); }

                static class Many implements Iterable<String> {
                    private final List<String> list;
                    Many(List<String> list) { this.list = list; }
                    @Override
                    public Iterator<String> iterator() { return list.iterator(); }
                }
                static String headMany(Many many) { return head(many); }
                static String headManyLocal(Many many) {
                    Iterable<String> it = many;
                    return it.iterator().next();
                }
            }
            """;

    private static final List<String> METHODS = List.of("local", "localList", "process", "passed", "passedList",
            "passedOn", "passedTwice", "first", "firstOf", "firstOfList", "head", "headOf", "headLocal", "headList",
            "headMany", "headManyLocal");

    private static final String EXPECTED = """
            local=false
            localList=true
            process=true
            passed=false
            passedList=true
            passedOn=true
            passedTwice=false
            first=true
            firstOf=false
            firstOfList=true
            head=true
            headOf=false
            headLocal=false
            headList=true
            headMany=true
            headManyLocal=true
            """;

    @Test
    public void fixpoint() {
        assertEquals(EXPECTED, run(false));
    }

    @Test
    public void reachability() {
        assertEquals(EXPECTED, run(true));
    }

    private String run(boolean modReach) {
        TypeInfo Y = javaInspector.parse("a.b.Y", INPUT);
        List<Info> ao = prepWork(Y);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10)
                .setModificationViaReachability(modReach)
                .build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String name : METHODS) {
            MethodInfo methodInfo = Y.methods().stream().filter(m -> m.name().equals(name)).findFirst().orElseThrow();
            sb.append(name).append('=').append(methodInfo.parameters().getFirst().isUnmodified()).append('\n');
        }
        return sb.toString();
    }
}
