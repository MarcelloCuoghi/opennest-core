rootProject.name = "opennest-core"

pluginManagement {
    includeBuild("build-logic")
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
    }
}

include(
    ":core-api",
    ":core-safety",
    ":core-alarm",
    ":core-engine",
    ":test-fixtures",
    ":integration-tests",
    // Modulo successivo (issue dedicata): adapters:simulator.
)
