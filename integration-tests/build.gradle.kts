plugins {
    id("opennest.kotlin-library")
}

dependencies {
    testImplementation(project(":core-engine"))
    testImplementation(project(":test-fixtures"))
    testImplementation(libs.kotlinx.coroutines.test)
}

// Campagne più ampie: ./gradlew :integration-tests:test -Dopennest.model.sequences=10000 -Dopennest.model.seed=1
tasks.test {
    listOf("opennest.model.sequences", "opennest.model.seed").forEach { name ->
        val value = providers.systemProperty(name)
        inputs.property(name, value).optional(true)
        if (value.isPresent) systemProperty(name, value.get())
    }
    testLogging.showStandardStreams = true
}
