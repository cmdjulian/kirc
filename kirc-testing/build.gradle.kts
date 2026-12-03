plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kover)
}

dependencies {
    api(project(":kirc"))
    api(libs.testcontainers)
}
