rootProject.name = "kirc"

include("kirc", "kirc-coroutines", "kirc-reactor", "kirc-testing", "benchmarks")

pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        mavenCentral()
    }
}
