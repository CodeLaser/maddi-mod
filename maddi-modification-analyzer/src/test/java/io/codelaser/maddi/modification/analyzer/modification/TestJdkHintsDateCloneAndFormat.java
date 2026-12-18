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
 * The JDK hints for {@code Date.clone()} and {@code DateFormat.format(Date)} (maddi, {@code jdk/JavaUtil.java} and
 * {@code jdk/JavaText.java}). Both only read the date:
 * <ul>
 *     <li>{@code Date.clone()} copies the object and gives the copy its own copy of the internal calendar field
 *     ({@code d.cdate = (BaseCalendar.Date) cdate.clone()}); {@code this} is only read.</li>
 *     <li>{@code format(Date)} is declared {@code final} in {@code DateFormat}, so a call on a {@code SimpleDateFormat}
 *     is a call of {@code DateFormat.format(Date)}. In {@code SimpleDateFormat} it ends in
 *     {@code calendar.setTime(date)}, which reads the date. It writes the formatter's own {@code calendar} field, so
 *     the formatter is modified.</li>
 * </ul>
 * Without a hint, maddi treats a library method as modifying: on devel 88958cb8c, before these hints, the analysis
 * computed {@code d} modified in the first three methods, in both modes.
 */
public class TestJdkHintsDateCloneAndFormat extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.text.DateFormat;
            import java.text.SimpleDateFormat;
            import java.util.Date;
            class X {
                Object cloneDate(Date d) { return d.clone(); }
                String formatSdf(SimpleDateFormat f, Date d) { return f.format(d); }
                String formatDf(DateFormat f, Date d) { return f.format(d); }
                // control: a method of Date that was already hinted as not modifying
                long getTime(Date d) { return d.getTime(); }
            }
            """;

    @Test
    public void defaultMode() {
        run(false);
    }

    @Test
    public void modificationReachability() {
        run(true);
    }

    private void run(boolean modificationViaReachability) {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(modificationViaReachability).build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String name : List.of("cloneDate", "formatSdf", "formatDf", "getTime")) {
            MethodInfo m = X.findUniqueMethod(name, name.startsWith("format") ? 2 : 1);
            sb.append(name).append('=');
            m.parameters().forEach(p -> sb.append(p.isUnmodified() ? "U" : "M"));
            sb.append(' ');
        }
        // what the JDK source does: the date is only read; the formatter f writes its own calendar field
        assertEquals("cloneDate=U formatSdf=MU formatDf=MU getTime=U ", sb.toString(),
                "per method of X, each parameter U unmodified or M modified. Expected: what the JDK source does. "
                + "Actual: what the analysis computes with the JDK hints, modification reachability "
                + (modificationViaReachability ? "on" : "off"));
    }
}
