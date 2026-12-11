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
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.element.SourceSet;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.inspection.resource.SourceSetImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * A hint says that a method may return its argument, {@code @Independent(dependentReturnValue = true)}, and the caller
 * writes into what the method returns. The argument is then modified. For some hinted methods the analysis does not
 * carry the write back to the argument.
 * <p>
 * The hints of commons-configuration 1.4 (libs/commonsconfiguration, COMMONSCONFIGURATION.md §Hand edits) state, for
 * {@code static Date PropertyConverter.toDate(Object value, String format)} and {@code toCalendar(Object value, String
 * format)}, that {@code value} may be returned: it is returned itself when it already is a {@code Date} /
 * {@code Calendar}. A caller doing {@code PropertyConverter.toDate(d, "yyyy").setTime(0L)} therefore modifies
 * {@code d}.
 * <p>
 * KNOWN BUG, the tests are disabled until it is fixed (they fail in both modes, with and without
 * modification reachability): the analysis computes the argument of {@code toDate} and
 * {@code toCalendar} as unmodified, in both modes, whether the caller declares it {@code Object} or {@code Date} /
 * {@code Calendar}, and also when the result is first kept in a local variable. The controls come out modified, as
 * they should: {@code DataConfiguration.getDate(key, defaultValue)} and {@code getCalendar(key, defaultValue)}, whose
 * hints carry the same annotation on {@code defaultValue}, and {@code Configuration.getList(key, defaultValue)}.
 * <p>
 * Not known yet: which difference between {@code toDate} and {@code getDate} causes this. {@code toDate} is static and
 * its hinted parameter is declared {@code Object}; {@code getDate} is an instance method and its parameter is declared
 * {@code Date}. The commons-configuration hints have no method that separates the two (each static method with this
 * annotation also modifies its argument itself, so it cannot serve as a control), and no other hint in libs.jar has
 * the annotation on a parameter declared {@code Object}. When the analysis reads the source of the same method
 * instead of its hint, it computes the argument modified (TestResultOfReturnedArgumentWritten in maddi-mod#222,
 * method {@code date}).
 * <p>
 * Where it matters: a project using commons-configuration that writes into a date or calendar returned by
 * {@code PropertyConverter.toDate} or {@code toCalendar} is computed as leaving the object it passed in unmodified:
 * the unsafe direction.
 * <p>
 * Runs in two modes, with and without modification reachability; maddi's library analysis runs with it on
 * ({@code AnalysisEngineImpl}, unless {@code MODREACH=0}). Measured on maddi-mod devel 2b5666086 with the hints of
 * maddi commonsconfig-hints e9644f7bf: the same result in both modes.
 */
public class TestHintReturnedObjectArgumentWritten extends CommonTest {

    @Override
    protected List<SourceSet> extraClassPathParts() {
        return List.of(SourceSetImpl.sourceSetOf(org.apache.commons.configuration.Configuration.class),
                SourceSetImpl.sourceSetOf(org.apache.commons.lang.text.StrLookup.class),
                SourceSetImpl.sourceSetOf(org.apache.commons.digester.Digester.class),
                SourceSetImpl.sourceSetOf(org.apache.commons.jxpath.JXPathContext.class),
                SourceSetImpl.sourceSetOf(org.apache.commons.collections.Predicate.class),
                SourceSetImpl.sourceSetOf(org.apache.commons.beanutils.DynaBean.class),
                SourceSetImpl.sourceSetOf(org.apache.commons.logging.Log.class),
                SourceSetImpl.sourceSetOf(javax.servlet.Servlet.class));
    }

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.Calendar;
            import java.util.Date;
            import org.apache.commons.configuration.*;
            class X {
                void toDateObject(Object o) { PropertyConverter.toDate(o, "yyyy").setTime(0L); }
                void toDateDate(Date d) { PropertyConverter.toDate(d, "yyyy").setTime(0L); }
                void toDateLocal(Object o) { Date x = PropertyConverter.toDate(o, "yyyy"); x.setTime(0L); }
                void toCalendarObject(Object o) { PropertyConverter.toCalendar(o, "yyyy").setTimeInMillis(0L); }
                // controls: instance methods whose hinted parameter is declared Date, Calendar, List
                void getDate(DataConfiguration c, Date d) { c.getDate("k", d).setTime(0L); }
                void getCalendar(DataConfiguration c, Calendar d) { c.getCalendar("k", d).setTimeInMillis(0L); }
                void getList(Configuration c, java.util.List l) { c.getList("k", l).add("x"); }
            }
            """;

    @Disabled("KNOWN BUG (#229), both modes: a hint saying toDate and toCalendar may return their argument does not make it modified when the caller writes the result")
    @Test
    public void defaultMode() {
        run(false);
    }

    @Disabled("KNOWN BUG (#229), both modes: a hint saying toDate and toCalendar may return their argument does not make it modified when the caller writes the result")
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
        for (String name : List.of("toDateObject", "toDateDate", "toDateLocal", "toCalendarObject", "getDate",
                "getCalendar", "getList")) {
            MethodInfo m = X.methods().stream().filter(mi -> mi.name().equals(name)).findFirst().orElseThrow();
            sb.append(name).append('=').append(m.parameters().getLast().isUnmodified() ? "U" : "M").append(' ');
        }
        // what the source says: every method writes into the object it passed in. Today, in both modes, the four
        // toDate/toCalendar methods come out U: the bug; the three controls M.
        assertEquals("toDateObject=M toDateDate=M toDateLocal=M toCalendarObject=M getDate=M getCalendar=M "
                     + "getList=M ", sb.toString(),
                "per method of X, its last parameter U unmodified or M modified. Expected: what the source does "
                + "(the hinted method returns the argument, the caller writes into it). Actual: what the analysis "
                + "computes with the commons-configuration hints, modification reachability "
                + (modificationViaReachability ? "on" : "off"));
    }
}
