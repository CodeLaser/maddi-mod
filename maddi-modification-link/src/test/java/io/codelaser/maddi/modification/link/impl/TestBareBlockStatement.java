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

package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.statement.Statement;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;
import io.codelaser.maddi.modification.prepwork.variable.MethodLinkedVariables;
import io.codelaser.maddi.modification.prepwork.variable.VariableData;
import io.codelaser.maddi.modification.prepwork.variable.VariableInfo;
import io.codelaser.maddi.modification.prepwork.variable.impl.VariableDataImpl;

/**
 * Shadow clone bench try_pure_compiles getPluginImageURL (9 clones): a reflective call inside an if inside a try,
 * then the same shape inside a BARE BLOCK. The CodeLaser/maddi#84 block merge first read every variable as modified at the block
 * (the merge started from an evaluation stage the block never had): +9 reverse divergences on 2026-09-28. A bare
 * block goes through the statement path like any other statement; the block's links survive to the method.
 */
public class TestBareBlockStatement extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.lang.reflect.Constructor;
            import java.lang.reflect.Method;
            import java.net.URL;
            class X {
                public static URL getPluginImageURL(final Object plugin, final String name) throws Exception {
                    try {
                        Class<?> bundleClass = Class.forName("org.osgi.framework.Bundle");
                        Class<?> bundleContextClass = Class.forName("org.osgi.framework.BundleContext");
                        if (bundleContextClass.isAssignableFrom(plugin.getClass())) {
                            Method getBundleMethod = bundleContextClass.getMethod("getBundle", new Class[0]);
                            Object bundle = getBundleMethod.invoke(plugin, new Object[0]);
                            Class<?> ipathClass = Class.forName("org.eclipse.core.runtime.IPath");
                            Class<?> pathClass = Class.forName("org.eclipse.core.runtime.Path");
                            Constructor<?> pathConstructor = pathClass.getConstructor(new Class[] { String.class });
                            Object path = pathConstructor.newInstance(new Object[] { name });
                            Class<?> platformClass = Class.forName("org.eclipse.core.runtime.Platform");
                            Method findMethod = platformClass.getMethod("find", new Class[] { bundleClass, ipathClass });
                            return (URL) findMethod.invoke(null, new Object[] { bundle, path });
                        }
                    } catch (Throwable e) {
                    }
                    {
                        Class<?> pluginClass = Class.forName("org.eclipse.core.runtime.Plugin");
                        if (pluginClass.isAssignableFrom(plugin.getClass())) {
                            Class<?> ipathClass = Class.forName("org.eclipse.core.runtime.IPath");
                            Class<?> pathClass = Class.forName("org.eclipse.core.runtime.Path");
                            Constructor<?> pathConstructor = pathClass.getConstructor(new Class[] { String.class });
                            Object path = pathConstructor.newInstance(new Object[] { name });
                            Method findMethod = pluginClass.getMethod("find", new Class[] { ipathClass });
                            return (URL) findMethod.invoke(plugin, new Object[] { path });
                        }
                    }
                    return null;
                }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        LinkComputer tlc = new LinkComputerImpl(javaInspector, LinkComputer.Options.TEST);
        tlc.doPrimaryType(X);
        MethodInfo m = X.findUniqueMethod("getPluginImageURL", 2);
        MethodLinkedVariables mlv = m.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS, MethodLinkedVariablesImpl.class);
        assertNotNull(mlv);
        assertEquals("[TryStatementImpl@0, BlockImpl@1, ReturnStatementImpl@2]",
                m.methodBody().statements().stream().map(s -> s.getClass().getSimpleName() + "@" + s.source().index()).toList().toString());
        // the return value of findMethod.invoke(plugin, ...) inside the bare block is linked to the parameter
        // a constant takes no fields (#158, KEEPCONSTFACES restores '0:plugin.§$∩$_ce18.§$' and '.§$←$_ce18.§$')
        // 'plugin' is the target of Method.invoke, in the try and in the bare block: a reflective call can run any
        // method on its target, so the JDK hint declares it modified since 2026-12-13 (maddi 7505b6ef0). 'name' is
        // the control for the block merge: it stays unmodified at every statement.
        assertEquals("[-, -] --> getPluginImageURL←$_ce33,getPluginImageURL.§$≺$_ce33,getPluginImageURL.§$←0:plugin*.§$",
                mlv.toString());
        ParameterInfo plugin = m.parameters().getFirst();
        assertTrue(plugin.analysis().getOrDefault(PropertyImpl.UNMODIFIED_PARAMETER, ValueImpl.BoolImpl.TRUE).isFalse());
        ParameterInfo name = m.parameters().get(1);
        assertTrue(name.analysis().getOrDefault(PropertyImpl.UNMODIFIED_PARAMETER, ValueImpl.BoolImpl.FALSE).isTrue());
        for (Statement st : m.methodBody().statements()) {
            VariableData vd = VariableDataImpl.of(st);
            assertNotNull(vd);
            for (VariableInfo vi : vd.variableInfoIterable()) {
                if (vi.variable() instanceof ParameterInfo pi && pi != plugin) {
                    assertTrue(vi.isUnmodified(), st.source().index() + " " + vi.variable());
                }
            }
        }
    }
}
