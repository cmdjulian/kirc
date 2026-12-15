plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.graalvm.native)
    alias(libs.plugins.kover)
}

dependencies {
    api(project(":kirc-kotlin"))
    api(libs.kotlinx.coroutines.core)
}

// The facade tests use kirc's test helpers (mock registry, image builder). Through the configuration, not only the
// source set's classpath, so the native test image gets them too.
evaluationDependsOn(":kirc")
val kircTestOutput = project(":kirc").extensions.getByType<SourceSetContainer>()["test"].output
dependencies {
    testImplementation(kircTestOutput)
}

graalvmNative {
    binaries.named("test") {
        // The tests are suspend functions, which JUnit discovers at image build time and calls through kotlin-reflect:
        // the descriptors it builds then end up in the image heap, and with them classes of the whole kotlin package.
        // Test image only: kirc itself does not use kotlin-reflect, and the other modules' native tests and the native
        // CLI keep the Kotlin standard library initialized at run time
        buildArgs.add("--initialize-at-build-time=kotlin")
        buildArgs.add("--initialize-at-build-time=org.junit.platform.commons.util.KotlinReflectionUtils")
    }
}
