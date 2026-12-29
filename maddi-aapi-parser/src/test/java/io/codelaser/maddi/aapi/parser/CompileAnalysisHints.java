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

import static io.codelaser.maddi.modification.common.CommonTest.javaInspectorFactory;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import org.apache.commons.io.IOUtils;
import org.assertj.core.api.Assertions;
import org.eclipse.collections.api.RichIterable;
import org.eclipse.collections.impl.factory.Lists;
import org.hamcrest.Matcher;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.extension.ParameterResolutionException;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.platform.commons.JUnitException;
import org.mockito.Mockito;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.internal.InternalFutureFailureAccess;

import ch.qos.logback.classic.Level;
import io.codelaser.maddi.annotation.Immutable;
import io.codelaser.maddi.cst.api.analysis.Message;
import io.codelaser.maddi.cst.api.element.SourceSet;
import io.codelaser.maddi.inspection.api.integration.JavaInspector;
import io.codelaser.maddi.inspection.api.integration.JavaInspectorFactory;
import io.codelaser.maddi.inspection.openjdk.JavaInspectorImpl;
import io.codelaser.maddi.inspection.resource.InputConfigurationImpl;
import io.codelaser.maddi.inspection.resource.SourceSetImpl;
import io.vavr.Value;
import io.vavr.match.annotation.Patterns;
import kotlin.Lazy;
import net.bytebuddy.ByteBuddy;

/**
 * Compiles the hand-written analysis hints in {@code maddi-aapi-archive/src/main/java} into the analysis-result
 * (.json) files under {@code .../analyzedPackageFiles/<library>}. This is the same work as
 * {@link TestAnalysisHintsCompiler}, but runnable as a build task ({@code gradle :maddi-aapi-parser:compileAnalysisHints})
 * rather than as a test. Paths are relative to the {@code maddi-aapi-parser} module directory (the task sets that
 * as the working directory).
 */
public class CompileAnalysisHints {
    private static final Logger LOGGER = LoggerFactory.getLogger(CompileAnalysisHints.class);

    static final String HINTS_PATH = "../../maddi/maddi-aapi-archive/src/main/java";
    static final String RESULTS_BASE =
            "../../maddi/maddi-aapi-archive/src/main/resources/io/codelaser/maddi/aapi/archive/analyzedPackageFiles/";
    // libs/support is deliberately absent, and has been: its OrgE2immuSupport.json is a generated file that
    // nothing regenerates and nothing loads (it is not in LoadAnalysisResults.ANALYZED_RESULTS either). The
    // pre-rename file name is the giveaway.
    static final List<String> LIBRARIES = List.of("jdk", "libs/test", "libs/log", "libs/kotlin", "libs/assertj",
            "libs/guava", "libs/hamcrest", "libs/junitparams", "libs/mockito",
            "libs/commonsio", "libs/jackson", "libs/kotlinx", "libs/jodatime", "libs/jetty",
            "libs/commonsconfiguration", "libs/commonsbeanutils", "libs/junit4");
    /**
     * Compiled like {@link #LIBRARIES}, but NOT packed into {@code libs.jar} and NOT in
     * {@code LoadAnalysisResults.ANALYZED_RESULTS}: campaign hints for third-party libraries (the analysis-hints
     * campaign) that a consumer preloads explicitly with {@code --preload-analysis-results-dirs
     * .../analyzedPackageFiles/libs/vavr}. {@code libs.jar} goes to every maddi user; a library moves there only on
     * evidence of universal value. Each has a report next to its hints ({@code libs/vavr/VAVR.md}).
     */
    // libs/guava was one until 2026-10-12: every corpus in test-oss but one uses it (GUAVA.md)
    static final List<String> SIDE_LOADED_LIBRARIES = List.of("libs/vavr", "libs/eclipsecollections",
            "libs/commonscollections4", "libs/servlet", "libs/spring", "libs/protobuf", "libs/netty");
    static final String VAVR_LIBRARY = "libs/vavr";
    static final String ECLIPSE_COLLECTIONS_LIBRARY = "libs/eclipsecollections";
    static final String COMMONS_COLLECTIONS4_LIBRARY = "libs/commonscollections4";
    static final String GUAVA_LIBRARY = "libs/guava";
    static final String HAMCREST_LIBRARY = "libs/hamcrest";
    static final String JUNIT_PARAMS_LIBRARY = "libs/junitparams";
    static final String MOCKITO_LIBRARY = "libs/mockito";
    static final String COMMONS_IO_LIBRARY = "libs/commonsio";
    static final String JACKSON_LIBRARY = "libs/jackson";
    /** {@link #RESULTS_BASE} as a path; the directory the committed results live in. */
    static final Path RESULTS_BASE_DIR = Path.of(RESULTS_BASE);
    static final String KOTLIN_LIBRARY = "libs/kotlin";
    static final String ASSERTJ_LIBRARY = "libs/assertj";
    static final String KOTLINX_LIBRARY = "libs/kotlinx";
    static final String JODATIME_LIBRARY = "libs/jodatime";
    static final String JETTY_LIBRARY = "libs/jetty";
    static final String COMMONS_CONFIGURATION_LIBRARY = "libs/commonsconfiguration";
    static final String COMMONS_BEANUTILS_LIBRARY = "libs/commonsbeanutils";
    static final String JUNIT4_LIBRARY = "libs/junit4";
    static final String JDK_LIBRARY = "jdk";
    /**
     * The JDK feature release the committed {@code jdk/} results (and so {@code openjdk.jar}) were generated on.
     * <p>
     * ⚠ <b>The {@code jdk} library compiles differently on every JDK</b>: its shadows decorate the RUNNING JDK's
     * types, and 27 has members 26 does not. The data can therefore be current for one release only, and the
     * one it is current for is the CI JDK's, recorded here. On another JDK {@link #main} regenerates only the
     * {@code libs/*} libraries and {@link TestAnalysisHintsCompiler} compares only those, so a developer on a
     * newer JDK neither sees a red test nor can overwrite CI's data by regenerating. Moving the data to the
     * running JDK is explicit: {@code gradle :maddi-aapi-parser:compileAnalysisHints -Pmaddi.aapi.moveJdkRelease=true}.
     */
    static final Path JDK_RELEASE_FILE = RESULTS_BASE_DIR.resolve(JDK_LIBRARY).resolve("jdk-release.txt");
    static final String MOVE_JDK_RELEASE = "maddi.aapi.moveJdkRelease";
    // fixed entry timestamp (2020-01-01T00:00:00Z) so a regenerated jar only differs when its content does
    private static final long FIXED_ENTRY_TIME = 1_577_836_800_000L;

    public static void main(String[] args) throws IOException {
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).setLevel(Level.INFO);
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger("io.codelaser.maddi.aapi")).setLevel(Level.INFO);
        int committed = committedJdkRelease();
        int running = runningJdkRelease();
        boolean withJdk = running == committed || Boolean.getBoolean(MOVE_JDK_RELEASE);
        if (!withJdk) {
            LOGGER.warn("The committed jdk results are for JDK {}, this is JDK {}: regenerating the libs only."
                        + " To move the jdk results to JDK {}, pass -P{}=true", committed, running, running,
                    MOVE_JDK_RELEASE);
        }
        compileAll(RESULTS_BASE_DIR, withJdk);
        packageJars(); // openjdk.jar is repacked from the jdk results on disk, unchanged when they were skipped
        if (withJdk && running != committed) {
            Files.writeString(JDK_RELEASE_FILE, running + "\n");
            LOGGER.warn("Moved the jdk results from JDK {} to JDK {}", committed, running);
        }
        LOGGER.info("{} hint line(s) matched nothing in their target, {} of them known", DROPPED_HINTS.size(),
                DROPPED_HINTS.size() - unexpectedDroppedHints().size());
        List<String> unexpected = unexpectedDroppedHints();
        if (!unexpected.isEmpty()) {
            // the results are written: the task fails so that the hint is fixed, or listed with its reason
            throw new IllegalStateException(unexpected.size() + " hint line(s) matched nothing in their target and"
                    + " were dropped (fix them, or list them in KNOWN_DROPPED_HINTS with the reason):\n  "
                    + String.join("\n  ", unexpected));
        }
    }

    /** The release recorded in {@link #JDK_RELEASE_FILE}. */
    static int committedJdkRelease() throws IOException {
        return Integer.parseInt(Files.readString(JDK_RELEASE_FILE).trim());
    }

    static int runningJdkRelease() {
        return Runtime.version().feature();
    }

    /** Compile every configured library into the committed location. */
    public static void compileAll() throws IOException {
        compileAll(RESULTS_BASE_DIR);
    }

    /**
     * Compile every configured library into {@code resultsBase}, laid out as {@code <resultsBase>/<library>}.
     * <p>
     * The directory is a parameter so that {@link TestAnalysisHintsCompiler} can compile into a temporary one and
     * compare: a test must not write into the working tree. Only {@link #main} passes the committed location.
     */
    public static void compileAll(Path resultsBase) throws IOException {
        compileAll(resultsBase, true);
    }

    /** As {@link #compileAll(Path)}; {@code includeJdk} false leaves the {@code jdk} library out (see {@link #JDK_RELEASE_FILE}). */
    public static void compileAll(Path resultsBase, boolean includeJdk) throws IOException {
        DROPPED_HINTS.clear();
        // the archive covers java.desktop (swing/awt), java.net.http, java.logging and java.sql, which the lean default omits
        AnalysisHintsCompiler compiler = new AnalysisHintsCompiler(
                javaInspectorFactory("java.desktop", "java.net.http", "java.logging", "java.sql"));
        // Every library but the jdk itself is compiled with the committed jdk results preloaded (CodeLaser/maddi-mod#7): the
        // defaults the compiler writes for an UNCONTRACTED member of a shadowed type -- stamped defaultsAnalyzer,
        // never recomputed at run time -- otherwise see String, CharSequence and the collections as mutable, and a
        // sibling of the first contract in a type ships its parameters as modified. Found on libs/kotlin
        // (removeSurrounding's CharSequence); libs/test, libs/log and the side-loaded libraries took the same
        // path until 2026-10-09.
        List<String> jdkPreload = List.of(RESULTS_BASE_DIR.resolve(JDK_LIBRARY).toString());
        AnalysisHintsCompiler compilerWithJdk = new AnalysisHintsCompiler(
                javaInspectorFactory("java.desktop", "java.net.http", "java.logging", "java.sql"), null, jdkPreload);
        for (String library : LIBRARIES) {
            if (!includeJdk && JDK_LIBRARY.equals(library)) continue;
            if (KOTLIN_LIBRARY.equals(library)) {
                // Its own compiler, with kotlin-stdlib on the class path. AnalysisHintsParser DECORATES a type it
                // can load rather than minting one from the shadow -- without the jar it logs "Ignoring type
                // 'kotlin.Lazy', cannot load it" and writes an empty library, which is how this was found.
                //
                // Deliberately NOT by widening the shared javaInspectorFactory: that class path is used by every
                // modification-* test, and a jar that merely makes more types resolvable can move verdicts. The
                // javadoc of materializeIgnoreModificationsFromFieldType records exactly that happening on
                // fernflower, where an "inert" change moved ConstantPool.pool from @Independent to @Dependent.
                //
                // The committed jdk results are preloaded: without them the defaults the compiler writes for every
                // UNCONTRACTED member of a shadowed part class see String and CharSequence as mutable (see the
                // AnalysisHintsCompiler constructor). The committed ones, not resultsBase's: a test compiling into
                // a temporary directory without the jdk must see the same defaults as the committed build.
                compile(new AnalysisHintsCompiler(kotlinJavaInspectorFactory(), null, jdkPreload), library,
                        resultsBase);
            } else if (ASSERTJ_LIBRARY.equals(library)) {
                // as for kotlin: the jar must be LOADABLE, through a factory of its own, so that no other library's
                // class path changes (CodeLaser/maddi#116)
                compile(new AnalysisHintsCompiler(libraryJavaInspectorFactory("org.assertj.core.api.",
                        Assertions.class), null, jdkPreload), library, resultsBase);
            } else if (GUAVA_LIBRARY.equals(library)) {
                // the same; failureaccess too: guava's class files reference InternalFutureFailureAccess, a stub
                // would eat the util.concurrent verdicts the collect hints' signatures reach
                compile(new AnalysisHintsCompiler(libraryJavaInspectorFactory("com.google.common.",
                        ImmutableList.class,
                        InternalFutureFailureAccess.class), null, jdkPreload),
                        library, resultsBase);
            } else if (HAMCREST_LIBRARY.equals(library)) {
                // as for AssertJ: the jar through a factory of its own (the library-call census, 2026-10-12)
                compile(new AnalysisHintsCompiler(libraryJavaInspectorFactory("org.hamcrest.",
                        Matchers.class), null, jdkPreload), library, resultsBase);
            } else if (MOCKITO_LIBRARY.equals(library)) {
                // as for AssertJ (the verification calls, after the library-call census of 2026-10-12); the jars
                // Mockito's class files reference too, so that they are not stubbed (JUnit 4 is not on this class path,
                // objenesis only at run time)
                compile(new AnalysisHintsCompiler(libraryJavaInspectorFactory("org.mockito.",
                        Mockito.class, ByteBuddy.class,
                        Matcher.class), null, jdkPreload), library, resultsBase);
            } else if (COMMONS_IO_LIBRARY.equals(library)) {
                // as for AssertJ (the library-call census, 2026-10-13)
                compile(new AnalysisHintsCompiler(libraryJavaInspectorFactory("org.apache.commons.io.",
                        IOUtils.class), null, jdkPreload), library, resultsBase);
            } else if (JACKSON_LIBRARY.equals(library)) {
                // the same; jackson-core and -annotations too, which databind's signatures name
                compile(new AnalysisHintsCompiler(libraryJavaInspectorFactory("com.fasterxml.jackson.",
                        ObjectMapper.class, JsonParser.class,
                        JsonInclude.class), null, jdkPreload), library, resultsBase);
            } else if (KOTLINX_LIBRARY.equals(library)) {
                // as for AssertJ: one factory over the kotlinx jars (coroutines core and reactive, serialization core
                // and json, datetime), with kotlin-stdlib and reactive-streams, which their signatures name
                // (kotlin.time.Instant, org.reactivestreams.Publisher); the library-call census of 2026-11-15
                compile(new AnalysisHintsCompiler(libraryJavaInspectorFactory("kotlinx.",
                        kotlinx.coroutines.flow.Flow.class, kotlinx.coroutines.reactive.AwaitKt.class,
                        kotlinx.serialization.KSerializer.class, kotlinx.serialization.json.Json.class,
                        kotlinx.datetime.LocalDate.class, org.reactivestreams.Publisher.class,
                        Lazy.class), null, jdkPreload), library, resultsBase);
            } else if (JODATIME_LIBRARY.equals(library)) {
                // as for AssertJ; joda-convert too, whose @FromString/@ToString joda-time's class files carry
                compile(new AnalysisHintsCompiler(libraryJavaInspectorFactory("org.joda.time.",
                        org.joda.time.DateTime.class, org.joda.convert.FromString.class), null, jdkPreload),
                        library, resultsBase);
            } else if (JETTY_LIBRARY.equals(library)) {
                // as for AssertJ: jetty-server and jetty-webapp 7.3.0, with the jetty jars and the servlet API their
                // signatures name, jetty-jmx included (only server and webapp are hinted, JETTY.md)
                compile(new AnalysisHintsCompiler(libraryJavaInspectorFactory("org.eclipse.jetty.",
                        org.eclipse.jetty.server.Server.class, org.eclipse.jetty.webapp.WebAppContext.class,
                        org.eclipse.jetty.util.Loader.class, org.eclipse.jetty.io.Buffer.class,
                        org.eclipse.jetty.http.HttpFields.class, org.eclipse.jetty.continuation.Continuation.class,
                        org.eclipse.jetty.security.SecurityHandler.class, org.eclipse.jetty.servlet.ServletHandler.class,
                        org.eclipse.jetty.xml.XmlParser.class, org.eclipse.jetty.jmx.ObjectMBean.class,
                        javax.servlet.Servlet.class), null, jdkPreload),
                        library, resultsBase);
            } else if (COMMONS_CONFIGURATION_LIBRARY.equals(library)) {
                // as for AssertJ: commons-configuration 1.4, with the commons jars its signatures name (digester,
                // lang's StrLookup, jxpath) and the servlet API of its web configurations (COMMONSCONFIGURATION.md)
                compile(new AnalysisHintsCompiler(libraryJavaInspectorFactory("org.apache.commons.configuration.",
                        org.apache.commons.configuration.Configuration.class,
                        org.apache.commons.digester.Digester.class, org.apache.commons.lang.text.StrLookup.class,
                        org.apache.commons.jxpath.JXPathContext.class, org.apache.commons.collections.Predicate.class,
                        org.apache.commons.beanutils.DynaBean.class, org.apache.commons.logging.Log.class,
                        javax.servlet.Servlet.class), null, jdkPreload),
                        library, resultsBase);
            } else if (COMMONS_BEANUTILS_LIBRARY.equals(library)) {
                // as for AssertJ: commons-beanutils 1.7.0, the version commons-configuration 1.4 declares, with the
                // collections and logging jars its class files name (CodeLaser/maddi-mod#230, COMMONSBEANUTILS.md)
                compile(new AnalysisHintsCompiler(libraryJavaInspectorFactory("org.apache.commons.beanutils.",
                        org.apache.commons.beanutils.BeanUtils.class, org.apache.commons.collections.Predicate.class,
                        org.apache.commons.logging.Log.class), null, jdkPreload), library, resultsBase);
            } else if (JUNIT4_LIBRARY.equals(library)) {
                // as for AssertJ: JUnit 4.13.2, which has JUnit 3's junit.framework too, and hamcrest for assertThat
                // (CodeLaser/maddi#304)
                compile(new AnalysisHintsCompiler(libraryJavaInspectorFactory("org.junit.",
                        org.junit.Assert.class, org.hamcrest.Matcher.class), null, jdkPreload), library, resultsBase);
            } else if (JUNIT_PARAMS_LIBRARY.equals(library)) {
                // junit-jupiter-params is not on the shared factory, which carries junit-jupiter-api only; the api and
                // platform-commons jars too, which its class files reference (otherwise JUnitException and
                // ParameterResolutionException are stubbed)
                compile(new AnalysisHintsCompiler(libraryJavaInspectorFactory("org.junit.jupiter.params.",
                        Arguments.class,
                        ParameterResolutionException.class,
                        JUnitException.class), null, jdkPreload), library, resultsBase);
            } else {
                compile(JDK_LIBRARY.equals(library) ? compiler : compilerWithJdk, library, resultsBase);
            }
        }
        for (String library : SIDE_LOADED_LIBRARIES) {
            // the library's jar must be LOADABLE (the parser decorates types it can load): its own factory, as
            // for kotlin, so that no other library's class path changes
            if (VAVR_LIBRARY.equals(library)) {
                // vavr-match too: io.vavr.Patterns is annotated with io.vavr.match.annotation.Patterns, and without
                // that class file a stub is created and Patterns' $Cons/$Tuple2/... lose their verdicts
                compile(new AnalysisHintsCompiler(libraryJavaInspectorFactory("io.vavr.",
                        Value.class, Patterns.class), null, jdkPreload), library,
                        resultsBase);
            } else if (ECLIPSE_COLLECTIONS_LIBRARY.equals(library)) {
                // the API jar AND the implementation jar: the hints cover both
                compile(new AnalysisHintsCompiler(libraryJavaInspectorFactory("org.eclipse.collections.",
                        RichIterable.class,
                        Lists.class), null, jdkPreload), library, resultsBase);
            } else if (COMMONS_COLLECTIONS4_LIBRARY.equals(library)) {
                // CodeLaser/maddi-mod#56: CollectionUtils' and MapUtils' queries
                compile(new AnalysisHintsCompiler(libraryJavaInspectorFactory("org.apache.commons.collections4.",
                        org.apache.commons.collections4.CollectionUtils.class), null, jdkPreload), library,
                        resultsBase);
            } else if ("libs/servlet".equals(library)) {
                // #56: both namespaces, jakarta (Spring Boot 3) and javax (Boot 2)
                compile(new AnalysisHintsCompiler(libraryJavaInspectorFactory("jakarta.servlet.",
                        jakarta.servlet.ServletRequest.class, javax.servlet.ServletRequest.class), null, jdkPreload),
                        library, resultsBase);
            } else if ("libs/spring".equals(library)) {
                // #56: JdbcTemplate, SpringApplication; spring-core, -context, -tx and -beans for their signatures and supertypes
                compile(new AnalysisHintsCompiler(libraryJavaInspectorFactory("org.springframework.jdbc.core.",
                        org.springframework.jdbc.core.JdbcTemplate.class,
                        org.springframework.boot.SpringApplication.class,
                        org.springframework.context.ConfigurableApplicationContext.class,
                        org.springframework.core.env.Environment.class,
                        org.springframework.dao.DataAccessException.class,
                        // JdbcTemplate implements InitializingBean: without spring-beans the supertype is a stub
                        org.springframework.beans.factory.InitializingBean.class), null, jdkPreload), library,
                        resultsBase);
            } else if ("libs/protobuf".equals(library)) {
                compile(new AnalysisHintsCompiler(libraryJavaInspectorFactory("com.google.protobuf.",
                        com.google.protobuf.Parser.class), null, jdkPreload), library, resultsBase);
            } else if ("libs/netty".equals(library)) {
                compile(new AnalysisHintsCompiler(libraryJavaInspectorFactory("io.netty.channel.",
                        io.netty.channel.ChannelHandlerContext.class, io.netty.util.concurrent.EventExecutor.class,
                        io.netty.buffer.ByteBufAllocator.class), null, jdkPreload), library, resultsBase);
            } else {
                throw new UnsupportedOperationException("No inspector factory for side-loaded " + library);
            }
        }
    }

    /**
     * A factory whose class path is java.base + maddi-annotation + kotlin-stdlib + kotlin-reflect: enough to load
     * {@code kotlin.Lazy} and {@code kotlin.reflect.full.KClasses} (maddi#268), and to resolve the annotations the shadow puts on it, and nothing else.
     */
    static JavaInspectorFactory kotlinJavaInspectorFactory() {
        SourceSet javaBase = SourceSetImpl.javaBase();
        // sourceSetOf, never a hand-rolled Builder: ClassSymbolScanner.ensureSourceSet attributes a loaded
        // 'jar:file:...!/...' class file by the JAR'S FILE NAME looked up among the source-set names, and
        // sourceSetOf is what derives that name. A friendlier name makes every type in the jar off-classpath.
        SourceSet maddiAnnotation = SourceSetImpl.sourceSetOf(Immutable.class);
        SourceSet kotlinStdlib = SourceSetImpl.sourceSetOf(Lazy.class);
        SourceSet kotlinReflect = SourceSetImpl.sourceSetOf(kotlin.reflect.full.KClasses.class);
        List<SourceSet> classPath = List.of(javaBase, maddiAnnotation, kotlinStdlib, kotlinReflect);

        return new JavaInspectorFactory() {
            @Override
            public List<SourceSet> dependencies() {
                return List.of(maddiAnnotation, kotlinStdlib, kotlinReflect);
            }

            @Override
            public JavaInspector withSources(SourceSet sourceSet) throws IOException {
                JavaInspector javaInspector = new JavaInspectorImpl();
                javaInspector.preload("java.base::java.util.");
                javaInspector.preload("java.base::java.lang.annotation");
                javaInspector.preload("io.codelaser.maddi.annotation.");
                javaInspector.initialize(new InputConfigurationImpl.Builder()
                        .addSourceSets(sourceSet)
                        .addClassPathParts(classPath.toArray(new SourceSet[0]))
                        .build());
                return javaInspector;
            }
        };
    }

    /** As {@link #kotlinJavaInspectorFactory()}, for a library given by its package prefix and one class of each of
     *  its jars (the library's own, and any jar its class files refer to). */
    private static JavaInspectorFactory libraryJavaInspectorFactory(String packagePrefix, Class<?>... anchors) {
        SourceSet javaBase = SourceSetImpl.javaBase();
        SourceSet maddiAnnotation = SourceSetImpl.sourceSetOf(Immutable.class);
        List<SourceSet> libraries = Arrays.stream(anchors).map(SourceSetImpl::sourceSetOf).toList();
        List<SourceSet> classPath = new ArrayList<>(List.of(javaBase, maddiAnnotation));
        classPath.addAll(libraries);
        List<SourceSet> dependencies = new ArrayList<>(List.of(maddiAnnotation));
        dependencies.addAll(libraries);

        return new JavaInspectorFactory() {
            @Override
            public List<SourceSet> dependencies() {
                return dependencies;
            }

            @Override
            public JavaInspector withSources(SourceSet sourceSet) throws IOException {
                JavaInspector javaInspector = new JavaInspectorImpl();
                javaInspector.preload("java.base::java.util.");
                javaInspector.preload("java.base::java.lang.annotation");
                javaInspector.preload("io.codelaser.maddi.annotation.");
                javaInspector.preload(packagePrefix);
                javaInspector.initialize(new InputConfigurationImpl.Builder()
                        .addSourceSets(sourceSet)
                        .addClassPathParts(classPath.toArray(new SourceSet[0]))
                        .build());
                return javaInspector;
            }
        };
    }

    /*
     CodeLaser/maddi#216: the hint lines a compilation could not transfer, collected over all libraries. main fails on any
     not listed below, so a hint that silently matches nothing (a method the type only inherits, a member a newer release
     removed) is seen when it is written, not when a verdict turns out wrong.
     */
    private static final List<String> DROPPED_HINTS = new ArrayList<>();

    /** Dropped on purpose, or for a reason the hint cannot fix: "library: message" as {@link #compile} records it. */
    static final Set<String> KNOWN_DROPPED_HINTS = Set.of(
            // the parser does not match an inner class's constructor, whose outer instance is an implicit parameter
            "jdk: Ignoring constructor 'io.codelaser.maddi.aapi.archive.jdk.JavaxSwingText.JTextComponent$.AccessibleJTextComponent.<init>(javax.swing.text.JTextComponent)', not found in target type 'javax.swing.text.JTextComponent.AccessibleJTextComponent'",
            // newer than the JUnit on this class path
            "libs/test: Ignoring subtype 'TimeoutFailureFactory', cannot find it in the target type 'org.junit.jupiter.api.Assertions'",
            // inline-only, so private in the class file: the hint documents the contract, nothing calls it
            "libs/kotlin: Ignoring method 'io.codelaser.maddi.aapi.archive.libs.kotlin.KotlinCollections.ArraysKt__ArraysJVMKt$.toTypedArray(java.util.Collection)', not found in target type 'kotlin.collections.ArraysKt__ArraysJVMKt'");

    /** The dropped hints of the last {@link #compileAll} that {@link #KNOWN_DROPPED_HINTS} does not list. */
    static List<String> unexpectedDroppedHints() {
        return DROPPED_HINTS.stream().filter(d -> !KNOWN_DROPPED_HINTS.contains(d)).toList();
    }

    private static void compile(AnalysisHintsCompiler compiler, String library, Path resultsBase) throws IOException {
        AnalysisHints analysisHints = new AnalysisHints.Builder()
                .setLibraryName(library)
                .setAnalysisResultsDir(resultsBase.resolve(library))
                .setHintsPath(Path.of(HINTS_PATH))
                .setPackagePrefix("io.codelaser.maddi.aapi.archive." + library.replace("/", "."))
                .build();
        LOGGER.info("Compiling analysis hints for library '{}'", library);
        // ⛔ do not drop these: they are the shallow analyzer's complaints about the hand-written shadows, and
        // they are the only signal that a contract was parsed but said nothing. The task stays exit 0 either way.
        List<Message> messages = compiler.go(analysisHints);
        messages.forEach(m -> LOGGER.warn("Message while compiling '{}': {}", library, m));
        compiler.droppedHints().forEach(d -> DROPPED_HINTS.add(library + ": " + d));
    }

    /**
     * Package the generated result files into the two archive jars (the former copyToJars.sh):
     * {@code openjdk.jar} holds {@code jdk/*.json} at its root, {@code libs.jar} holds {@code libs/<lib>/*.json}
     * keeping the {@code <lib>/} directory. They are loaded from the classpath as {@code resource:.../*.jar}.
     */
    static void packageJars() throws IOException {
        packageJars(RESULTS_BASE_DIR);
    }

    /** As {@link #packageJars()}, but over an arbitrary results directory (the tests pack a temporary one). */
    static void packageJars(Path base) throws IOException {
        Path jdk = base.resolve("jdk");
        try (var stream = Files.list(jdk)) {
            writeJar(base.resolve("openjdk.jar"), jdk, stream.filter(CompileAnalysisHints::isJson).sorted().toList());
        }
        // ⛔ ONLY the libraries in LIBRARIES, never a plain walk of libs/.
        //
        // A walk packages whatever happens to be on disk, and libs/support/OrgE2immuSupport.json is on disk
        // while being compiled by nothing and listed in LoadAnalysisResults.ANALYZED_RESULTS nowhere -- a
        // generated file left behind by an earlier LIBRARIES list. The committed libs.jar predates it and holds
        // only log/ and test/, so the first regeneration silently ADDED it, and maddi-ide-daemon (which loads
        // hints from resource:libs.jar) started reading stale contracts for io.codelaser.maddi.support.*:
        // TestEventualPolarity lost @ImmutableContainer(hc=true) on SetOnce. Packaging from the same list that
        // compiles keeps the jar and the compiled set from drifting apart at all.
        Path libs = base.resolve("libs");
        List<Path> libJson = new ArrayList<>();
        for (String library : LIBRARIES) {
            if (!library.startsWith("libs/")) continue;
            Path dir = base.resolve(library);
            if (!Files.isDirectory(dir)) continue;
            try (var stream = Files.list(dir)) {
                stream.filter(CompileAnalysisHints::isJson).sorted().forEach(libJson::add);
            }
        }
        writeJar(base.resolve("libs.jar"), libs, libJson);
    }

    private static boolean isJson(Path p) {
        return Files.isRegularFile(p) && p.getFileName().toString().endsWith(".json");
    }

    private static void writeJar(Path jarFile, Path base, List<Path> jsonFiles) throws IOException {
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarFile))) {
            // a minimal, fixed-time manifest first (as `jar cf` writes one), then the sorted .json entries
            putEntry(jos, "META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\n\r\n".getBytes(StandardCharsets.UTF_8));
            for (Path file : jsonFiles) {
                String name = base.relativize(file).toString().replace(File.separatorChar, '/');
                putEntry(jos, name, Files.readAllBytes(file));
            }
        }
        LOGGER.info("Packaged {} ({} entries)", jarFile, jsonFiles.size());
    }

    private static void putEntry(JarOutputStream jos, String name, byte[] content) throws IOException {
        JarEntry entry = new JarEntry(name);
        entry.setTime(FIXED_ENTRY_TIME);
        jos.putNextEntry(entry);
        jos.write(content);
        jos.closeEntry();
    }
}
