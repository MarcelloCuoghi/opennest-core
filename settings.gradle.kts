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
    // Moduli successivi (issue dedicate): core-engine,
    // adapters:simulator, test-fixtures, integration-tests.
)
