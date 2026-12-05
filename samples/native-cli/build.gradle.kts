// A small registry CLI on kirc and kirc-coroutines (published API only), compiled with nativeCompile. Not published.
// nativeSmokeTest runs the native binary against the integration registries (integration/registries.sh), smokeTest
// the same script against the JVM build.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.graalvm.native)
    application
}

dependencies {
    implementation(project(":kirc"))
    implementation(project(":kirc-coroutines"))
    implementation(libs.clikt)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    // the SLF4J provider for kirc's logging (warnings to stderr, see configureLogging in Main.kt)
    runtimeOnly(libs.slf4j.simple)
}

application {
    mainClass = "de.cmdjulian.kirc.samples.cli.MainKt"
    applicationName = "kirc"
}

val nativeMarch = providers.gradleProperty("kirc.nativeMarch").getOrElse("native")

graalvmNative {
    binaries.named("main") {
        imageName = "kirc"
        mainClass = application.mainClass
        buildArgs.addAll("-O3", "-march=$nativeMarch")
    }
}

val smokeScript = layout.projectDirectory.file("smoke-test.sh").asFile
val registriesScript = rootProject.layout.projectDirectory.file("integration/registries.sh").asFile

fun Exec.smokeTest(binary: Provider<RegularFile>, state: String) {
    group = "verification"
    inputs.file(smokeScript)
    val stateDir = layout.buildDirectory.dir(state)
    commandLine("bash", smokeScript.absolutePath)
    argumentProviders.add(
        CommandLineArgumentProvider {
            listOf(binary.get().asFile.absolutePath, registriesScript.absolutePath, stateDir.get().asFile.absolutePath)
        },
    )
    outputs.upToDateWhen { false }
}

tasks.register<Exec>("nativeSmokeTest") {
    description = "Runs every command of the native CLI against the integration registries (needs Docker and GraalVM)."
    dependsOn(tasks.named("nativeCompile"))
    smokeTest(layout.buildDirectory.file("native/nativeCompile/kirc"), "smoke-native")
}

tasks.register<Exec>("smokeTest") {
    description = "Runs every command of the CLI on the JVM against the integration registries (needs Docker)."
    dependsOn(tasks.named("installDist"))
    smokeTest(layout.buildDirectory.file("install/kirc/bin/kirc"), "smoke-jvm")
}
