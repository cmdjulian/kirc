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

// A temporary directory of its own for the tests: they check that no archive spool file (kirc-archive-*) is left,
// which other test tasks running in parallel (org.gradle.parallel) would otherwise create in the shared one.
val testTmpDir: File = layout.buildDirectory.dir("tmp/test-java-io-tmpdir").get().asFile
// the task actions take a local copy: referencing the script property would capture the script (configuration cache)
tasks.withType<Test>().configureEach {
    val tmpDir = testTmpDir
    systemProperty("java.io.tmpdir", tmpDir.absolutePath)
    doFirst { tmpDir.mkdirs() }
}
graalvmNative {
    binaries.named("test") {
        // Files.createTempFile reads java.io.tmpdir once, at image build time in a native image
        buildArgs.add("-Djava.io.tmpdir=${testTmpDir.absolutePath}")
        runtimeArgs.add("-Djava.io.tmpdir=${testTmpDir.absolutePath}")
    }
}
tasks.named("nativeTestCompile") {
    val tmpDir = testTmpDir
    doFirst { tmpDir.mkdirs() }
}
tasks.named("nativeTest") {
    val tmpDir = testTmpDir
    doFirst { tmpDir.mkdirs() }
}
