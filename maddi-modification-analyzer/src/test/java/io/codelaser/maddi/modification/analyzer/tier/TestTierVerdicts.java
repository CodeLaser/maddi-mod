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
package io.codelaser.maddi.modification.analyzer.tier;

import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.analysis.Property;
import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.info.FieldInfo;
import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * The verdicts on the lower tiers, cemented: basic, then one complicated feature. The basic inputs of the link and analyzer test suites (level 'basic' in
 * {@code tiers/tier-map.tsv}, see {@link TestTierMap}) are analysed with the default configuration, each in an
 * inspector of its own, and every verdict -- modification, independence, immutability of each type, method,
 * parameter and field -- is compared with {@code tiers/verdicts-basic.txt}; the same for the one-feature tier in
 * {@code tiers/verdicts-one-feature.txt}, grouped by the feature. A change there is a change of behaviour
 * on the simplest code the engine sees, and needs a decision: {@code RATCHET_UPDATE=1} rewrites the file, and the
 * diff goes to review. Link strings are not part of it: they are the engine's internal spelling.
 */
public class TestTierVerdicts extends CommonTest {

    private static final int SHARE = Integer.parseInt(System.getenv().getOrDefault("TIERSHARE", "20"));

    private static final List<Property> TYPE = List.of(PropertyImpl.IMMUTABLE_TYPE, PropertyImpl.INDEPENDENT_TYPE);
    private static final List<Property> METHOD = List.of(PropertyImpl.NON_MODIFYING_METHOD,
            PropertyImpl.INDEPENDENT_METHOD);
    private static final List<Property> PARAMETER = List.of(PropertyImpl.UNMODIFIED_PARAMETER,
            PropertyImpl.INDEPENDENT_PARAMETER);
    private static final List<Property> FIELD = List.of(PropertyImpl.UNMODIFIED_FIELD, PropertyImpl.INDEPENDENT_FIELD);

    @Test
    public void basic() throws IOException {
        check("basic", level -> "basic".equals(level[0]) ? "" : null);
    }

    /**
     * The inputs with exactly one complicated feature, grouped by that feature: a change in one group concerns that
     * one mechanism, on code that is otherwise basic.
     */
    @Test
    public void oneFeature() throws IOException {
        check("one-feature", level -> {
            if (!"1".equals(level[0])) return null;
            return Arrays.stream(level[1].split(",")).filter(TierFeatures.COMPLICATED::contains).findFirst()
                    .orElseThrow() + " ";
        });
    }

    /**
     * @param group from the map's level and feature columns, the group an input belongs to (a prefix of its section
     *              header), or null when the tier does not take it
     */
    private void check(String tier, Function<String[], String> group) throws IOException {
        Map<String, String> groups = new HashMap<>();
        for (String line : Files.readAllLines(Path.of(TestTierMap.MAP))) {
            if (line.startsWith("#")) continue;
            String[] f = line.split("\t", -1);
            String g = group.apply(new String[]{f[3], f[4]});
            if (g != null) groups.put(f[0] + "\t" + f[1] + "\t" + f[2], g);
        }
        SortedMap<String, String> sections = new TreeMap<>();
        int count = 0;
        for (TierInputs.Input input : TierInputs.all()) {
            String g = groups.get(input.key());
            if (g == null) continue;
            // a fresh inspector every SHARE inputs: the inputs live in packages of their own, so they do not see
            // each other; sharing makes the run several times faster and leaves every verdict as it was
            if (count++ % SHARE == 0) {
                CommonTest.AnalyzerBundle b = buildAnalyzerBundle();
                javaInspector = b.javaInspector();
                prepAnalyzer = b.prepAnalyzer();
            }
            sections.put("== " + g + input.module() + " " + input.testClass() + " " + input.id(), verdicts(input));
        }
        StringBuilder sb = new StringBuilder();
        sections.forEach((h, v) -> sb.append(h).append('\n').append(v));
        Path file = Path.of("src/test/resources/tiers/verdicts-" + tier + ".txt");
        if (System.getenv("RATCHET_UPDATE") != null) {
            Files.writeString(file, sb.toString());
            return;
        }
        String expected = Files.readString(file);
        String actual = sb.toString();
        if (!expected.equals(actual)) {
            Path written = Path.of("build/tiers/verdicts-" + tier + ".actual.txt");
            Files.createDirectories(written.getParent());
            Files.writeString(written, actual);
            fail("the verdicts on the " + tier + " tier changed (all of them in " + written.toAbsolutePath()
                 + "); review, then RATCHET_UPDATE=1\n" + changes(expected, actual));
        }
    }

    private String verdicts(TierInputs.Input input) throws IOException {
        StringBuilder sb = new StringBuilder();
        TypeInfo t;
        try {
            t = javaInspector.parse(input.fqn(), input.text());
            // every top-level type of the input, not only the one named: a helper class beside it is part of it
            List<Info> order = prepAnalyzer.doPrimaryTypes(Set.copyOf(t.compilationUnit().types()));
            new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().build())
                    .analyze(order);
        } catch (RuntimeException | AssertionError e) {
            // a crash is a verdict too; the inspector may be half-way, so the next input gets a fresh one
            CommonTest.AnalyzerBundle b = buildAnalyzerBundle();
            javaInspector = b.javaInspector();
            prepAnalyzer = b.prepAnalyzer();
            return "CRASH " + e.getClass().getSimpleName() + "\n";
        }
        String prefix = input.fqn().substring(0, input.fqn().lastIndexOf('.') + 1);
        t.compilationUnit().types().stream().flatMap(TypeInfo::recursiveSubTypeStream)
                .sorted(Comparator.comparing(TypeInfo::fullyQualifiedName)).forEach(ti -> {
            line(sb, prefix, ti.fullyQualifiedName(), ti, TYPE);
            for (FieldInfo fi : ti.fields()) line(sb, prefix, fi.fullyQualifiedName(), fi, FIELD);
            ti.constructorAndMethodStream().sorted(Comparator.comparing(MethodInfo::fullyQualifiedName))
                    .forEach(mi -> {
                        if (!mi.isConstructor()) line(sb, prefix, mi.fullyQualifiedName(), mi, METHOD);
                        for (ParameterInfo pi : mi.parameters()) {
                            line(sb, prefix, mi.fullyQualifiedName() + ":" + pi.index() + ":" + pi.name(), pi,
                                    PARAMETER);
                        }
                    });
        });
        return sb.toString();
    }

    // the changed lines, each under the input it belongs to
    static String changes(String expected, String actual) {
        Map<String, List<String>> e = sections(expected), a = sections(actual);
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (String section : new TreeSet<>(union(e.keySet(), a.keySet()))) {
            List<String> el = e.getOrDefault(section, List.of()), al = a.getOrDefault(section, List.of());
            if (el.equals(al)) continue;
            sb.append(section).append('\n');
            for (String l : el) if (!al.contains(l)) { sb.append("  - ").append(l).append('\n'); n++; }
            for (String l : al) if (!el.contains(l)) { sb.append("  + ").append(l).append('\n'); n++; }
        }
        return n + " lines differ\n" + sb;
    }

    private static Set<String> union(Set<String> a, Set<String> b) {
        Set<String> s = new HashSet<>(a);
        s.addAll(b);
        return s;
    }

    private static Map<String, List<String>> sections(String text) {
        Map<String, List<String>> map = new LinkedHashMap<>();
        List<String> current = null;
        for (String l : text.split("\n")) {
            if (l.startsWith("== ")) map.put(l, current = new ArrayList<>());
            else if (current != null && !l.isEmpty()) current.add(l);
        }
        return map;
    }

    private static void line(StringBuilder sb, String prefix, String name, Info info, List<Property> properties) {
        sb.append(name.replace(prefix, "")).append(' ');
        sb.append(properties.stream().map(p -> {
            Value v = info.analysis().getOrNull(p, Value.class);
            return p.key() + "=" + (v == null ? "-" : v.toString());
        }).collect(Collectors.joining(" "))).append('\n');
    }
}
