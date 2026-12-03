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
