package io.codelaser.maddi.modification.analyzer.modification;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * CodeLaser/maddi-mod#266: the static state of the primary type, the enclosing types included, is a method's own (road
 * §050), so a nested builder that changes it is modifying and has no static side effect. The object that 'Appender.ref'
 * shares with a static map is not modified by Appender through that field: it is the field's dependence that says it
 * can change (#288).
 */
public class TestStaticStateOfEnclosingClass extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.util.HashMap;
            import java.util.Map;
            import java.util.concurrent.atomic.AtomicReference;
            class Appender {
                private static final Map<String, StringBuilder> BUFFERS = new HashMap<>();
                private static final Map<String, AtomicReference<StringBuilder>> REFS = new HashMap<>();
                private final String name;
                private final StringBuilder buffer;
                private AtomicReference<StringBuilder> ref;
                private Appender(String name, StringBuilder buffer) { this.name = name; this.buffer = buffer; }
                private Appender(String name, AtomicReference<StringBuilder> ref) {
                    this.name = name;
                    this.buffer = null;
                    this.ref = ref;
                }
                String contents() { return ref.get().toString(); }
                private static synchronized AtomicReference<StringBuilder> refFor(String name, int size) {
                    AtomicReference<StringBuilder> ref = REFS.get(name);
                    if (ref == null) {
                        ref = new AtomicReference<>(new StringBuilder(size));
                        REFS.put(name, ref);
                    } else if (ref.get().capacity() != size) {
                        ref.set(new StringBuilder(size));
                    }
                    return ref;
                }
                private static synchronized StringBuilder bufferFor(String name) {
                    StringBuilder buffer = BUFFERS.get(name);
                    if (buffer == null) {
                        buffer = new StringBuilder();
                        BUFFERS.put(name, buffer);
                    }
                    return buffer;
                }
                static class Registry {
                    private static final Map<String, StringBuilder> BUFFERS = new HashMap<>();
                    private static final Map<String, AtomicReference<StringBuilder>> REFS = new HashMap<>();
                    static synchronized AtomicReference<StringBuilder> refFor(String name, int size) {
                        AtomicReference<StringBuilder> ref = REFS.get(name);
                        if (ref == null) {
                            ref = new AtomicReference<>(new StringBuilder(size));
                            REFS.put(name, ref);
                        } else if (ref.get().capacity() != size) {
                            ref.set(new StringBuilder(size));
                        }
                        return ref;
                    }
                    static synchronized StringBuilder bufferFor(String name) {
                        StringBuilder buffer = BUFFERS.get(name);
                        if (buffer == null) {
                            buffer = new StringBuilder();
                            BUFFERS.put(name, buffer);
                        }
                        return buffer;
                    }
                }
                static class Builder {
                    private String name = "memory";
                    Builder setName(String name) { this.name = name; return this; }
                    Appender build() { return new Appender(name, bufferFor(name)); }
                }
                static class RegistryBuilder {
                    private String name = "memory";
                    Appender build() { return new Appender(name, Registry.bufferFor(name)); }
                }
                static class ResizingBuilder {
                    private String name = "memory";
                    private int size = 100;
                    Appender build() { return new Appender(name, refFor(name, size)); }
                }
                static class RegistryResizingBuilder {
                    private String name = "memory";
                    private int size = 100;
                    Appender build() { return new Appender(name, Registry.refFor(name, size)); }
                }
                static class PlainBuilder {
                    private String name = "memory";
                    Appender build() { return new Appender(name, new StringBuilder()); }
                }
            }
            """;

    @Test
    public void test() {
        TypeInfo appender = javaInspector.parse("a.b.Appender", INPUT);
        List<Info> ao = prepWork(appender);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setModificationViaReachability(true)
                .setStopWhenCycleDetectedAndNoImprovements(true)
                .setFaultTolerant(true)
                .build()).analyze(ao);
        StringBuilder sb = new StringBuilder();
        for (String builder : List.of("PlainBuilder", "RegistryBuilder", "Builder",
                "RegistryResizingBuilder", "ResizingBuilder")) {
            MethodInfo build = appender.findSubType(builder).findUniqueMethod("build", 0);
            ValueImpl.BoolImpl sse = build.analysis().getOrNull(PropertyImpl.STATIC_SIDE_EFFECTS_METHOD,
                    ValueImpl.BoolImpl.class);
            sb.append(builder).append(".build nonModifying=").append(build.isNonModifying())
                    .append(" staticSideEffects=").append(sse != null && sse.isTrue()).append('\n');
        }
        ValueImpl.BoolImpl unmodified = appender.getFieldByName("ref", true).analysis()
                .getOrNull(PropertyImpl.UNMODIFIED_FIELD, ValueImpl.BoolImpl.class);
        sb.append("Appender.ref modified=").append(unmodified != null && !unmodified.isTrue()).append('\n');
        Value.Independent independent = appender.getFieldByName("ref", true).analysis()
                .getOrNull(PropertyImpl.INDEPENDENT_FIELD, ValueImpl.IndependentImpl.class);
        sb.append("Appender.ref ").append(independent).append('\n');
        assertEquals("""
                PlainBuilder.build nonModifying=true staticSideEffects=false
                RegistryBuilder.build nonModifying=false staticSideEffects=false
                Builder.build nonModifying=false staticSideEffects=false
                RegistryResizingBuilder.build nonModifying=false staticSideEffects=false
                ResizingBuilder.build nonModifying=false staticSideEffects=false
                Appender.ref modified=false
                Appender.ref @Dependent
                """, sb.toString());
    }
}
