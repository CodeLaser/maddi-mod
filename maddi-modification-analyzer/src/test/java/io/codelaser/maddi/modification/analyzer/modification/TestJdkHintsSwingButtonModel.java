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
 * The JDK hints for the interface {@code javax.swing.ButtonModel} (maddi, {@code jdk/JavaxSwing.java}). In
 * {@code DefaultButtonModel}, the JDK's implementation, {@code isSelected()} and {@code isArmed()} only read the
 * {@code stateMask} field; {@code setSelected(boolean)} writes it and fires events.
 * <p>
 * Without a hint, an abstract method that no class in the analysed code implements counts as modifying its object
 * (maddi-mod 7ee09acce). On devel a994033f8, before these hints, the analysis computed {@code getStatus} and
 * {@code viaLocal} as modifying, in both modes.
 */
public class TestJdkHintsSwingButtonModel extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import javax.swing.JCheckBox;
            class MixedCheckBox extends JCheckBox {
                public boolean getStatus() {
                    return getModel().isSelected() && !getModel().isArmed();
                }
                // the same read, through a local variable
                public boolean viaLocal() { javax.swing.ButtonModel bm = getModel(); return bm.isSelected(); }
                // control: setSelected modifies the model, which getModel() returns
                public void select() {
                    getModel().setSelected(true);
                }
            }
            """;

    public TestJdkHintsSwingButtonModel() {
        // the Swing hints are only loaded when the module that declares javax.swing is on the class path
        super("jmod:java.desktop");
    }

    @Test
    public void defaultMode() {
        run(false);
    }

    @Test
    public void modificationReachability() {
        run(true);
    }

    private void run(boolean modificationViaReachability) {
        TypeInfo X = javaInspector.parse("a.b.MixedCheckBox", INPUT);
        List<Info> ao = prepWork(X);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(modificationViaReachability).build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String name : List.of("getStatus", "viaLocal", "select")) {
            MethodInfo m = X.findUniqueMethod(name, 0);
            sb.append(name).append('=').append(m.isNonModifying() ? "N" : "M").append(' ');
        }
        // what the JDK source does: getStatus and viaLocal only read the model; select writes it
        assertEquals("getStatus=N viaLocal=N select=M ", sb.toString(),
                "per method of MixedCheckBox, N non-modifying or M modifying. Expected: what the JDK source does. "
                + "Actual: what the analysis computes with the JDK hints, modification reachability "
                + (modificationViaReachability ? "on" : "off"));
    }
}
