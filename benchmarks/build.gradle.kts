plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

dependencies {
    implementation(project(":kirc"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)
}

application {
    mainClass = "de.cmdjulian.kirc.benchmarks.MainKt"
}

// The orchestrator only coordinates; every measurement runs in a fresh child JVM with its own -Xmx.
tasks.named<JavaExec>("run") {
    workingDir = rootProject.projectDir
}
