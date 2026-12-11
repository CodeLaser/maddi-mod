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
 * Two JDK methods only read their argument; the JDK hints (maddi-aapi-archive, {@code jdk/JavaUtil.java},
 * {@code Calendar$}) say so with {@code @NotModified}. Before, they gave that argument no annotation, so it was taken
 * as modified:
 * <ul>
 *     <li>{@code Calendar.setTime(Date date)}; the JDK's source is
 *     {@code Objects.requireNonNull(date, ...); setTimeInMillis(date.getTime());}. {@code Date.getTime()} may
 *     recompute the date's internal fields after a deprecated setter ({@code normalize()}), but every public method of
 *     {@code Date} does so before it reads them, so no caller can see it;</li>
 *     <li>{@code Calendar.getInstance(TimeZone zone)} and {@code getInstance(TimeZone, Locale)}; the JDK's source
 *     passes the zone to {@code createCalendar}, which stores it in the new calendar and reads its offsets. The
 *     calendar keeps that very object ({@code getTimeZone()} returns it), so the zone is not independent of the
 *     result; but nothing in {@code Calendar} or {@code GregorianCalendar} writes into it.</li>
 * </ul>
 * <p>
 * Found in joda-time 2.15.0: {@code LocalDate.fromDateFields(Date)} and {@code LocalDateTime.fromDateFields(Date)}
 * call {@code new GregorianCalendar().setTime(date)}, {@code LocalDateTime.toDate(TimeZone)} calls
 * {@code Calendar.getInstance(timeZone)}; without the annotations all three came out modifying their argument.
 * The methods below are reduced from them. {@code move} is the control: it does modify its {@code Date}.
 */
public class TestJdkHintsCalendarArguments extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.Calendar;
            import java.util.Date;
            import java.util.GregorianCalendar;
            import java.util.Locale;
            import java.util.TimeZone;
            public class X {
                static int fromDateFields(Date date) {
                    GregorianCalendar cal = new GregorianCalendar();
                    cal.setTime(date);
                    return cal.get(Calendar.YEAR);
                }
                static int setTime(Date date) {
                    Calendar cal = Calendar.getInstance();
                    cal.setTime(date);
                    return cal.get(Calendar.YEAR);
                }
                static int toDate(TimeZone zone) {
                    Calendar cal = Calendar.getInstance(zone);
                    return cal.get(Calendar.YEAR);
                }
                static int toDateLocale(TimeZone zone, Locale locale) {
                    Calendar cal = Calendar.getInstance(zone, locale);
                    return cal.get(Calendar.YEAR);
                }
                static void move(Date date) {
                    date.setTime(0L);
                }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(true).build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (MethodInfo m : X.methods()) {
            sb.append(m.name()).append('=')
                    .append(m.parameters().getFirst().isUnmodified() ? "U" : "M").append(' ');
        }
        // what the JDK's source says: only move modifies its first parameter
        assertEquals("fromDateFields=U setTime=U toDate=U toDateLocale=U move=M ", sb.toString(),
                "per method of X, its first parameter Unmodified or Modified. Expected: what the JDK's source does. "
                + "Actual: what the analysis computes");
    }
}
