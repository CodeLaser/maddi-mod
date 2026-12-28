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

package io.codelaser.maddi.run.kotlinmain;

import io.codelaser.maddi.run.config.ShippedAnalysisResults;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.codelaser.maddi.cst.api.element.SourceSet;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.runtime.RuntimeImpl;
import io.codelaser.maddi.inspection.kotlin.KotlinInspector;
import io.codelaser.maddi.inspection.mixed.MixedProjectInspector;
import io.codelaser.maddi.inspection.resource.InputConfigurationImpl;
import io.codelaser.maddi.run.config.util.JsonStreaming;
import io.codelaser.maddi.util.corpus.Corpora;

/**
 * The third Kotlin/JVM corpus, for VOLUME in a style detekt does not write.
 *
 * <p>Exposed 1.5.0 (JetBrains' SQL library) is, like detekt, a plain multi-module Gradle build configured through
 * the {@code --compile-log} route: 24 kotlinc invocations, 24 source sets, 309 files / ~50k lines. Where detekt
 * is visitor code over PSI, Exposed is a DSL: operator overloads on column expressions, extension functions on
 * tables and transactions, deep generic column types ({@code Column<T>}, {@code ExpressionWithColumnType<T>}).
 * Its one Java file is the Maven plugin's generated HelpMojo, so exactly one source set is mixed.
 */
@Tag("slow")
public class TestExposedCorpus {
    private static final Logger LOGGER = LoggerFactory.getLogger(TestExposedCorpus.class);

    private static final String CORPUS = "exposed";

    /** Floors, not exact counts, so an Exposed version bump does not make this brittle. */
    private static final int PRIMARY_TYPE_FLOOR = 500;
    private static final int SOURCE_SET_FLOOR = 20;

    private static Path config() {
        return Corpora.oss(CORPUS).requireCompleteConfig();
    }

    private static InputConfigurationImpl read(Path config) throws IOException {
        return JsonStreaming.objectMapper().readValue(config.toFile(), InputConfigurationImpl.class);
    }

    /** The pure-Kotlin path over the whole project, independent of the Java-stub machinery. */
    @Test
    public void parsesViaTheKotlinInspector() throws IOException {
        KotlinInspector inspector = new KotlinInspector(new RuntimeImpl());
        inspector.initialize(read(config()));

        Map<SourceSet, List<TypeInfo>> bySourceSet = inspector.parseFromConfiguration();
        int primaryTypes = bySourceSet.values().stream().mapToInt(List::size).sum();
        LOGGER.info("exposed: {} primary type(s) over {} source set(s)", primaryTypes, bySourceSet.size());
        assertTrue(bySourceSet.size() >= SOURCE_SET_FLOOR,
                "expected at least " + SOURCE_SET_FLOOR + " source sets, got " + bySourceSet.size());
        assertTrue(primaryTypes >= PRIMARY_TYPE_FLOOR,
                "expected at least " + PRIMARY_TYPE_FLOOR + " primary types, got " + primaryTypes);
    }

    /** The mixed parse, which is what the shipping CLI runs. */
    @Test
    public void parsesViaTheMixedProjectInspector() throws IOException {
        MixedProjectInspector.Result result = new MixedProjectInspector().parse(read(config()));
        LOGGER.info("exposed, mixed parse: {} Kotlin + {} Java type(s)",
                result.getKotlinTypes().size(), result.getJavaTypes().size());
        assertTrue(result.getKotlinTypes().size() >= PRIMARY_TYPE_FLOOR,
                "expected at least " + PRIMARY_TYPE_FLOOR + " Kotlin types, got " + result.getKotlinTypes().size());
    }

    /** As in {@link TestDetektCorpus}: without them nothing built on a library type can be concluded immutable. */
    private static final List<String> JDK_ANNOTATED_APIS = ShippedAnalysisResults.available(TestExposedCorpus.class);

    /**
     * Prep and the modification analysis over the whole project. The floors say "did this run at all"; the
     * ratchets are the quantities a change moves — see {@link CensusRatchet}.
     */
    @Test
    public void runsModificationAnalysis() throws IOException {
        RunMixedPrepAnalyzer.Summary summary =
                new RunMixedPrepAnalyzer().go(read(config()), true, JDK_ANNOTATED_APIS);
        LOGGER.info("exposed modification: {} primary type(s), analysis order {}, {} isolated by prep,"
                    + " {} immutable type(s), {} placeholder(s)", summary.primaryTypes(),
                summary.analysisOrderSize(), summary.prepErrors(), summary.immutableTypes(), summary.placeholders());
        assertTrue(summary.primaryTypes() >= PRIMARY_TYPE_FLOOR,
                "expected at least " + PRIMARY_TYPE_FLOOR + " primary types, got " + summary.primaryTypes());
        assertTrue(summary.immutableTypes() > 0,
                "no immutable types at all; that means the annotated APIs were not loaded");

        // Measured 2026-10-01 at the pin, on the first run that parsed at all -- after seven front-end fixes the corpus
        // found (a member extension beside a same-named top-level one; a packed `vararg xs: T`; a `suspend` override
        // under class delegation; a mixed set downstream of a Kotlin-only set; a non-trailing vararg in a stub; an
        // override's boxed return; kotlinc's bridges and DefaultImpls forwarders in stubs): 763 primary types, analysis order 15,817,
        // 243 placeholders, 0 isolated by prep, 248 immutable types. The placeholders are the backlog, as detekt's
        // 6,057 were. 2026-11-17 (maddi 056aaa276..bbddaca99): 95 placeholders, 250 immutable types. A companion's
        // declared supertype (`companion object : DialectNameProvider("H2")`, 74), import aliases (35), reified
        // `T::class` (19), `Number.toLong()` (17). 51 at maddi 96ad57c39 (maddi#220: unsigned types, assignments to
        // inherited or same-named properties, `x = try …`, expression callees, bound class literals, `Int::plus`,
        // @JvmName-renamed index operators, a Java enum's `entries`). 41 at maddi cd86019aa (Duration's unit properties,
        // a bound class literal on a type-parameter value, `x = if (…) a else try …`, a Java getter with an acronym). 33 at
        // maddi ee97e0242 (a `try`/jump nested in an expression, hoisted; `v.size` on a smart-cast array; `in map`). 26 at
        // maddi 4667998de (an inline-class function's mangled JVM name, a local suspend function, `Uuid.toLongs`, a
        // class file's return-type-only overloads: `LocalDate.getMonth()`). 20 at maddi c20d566d8 (a `vararg` enum
        // constructor, `v[k]` on a smart-cast intersection, a library `var`'s setter, `this@Class` in a member extension,
        // an `if` with no expression form under a cast, `Array(n) { … }` as an argument). Left: 19 in Gradle build logic,
        // and `Array(n) { … }` initializing a property. 19 at maddi 19e5fcec3 (that property: `Collections.nCopies`): all
        // in Gradle build logic, which needs the kotlin-dsl compiler plugins (sam-with-receiver, assignment). 3 at maddi
        // 74b3f8f11, with the configuration recording buildSrc's kotlinc plugin options, the plugins applied to that
        // module only: `driverConfiguration(it)` through kotlin-dsl's `invoke`, `classpath += …` through a Java setter,
        // and `layout.projectDirectory.dir(…)` in the Gradle plugin module (maddi#221). 0 since that issue's last fix:
        // Gradle's `Directory`, only mentioned in buildSrc, was left without members for the sets after it.
        //
        // Immutable types 250 -> 225 at maddi 008e000d1 (maddi#98: a scope function given a function value is a direct
        // call). `QueryBuilder.append(expr) = apply(expr::toQueryBuilder)` is now `expr.toQueryBuilder(this)`, so what the
        // implementations of the abstract `Expression.toQueryBuilder` do reaches `append`'s argument. Some do modify:
        // column types invoke a function-typed field (`CustomEnumerationColumnType.toDb`, the JSON serializer), and
        // invoking a function value modifies it, as Java's `Function.apply` does. Through `IColumnType.valueToString`
        // and `LiteralOp.toQueryBuilder` that makes `Expression` @FinalFields, and 24 subclasses with it. The 250 held
        // only while the `apply` call hid that chain (diagnosis: maddi-mod#140).
        //
        // Immutable types 225 -> 224 at maddi-mod c5ce22f9 (maddi-mod#159, the holder's view): exposed-r2dbc's file class
        // R2dbcConnectionImplKt is @FinalFields. Its field `isolationLevelMapping$delegate`, a `Lazy<Map<IsolationLevel,
        // Int>>`, hands a key out through `Int.asIsolationLevel()`; a link from a field's content to a return value's now
        // counts, graded by the type argument the holder wrote, `Map<IsolationLevel, Int>`, a mutable type: @Dependent.
        // Coarse but safe: what is handed out is an r2dbc IsolationLevel (no annotated API), not the map. Nothing else
        // moved in an FPDUMP A/B but 15 fields and 6 more types to @Dependent, all still immutable or @FinalFields as before.
        //
        // Immutable types 224 -> 220 (2026-12-28, maddi-mod#336): since the rule that NOOWNMETHODS switches off became the
        // default, the count was 200 without the reachability pass and 220 with it (225 either way with NOOWNMETHODS).
        // maddi 87edcbd22 runs the pass for Kotlin by default, as for Java: 20 dialect and provider types are back, 674
        // methods are no longer @Modified, 298 newly are. Of the types still lost, some are right (the companions of
        // DatabaseApi and TransactionManager). OracleVectorBinder and SqlServerVectorBinder went because of Method.invoke.
        //
        // Immutable types 220 -> 222 at maddi 3134de254: the two SchemaUtils. 'exec(statement)', in an extension function on
        // the transaction and with an argument omitted, was a call on SchemaUtils itself; it is one on the transaction.
        CensusRatchet.noWorseThan("exposed placeholders", summary.placeholders(), 0);
        CensusRatchet.noWorseThan("exposed elements isolated by prep", summary.prepErrors(), 0);
        CensusRatchet.noWorseThanAtLeast("exposed immutable types", summary.immutableTypes(), 222);
    }
}
