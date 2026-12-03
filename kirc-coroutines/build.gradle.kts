plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.graalvm.native)
    alias(libs.plugins.kover)
}

dependencies {
    api(project(":kirc"))
    api(libs.kotlinx.coroutines.core)
}
