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

import static io.codelaser.maddi.cst.impl.analysis.PropertyImpl.*;
import static io.codelaser.maddi.modification.common.defaults.ShallowAnalyzer.AnnotationOrigin.*;
import static org.junit.jupiter.api.Assertions.*;

import java.awt.*;
import java.io.*;
import java.lang.annotation.Annotation;
import java.lang.constant.Constable;
import java.lang.reflect.Array;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.file.Path;
import java.security.Guard;
import java.security.MessageDigest;
import java.security.PrivilegedAction;
import java.security.SecureRandom;
import java.util.*;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.BinaryOperator;
import java.util.function.IntFunction;
import java.util.function.Predicate;
import java.util.random.RandomGenerator;
import java.util.stream.Stream;
import java.util.zip.ZipOutputStream;

import javax.swing.*;
import javax.swing.table.TableColumn;
import javax.swing.text.JTextComponent;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.function.ThrowingSupplier;
import org.slf4j.ILoggerFactory;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.ParameterInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.inspection.api.integration.JavaInspector;
import io.codelaser.maddi.modification.common.defaults.ShallowAnalyzer;
import io.codelaser.maddi.util.Trie;

public class TestParseAnalyzeWrite extends CommonTest {
    private static final org.slf4j.Logger LOGGER = LoggerFactory.getLogger(TestParseAnalyzeWrite.class);
    public static final String NOTE_CHARSEQUENCE = " NOTE: can we demand that the result is @Independent?";
    public static final String JDK_PACKAGE = "io.codelaser.maddi.aapi.archive.v2.jdk";

    @BeforeAll
    public static void beforeAll() {
        ((Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)).setLevel(Level.INFO);
    }

    @Test
    public void test() throws IOException {
        AnalysisHintsParser analysisHintsParser = createAnalysisHintsParser();
        AnalysisHints test = new AnalysisHints.Builder()
                .setLibraryName("test")
                .setAnalysisResultsDir(Path.of("build/"))
                .setHintsPath(Path.of("../../maddi/maddi-aapi-archive/src/main/java"))
                .setPackagePrefix("io.codelaser.maddi.aapi.archive")
                .build();

        JavaInspector javaInspector = analysisHintsParser.go(test);
        List<TypeInfo> types = analysisHintsParser.typesParsed();
        // the WHOLE hints path (prefix io.codelaser.maddi.aapi.archive), so every shadow file counts here --
        // including OrgE2immuSupport, whose library CompileAnalysisHints no longer compiles.
        // ⛔ NOT the Kotlin files (up to JDK 26). They name kotlin.Pair and kotlin.jvm.functions.Function1 in their
        // signatures, and this parser runs on the SHARED factory, which carries no kotlin-stdlib -- so both
        // compilation units are dropped whole ("package kotlin does not exist"). That is deliberate:
        // CompileAnalysisHints gives libs/kotlin its own factory rather than widen this one, because a jar that
        // merely makes more types resolvable can move verdicts in every modification-* test that shares it.
        // ⚠ JDK 27's javac recovers the unresolvable kotlin.* names, maddi stubs them, and the three Kotlin units
        // (Kotlin, KotlinCollections, KotlinText) survive; the parser then skips each stubbed target with a warning.
        // KotlinJvmFunctions, KotlinIo, KotlinRanges, KotlinReflect, KotlinJvm and KotlinIoPath import nothing from
        // kotlin.* (their targets are named by PACKAGE_NAME + class name, kotlin.* types in full), so they survive on
        // every JDK; their targets are skipped the same way. The five units that do import kotlin.* (Kotlin,
        // KotlinCollections, KotlinProperties, KotlinSequences, KotlinText) survive on 27 only. Measured on 27 (9 of 9)
        // and on the JDK 26 gate (4) before KotlinJvm; KotlinJvm and KotlinIoPath (2026-10-10) measured on 27 only, and
        // counted on 26 as KotlinReflect is.
        // + KotlinCoroutines, KotlinTime and KotlinUuid (2026-11-15), which import nothing from kotlin.*: on every JDK
        // + KotlinIoEncoding, KotlinReflectFull and KotlinTimeJdk8 (2026-12-23, #268): the same
        int kotlinUnits = Runtime.version().feature() >= 27 ? 17 : 12;
        // The hints of the libraries whose jar is not on the shared factory (the side-loaded libs/eclipsecollections,
        // 43 units naming org.eclipse.collections types; libs/guava, in libs.jar since 2026-10-12 but compiled through
        // its own factory, naming com.google.common.collect ones) are in the same position as the Kotlin ones: no library jar on the
        // shared factory, so how many units survive is javac's recovery (21 of 43 EC units on JDK 27). They are
        // counted apart, not pinned. So are libs/kotlinx's (2026-11-15), compiled through a factory of its own too.
        long sideLoadedUnits = types.stream().filter(t -> t.packageName().endsWith(".libs.eclipsecollections")
                                                        || t.packageName().endsWith(".libs.guava")
                                                        || t.packageName().endsWith(".libs.kotlinx")
                                                        // libs/jetty (in libs.jar), compiled through a factory of its own
                                                        || t.packageName().endsWith(".libs.jetty")
                                                        // libs/jodatime (in libs.jar), compiled through a factory of its own
                                                        || t.packageName().endsWith(".libs.jodatime")
                                                        // libs/commonsconfiguration (in libs.jar), compiled through a factory of its own
                                                        || t.packageName().endsWith(".libs.commonsconfiguration")
                                                        // #56: their signatures name the library's own types too
                                                        || t.packageName().endsWith(".libs.servlet")
                                                        || t.packageName().endsWith(".libs.spring")
                                                        || t.packageName().endsWith(".libs.protobuf")
                                                        || t.packageName().endsWith(".libs.netty")).count();
        LOGGER.info("Side-loaded hint units parsed on the shared factory: {}", sideLoadedUnits);
        // + OrgAssertjCoreApi (libs/assertj, 2026-10-11): it names AssertJ types in full and imports none, so, like
        // the Kotlin units that import nothing from kotlin.*, it survives whatever the shared factory carries
        // + JavaUtilLogging, OrgHamcrest, OrgJunitJupiterParamsProvider and OrgMockito (2026-10-12): the last three name
        // their types in full, as OrgAssertjCoreApi does
        // + OrgMockitoStubbing, OrgApacheCommonsIo and the three Jackson units (2026-10-13), the same
        // + OrgApacheCommonsBeanutils (libs/commonsbeanutils, #230, 2026-12-11): it names no beanutils type, so it
        // survives the shared factory, as OrgApacheCommonsIo does
        // + OrgJunit and JunitFramework (libs/junit4, maddi#304): they name their types in full
        assertEquals(54 + kotlinUnits, types.size() - sideLoadedUnits); // 28 + JavaMath + JavaTimeFormat + OrgE2immuSupport + JavaLangRef + JavaUtilJar + OrgAssertjCoreApi + JavaUtilLogging + OrgHamcrest + OrgJunitJupiterParamsProvider + OrgMockito + OrgMockitoStubbing + OrgApacheCommonsIo + OrgApacheCommonsBeanutils + 3 x ComFasterxmlJacksonDatabind* + JavaNio + JavaSql + JavaText + OrgApacheCommonsCollections4 (#56; side-loaded, but it names its types in full and imports none) + JavaUtilConcurrentLocks + JavaNioChannels + JavaNioFileAttribute + JavaxCrypto
        for (TypeInfo typeInfo : types) {
            if ("JavaLang".equals(typeInfo.fullyQualifiedName())) {
                TypeInfo charSeq = typeInfo.findSubType("CharSequence$");
                MethodInfo sub = charSeq.findUniqueMethod("subSequence", 2);
                assertFalse(sub.comments().isEmpty());
                assertEquals(NOTE_CHARSEQUENCE, sub.comments().getFirst().comment());

                String uri = typeInfo.compilationUnitOrEnclosingType().getLeft().uri().toString();
                assertTrue(uri.endsWith("aapi/archive/v2/jdk/JavaLang.java"), "Have: " + uri);
            }
        }
        ShallowAnalyzer shallowAnalyzer = new ShallowAnalyzer(javaInspector.runtime(), analysisHintsParser,
                true);

        List<Class<?>> extraClasses = new ArrayList<>();
        Collections.addAll(extraClasses,
                TreeMap.class, SortedMap.class, NavigableMap.class, SequencedMap.class, LinkedList.class,
                ProcessHandle.class,
                Readable.class, Reader.class, BufferedReader.class, RandomAccessFile.class,
                IntFunction.class, BinaryOperator.class, BiConsumer.class, Predicate.class,
                Annotation.class,
                Constable.class,
                Array.class,
                SecureRandom.class, MessageDigest.class, RandomGenerator.class, Guard.class, PrivilegedAction.class,
                ZipOutputStream.class,
                Container.class, Component.class, Color.class, Graphics.class,
                HttpRequest.class, URI.class,
                DefaultComboBoxModel.class, JLabel.class, JComboBox.class, JTable.class, AbstractButton.class,
                TableColumn.class, JTextComponent.class,
                org.slf4j.Logger.class, LoggerFactory.class, ILoggerFactory.class,
                Assertions.class, ThrowingSupplier.class, Executable.class);
        Stream<TypeInfo> extra = extraClasses.stream()
                .map(c -> {
                    TypeInfo ti = javaInspector.compiledTypesManager().type(c, javaInspector.mainSources());
                    if (ti == null) {
                        LOGGER.warn("Cannot load " + c);
                    }
                    return ti;
                }).filter(Objects::nonNull);
        List<TypeInfo> typesToAnalyze = Stream.concat(analysisHintsParser.types().stream(), extra).distinct().toList();
        LOGGER.info("Have {} types for the shallow analyzer", typesToAnalyze.size());
        ShallowAnalyzer.Result rs = shallowAnalyzer.go(typesToAnalyze);
        Trie<TypeInfo> trie = new Trie<>();
        for (TypeInfo ti : typesToAnalyze) {
            if (ti.isPrimaryType()) {
                trie.add(ti.packageName().split("\\."), ti);
            }
            if ("java.lang.CharSequence".equals(ti.fullyQualifiedName())) {
                MethodInfo sub = ti.findUniqueMethod("subSequence", 2);
                assertTrue(sub.comments().isEmpty());
                AnalysisHintsParser.Data data = analysisHintsParser.data(sub);
                assertEquals(NOTE_CHARSEQUENCE, data.comments().getFirst().comment());
            }
            if ("java.util.Collection".equals(ti.fullyQualifiedName())) {
                {
                    MethodInfo contains = ti.findUniqueMethod("contains", 1);
                    assertEquals("java.util.Collection.contains(Object)", contains.fullyQualifiedName());
                    ShallowAnalyzer.InfoData id = rs.dataMap().get(contains);
                    assertSame(ANNOTATED, id.origin(NON_MODIFYING_METHOD));
                    ParameterInfo p0 = contains.parameters().getFirst();
                    assertEquals("java.util.Collection.contains(Object):0:arg0", p0.fullyQualifiedName());
                    ShallowAnalyzer.InfoData id0 = rs.dataMap().get(p0);
                    assertSame(FROM_OWNER, id0.origin(UNMODIFIED_PARAMETER));
                }
                {
                    MethodInfo add = ti.findUniqueMethod("add", 1);
                    ParameterInfo p0 = add.parameters().getFirst();
                    assertEquals("java.util.Collection.add(Object):0:arg0", p0.fullyQualifiedName());
                    ShallowAnalyzer.InfoData id0 = rs.dataMap().get(p0);
                    assertSame(FROM_TYPE, id0.origin(INDEPENDENT_PARAMETER));
                    assertTrue(p0.analysis().getOrDefault(INDEPENDENT_PARAMETER, ValueImpl.IndependentImpl.DEPENDENT)
                            .isIndependentHc());
                }
            } else if ("java.util.AbstractCollection".equals(ti.fullyQualifiedName())) {
                {
                    MethodInfo toString = ti.findUniqueMethod("toString", 0);
                    assertTrue(toString.analysis().getOrDefault(NON_MODIFYING_METHOD, ValueImpl.BoolImpl.FALSE).isTrue());
                }
                {
                    MethodInfo constructor = ti.findConstructor(0);
                    ShallowAnalyzer.InfoData id = rs.dataMap().get(constructor);
                    assertNull(id);
                    assertFalse(constructor.isPublic());
                }
            }
        }

        File decorated = new File("build/decorated");
        if (decorated.mkdirs()) LOGGER.info("Created {}", decorated);
        AnalysisHintsWriter analysisHintsWriter = new AnalysisHintsWriter(javaInspector, analysisHintsParser::data,
                rs.dataMap()::get);
        analysisHintsWriter.write(decorated.getAbsolutePath(), trie, JDK_PACKAGE);

    }
}
