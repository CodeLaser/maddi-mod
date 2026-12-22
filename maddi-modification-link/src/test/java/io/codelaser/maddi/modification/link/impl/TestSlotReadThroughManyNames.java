package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/**
 * One slot of an array read through many names of the array: 'b[0] = s; r1 = b; x1 = r1[0]; r2 = b; x2 = r2[0]; ...'.
 * Each read takes the records of the slot's other spellings (IdSharedVariables.takeSourcesOfSlot), and becomes one
 * itself: without a check for records that are there already, they doubled per name. Guava ran out of memory on it
 * under COMBOLABELS (CodeLaser/maddi-mod#173).
 */
public class TestSlotReadThroughManyNames extends CommonTest {

    private static String source(int names) {
        StringBuilder sb = new StringBuilder("""
                package a.b;
                class X {
                    static Object read(Object s) {
                        Object[] b = new Object[2];
                        b[0] = s;
                """);
        for (int i = 1; i <= names; i++) {
            sb.append("        Object[] r").append(i).append(" = b;\n");
            sb.append("        Object x").append(i).append(" = r").append(i).append("[0];\n");
        }
        return sb.append("        return x").append(names).append(";\n    }\n}\n").toString();
    }

    private String links(int names) {
        TypeInfo X = javaInspector.parse("a.b.X", source(names));
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        MethodInfo read = X.findUniqueMethod("read", 1);
        return new LinkComputerImpl(javaInspector).doMethod(read).toString();
    }

    @DisplayName("the records of a slot do not double with every name it is read through")
    @Test
    public void manyNames() {
        String s = assertTimeoutPreemptively(Duration.ofSeconds(60), () -> links(24));
        assertEquals("[-] --> read←0:s", s);
    }
}
