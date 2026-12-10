rootProject.name = "kirc"

include("kirc", "kirc-kotlin", "kirc-coroutines", "kirc-reactor", "kirc-testing", "benchmarks", "kirc-cli")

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
