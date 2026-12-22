package io.codelaser.maddi.modification.link.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.stream.Collectors;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.link.CommonTest;
import io.codelaser.maddi.modification.prepwork.PrepAnalyzer;

/** CodeLaser/maddi-mod#280: a deeply immutable constant links nothing to anything. */
public class TestImmutableConstant extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.*;
            class X {
                static class M { int i; }
                record Own(String s) { }
                static final String STRING = "s";
                static final List<M> EMPTY = List.of();
                static final Map<String, M> EMPTY_MAP = Map.of();
                static final List<String> STRINGS = List.of("a");
                static final List<M> ONE = List.of(new M());
                static final List<M> MUTABLE = new ArrayList<>();
                static final Own OWN = new Own("a");
                List<M> f; List<M> g;
                static String string() { return STRING; }
                static List<M> empty() { return EMPTY; }
                static Map<String, M> emptyMap() { return EMPTY_MAP; }
                static List<String> strings() { return STRINGS; }
                static List<M> one() { return ONE; }
                static List<M> mutable() { return MUTABLE; }
                static Own own() { return OWN; }
                static List<M> choose(List<M> in) { return in.isEmpty() ? EMPTY : in; }
                void two(List<M> a, List<M> b) { f = a.isEmpty() ? EMPTY : a; g = b.isEmpty() ? EMPTY : b; }
                void twoOne(List<M> a, List<M> b) { f = a.isEmpty() ? ONE : a; g = b.isEmpty() ? ONE : b; }
            }
            """;

    @DisplayName("constants as link ends")
    @Test
    public void test() {
        TypeInfo X = javaInspector.parse("a.b.X", INPUT);
        new PrepAnalyzer(runtime, new PrepAnalyzer.Options.Builder().build()).doPrimaryType(X);
        LinkComputerImpl computer = new LinkComputerImpl(javaInspector);
        computer.doPrimaryType(X);
        String summaries = X.methods().stream().map(m -> m.name() + " " + m.analysis()
                .getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS, MethodLinkedVariablesImpl.class))
                .collect(Collectors.joining("\n"));
        // hidden content that is mutable (ONE), a mutable constant, and a type of the sources (Own): link ends as ever
        String always = """
                one [] --> one←X.ONE
                mutable [] --> mutable←X.MUTABLE
                own [] --> own←X.OWN
                """;
        String twoOne = "twoOne [0:a→this*.f,0:a→this*.g,0:a.§m≡this*.f.§m,0:a.§m≡this*.g.§m, "
                        + "1:b→this*.f,1:b→this*.g,1:b.§m≡this*.f.§m,1:b.§m≡this*.g.§m] --> -";
        if (Gate.isSet("IMMUTABLECONSTANT")) {
            // 'two': a goes into f, b into g
            assertEquals("""
                    string [] --> -
                    empty [] --> -
                    emptyMap [] --> -
                    strings [] --> -
                    """ + always + """
                    choose [-] --> choose←$_ce0,choose←0:in
                    two [0:a→this*.f,0:a.§m≡this*.f.§m, 1:b→this*.g,1:b.§m≡this*.g.§m] --> -
                    """ + twoOne, summaries);
        } else {
            // 'two': through EMPTY, a and b reach both fields
            assertEquals("""
                    string [] --> string←X.STRING
                    empty [] --> empty←X.EMPTY
                    emptyMap [] --> emptyMap←X.EMPTY_MAP
                    strings [] --> strings←X.STRINGS
                    """ + always + """
                    choose [-] --> choose←X.EMPTY,choose←0:in
                    two [0:a→this*.f,0:a→this*.g,0:a.§m≡this*.f.§m,0:a.§m≡this*.g.§m, 1:b→this*.f,1:b→this*.g,1:b.§m≡this*.f.§m,1:b.§m≡this*.g.§m] --> -
                    """ + twoOne, summaries);
        }
    }
}
