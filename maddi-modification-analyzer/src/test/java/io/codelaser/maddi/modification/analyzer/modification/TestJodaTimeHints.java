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

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.joda.time.DateTime;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.element.SourceSet;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.inspection.resource.SourceSetImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * The joda-time hints (libs/jodatime, JODATIME.md). The value classes are immutable: calling plusDays, withZone,
 * getYear or compareTo modifies neither the receiver nor an argument, and a formatter that prints modifies neither
 * itself nor what it prints, only the buffer it prints into. A MutableDateTime is modified by its setters.
 * Against joda-time 2.15.0, the version the hints are composed from; TestJodaTime16Hints runs the same test on 1.6.
 */
public class TestJodaTimeHints extends CommonTest {

    @Override
    protected List<SourceSet> extraClassPathParts() {
        // the joda-time jar of this JVM's class path: 2.15.0 in the test task, 1.6 in testJodaTime16
        return List.of(SourceSetImpl.sourceSetOf(DateTime.class));
    }

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import org.joda.time.*;
            import org.joda.time.format.DateTimeFormatter;
            class X {
                boolean before(DateTime a, DateTime b) { return a.plusDays(1).isBefore(b); }
                DateTime zone(DateTime d, DateTimeZone z) { return d.withZone(z); }
                int year(LocalDate d, DateTimeFormatter f) { f.print(d); return d.getYear(); }
                int compare(LocalDate a, LocalDate b) { return a.compareTo(b); }
                String print(DateTimeFormatter f, ReadableInstant i) { return f.print(i); }
                void append(DateTimeFormatter f, StringBuffer sb) { f.printTo(sb, 0L); }
                int days(ReadablePartial a, ReadablePartial b) { return Days.daysBetween(a, b).getDays(); }
                Period sum(Period a, Period b) { return a.plus(b); }
                void bump(MutableDateTime m, int days) { m.addDays(days); }
                void copy(MutableDateTime m, ReadableInstant i) { m.setMillis(i); }
                // getReadableInterval returns its argument when it is not null (hint corrected by hand, JODATIME.md)
                void interval(MutableInterval i, long t) { ((MutableInterval) DateTimeUtils.getReadableInterval(i)).setStartMillis(t); }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        var iterating = new IteratingAnalyzerImpl(javaInspector,
                new IteratingAnalyzerImpl.ConfigurationBuilder()
                        .setMaxIterations(10)
                        .setModificationViaReachability(true)
                        .build());
        iterating.analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String m : List.of("before", "zone", "year", "compare", "print", "append", "days", "sum", "bump", "copy", "interval")) {
            var params = X.findUniqueMethod(m, 2).parameters();
            sb.append(m).append('=').append(params.get(0).isUnmodified() ? "U" : "M")
                    .append(params.get(1).isUnmodified() ? "U" : "M").append(' ');
        }
        // U: the analysis says X's method does not modify that parameter; M: it does. Only the MutableDateTime
        // (bump, copy), the MutableInterval (interval) and the StringBuffer a formatter prints into (append) are modified.
        assertEquals("before=UU zone=UU year=UU compare=UU print=UU append=UM days=UU sum=UU bump=MU copy=MU interval=MU ",
                sb.toString(), "per parameter of X's methods: U unmodified, M modified, as the analysis computes it");
    }
}
