package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/**
 * CodeLaser/maddi-mod#278: a call that modifies its argument, used as the receiver of another call
 * ('finishS(t).toString()', 'finishF(t).join()'), lost that modification; bound to a local first, or passed as an
 * argument, it kept it. Gate NOCONSUMEDLINKED restores the loss.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class TestCallAsReceiverModifies extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package demo;
            import java.util.*;
            public class X {
                public static class Todo { public boolean done; public List<String> tags; }
                public static java.util.concurrent.CompletableFuture<Void> finishF(Todo t) {
                    t.done = true;
                    return java.util.concurrent.CompletableFuture.completedFuture(null);
                }
                public static StringBuilder finishS(Todo t) { t.done = true; return new StringBuilder(); }
                public static void recvPlain(Todo t) { finishF(t); }
                public static void recvJoin(Todo t) { finishF(t).join(); }
                public static void recvToString(Todo t) { finishS(t).toString(); }
                public static int recvLength(Todo t) { return finishS(t).length(); }
                public static void recvAppend(Todo t) { finishS(t).append("x"); }
                public static void recvLocal(Todo t) { StringBuilder sb = finishS(t); sb.toString(); }
                public static boolean argOfCall(Todo t) { return java.util.Objects.isNull(finishS(t)); }
            }
            """;

    private Map<String, String> cache;

    private String mod(String name) {
        if (cache == null) {
            TypeInfo x = javaInspector.parse("demo.X", INPUT);
            new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(x);
            LinkComputerImpl lc = new LinkComputerImpl(javaInspector);
            cache = new HashMap<>();
            x.recursiveSubTypeStream().flatMap(TypeInfo::constructorAndMethodStream)
                    .forEach(m -> cache.put(m.name(), "MOD[" + lc.doMethod(m).sortedModifiedString()
                            .replaceAll("demo\\.X\\.[a-zA-Z]+\\([^)]*\\):", "") + "]"));
        }
        return cache.get(name);
    }

    @Test
    public void test() {
        boolean off = System.getenv("NOCONSUMEDLINKED") != null;
        for (String m : List.of("recvPlain", "recvLocal", "argOfCall")) assertEquals("MOD[0:t]", mod(m), m);
        for (String m : List.of("recvJoin", "recvToString", "recvLength", "recvAppend")) {
            assertEquals(off ? "MOD[]" : "MOD[0:t]", mod(m), m);
        }
    }
}
