plugins {
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    compileOnly("dev.detekt:detekt-api:${rootProject.libs.versions.detekt.get()}")
    testImplementation("dev.detekt:detekt-api:${rootProject.libs.versions.detekt.get()}")
    testImplementation("dev.detekt:detekt-test:${rootProject.libs.versions.detekt.get()}")
}
