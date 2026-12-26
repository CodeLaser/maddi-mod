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

package io.codelaser.maddi.aapi.parser;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import io.codelaser.maddi.annotation.Immutable;
import io.codelaser.maddi.cst.api.analysis.Property;
import io.codelaser.maddi.cst.api.analysis.PropertyValueMap;
import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.api.element.Element;
import io.codelaser.maddi.cst.api.element.SourceSet;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.api.type.ParameterizedType;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.inspection.api.integration.JavaInspector;
import io.codelaser.maddi.inspection.openjdk.JavaInspectorImpl;
import io.codelaser.maddi.inspection.resource.InputConfigurationImpl;
import io.codelaser.maddi.inspection.resource.SourceSetImpl;
import io.codelaser.maddi.modification.prepwork.io.DecoratorImpl;
import io.codelaser.maddi.modification.prepwork.io.LoadAnalysisResults;

/**
 * Writes first-cut analysis hint sources for a whole library, from its JAR: one {@code PACKAGE_NAME} class per
 * library package, one {@code $}-suffixed shadow per public type (use case 3, but jar-driven rather than
 * call-frequency driven). Run as {@code ./gradlew :maddi-aapi-parser:composeAnalysisHints} with
 * <ul>
 *     <li>{@code -Pmaddi.compose.anchor=io.vavr.Value,io.vavr.match.annotation.Patterns} -- a class of the
 *     library, then one class of each jar its class files refer to; the jars are found on this module's test class
 *     path (add the dependency as {@code testImplementation} first);</li>
 *     <li>{@code -Pmaddi.compose.packages=io.vavr} -- the package prefix to compose;</li>
 *     <li>optionally {@code -Pmaddi.compose.exclude=org.eclipse.collections.api.block,.primitive} -- comma-separated:
 *     a package prefix (no type under it is composed), or, starting with a dot, a package-name segment
 *     ({@code .primitive} leaves out every {@code ..primitive} and {@code ..primitive.x} package). Eclipse Collections
 *     is three quarters generated primitive specialisations of the object pattern; the hints cover the object
 *     API;</li>
 *     <li>{@code -Pmaddi.compose.target=io.codelaser.maddi.aapi.archive.libs.vavr} -- the hints package;</li>
 *     <li>{@code -Pmaddi.compose.out=../../maddi/maddi-aapi-archive/src/main/java} -- the source root to write into;</li>
 *     <li>optionally {@code -Pmaddi.compose.preload=dir1,dir2} -- analysis results (e.g. from a SOURCE run of the
 *     library, {@code --analysis-results-dir}) to load onto the jar's types first, so that the shadows carry the
 *     COMPUTED verdicts as their starting annotations;</li>
 *     <li>optionally {@code -Pmaddi.compose.notes=../../maddi/maddi-aapi-archive/.../libs/vavr/VAVR.md} -- the library report,
 *     whose tables ({@code | `type` | computed | expected | gap |}, and {@code `type#method`} member rows) state the
 *     library's SEMANTIC verdicts. Where an expected cell is nothing but annotations, it overwrites the computed
 *     verdict before printing (see {@link #applyExpected}): hints exist so that a client's analysis sees what the
 *     library means, as the JDK hints do. The computed verdict stays visible in the type's comment.</li>
 * </ul>
 * See the library's report next to the output for what the hints state and what they cannot.
 */
public class ComposeAnalysisHints {
    private static final Logger LOGGER = LoggerFactory.getLogger(ComposeAnalysisHints.class);

    public static void main(String[] args) throws IOException, ClassNotFoundException {
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).setLevel(Level.INFO);
        String anchor = required("maddi.compose.anchor");
        String packagePrefix = required("maddi.compose.packages");
        String target = required("maddi.compose.target");
        String out = required("maddi.compose.out");
        String preload = System.getProperty("maddi.compose.preload");
        List<String> exclude = Arrays.stream(System.getProperty("maddi.compose.exclude", "").split(","))
                .map(String::trim).filter(e -> !e.isEmpty()).toList();

        // sourceSetOf, never a hand-rolled Builder: a loaded class file is attributed to its source set by the JAR's
        // file name (see CompileAnalysisHints.kotlinJavaInspectorFactory)
        SourceSet javaBase = SourceSetImpl.javaBase();
        SourceSet maddiAnnotation = SourceSetImpl.sourceSetOf(Immutable.class);
        // comma-separated: the library's own class first, then one class of each jar its class files refer to
        // (vavr: io.vavr.Value,io.vavr.match.annotation.Patterns)
        List<SourceSet> libraries = new ArrayList<>();
        for (String a : anchor.split(",")) libraries.add(SourceSetImpl.sourceSetOf(Class.forName(a.trim())));

        JavaInspector javaInspector = new JavaInspectorImpl();
        javaInspector.preload("java.base::java.util.");
        javaInspector.preload("io.codelaser.maddi.annotation.");
        javaInspector.preload(packagePrefix);
        // the anchors' packages too: the import computer detects a star-import clash only between types it has loaded
        // (jetty 7: org.eclipse.jetty.server.DispatcherType against javax.servlet.DispatcherType, which no jetty
        // class names, so it would not be loaded)
        for (String a : anchor.split(",")) {
            String anchorPackage = Class.forName(a.trim()).getPackageName();
            if (!anchorPackage.startsWith(packagePrefix)) javaInspector.preload(anchorPackage + ".");
        }
        var inputConfiguration = new InputConfigurationImpl.Builder()
                .addSources("none")
                .addClassPathParts(javaBase, maddiAnnotation)
                .addClassPathParts(libraries.toArray(new SourceSet[0]))
                .build();
        javaInspector.initialize(inputConfiguration);
        inputConfiguration.classPathParts().forEach(SourceSet::computePriorityDependencies);
        javaInspector.onlyPreload();

        if (preload != null && !preload.isBlank()) {
            // only the published verdicts: a source run's results also carry internal properties the prepwork codec
            // cannot decode (links, methodLinks, ...), and downcastParameter's decoding needs types still loading
            int loaded = new LoadAnalysisResults(javaInspector.runtime(), javaInspector.mainSources())
                    .setPropertyKeyFilter(PUBLISHED_KEYS::contains)
                    .go(Arrays.asList(preload.split(",")));
            LOGGER.info("Loaded {} analysis result(s) from {}", loaded, preload);
        }

        List<TypeInfo> primaryTypes = javaInspector.compiledTypesManager().typesLoaded(true).stream()
                .filter(TypeInfo::isPrimaryType)
                .filter(t -> t.packageName() != null && (t.packageName().equals(packagePrefix)
                                                         || t.packageName().startsWith(packagePrefix + ".")))
                .filter(t -> !excluded(t.packageName(), exclude))
                .toList();
        LOGGER.info("Composing hints for {} primary type(s) under {}{}", primaryTypes.size(), packagePrefix,
                exclude.isEmpty() ? "" : ", excluding " + exclude);

        AnalysisHintsComposer composer = new AnalysisHintsComposer(javaInspector, _ -> target,
                info -> info.access().isPublic());
        String notes = System.getProperty("maddi.compose.notes");
        if (notes != null && !notes.isBlank()) {
            List<ExpectedRow> rows = readExpectedRows(Path.of(notes));
            LOGGER.info("Read {} EXPECTED row(s) from {}", rows.size(), notes);
            String report = Path.of(notes).getFileName().toString();
            Set<String> annotatedAsExpected = applyExpectedTypes(rows, primaryTypes);
            followDeclaredTypes(primaryTypes);
            applyExpectedMembers(rows, primaryTypes);
            LOGGER.info("Annotated {} type(s) with their EXPECTED verdict", annotatedAsExpected.size());
            composer.setTypeNotes(typeInfo -> rows.stream()
                    .filter(r -> !r.isMemberRow() && r.matches(typeInfo.fullyQualifiedName()))
                    .findFirst()
                    .map(r -> List.of(annotatedAsExpected.contains(typeInfo.fullyQualifiedName())
                            ? "annotated as EXPECTED; computed " + r.computed() + " -- " + r.gap() + " (" + report + ")"
                            : "EXPECTED " + r.expected() + " -- computed " + r.computed() + ", annotated -- " + r.gap()
                              + " (" + report + ")"))
                    .orElse(List.of()));
        }
        Collection<TypeInfo> apiTypes = composer.compose(primaryTypes);
        Map<Element, Element> dollarMap = composer.translateFromDollarToReal();
        // imports resolved from the main source set, which sees the whole class path: the jar's own source set sees
        // nothing, and star-import clashes (java.util.* vs io.vavr.collection.*) would go undetected
        // EXPLICIT decoration: hints written from a computed analysis must round-trip to it (see DecoratorImpl)
        composer.write(apiTypes, new File(out), new DecoratorImpl(javaInspector.runtime(),
                javaInspector.mainSources(), dollarMap, preload != null && !preload.isBlank()),
                javaInspector.mainSources());
        qualifyClashingAnnotations(new File(out), target);
    }

    private static final Pattern IMPORT = Pattern.compile("^import ([\\w.]+)\\.(\\w+);$", Pattern.MULTILINE);

    /*
     The decorator adds the imports of the annotations it prints, after the import computer has done its work, and
     prints them by their simple name. When the library has a type of the same simple name that the file imports too
     (jetty: org.eclipse.jetty.util.component.Container next to io.codelaser.maddi.annotation.Container), the file does
     not compile. Here the annotation's import goes, and the annotation is written fully qualified.
     A library's own @Nullable (guava: org.jspecify.annotations.Nullable) says what ours says: ours stays, once, and before
     a qualified type (@Nullable Map.Entry), as it is no type annotation.
     */
    static void qualifyClashingAnnotations(File outRoot, String targetPackage) throws IOException {
        Path dir = outRoot.toPath().resolve(targetPackage.replace('.', '/'));
        if (!Files.isDirectory(dir)) return;
        try (var files = Files.list(dir)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                String src = Files.readString(file);
                Map<String, List<String>> bySimpleName = new java.util.HashMap<>();
                Matcher m = IMPORT.matcher(src);
                while (m.find()) {
                    bySimpleName.computeIfAbsent(m.group(2), k -> new ArrayList<>()).add(m.group(1));
                }
                String updated = src;
                for (Map.Entry<String, List<String>> e : bySimpleName.entrySet()) {
                    String annotationPackage = e.getValue().stream()
                            .filter(pkg -> pkg.startsWith("io.codelaser.maddi.annotation")).findFirst().orElse(null);
                    if (annotationPackage == null || e.getValue().size() < 2) continue;
                    String fqn = annotationPackage + "." + e.getKey();
                    if ("Nullable".equals(e.getKey())) {
                        for (String pkg : e.getValue()) {
                            if (!pkg.equals(annotationPackage)) {
                                updated = updated.replace("import " + pkg + ".Nullable;\n", "");
                            }
                        }
                        updated = updated.replaceAll("((?:\\w+\\.)+)@Nullable ", "@Nullable $1");
                        updated = updated.replaceAll("@Nullable(?:\\s+@Nullable\\b)+", "@Nullable");
                        continue;
                    }
                    updated = updated.replace("import " + fqn + ";\n", "")
                            .replaceAll("@" + e.getKey() + "\\b", Matcher.quoteReplacement("@" + fqn));
                    LOGGER.info("{}: {} clashes with a library type, written fully qualified", file.getFileName(), fqn);
                }
                if (!updated.equals(src)) Files.writeString(file, updated);
            }
        }
    }

    /*
     The keys the hint decorator prints (DecoratorImpl), minus downcastParameter. Everything else in a source run's
     results is internal to the analysis.
     */
    private static final Set<String> PUBLISHED_KEYS = Set.of("analyzerError", "commutableMethods",
            "containerType", "eventualMethod", "eventualParameter", "eventuallyFinalField", "eventuallyImmutableType",
            "eventuallyNonModifyingMethod", "eventuallyUnmodifiedParameter", "finalField", "finalizerMethod",
            "fluentMethod", "getSetEquivalent", "getSetField", "identityMethod", "ignoreModMethod",
            "ignoreModificationsField", "ignoreModsParameter", "immutableField", "immutableMethod",
            "immutableParameter", "immutableType", "independentField", "independentMethod", "independentParameter",
            "independentType", "independentTypeParameter", "methodAllowsInterrupts", "nonModifyingMethod",
            "nullabilityField", "nullabilityMethod", "nullabilityParameter", "staticSideEffectsMethod", "unmodifiableViewMethod", "unmodifiedField",
            "unmodifiedParameter", "utilityClass");

    // see the class comment, -Pmaddi.compose.exclude
    static boolean excluded(String packageName, List<String> exclude) {
        for (String e : exclude) {
            if (e.startsWith(".")) {
                if (packageName.endsWith(e) || packageName.contains(e + ".")) return true;
            } else if (packageName.equals(e) || packageName.startsWith(e + ".")) {
                return true;
            }
        }
        return false;
    }

    /**
     * One row of a library report's type table: {@code | `pattern` | computed | expected | gap |}. The pattern is a
     * fully qualified type name, optionally ending in {@code *} (a prefix). The first matching row wins, so list
     * specific types before families. Cells may contain backticks; they are stripped.
     */
    record ExpectedRow(String pattern, String computed, String expected, String gap) {
        boolean matches(String fqn) {
            return pattern.endsWith("*") ? fqn.startsWith(pattern.substring(0, pattern.length() - 1))
                    : pattern.equals(fqn);
        }

        /**
         * {@code type#method} or {@code type#*}: a member row; its expected cell is {@code @Modified} or
         * {@code @NotModified}, for the method itself (a static method only when the row names it), and/or
         * {@code @StaticSideEffects} or {@code no @StaticSideEffects}, and/or {@code @Dependent} (a view of the object,
         * which is then not {@code @Fluent}) or {@code @Independent(hc = true, except = "remove")} (an iterator over
         * the object, not {@code @Fluent} either) or {@code @Independent(hc = true)} (it shares elements only); the
         * first row stating each decides it. The type
         * part may end in {@code *}, a prefix, as a type row's pattern may.
         */
        boolean isMemberRow() {
            return pattern.contains("#") && !isParameterRow();
        }

        /**
         * {@code type#method(ParamType)}: a parameter row, for every parameter whose declared type is
         * {@code ParamType} (fully qualified, {@code []} for an array) in the matching methods; its expected cell is
         * {@code @Modified} or {@code @NotModified}, optionally followed by
         * {@code @Independent(dependentReturnValue = true)}: the method returns a view of this parameter, so it is not
         * {@code @Identity}; or by {@code @Independent(hc = true)}: the object keeps at most its elements. The type part may end in {@code *}, the method part may be {@code *}.
         */
        boolean isParameterRow() {
            return pattern.contains("#") && pattern.endsWith(")");
        }

        private String typePart() {
            return pattern.substring(0, pattern.indexOf('#'));
        }

        String methodPart() {
            String rest = pattern.substring(pattern.indexOf('#') + 1);
            int open = rest.indexOf('(');
            return open < 0 ? rest : rest.substring(0, open);
        }

        String parameterType() {
            return pattern.substring(pattern.indexOf('(') + 1, pattern.length() - 1);
        }

        boolean matchesMember(String typeFqn, String methodName) {
            String t = typePart();
            boolean typeMatches = t.endsWith("*") ? typeFqn.startsWith(t.substring(0, t.length() - 1)) : t.equals(typeFqn);
            String m = methodPart();
            return typeMatches && (m.equals("*") || m.equals(methodName));
        }

        boolean expectsNotModified() {
            return expected.trim().startsWith("@NotModified");
        }

        /** The expected cell starts with {@code @NotModified} or {@code @Modified}. */
        boolean statesModification() {
            String e = expected.trim();
            return e.startsWith("@NotModified") || e.startsWith("@Modified");
        }

        /** A member row whose expected cell says {@code @Dependent}: the result is a view of the object. */
        boolean statesDependent() {
            return expected.contains("@Dependent");
        }

        private static final Pattern EXCEPT = Pattern
                .compile("@Independent\\(hc = true, except = \\{?(\"\\w+\"(?:, \"\\w+\")*)}?\\)");

        /**
         * A member row that says {@code @Independent(hc = true, except = "remove")}: only these methods of the result
         * reach the object, as an iterator's {@code remove()} does. Empty when the row does not state it.
         */
        List<String> dependentMethodsOfResult() {
            Matcher m = EXCEPT.matcher(expected);
            return m.find() ? List.of(m.group(1).replace("\"", "").split(", ")) : List.of();
        }

        /** A parameter row that says {@code @Independent(dependentReturnValue = true)}: the result is a view of it. */
        boolean statesDependentReturnValue() {
            return expected.replace(" ", "").contains("@Independent(dependentReturnValue=true)");
        }

        /** The expected cell says {@code @Independent(hc = true)}, without exceptions: only elements are shared. */
        boolean statesIndependentHc() {
            return expected.replace(" ", "").contains("@Independent(hc=true)");
        }

        /** The expected cell says {@code @StaticSideEffects} or {@code no @StaticSideEffects}. */
        boolean statesStaticSideEffects() {
            return expected.contains("@StaticSideEffects");
        }

        boolean removesStaticSideEffects() {
            return expected.contains("no @StaticSideEffects");
        }
    }

    /**
     * The expected TYPE verdict of a report row, when its expected cell is nothing but annotations. Anything else
     * ("no immutability claim", "eventually ... after ...", a verdict conditional on another type) is not a
     * verdict a hint can state, and the type keeps its computed annotations. A bare {@code @Container} is a MUTABLE
     * container: the type may change, its methods do not modify their arguments (Eclipse Collections' Mutable*).
     */
    record ExpectedType(Value.Immutable immutable, Boolean container, Value.Independent independent,
                        boolean utilityClass) {
    }

    static ExpectedType parseExpectedType(String cell) {
        String rest = cell.replaceAll("\\s+", " ").trim();
        Value.Immutable immutable = null;
        Boolean container = null; // null: not stated, keep the computed value
        boolean utilityClass = false;
        Value.Independent independent = null;
        Matcher m = Pattern
                .compile("^@(\\w+)(?:\\(([^)]*)\\))?\\s*").matcher(rest);
        while (!rest.isEmpty()) {
            m.reset(rest);
            if (!m.find()) return null;
            String name = m.group(1);
            boolean hc = m.group(2) != null && m.group(2).replace(" ", "").equals("hc=true");
            if (m.group(2) != null && !hc) return null;
            switch (name) {
                case "ImmutableContainer" -> {
                    immutable = hc ? ValueImpl.ImmutableImpl.IMMUTABLE_HC : ValueImpl.ImmutableImpl.IMMUTABLE;
                    container = true;
                }
                case "Immutable" -> immutable = hc ? ValueImpl.ImmutableImpl.IMMUTABLE_HC
                        : ValueImpl.ImmutableImpl.IMMUTABLE;
                case "FinalFields" -> immutable = ValueImpl.ImmutableImpl.FINAL_FIELDS;
                case "Container" -> container = true;
                case "Independent" -> independent = hc ? ValueImpl.IndependentImpl.INDEPENDENT_HC
                        : ValueImpl.IndependentImpl.INDEPENDENT;
                case "Dependent" -> independent = ValueImpl.IndependentImpl.DEPENDENT;
                case "UtilityClass" -> utilityClass = true;
                default -> {
                    return null;
                }
            }
            rest = rest.substring(m.end());
        }
        // a bare @Container states a MUTABLE container (a mutable collection stores its arguments, never modifies them)
        if (immutable == null && Boolean.TRUE.equals(container)) immutable = ValueImpl.ImmutableImpl.MUTABLE;
        if (immutable == null && !utilityClass) return null;
        if (independent == null && immutable != null && !immutable.isMutable()) {
            // an immutable type is independent: @Immutable implies @Independent, hc follows hc
            independent = immutable.isImmutableHC() ? ValueImpl.IndependentImpl.INDEPENDENT_HC
                    : ValueImpl.IndependentImpl.INDEPENDENT;
        }
        if (container == null && immutable != null && !immutable.isMutable()) {
            container = false; // @Immutable vs @ImmutableContainer: stated either way
        }
        return new ExpectedType(immutable, container, independent, utilityClass);
    }

    /*
     Overwrite the loaded (computed) values with the report's EXPECTED ones, before the decorator prints them, so
     that the shadows state what the library MEANS: that is what a client's analysis needs, as with the JDK hints.
     The members follow the type, as the JDK hints' defaults do: in an immutable type no method modifies the
     receiver; in a container no method modifies its arguments; an (hc-)independent type's methods and parameters
     are at least hc-independent. The computed value stays visible in the type's comment.
     Returns the fully qualified names of the types that got their EXPECTED annotations.
     */
    static Set<String> applyExpected(List<ExpectedRow> rows, List<TypeInfo> primaryTypes) {
        Set<String> applied = applyExpectedTypes(rows, primaryTypes);
        applyExpectedMembers(rows, primaryTypes);
        return applied;
    }

    /** The type rows of {@link #applyExpected}. */
    static Set<String> applyExpectedTypes(List<ExpectedRow> rows, List<TypeInfo> primaryTypes) {
        Set<String> applied = new HashSet<>();
        for (TypeInfo typeInfo : primaryTypes.stream().flatMap(TypeInfo::recursiveSubTypeStream).toList()) {
            String fqn = typeInfo.fullyQualifiedName();
            ExpectedRow row = rows.stream().filter(r -> !r.isMemberRow() && r.matches(fqn)).findFirst().orElse(null);
            ExpectedType expected = row == null ? null : parseExpectedType(row.expected());
            if (expected != null) {
                applyExpectedType(typeInfo, expected);
                applied.add(fqn);
            }
        }
        return applied;
    }

    /**
     * Between the type rows and the member rows: a result or parameter is at least as immutable as its declared type,
     * which a type row may have raised, and what is immutable cannot be dependent: there is nothing to modify.
     */
    static void followDeclaredTypes(List<TypeInfo> primaryTypes) {
        for (TypeInfo typeInfo : primaryTypes.stream().flatMap(TypeInfo::recursiveSubTypeStream).toList()) {
            for (MethodInfo methodInfo : typeInfo.constructorAndMethodStream().toList()) {
                if (!methodInfo.isConstructor()) {
                    followDeclaredType(methodInfo.analysis(), methodInfo.returnType(),
                            PropertyImpl.IMMUTABLE_METHOD, PropertyImpl.INDEPENDENT_METHOD);
                }
                for (ParameterInfo pi : methodInfo.parameters()) {
                    followDeclaredType(pi.analysis(), pi.parameterizedType(),
                            PropertyImpl.IMMUTABLE_PARAMETER, PropertyImpl.INDEPENDENT_PARAMETER);
                }
            }
        }
    }

    private static void followDeclaredType(PropertyValueMap analysis, ParameterizedType declared,
                                           Property immutableProperty, Property independentProperty) {
        Value.Immutable computed = analysis.getOrNull(immutableProperty, ValueImpl.ImmutableImpl.class);
        Value.Immutable ofType = declared.arrays() > 0 || declared.typeInfo() == null ? ValueImpl.ImmutableImpl.MUTABLE
                : declared.typeInfo().analysis().getOrDefault(PropertyImpl.IMMUTABLE_TYPE,
                ValueImpl.ImmutableImpl.MUTABLE);
        Value.Immutable immutable = computed == null ? ofType : computed.max(ofType);
        if (computed != null && !immutable.equals(computed)) analysis.overwrite(immutableProperty, immutable);
        if (immutable.isAtLeastImmutableHC() && analysis.getOrDefault(independentProperty,
                ValueImpl.IndependentImpl.DEPENDENT).isDependent()) {
            analysis.overwrite(independentProperty, ValueImpl.IndependentImpl.INDEPENDENT_HC);
        }
    }

    /** The member and parameter rows of {@link #applyExpected}. */
    static void applyExpectedMembers(List<ExpectedRow> rows, List<TypeInfo> primaryTypes) {
        for (TypeInfo typeInfo : primaryTypes.stream().flatMap(TypeInfo::recursiveSubTypeStream).toList()) {
            String fqn = typeInfo.fullyQualifiedName();
            // constructors too: a #* row on @StaticSideEffects reaches them, and so do parameter rows
            for (MethodInfo methodInfo : typeInfo.constructorAndMethodStream().toList()) {
                // the first member row stating the modification decides it; a #* row (any method) leaves static
                // methods alone, as member rows always did, a row naming the method reaches a static one too;
                // a constructor is never decided here
                rows.stream().filter(r -> !methodInfo.isConstructor() && r.isMemberRow() && r.statesModification()
                                          && r.matchesMember(fqn, methodInfo.name())
                                          && (!methodInfo.isStatic() || !r.methodPart().equals("*")))
                        .findFirst()
                        .ifPresent(r -> {
                            methodInfo.analysis().overwrite(PropertyImpl.NON_MODIFYING_METHOD,
                                    r.expectsNotModified() ? ValueImpl.BoolImpl.TRUE : ValueImpl.BoolImpl.FALSE);
                            methodInfo.analysis().removeIf(EVENTUAL_MEMBER_PROPERTIES::contains);
                        });
                // independently, the first member row stating @StaticSideEffects (or "no @StaticSideEffects")
                rows.stream().filter(r -> r.isMemberRow() && r.statesStaticSideEffects()
                                          && r.matchesMember(fqn, methodInfo.name()))
                        .findFirst()
                        .ifPresent(r -> {
                            if (r.removesStaticSideEffects()) {
                                methodInfo.analysis().removeIf(p -> p == PropertyImpl.STATIC_SIDE_EFFECTS_METHOD
                                                                    || p == PropertyImpl.STATIC_STATE_MODIFIED_METHOD);
                            } else {
                                methodInfo.analysis().overwrite(PropertyImpl.STATIC_SIDE_EFFECTS_METHOD,
                                        ValueImpl.BoolImpl.TRUE);
                            }
                        });
                if (!methodInfo.isConstructor() && !methodInfo.isStatic()
                    && rows.stream().anyMatch(r -> r.isMemberRow() && r.statesDependent()
                                                   && r.matchesMember(fqn, methodInfo.name()))) {
                    methodInfo.analysis().overwrite(PropertyImpl.INDEPENDENT_METHOD, ValueImpl.IndependentImpl.DEPENDENT);
                    methodInfo.analysis().removeIf(p -> p == PropertyImpl.FLUENT_METHOD);
                }
                rows.stream().filter(r -> !methodInfo.isConstructor() && !methodInfo.isStatic() && r.isMemberRow()
                                          && !r.dependentMethodsOfResult().isEmpty()
                                          && r.matchesMember(fqn, methodInfo.name()))
                        .findFirst()
                        .ifPresent(r -> {
                            List<String> names = r.dependentMethodsOfResult();
                            List<MethodInfo> methods = ValueImpl.IndependentImpl.makeDependentExceptions(
                                    names.toArray(String[]::new), methodInfo);
                            if (methods.size() != names.size()) {
                                throw new IllegalArgumentException(r.pattern() + ": " + methodInfo.returnType()
                                                                   + " does not declare all of " + names);
                            }
                            methodInfo.analysis().overwrite(PropertyImpl.INDEPENDENT_METHOD,
                                    new ValueImpl.IndependentImpl(1, Map.of(), methods));
                            methodInfo.analysis().removeIf(p -> p == PropertyImpl.FLUENT_METHOD);
                        });
                if (!methodInfo.isConstructor()
                    && rows.stream().anyMatch(r -> r.isMemberRow() && r.statesIndependentHc()
                                                   && r.matchesMember(fqn, methodInfo.name()))) {
                    methodInfo.analysis().overwrite(PropertyImpl.INDEPENDENT_METHOD,
                            ValueImpl.IndependentImpl.INDEPENDENT_HC);
                    methodInfo.analysis().removeIf(p -> p == PropertyImpl.FLUENT_METHOD);
                }
                for (ParameterInfo pi : methodInfo.parameters()) {
                    String parameterType = declaredType(pi);
                    rows.stream().filter(r -> r.isParameterRow() && r.parameterType().equals(parameterType)
                                              && r.matchesMember(fqn, methodInfo.name()))
                            .findFirst()
                            .ifPresent(r -> {
                                pi.analysis().overwrite(PropertyImpl.UNMODIFIED_PARAMETER,
                                        r.expectsNotModified() ? ValueImpl.BoolImpl.TRUE : ValueImpl.BoolImpl.FALSE);
                                pi.analysis().removeIf(EVENTUAL_MEMBER_PROPERTIES::contains);
                                if (r.statesDependentReturnValue()) {
                                    pi.analysis().overwrite(PropertyImpl.INDEPENDENT_PARAMETER,
                                            new ValueImpl.IndependentImpl(0, Map.of(-1, 0), List.of()));
                                    methodInfo.analysis().removeIf(p -> p == PropertyImpl.IDENTITY_METHOD);
                                }
                                if (r.statesIndependentHc()) {
                                    pi.analysis().overwrite(PropertyImpl.INDEPENDENT_PARAMETER,
                                            ValueImpl.IndependentImpl.INDEPENDENT_HC);
                                }
                            });
                }
            }
        }
    }

    /** A parameter's declared type as a parameter row names it: fully qualified, or primitive, with {@code []}s. */
    static String declaredType(ParameterInfo pi) {
        var pt = pi.parameterizedType();
        String base = pt.isPrimitiveExcludingVoid() ? pt.typeInfo().simpleName()
                : pt.typeInfo() != null ? pt.typeInfo().fullyQualifiedName() : "?";
        return base + "[]".repeat(pt.arrays());
    }

    private static final Set<Property> EVENTUAL_MEMBER_PROPERTIES =
            Set.of(PropertyImpl.EVENTUAL_METHOD, PropertyImpl.EVENTUALLY_NON_MODIFYING_METHOD,
                    PropertyImpl.EVENTUAL_PARAMETER, PropertyImpl.EVENTUALLY_UNMODIFIED_PARAMETER);

    private static void applyExpectedType(TypeInfo typeInfo, ExpectedType expected) {
        PropertyValueMap analysis = typeInfo.analysis();
        analysis.removeIf(p -> p == PropertyImpl.EVENTUALLY_IMMUTABLE_TYPE);
        if (expected.utilityClass()) {
            analysis.overwrite(PropertyImpl.UTILITY_CLASS, ValueImpl.BoolImpl.TRUE);
            return;
        }
        analysis.overwrite(PropertyImpl.IMMUTABLE_TYPE, expected.immutable());
        if (expected.container() != null) {
            analysis.overwrite(PropertyImpl.CONTAINER_TYPE,
                    expected.container() ? ValueImpl.BoolImpl.TRUE : ValueImpl.BoolImpl.FALSE);
        }
        if (expected.independent() != null) analysis.overwrite(PropertyImpl.INDEPENDENT_TYPE, expected.independent());
        boolean immutable = !expected.immutable().isMutable();
        boolean independent = expected.independent() != null && !expected.independent().isDependent();
        boolean container = Boolean.TRUE.equals(expected.container());
        for (MethodInfo methodInfo : typeInfo.constructorAndMethodStream().toList()) {
            PropertyValueMap ma = methodInfo.analysis();
            // an eventual member label ("@NotModified(after = ...)") contradicts the expected verdict of its type
            if (immutable) ma.removeIf(EVENTUAL_MEMBER_PROPERTIES::contains);
            if (immutable && !methodInfo.isStatic() && !methodInfo.isConstructor()) {
                ma.overwrite(PropertyImpl.NON_MODIFYING_METHOD, ValueImpl.BoolImpl.TRUE);
            }
            if (independent && !methodInfo.isConstructor()
                && ma.getOrDefault(PropertyImpl.INDEPENDENT_METHOD, ValueImpl.IndependentImpl.DEPENDENT).isDependent()) {
                ma.overwrite(PropertyImpl.INDEPENDENT_METHOD, ValueImpl.IndependentImpl.INDEPENDENT_HC);
            }
            for (ParameterInfo pi : methodInfo.parameters()) {
                PropertyValueMap pa = pi.analysis();
                if (container) pa.removeIf(EVENTUAL_MEMBER_PROPERTIES::contains);
                if (container && !pi.parameterizedType().isPrimitiveStringClass()) {
                    pa.overwrite(PropertyImpl.UNMODIFIED_PARAMETER, ValueImpl.BoolImpl.TRUE);
                }
                if (independent && pa.getOrDefault(PropertyImpl.INDEPENDENT_PARAMETER,
                        ValueImpl.IndependentImpl.DEPENDENT).isDependent()) {
                    pa.overwrite(PropertyImpl.INDEPENDENT_PARAMETER, ValueImpl.IndependentImpl.INDEPENDENT_HC);
                }
            }
        }
    }

    static List<ExpectedRow> readExpectedRows(Path report) throws IOException {
        List<ExpectedRow> rows = new ArrayList<>();
        for (String line : Files.readAllLines(report)) {
            if (!line.startsWith("| `")) continue;
            String[] cells = line.split("\\|");
            if (cells.length < 5) continue;
            String pattern = cells[1].trim().replace("`", "");
            if (!pattern.contains(".")) continue;
            rows.add(new ExpectedRow(pattern, clean(cells[2]), clean(cells[3]), clean(cells[4])));
        }
        return rows;
    }

    private static String clean(String cell) {
        return cell.trim().replace("`", "");
    }

    private static String required(String key) {
        String value = System.getProperty(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing -P" + key);
        return value;
    }
}
