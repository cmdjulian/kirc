plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kover)
}

// Testcontainers helpers for consumers of kirc (JVM only: Testcontainers does not run in native images).
dependencies {
    api(project(":kirc"))
    api(libs.testcontainers)
    // already a runtime dependency of kirc
    implementation(libs.commons.compress)
    // the Java tests (src/test/java) use AssertJ, the Kotlin tests kotest assertions
    testImplementation(libs.assertj)
}
