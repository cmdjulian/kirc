plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.graalvm.native)
    alias(libs.plugins.kover)
}

dependencies {
    api(project(":kirc"))
    api(libs.reactor.core)
}

// The facade tests use kirc's test helpers (mock registry, image builder). Through the configuration, not only the
// source set's classpath, so the native test image gets them too.
evaluationDependsOn(":kirc")
val kircTestOutput = project(":kirc").extensions.getByType<SourceSetContainer>()["test"].output
dependencies {
    testImplementation(kircTestOutput)
    // the Java tests (src/test/java) use AssertJ, the Kotlin tests kotest assertions
    testImplementation(libs.assertj)
}
