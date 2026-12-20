plugins {
    kotlin("jvm") version "2.5.0"
    application
}

group = "de.cmdjulian.kirc.examples"
version = "1.0.0"

repositories {
    mavenCentral()
}

dependencies {
    val kircVersion = "2.3.0"
    implementation("de.cmdjulian.kirc:kirc-kotlin:$kircVersion")
    implementation("de.cmdjulian.kirc:kirc-coroutines:$kircVersion")
    implementation("de.cmdjulian.kirc:kirc-reactor:$kircVersion")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.apache.commons:commons-compress:1.28.0")
    runtimeOnly("org.slf4j:slf4j-simple:2.0.20")
}

kotlin {
    jvmToolchain(25)
}

application {
    // Override with -Pexample=ListExample (or any class name in de.cmdjulian.kirc.examples)
    val example = providers.gradleProperty("example").getOrElse("InspectExample")
    mainClass = "de.cmdjulian.kirc.examples.${example}Kt"
}
