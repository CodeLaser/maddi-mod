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
import io.codelaser.maddi.modification.analyzer.IteratingAnalyzer;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * The verdicts on the lower tiers, cemented: basic, then one complicated feature. The basic inputs of the link and analyzer test suites (level 'basic' in
 * {@code tiers/tier-map.tsv}, see {@link TestTierMap}) are analysed with the default configuration, each in an
 * inspector of its own, and every verdict -- modification, independence, immutability of each type, method,
 * parameter and field -- is compared with {@code tiers/verdicts-basic.txt}; the same for the one-feature tier in
 * {@code tiers/verdicts-one-feature.txt}, grouped by the feature. A change there is a change of behaviour
 * on the simplest code the engine sees, and needs a decision: {@code RATCHET_UPDATE=1} rewrites the file, and the
 * diff goes to review. Link strings are not part of it: they are the engine's internal spelling.
 * <p>
 * Each tier is analysed twice: with production's configuration ({@link TierInputs#productionConfiguration()}, the
 * file named above) and with one pass finished pessimistically ({@code verdicts-<tier>-onepass.txt}): every value not
 * settled after the first pass at its weak end. That is a lower bound: by monotonicity, more passes may only make a
 * verdict stronger (modified to unmodified, dependent to independent, up the immutability order). The plain first
 * pass is no bound: its unsettled values are optimistic (a field reads unmodified until the method writing it has
 * been seen; 31 such lines when this was tried). Every verdict that went the other way, or that
 * production leaves undecided where the first pass decided, is listed in {@code verdicts-<tier>-direction.txt}, under
 * the same ratchet: each line there is a monotonicity question to answer, and the list may only shrink.
 * <p>
 * Production's configuration includes the nullability pass, as the IDE daemon runs it: the production files carry
 * nullabilityMethod/Parameter/Field (N not null, Q nullable, U unknown; type arguments in parentheses). The pass
 * changes no modification or independence verdict on these inputs (measured when it was added). The one-pass files
 * have no such column.
 */
public class TestTierVerdicts extends CommonTest {

    // the modules some inputs' own test classes add (TestLoggerModification java.logging, TestVarious2 java.desktop):
    // without them those inputs run without their hints, and their verdicts are not the ones their tests pin
    public TestTierVerdicts() {
        super(TierInputs.JMODS);
    }

    private static final int SHARE = Integer.parseInt(System.getenv().getOrDefault("TIERSHARE", "20"));

    private static final List<Property> TYPE = List.of(PropertyImpl.IMMUTABLE_TYPE, PropertyImpl.INDEPENDENT_TYPE);
    private static final List<Property> METHOD = List.of(PropertyImpl.NON_MODIFYING_METHOD,
            PropertyImpl.INDEPENDENT_METHOD, PropertyImpl.NULLABILITY_METHOD);
    private static final List<Property> PARAMETER = List.of(PropertyImpl.UNMODIFIED_PARAMETER,
            PropertyImpl.INDEPENDENT_PARAMETER, PropertyImpl.NULLABILITY_PARAMETER);
    private static final List<Property> FIELD = List.of(PropertyImpl.UNMODIFIED_FIELD, PropertyImpl.INDEPENDENT_FIELD, PropertyImpl.NULLABILITY_FIELD);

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
            return TierFeatures.concepts(Arrays.asList(level[1].split(","))).getFirst() + " ";
        });
    }

    /**
     * @param group from the map's level and feature columns, the group an input belongs to (a prefix of its section
     *              header), or null when the tier does not take it
     */
    private void check(String tier, Function<String[], String> group) throws IOException {
        SortedMap<String, String> production = sections(group, TierInputs.productionConfiguration());
        SortedMap<String, String> onePass = sections(group, new IteratingAnalyzerImpl.ConfigurationBuilder().setFinishPessimistically(true).build());
        List<String> failures = new ArrayList<>();
        compare(tier, text(production), failures);
        compare(tier + "-onepass", text(onePass), failures);
        compare(tier + "-direction", direction(onePass, production), failures);
        if (!failures.isEmpty()) fail(String.join("\n", failures));
    }

    private static String text(SortedMap<String, String> sections) {
        StringBuilder sb = new StringBuilder();
        sections.forEach((h, v) -> sb.append(h).append('\n').append(v));
        return sb.toString();
    }

    private SortedMap<String, String> sections(Function<String[], String> group, IteratingAnalyzer.Configuration configuration)
            throws IOException {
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
            sections.put("== " + g + input.module() + " " + input.testClass() + " " + input.id(),
                    verdicts(input, configuration));
        }
        return sections;
    }

    private static void compare(String name, String actual, List<String> failures) throws IOException {
        Path file = Path.of("src/test/resources/tiers/verdicts-" + name + ".txt");
        if (System.getenv("RATCHET_UPDATE") != null) {
            Files.writeString(file, actual);
            return;
        }
        String expected = Files.exists(file) ? Files.readString(file) : "";
        if (!expected.equals(actual)) {
            Path written = Path.of("build/tiers/verdicts-" + name + ".actual.txt");
            Files.createDirectories(written.getParent());
            Files.writeString(written, actual);
            failures.add("verdicts-" + name + " changed (all of it in " + written.toAbsolutePath()
                         + "); review, then RATCHET_UPDATE=1\n" + changes(expected, actual));
        }
    }

    /*
     The verdicts that go the wrong way from the first pass to production: per element and property, the first pass's
     value, '->', production's. Undecided to decided is fine; decided to undecided is listed ('lost').
     */
    static String direction(SortedMap<String, String> onePass, SortedMap<String, String> production) {
        StringBuilder sb = new StringBuilder();
        production.forEach((section, text) -> {
            String before = onePass.get(section);
            if (before == null || text.startsWith("CRASH") || before.startsWith("CRASH")) return;
            Map<String, Map<String, String>> first = values(before), last = values(text);
            List<String> lines = new ArrayList<>();
            last.forEach((element, properties) -> properties.forEach((property, value) -> {
                String old = first.getOrDefault(element, Map.of()).get(property);
                if (old == null) return;
                Integer o = rank(property, old), n = rank(property, value);
                if (o == null) return;
                if (n == null) lines.add(element + " " + property + " " + old + " -> - (lost)");
                else if (n < o) lines.add(element + " " + property + " " + old + " -> " + value);
            }));
            if (!lines.isEmpty()) {
                sb.append(section).append('\n');
                lines.forEach(l -> sb.append(l).append('\n'));
            }
        });
        return sb.toString();
    }

    // element -> property -> value, from 'name key=value key=value'; a value may hold spaces, a key starts a word
    private static Map<String, Map<String, String>> values(String text) {
        Map<String, Map<String, String>> map = new LinkedHashMap<>();
        for (String line : text.split("\n")) {
            if (line.isEmpty()) continue;
            int space = line.indexOf(' ');
            if (space < 0) continue;
            String element = line.substring(0, space);
            Map<String, String> properties = new LinkedHashMap<>();
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile(" ([a-zA-Z]+)=(.*?)(?= [a-zA-Z]+=|$)").matcher(line.substring(space));
            while (m.find()) properties.put(m.group(1), m.group(2));
            map.put(element, properties);
        }
        return map;
    }

    // the strength of a value, higher is stronger; null for undecided ('-') or a value not ranked
    static Integer rank(String property, String value) {
        if ("-".equals(value)) return null;
        if (property.startsWith("independent")) {
            if (value.startsWith("@Dependent")) return 0;
            if (value.startsWith("@Independent(hc=true")) return 1;
            if (value.startsWith("@Independent")) return 2;
            return null;
        }
        if (property.equals("immutableType")) {
            if (value.startsWith("@Mutable")) return 0;
            if (value.startsWith("@FinalFields")) return 1;
            if (value.startsWith("@Immutable(hc=true")) return 2;
            if (value.startsWith("@Immutable")) return 3;
            return null;
        }
        return switch (value) {
            case "false" -> 0;
            case "true" -> 1;
            default -> null;
        };
    }

    private String verdicts(TierInputs.Input input, IteratingAnalyzer.Configuration configuration) throws IOException {
        StringBuilder sb = new StringBuilder();
        TypeInfo t;
        try {
            t = javaInspector.parse(input.fqn(), input.text());
            // every top-level type of the input, not only the one named: a helper class beside it is part of it
            List<Info> order = prepAnalyzer.doPrimaryTypes(Set.copyOf(t.compilationUnit().types()));
            new IteratingAnalyzerImpl(javaInspector, configuration).analyze(order);
        } catch (RuntimeException | AssertionError e) {
            // a crash is a verdict too; the inspector may be half-way, so the next input gets a fresh one
            CommonTest.AnalyzerBundle b = buildAnalyzerBundle();
            javaInspector = b.javaInspector();
            prepAnalyzer = b.prepAnalyzer();
            return "CRASH " + e.getClass().getSimpleName() + "\n";
        }
        String prefix = input.fqn().substring(0, input.fqn().lastIndexOf('.') + 1);
        // the nullability columns only where the configuration computes them (production's, as the IDE daemon runs it)
        boolean nullability = configuration.nullability();
        Function<List<Property>, List<Property>> shown = ps -> nullability ? ps
                : ps.stream().filter(p -> !p.key().startsWith("nullability")).toList();
        t.compilationUnit().types().stream().flatMap(TypeInfo::recursiveSubTypeStream)
                .sorted(Comparator.comparing(TypeInfo::fullyQualifiedName)).forEach(ti -> {
            line(sb, prefix, ti.fullyQualifiedName(), ti, shown.apply(TYPE));
            for (FieldInfo fi : ti.fields()) line(sb, prefix, fi.fullyQualifiedName(), fi, shown.apply(FIELD));
            ti.constructorAndMethodStream().sorted(Comparator.comparing(MethodInfo::fullyQualifiedName))
                    .forEach(mi -> {
                        if (!mi.isConstructor()) line(sb, prefix, mi.fullyQualifiedName(), mi, shown.apply(METHOD));
                        for (ParameterInfo pi : mi.parameters()) {
                            line(sb, prefix, mi.fullyQualifiedName() + ":" + pi.index() + ":" + pi.name(), pi,
                                    shown.apply(PARAMETER));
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
