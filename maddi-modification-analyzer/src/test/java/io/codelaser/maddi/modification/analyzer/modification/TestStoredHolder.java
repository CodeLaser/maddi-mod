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
import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * CodeLaser/maddi-mod#241: a constructor parameter stored in a field of a new object that a field of ours holds
 * ({@code this.box = new Box(a)}) is modified only when our field's content is. {@code Box}'s own {@code add} modifies
 * {@code Box.lines}; that alone no longer makes {@code a} modified when nothing modifies {@code box}, as it does not
 * for a holder in a local ({@code localRead}). Gate {@code NOSTOREDHOLDER}: {@code Reader}, {@code Outer},
 * {@code Cursor} and {@code Exposing} read modified, the rest as below.
 */
public class TestStoredHolder extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            class X {
                static final class Box {
                    private final String[] lines;
                    private int count;
                    Box(String[] lines) { this.lines = lines; }
                    public void add(String s) { lines[count++] = s; }
                    public String first() { return lines[0]; }
                }
                // box only read: a unmodified
                static final class Reader {
                    private final Box box;
                    Reader(String[] a) { this.box = new Box(a); }
                    public String first() { return box.first(); }
                }
                // box modified: a modified
                static final class Writer {
                    private final Box box;
                    Writer(String[] a) { this.box = new Box(a); }
                    public void add(String s) { box.add(s); }
                }
                // two levels: user only read
                static final class Outer {
                    private final Reader reader;
                    Outer(String[] a) { this.reader = new Reader(a); }
                    public String first() { return reader.first(); }
                }
                // a copy that shares its array with the original, kept in a field nothing modifies
                static final class Group {
                    private String[] lines;
                    private int count;
                    Group(int c) { lines = new String[c]; }
                    Group(Group other) { this.lines = other.lines; this.count = other.count; }
                    public void add(String s) { lines[count++] = s; }
                }
                static final class Cursor {
                    private final Group group;
                    private int index = -1;
                    Cursor(Group group) { this.group = new Group(group); }
                    public Object current() { return group.lines[index]; }
                    public boolean next() { return ++index < group.count; }
                }
                // box handed out: a caller may modify it, which is dependence, not modification
                static final class Exposing {
                    private final Box box;
                    Exposing(String[] a) { this.box = new Box(a); }
                    public Box box() { return box; }
                }
                // the parameter stored in our own field, modified here: unchanged, modified
                static final class Direct {
                    private final String[] lines;
                    Direct(String[] a) { this.lines = a; }
                    public void set(String s) { lines[0] = s; }
                }
                // the parameter stored in our own field, only read: unchanged, unmodified
                static final class Shallow {
                    private final String[] lines;
                    Shallow(String[] a) { this.lines = a; }
                    public String first() { return lines[0]; }
                }
                static String localRead(String[] a) { Box b = new Box(a); return b.first(); }
            }
            """;

    private static final String EXPECTED = """
            Box: lines modified
            Cursor: group unmodified
            Direct: a modified
            Exposing: a unmodified
            Group: other modified
            Outer: a unmodified
            Reader: a unmodified
            Shallow: a unmodified
            Writer: a modified
            X.localRead: a unmodified
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).build()).analyze(ao);
        List<String> lines = X.subTypes().stream()
                .map(t -> line(t.simpleName(), t.constructors().stream()
                        .filter(c -> c.parameters().size() == 1
                                     && !c.parameters().getFirst().parameterizedType().isPrimitiveExcludingVoid())
                        .findFirst().orElseThrow()))
                .collect(Collectors.toList());
        lines.add(line("X.localRead", X.findUniqueMethod("localRead", 1)));
        assertEquals(EXPECTED, lines.stream().sorted().collect(Collectors.joining("\n", "", "\n")));
    }

    private static String line(String name, MethodInfo mi) {
        var p = mi.parameters().getFirst();
        return name + ": " + p.name() + (p.isUnmodified() ? " unmodified" : " modified");
    }
}
