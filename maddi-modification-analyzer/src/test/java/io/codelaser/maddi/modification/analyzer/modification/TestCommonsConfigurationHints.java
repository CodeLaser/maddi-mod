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

import io.codelaser.maddi.cst.api.element.SourceSet;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.inspection.resource.SourceSetImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * The commons-configuration hints (libs/commonsconfiguration, COMMONSCONFIGURATION.md): commons-configuration 1.4,
 * called from code that uses it. Each method of X exercises one correction of the table in COMMONSCONFIGURATION.md,
 * or a verdict maddi computes right on its own.
 */
public class TestCommonsConfigurationHints extends CommonTest {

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
            import java.io.Reader;
            import org.apache.commons.configuration.*;
            import org.apache.commons.configuration.beanutils.BeanDeclaration;
            import org.apache.commons.configuration.beanutils.BeanHelper;
            import org.apache.commons.configuration.web.ServletConfiguration;
            class X {
                // getters that only read (corrected)
                Object web(ServletConfiguration c) { return c.getProperty("k"); }
                String root(XMLConfiguration c) { return c.getRootElementName(); }
                // a getter of a file configuration stays modifying: getProperty reloads the file when it changed
                String reload(PropertiesConfiguration c) { return c.getString("k"); }
                // the SAX handler, an inner class, writes the configuration; reading advances the reader
                void load(XMLPropertiesConfiguration c, Reader r) throws Exception { c.load(r); }
                // the reader is read through a wrapping PropertiesReader
                void layout(PropertiesConfigurationLayout l, Reader r) throws Exception { l.load(r); }
                // the bean's setters are called through commons-beanutils
                void bean(Object o, BeanDeclaration d) { BeanHelper.initBean(o, d); }
                // the removed configuration loses this combined configuration as a listener
                void remove(CombinedConfiguration cc, Configuration c) { cc.removeConfiguration(c); }
                // only reads the value it converts
                Object calendar(Object o) { return PropertyConverter.toCalendar(o, "yyyy"); }

                // getList returns defaultValue itself when the key is missing; the caller then writes the result.
                // Corrected by hand in the hint files (COMMONSCONFIGURATION.md)
                void list(Configuration c, java.util.List l) { c.getList("k", l).add("x"); }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(true).build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String name : List.of("web", "root", "reload", "load", "layout", "bean", "remove", "calendar")) {
            MethodInfo m = X.methods().stream().filter(mi -> mi.name().equals(name)).findFirst().orElseThrow();
            sb.append(name).append('=');
            m.parameters().forEach(p -> sb.append(p.isUnmodified() ? "U" : "M"));
            sb.append(' ');
        }
        for (String name : List.of("list")) {
            MethodInfo m = X.methods().stream().filter(mi -> mi.name().equals(name)).findFirst().orElseThrow();
            sb.append(name).append('=').append(m.parameters().getLast().isUnmodified() ? "U" : "M").append(' ');
        }
        // what commons-configuration's source does, parameter by parameter
        assertEquals("web=U root=U reload=M load=MM layout=MM bean=MM remove=MM calendar=U "
                     + "list=M ", sb.toString(),
                "per parameter of X's methods: U unmodified, M modified. Expected: what commons-configuration's "
                + "source does. Actual: what the analysis computes with the commons-configuration hints");
    }
}
