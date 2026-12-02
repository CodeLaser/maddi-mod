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

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.link.LinkComputer;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/*
 Jenkins' QueueItemAuthenticator ring (#158, 2026-12-02): a callee summary that says two unwraps return to the same
 object ('ret.delegate.delegate.delegate → ret.delegate') puts the caller's return value into an alias group with
 'a.delegate'; without it the return value is followed on its own. The two extractions give different natures on
 the same pairs. 'tied' has the identity, 'plain' does not.
 */
@EnabledIfEnvironmentVariable(named = "RVTRACE", matches = ".+", disabledReason = "CodeLaser/maddi-mod#158: a reproduction that prints the summaries; run with RVTRACE=<method name>")
public class TestGroupedReturnExtraction extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            class X {
                interface Spring { }
                interface Acegi { }
                static final class SpringImpl implements Spring {
                    Acegi delegate;
                    SpringImpl(Acegi delegate) { this.delegate = delegate; }
                }
                static final class AcegiImpl implements Acegi {
                    Spring delegate;
                    AcegiImpl(Spring delegate) { this.delegate = delegate; }
                }
                static final Acegi SYSTEM = new AcegiImpl(null);
                static Acegi fromSpring(Spring a) {
                    if (a instanceof SpringImpl) return ((SpringImpl) a).delegate;
                    return SYSTEM;
                }
                static Spring tie(AcegiImpl x) {
                    SpringImpl r = new SpringImpl(x);
                    x.delegate = r;
                    return r;
                }
                static Spring plain(AcegiImpl x) {
                    return new SpringImpl(x);
                }
                static Acegi tied(AcegiImpl x) {
                    Spring a = tie(x);
                    return a != null ? fromSpring(a) : null;
                }
                static Acegi untied(AcegiImpl x) {
                    Spring a = plain(x);
                    return a != null ? fromSpring(a) : null;
                }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        LinkComputer tlc = new LinkComputerImpl(javaInspector, LinkComputer.Options.PRODUCTION);
        tlc.doPrimaryType(X);
        for (String name : new String[]{"tie", "plain", "fromSpring", "tied", "untied"}) {
            System.out.println("SUMMARY " + name + " = " + summary(X, name));
        }
    }

    private static String summary(TypeInfo T, String name) {
        MethodInfo m = T.methods().stream().filter(mi -> mi.name().equals(name)).findFirst().orElseThrow();
        return String.valueOf(m.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                MethodLinkedVariablesImpl.class));
    }
}
