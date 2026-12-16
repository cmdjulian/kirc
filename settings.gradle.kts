rootProject.name = "kirc"

include("kirc", "kirc-kotlin", "kirc-coroutines", "kirc-reactor", "kirc-testing", "benchmarks", "kirc-cli", "detekt-rules")

pluginManagement {
    repositories {
        // Google's mirror of Maven Central first: Maven Central throttles GitHub runners (HTTP 429)
        maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "MavenCentralGoogleMirror" }
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        // Google's mirror of Maven Central first: Maven Central throttles GitHub runners (HTTP 429)
        maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "MavenCentralGoogleMirror" }
        mavenCentral()
    }
}
