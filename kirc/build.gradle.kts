import javax.inject.Inject

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.graalvm.native)
    alias(libs.plugins.kover)
    idea
}

dependencies {
    api(libs.kotlinx.serialization.json)
    implementation(libs.aircompressor)
    implementation(libs.commons.compress)
    implementation(libs.ayza)
    implementation(libs.ayza.pem)
    // logging: kotlin-logging over the SLF4J API (kotlin-logging declares slf4j-api compileOnly only); the application
    // chooses the SLF4J provider (Logback, Log4j2, slf4j-jdk14, ...), without one nothing is logged
    implementation(libs.kotlin.logging)
    implementation(libs.slf4j.api)
    // the Java tests (src/test/java) use AssertJ, the Kotlin tests kotest assertions
    testImplementation(libs.assertj)
    // property-based tests of the parsers (references, digests, platforms, auth challenges, Docker config)
    testImplementation(libs.kotest.property)
    // the Docker parity tests run Docker (docker:dind), crane and zstd in containers (DockerParityEnvironment)
    testImplementation(libs.testcontainers)
}

val generateVersionSource = tasks.register("generateVersionSource") {
    val version = project.version.toString()
    val outputDir = layout.buildDirectory.dir("generated/sources/version")
    inputs.property("version", version)
    outputs.dir(outputDir)
    doLast {
        val file = outputDir.get().file("de/cmdjulian/kirc/KircVersion.kt").asFile
        file.parentFile.mkdirs()
        file.writeText(
            """
            |package de.cmdjulian.kirc
            |
            |/** Version information of the kirc library. */
            |public object KircVersion {
            |    /** The version of kirc, e.g. `2.0.0`. */
            |    public const val VERSION: String = "$version"
            |
            |    /** The default `User-Agent` header sent to registries. */
            |    public const val USER_AGENT: String = "kirc/$version"
            |}
            |
            """.trimMargin(),
        )
    }
}

kotlin.sourceSets.main {
    kotlin.srcDir(generateVersionSource)
}

// Integration tests run against real registries (integration/compose.yaml) on the JVM and natively, so they cannot use
// Testcontainers. `test` and `nativeTest` start them right before they run (not when they are up to date or come from
// the build cache) and stopRegistries stops them afterwards. The endpoints are written to a properties file that the
// tests read; without Docker the file says so and the integration tests are skipped (CI sets KIRC_IT_REQUIRED=true to
// fail instead). -Pkirc.integration=false neither starts them nor tells the tests where they are, so they are skipped.
val integrationEnabled = providers.gradleProperty("kirc.integration").map { it.toBoolean() }.getOrElse(true)
val registriesScript = rootProject.layout.projectDirectory.file("integration/registries.sh").asFile
val registriesState = layout.buildDirectory.dir("integration").get().asFile
val registriesEndpoints = File(registriesState, "endpoints.properties")

interface InjectedExecOperations {
    @get:Inject
    val exec: ExecOperations
}

val execOperations = objects.newInstance<InjectedExecOperations>().exec

tasks.register<Exec>("startRegistries") {
    group = "verification"
    description = "Starts the registries of the integration tests with docker compose (test and nativeTest do it themselves)."
    commandLine("bash", registriesScript.absolutePath, "up", registriesState.absolutePath)
    outputs.upToDateWhen { false }
}

val stopRegistries = tasks.register<Exec>("stopRegistries") {
    group = "verification"
    description = "Stops the registries of the integration tests."
    commandLine("bash", registriesScript.absolutePath, "down", registriesState.absolutePath)
}

val registriesEndpointArg = registriesEndpoints.relativeTo(projectDir).path

// The task actions below copy the script's values into locals first: an action referencing a script property captures the
// script, which the configuration cache cannot store.
// Whether the registries came up is only known when the task runs: a run that skipped the integration tests (no Docker)
// leaves a marker that keeps the task from being up to date or cached, so the next run with Docker runs them.
fun Task.usesRegistries() {
    if (!integrationEnabled) return
    inputs.files(rootProject.file("integration/compose.yaml"), registriesScript)
    // with KIRC_IT_REQUIRED=true missing registries fail the task instead of skipping the integration tests
    inputs.property("integrationRequired", providers.environmentVariable("KIRC_IT_REQUIRED").orElse("false"))
    val exec = execOperations
    val script = registriesScript.absolutePath
    val state = registriesState.absolutePath
    val endpoints = registriesEndpoints
    val skipped = layout.buildDirectory.file("integration-skipped/$name").get().asFile
    outputs.upToDateWhen { !skipped.exists() }
    outputs.cacheIf("the integration registries were available") { !skipped.exists() }
    doFirst {
        exec.exec { commandLine("bash", script, "up", state) }
        if (!endpoints.isFile || endpoints.readLines().any { it.startsWith("unavailable=") }) {
            skipped.parentFile.mkdirs()
            skipped.writeText("integration tests skipped: registries unavailable\n")
        } else {
            skipped.delete()
        }
    }
    finalizedBy(stopRegistries)
}

// The registries keep what is pushed in memory (tmpfs) until they stop. The resource tests push several GiB each, so
// they start them afresh: resourceTest and nativeResourceTest in one build then do not need the memory of both.
fun Task.usesFreshRegistries() {
    if (!integrationEnabled) return
    usesRegistries()
    val exec = execOperations
    val script = registriesScript.absolutePath
    val state = registriesState.absolutePath
    // runs before the "up" of usesRegistries (doFirst prepends)
    doFirst {
        exec.exec { commandLine("bash", script, "down", state) }
    }
}

// -Pkirc.dockerParity=false leaves out the Docker parity tests (@Tag("docker-parity"), JVM only). CI's native job sets
// it: nativeTest runs this task first (to list the tests for the native image), and the JVM job already runs them.
// They need nothing on the host but a Docker daemon for Testcontainers: Docker (docker:dind, both image stores), crane
// and zstd run in containers pinned by digest (src/test/.../image/DockerParityEnvironment.kt).
val dockerParityEnabled = providers.gradleProperty("kirc.dockerParity").map { it.toBoolean() }.getOrElse(true)

tasks.test {
    usesRegistries()
    if (integrationEnabled) systemProperty("kirc.it.endpoints", registriesEndpointArg)
    if (!dockerParityEnabled) useJUnitPlatform { excludeTags("docker-parity") }
}

// the reflection guard (root build.gradle.kts) runs the tests, the integration tests included, under the tracing agent
tasks.named("agentTest") {
    usesRegistries()
}

graalvmNative {
    binaries.named("test") {
        // JUnit evaluates @Tag("integration") while discovering the tests at image build time.
        buildArgs.add("--initialize-at-build-time=org.junit.platform.engine.TestTag")
        if (integrationEnabled) runtimeArgs.add("-Dkirc.it.endpoints=$registriesEndpointArg")
    }
}

tasks.named("nativeTest") {
    usesRegistries()
}

// Bounded memory (docs/v2-plan.md, "Resources"): push, pull and copy of a ~2.75 GiB image with a 48 MiB heap, on the
// JVM (resourceTest) and as native image (nativeResourceTest). A source set of its own keeps it out of test/nativeTest.
val resourceTestSourceSet: SourceSet = sourceSets.create("resourceTest")
// IntelliJ treats it as test code (the test inspections, e.g. backticked test names with commas)
idea {
    module {
        testSources.from(kotlin.sourceSets["resourceTest"].kotlin.srcDirs)
        testResources.from(resourceTestSourceSet.resources.srcDirs)
    }
}
// associated with main, so the test can read kirc's internal transfer thread counter (Transfers.alive)
kotlin.target.compilations.named("resourceTest") { associateWith(kotlin.target.compilations.getByName("main")) }
configurations["resourceTestImplementation"].extendsFrom(configurations.testImplementation.get(), configurations.implementation.get())
configurations["resourceTestRuntimeOnly"].extendsFrom(configurations.testRuntimeOnly.get(), configurations.runtimeOnly.get())
dependencies {
    // through the configuration (not only the source set's classpath), so the native test image gets them too
    "resourceTestImplementation"(sourceSets.main.get().output)
    "resourceTestImplementation"(sourceSets.test.get().output)
}

// The BlockHound session listener of the facade modules' blockingTest task (see blockingGuard in the root build).
// A source set of its own: test and nativeTest must not load it, and only blockingTest has BlockHound.
val blockingTestSourceSet: SourceSet = sourceSets.create("blockingTest")
idea {
    module {
        testSources.from(kotlin.sourceSets["blockingTest"].kotlin.srcDirs)
        testResources.from(blockingTestSourceSet.resources.srcDirs)
    }
}
dependencies {
    "blockingTestImplementation"(libs.blockhound)
    "blockingTestImplementation"(platform(libs.junit.bom))
    "blockingTestImplementation"(libs.junit.platform.launcher)
}

// -Pkirc.resource.divisor=N divides the resource tests' layer sizes (CI: the registries keep ~25 GiB in memory otherwise)
val resourceDivisor = providers.gradleProperty("kirc.resource.divisor").getOrElse("1")

val resourceTest = tasks.register<Test>("resourceTest") {
    group = "verification"
    description = "Pushes, pulls, copies, exports and imports a multi-GiB image (~2.75 GiB, divided by -Pkirc.resource.divisor) with a 48 MiB heap against the integration registries."
    testClassesDirs = resourceTestSourceSet.output.classesDirs
    classpath = resourceTestSourceSet.runtimeClasspath
    maxHeapSize = "48m"
    shouldRunAfter(tasks.test)
    testLogging.showStandardStreams = true
    usesFreshRegistries()
    if (integrationEnabled) systemProperty("kirc.it.endpoints", registriesEndpointArg)
    systemProperty("kirc.resource.divisor", resourceDivisor)
}

graalvmNative {
    registerTestBinary("resourceTest") {
        usingSourceSet(resourceTestSourceSet)
        forTestTask(resourceTest)
    }
    binaries.named("resourceTest") {
        buildArgs.add("--initialize-at-build-time=org.junit.platform.engine.TestTag")
        runtimeArgs.add("-Xmx48m")
        runtimeArgs.add("-Dkirc.resource.divisor=$resourceDivisor")
        if (integrationEnabled) runtimeArgs.add("-Dkirc.it.endpoints=$registriesEndpointArg")
    }
}

tasks.named("nativeResourceTest") {
    usesFreshRegistries()
    outputs.dir(layout.buildDirectory.dir("test-results/resourceTest-native"))
    outputs.cacheIf { true }
}

// Coverage comes from test; without this, kover would make check (and so build) run the slow resource test too.
kover {
    currentProject {
        instrumentation {
            disabledForTestTasks.add("resourceTest")
        }
    }
}

stopRegistries.configure {
    mustRunAfter(tasks.test, tasks.named("nativeTest"), tasks.named("agentTest"), resourceTest, tasks.named("nativeResourceTest"))
}
