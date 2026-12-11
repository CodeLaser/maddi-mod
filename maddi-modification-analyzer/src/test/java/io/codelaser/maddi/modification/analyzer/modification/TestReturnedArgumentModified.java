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
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.prepwork.io.DecoratorImpl;

/**
 * A method that can return one of its arguments, and the hint written for it from the analysis of its source.
 * <p>
 * {@code getList(key, defaultValue)} returns {@code defaultValue} itself when the key is missing, so a caller that
 * writes the result, {@code x.getList("k", l).add("x")}, modifies {@code l}. Analysing the source, maddi gets this
 * right: the link summary of {@code getList} says the result can be {@code defaultValue}, and the caller's {@code l}
 * comes out modified.
 * <p>
 * KNOWN BUG, the tests are disabled until it is fixed (they fail in both modes, with and without
 * modification reachability): the hint printed from that analysis (DecoratorImpl, as
 * composeAnalysisHints uses it) is {@code List getList(String key, @Independent @NotModified List defaultValue)}. It
 * does not carry {@code @Independent(dependentReturnValue = true)}, the annotation the JDK hints use for a returned
 * argument ({@code Collections.synchronizedList}). DecoratorImpl writes that annotation only from the parameter's
 * independence value, and the analysis of source code never fills the "may be returned" part of that value; only
 * the reading of a hint does. A client analysed against the hint then computes {@code l} as unmodified.
 * <p>
 * Found in commons-configuration 1.4: {@code AbstractConfiguration.getList(String, List)}, copied unchanged below
 * (only the exception type changed); about 45 public methods of the library return an argument this way.
 *
 * <p>Runs in two modes, with and without modification reachability. maddi's library analysis runs with it on
 * ({@code AnalysisEngineImpl}, unless {@code MODREACH=0}), so the hints are made in that mode. On maddi-mod devel
 * 2b5666086 the analysis computes, with modification reachability on: viaGetList correct, the printed hint without
 * dependentReturnValue, the bug; off: the same.
 */
public class TestReturnedArgumentModified extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.ArrayList;
            import java.util.Iterator;
            import java.util.List;
            public abstract class X {
                public abstract Object getProperty(String key);
                protected Object interpolate(Object value) { return value; }

                // commons-configuration 1.4, AbstractConfiguration.getList(String, List), unchanged
                public List getList(String key, List defaultValue) {
                    Object value = getProperty(key);
                    List list;
                    if (value instanceof String) {
                        list = new ArrayList(1);
                        list.add(interpolate((String) value));
                    } else if (value instanceof List) {
                        list = new ArrayList();
                        List l = (List) value;
                        Iterator it = l.iterator();
                        while (it.hasNext()) {
                            list.add(interpolate(it.next()));
                        }
                    } else if (value == null) {
                        list = defaultValue;
                    } else {
                        throw new RuntimeException("'" + key + "' doesn't map to a List object: " + value);
                    }
                    return list;
                }

                static void viaGetList(X x, List l) { x.getList("k", l).add("x"); }
            }
            """;

    @Disabled("KNOWN BUG (#237), both modes: the hint printed from source analysis drops that getList may return its defaultValue argument")
    @Test
    public void defaultMode() {
        run(false);
    }

    @Disabled("KNOWN BUG (#237), both modes: the hint printed from source analysis drops that getList may return its defaultValue argument")
    @Test
    public void modificationReachability() {
        run(true);
    }

    private void run(boolean modificationViaReachability) {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(modificationViaReachability).build()).analyze(ao);

        // in source, the analysis is right: getList's link summary says the result can be defaultValue, so the
        // caller's l comes out modified
        MethodInfo via = X.findUniqueMethod("viaGetList", 2);
        String viaGetList = via.parameters().stream().map(p -> p.isUnmodified() ? "U" : "M")
                .collect(Collectors.joining());

        // the hint written from this analysis, printed as composeAnalysisHints prints it (DecoratorImpl, explicit)
        String printed = javaInspector.print2(X.compilationUnit(),
                new DecoratorImpl(runtime, javaInspector.mainSources(), null, true),
                javaInspector.importComputer(4, javaInspector.mainSources()));
        String getListLine = printed.lines().filter(l -> l.contains("List getList(")).findFirst().orElseThrow();
        String hint = getListLine.contains("@Independent(dependentReturnValue = true) List defaultValue")
                ? "returned" : "not-returned";

        assertEquals("viaGetList=MM hint=returned", "viaGetList=" + viaGetList + " hint=" + hint,
                "Expected: what the source does. viaGetList: its parameters x and l, U unmodified or M modified (l is "
                + "returned by getList when the key is missing, then add() writes it). hint: whether the printed hint "
                + "for getList says defaultValue may be returned. Actual: what the analysis computes, and the hint "
                + "line it prints, modification reachability " + (modificationViaReachability ? "on" : "off") + ": "
                + getListLine.strip());
    }
}
