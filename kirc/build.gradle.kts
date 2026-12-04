import javax.inject.Inject

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.graalvm.native)
    alias(libs.plugins.kover)
}

dependencies {
    api(libs.kotlinx.serialization.json)
    implementation(libs.aircompressor)
    implementation(libs.commons.compress)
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

fun Task.usesRegistries() {
    if (!integrationEnabled) return
    doFirst {
        execOperations.exec { commandLine("bash", registriesScript.absolutePath, "up", registriesState.absolutePath) }
    }
    finalizedBy(stopRegistries)
}

tasks.test {
    usesRegistries()
    if (integrationEnabled) systemProperty("kirc.it.endpoints", registriesEndpoints.absolutePath)
}

graalvmNative {
    binaries.named("test") {
        // JUnit evaluates @Tag("integration") while discovering the tests at image build time.
        buildArgs.add("--initialize-at-build-time=org.junit.platform.engine.TestTag")
        if (integrationEnabled) runtimeArgs.add("-Dkirc.it.endpoints=${registriesEndpoints.absolutePath}")
    }
}

tasks.named("nativeTest") {
    usesRegistries()
}

stopRegistries.configure {
    mustRunAfter(tasks.test, tasks.named("nativeTest"))
}
