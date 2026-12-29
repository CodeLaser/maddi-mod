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


plugins {
    id("java-library-conventions")
}

// maddi (base) and maddi-mod modules are reached by coordinate; settings.gradle.kts includes their builds
val maddiVersion: String by project

java {
    sourceCompatibility = JavaVersion.VERSION_25
    targetCompatibility = JavaVersion.VERSION_25
}

dependencies {
    implementation("io.codelaser:maddi-analysis-api:$maddiVersion")  // AnalysisHintsShadows (split stage 3)
    testImplementation("io.codelaser:maddi-annotation:$maddiVersion")
    implementation("io.codelaser:maddi-cst-api:$maddiVersion")
    api("io.codelaser:maddi-support:$maddiVersion")
    api("io.codelaser:maddi-inspection-api:$maddiVersion")
    implementation(project(":maddi-modification-common"))
    implementation(project(":maddi-modification-prepwork"))
    testImplementation("io.codelaser:maddi-graph:$maddiVersion")
    implementation("io.codelaser:maddi-util:$maddiVersion")
    implementation("io.codelaser:maddi-cst-analysis:$maddiVersion")

    implementation("io.codelaser:maddi-cst-impl:$maddiVersion")
    implementation("io.codelaser:maddi-inspection-resource:$maddiVersion")

    // test-only: aapi-parser's main has no reference to the in-house inspector; only module-info
    // required it, which put it on the runtime class path of every consumer (notably maddi-run-openjdk,
    // which has its own inspector).
    testImplementation("io.codelaser:maddi-inspection-integration:$maddiVersion")

    testImplementation("io.codelaser:maddi-inspection-openjdk:$maddiVersion")
    testImplementation(testFixtures(project(":maddi-modification-common")))

    implementation("ch.qos.logback:logback-classic")

    // The annotated API for the `kotlin` package decorates a type it must be able to LOAD: the hints parser
    // resolves `Lazy$` to the real kotlin.Lazy, and skips it otherwise ("Ignoring type ..., cannot load it").
    // Test-only, and reached only by CompileAnalysisHints' own kotlin factory -- the shared
    // javaInspectorFactory is deliberately left alone, so no other test's class path changes.
    testImplementation("org.jetbrains.kotlin:kotlin-stdlib:2.4.0")
    testImplementation("org.jetbrains.kotlin:kotlin-reflect:2.4.0") // libs/kotlin: kotlin.reflect.full (maddi#268)
    // the same for the side-loaded vavr hints (libs/vavr): ComposeAnalysisHints and CompileAnalysisHints load
    // io.vavr types from this jar, through their own inspector factory only
    testImplementation("io.vavr:vavr:1.0.1")
    // and for the side-loaded Eclipse Collections hints (libs/eclipsecollections)
    testImplementation("org.eclipse.collections:eclipse-collections-api:13.0.0")
    testImplementation("org.eclipse.collections:eclipse-collections:13.0.0")
    // and for the Guava hints (libs/guava, in libs.jar since 2026-10-12)
    testImplementation("com.google.guava:guava:33.6.0-jre")
    // TestGuavaViews analyses client code of the Guava hints (maddi#265)
    testImplementation(project(":maddi-modification-analyzer"))
    testImplementation("io.codelaser:maddi-callgraph:$maddiVersion")
    // and for the AssertJ hints (libs/assertj, in libs.jar), through their own inspector factory only
    testImplementation("org.assertj:assertj-core:3.27.7")
    // and for the hamcrest and JUnit parameterized-test hints (libs/hamcrest, libs/junitparams, in libs.jar)
    testImplementation("org.hamcrest:hamcrest:2.2")
    testImplementation("org.junit.jupiter:junit-jupiter-params:6.0.3")
    // libs/junit4: org.junit.Assert and junit.framework; its hamcrest-core 1.3 would clash with hamcrest 2.2 above
    testImplementation("junit:junit:4.13.2") { exclude(group = "org.hamcrest") }
    testImplementation("org.mockito:mockito-core:5.23.0") // libs/mockito
    testImplementation("commons-io:commons-io:2.20.0") // libs/commonsio
    testImplementation("org.apache.commons:commons-collections4:4.5.0") // libs/commonscollections4, side-loaded (#56)
    // the side-loaded server-side hints (CodeLaser/maddi-mod#56): libs/servlet, libs/spring, libs/protobuf, libs/netty
    testImplementation("jakarta.servlet:jakarta.servlet-api:6.0.0")
    testImplementation("javax.servlet:javax.servlet-api:4.0.1")
    testImplementation("org.springframework:spring-jdbc:6.2.5")
    testImplementation("org.springframework.boot:spring-boot:3.4.4")
    testImplementation("com.google.protobuf:protobuf-java:3.25.5")
    testImplementation("io.netty:netty-transport:4.1.53.Final")
    testImplementation("com.fasterxml.jackson.core:jackson-databind:2.20.2") // libs/jackson
    // and for the kotlinx hints (libs/kotlinx, in libs.jar): the versions the Exposed corpus resolves (2026-11-15)
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.11.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-reactive:1.11.0")
    testImplementation("org.reactivestreams:reactive-streams:1.0.4")
    testImplementation("org.jetbrains.kotlinx:kotlinx-serialization-core-jvm:1.11.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-serialization-json-jvm:1.11.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-datetime-jvm:0.7.1-0.6.x-compat")
    // and for the joda-time hints (libs/jodatime, in libs.jar); joda-convert, which its class files reference
    testImplementation("joda-time:joda-time:2.15.0")
    testImplementation("org.joda:joda-convert:1.9.2")
    // and for the jetty hints (libs/jetty, in libs.jar): jetty-webapp brings jetty-server, -servlet, -security,
    // -xml, -http, -io, -util and -continuation. Not its servlet 2.5 API: the hints compile against javax.servlet-api
    // 4.0.1 (above), whose DispatcherType and AsyncContext clash with jetty 7's own; composing against 4.0.1 shows
    // the clash, so the composer qualifies those names
    testImplementation("org.eclipse.jetty:jetty-webapp:7.3.0.v20110203") {
        exclude(group = "javax.servlet", module = "servlet-api")
    }
    // jetty-jmx, an optional dependency of jetty-server and -webapp: their *.jmx MBeans extend its ObjectMBean
    testImplementation("org.eclipse.jetty:jetty-jmx:7.3.0.v20110203")
    // and for the commons-configuration hints (libs/commonsconfiguration, in libs.jar), with the commons jars it
    // declares (collections, lang, logging, digester, beanutils, codec, jxpath). Not its servlet 2.4 API: the hints
    // compile against javax.servlet-api 4.0.1 (above)
    testImplementation("commons-configuration:commons-configuration:1.4") {
        exclude(group = "javax.servlet", module = "servlet-api")
    }

    testRuntimeOnly("info.picocli:picocli:4.7.7")
    testRuntimeOnly("org.junit.jupiter:junit-jupiter:5.9.2")
    testRuntimeOnly("org.springframework.security:spring-security-config:6.3.9")
    testRuntimeOnly("org.springframework.security:spring-security-web:6.3.9")

}


// the openjdk front-end's javac internals need these exports (shared by the Test tasks and the compile task)
val javacAddExports = listOf(
    "--add-exports", "jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED",
    "--add-exports", "jdk.compiler/com.sun.tools.javac.tree=ALL-UNNAMED",
    "--add-exports", "jdk.compiler/com.sun.tools.javac.code=ALL-UNNAMED",
    "--add-exports", "jdk.compiler/com.sun.tools.javac.parser=ALL-UNNAMED",
    "--add-exports", "jdk.compiler/com.sun.tools.javac.util=ALL-UNNAMED"
)

// Regenerate the analysis-result (.json) files in maddi-aapi-archive from the hand-written hints, without
// running it as a test: ./gradlew :maddi-aapi-parser:compileAnalysisHints
tasks.register<JavaExec>("compileAnalysisHints") {
    group = "maddi"
    description = "Compile the analysis hints (maddi-aapi-archive) into their analysis-result JSON files"
    dependsOn(tasks.named("testClasses")) // CompileAnalysisHints + its factory live in the test source set
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("io.codelaser.maddi.aapi.parser.CompileAnalysisHints")
    workingDir = projectDir // paths in CompileAnalysisHints are relative to this module directory
    maxHeapSize = "2G"
    jvmArgs(javacAddExports)
    // -Pmaddi.aapi.moveJdkRelease=true regenerates the jdk results on a JDK other than the recorded one
    // (analyzedPackageFiles/jdk/jdk-release.txt); without it only the libs/* results are rewritten there
    providers.gradleProperty("maddi.aapi.moveJdkRelease").orNull?.let { systemProperty("maddi.aapi.moveJdkRelease", it) }
}

// Write first-cut hint sources for a whole library from its jar (ComposeAnalysisHints' javadoc has the -P flags):
// ./gradlew :maddi-aapi-parser:composeAnalysisHints -Pmaddi.compose.anchor=io.vavr.Value ...
tasks.register<JavaExec>("composeAnalysisHints") {
    group = "maddi"
    description = "Compose first-cut analysis hint sources for a library from its jar"
    dependsOn(tasks.named("testClasses"))
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("io.codelaser.maddi.aapi.parser.ComposeAnalysisHints")
    workingDir = projectDir
    maxHeapSize = "4G"
    jvmArgs(javacAddExports)
    listOf("anchor", "packages", "target", "out", "preload", "notes", "exclude").forEach { key ->
        providers.gradleProperty("maddi.compose.$key").orNull?.let { systemProperty("maddi.compose.$key", it) }
    }
}

tasks.withType<Test> {
    maxHeapSize = "2G"

    jvmArgs(javacAddExports)

    val impl = System.getProperty("maddi_parser", "maddi")

    // Pass it forward down to the worker JVM execution context
    systemProperty("maddi_parser", impl)

    // Visual logging to your terminal so you always know which version is active
    logger.lifecycle("Project [${project.name}] executing test suite targeting: $impl")

    // TestAnalysisHintsCompiler reads the hand-written hints and the committed analysis results through
    // RELATIVE PATHS rather than the class path, so Gradle cannot infer them. Without these declarations the
    // test task reports UP-TO-DATE after exactly the change the test exists to catch: measured 2026-09-20,
    // perturbing a committed .json left `gradle test` green, and only --rerun-tasks turned it red. A staleness
    // gate that does not run is worse than none, because it reads as a passing check.
    inputs.dir(layout.projectDirectory.dir("../../maddi/maddi-aapi-archive/src/main/java"))
        .withPropertyName("analysisHints")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir(layout.projectDirectory
        .dir("../../maddi/maddi-aapi-archive/src/main/resources/io/codelaser/maddi/aapi/archive/analyzedPackageFiles"))
        .withPropertyName("committedAnalysisResults")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}