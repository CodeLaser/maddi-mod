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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.info.*;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.prepwork.callgraph.LazyCacheField;

/**
 * The tier inputs for a run-time check of maddi's claims: each input's source, compiled as it stands, and maddi's
 * verdicts on it, one line per method: owner (internal name), name, parameter types as in source, the targets'
 * modification claims (deep then structural; U unmodified, M modified) and the independence claims (I independent,
 * H but for hidden content; dependent is no claim), and '@memo owner.field' for a lazily cached field. An input that
 * carries maddi annotations is marked 'contract': its claims follow what the annotations declare, which a run may
 * contradict on purpose. Opt-in: TIEREXPORT=&lt;dir&gt;, TIERLEVELS=basic,1 (the default) for the tiers.
 */
public class TestTierExport extends CommonTest {

    // the modules some inputs' own test classes add (TestLoggerModification java.logging, TestVarious2 java.desktop):
    // without them those inputs run without their hints, and their verdicts are not the ones their tests pin
    public TestTierExport() {
        super(TierInputs.JMODS);
    }

    private static final Pattern CONTRACT = Pattern.compile("@(IgnoreModifications|Immutable|ImmutableContainer"
            + "|FinalFields|Independent|Dependent|NotModified|Modified|Container|Identity|Fluent|Mark|Only|TestMark"
            + "|UtilityClass|Owned|Fresh|Borrowed|Final|AllowsInterrupt|Commutable|GetSet|StaticSideEffects)\\b");
    @Test
    public void export() throws IOException {
        String dir = System.getenv("TIEREXPORT");
        Assumptions.assumeTrue(dir != null);
        Path out = Path.of(dir);
        Set<String> levels = Set.of(System.getenv().getOrDefault("TIERLEVELS", "basic,1").split(","));
        Map<String, String> level = new HashMap<>(), features = new HashMap<>();
        for (String line : Files.readAllLines(Path.of(TestTierMap.MAP))) {
            if (line.startsWith("#")) continue;
            String[] f = line.split("\t", -1);
            level.put(f[0] + "\t" + f[1] + "\t" + f[2], f[3]);
            features.put(f[0] + "\t" + f[1] + "\t" + f[2], f[4]);
        }
        List<String> verdicts = new ArrayList<>(), inputs = new ArrayList<>();
        int count = 0;
        for (TierInputs.Input input : TierInputs.all()) {
            String lv = level.get(input.key());
            if (lv == null || !levels.contains(lv)) continue;
            if (count++ % 20 == 0) {
                CommonTest.AnalyzerBundle b = buildAnalyzerBundle();
                javaInspector = b.javaInspector();
                prepAnalyzer = b.prepAnalyzer();
            }
            TypeInfo t;
            try {
                t = javaInspector.parse(input.fqn(), input.text());
                List<Info> order = prepAnalyzer.doPrimaryTypes(Set.copyOf(t.compilationUnit().types()));
                new IteratingAnalyzerImpl(javaInspector, TierInputs.productionConfiguration()).analyze(order);
            } catch (RuntimeException | AssertionError e) {
                CommonTest.AnalyzerBundle b = buildAnalyzerBundle();
                javaInspector = b.javaInspector();
                prepAnalyzer = b.prepAnalyzer();
                continue;
            }
            String pkg = input.fqn().substring(0, input.fqn().lastIndexOf('.'));
            // the file is named after the public top-level type, else after the first
            TypeInfo named = t.compilationUnit().types().stream().filter(TypeInfo::isPublic).findFirst().orElse(t);
            Path file = out.resolve("src").resolve(pkg.replace('.', '/')).resolve(named.simpleName() + ".java");
            Files.createDirectories(file.getParent());
            Files.writeString(file, input.text());
            boolean contract = CONTRACT.matcher(input.text()).find();
            inputs.add(input.key() + "\t" + lv + "\t" + features.get(input.key()) + "\t" + pkg + "\t"
                       + (contract ? "contract" : "-"));
            t.compilationUnit().types().stream().flatMap(TypeInfo::recursiveSubTypeStream).forEach(ti -> {
                ti.methodStream().forEach(mi -> line(ti, mi, verdicts));
                // a lazily cached value: its write is no modification (the agent's memo excuse)
                for (FieldInfo fi : ti.fields()) {
                    if (LazyCacheField.isMemoSlot(fi)) {
                        verdicts.add("@memo\t" + ti.binaryName().replace('.', '/') + "." + fi.name());
                    }
                }
            });
        }
        Files.write(out.resolve("verdicts.tsv"), verdicts);
        Files.write(out.resolve("inputs.tsv"), inputs);
    }

    private static void line(TypeInfo ti, MethodInfo mi, List<String> lines) {
        List<String> targets = new ArrayList<>(), independence = new ArrayList<>();
        if (!mi.isStatic()) {
            targets.add("this=" + code(mi.isNonModifying(),
                    bool(mi.analysis().getOrDefault(PropertyImpl.STRUCTURALLY_NON_MODIFYING_METHOD, ValueImpl.BoolImpl.FALSE))));
        }
        String r = ind(mi.analysis().getOrDefault(PropertyImpl.INDEPENDENT_METHOD, ValueImpl.IndependentImpl.DEPENDENT));
        if (r != null && !mi.isStatic()) independence.add("return=" + r);
        for (ParameterInfo pi : mi.parameters()) {
            if (pi.analysis().getOrDefault(PropertyImpl.IGNORE_MODIFICATIONS_PARAMETER, ValueImpl.BoolImpl.FALSE).isTrue()) continue;
            String p = ind(pi.analysis().getOrDefault(PropertyImpl.INDEPENDENT_PARAMETER, ValueImpl.IndependentImpl.DEPENDENT));
            if (p != null && !mi.isStatic()) independence.add(pi.index() + "=" + p);
            if (pi.parameterizedType().isPrimitiveExcludingVoid()) continue;
            targets.add(pi.index() + "=" + code(pi.isUnmodified(),
                    bool(pi.analysis().getOrDefault(PropertyImpl.STRUCTURALLY_UNMODIFIED_PARAMETER, ValueImpl.BoolImpl.FALSE))));
        }
        if (targets.isEmpty() && independence.isEmpty()) return;
        String types = mi.parameters().isEmpty() ? "-"
                : mi.parameters().stream().map(p -> typeName(p.parameterizedType())).collect(Collectors.joining(","));
        lines.add(ti.binaryName().replace('.', '/') + "\t" + mi.name() + "\t" + types + "\t"
                  + (targets.isEmpty() ? "-" : String.join(",", targets)) + "\t"
                  + (independence.isEmpty() ? "-" : String.join(",", independence)));
    }

    private static boolean bool(Value.Bool b) {
        return b.isTrue();
    }

    private static String code(boolean deep, boolean structural) {
        return (deep ? "U" : "M") + (deep || structural ? "U" : "M");
    }

    private static String ind(Value.Independent v) {
        if (v.toString().contains("[")) return null; // dependent exceptions: no claim
        return v.isIndependent() ? "I" : v.isIndependentHc() ? "H" : null;
    }

    private static String typeName(ParameterizedType pt) {
        String base = pt.typeParameter() != null ? pt.typeParameter().simpleName()
                : pt.typeInfo() != null ? pt.typeInfo().fullyQualifiedName() : "?";
        return base + "[]".repeat(pt.arrays());
    }
}
