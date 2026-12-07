package io.codelaser.maddi.modification.analyzer.modification;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;

/**
 * An element of an immutable type cannot be modified, so handing it to a modifying parameter does not modify the
 * array it came from (WriteLinksAndModification.elementCanBeModified, gate NOIMMUTABLEELEMENTCUT). Formatter.format's
 * Object... is @Modified: the loop variable reads modified, and 'bytes.§$s ∋ b' carried that to bytes. Position
 * identity (776ba348d) gave the for-each's loop variable its '∈' link, which opened three reverse divergences on the
 * clone bench (convertToHexValue, bytesToHexString, hashToString).
 */
public class TestImmutableElementCut extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            import java.util.Formatter;
            import java.util.List;

            public class X {
                public static String bytesToHexString(byte[] bytes) {
                    Formatter formatter = new Formatter();
                    for (byte what : bytes) {
                        formatter.format("%02x", what);
                    }
                    return formatter.toString();
                }
                public static String strings(String[] strings) {
                    Formatter formatter = new Formatter();
                    for (String what : strings) {
                        formatter.format("%s", what);
                    }
                    return formatter.toString();
                }
                public static void lists(List<StringBuilder> builders) {
                    for (StringBuilder sb : builders) {
                        sb.append('.');
                    }
                }
            }
            """;

    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("X", INPUT);
        List<Info> ao = prepWork(X);
        analyzer.go(ao);
        assertTrue(X.findUniqueMethod("bytesToHexString", 1).parameters().getFirst().isUnmodified());
        assertTrue(X.findUniqueMethod("strings", 1).parameters().getFirst().isUnmodified());
        // a mutable element still modifies its container
        assertFalse(X.findUniqueMethod("lists", 1).parameters().getFirst().isUnmodified());
    }
}
